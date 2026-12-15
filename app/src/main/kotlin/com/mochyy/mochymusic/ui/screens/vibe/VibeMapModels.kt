// turning analysis points into stars on the vibe map: spread across the canvas, coloured by mood, sized by familiarity

package com.mochyy.mochymusic.ui.screens.vibe

import androidx.annotation.StringRes
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.vibe.VibePoint
import kotlin.math.ln

enum class VibeMood(@StringRes val labelRes: Int) {
    DEEP(R.string.vibemap_deep),
    DREAMY(R.string.vibemap_dreamy),
    UNDERGROUND(R.string.vibemap_underground),
    BLAZE(R.string.vibemap_blaze),
}

/** Where each mood sits on the -1..1 map; y is up. */
fun VibeMood.center(): Offset = when (this) {
    VibeMood.DEEP -> Offset(-0.5f, -0.5f)
    VibeMood.DREAMY -> Offset(-0.5f, 0.5f)
    VibeMood.UNDERGROUND -> Offset(0.5f, -0.5f)
    VibeMood.BLAZE -> Offset(0.5f, 0.5f)
}

fun VibeMood.accent(): Color = when (this) {
    VibeMood.DEEP -> Color(0xFF4E8CFF)
    VibeMood.DREAMY -> Color(0xFFB46CFF)
    VibeMood.UNDERGROUND -> Color(0xFFFF4F9E)
    VibeMood.BLAZE -> Color(0xFFFFC857)
}

// the city is terraced: each mood owns a floating district, and the brightest sits highest.
// tilting the camera down uncovers the districts below it, one neon layer after another
fun VibeMood.deckZ(): Float = when (this) {
    VibeMood.DEEP -> -0.30f
    VibeMood.UNDERGROUND -> -0.10f
    VibeMood.DREAMY -> 0.10f
    VibeMood.BLAZE -> 0.30f
}

fun VibeMood.districtX(): Float = center().x * 0.68f
fun VibeMood.districtY(): Float = center().y * 0.68f

const val VibeDistrictHalf = 0.34f

class VibeStar(
    val song: Song,
    val point: VibePoint,
    val x: Float,
    val y: Float,
    /** Height above the energy-brightness plane, from danceability and bass weight. */
    val z: Float,
    val mood: VibeMood,
    val color: Color,
    /** dot radius in dp before density */
    val radius: Float,
    val liked: Boolean,
)

fun normalizeVibeStars(songs: List<Song>, vibes: Map<String, VibePoint>): List<VibeStar> {
    val entries = ArrayList<Pair<Song, VibePoint>>(vibes.size)
    for (song in songs) {
        val point = vibes[song.id] ?: continue
        entries += song to point
    }
    if (entries.isEmpty()) return emptyList()

    val (energyLow, energyHigh) = percentileBounds(entries.map { it.second.energy })
    val (brightLow, brightHigh) = percentileBounds(entries.map { it.second.brightness })
    val maxPlay = entries.maxOfOrNull { it.first.song.totalPlayTime }?.coerceAtLeast(1L) ?: 1L
    val playScale = ln(1.0 + maxPlay).toFloat().coerceAtLeast(0.001f)

    return entries.map { (song, point) ->
        val nx = ((point.energy - energyLow) / (energyHigh - energyLow)).coerceIn(0f, 1f)
        val ny = ((point.brightness - brightLow) / (brightHigh - brightLow)).coerceIn(0f, 1f)
        // a little deterministic scatter so songs with the same reading do not stack into one dot
        val jitterX = jitter(song.id, 1)
        val jitterY = jitter(song.id, 2)
        val gx = ((nx * 2f - 1f) * 0.92f + jitterX).coerceIn(-1f, 1f)
        val gy = ((ny * 2f - 1f) * 0.92f + jitterY).coerceIn(-1f, 1f)
        val mood = moodOf(gx, gy)
        val center = mood.center()
        // each mood's songs gather on their own floating district, so the city reads as terraces instead of one flat scatter
        val x = mood.districtX() + (gx - center.x).coerceIn(-0.30f, 0.30f) * 0.92f
        val y = mood.districtY() + (gy - center.y).coerceIn(-0.30f, 0.30f) * 0.92f
        val familiarity = (ln(1.0 + song.song.totalPlayTime) / playScale).toFloat().coerceIn(0f, 1f)
        val radius = 2.1f + familiarity * 2.5f + if (song.song.liked) 0.7f else 0f
        // the song light sits on top of its tower; the tower rises from its district's deck
        val height = 0.05f + (point.danceability * 0.6f + point.energy * 0.4f).coerceIn(0f, 1f) * 0.15f
        val z = mood.deckZ() + height
        VibeStar(
            song = song,
            point = point,
            x = x,
            y = y,
            z = z,
            mood = mood,
            color = vibeColor(nx, ny, point.minor),
            radius = radius,
            liked = song.song.liked,
        )
    }
}

private fun moodOf(x: Float, y: Float): VibeMood = when {
    x >= 0f && y >= 0f -> VibeMood.BLAZE
    x >= 0f -> VibeMood.UNDERGROUND
    y >= 0f -> VibeMood.DREAMY
    else -> VibeMood.DEEP
}

