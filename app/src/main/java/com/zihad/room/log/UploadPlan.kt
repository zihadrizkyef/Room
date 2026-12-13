package com.zihad.room.log

/**
 * Memilih file log yang perlu diunggah. Dipisah dari Android supaya bisa diuji di JVM.
 *
 * Aturannya: sesi yang masih ditulis tidak ikut, file yang sudah terkirim tidak dikirim ulang, dan
 * urutannya dari yang paling lama supaya unggahan yang terputus di tengah tetap meninggalkan catatan
 * lama yang lengkap di server.
 */
object UploadPlan {

    /** Satu file log sebagaimana terlihat di disk. */
    data class Entry(val name: String, val size: Long, val modified: Long)

    /**
     * Tanda "sudah terkirim". Ukuran dan waktu ikut disimpan: kalau file yang sama bertambah panjang
     * (mis. sesi masih berjalan saat diunggah), ia dianggap file baru.
     */
    fun stamp(e: Entry): String = "${e.name}|${e.size}|${e.modified}"

    fun pending(all: List<Entry>, sent: Set<String>, active: String?): List<Entry> =
        all.filter { it.name != active && stamp(it) !in sent }
            .sortedBy { it.modified }

    /** Buang tanda milik file yang sudah dihapus FlightLog, supaya daftar di prefs tidak tumbuh selamanya. */
    fun prune(sent: Set<String>, all: List<Entry>): Set<String> {
        val live = all.mapTo(HashSet()) { stamp(it) }
        return sent.intersect(live)
    }
}
