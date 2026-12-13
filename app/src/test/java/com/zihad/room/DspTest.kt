package com.zihad.room

import com.zihad.room.audio.Dsp
import com.zihad.room.audio.HighPass
import com.zihad.room.audio.VoiceGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class DspTest {
    private fun rms(b: ShortArray) = sqrt(b.sumOf { it.toDouble() * it } / b.size)

    private fun tone(hz: Double, n: Int = 16000) =
        ShortArray(n) { (8000 * sin(2 * PI * hz * it / 16000)).toInt().toShort() }

    /** Nada stabil dengan RMS tepat [dbfs] (dBFS), untuk meniru bising latar yang mantap. */
    private fun steady(dbfs: Double, n: Int = 320, hz: Double = 250.0): ShortArray {
        val amplitude = 32768.0 * Math.pow(10.0, dbfs / 20.0) * sqrt(2.0)
        return ShortArray(n) { (amplitude * sin(2 * PI * hz * it / 16000)).toInt().toShort() }
    }

    @Test fun highPassCutsEngineRumbleKeepsVoice() {
        val rumble = tone(50.0); HighPass(16000).process(rumble)
        val voice = tone(1000.0); HighPass(16000).process(voice)
        val tail = { b: ShortArray -> b.copyOfRange(4000, b.size) }   // lewati transien awal
        assertTrue("50 Hz harus turun banyak", rms(tail(rumble)) < 8000 / sqrt(2.0) * 0.15)
        assertTrue("1 kHz harus tetap", rms(tail(voice)) > 8000 / sqrt(2.0) * 0.95)
    }

    @Test fun softClipIsContinuousAndBounded() {
        assertEquals(0.3f, Dsp.softClip(0.3f), 1e-6f)
        assertEquals(Dsp.softClip(0.5f), Dsp.softClip(0.50001f), 1e-3f)
        assertTrue(abs(Dsp.softClip(5f)) <= 1f)
        assertTrue(Dsp.softClip(0.8f) < 0.8f)
        assertEquals(-Dsp.softClip(0.9f), Dsp.softClip(-0.9f), 1e-6f)
    }

    @Test fun mixNeverWrapsAround() {
        val loud = ShortArray(160) { 30000 }
        val out = ShortArray(160)
        Dsp.mix(listOf(loud, loud, loud), 1f, out)
        assertTrue(out.all { it > 0 })
    }

    @Test fun voiceGateOpensOnSpeechHoldsThenCloses() {
        val gate = VoiceGate(hangoverFrames = 5)
        val quiet = ShortArray(320) { if (it % 2 == 0) 30 else -30 }          // ~ -60 dBFS
        val speech = ShortArray(320) { (6000 * sin(2 * PI * 300 * it / 16000)).toInt().toShort() }
        repeat(20) { assertFalse(gate.isOpen(quiet)) }
        assertTrue(gate.isOpen(speech))
        repeat(4) { assertTrue("hangover", gate.isOpen(quiet)) }
        assertFalse(gate.isOpen(quiet))
    }

    @Test fun voiceGateLearnsSteadyWindAsBackground() {
        val gate = VoiceGate(hangoverFrames = 5, floorRiseDbPerFrame = 0.5)
        val wind = ShortArray(320) { (2000 * sin(2 * PI * 200 * it / 16000)).toInt().toShort() }
        repeat(200) { gate.isOpen(wind) }
        assertFalse("angin stabil tidak boleh membuka gerbang terus", gate.isOpen(wind))
        val louder = ShortArray(320) { (12000 * sin(2 * PI * 300 * it / 16000)).toInt().toShort() }
        assertTrue(gate.isOpen(louder))
    }

    @Test fun voiceGateStaysOpenThroughLongContinuousSinging() {
        val gate = VoiceGate(hangoverFrames = 20)
        val quiet = ShortArray(320) { if (it % 2 == 0) 30 else -30 }
        val singing = ShortArray(320) { (6000 * sin(2 * PI * 300 * it / 16000)).toInt().toShort() }
        repeat(50) { gate.isOpen(quiet) }
        assertTrue(gate.isOpen(singing))
        // 30 detik bernyanyi tanpa jeda tidak boleh membuat gerbang menutup di tengah.
        repeat(30 * 50) { assertTrue("frame $it", gate.isOpen(singing)) }
    }

    @Test fun levelIsZeroForSilence() {
        assertEquals(0f, Dsp.level(ShortArray(160)), 0f)
        assertTrue(Dsp.level(tone(440.0, 160)) > 0.5f)
    }

    // SCO/Bluetooth kadang mengirim satu frame nol (sunyi digital, -90 dBFS) di tengah bising.
    // Frame itu tidak boleh dianggap "bising paling pelan" — kalau lantai ikut jatuh ke -90,
    // gerbang terbuka terus puluhan menit karena naiknya cuma ~1 dB/detik.
    @Ignore("A1 dibatalkan sementara untuk uji jalan A/B")
    @Test fun steadyNoiseWithOccasionalDigitalSilenceStaysClosed() {
        val gate = VoiceGate(hangoverFrames = 5)
        val noise = steady(-48.0)
        repeat(20) { assertFalse("bising stabil tidak boleh membuka", gate.isOpen(noise)) }

        gate.isOpen(ShortArray(320))   // semua nol → dbfs tepat -90.0

        repeat(20) { assertFalse("frame sunyi digital tidak boleh menjatuhkan lantai", gate.isOpen(noise)) }
        assertTrue("lantai harus tetap di sekitar -48 dB, bukan -90", abs(gate.floor + 48.0) < 2.0)
    }

    // HP yang baru mulai bisa memberi frame sunyi digital lebih dulu. Lantai tidak boleh dipaku
    // di -90 olehnya, karena butuh ~1 jam kenaikan pelan untuk menyusul bising sungguhan.
    @Ignore("A1 dibatalkan sementara untuk uji jalan A/B")
    @Test fun leadingDigitalSilenceDoesNotPinFloorToMinus90() {
        val gate = VoiceGate(hangoverFrames = 5)
        repeat(10) { assertFalse(gate.isOpen(ShortArray(320))) }
        assertTrue("lantai belum boleh diinisialisasi dari frame sunyi", gate.floor.isNaN())

        val noise = steady(-48.0)
        repeat(20) { assertFalse("bising stabil tidak boleh membuka", gate.isOpen(noise)) }
        assertTrue("lantai harus mengikuti bising nyata, bukan -90", abs(gate.floor + 48.0) < 2.0)
    }
}
