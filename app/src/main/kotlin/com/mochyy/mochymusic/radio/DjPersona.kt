// the four DJs a listener can hand the station to; each one leans toward a different corner of the vibe map

package com.mochyy.mochymusic.radio

import androidx.compose.ui.graphics.Color
import kotlin.random.Random

enum class DjPersona(
    val displayName: String,
    val tagline: String,
    /** the corner of the map this dj steers toward, in absolute analysis space (0..1). */
    val targetEnergy: Float,
    val targetBrightness: Float,
    val targetDance: Float,
    /** 0..1, how much the dj reaches for songs the library has not worn out. */
    val discovery: Float,
    val talkPitch: Float,
    val talkRate: Float,
    val color: Color,
) {
    MOC(
        displayName = "Mộc",
        tagline = "Người kể chuyện, chậm và ấm",
        targetEnergy = 0.36f,
        targetBrightness = 0.46f,
        targetDance = 0.38f,
        discovery = 0.22f,
        talkPitch = 0.95f,
        talkRate = 0.92f,
        color = Color(0xFF55E0C2),
    ),
    NEON(
        displayName = "Neon",
        tagline = "MC club, bùng nổ và sáng",
        targetEnergy = 0.82f,
        targetBrightness = 0.72f,
        targetDance = 0.86f,
        discovery = 0.38f,
        talkPitch = 1.10f,
        talkRate = 1.05f,
        color = Color(0xFFFF4FD8),
    ),
    MAI(
        displayName = "Mai",
        tagline = "Đêm khuya, thì thầm và tối",
        targetEnergy = 0.24f,
        targetBrightness = 0.28f,
        targetDance = 0.28f,
        discovery = 0.18f,
        talkPitch = 0.88f,
        talkRate = 0.86f,
        color = Color(0xFF8B7BFF),
    ),
    BUI(
        displayName = "Bụi",
        tagline = "Nhà sưu tầm, thích bài lạ",
        targetEnergy = 0.55f,
        targetBrightness = 0.56f,
        targetDance = 0.50f,
        discovery = 0.82f,
        talkPitch = 1.00f,
        talkRate = 1.00f,
        color = Color(0xFFC6FF4D),
    ),
}

/** 0 off, 1 rare, 2 balanced, 3 chatty. */
enum class DjChattiness(val level: Int, val chance: Float, val songGap: Int) {
    OFF(0, 0f, Int.MAX_VALUE),
    RARE(1, 0.25f, 4),
    BALANCED(2, 0.55f, 2),
    CHATTY(3, 0.85f, 1),
    ;

    companion object {
        fun of(level: Int): DjChattiness = entries.firstOrNull { it.level == level } ?: BALANCED
    }
}

/** 1 light, 2 medium, 3 deep. */
enum class DjIntervention(val level: Int) {
    LIGHT(1),
    MEDIUM(2),
    DEEP(3),
    ;

    companion object {
        fun of(level: Int): DjIntervention = entries.firstOrNull { it.level == level } ?: MEDIUM
    }
}

data class RadioConfig(
    val persona: DjPersona = DjPersona.MOC,
    val chattiness: DjChattiness = DjChattiness.BALANCED,
    val intervention: DjIntervention = DjIntervention.MEDIUM,
)

/** Short, spoken-friendly lines. Kept in Vietnamese because the station speaks Vietnamese. */
fun DjPersona.talkLine(title: String, artist: String, bpm: Int?): String {
    val name = if (artist.isBlank()) title else "“$title” của $artist"
    val tempo = bpm?.let { "$it nhịp mỗi phút" }
    return when (this) {
        DjPersona.MOC -> listOf(
            "Đang là $name. Cứ để nó chậm thôi.",
            "$name. Mình chọn bài này vì nó vừa đủ ấm.",
            "Một chút $name cho bạn. Nghe nhé.",
            "$name. Không cần vội.",
        ).random()
        DjPersona.NEON -> listOf(
            "$name! Tăng ga nào!",
            "Tiếp theo: $name. Đừng ngồi yên!",
            "$name${tempo?.let { ", $it" }.orEmpty()}. Bùng lên!",
            "Sàn nhạc thuộc về $name!",
        ).random()
        DjPersona.MAI -> listOf(
            "Khuya rồi. $name. Nhỏ thôi nhé.",
            "$name. Để màn đêm làm phần còn lại.",
            "Mình để $name chạy. Bạn chỉ cần nghe.",
            "$name. Chậm, tối, và đủ gần.",
        ).random()
        DjPersona.BUI -> listOf(
            "$name. Một bài hiếm, đáng nghe.",
            "Mình lục lại $name cho bạn.",
            "$name. Bài này không nằm trong danh sách an toàn.",
            "Thử $name xem. Mình nghĩ bạn sẽ giữ nó.",
        ).random()
    }
}

/** What the dj says when the station goes on air, before the first song. */
fun DjPersona.stationLine(): String = when (this) {
    DjPersona.MOC -> "Đài của Mộc đã lên sóng. Mình sẽ giữ nhịp chậm và ấm cho bạn."
    DjPersona.NEON -> "Đài của Neon đây! Đèn đã bật, loa đã sẵn sàng. Bùng lên nào!"
    DjPersona.MAI -> "Đài của Mai, giờ khuya. Mình sẽ nói nhỏ và để nhạc làm phần còn lại."
    DjPersona.BUI -> "Đài của Bụi. Mình mang theo mấy bài hiếm, nghe thử nhé."
}

