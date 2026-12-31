package com.md.provider;

import android.net.Uri;

import com.md.NotesProvider;

public class AbstractNote {

	/**
	 * The content:// style URL for this table
	 */
	public static final Uri CONTENT_URI = Uri.parse("content://"
			+ NotesProvider.AUTHORITY + "/notes");
	/**
	 * The MIME type of {@link #CONTENT_URI} providing a directory of notes.
	 */
	public static final String CONTENT_TYPE = "vnd.android.cursor.dir/vnd.google.note";
	/**
	 * The default sort order for this table
	 */
	public static final String DEFAULT_SORT_ORDER = Note._ID + " ASC";
	/**
	 * The MIME type of a {@link #CONTENT_URI} sub-directory of a single note.
	 */
	public static final String CONTENT_ITEM_TYPE = "vnd.android.cursor.item/vnd.google.note";
	/**
	 * The title of the note
	 * <P>
	 * Type: TEXT
	 * </P>
	 */
	public static final String GRADE = "grade";
	public static final String QUESTION = "question";
	public static final String ANSWER = "answer";
	public static final String CATEGORY = "category";
	public static final String UNSEEN = "unseen";
	public static final String EASINESS = "easiness";
	public static final String ACQ_REPS = "acq_reps";
	public static final String RET_REPS = "ret_reps";
	public static final String LAPSES = "lapses";
	public static final String ACQ_REPS_SINCE_LAPSE = "acq_reps_since_lapse";
	public static final String RET_REPS_SINCE_LAPSE = "ret_reps_since_lapse";
	public static final String LAST_REP = "last_rep";
	public static final String NEXT_REP = "next_rep";
	public static final String PRIORITY = "priority";
	public static final String MARKED = "marked";
	public static final String FSRS_STABILITY = "fsrs_stability";
	public static final String FSRS_DIFFICULTY = "fsrs_difficulty";
	public static final String FSRS_STATE = "fsrs_state";
	public static final String QUESTION_TRANSCRIPT = "question_transcript";
	public static final String ANSWER_TRANSCRIPT = "answer_transcript";
	public static final String QUESTION_TRANSCRIPT_CONFIDENCE = "question_transcript_confidence";
	public static final String ANSWER_TRANSCRIPT_CONFIDENCE = "answer_transcript_confidence";
	public static final String QUESTION_TRANSCRIPT_ATTEMPTED = "question_transcript_attempted";
	public static final String ANSWER_TRANSCRIPT_ATTEMPTED = "answer_transcript_attempted";
	public static final String QUESTION_TRANSCRIPT_FAIL_COUNT = "question_transcript_fail_count";
	public static final String ANSWER_TRANSCRIPT_FAIL_COUNT = "answer_transcript_fail_count";
	public static final String QUESTION_TRANSCRIPT_GENERATED_AT = "question_transcript_generated_at";
	public static final String ANSWER_TRANSCRIPT_GENERATED_AT = "answer_transcript_generated_at";
	public static final String QUESTION_TRANSCRIPT_MODEL = "question_transcript_model";
	public static final String ANSWER_TRANSCRIPT_MODEL = "answer_transcript_model";
	public static final String QUESTION_AUDIO_UPDATED_AT = "question_audio_updated_at";
	public static final String ANSWER_AUDIO_UPDATED_AT = "answer_audio_updated_at";
	public static final String AI_IS_DUBIOUS = "ai_is_dubious";
	public static final String AI_DUBIOUS_REASON = "ai_dubious_reason";
	public static final String AI_SUGGESTED_QUESTION = "ai_suggested_question";
	public static final String AI_SUGGESTED_ANSWER = "ai_suggested_answer";
	public static final String AI_SUGGESTION_STATUS = "ai_suggestion_status";
	public static final String USE_TTS_FOR_QUESTION = "use_tts_for_question";
	public static final String USE_TTS_FOR_ANSWER = "use_tts_for_answer";
	public static final String AI_REVIEWED_AT = "ai_reviewed_at";
	public static final String AI_REVIEW_MODEL = "ai_review_model";
	public static final String POSTPONED_AT = "postponed_at";
	/** Free-text reason the user gave when approving, editing, or dismissing a suggestion. */
	public static final String AI_FEEDBACK = "ai_feedback";
	/** The AI's suggestion as first staged, kept so later user edits can be compared against it. */
	public static final String AI_ORIGINAL_SUGGESTED_QUESTION = "ai_original_suggested_question";
	public static final String AI_ORIGINAL_SUGGESTED_ANSWER = "ai_original_suggested_answer";
	/** When the user last approved, edited, or dismissed the suggestion (epoch ms). */
	public static final String AI_DECIDED_AT = "ai_decided_at";
	/** When the user marked this note during practice for Antigravity review (epoch ms, 0 = not marked). */
	public static final String MARKED_FOR_REVIEW_AT = "marked_for_review_at";
	/** Optional subtle on-demand retrieval hint shown/spoken only when the learner taps Hint. */
	public static final String AI_HINT = "ai_hint";
	/** Optional .m4a filename (under AudioMemo) of a voice feedback memo recorded for Antigravity sync. */
	public static final String AI_FEEDBACK_AUDIO = "ai_feedback_audio";
	/** Transcript of {@link #AI_FEEDBACK_AUDIO}, populated on sync or review. */
	public static final String AI_FEEDBACK_AUDIO_TRANSCRIPT = "ai_feedback_audio_transcript";
	/** Optional single BCP-47 TTS locale tag for the Question side (e.g. "es", "ja", "fr"); blank/null = default English. */
	public static final String QUESTION_LOCALE = "question_locale";
	/** Optional single BCP-47 TTS locale tag for the Answer side (e.g. "es", "ja", "fr"); blank/null = default English. */
	public static final String ANSWER_LOCALE = "answer_locale";
	/** Optional TTS-friendly spoken representation for the Question side when visual text contains symbols/code. */
	public static final String QUESTION_TTS_TEXT = "question_tts_text";
	/** Optional TTS-friendly spoken representation for the Answer side when visual text contains symbols/code. */
	public static final String ANSWER_TTS_TEXT = "answer_tts_text";

