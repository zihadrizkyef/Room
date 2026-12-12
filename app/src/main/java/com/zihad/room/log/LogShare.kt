package com.zihad.room.log

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.zihad.room.update.Updater
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Mengirim catatan perjalanan (`FlightLog`) keluar dari HP tanpa kabel.
 *
 * Tidak ada server di aplikasi ini, jadi "unggah" berarti: semua log dibungkus satu zip lalu diserahkan
 * ke lembar berbagi Android — pengguna memilih WhatsApp, Drive, email, dan seterusnya. Zip-nya ada di
 * cache dan hanya berisi angka teknis (delay, paket hilang, gerbang suara); tidak ada rekaman suara.
 *
 * [buildArchive] membaca berkas → panggil dari thread latar. [openChooser] membuka UI → panggil dari
 * thread utama.
 */
object LogShare {

    private fun logDir(c: Context): File =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "logs")

    /** Log terbaru dulu, maksimal 12 seperti yang disimpan FlightLog. */
    fun logFiles(c: Context): List<File> =
        logDir(c).listFiles { f -> f.isFile && f.name.startsWith("ride-") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(12)
            ?: emptyList()

    /**
     * Bungkus semua log + satu berkas `info.txt` jadi zip di cache. Null kalau belum ada log atau
     * pembuatan zip gagal.
     */
    fun buildArchive(c: Context): File? {
        val files = logFiles(c)
        if (files.isEmpty()) return null
        return runCatching {
            val dir = File(c.cacheDir, "share").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }   // zip lama tidak perlu menumpuk
            val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
            val zip = File(dir, "room-log-$stamp.zip")
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                out.putNextEntry(ZipEntry("info.txt"))
                out.write(info(c, files).toByteArray())
                out.closeEntry()
                files.forEach { f ->
                    out.putNextEntry(ZipEntry("logs/${f.name}"))
                    f.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            zip
        }.getOrNull()
    }

    /** Serahkan zip ke lembar berbagi. False kalau tidak ada aplikasi yang bisa menerimanya. */
    fun openChooser(c: Context, zip: File): Boolean = runCatching {
        val uri: Uri = FileProvider.getUriForFile(c, "${c.packageName}.files", zip)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Room log ${deviceName(c)}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        c.startActivity(Intent.createChooser(send, "Kirim log"))
        true
    }.getOrDefault(false)

    /** Ringkasan singkat untuk ditampilkan di layar Pengaturan. */
    fun summary(c: Context): String {
        val files = logFiles(c)
        if (files.isEmpty()) return "Belum ada log"
        val kb = files.sumOf { it.length() } / 1024
        return "${files.size} file · ${if (kb >= 1024) "%.1f MB".format(kb / 1024f) else "$kb KB"}"
    }

    private fun info(c: Context, files: List<File>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val first = fmt.format(Date(files.minOf { it.lastModified() }))
        val last = fmt.format(Date(files.maxOf { it.lastModified() }))
        return buildString {
            appendLine("Room ${Updater.currentVersionName(c)} (versionCode ${Updater.currentVersion(c)})")
            appendLine("HP: ${deviceName(c)} (${Build.MANUFACTURER} ${Build.MODEL})")
            appendLine("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Log: ${first} s/d ${last}")
            appendLine("File: ${files.size}")
            appendLine()
            appendLine("Baris 'S' = HP ini, 'P' = tiap HP lain, 'EVT' = kejadian. Tanpa rekaman suara.")
        }
    }

    private fun deviceName(c: Context): String = runCatching {
        Settings.Global.getString(c.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
    }.getOrDefault(Build.MODEL)
}
