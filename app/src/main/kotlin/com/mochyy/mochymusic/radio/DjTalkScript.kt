// the dj's deeper presence inside a song: timed moments and persona lines for the middle, the late
// build-up and the outro, all pure so the schedule and wording can be unit-tested without Android

package com.mochyy.mochymusic.radio

enum class DjMomentKind { INTRO, MID, LATE, OUTRO }

data class TimedMoment(val kind: DjMomentKind, val fraction: Float)

/** How many times the dj steps into an announced song besides the opening line. */
enum class DjTalkDepth(
    val level: Int,
    val label: String,
    val summary: String,
    val extraMoments: List<TimedMoment>,
) {
    INTRO(1, "Chỉ mở đầu", "Một câu khi bài bắt đầu", emptyList()),
    BOOKENDS(2, "Đầu và cuối", "Mở đầu và chốt bài", listOf(TimedMoment(DjMomentKind.OUTRO, 0.88f))),
    MIDDLE(
        3,
        "Đầu, giữa, cuối",
        "Thêm một câu giữa bài và một câu chốt",
        listOf(TimedMoment(DjMomentKind.MID, 0.45f), TimedMoment(DjMomentKind.OUTRO, 0.88f)),
    ),
    THROUGHOUT(
        4,
        "Xuyên suốt bài",
        "Can thiệp nhiều lần từ đầu đến cuối",
        listOf(
            TimedMoment(DjMomentKind.MID, 0.28f),
            TimedMoment(DjMomentKind.LATE, 0.62f),
            TimedMoment(DjMomentKind.OUTRO, 0.88f),
        ),
    ),
    ;

    val allMoments: List<TimedMoment> get() = listOf(TimedMoment(DjMomentKind.INTRO, 0.06f)) + extraMoments

    companion object {
        fun of(level: Int): DjTalkDepth = entries.firstOrNull { it.level == level } ?: MIDDLE
    }
}

const val DjPreviewLine = "Xin chào, mình là DJ của đài bạn. Đây là giọng và cảm xúc mình sẽ dùng để đồng hành cùng bài hát."

/**
 * Extra moments that have become due by [positionMs] inside a song of [durationMs].
 * Very short tracks skip the extra lines so the DJ never talks over half the song.
 */
fun dueDjMoments(
    depth: DjTalkDepth,
    durationMs: Long,
    positionMs: Long,
    fired: Set<DjMomentKind>,
): List<DjMomentKind> {
    if (durationMs < MinDepthSongMs || positionMs < 0L) return emptyList()
    val progress = (positionMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0).toFloat()
    return depth.extraMoments
        .filter { it.kind !in fired && it.fraction <= progress }
        .map { it.kind }
}

private const val MinDepthSongMs = 45_000L

// long mixes/DJ sets (a 3-hour session is one "song" to the player) need time-based check-ins,
// not 28%/62%/88% of the whole track; only the deepest depth turns these on
const val LongTrackThresholdMs = 8 * 60_000L
const val LongTrackIntervalMs = 120_000L

/**
 * Next check-in position (ms) for a long track, or null when the timed cadence does not apply.
 * The first check-in lands at [intervalMs] in, then every [intervalMs] after that.
 */
fun dueLongTrackCheckIn(
    depth: DjTalkDepth,
    durationMs: Long,
    positionMs: Long,
    intervalMs: Long = LongTrackIntervalMs,
): Long? {
    if (depth != DjTalkDepth.THROUGHOUT) return null
    if (durationMs < LongTrackThresholdMs || positionMs < 0L || intervalMs <= 0L) return null
    return ((positionMs / intervalMs) + 1) * intervalMs
}

/** A line that fits the moment inside the song, not just the opening announcement. */
fun DjPersona.momentLine(
    kind: DjMomentKind,
    title: String,
    artist: String,
    bpm: Int?,
    nextTitle: String? = null,
): String {
    val name = if (artist.isBlank()) "“$title”" else "“$title” của $artist"
    return when (kind) {
        DjMomentKind.INTRO -> talkLine(title, artist, bpm)
        DjMomentKind.MID -> midLine(name)
        DjMomentKind.LATE -> lateLine(name)
        DjMomentKind.OUTRO -> outroLine(name, nextTitle)
    }
}

