package ru.draughts.analyzer

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A packed ARGB image in display order. */
data class PixelFrame(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
    }

    internal operator fun get(x: Int, y: Int): Int = pixels[y * width + x]
}

data class BoardBounds(val left: Int, val top: Int, val size: Int) {
    internal fun fits(frame: PixelFrame): Boolean =
        size >= 48 && left >= 0 && top >= 0 && left <= frame.width - size && top <= frame.height - size
}

data class RecognizedBoard(
    val bounds: BoardBounds,
    /** 64 row-major cells from a8 to h1. Positive pieces are white. */
    val pieces: IntArray,
    val rotated: Boolean,
    val orientationKnown: Boolean,
    val confidence: Float,
)

/** Optional per-style exemplars. Screen squares are indexed from the upper-left of the detected board. */
class BoardStyle {
    private val samples = mutableMapOf<Int, DoubleArray>()

    @Synchronized
    fun setSample(piece: Int, frame: PixelFrame, bounds: BoardBounds, screenSquare: Int) {
        require(piece in -2..2 && screenSquare in 0..63 && isPlayable(screenSquare))
        require(bounds.fits(frame))
        samples[piece] = fingerprint(frame, bounds, screenSquare)
    }

    @Synchronized
    fun encode(): String = samples.entries.sortedBy { it.key }.joinToString(";") { (piece, sample) ->
        "$piece=" + sample.joinToString(",") { (it * 10).roundToInt().toString() }
    }

    @Synchronized
    internal fun snapshot(): Map<Int, DoubleArray> = samples.toMap()

    companion object {
        fun decode(encoded: String): BoardStyle = BoardStyle().apply {
            for (record in encoded.split(';')) {
                val parts = record.split('=', limit = 2)
                if (parts.size != 2) continue
                val piece = parts[0].toIntOrNull() ?: continue
                if (piece !in -2..2) continue
                val data = parts[1].split(',').mapNotNull { it.toIntOrNull() }
                if (data.size != FEATURE_COUNT || data.any { it !in -2550..2550 }) continue
                samples[piece] = DoubleArray(FEATURE_COUNT) { data[it] / 10.0 }
            }
        }
    }
}

class BoardRecognizer {
    // Capture callbacks are serialized. Retest the previous geometry before scanning the whole frame.
    private var lastBounds: BoardBounds? = null

    fun recognize(
        frame: PixelFrame,
        manual: BoardBounds? = null,
        rotationOverride: Boolean? = null,
        style: BoardStyle? = null,
    ): RecognizedBoard? {
        val candidate = if (manual != null) {
            if (!manual.fits(frame)) return null
            val quality = geometryQuality(frame, manual, calibrated = true) ?: return null
            Candidate(manual, quality)
        } else {
            lastBounds?.takeIf { it.fits(frame) }?.let { bounds ->
                geometryQuality(frame, bounds)?.takeIf { it >= 0.63f }?.let { Candidate(bounds, it) }
            } ?: detect(frame) ?: return null
        }
        if (manual == null) lastBounds = candidate.bounds

        val templates = style?.snapshot().orEmpty()
        val pieces = IntArray(64)
        var quality = 0.0
        for (square in pieces.indices) {
            if (!isPlayable(square)) continue
            val feature = fingerprint(frame, candidate.bounds, square)
            val (piece, reliability) = classify(feature, templates)
            pieces[square] = piece
            quality += reliability
        }
        val whites = pieces.indices.filter { pieces[it] > 0 }
        val blacks = pieces.indices.filter { pieces[it] < 0 }
        if (whites.size > 12 || blacks.size > 12) return null
        val orientation = rotationOverride ?: inferRotation(pieces)
        val rotated = orientation ?: false
        if (rotated) pieces.reverse()
        return RecognizedBoard(
            candidate.bounds,
            pieces,
            rotated,
            orientation != null,
            candidate.quality * (quality / 32).toFloat(),
        )
    }

    private data class Candidate(val bounds: BoardBounds, val quality: Float)
    private data class Grid(val start: Double, val size: Double)

