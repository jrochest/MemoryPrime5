#!/usr/bin/env python3
"""
Fit personalized 21-parameter FSRS-6 weights on a Memory Prime SQLite database's
`reps` table using PyTorch, with card-level train/val split evaluation (Log Loss &
calibration RMSE) against FSRS-5 defaults and FSRS-6 defaults.

Strictly reads review tuples `(note_id, score, time_stamp)` — never inspects note text.
"""

import argparse
import json
import math
import sqlite3
from collections import defaultdict

import numpy as np
import torch

FSRS5_DEFAULTS = [
    0.4072, 1.1829, 3.1262, 15.4722, 7.2102, 0.5316, 1.0651, 0.0046,
    1.5418, 0.1618, 1.0190, 1.9395, 0.1100, 0.2900, 2.2700, 0.2315,
    2.9898, 0.5100, 0.6000, 0.0000, 0.5000,
]

FSRS6_DEFAULTS = [
    0.2120, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.0010,
    1.8722, 0.1666, 0.7960, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014,
    1.8729, 0.5425, 0.0912, 0.0658, 0.1542,
]

# Official FSRS-6 parameter lower / upper bounds (open-spaced-repetition)
BOUNDS = [
    (0.01, 100.0),   # w0:  S0(Again)
    (0.01, 100.0),   # w1:  S0(Hard)
    (0.01, 100.0),   # w2:  S0(Good)
    (0.01, 100.0),   # w3:  S0(Easy)
    (1.00, 10.0),    # w4:  D0 baseline
    (0.001, 4.0),    # w5:  D0 grade slope
    (0.001, 4.0),    # w6:  delta D step
    (0.001, 0.75),   # w7:  mean reversion weight
    (0.00, 4.5),     # w8:  recall S exp factor
    (0.00, 0.8),     # w9:  recall S damping exponent
    (0.001, 3.5),    # w10: recall R exponent
    (0.001, 5.0),    # w11: forget S factor
    (0.001, 0.25),   # w12: forget D exponent
    (0.001, 0.9),    # w13: forget S exponent
    (0.00, 4.0),     # w14: forget R exponent
    (0.00, 1.0),     # w15: hard penalty
    (1.00, 6.0),     # w16: easy bonus
    (0.00, 2.0),     # w17: same-day factor
    (0.00, 2.0),     # w18: same-day shift
    (0.00, 0.8),     # w19: same-day S damping
    (0.10, 0.8),     # w20: forgetting curve decay
]


def sm2_to_rating(score: int) -> int:
    if score <= 1:
        return 1
    if score == 2:
        return 2
    if score <= 4:
        return 3
    return 4


def load_sequences(db_path: str, max_len: int = 64):
    """
    Load per-note review histories from `reps` as padded tensors:
      - ratings: [N, L] int64 in {0 (pad), 1, 2, 3, 4}
      - delta_t: [N, L] float32 days since previous review (0 for first rep)
      - same_day: [N, L] bool (elapsed < 0.5 day and step > 0)
      - labels: [N, L] float32 (1.0 if rating >= 2 else 0.0)
      - eval_mask: [N, L] bool (True for long-term reviews step > 0 with delta_t >= 1.0)
    """
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    cur = conn.cursor()
    by_note = defaultdict(list)
    for note_id, score, ts in cur.execute(
        "SELECT note_id, score, time_stamp FROM reps WHERE time_stamp > 0 ORDER BY note_id, time_stamp ASC"
    ):
        by_note[note_id].append((sm2_to_rating(int(score)), int(ts)))
    conn.close()

    seqs = []
    for note_id, hist in by_note.items():
        if len(hist) < 2:
            continue
        hist = hist[:max_len]
        ratings = []
        dts = []
        same_day = []
        prev_ts = None
        for idx, (r, ts) in enumerate(hist):
            if idx == 0:
                dt = 0.0
                sd = False
            else:
                raw_days = max(0.0, (ts - prev_ts) / 86_400_000.0)
                sd = raw_days < 0.5
                dt = 0.0 if sd else max(1.0, round(raw_days))
            ratings.append(r)
            dts.append(dt)
            same_day.append(sd)
            prev_ts = ts
        seqs.append((note_id, ratings, dts, same_day))

    n = len(seqs)
    L = max(len(s[1]) for s in seqs)
    ratings_t = np.zeros((n, L), dtype=np.int64)
    dts_t = np.zeros((n, L), dtype=np.float32)
    sd_t = np.zeros((n, L), dtype=np.bool_)
    labels_t = np.zeros((n, L), dtype=np.float32)
    eval_mask = np.zeros((n, L), dtype=np.bool_)
    note_ids = np.zeros(n, dtype=np.int64)

    for i, (nid, rs, ds, sds) in enumerate(seqs):
        note_ids[i] = nid
        k = len(rs)
        ratings_t[i, :k] = rs
        dts_t[i, :k] = ds
        sd_t[i, :k] = sds
        labels_t[i, :k] = [1.0 if r >= 2 else 0.0 for r in rs]
        # Evaluate on long-term reviews (step >= 1, not same-day)
        for j in range(1, k):
            if not sds[j] and ds[j] >= 1.0:
                eval_mask[i, j] = True

    return (
        note_ids,
        torch.from_numpy(ratings_t),
        torch.from_numpy(dts_t),
        torch.from_numpy(sd_t),
        torch.from_numpy(labels_t),
        torch.from_numpy(eval_mask),
    )