/** One line about why the next pick is next, for the deeper intervention levels. */
fun DjPersona.courseLine(nextTitle: String, nextArtist: String): String = when (this) {
    DjPersona.MOC -> "Mình nối sang “$nextTitle” của $nextArtist để giữ mạch êm."
    DjPersona.NEON -> "Nối tiếp bằng “$nextTitle” của $nextArtist. Giữ nhịp!"
    DjPersona.MAI -> "Rồi sẽ là “$nextTitle” của $nextArtist. Vẫn tối như vậy."
    DjPersona.BUI -> "Thử “$nextTitle” của $nextArtist. Cùng chất, nhưng lạ hơn."
}

/** A tiny picker shared by the station screen's preview and the live queue. */
class RadioPicker(
    private val songs: List<com.mochyy.mochymusic.db.entities.Song>,
    private val vibes: Map<String, com.mochyy.mochymusic.vibe.VibePoint>,
    private val config: RadioConfig,
    recentSongIds: Set<String> = emptySet(),
    private val recentRanks: Map<String, Int> = emptyMap(),
) {
    private val played = recentSongIds.toMutableSet()
    private val recentArtists = ArrayDeque<String>()
    private val maxPlayTime = songs.maxOfOrNull { it.song.totalPlayTime }?.coerceAtLeast(1L) ?: 1L
    private var tick = 0

    fun next(count: Int): List<com.mochyy.mochymusic.db.entities.Song> {
        val picks = ArrayList<com.mochyy.mochymusic.db.entities.Song>(count)
        repeat(count) {
            val candidates = songs.filter { it.id !in played }
            if (candidates.isEmpty()) return picks
            val pick = choose(candidates) ?: return picks
            picks += pick
            played += pick.id
            if (pick.artists.isNotEmpty()) {
                recentArtists.addLast(pick.artists.first().name)
                while (recentArtists.size > config.intervention.level) recentArtists.removeFirst()
            }
            tick++
        }
        return picks
    }

    private fun choose(candidates: List<com.mochyy.mochymusic.db.entities.Song>): com.mochyy.mochymusic.db.entities.Song? {
        // artist spacing gets stricter the deeper the dj is allowed to steer
        val spaced = candidates.filter { song ->
            val artist = song.artists.firstOrNull()?.name ?: return@filter true
            artist !in recentArtists
        }
        val pool = spaced.ifEmpty { candidates }
        val ranked = pool
            .map { song -> song to score(song) }
            .sortedByDescending { it.second }
            .take(TopChoices)
        if (ranked.isEmpty()) return null
        // pick among the best few by rank, so a station never sounds like the same sorted list twice
        val total = ranked.indices.sumOf { (TopChoices - it).toDouble() }.toFloat()
        var roll = Random.nextFloat() * total
        for ((index, pair) in ranked.withIndex()) {
            roll -= (TopChoices - index).toFloat()
            if (roll <= 0f) return pair.first
        }
        return ranked.first().first
    }

    private fun score(song: com.mochyy.mochymusic.db.entities.Song): Float {
        val persona = config.persona
        val intervention = config.intervention.level
        val vibe = vibes[song.id]
        val mood = if (vibe != null) {
            val arc = if (intervention >= DjIntervention.DEEP.level) {
                kotlin.math.sin((tick + 1) * 0.62f) * 0.14f
            } else {
                0f
            }
            val targetEnergy = (persona.targetEnergy + arc).coerceIn(0f, 1f)
            val de = vibe.energy - targetEnergy
            val db = vibe.brightness - persona.targetBrightness
            val dd = (vibe.danceability - persona.targetDance) * 0.7f
            1f - (kotlin.math.sqrt(de * de + db * db + dd * dd) / 1.8f).coerceIn(0f, 1f)
        } else {
            0.55f
        }

        val familiarity = (kotlin.math.ln(1.0 + song.song.totalPlayTime) / kotlin.math.ln(1.0 + maxPlayTime)).toFloat()
        val recentRank = recentRanks[song.id]
        val recency = if (recentRank == null) 0f else kotlin.math.exp(-recentRank / 10f)

        var score = (0.72f + 0.38f * intervention) * mood
        score += (0.52f - persona.discovery * 0.24f) * familiarity
        score += (0.18f + persona.discovery * 0.52f) * (1f - familiarity)
        score += 0.18f * (if (song.song.liked) 1f else 0f)
        score -= (0.22f + 0.16f * intervention) * recency

        // the persona's ear: a little extra for the things it cares about
        if (vibe != null) {
            score += when (persona) {
                DjPersona.MOC -> 0.12f * (vibe.vocal ?: 0f)
                DjPersona.NEON -> 0.12f * vibe.bassWeight
                DjPersona.MAI -> if (vibe.minor) 0.12f else 0f
                DjPersona.BUI -> 0.10f * vibe.brightness
            }
        }
        score += Random.nextFloat() * 0.42f
        return score
    }

    private companion object {
        const val TopChoices = 7
    }
}