    private fun inferRotation(pieces: IntArray): Boolean? {
        val whiteMen = pieces.indices.filter { pieces[it] == 1 }
        val blackMen = pieces.indices.filter { pieces[it] == -1 }
        val uprightPossible = whiteMen.none { it < 8 } && blackMen.none { it >= 56 }
        val rotatedPossible = whiteMen.none { it >= 56 } && blackMen.none { it < 8 }
        if (uprightPossible != rotatedPossible) return rotatedPossible
        if (!uprightPossible || whiteMen.size < 4 || blackMen.size < 4) return null
        val whiteRow = whiteMen.map { it / 8 }.average()
        val blackRow = blackMen.map { it / 8 }.average()
        return when {
            whiteRow >= 4.5 && blackRow <= 2.5 -> false
            whiteRow <= 2.5 && blackRow >= 4.5 -> true
            else -> null
        }
    }

    private fun detect(frame: PixelFrame): Candidate? {
        if (min(frame.width, frame.height) < 48) return null
        val maxSize = min(frame.width, frame.height)
        val rows = gridLines(frame.height, frame.width) { x, y -> frame[x, y] }
        val cols = gridLines(frame.width, frame.height) { y, x -> frame[x, y] }
        if (rows.isEmpty() || cols.isEmpty()) return null
        // Pair only similarly sized axes. Adjacent sampled rows usually vote for the same grid.
        val verticalBySize = cols.groupBy { (it.size / 4).roundToInt() }
        var best: Candidate? = null
        var bestScore = 0f
        for (horizontal in rows) {
            val sizeKey = (horizontal.size / 4).roundToInt()
            for (key in sizeKey - 1..sizeKey + 1) {
                for (vertical in verticalBySize[key].orEmpty()) {
                    if (abs(horizontal.size - vertical.size) > max(4.0, horizontal.size * 0.025)) continue
                    val bounds = BoardBounds(
                        horizontal.start.roundToInt(),
                        vertical.start.roundToInt(),
                        ((horizontal.size + vertical.size) * 0.5).roundToInt(),
                    )
                    val clipped = BoardBounds(
                        bounds.left.coerceIn(0, frame.width - 1),
                        bounds.top.coerceIn(0, frame.height - 1),
                        min(bounds.size, min(frame.width - max(0, bounds.left), frame.height - max(0, bounds.top))),
                    )
                    if (!clipped.fits(frame) || abs(bounds.size - clipped.size) > 3) continue
                    val quality = geometryQuality(frame, clipped) ?: continue
                    val score = quality + 0.07f * clipped.size / maxSize
                    if (score > bestScore) {
                        bestScore = score
                        best = Candidate(clipped, quality)
                    }
                }
            }
        }
        return best
    }

    private fun gridLines(lines: Int, length: Int, pixel: (Int, Int) -> Int): List<Grid> {
        val found = mutableMapOf<Pair<Int, Int>, Pair<Grid, Int>>()
        val stride = if (length > 1000) 2 else 1
        val lineStep = max(2, lines / 150)
        for (line in lineStep / 2 until lines step lineStep) {
            val edges = ArrayList<Int>()
            var last = pixel(0, line)
            for (i in stride until length step stride) {
                val next = pixel(i, line)
                if (colorDistance(last, next) >= 46) {
                    if (edges.isNotEmpty() && i - edges.last() < 3) {
                        edges[edges.lastIndex] = (edges.last() + i) / 2
                    } else {
                        edges.add(i)
                    }
                }
                last = next
            }
            for (index in 0..edges.size - 7) {
                val pitch = (edges[index + 6] - edges[index]) / 6.0
                if (pitch < 6 || pitch * 8 > length + 4) continue
                val start = edges[index] - pitch
                if (start < -3 || start + pitch * 8 > length + 3) continue
                val error = (1..5).sumOf { abs(edges[index + it] - (edges[index] + it * pitch)) }
                if (error > max(4.0, pitch * 0.32)) continue
                val key = Pair((start / 4).roundToInt(), (pitch * 2).roundToInt())
                val previous = found[key]
                found[key] = Pair(previous?.first ?: Grid(start, pitch * 8), (previous?.second ?: 0) + 1)
            }
        }
        return found.values.sortedByDescending { it.second }.take(100).map { it.first }
    }

