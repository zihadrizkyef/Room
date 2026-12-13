package com.zihad.room.log

import android.content.Context
import android.util.Log
import com.zihad.room.BuildConfig
import com.zihad.room.FlightLog
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * Mengunggah `ride-*.log` ke bucket Cloudflare R2 lewat Worker `room-log` (lihat `server/`).
 *
 * Tanpa library pihak ketiga: satu `PUT` per file, isinya log itu setelah digzip (~10x lebih kecil
 * dari teks mentah). Satu HP tidak menimpa file HP lain — nama objek dibuat Worker dari nama file +
 * waktu unggah, dan HP ini punya id acak sendiri yang disimpan di prefs.
 *
 * Hanya lewat ketukan tombol di Pengaturan: tidak ada unggahan otomatis, karena paket tambahan saat
 * MiFi sedang dipakai 3 HP bisa menambah delay. Semua fungsi di sini memblokir jaringan — panggil dari
 * thread latar.
 */
object LogUploader {
    private const val TAG = "RoomUpload"
    private const val PREFS = "logupload"
    private const val MAX_BYTES = 30L * 1024 * 1024   // batas yang sama dengan Worker

    /** True kalau build ini punya alamat + kunci unggah. Build lokal tanpa secret = false. */
    fun configured(): Boolean = BuildConfig.LOG_URL.isNotBlank() && BuildConfig.LOG_KEY.isNotBlank()

    /** Jumlah file yang belum terkirim; 0 berarti tombol tidak perlu apa-apa. */
    fun pendingCount(c: Context): Int = pending(c).size

    /**
     * Unggah semua file yang belum terkirim, satu per satu. [onProgress] menerima (selesai, total)
     * termasuk panggilan pertama (0, total).
     *
     * Mengembalikan jumlah file yang terkirim. Melempar [IllegalStateException] berisi kalimat siap
     * tampil bila jaringan/HTTP gagal — file yang sudah terkirim tetap ditandai, jadi mencoba lagi
     * melanjutkan sisanya tanpa mengirim ulang.
     */
    fun upload(c: Context, onProgress: (Int, Int) -> Unit): Int {
        check(configured()) { "Build ini tidak punya alamat unggah log." }
        val files = LogShare.logFiles(c)
        val all = entries(c)
        val sentSet = UploadPlan.prune(sent(c), all).toMutableSet()
        val todo = UploadPlan.pending(all, sentSet, FlightLog.activeName)
        val byName = files.associateBy { it.name }
        onProgress(0, todo.size)
        if (todo.isEmpty()) return 0

        val url = BuildConfig.LOG_URL.trimEnd('/')
        val device = deviceId(c)
        val dir = File(c.cacheDir, "upload").apply { mkdirs() }
        var done = 0
        for (e in todo) {
            val src = byName[e.name] ?: continue      // dihapus FlightLog di antara dua file
            val gz = File(dir, "${e.name}.gz")
            try {
                gzip(src, gz)
                if (gz.length() > MAX_BYTES) error("Log ${e.name} terlalu besar untuk diunggah.")
                put("$url/u/$device/${e.name}.gz", gz)
            } finally {
                gz.delete()
            }
            done++
            sentSet.add(UploadPlan.stamp(e))
            saveSent(c, sentSet)
            Log.i(TAG, "terkirim ${e.name} ($done/${todo.size})")
            onProgress(done, todo.size)
        }
        return done
    }

    /** Daftar file log yang akan atau sudah diunggah — dipakai layar Pengaturan untuk menjumlahkan. */
    fun entries(c: Context): List<UploadPlan.Entry> =
        LogShare.logFiles(c).map { UploadPlan.Entry(it.name, it.length(), it.lastModified()) }

    private fun pending(c: Context): List<UploadPlan.Entry> =
        UploadPlan.pending(entries(c), sent(c), FlightLog.activeName)

    /** Kalimat Indonesia untuk kegagalan jaringan. Kegagalan HTTP sudah berbahasa Indonesia sejak [reason]. */
    fun failureMessage(t: Throwable): String = when {
        t is UnknownHostException -> "Tidak ada internet — sambungkan HP ke WiFi atau data seluler."
        t is SocketTimeoutException -> "Server tidak menjawab. Coba lagi sebentar."
        t is IOException -> "Jaringan terputus di tengah jalan. Coba lagi."
        else -> t.message ?: "Coba lagi."
    }

    private fun put(url: String, body: File) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 60_000
            setRequestProperty("x-room-key", BuildConfig.LOG_KEY)
            setRequestProperty("Content-Type", "application/gzip")
            setRequestProperty("User-Agent", "room-app")
            setFixedLengthStreamingMode(body.length())
        }
        try {
            conn.outputStream.use { out -> body.inputStream().use { it.copyTo(out) } }
            val code = conn.responseCode
            if (code != 201 && code != 200) error(reason(code))
        } finally {
            conn.disconnect()
        }
    }

    private fun reason(code: Int): String = when (code) {
        401, 403 -> "Kunci unggah ditolak — perbarui Room ke versi terbaru."
        404 -> "Alamat unggah tidak dikenal — perbarui Room."
        413 -> "Log terlalu besar untuk diunggah."
        429 -> "Terlalu banyak unggahan. Coba lagi nanti."
        in 500..599 -> "Server log sedang gangguan (HTTP $code). Coba lagi."
        else -> "Unggahan ditolak (HTTP $code)."
    }

    private fun gzip(src: File, dst: File) {
        GZIPOutputStream(dst.outputStream().buffered()).use { out ->
            src.inputStream().use { it.copyTo(out) }
        }
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun sent(c: Context): Set<String> = prefs(c).getStringSet("sent", emptySet()) ?: emptySet()

    private fun saveSent(c: Context, sent: Set<String>) {
        prefs(c).edit().putStringSet("sent", sent).apply()
    }

    /** Id acak per pemasangan, supaya folder tiap HP di bucket berbeda dan tidak saling menimpa. */
    private fun deviceId(c: Context): String = prefs(c).getString("deviceId", null) ?: run {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        prefs(c).edit().putString("deviceId", id).apply()
        id
    }
}