def forward_fsrs6(w: torch.Tensor, ratings: torch.Tensor, dts: torch.Tensor, same_day: torch.Tensor):
    """
    Vectorized FSRS-6 forward pass across [B, L] review sequences.
    Returns predicted retrievability `preds` [B, L] before each review step.
    """
    B, L = ratings.shape
    device = w.device

    decay = -w[20]
    factor = torch.pow(torch.tensor(0.9, device=device), 1.0 / decay) - 1.0

    # Initial state after step 0
    r0 = ratings[:, 0]
    w_init_s = w[:4]
    S = w_init_s[r0 - 1].clamp(min=0.01)
    D = (w[4] - torch.exp(w[5] * (r0.float() - 1.0)) + 1.0).clamp(1.0, 10.0)
    d0_easy = (w[4] - torch.exp(w[5] * 3.0) + 1.0).clamp(1.0, 10.0)

    preds = torch.full((B, L), 0.9, device=device)

    for j in range(1, L):
        rj = ratings[:, j]
        active = rj > 0
        if not active.any():
            break
        dt = dts[:, j]
        sd = same_day[:, j]

        # Retrievability before review j
        R = torch.pow(1.0 + factor * dt / S.clamp(min=0.01), decay).clamp(1e-6, 1.0 - 1e-6)
        preds[:, j] = R

        # Difficulty update (FSRS-6 linear damping + mean reversion toward D_0(Easy))
        delta_d = -w[6] * (rj.float() - 3.0)
        d_damped = D + delta_d * (10.0 - D) / 9.0
        next_D = (w[7] * d0_easy + (1.0 - w[7]) * d_damped).clamp(1.0, 10.0)

        # Same-day stability update
        s_sd = S * torch.exp(w[17] * (rj.float() - 3.0 + w[18])) * torch.pow(S.clamp(min=0.01), -w[19])
        s_sd = torch.where(rj >= 3, torch.maximum(s_sd, S), s_sd)

        # Long-term recall stability update
        hard_pen = torch.where(rj == 2, w[15], torch.ones_like(S))
        easy_bon = torch.where(rj == 4, w[16], torch.ones_like(S))
        s_rec = S * (
            1.0
            + torch.exp(w[8])
            * (11.0 - D)
            * torch.pow(S.clamp(min=0.01), -w[9])
            * (torch.exp((1.0 - R) * w[10]) - 1.0)
            * hard_pen
            * easy_bon
        )

        # Long-term forget stability update
        s_fgt = (
            w[11]
            * torch.pow(D, -w[12])
            * (torch.pow(S.clamp(min=0.01) + 1.0, w[13]) - 1.0)
            * torch.exp((1.0 - R) * w[14])
        )
        s_fgt = torch.minimum(s_fgt, S)

        s_lt = torch.where(rj == 1, s_fgt, s_rec)
        next_S = torch.where(sd, s_sd, s_lt).clamp(min=0.01, max=36500.0)

        S = torch.where(active, next_S, S)
        D = torch.where(active, next_D, D)

    return preds


def evaluate(w_list, ratings, dts, same_day, labels, mask):
    with torch.no_grad():
        w = torch.tensor(w_list, dtype=torch.float32)
        preds = forward_fsrs6(w, ratings, dts, same_day)
        p = preds[mask].numpy()
        y = labels[mask].numpy()
        eps = 1e-6
        p_c = np.clip(p, eps, 1.0 - eps)
        logloss = float(-np.mean(y * np.log(p_c) + (1.0 - y) * np.log(1.0 - p_c)))
        brier = float(np.mean((p - y) ** 2))
        # Calibration RMSE across 20 equal-width bins
        edges = np.linspace(0.0, 1.0, 21)
        sq_err = 0.0
        total = len(y)
        for lo, hi in zip(edges[:-1], edges[1:]):
            idx = (p >= lo) & (p < hi if hi < 1.0 else p <= hi)
            cnt = int(np.sum(idx))
            if cnt > 0:
                sq_err += cnt * ((float(np.mean(p[idx])) - float(np.mean(y[idx]))) ** 2)
        rmse_bins = math.sqrt(sq_err / total)
        return {
            "n_reviews": int(total),
            "logloss": round(logloss, 5),
            "brier": round(brier, 5),
            "rmse_bins": round(rmse_bins, 5),
            "mean_pred": round(float(np.mean(p)), 4),
            "mean_actual": round(float(np.mean(y)), 4),
        }


