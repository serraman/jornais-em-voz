package pt.jorge.podcast

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

class Piece(val file: File, val startSec: Double, val endSec: Double)

/**
 * Corta um MP3 em pedaços (ex.: 20 minutos) nas fronteiras dos frames,
 * sabendo o tempo exato de início de cada pedaço (funciona também com bitrate variável).
 */
object Mp3Split {

    private val BR_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val BR_V1_L2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
    private val BR_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    private val SR_V1 = intArrayOf(44100, 48000, 32000)

    /** Devolve (tamanho do frame, duração em segundos) ou null se não for um cabeçalho válido. */
    private fun header(b0: Int, b1: Int, b2: Int): Pair<Int, Double>? {
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val ver = (b1 shr 3) and 3          // 3 = MPEG1, 2 = MPEG2, 0 = MPEG2.5
        val layer = (b1 shr 1) and 3        // 1 = Layer III, 2 = Layer II
        if (ver == 1 || (layer != 1 && layer != 2)) return null
        val bri = (b2 shr 4) and 0xF
        val sri = (b2 shr 2) and 3
        if (bri == 0 || bri == 15 || sri == 3) return null
        val pad = (b2 shr 1) and 1
        val sr = SR_V1[sri] / (if (ver == 3) 1 else if (ver == 2) 2 else 4)
        val br = when {
            ver == 3 && layer == 1 -> BR_V1_L3[bri]
            ver == 3 -> BR_V1_L2[bri]
            else -> BR_V2[bri]
        } * 1000
        val samples = if (layer == 1 && ver != 3) 576 else 1152
        val len = samples / 8 * br / sr + pad
        if (len < 24) return null
        return len to samples.toDouble() / sr
    }

    /** Lê os frames: devolve as posições e tempos de início de cada frame, ou null se não for MP3. */
    private fun scan(f: File): Pair<LongArray, DoubleArray>? {
        RandomAccessFile(f, "r").use { raf ->
            val ch = raf.channel
            val size = ch.size()
            if (size > Int.MAX_VALUE) return null
            val buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size)
            var pos = 0
            if (size > 10 && buf.get(0) == 'I'.code.toByte() && buf.get(1) == 'D'.code.toByte() && buf.get(2) == '3'.code.toByte()) {
                val s = ((buf.get(6).toInt() and 0x7F) shl 21) or ((buf.get(7).toInt() and 0x7F) shl 14) or
                    ((buf.get(8).toInt() and 0x7F) shl 7) or (buf.get(9).toInt() and 0x7F)
                pos = 10 + s + (if ((buf.get(5).toInt() and 0x10) != 0) 10 else 0)
            }
            val positions = ArrayList<Long>(200_000)
            val times = ArrayList<Double>(200_000)
            var t = 0.0
            val end = size.toInt()
            while (pos + 4 <= end) {
                val h = header(buf.get(pos).toInt() and 0xFF, buf.get(pos + 1).toInt() and 0xFF, buf.get(pos + 2).toInt() and 0xFF)
                if (h != null && pos + h.first <= end) {
                    // Confirmar que o frame seguinte também é válido (evita falsos cabeçalhos).
                    val nx = pos + h.first
                    val nextOk = nx + 3 > end || header(buf.get(nx).toInt() and 0xFF, buf.get(nx + 1).toInt() and 0xFF, buf.get(nx + 2).toInt() and 0xFF) != null
                    if (nextOk) {
                        positions.add(pos.toLong()); times.add(t)
                        t += h.second
                        pos = nx
                        continue
                    }
                }
                pos++
            }
            if (positions.size < 50) return null
            positions.add(end.toLong()); times.add(t)
            return positions.toLongArray() to times.toDoubleArray()
        }
    }

    /** Duração total em segundos, ou null se não for MP3. */
    fun duration(f: File): Double? = scan(f)?.second?.last()

    /**
     * Corta [src] em pedaços de [pieceSec] segundos, só entre [fromSec] e [toSec] (se indicados).
     * Devolve null se o ficheiro não for MP3.
     */
    fun split(src: File, outDir: File, pieceSec: Int, fromSec: Double?, toSec: Double?): List<Piece>? {
        val (pos, times) = scan(src) ?: return null
        val total = times.last()
        val a = (fromSec ?: 0.0).coerceIn(0.0, total)
        val b = (toSec ?: total).coerceIn(a, total)
        if (b - a < 1) return emptyList()
        fun idx(sec: Double): Int {
            var i = times.binarySearch(sec)
            if (i < 0) i = -i - 1
            return i.coerceIn(0, times.size - 1)
        }
        outDir.mkdirs()
        val out = mutableListOf<Piece>()
        var start = a
        var n = 1
        RandomAccessFile(src, "r").use { raf ->
            val ch = raf.channel
            while (start < b - 1) {
                // Evitar um último pedaço muito curto: junta-o ao anterior.
                var stop = start + pieceSec
                if (b - stop < pieceSec * 0.25) stop = b
                val i0 = idx(start)
                val i1 = idx(stop)
                if (i1 <= i0) break
                val f = File(outDir, "parte_$n.mp3")
                f.outputStream().channel.use { dst -> ch.transferTo(pos[i0], pos[i1] - pos[i0], dst) }
                out += Piece(f, times[i0], times[i1])
                start = times[i1]
                n++
            }
        }
        return out
    }
}
