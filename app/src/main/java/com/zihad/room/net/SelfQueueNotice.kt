package com.zihad.room.net

/**
 * Menahan peringatan "antrean kirim HP ini macet" sebentar sebelum ditampilkan.
 *
 * Kenapa perlu ditahan: isi peringatannya adalah RTT ke semua peer di atas 1 detik
 * ([SendQueueHealth]). Jendela 10 detiknya sudah meredam lonjakan satu paket, tetapi minimumnya bisa
 * ikut turun-naik ketika WiFi tersendat-sendat atau peer baru saja masuk — kartu oranye yang muncul
 * hilang-timbul di depan mata lebih buruk daripada tidak ada kartu. Karena itu peringatan baru tampil
 * setelah keadaannya bertahan [confirmMs] sungguhan.
 *
 * Arahnya sengaja asimetris: **tampil perlu bukti, hilang tidak.** Begitu antrean pulih (satu sampel
 * RTT rendah saja), kartu langsung hilang — peringatan yang masih menempel setelah suara lancar lagi
 * membuat orang mencari masalah yang sudah tidak ada.
 *
 * Kelas murni (tanpa Android API) supaya bisa diuji JVM. Pemanggil memberi waktu [nowMs] sendiri
 * (elapsedRealtime di aplikasi) dan memanggil [update] sekali per detik, kemudian menyimpan hasilnya.
 */
class SelfQueueNotice(
    /** Lama keadaan harus bertahan sebelum kartu tampil. 3 detik = 3 sampel berturut-turut di 1 Hz. */
    private val confirmMs: Long = CONFIRM_MS,
) {
    /** Awal rentetan "menyala"; -1 = sedang tidak menyala. */
    private var onSince = -1L
    private var showing = false

    /**
     * Makan satu sampel keadaan. Mengembalikan apakah kartu harus tampil saat ini.
     *
     * [active] = [SendQueueHealth.Snapshot.selfQueue] untuk detik ini.
     */
    fun update(active: Boolean, nowMs: Long): Boolean {
        if (!active) {
            // Pulih: langsung hilang, dan sisa waktu "menyala" tidak ditabung untuk lonjakan berikutnya.
            onSince = -1L
            showing = false
            return false
        }
        if (onSince < 0L) onSince = nowMs
        if (!showing && nowMs - onSince >= confirmMs) showing = true
        return showing
    }

    // Ukuran penyimpanan tetap (dua angka): kelas ini hidup berjam-jam selama perjalanan.

    companion object {
        /**
         * 3 detik: cukup untuk membuang lonjakan sesaat (1–2 detik, terlihat di log saat RTT naik
         * sebentar lalu turun lagi), tetapi masih jauh lebih cepat daripada orang menyadari suaranya
         * tidak sampai — jadi peringatan tetap muncul saat macet sungguhan (bertahan menit-menitan).
         */
        const val CONFIRM_MS = 3_000L
    }
}