def clamp_params_(w: torch.Tensor):
    with torch.no_grad():
        for i, (lo, hi) in enumerate(BOUNDS):
            w[i].clamp_(lo, hi)
        # Keep monotonic S0: Again <= Hard <= Good <= Easy
        w[1].clamp_(min=float(w[0]))
        w[2].clamp_(min=float(w[1]))
        w[3].clamp_(min=float(w[2]))


def fit_fsrs6(ratings, dts, same_day, labels, mask, epochs: int = 80, lr: float = 0.04, l2_prior: float = 1e-4):
    w = torch.tensor(FSRS6_DEFAULTS, dtype=torch.float32, requires_grad=True)
    prior = torch.tensor(FSRS6_DEFAULTS, dtype=torch.float32)
    opt = torch.optim.Adam([w], lr=lr)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, T_max=epochs, eta_min=0.002)

    best_loss = float("inf")
    best_w = None

    for epoch in range(epochs):
        opt.zero_grad()
        preds = forward_fsrs6(w, ratings, dts, same_day)
        p = preds[mask]
        y = labels[mask]
        bce = torch.nn.functional.binary_cross_entropy(p, y)
        # Gentle prior regularization toward FSRS-6 defaults (especially helpful for rarely-used Hard/Easy weights)
        reg = l2_prior * torch.mean(((w - prior) / (prior.abs() + 0.5)) ** 2)
        loss = bce + reg
        loss.backward()
        torch.nn.utils.clip_grad_norm_([w], 2.0)
        opt.step()
        clamp_params_(w)
        sched.step()

        val = float(bce.item())
        if val < best_loss:
            best_loss = val
            best_w = w.detach().clone()

    return [round(float(x), 4) for x in best_w.tolist()]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", required=True)
    ap.add_argument("--epochs", type=int, default=80)
    ap.add_argument("--out-json", default=None)
    args = ap.parse_args()

    note_ids, ratings, dts, sd, labels, mask = load_sequences(args.db)
    # Deterministic 80/20 card-level split
    val_sel = (note_ids % 5) == 0
    tr_sel = ~val_sel

    print(f"Loaded {len(note_ids)} note sequences; total long-term eval reviews = {int(mask.sum())}")
    print(f"  Train notes={int(tr_sel.sum())} ({int(mask[tr_sel].sum())} reviews), Val notes={int(val_sel.sum())} ({int(mask[val_sel].sum())} reviews)")

    res_fsrs5 = evaluate(FSRS5_DEFAULTS, ratings[val_sel], dts[val_sel], sd[val_sel], labels[val_sel], mask[val_sel])
    res_fsrs6_def = evaluate(FSRS6_DEFAULTS, ratings[val_sel], dts[val_sel], sd[val_sel], labels[val_sel], mask[val_sel])
    print("Val FSRS-5 defaults :", res_fsrs5)
    print("Val FSRS-6 defaults :", res_fsrs6_def)

    fitted_val = fit_fsrs6(ratings[tr_sel], dts[tr_sel], sd[tr_sel], labels[tr_sel], mask[tr_sel], epochs=args.epochs)
    res_fitted_val = evaluate(fitted_val, ratings[val_sel], dts[val_sel], sd[val_sel], labels[val_sel], mask[val_sel])
    print("Val FSRS-6 personal :", res_fitted_val)

    # Final refit on 100% of reviews for production weights
    fitted_all = fit_fsrs6(ratings, dts, sd, labels, mask, epochs=args.epochs)
    print("Fitted 21 weights (100% data):", fitted_all)

    out = {
        "val_fsrs5_defaults": res_fsrs5,
        "val_fsrs6_defaults": res_fsrs6_def,
        "val_fsrs6_personal": res_fitted_val,
        "weights_fsrs6_personal": fitted_all,
    }
    if args.out_json:
        with open(args.out_json, "w") as f:
            json.dump(out, f, indent=2)
        print("Saved:", args.out_json)


if __name__ == "__main__":
    main()
