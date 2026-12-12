package com.zihad.room

import com.zihad.room.net.SendQueueHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Angka di sini diambil dari log perjalanan nyata: normal 12–18 ms (MiFi dekat), dan baris `rtt=` M11
 * 12 Des yang macet: 8.744 / 15.686 / 16.240 / 18.174 / 20.394 ms, pulih ke 17 / 46 ms di menit ke-46.
 */
class SendQueueHealthTest {

    private val zhd = 1
    private val redmi = 2

    /**
     * Umpan satu sampel per detik untuk semua peer sekaligus (seperti tickLoop: tiap peer disampel
     * tiap detik). RTT tiap peer bergiliran dari daftarnya.
     */
    private fun feed(
        h: SendQueueHealth,
        startMs: Long,
        seconds: Int,
        peers: Map<Int, Pair<String, List<Int>>>,
    ): Long {
        var t = startMs
        repeat(seconds) { i ->
            for ((id, np) in peers) h.sample(id, np.first, np.second[i % np.second.size], t)
            t += 1_000
        }
        return t
    }

    private fun jam() = mapOf(
        zhd to ("zhd" to listOf(8_744, 15_686, 16_240, 18_174)),
        redmi to ("Redmi_A3" to listOf(8_953, 20_394, 11_799, 18_109)),
    )

    private fun normal() = mapOf(
        zhd to ("zhd" to listOf(12, 15, 18, 14)),
        redmi to ("Redmi_A3" to listOf(13, 17, 16, 12)),
    )

    @Test
    fun normalRttToEveryPeerStaysClear() {
        val h = SendQueueHealth()
        val t = feed(h, 0, 60, normal())
        val s = h.evaluate(t)
        assertFalse("RTT normal tidak boleh dianggap antrean macet", s.selfQueue)
        assertTrue(s.minRttMs in 12..18)
        assertEquals(2, s.peers.size)
    }

    @Test
    fun oneSlowPeerIsNotOurOwnQueue() {
        val h = SendQueueHealth()
        val t = feed(h, 0, 60, mapOf(
            zhd to ("zhd" to listOf(12, 15, 18)),                    // normal
            redmi to ("Redmi_A3" to listOf(12_000, 18_000, 15_000)), // lambat
        ))
        val s = h.evaluate(t)
        assertFalse("hanya satu peer lambat = peer/jalurnya, bukan antrean kita", s.selfQueue)
        assertEquals(12, s.peers.first { it.id == zhd }.minRttMs)
        assertEquals(12_000, s.peers.first { it.id == redmi }.minRttMs)
    }

    @Test
    fun singlePeerSlowNeverBlamesOurQueue() {
        val h = SendQueueHealth()
        val t = feed(h, 0, 30, mapOf(zhd to ("zhd" to listOf(16_240, 18_174))))
        assertFalse("dengan 1 peer tidak bisa dibedakan dari masalah HP itu", h.evaluate(t).selfQueue)
    }

    @Test
    fun allPeersInSecondsSetsSelfQueue() {
        val h = SendQueueHealth()
        val t = feed(h, 0, 30, jam())
        val s = h.evaluate(t)
        assertTrue("RTT semua peer hitungan detik = antrean kirim HP ini", s.selfQueue)
        assertEquals(8_744, s.minRttMs)   // nilai terkecil antar peer untuk baris S
    }

    @Test
    fun highSamplesCannotHoldStatusAfterRttRecovers() {
        val h = SendQueueHealth()
        var t = feed(h, 0, 30, jam())
        assertTrue(h.evaluate(t).selfQueue)

        // RTT pulih (angka nyata M11 menit ke-46: 17 dan 46 ms). Minimum = sampel baru langsung
        // menang atas tumpukan sampel lama; rata-rata akan tetap menyala di sini, minimum tidak.
        t = feed(h, t, 1, mapOf(
            zhd to ("zhd" to listOf(17)),
            redmi to ("Redmi_A3" to listOf(46)),
        ))
        assertFalse("satu sampel pulih sudah cukup: antrean tidak lagi menahan", h.evaluate(t).selfQueue)

        // Jendela penuh sampel rendah: tetap mati, tidak ada sisa yang menahan.
        t = feed(h, t, 10, mapOf(
            zhd to ("zhd" to listOf(17)),
            redmi to ("Redmi_A3" to listOf(46)),
        ))
        val s = h.evaluate(t)
        assertFalse("sampel lama tidak boleh menahan status menyala", s.selfQueue)
        assertEquals(17, s.minRttMs)
    }

    @Test
    fun samplesOlderThanWindowAreDiscarded() {
        val h = SendQueueHealth()
        val t = feed(h, 0, 30, jam())
        assertTrue(h.evaluate(t).selfQueue)

        // Tanpa sampel baru selama satu jendela penuh (mis. peer dihapus), angka detik yang lama
        // tidak boleh terus dihitung: jendela kosong = tidak ada kesimpulan.
        val s = h.evaluate(t + SendQueueHealth.WINDOW_MS)
        assertFalse(s.selfQueue)
        assertEquals(null, s.minRttMs)
        assertEquals(0, h.peerCount)
    }

    @Test
    fun storageStaysBoundedOver100kSamples() {
        val h = SendQueueHealth()
        // 100.000 sampel rapat (10 ms sekali) untuk 3 peer, seperti perjalanan berjam-jam.
        var t = 0L
        repeat(100_000) { i ->
            h.sample(zhd, "zhd", 12 + i % 7, t)
            h.sample(redmi, "Redmi_A3", 15 + i % 5, t)
            h.sample(3, "Galaxy_M11", 18 + i % 3, t)
            t += 10
        }
        assertTrue("sampel disimpan harus dibatasi", h.sampleCount <= 3 * SendQueueHealth.MAX_SAMPLES_PER_PEER)
        assertEquals(3, h.peerCount)

        // Peer yang lama tidak mengirim sampel lagi harus hilang seluruhnya, bukan menumpuk.
        val s = h.evaluate(t + 60_000)
        assertEquals(0, h.peerCount)
        assertFalse(s.selfQueue)
    }

    @Test
    fun peerThatStopsReportingIsDroppedFromWindow() {
        val h = SendQueueHealth()
        var t = feed(h, 0, 20, normal())
        assertEquals(2, h.evaluate(t).peers.size)

        // Redmi berhenti melapor; 15 detik kemudian jendelanya harus sudah kosong, tinggal zhd.
        t = feed(h, t, 15, mapOf(zhd to ("zhd" to listOf(12))))
        val s = h.evaluate(t)
        assertEquals(1, s.peers.size)
        assertEquals(zhd, s.peers.first().id)
        assertFalse(s.selfQueue)
    }
}