	public static final int AI_STATUS_NONE = 0;
	public static final int AI_STATUS_PENDING = 1;
	public static final int AI_STATUS_APPROVED = 2;
	public static final int AI_STATUS_DISMISSED = 3;

	protected int grade;

	// TODO did you ever do the population of one of these from the database.

	protected int id;

	public int getId() {
		return id;
	}

	public void setId(int id) {
		this.id = id;
	}

	protected String question;
	protected String answer;
	protected String questionTranscript;
	protected String answerTranscript;
	protected float questionTranscriptConfidence;
	protected float answerTranscriptConfidence;
	protected long questionTranscriptAttempted;
	protected long answerTranscriptAttempted;
	protected int questionTranscriptFailCount;
	protected int answerTranscriptFailCount;
	protected long questionTranscriptGeneratedAt;
	protected long answerTranscriptGeneratedAt;
	protected String questionTranscriptModel;
	protected String answerTranscriptModel;
	protected long questionAudioUpdatedAt;
	protected long answerAudioUpdatedAt;
	protected boolean aiIsDubious;
	protected String aiDubiousReason;
	protected String aiSuggestedQuestion;
	protected String aiSuggestedAnswer;
	protected int aiSuggestionStatus;
	protected boolean useTtsForQuestion;
	protected boolean useTtsForAnswer;
	protected long aiReviewedAt;
	protected String aiReviewModel;
	protected long postponedAt;
	protected String aiFeedback;
	protected String aiOriginalSuggestedQuestion;
	protected String aiOriginalSuggestedAnswer;
	protected long aiDecidedAt;
	protected long markedForReviewAt;
	protected String aiHint;
	protected String aiFeedbackAudio;
	protected String aiFeedbackAudioTranscript;
	protected String questionLocale;
	protected String answerLocale;
	protected String questionTtsText;
	protected String answerTtsText;

	public long getMarkedForReviewAt() {
		return markedForReviewAt;
	}

	public void setMarkedForReviewAt(long markedForReviewAt) {
		this.markedForReviewAt = markedForReviewAt;
	}

	public boolean isMarkedForReview() {
		return markedForReviewAt > 0L;
	}

	public String getAiHint() {
		return aiHint;
	}

	public void setAiHint(String aiHint) {
		this.aiHint = aiHint;
	}

	public boolean hasAiHint() {
		return aiHint != null && !aiHint.trim().isEmpty();
	}

	public String getAiFeedbackAudio() {
		return aiFeedbackAudio;
	}

	public void setAiFeedbackAudio(String aiFeedbackAudio) {
		this.aiFeedbackAudio = aiFeedbackAudio;
	}

	public boolean hasAiFeedbackAudio() {
		return aiFeedbackAudio != null && !aiFeedbackAudio.trim().isEmpty();
	}

