package com.zihad.room.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Patokan dari log perjalanan 12 Des 2026: apakah [VoiceGate] sekarang memang membuka gerbang
 * hampir sepanjang perjalanan saat motor berjalan (angin + mesin)?
 *
 * Fixture di `src/test/resources/voicegate/` adalah deret per detik hasil ekstraksi baris `S`
 * log FlightLog: `avg`, `peak`, `open`, `frames` (field `cap` di log). Data per **detik**, tidak
 * per frame, jadi simulasi di sini hanya pendekatan: bentuk gelombang dan sebaran dB di dalam
 * satu detik tidak pernah tercatat. Yang diuji bukan angka persis, melainkan perilaku kasarnya —
 * persen frame terbuka hasil simulasi harus dekat dengan persen yang benar-benar tercatat, supaya
 * perubahan algoritma (kartu A3) bisa dibuktikan mengubah perilaku di data nyata, bukan di tebakan.
 *
 * Batasan yang disadari:
 * - `avg` di log = rata-rata dBFS tiap frame, `peak` = frame terkeras; urutan dan sebaran dB di
 *   dalam detik hilang. Generator di bawah menebaknya (dua sisi eksponensial di sekitar `avg`
 *   dengan skala (peak-avg)/3), lalu rata-ratanya dikoreksi tepat ke `avg`.
 * - Persen hasil simulasi karena itu tidak boleh dituntut sama persis; toleransi 10 poin persen.
 *   Pada data 12 Des, model sebaran lain (seragam dalam dB, atau sempit + gusti) memberi 96-99%,
 *   jadi kesimpulan "terbuka terus" tidak bergantung pada tebakan sebaran itu.
 * - Detik ketika perangkat tidak merekam ~50 frame (log macet) dibuang saat ekstraksi.
 */
class VoiceGateWindTest {

    private data class Row(
        val sec: Int,
        val avg: Double,
        val peak: Double,
        val floor: Double,
        val open: Int,
        val frames: Int,
    )

    // ---------------------------------------------------------------- fixture

    private fun load(name: String): List<Row> {
        val stream = javaClass.getResourceAsStream("/voicegate/$name")
            ?: error("fixture tidak ditemukan: /voicegate/$name")
        val rows = mutableListOf<Row>()
        stream.bufferedReader().useLines { lines ->
            for (line in lines) {
                val text = line.trim()
                if (text.isEmpty() || text.startsWith("#")) continue
                val c = text.split(',')
                check(c.size == 6) { "baris fixture rusak: $text" }
                rows += Row(
                    sec = c[0].toInt(),
                    avg = c[1].toDouble(),
                    peak = c[2].toDouble(),
                    floor = c[3].toDouble(),
                    open = c[4].toInt(),
                    frames = c[5].toInt(),
                )
            }
        }
        return rows
    }

    // -------------------------------------------------------- frame sintetis

    /** Deret bilangan acak deterministik (hanya untuk uji; sebaran per frame di dalam detik tidak diketahui). */
    private class Lcg(seed: Long) {
        private var state = seed
        private fun next(): Long {
            state = state * 6364136223846793005L + 1442695040888963407L
            return state
        }
        fun nextDouble(): Double = (next() ushr 11).toDouble() / (1L shl 53).toDouble()
        fun nextInt(bound: Int): Int = floor(nextDouble() * bound).toInt().coerceIn(0, bound - 1)
    }

    /**
     * dBFS tiap frame dalam satu detik, dibuat supaya cocok dengan statistik log:
     * rata-rata = [Row.avg], frame terkeras = [Row.peak].
     */
    private fun frameDbs(row: Row, rnd: Lcg): DoubleArray {
        val n = row.frames
        val out = DoubleArray(n)
        if (row.peak <= -85.0) {          // detik yang seluruhnya sunyi digital
            out.fill(-90.0)
            return out
        }
        // Angin bergusti: kebanyakan frame di bawah rata-rata, sesekali melonjak ke `peak`.
        val scale = max(1.0, row.peak - row.avg) / 3.0
        var sum = 0.0
        for (i in 0 until n) {
            val mag = -scale * ln(rnd.nextDouble() + 1e-9)
            val db = if (rnd.nextDouble() < 0.7) row.avg - mag else row.avg + mag
            out[i] = db
            sum += db
        }
        // Geser supaya rata-rata dB tepat `avg`; jepit ke rentang yang mungkin secara fisik.
        val shift = row.avg - sum / n
        for (i in 0 until n) out[i] = (out[i] + shift).coerceIn(-89.0, row.peak)
        out[rnd.nextInt(n)] = row.peak

        // SCO Bluetooth kadang mengirim frame nol di tengah bising (terbukti di log: floor -89.9).
        // Berapa seringnya tidak tercatat, jadi dipakai laju tetap 1 dari 200 frame dan dibatasi.
        if (n > 200) {
            for (i in 199 until n step 200) if (out[i] < row.peak) out[i] = -90.0
        }
        return out
    }