private fun DjPersona.midLine(name: String): String = when (this) {
    DjPersona.MOC -> listOf(
        "Đến đoạn này của $name, cứ thả lỏng vai thôi. Giai điệu đang dẫn mình đi đấy.",
        "Nghe kỹ chỗ này nhé — $name đang mở ra một khoảng rất êm.",
        "Đoạn giữa của $name đây. Chậm lại một chút cho nó thấm.",
    ).random()
    DjPersona.NEON -> listOf(
        "Đến đoạn này rồi! $name đang lên đúng nhịp, để loa gánh tiếp!",
        "Chỗ này là cao trào của $name! Không được ngồi yên đâu!",
        "$name đang bung ra kìa! Sàn nhạc vẫn thuộc về đài này!",
    ).random()
    DjPersona.MAI -> listOf(
        "Đoạn này của $name chậm lại rồi. Cứ để nó trôi trong đêm thôi.",
        "Nghe tiếng nhạc lắng lại ở $name... đúng lúc cần.",
        "$name khẽ xuống giọng ở đoạn này. Giữ nó thật gần nhé.",
    ).random()
    DjPersona.BUI -> listOf(
        "Đoạn này của $name lạ tai thật. Mình thích kiểu nó không đi theo lối quen.",
        "Đến chỗ hay nhất của $name rồi. Một bài hiếm đáng nghe đến cùng.",
        "Nghe cấu trúc của $name chỗ này xem — nó vừa lạ vừa khớp.",
    ).random()
}

private fun DjPersona.lateLine(name: String): String = when (this) {
    DjPersona.MOC -> listOf(
        "$name đang về gần cuối. Cứ nghe nốt cho trọn cái ấm.",
        "Đoạn cuối gần rồi. Mình để $name tự khép lại thật chậm.",
        "Còn một đoạn nữa thôi. $name đang giữ đúng cảm xúc từ đầu.",
    ).random()
    DjPersona.NEON -> listOf(
        "$name sắp hạ nhịp rồi — tranh thủ bung nốt đoạn này!",
        "Đây là đoạn tăng tốc cuối của $name! Giữ năng lượng nào!",
        "Sắp hết bài rồi! $name vẫn đang cháy đấy!",
    ).random()
    DjPersona.MAI -> listOf(
        "$name đang khép dần. Cứ để phần cuối lắng lại.",
        "Sắp hết rồi. Nghe nốt hơi thở cuối của $name nhé.",
        "Đêm vẫn tối, $name vẫn chậm. Đúng nhịp rồi.",
    ).random()
    DjPersona.BUI -> listOf(
        "Đoạn cuối của $name mới là chỗ đáng chờ. Nghe xem nó xoay thế nào.",
        "$name sắp khép lại. Mình vẫn giữ lựa chọn kỳ lạ này đến cùng.",
        "Đến phần kết của $name rồi. Một bài hiếm thường kết rất khác.",
    ).random()
}

private fun DjPersona.outroLine(name: String, nextTitle: String?): String {
    val next = nextTitle?.takeIf { it.isNotBlank() }
    return when (this) {
        DjPersona.MOC -> if (next != null) {
            "Hết $name rồi. Mình nối sang “$next” để giữ mạch êm nhé."
        } else {
            "Hết $name rồi. Cứ để phần cuối lắng lại thật chậm."
        }
        DjPersona.NEON -> if (next != null) {
            "$name hết rồi! Tiếp ngay bằng “$next” — không nghỉ đâu!"
        } else {
            "$name khép lại rồi! Giữ năng lượng đó cho bài sau nhé!"
        }
        DjPersona.MAI -> if (next != null) {
            "Hết $name rồi. Mình sẽ nối sang “$next”, vẫn chậm và tối nhé."
        } else {
            "Hết $name rồi. Cứ để đêm ôm nốt phần cuối."
        }
        DjPersona.BUI -> if (next != null) {
            "Hết $name rồi. Mình đổi sang “$next” — cũng lạ, nhưng khác chất."
        } else {
            "Hết $name rồi. Một bài hiếm nữa đã đóng lại."
        }
    }
}