	public String getAiFeedbackAudioTranscript() {
		return aiFeedbackAudioTranscript;
	}

	public void setAiFeedbackAudioTranscript(String aiFeedbackAudioTranscript) {
		this.aiFeedbackAudioTranscript = aiFeedbackAudioTranscript;
	}

	public String getQuestionLocale() {
		return questionLocale;
	}

	public void setQuestionLocale(String questionLocale) {
		this.questionLocale = questionLocale;
	}

	public String getAnswerLocale() {
		return answerLocale;
	}

	public void setAnswerLocale(String answerLocale) {
		this.answerLocale = answerLocale;
	}

	public String getQuestionTtsText() {
		return questionTtsText;
	}

	public void setQuestionTtsText(String questionTtsText) {
		this.questionTtsText = questionTtsText;
	}

	public String getAnswerTtsText() {
		return answerTtsText;
	}

	public void setAnswerTtsText(String answerTtsText) {
		this.answerTtsText = answerTtsText;
	}

	public String getAiFeedback() {
		return aiFeedback;
	}

	public void setAiFeedback(String aiFeedback) {
		this.aiFeedback = aiFeedback;
	}

	public String getAiOriginalSuggestedQuestion() {
		return aiOriginalSuggestedQuestion;
	}

	public void setAiOriginalSuggestedQuestion(String aiOriginalSuggestedQuestion) {
		this.aiOriginalSuggestedQuestion = aiOriginalSuggestedQuestion;
	}

	public String getAiOriginalSuggestedAnswer() {
		return aiOriginalSuggestedAnswer;
	}

	public void setAiOriginalSuggestedAnswer(String aiOriginalSuggestedAnswer) {
		this.aiOriginalSuggestedAnswer = aiOriginalSuggestedAnswer;
	}

	public long getAiDecidedAt() {
		return aiDecidedAt;
	}

	public void setAiDecidedAt(long aiDecidedAt) {
		this.aiDecidedAt = aiDecidedAt;
	}

	protected int categoryAkaDeckId;
	protected boolean unseen;
	protected boolean marked;

	public boolean isMarked() {
		return marked;
	}

	public void setMarked(boolean marked) {
		this.marked = marked;
	}

	protected float easiness;

	public void setLast_rep(int last_rep) {
		this.last_rep = last_rep;
	}

	public int getGrade() {
		return grade;
	}

	public void setGrade(int grade) {
		this.grade = grade;
	}

	public String getQuestion() {
		return question;
	}

	public void setQuestion(String question) {
		this.question = question;
	}

	public String getAnswer() {
		return answer;
	}

	public void setAnswer(String answer) {
		this.answer = answer;
	}

	public String getQuestionTranscript() {
		return questionTranscript;
	}

	public void setQuestionTranscript(String questionTranscript) {
		this.questionTranscript = questionTranscript;
	}

	public String getAnswerTranscript() {
		return answerTranscript;
	}

	public void setAnswerTranscript(String answerTranscript) {
		this.answerTranscript = answerTranscript;
	}

	public float getQuestionTranscriptConfidence() {
		return questionTranscriptConfidence;
	}

	public void setQuestionTranscriptConfidence(float questionTranscriptConfidence) {
		this.questionTranscriptConfidence = questionTranscriptConfidence;
	}

	public float getAnswerTranscriptConfidence() {
		return answerTranscriptConfidence;
	}

	public void setAnswerTranscriptConfidence(float answerTranscriptConfidence) {
		this.answerTranscriptConfidence = answerTranscriptConfidence;
	}

	public long getQuestionTranscriptAttempted() {
		return questionTranscriptAttempted;
	}

	public void setQuestionTranscriptAttempted(long questionTranscriptAttempted) {
		this.questionTranscriptAttempted = questionTranscriptAttempted;
	}

	public long getAnswerTranscriptAttempted() {
		return answerTranscriptAttempted;
	}

	public void setAnswerTranscriptAttempted(long answerTranscriptAttempted) {
		this.answerTranscriptAttempted = answerTranscriptAttempted;
	}

	public int getQuestionTranscriptFailCount() {
		return questionTranscriptFailCount;
	}

	public void setQuestionTranscriptFailCount(int questionTranscriptFailCount) {
		this.questionTranscriptFailCount = questionTranscriptFailCount;
	}

	public int getAnswerTranscriptFailCount() {
		return answerTranscriptFailCount;
	}