    private fun synth(db: Double, rnd: Lcg, out: ShortArray) {
        if (db <= -85.0) { out.fill(0); return }
        // Dua nada dengan frekuensi & fase acak per frame (bukan satu nada murni terus-menerus),
        // lalu digeser ke RMS yang tepat. Puncak tetap < 32767 untuk rentang dB di fixture ini.
        val f1 = 180.0 + rnd.nextDouble() * 820.0
        val f2 = f1 * (1.5 + rnd.nextDouble() * 1.5)
        val a2 = 0.15 + rnd.nextDouble() * 0.35
        var p1 = rnd.nextDouble()
        var p2 = rnd.nextDouble()
        val d1 = f1 / SAMPLE_RATE
        val d2 = f2 / SAMPLE_RATE
        val tmp = DoubleArray(FRAME)
        var sum = 0.0
        for (i in 0 until FRAME) {
            val v = osc(p1) + a2 * osc(p2)
            tmp[i] = v
            sum += v * v
            p1 += d1; if (p1 >= 1.0) p1 -= 1.0
            p2 += d2; if (p2 >= 1.0) p2 -= 1.0
        }
        val targetRms = 32768.0 * 10.0.pow(db / 20.0)
        var gain = targetRms / sqrt(sum / FRAME)
        var peakAbs = 0.0
        for (i in 0 until FRAME) peakAbs = max(peakAbs, abs(tmp[i]))
        if (peakAbs * gain > 32767.0) gain = 32767.0 / peakAbs
        for (i in 0 until FRAME) {
            out[i] = (tmp[i] * gain).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Gelombang sinus dari tabel, fase dalam putaran (0..1). */
    private fun osc(phase: Double): Double {
        val p = (phase - floor(phase)) * SINE_SIZE
        val i = p.toInt() and (SINE_SIZE - 1)
        val frac = p - floor(p)
        return SINE[i] + (SINE[(i + 1) and (SINE_SIZE - 1)] - SINE[i]) * frac
    }

    // ------------------------------------------------------------------ uji

    /**
     * Umpankan seluruh deret fixture ke satu [VoiceGate] berurutan (seperti captureLoop yang
     * memegang satu gate selama sesi), lalu bandingkan persen frame terbuka dengan log.
     */
    private fun simulate(rows: List<Row>): Double {
        val gate = VoiceGate(hangoverFrames = 400 / FRAME_MS)   // sama dengan RoomEngine
        val rnd = Lcg(SEED)
        val frame = ShortArray(FRAME)
        var open = 0L
        var total = 0L
        for (row in rows) {
            for (db in frameDbs(row, rnd)) {
                synth(db, rnd, frame)
                if (gate.isOpen(frame)) open++
                total++
            }
        }
        return 100.0 * open / total
    }

    private fun loggedOpenPercent(rows: List<Row>): Double =
        100.0 * rows.sumOf { it.open.toLong() } / rows.sumOf { it.frames.toLong() }

    private fun pct(v: Double) = String.format(Locale.US, "%.1f%%", v)

    @Test fun fixtureWajarDanTidakRusakSaatDiekstrak() {
        for (name in FIXTURES) {
            val rows = load(name)
            assertTrue("$name kosong", rows.size > 500)
            var prevSec = -1
            for (r in rows) {
                assertTrue("$name: detik harus naik", r.sec > prevSec)
                prevSec = r.sec
                assertTrue("$name: frames ${r.frames} di luar jendela 1 detik", r.frames in 40..60)
                // open boleh frames+1: logSnapshot membaca capFrames lalu capOpen secara
                // berurutan, jadi satu frame bisa terhitung terbuka setelah jumlah frame dibaca.
                assertTrue("$name: open ${r.open} vs frames ${r.frames}", r.open in 0..r.frames + 2)
                assertTrue("$name: peak < avg", r.peak >= r.avg - 0.05)
                assertTrue("$name: avg tidak masuk akal", r.avg in -90.5..0.0)
                assertTrue("$name: floor tidak masuk akal", r.floor in -91.0..0.0)
            }
        }
    }

    // Data 12 Des: gerbang nyaris tidak pernah menutup. Ini patokan kartu A3: kalau algoritma
    // lantai bising diganti, dua uji di bawah harus berubah (dan itu memang yang diharapkan).
    @Test fun gerbangTerbukaHampirTerusSaatAnginMotorOppo() {
        val rows = load("oppo_20261212.tsv")
        val logged = loggedOpenPercent(rows)
        val sim = simulate(rows)
        println("Oppo 12 Des: log ${pct(logged)}, simulasi ${pct(sim)}")
        assertEquals(
            "persen terbuka simulasi harus dekat dengan log Oppo (data per detik, bukan per frame)",
            logged, sim, TOLERANCE_POINTS,
        )
        assertTrue(
            "log Oppo mencatat ${pct(logged)} terbuka; algoritma sekarang harus mereproduksi ini, dapat ${pct(sim)}",
            sim >= 90.0,
        )
    }

    @Test fun gerbangTerbukaHampirTerusSaatAnginMotorM11() {
        val rows = load("m11_20261212.tsv")
        val logged = loggedOpenPercent(rows)
        val sim = simulate(rows)
        println("M11 12 Des: log ${pct(logged)}, simulasi ${pct(sim)}")
        assertEquals(
            "persen terbuka simulasi harus dekat dengan log M11 (data per detik, bukan per frame)",
            logged, sim, TOLERANCE_POINTS,
        )
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME = 320               // 20 ms
        const val FRAME_MS = 20
        const val SEED = 20_261_212L
        const val TOLERANCE_POINTS = 10.0   // poin persen; sebaran di dalam detik tidak diketahui
        val FIXTURES = listOf("oppo_20261212.tsv", "m11_20261212.tsv")
        const val SINE_SIZE = 4096
        val SINE = DoubleArray(SINE_SIZE) { sin(2 * PI * it / SINE_SIZE) }
    }
}
