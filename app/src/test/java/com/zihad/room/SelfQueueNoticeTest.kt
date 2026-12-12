package com.zihad.room

import com.zihad.room.net.SelfQueueNotice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Patokan perilaku kartu peringatan antrean kirim: lonjakan sesaat tidak boleh membuat kartu berkedip,
 * macet sungguhan harus tampil, dan pulih harus langsung hilang.
 */
class SelfQueueNoticeTest {

    /** Sampel 1 Hz, seperti tickLoop memanggil ini tiap detik. */
    private fun feed(n: SelfQueueNotice, active: List<Boolean>, startMs: Long = 0L): Boolean {
        var shown = false
        active.forEachIndexed { i, a -> shown = n.update(a, startMs + i * 1_000L) }
        return shown
    }

    @Test
    fun oneSecondSpikeDoesNotShow() {
        val n = SelfQueueNotice()
        // RTT naik 1 detik lalu turun lagi: kartu tidak boleh sempat muncul.
        assertFalse(feed(n, listOf(true, false, false, false)))
    }

    @Test
    fun twoSecondsIntermittentDoesNotShow() {
        val n = SelfQueueNotice()
        // Menyala 1–2 detik, mati, menyala lagi 2 detik: belum cukup bukti.
        assertFalse(feed(n, listOf(true, true, false, true, true, false, true, true)))
    }

    @Test
    fun showsOnlyAfterConfirmWindow() {
        val n = SelfQueueNotice()
        assertFalse("detik ke-1", n.update(true, 0))
        assertFalse("detik ke-2", n.update(true, 1_000))
        assertFalse("detik ke-3", n.update(true, 2_000))
        assertTrue("detik ke-4: sudah 3 detik berturut-turut", n.update(true, 3_000))
    }

    @Test
    fun fiveSecondsConsecutiveShows() {
        val n = SelfQueueNotice()
        // M11 12 Des: macet bertahan menit-menitan, bukan detik. Kartu wajib tampil.
        assertTrue(feed(n, List(5) { true }))
    }

    @Test
    fun hidesAsSoonAsQueueRecovers() {
        val n = SelfQueueNotice()
        assertTrue(feed(n, List(6) { true }))
        assertFalse("RTT turun ke angka normal", n.update(false, 6_000))
        assertFalse(n.update(false, 7_000))
    }

    @Test
    fun recoveryResetsCreditForNextBurst() {
        val n = SelfQueueNotice()
        assertTrue(feed(n, List(6) { true }))
        assertFalse(n.update(false, 6_000))
        // Macet lagi, tapi baru 2 detik: sisa waktu macet sebelumnya tidak boleh dipakai.
        assertFalse(n.update(true, 7_000))
        assertFalse(n.update(true, 8_000))
        assertFalse(n.update(true, 9_000))
        assertTrue(n.update(true, 10_000))
    }

    @Test
    fun neverActiveStaysHidden() {
        val n = SelfQueueNotice()
        assertFalse(feed(n, List(30) { false }))
    }
}
