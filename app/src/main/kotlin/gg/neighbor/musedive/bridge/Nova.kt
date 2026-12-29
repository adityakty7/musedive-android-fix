package gg.neighbor.musedive.bridge

import java.io.*
import kotlin.math.*

/** Local template matching only. 16 kHz mono, 20 ms per frame. No PCM on disk. */
internal object Nova {
    const val SIZE = 320
    private const val BANDS = 24
    private const val DIM = 12
    private val window = DoubleArray(SIZE) { 0.54 - 0.46 * cos(2 * PI * it / (SIZE - 1)) }
    private val coeff = DoubleArray(72) { 2 * cos(2 * PI * (it + 3) / SIZE) }
    private val basis = Array(DIM) { k -> DoubleArray(BANDS) { cos(PI * (k + 1) * (it + 0.5) / BANDS) } }

    fun rms(x: ShortArray, offset: Int): Double {
        var sum = 0.0
        for (i in offset until offset + SIZE) sum += x[i].toDouble() * x[i]
        return sqrt(sum / SIZE)
    }

    private fun feature(x: ShortArray, offset: Int): FloatArray {
        val y = DoubleArray(SIZE) { (x[offset + it] - 0.94 * x[offset + max(0, it - 1)]) * window[it] }
        val powers = DoubleArray(BANDS)
        for (k in coeff.indices) {
            val c = coeff[k]
            var a = 0.0
            var b = 0.0
            for (v in y) {
                val t = v + c * a - b
                b = a
                a = t
            }
            powers[k / 3] += max(0.0, a*a + b*b - c*a*b)
        }
        val floor = max(1.0, powers.max() * 0.0001)
        for (i in powers.indices) powers[i] = ln(powers[i] + floor)
        return FloatArray(DIM) { k -> powers.indices.sumOf { powers[it] * basis[k][it] }.toFloat() }
    }

    fun extract(x: ShortArray): List<FloatArray> {
        val levels = List(x.size / SIZE) { rms(x, it * SIZE) }
        val peak = levels.max()
        val gate = max(55.0, max(peak * .09, levels.sorted()[levels.size / 10] * 2.4))
        val start = levels.indexOfFirst { it >= gate }
        val end = levels.indexOfLast { it >= gate }
        require(start >= 0 && end - start + 1 in 18..95 && levels.count { it >= gate } >= 12) {
            "Try again in a quiet spot. Say Hey Nova once after the prompt."
        }
        return (start..end).map { feature(x, it * SIZE) }
    }

    private fun center(rows: List<FloatArray>): List<FloatArray> {
        val mean = DoubleArray(DIM) { d -> rows.sumOf { it[d].toDouble() } / rows.size }
        return rows.map { row ->
            val v = FloatArray(DIM) { (row[it] - mean[it]).toFloat() }
            val norm = sqrt(v.sumOf { it.toDouble() * it }).coerceAtLeast(0.01)
            FloatArray(DIM) { (v[it] / norm).toFloat() }
        }
    }

    fun similarity(a: List<FloatArray>, b: List<FloatArray>): Double {
        if (a.isEmpty() || b.isEmpty() || max(a.size,b.size) > 1.65 * min(a.size,b.size)) return 0.0
        val left = center(a)
        val right = center(b)
        var prev = DoubleArray(b.size + 1) { 1e5 }
        prev[0] = 0.0
        for ((i, v) in left.withIndex()) {
            val cur = DoubleArray(b.size + 1) { 1e5 }
            for ((j, w) in right.withIndex()) {
                if (abs(i.toDouble()/a.size - j.toDouble()/b.size) > .27) continue
                var dot = 0.0
                for (k in v.indices) dot += v[k] * w[k]
                cur[j+1] = 1 - dot + minOf(prev[j], prev[j+1]+.06, cur[j]+.06)
            }
            prev = cur
        }
        return (1 - prev.last()/max(a.size,b.size)).coerceIn(0.0,1.0)
    }

    fun save(file: File, samples: List<List<FloatArray>>) {
        require(samples.size == 3)
        val tmp = File(file.parentFile, "nova.tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { out ->
            for (sample in samples) {
                out.writeInt(sample.size)
                sample.forEach { row -> row.forEach { out.writeFloat(it) } }
            }
        }
        check(tmp.renameTo(file))
    }

    fun load(file: File) = DataInputStream(file.inputStream().buffered()).use { input ->
        List(3) {
            val n = input.readInt()
            require(n in 18..95)
            List(n) { FloatArray(DIM) { input.readFloat() } }
        }
    }

    class Matcher(private val refs: List<List<FloatArray>>) {
        private val samples = ShortArray(120 * SIZE)
        private var count = 0
        private var quiet = 0
        private var noise = 35.0
        private var overloaded = false
        private val recent = DoubleArray(100) { 35.0 }
        private var pos = 0
        fun reset() { count = 0; quiet = 0; overloaded = false; samples.fill(0) }
        fun feed(chunk: ShortArray): Float? {
            var result: Float? = null
            for (off in chunk.indices step SIZE) {
                val level = rms(chunk,off)
                recent[pos++ % recent.size] = level
                if (pos == recent.size) { noise = recent.sorted()[15].coerceAtLeast(15.0); pos = 0 }
                val speech = level > max(55.0,noise * 2.6)
                if (count == 0 && !speech) {
                    if (level < noise) noise = .94*noise + .06*level
                    continue
                }
                if (count == 0) count = 12
                if (count < 120) {
                    chunk.copyInto(samples,count*SIZE,off,off+SIZE)
                    count++
                } else overloaded = true
                quiet = if (speech) 0 else quiet+1
                if (quiet >= 12) {
                    if (!overloaded && count >= 42) {
                        val phrase = try { extract(samples) } catch (_: IllegalArgumentException) { null }
                        if (phrase != null) {
                            val sims = refs.map { similarity(it,phrase) }.sortedDescending()
                            result = ((sims[0]+sims[1])/2).toFloat()
                        }
                    }
                    reset()
                }
            }
            return result
        }
    }
}
