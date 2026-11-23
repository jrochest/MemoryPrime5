import CoreMedia
import Foundation
import SoundAnalysis

final class MusicCollector: NSObject, SNResultsObserving {
    var maxByLabel: [String: Double] = [:]
    var musicWindowCount = 0
    var musicDominantWindowCount = 0
    var speechWindowCount = 0
    var sumMusic = 0.0
    var sumSpeech = 0.0
    var totalWindows = 0
    var error: Error?

    static let musicLabels: Set<String> = [
        "music", "singing", "musical_instrument", "guitar", "electric_guitar",
        "acoustic_guitar", "bass_guitar", "piano", "drum", "drum_kit", "percussion",
        "synthesizer", "brass_instrument", "bowed_string_instrument", "rock_music",
        "pop_music", "hip_hop_music", "jazz", "classical_music", "electronic_music",
        "funk", "soul_music", "rhythm_and_blues", "punk_rock", "reggae", "disco",
        "country", "folk_music", "blues", "humming", "choir_singing", "rapping",
        "background_music", "soundtrack_music", "vocal_music", "organ",
        "keyboard_musical", "plucked_string_instrument", "wind_instrument",
        "whistling"
    ]

    static let vocalMusicLabels: Set<String> = [
        "singing", "humming", "choir_singing", "whistling", "vocal_music"
    ]

    func request(_ request: SNRequest, didProduce result: SNResult) {
        guard let res = result as? SNClassificationResult else { return }
        totalWindows += 1
        var windowMusic = 0.0
        var windowSpeech = 0.0
        for c in res.classifications where c.confidence >= 0.05 {
            let prev = maxByLabel[c.identifier] ?? 0.0
            if c.confidence > prev { maxByLabel[c.identifier] = c.confidence }
            if MusicCollector.musicLabels.contains(c.identifier) {
                windowMusic = max(windowMusic, c.confidence)
            }
            if c.identifier == "speech" {
                windowSpeech = max(windowSpeech, c.confidence)
            }
        }
        sumMusic += windowMusic
        sumSpeech += windowSpeech
        if windowMusic >= 0.35 { musicWindowCount += 1 }
        if windowSpeech >= 0.50 { speechWindowCount += 1 }
        if windowMusic >= 0.35 && windowMusic > windowSpeech {
            musicDominantWindowCount += 1
        }
    }

    func request(_ request: SNRequest, didFailWithError error: Error) {
        self.error = error
    }
}

func analyzeFile(_ path: String) -> [String: Any] {
    let url = URL(fileURLWithPath: path)
    do {
        let analyzer = try SNAudioFileAnalyzer(url: url)
        let req = try SNClassifySoundRequest(classifierIdentifier: .version1)
        req.windowDuration = CMTimeMakeWithSeconds(1.0, preferredTimescale: 44100)
        req.overlapFactor = 0.5
        let col = MusicCollector()
        try analyzer.add(req, withObserver: col)
        analyzer.analyze()

        let topMusic = col.maxByLabel
            .filter { MusicCollector.musicLabels.contains($0.key) }
            .sorted { $0.value > $1.value }
            .prefix(4)
            .map { ["label": $0.key, "conf": round($0.value * 1000) / 1000] }
        let maxMusic = col.maxByLabel
            .filter { MusicCollector.musicLabels.contains($0.key) }
            .values.max() ?? 0.0
        let maxVocalMusic = col.maxByLabel
            .filter { MusicCollector.vocalMusicLabels.contains($0.key) }
            .values.max() ?? 0.0
        let maxSpeech = col.maxByLabel["speech"] ?? 0.0
        let w = max(1, col.totalWindows)
        let musicRatio = Double(col.musicWindowCount) / Double(w)
        let domRatio = Double(col.musicDominantWindowCount) / Double(w)
        let meanMusic = col.sumMusic / Double(w)
        let meanSpeech = col.sumSpeech / Double(w)

        // Two-tier music classification calibrated against 1,215 real Memory Prime recordings:
        // - "high": foreground music, instrumental riff, or sung/hummed melody (keep original audio!).
        // - "medium": substantial music present alongside foreground speech (e.g. spoken question
        //   recorded with loud background radio — flag for reviewer inspection without auto-locking).
        let isHighMusic =
            (domRatio >= 0.50 && maxMusic >= 0.50 && maxSpeech < 0.65) ||
            (maxMusic >= 0.85 && domRatio >= 0.35) ||
            (maxVocalMusic >= 0.55 && musicRatio >= 0.45)

        let isMediumMusic = !isHighMusic && (
            (domRatio >= 0.50 && maxMusic >= 0.65) ||
            (musicRatio >= 0.70 && maxMusic >= 0.75)
        )

        let confidence = isHighMusic ? "high" : (isMediumMusic ? "medium" : "none")

        return [
            "path": path,
            "isMusic": isHighMusic || isMediumMusic,
            "confidence": confidence,
            "windows": col.totalWindows,
            "musicRatio": round(musicRatio * 1000) / 1000,
            "musicDominantRatio": round(domRatio * 1000) / 1000,
            "maxMusic": round(maxMusic * 1000) / 1000,
            "maxVocalMusic": round(maxVocalMusic * 1000) / 1000,
            "maxSpeech": round(maxSpeech * 1000) / 1000,
            "meanMusic": round(meanMusic * 1000) / 1000,
            "meanSpeech": round(meanSpeech * 1000) / 1000,
            "topMusic": topMusic,
            "error": col.error?.localizedDescription ?? ""
        ]
    } catch {
        return [
            "path": path,
            "isMusic": false,
            "confidence": "none",
            "error": error.localizedDescription
        ]
    }
}

var paths = Array(CommandLine.arguments.dropFirst())
if paths.isEmpty {
    while let line = readLine() {
        let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { paths.append(trimmed) }
    }
}

var results: [[String: Any]] = []
for p in paths {
    results.append(analyzeFile(p))
}
if let data = try? JSONSerialization.data(withJSONObject: results, options: []),
   let str = String(data: data, encoding: .utf8) {
    print(str)
}
