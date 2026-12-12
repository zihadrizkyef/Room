package com.zihad.room.net

/**
 * Mendeteksi antrean kirim WiFi HP ini sendiri dari RTT ke HP lain.
 *
 * Kenapa perlu: di perjalanan 12 Des, M11 mengirim 52 paket/detik tanpa error, tetapi HP lain menerima
 * 0 paket darinya ±25 menit. Paketnya tidak hilang di udara — ia menumpuk di antrean kirim WiFi M11
 * (Bluetooth SCO mengganggu WiFi 2,4 GHz). Gejalanya: RTT ke *semua* HP meledak bersamaan ke hitungan
 * detik. Kalau RTT tinggi hanya ke satu HP, yang bermasalah HP itu/jalurnya, bukan antrean kita.
 *
 * Kelas ini murni (tanpa Android API) supaya bisa diuji JVM dan diputar ulang dari log perjalanan.
 *
 * Keputusan yang menentukan hasilnya:
 * - **Minimum per peer dalam jendela 10 detik**, bukan rata-rata. Antrean yang membengkak membuat RTT
 *   *tidak pernah turun*; minimum melihat itu. Rata-rata justru bisa tertutup sampel lama yang masih
 *   rendah tepat setelah macet mulai. Minimum juga membuat lonjakan sesaat (WiFi menyela 1 paket)
 *   tidak memicu apa-apa: satu sampel rendah saja sudah membersihkan status.
 * - **Ambang 1.000 ms.** Normal di log 15 & 21 Nov: p50 46–200 ms (12–18 ms saat MiFi dekat dan WiFi
 *   lega). Saat macet: 4.600–20.400 ms. Jadi 1 detik masih 5× di bawah angka macet dan 5–20× di atas
 *   angka normal — cukup jauh dari derau, dan memang gejalanya "hitungan detik", bukan 100 ms.
 * - **Wajib ≥ 2 peer, dan SEMUA peer harus di atas ambang.** Dengan satu peer, RTT tinggi sama
 *   mungkin berarti HP itu yang bermasalah atau jalurnya; menyalahkan antrean kita sendiri di situ
 *   akan menyesatkan (dan berbahaya kalau nanti dipakai untuk membuang frame di C2).
 *
 * Pemanggil memberi satu sampel per detik per peer (nilai `rttMs` dari jalur PONG yang sudah ada, jadi
 * tidak ada paket baru dan tidak ada tambahan delay). Sampel lama dibuang saat [evaluate] dipanggil:
 * setelah RTT pulih, status mati sendiri dalam ≤ [windowMs] tanpa perlu reset manual.
 */
class SendQueueHealth(
    private val windowMs: Long = WINDOW_MS,
    private val thresholdMs: Int = SELF_QUEUE_MS,
    /** Batas keras sampel per peer; jaring pengaman kalau pemanggil mengirim lebih rapat dari per detik. */
    private val maxSamplesPerPeer: Int = MAX_SAMPLES_PER_PEER,
) {
    /** RTT minimum satu peer selama jendela; dibawa keluar untuk baris log per peer. */
    data class PeerMin(val id: Int, val name: String, val minRttMs: Int)

    /** Hasil satu kali [evaluate]. [minRttMs] null = belum ada sampel sama sekali. */
    data class Snapshot(
        val selfQueue: Boolean,
        val minRttMs: Int?,
        val peers: List<PeerMin>,
    ) {
        companion object {
            val EMPTY = Snapshot(selfQueue = false, minRttMs = null, peers = emptyList())
        }
    }

    private class PeerWindow(val id: Int, var name: String) {
        val at = ArrayDeque<Long>()     // elapsedRealtime ms tiap sampel, urut lama → baru
        val rtt = ArrayDeque<Int>()
    }

    // Id peer, bukan nama: dua HP bisa bernama sama. Nama disimpan hanya untuk log.
    private val peers = HashMap<Int, PeerWindow>()

    /** Satu sampel RTT. [nowMs] = elapsedRealtime() milidetik di sisi HP ini. */
    fun sample(peerId: Int, peerName: String, rttMs: Int, nowMs: Long) {
        if (rttMs <= 0) return                      // 0/negatif = pengukuran gagal, jangan dianggap "bagus"
        val w = peers.getOrPut(peerId) { PeerWindow(peerId, peerName) }
        w.name = peerName
        w.at.addLast(nowMs)
        w.rtt.addLast(rttMs)
        trim(w, nowMs)
    }

    /** Hitung status untuk waktu [nowMs]. Sekaligus membuang sampel basi supaya memori tidak tumbuh. */
    fun evaluate(nowMs: Long): Snapshot {
        val mins = ArrayList<PeerMin>(peers.size)
        val it = peers.values.iterator()
        while (it.hasNext()) {
            val w = it.next()
            trim(w, nowMs)
            if (w.rtt.isEmpty()) { it.remove(); continue }
            var m = Int.MAX_VALUE
            for (v in w.rtt) if (v < m) m = v
            mins += PeerMin(w.id, w.name, m)
        }
        if (mins.isEmpty()) return Snapshot.EMPTY
        // Urut nama supaya baris log selalu sama urutannya (HashMap tidak menjamin urutan).
        mins.sortBy { it.name }
        val lowest = mins.minOf { it.minRttMs }
        return Snapshot(
            selfQueue = mins.size >= 2 && mins.all { it.minRttMs > thresholdMs },
            minRttMs = lowest,
            peers = mins,
        )
    }

    /**
     * Buang sampel di luar jendela dan kelebihan jumlah. Dipanggil tiap sampel dan tiap evaluate:
     * kelas ini hidup berjam-jam di perjalanan, jadi ukurannya harus tetap (≤ 10–11 sampel per peer
     * pada 1 sampel/detik).
     */
    private fun trim(w: PeerWindow, nowMs: Long) {
        val oldest = nowMs - windowMs
        while (w.at.isNotEmpty() && w.at.first() <= oldest) { w.at.removeFirst(); w.rtt.removeFirst() }
        while (w.rtt.size > maxSamplesPerPeer) { w.at.removeFirst(); w.rtt.removeFirst() }
    }

    // Untuk uji "jendela terbatas": ukuran penyimpanan harus tetap walau sampelnya 100.000.
    internal val peerCount get() = peers.size
    internal val sampleCount get() = peers.values.sumOf { it.rtt.size }

    companion object {
        /** Antrean membengkak terlihat dalam hitungan detik; 10 detik cukup untuk membedakan macet dari derau. */
        const val WINDOW_MS = 10_000L

        /** 1 detik: normal 12–18 ms (p50 log bagus 46–200 ms), macet 4.600–20.400 ms. */
        const val SELF_QUEUE_MS = 1_000

        /** 10 sampel/detik × 10 detik = 100; 64 sudah cukup longgar dan tetap kecil. */
        const val MAX_SAMPLES_PER_PEER = 64
    }
}
