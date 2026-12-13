package com.zihad.room.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Aturan versi, dipisah dari Android supaya bisa di-test. */
object UpdateRule {
    /** Tag rilis "v12" → 12. Selain itu (mis. "beta") diabaikan. */
    fun versionOf(tag: String?): Long? = tag?.trim()?.removePrefix("v")?.toLongOrNull()

    fun isNewer(tag: String?, current: Long): Boolean = (versionOf(tag) ?: return false) > current

    /**
     * Semver dari judul rilis ("Room 2.13.0" → "2.13.0"), hanya untuk ditampilkan. Judul rilis lama
     * ("Room v12") tidak punya semver → null, dan UI kembali ke tag. Perbandingan versi tetap pakai tag.
     */
    fun semverOf(name: String?): String? = name?.let { SEMVER.find(it)?.value }

    private val SEMVER = Regex("""\d+\.\d+\.\d+""")
}

/** Hasil memulai pemasangan; UI memakai ini untuk memilih pesan yang tepat. */
enum class InstallResult { STARTED, NEED_PERMISSION, NOTHING }

/**
 * Pembaruan **manual** dari GitHub Releases. Tidak ada cek di latar belakang dan tidak ada pemasangan
 * diam-diam: pengguna membuka Pengaturan, mengetuk "Cek pembaruan", lalu "Unduh" dan "Pasang".
 * Alasannya: pemasangan memakan puluhan detik, dan memasangnya tanpa diminta (mis. saat Stop) membuat
 * aplikasi tidak bisa langsung dipakai lagi di jalan.
 *
 * Semua fungsi di sini memblokir jaringan/berkas — panggil dari thread latar.
 */
object Updater {
    private const val TAG = "RoomUpdate"
    private const val API = "https://api.github.com/repos/zihadrizkyef/Room/releases/latest"
    private const val ASSET = "room.apk"
    private const val PREFS = "update"

    /** Satu rilis yang lebih baru dari yang terpasang. */
    data class Release(val tag: String, val version: Long, val sizeBytes: Long, val url: String, val semver: String?) {
        /** Nama yang dilihat pengguna: "v2.13.0" bila judul rilis punya semver, selain itu tag "v<N>". */
        val label: String get() = semver?.let { "v$it" } ?: tag
    }

    private fun staged(c: Context) = File(c.cacheDir, "update/room.apk")

    fun currentVersion(c: Context): Long =
        c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode

    fun currentVersionName(c: Context): String =
        runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "?"

    /**
     * Rilis terbaru di GitHub kalau lebih baru dari yang terpasang; null berarti sudah terbaru.
     * Melempar [IllegalStateException] bila jaringan/HTTP gagal — pemanggil yang memilih pesannya.
     */
    fun check(c: Context): Release? {
        val conn = open(API)
        try {
            conn.checkOk()
            val json = JSONObject(conn.inputStream.use { it.readBytes().decodeToString() })
            val tag = json.optString("tag_name")
            val version = UpdateRule.versionOf(tag) ?: return null
            if (!UpdateRule.isNewer(tag, currentVersion(c))) return null
            val assets = json.getJSONArray("assets")
            val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name") == ASSET }
                ?: error("Rilis $tag tidak punya $ASSET")
            val semver = UpdateRule.semverOf(json.optString("name"))
            return Release(tag, version, asset.optLong("size"), asset.getString("browser_download_url"), semver)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Unduh APK ke cache. [onProgress] menerima 0..100, atau null bila ukuran total tidak diketahui.
     * APK diverifikasi (nama paket + versi) sebelum dianggap siap; kalau tidak cocok, dibuang.
     */
    fun download(c: Context, release: Release, onProgress: (Int?) -> Unit) {
        val file = staged(c)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "room.apk.part")
        val conn = open(release.url)
        try {
            conn.checkOk()
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: release.sizeBytes
            var read = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        read += n
                        onProgress(if (total > 0) (read * 100 / total).toInt().coerceIn(0, 100) else null)
                    }
                }
            }
            file.delete()
            check(tmp.renameTo(file)) { "gagal menyimpan APK" }
            if (stagedVersion(c) != release.version) {
                file.delete()
                error("APK yang diunduh bukan versi ${release.tag}")
            }
            onProgress(100)
            Log.i(TAG, "update ${release.tag} siap dipasang")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    /** Versi APK yang sudah diunduh dan siap dipasang, atau null. */
    fun stagedVersion(c: Context): Long? {
        val f = staged(c).takeIf { it.exists() } ?: return null
        return c.packageManager.getPackageArchiveInfo(f.path, 0)
            ?.takeIf { it.packageName == c.packageName }?.longVersionCode
    }

    /** True kalau APK baru sudah diunduh dan layak dipasang. */
    fun hasStaged(c: Context): Boolean {
        val v = stagedVersion(c) ?: return false
        if (v <= currentVersion(c)) { staged(c).delete(); return false }
        return true
    }

    fun discard(c: Context) {
        staged(c).delete()
    }

    /**
     * Pasang APK yang sudah diunduh. Pemanggilan pertama biasanya berakhir [InstallResult.NEED_PERMISSION]:
     * Android membuka layar izin "pasang aplikasi tidak dikenal", lalu pengguna mengetuk Pasang lagi.
     * Android 12+ memasang tanpa dialog; Android 11 ke bawah minta satu ketukan "Pasang".
     */
    fun install(c: Context): InstallResult {
        if (!hasStaged(c)) return InstallResult.NOTHING
        if (isInstalling(c)) return InstallResult.STARTED
        if (!c.packageManager.canRequestPackageInstalls()) {
            // Tidak ada penanda "sudah pernah ditanya": tombol ini selalu diketuk pengguna sendiri,
            // jadi membuka layar izin lagi bukan menagih.
            runCatching {
                c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return InstallResult.NEED_PERMISSION
        }
        return runCatching {
            val file = staged(c)
            val installer = c.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { s ->
                s.openWrite("room.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    s.fsync(out)
                }
                val pi = PendingIntent.getBroadcast(c, id, Intent(c, UpdateReceiver::class.java),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong("installing", System.currentTimeMillis()).apply()
                s.commit(pi.intentSender)
            }
            InstallResult.STARTED
        }.getOrElse {
            Log.w(TAG, "install gagal: ${it.message}")
            InstallResult.NOTHING
        }
    }

    /**
     * True selama pemasangan masih berjalan di latar belakang (bisa puluhan detik). Dipakai UI untuk
     * menampilkan "Memperbarui…" dan mencegah sesi pemasangan ganda kalau aplikasi dibuka lagi.
     * Kedaluwarsa 3 menit supaya tidak macet selamanya kalau hasilnya tidak pernah datang.
     */
    fun isInstalling(c: Context): Boolean {
        val since = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("installing", 0)
        return System.currentTimeMillis() - since < 3 * 60_000
    }

    fun clearInstalling(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("installing").apply()
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "room-app")
        setRequestProperty("Accept", "application/vnd.github+json")
    }

    private fun HttpURLConnection.checkOk() {
        val code = responseCode
        check(code == 200) {
            if (code == 403) "GitHub membatasi permintaan, coba lagi nanti" else "HTTP $code"
        }
    }
}