    private fun geometryQuality(
        frame: PixelFrame,
        bounds: BoardBounds,
        calibrated: Boolean = false,
    ): Float? {
        val first = IntArray(64)
        val second = IntArray(64)
        for (square in 0..63) {
            first[square] = at(frame, bounds, square, 0.13, 0.13)
            second[square] = at(frame, bounds, square, 0.86, 0.86)
        }
        val averages = Array(2) { IntArray(3) }
        for (square in 0..63) {
            val side = if (isPlayable(square)) 1 else 0
            for (channel in 0..2) {
                val shift = channel * 8
                averages[side][channel] += ((first[square] shr shift) and 255) +
                    ((second[square] shr shift) and 255)
            }
        }
        val means = averages.map { (it[0] / 64) or ((it[1] / 64) shl 8) or ((it[2] / 64) shl 16) }
        val contrast = colorDistance(means[0], means[1]).toDouble()
        if (contrast < (if (calibrated) 24 else 49)) return null
        if (!calibrated && luminance(means[0]) + 6 < luminance(means[1])) return null
        var aligned = 0
        var totalError = 0
        for (square in 0..63) {
            val side = if (isPlayable(square)) 1 else 0
            val firstError = colorDistance(first[square], means[side])
            val secondError = colorDistance(second[square], means[side])
            totalError += firstError + secondError
            if (firstError < colorDistance(first[square], means[1 - side])) aligned++
            if (secondError < colorDistance(second[square], means[1 - side])) aligned++
        }
        val minimumAlignment = if (calibrated) 100 else 115
        val maximumVariation = if (calibrated) 0.72 else 0.52
        if (aligned < minimumAlignment || totalError / 128.0 > contrast * maximumVariation) return null
        val variation = (totalError / 128.0 / contrast).coerceIn(0.0, 1.0)
        return (0.50 + 0.50 * (aligned / 128.0) - 0.45 * variation).toFloat()
    }
}

private const val FEATURE_COUNT = 9
private val compass = arrayOf(
    1.0 to 0.0, -1.0 to 0.0, 0.0 to 1.0, 0.0 to -1.0,
    0.707 to 0.707, -0.707 to 0.707, 0.707 to -0.707, -0.707 to -0.707,
)

private fun isPlayable(square: Int): Boolean = (square / 8 + square % 8) % 2 == 1

private fun at(frame: PixelFrame, bounds: BoardBounds, square: Int, x: Double, y: Double): Int {
    val column = bounds.left + ((square % 8 + x) * bounds.size / 8).toInt()
    val row = bounds.top + ((square / 8 + y) * bounds.size / 8).toInt()
    return frame[column, row]
}