	public void setAnswerTranscriptFailCount(int answerTranscriptFailCount) {
		this.answerTranscriptFailCount = answerTranscriptFailCount;
	}

	public long getQuestionTranscriptGeneratedAt() {
		return questionTranscriptGeneratedAt;
	}

	public void setQuestionTranscriptGeneratedAt(long questionTranscriptGeneratedAt) {
		this.questionTranscriptGeneratedAt = questionTranscriptGeneratedAt;
	}

	public long getAnswerTranscriptGeneratedAt() {
		return answerTranscriptGeneratedAt;
	}

	public void setAnswerTranscriptGeneratedAt(long answerTranscriptGeneratedAt) {
		this.answerTranscriptGeneratedAt = answerTranscriptGeneratedAt;
	}

	public String getQuestionTranscriptModel() {
		return questionTranscriptModel;
	}

	public void setQuestionTranscriptModel(String questionTranscriptModel) {
		this.questionTranscriptModel = questionTranscriptModel;
	}

	public String getAnswerTranscriptModel() {
		return answerTranscriptModel;
	}

	public void setAnswerTranscriptModel(String answerTranscriptModel) {
		this.answerTranscriptModel = answerTranscriptModel;
	}

	public long getQuestionAudioUpdatedAt() {
		return questionAudioUpdatedAt;
	}

	public void setQuestionAudioUpdatedAt(long questionAudioUpdatedAt) {
		this.questionAudioUpdatedAt = questionAudioUpdatedAt;
	}

	public long getAnswerAudioUpdatedAt() {
		return answerAudioUpdatedAt;
	}

	public void setAnswerAudioUpdatedAt(long answerAudioUpdatedAt) {
		this.answerAudioUpdatedAt = answerAudioUpdatedAt;
	}

	public boolean isAiIsDubious() {
		return aiIsDubious;
	}

	public void setAiIsDubious(boolean aiIsDubious) {
		this.aiIsDubious = aiIsDubious;
	}

	public String getAiDubiousReason() {
		return aiDubiousReason;
	}

	public void setAiDubiousReason(String aiDubiousReason) {
		this.aiDubiousReason = aiDubiousReason;
	}

	public String getAiSuggestedQuestion() {
		return aiSuggestedQuestion;
	}

	public void setAiSuggestedQuestion(String aiSuggestedQuestion) {
		this.aiSuggestedQuestion = aiSuggestedQuestion;
	}

	public String getAiSuggestedAnswer() {
		return aiSuggestedAnswer;
	}

	public void setAiSuggestedAnswer(String aiSuggestedAnswer) {
		this.aiSuggestedAnswer = aiSuggestedAnswer;
	}

	public int getAiSuggestionStatus() {
		return aiSuggestionStatus;
	}

	public void setAiSuggestionStatus(int aiSuggestionStatus) {
		this.aiSuggestionStatus = aiSuggestionStatus;
	}

	public boolean isUseTtsForQuestion() {
		return useTtsForQuestion;
	}

	public void setUseTtsForQuestion(boolean useTtsForQuestion) {
		this.useTtsForQuestion = useTtsForQuestion;
	}

	public boolean isUseTtsForAnswer() {
		return useTtsForAnswer;
	}

	public void setUseTtsForAnswer(boolean useTtsForAnswer) {
		this.useTtsForAnswer = useTtsForAnswer;
	}

	public long getAiReviewedAt() {
		return aiReviewedAt;
	}

	public void setAiReviewedAt(long aiReviewedAt) {
		this.aiReviewedAt = aiReviewedAt;
	}

	public String getAiReviewModel() {
		return aiReviewModel;
	}

	public void setAiReviewModel(String aiReviewModel) {
		this.aiReviewModel = aiReviewModel;
	}

	public long getPostponedAt() {
		return postponedAt;
	}

	public void setPostponedAt(long postponedAt) {
		this.postponedAt = postponedAt;
	}

	private boolean shouldUseSuggestedQuestion() {
		return aiSuggestionStatus == AI_STATUS_APPROVED
				|| (aiSuggestionStatus == AI_STATUS_NONE && useTtsForQuestion);
	}

	private boolean shouldUseSuggestedAnswer() {
		return aiSuggestionStatus == AI_STATUS_APPROVED
				|| (aiSuggestionStatus == AI_STATUS_NONE && useTtsForAnswer);
	}

	public String getEffectiveQuestionText() {
		if (shouldUseSuggestedQuestion() && aiSuggestedQuestion != null && !aiSuggestedQuestion.trim().isEmpty()) {
			return aiSuggestedQuestion;
		}
		return questionTranscript;
	}