private fun vibeColor(x: Float, y: Float, minor: Boolean): Color {
    val deep = Color(0xFF3A7BFF)
    val dreamy = Color(0xFFB46CFF)
    val underground = Color(0xFFFF3D8B)
    val blaze = Color(0xFFFFC857)
    val low = lerp(deep, underground, x)
    val high = lerp(dreamy, blaze, x)
    val base = lerp(low, high, y)
    return if (minor) lerp(base, Color(0xFF4DE1FF), 0.18f) else base
}

private fun percentileBounds(values: List<Float>): Pair<Float, Float> {
    if (values.isEmpty()) return 0f to 1f
    val sorted = values.sorted()
    val low = sorted[(sorted.size * 0.05f).toInt().coerceIn(0, sorted.lastIndex)]
    val high = sorted[(sorted.size * 0.95f).toInt().coerceIn(0, sorted.lastIndex)]
    if (high - low < 0.08f) {
        val mid = (high + low) / 2f
        return (mid - 0.1f).coerceAtLeast(0f) to (mid + 0.1f).coerceAtMost(1f)
    }
    return low to high
}

private fun jitter(id: String, seed: Int): Float {
    val hash = (id.hashCode() * 73856093) xor (seed * 19349663)
    val value = ((hash ushr 8) and 0xFF) / 255f
    return (value - 0.5f) * 0.05f
}

/** One song's tower: a neon body standing on its district deck, with the song's light on the roof. */
class VibeBuilding(
    val star: VibeStar,
    val baseX: Float,
    val baseY: Float,
    val baseZ: Float,
    val topZ: Float,
    /** How wide the tower reads in world units. */
    val width: Float,
    val seed: Int,
) {
    val mood: VibeMood get() = star.mood
}

/** A little car running the ring road around one district. */
class VibeCar(
    val phase: Float,
    val speed: Float,
    val radius: Float,
    val color: Color,
    val size: Float,
    val clockwise: Boolean,
)

class VibeDistrict(
    val mood: VibeMood,
    val centerX: Float,
    val centerY: Float,
    val z: Float,
    val half: Float,
    val cars: List<VibeCar>,
)

class VibeCity(
    val buildings: List<VibeBuilding>,
    val districts: List<VibeDistrict>,
) {
    val bySongId: Map<String, VibeBuilding> = buildings.associateBy { it.star.song.id }
}

fun buildVibeCity(stars: List<VibeStar>): VibeCity {
    val buildings = ArrayList<VibeBuilding>(stars.size)
    for (star in stars) {
        val width = 0.0075f + ((star.radius - 2.1f) / 3.2f).coerceIn(0f, 1f) * 0.007f
        buildings += VibeBuilding(
            star = star,
            baseX = star.x,
            baseY = star.y,
            baseZ = star.mood.deckZ(),
            topZ = star.z,
            width = width,
            seed = star.song.id.hashCode(),
        )
    }
    val districts = VibeMood.entries.map { mood ->
        val random = kotlin.random.Random(mood.ordinal * 977 + 41)
        VibeDistrict(
            mood = mood,
            centerX = mood.districtX(),
            centerY = mood.districtY(),
            z = mood.deckZ(),
            half = VibeDistrictHalf,
            cars = List(3) { index ->
                VibeCar(
                    phase = random.nextFloat(),
                    speed = 0.020f + random.nextFloat() * 0.022f,
                    radius = 0.285f + random.nextFloat() * 0.045f,
                    color = if (index == 1) Color.White else mood.accent(),
                    size = 0.006f + random.nextFloat() * 0.003f,
                    clockwise = index % 2 == 0,
                )
            },
        )
    }
    return VibeCity(buildings, districts)
}

/** Pairs of nearby stars that share a mood, drawn as faint constellation lines. */
fun buildVibeEdges(stars: List<VibeStar>, limit: Int = 220): List<Pair<VibeStar, VibeStar>> {
    if (stars.size < 2) return emptyList()
    // the web is decoration: a large library only needs its nearest few hundred stars linked
    val sample = if (stars.size > 420) stars.sortedByDescending { it.radius }.take(420) else stars
    val edges = ArrayList<Pair<VibeStar, VibeStar>>()
    val seen = HashSet<Long>()
    for (i in sample.indices) {
        val a = sample[i]
        var best: VibeStar? = null
        var bestDistance = 0.62f
        for (j in sample.indices) {
            if (i == j) continue
            val b = sample[j]
            if (a.mood != b.mood) continue
            val dx = a.x - b.x
            val dy = a.y - b.y
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (distance < bestDistance) {
                bestDistance = distance
                best = b
            }
        }
        val target = best ?: continue
        val key = (minOf(a.song.id.hashCode(), target.song.id.hashCode()).toLong() shl 32) xor
            maxOf(a.song.id.hashCode(), target.song.id.hashCode()).toLong()
        if (seen.add(key)) {
            edges += a to target
            if (edges.size >= limit) break
        }
    }
    return edges
}