private fun fingerprint(frame: PixelFrame, bounds: BoardBounds, square: Int): DoubleArray {
    val background = medianColor(intArrayOf(
        at(frame, bounds, square, 0.11, 0.11), at(frame, bounds, square, 0.88, 0.11),
        at(frame, bounds, square, 0.11, 0.88), at(frame, bounds, square, 0.88, 0.88),
        at(frame, bounds, square, 0.32, 0.11), at(frame, bounds, square, 0.68, 0.11),
        at(frame, bounds, square, 0.32, 0.88), at(frame, bounds, square, 0.68, 0.88),
        at(frame, bounds, square, 0.11, 0.32), at(frame, bounds, square, 0.11, 0.68),
        at(frame, bounds, square, 0.88, 0.32), at(frame, bounds, square, 0.88, 0.68),
    ))
    val face = IntArray(8) { i ->
        val (x, y) = compass[i]
        // Stay inside the decorative outer rim when capture scaling offsets the grid slightly.
        at(frame, bounds, square, 0.5 + x * 0.215, 0.5 + y * 0.215)
    }
    val center = IntArray(9) { i ->
        if (i == 8) at(frame, bounds, square, 0.5, 0.5)
        else {
            val (x, y) = compass[i]
            at(frame, bounds, square, 0.5 + x * 0.105, 0.5 + y * 0.105)
        }
    }
    val mid = medianColor(face)
    val inner = meanColor(center)
    // Separate a filled face from several intersecting narrow arrowheads. Individual
    // samples can differ strongly from the square while the median remains its color.
    val contrast = min(
        colorDistance(mid, background) / 3.0,
        face.map { colorDistance(it, background) / 3.0 }.sorted()[3],
    )
    val centerDeviation = center.map { colorDistance(it, mid) / 3.0 }.sorted()[4]
    val crownDeviation = compass.map { (x, y) ->
        // Check adjacent radii because an antialiased king ring may be only one pixel wide.
        maxOf(
            colorDistance(at(frame, bounds, square, 0.5 + x * 0.145, 0.5 + y * 0.145), mid),
            colorDistance(at(frame, bounds, square, 0.5 + x * 0.160, 0.5 + y * 0.160), mid),
            colorDistance(at(frame, bounds, square, 0.5 + x * 0.175, 0.5 + y * 0.175), mid),
        ) / 3.0
    }.sorted()[3]
    val innerDeviation = max(centerDeviation, crownDeviation)
    val ringDeviation = face.map { colorDistance(it, mid) / 3.0 }.average()
    return doubleArrayOf(
        ((mid shr 16) and 255).toDouble(), ((mid shr 8) and 255).toDouble(), (mid and 255).toDouble(),
        ((inner shr 16) and 255).toDouble(), ((inner shr 8) and 255).toDouble(), (inner and 255).toDouble(),
        contrast, innerDeviation, ringDeviation,
    )
}

private fun classify(feature: DoubleArray, style: Map<Int, DoubleArray>): Pair<Int, Double> {
    val near = style.entries.map { (piece, sample) ->
        val distance = feature.indices.sumOf { i ->
            val weight = if (i >= 6) 2.0 else 1.0
            weight * (feature[i] - sample[i]) * (feature[i] - sample[i])
        }
        piece to kotlin.math.sqrt(distance / (FEATURE_COUNT + 3))
    }.sortedBy { it.second }
    val best = near.firstOrNull()
    if (best != null && best.second <= 28.0) {
        val margin = (near.getOrNull(1)?.second ?: 48.0) - best.second
        if (margin >= 3 || best.second <= 2.0) {
            return best.first to (0.72 + margin / 120.0).coerceAtMost(1.0)
        }
    }

    val contrast = feature[6]
    val marking = feature[7] - feature[8] * 1.35
    // Board highlights and drawn arrows can cross the center of a vacant cell.
    if (contrast < 16) {
        return 0 to if (contrast < 10) 1.0 else 0.74
    }
    val brightness = 0.2126 * feature[0] + 0.7152 * feature[1] + 0.0722 * feature[2]
    val side = if (brightness >= 125.0) 1 else -1
    val isKing = marking >= 33
    val colorQuality = (abs(brightness - 125) / 70).coerceIn(0.0, 1.0)
    val markQuality = (abs(marking - 33) / 25).coerceIn(0.0, 1.0)
    return (side * if (isKing) 2 else 1) to (0.48 + 0.32 * colorQuality + 0.20 * markQuality)
}

private fun colorDistance(a: Int, b: Int): Int =
    abs(((a shr 16) and 255) - ((b shr 16) and 255)) +
        abs(((a shr 8) and 255) - ((b shr 8) and 255)) +
        abs((a and 255) - (b and 255))

private fun luminance(color: Int): Double =
    ((color shr 16) and 255) * 0.2126 + ((color shr 8) and 255) * 0.7152 + (color and 255) * 0.0722

private fun meanColor(samples: IntArray): Int {
    var red = 0
    var green = 0
    var blue = 0
    for (sample in samples) {
        red += (sample shr 16) and 255
        green += (sample shr 8) and 255
        blue += sample and 255
    }
    return ((red / samples.size) shl 16) or ((green / samples.size) shl 8) or (blue / samples.size)
}

private fun medianColor(samples: IntArray): Int {
    val middle = samples.size / 2
    val channels = IntArray(3) { channel ->
        samples.map { (it shr (channel * 8)) and 255 }.sorted()[middle]
    }
    return (channels[2] shl 16) or (channels[1] shl 8) or channels[0]
}