	public String getEffectiveAnswerText() {
		if (shouldUseSuggestedAnswer() && aiSuggestedAnswer != null && !aiSuggestedAnswer.trim().isEmpty()) {
			return aiSuggestedAnswer;
		}
		return answerTranscript;
	}

	public String getEffectiveQuestionTtsOverride() {
		if (!shouldUseSuggestedQuestion() || questionTtsText == null) {
			return null;
		}
		String trimmed = questionTtsText.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		String visual = getEffectiveQuestionText();
		if (visual != null && trimmed.equals(visual.trim())) {
			return null;
		}
		return trimmed;
	}

	public String getEffectiveAnswerTtsOverride() {
		if (!shouldUseSuggestedAnswer() || answerTtsText == null) {
			return null;
		}
		String trimmed = answerTtsText.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		String visual = getEffectiveAnswerText();
		if (visual != null && trimmed.equals(visual.trim())) {
			return null;
		}
		return trimmed;
	}

	public String getEffectiveQuestionTtsText() {
		String override = getEffectiveQuestionTtsOverride();
		if (override != null) {
			return override;
		}
		return getEffectiveQuestionText();
	}

	public String getEffectiveAnswerTtsText() {
		String override = getEffectiveAnswerTtsOverride();
		if (override != null) {
			return override;
		}
		return getEffectiveAnswerText();
	}

	public int getCategoryAkaDeckId() {
		return categoryAkaDeckId;
	}

	public void setCategoryAkaDeckId(int categoryAkaDeckId) {
		this.categoryAkaDeckId = categoryAkaDeckId;
	}

	public boolean isUnseen() {
		return unseen;
	}

	public void setUnseen(boolean unseen) {
		this.unseen = unseen;
	}

	public float getEasiness() {
		return easiness;
	}

	public void setEasiness(float easiness) {
		this.easiness = easiness;
	}

	public int getAcq_reps() {
		return acq_reps;
	}

	public void setAcq_reps(int acq_reps) {
		this.acq_reps = acq_reps;
	}

	public int getRet_reps() {
		return ret_reps;
	}

	public void setRet_reps(int ret_reps) {
		this.ret_reps = ret_reps;
	}

	public int getLapses() {
		return lapses;
	}

	public void setLapses(int lapses) {
		this.lapses = lapses;
	}

	public int getAcq_reps_since_lapse() {
		return acq_reps_since_lapse;
	}

	public void setAcq_reps_since_lapse(int acq_reps_since_lapse) {
		this.acq_reps_since_lapse = acq_reps_since_lapse;
	}

	public int getRet_reps_since_lapse() {
		return ret_reps_since_lapse;
	}

	public void setRet_reps_since_lapse(int ret_reps_since_lapse) {
		this.ret_reps_since_lapse = ret_reps_since_lapse;
	}

	public int getLast_rep() {
		return last_rep;
	}

	public void setLast_reps(int last_rep) {
		this.last_rep = last_rep;
	}

	public int getNext_rep() {
		return next_rep;
	}

	public int interval() {
		return getNext_rep() - getLast_rep();
	}

	public void setNext_rep(int next_rep) {
		this.next_rep = next_rep;
	}

	protected int acq_reps;
	protected int ret_reps;
	protected int lapses;
	protected int acq_reps_since_lapse;
	protected int ret_reps_since_lapse;
	protected int last_rep;
	protected int next_rep;
	// This is mostly used for tasks. Starts at 100 and can be decreased via 6
	// presses.
	public int priority;

	// FSRS fields. -1 means not yet migrated.
	protected float fsrsStability = -1f;
	protected float fsrsDifficulty = -1f;
	// 0=New, 1=Learning, 2=Review, 3=Relearning
	protected int fsrsState = 0;

	public float getFsrsStability() {
		return fsrsStability;
	}

	public void setFsrsStability(float fsrsStability) {
		this.fsrsStability = fsrsStability;
	}

	public float getFsrsDifficulty() {
		return fsrsDifficulty;
	}

	public void setFsrsDifficulty(float fsrsDifficulty) {
		this.fsrsDifficulty = fsrsDifficulty;
	}

	public int getFsrsState() {
		return fsrsState;
	}

	public void setFsrsState(int fsrsState) {
		this.fsrsState = fsrsState;
	}

	public boolean isFsrsMigrated() {
		return fsrsStability >= 0;
	}

	public AbstractNote() {
		super();
	}

}