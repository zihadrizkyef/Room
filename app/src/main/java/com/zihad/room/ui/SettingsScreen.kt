package com.zihad.room.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zihad.room.log.LogShare
import com.zihad.room.log.LogUploader
import com.zihad.room.update.InstallResult
import com.zihad.room.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Keadaan baris pembaruan, satu per satu. */
private sealed interface UpdateUi {
    data object Idle : UpdateUi
    data object Checking : UpdateUi
    data object Latest : UpdateUi
    data class Available(val release: Updater.Release) : UpdateUi
    data class Downloading(val pct: Int?) : UpdateUi
    data class Ready(val label: String) : UpdateUi
    data class Failed(val message: String, val release: Updater.Release? = null) : UpdateUi
    data object Installing : UpdateUi
}

/** Keadaan baris log: mengunggah satu per satu ke server, tidak pernah otomatis. */
private sealed interface LogUi {
    data object Idle : LogUi
    data class Sending(val done: Int, val total: Int) : LogUi
    data class Sent(val count: Int) : LogUi
    data class Failed(val message: String) : LogUi
}

/**
 * Pengaturan: dua urusan saja, perbarui APK dan kirim log. Satu baris per urusan dengan garis tipis —
 * ritme yang sama dengan daftar HP di layar utama — status besar di kiri, aksi sebagai pil di kanan.
 *
 * Tidak ada cek/unduh/pasang/unggah otomatis di tempat lain: semuanya karena diketuk di sini, supaya
 * membuka aplikasi, mengobrol, atau menekan Stop tidak pernah memakan bandwidth MiFi tanpa diminta.
 * Obrolan tetap jalan selama layar ini terbuka (RoomService tidak disentuh).
 */
@Composable
fun SettingsScreen(onBack: () -> Unit, onInstalling: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var update by remember { mutableStateOf(initialUpdate(context)) }
    var installHint by remember { mutableStateOf<String?>(null) }
    val logSummary = remember { LogShare.summary(context) }
    val hasLogs = remember { LogShare.logFiles(context).isNotEmpty() }
    val canUpload = remember { LogUploader.configured() }
    var pendingLogs by remember { mutableStateOf(if (canUpload) LogUploader.pendingCount(context) else 0) }
    var logUi by remember { mutableStateOf<LogUi>(LogUi.Idle) }
    var sharing by remember { mutableStateOf(false) }
    var shareFailed by remember { mutableStateOf(false) }
    val version = remember { Updater.currentVersionName(context) }

    fun checkUpdate() {
        update = UpdateUi.Checking
        installHint = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Updater.check(context) } }
            update = result.fold(
                onSuccess = { r -> if (r == null) UpdateUi.Latest else UpdateUi.Available(r) },
                onFailure = { UpdateUi.Failed("Gagal memeriksa pembaruan. ${it.message ?: "Periksa internet."}") },
            )
        }
    }

    fun download(release: Updater.Release) {
        update = UpdateUi.Downloading(null)
        installHint = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                var last = -1
                runCatching {
                    Updater.download(context, release) { pct ->
                        // Hanya kabari UI saat angka berubah; callback datang dari thread unduh.
                        if (pct != last) { last = pct ?: -2; update = UpdateUi.Downloading(pct) }
                    }
                }
            }
            update = result.fold(
                onSuccess = { UpdateUi.Ready(release.label) },
                onFailure = { UpdateUi.Failed("Unduhan gagal. ${it.message ?: "Coba lagi."}", release) },
            )
        }
    }

    fun install() {
        installHint = null
        scope.launch {
            when (withContext(Dispatchers.IO) { Updater.install(context) }) {
                InstallResult.STARTED -> { update = UpdateUi.Installing; onInstalling() }
                // Izin "pasang aplikasi" belum ada: Android baru saja membuka layarnya. Status tetap
                // "siap dipasang" supaya tombolnya langsung bisa diketuk lagi setelah izin diberikan.
                InstallResult.NEED_PERMISSION -> installHint = "Izinkan Room memasang aplikasi, lalu ketuk Pasang sekarang lagi."
                InstallResult.NOTHING -> update = UpdateUi.Idle
            }
        }
    }

    fun uploadLogs() {
        logUi = LogUi.Sending(0, pendingLogs)
        shareFailed = false
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    LogUploader.upload(context) { done, total ->
                        // Callback datang dari thread unggah; hanya kabari UI saat angkanya berubah.
                        logUi = LogUi.Sending(done, total)
                    }
                }
            }
            pendingLogs = withContext(Dispatchers.IO) { LogUploader.pendingCount(context) }
            logUi = result.fold(
                onSuccess = { sent ->
                    if (pendingLogs == 0) LogUi.Sent(sent) else LogUi.Idle
                },
                onFailure = { LogUi.Failed("Gagal mengirim. ${LogUploader.failureMessage(it)}") },
            )
        }
    }

    fun shareLogs() {
        sharing = true
        shareFailed = false
        scope.launch {
            val zip = withContext(Dispatchers.IO) { LogShare.buildArchive(context) }
            sharing = false
            if (zip == null || !LogShare.openChooser(context, zip)) shareFailed = true
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(C.bg)
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(onBack)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Pengaturan", fontFamily = Condensed, fontSize = 32.sp, color = C.ink)
                Text("Obrolan tetap jalan", color = C.muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            HorizontalDivider(color = C.line)
            UpdateRow(
                version = version,
                state = update,
                hint = installHint,
                onCheck = { checkUpdate() },
                onDownload = { download(it) },
                onInstall = { install() },
                onDiscard = {
                    Updater.discard(context)
                    update = UpdateUi.Idle
                },
            )
            LogRow(
                summary = logSummary,
                hasLogs = hasLogs,
                pending = pendingLogs,
                canUpload = canUpload,
                state = logUi,
                sharing = sharing,
                failed = shareFailed,
                onUpload = { uploadLogs() },
                onShare = { shareLogs() },
            )
            Text(
                "Tidak ada yang dipasang atau dikirim tanpa diketuk di layar ini.",
                color = C.muted, fontSize = 13.sp, lineHeight = 18.sp,
                modifier = Modifier.padding(top = 20.dp, start = 4.dp, end = 4.dp),
            )
        }
    }
}

@Composable
private fun UpdateRow(
    version: String,
    state: UpdateUi,
    hint: String?,
    onCheck: () -> Unit,
    onDownload: (Updater.Release) -> Unit,
    onInstall: () -> Unit,
    onDiscard: () -> Unit,
) {
    SettingRow(
        eyebrow = "PEMBARUAN",
        // Format sama persis dengan header layar Room ("v2.13.0") supaya tidak terlihat seperti dua versi.
        value = "Room v$version",
        note = statusText(state),
        noteColor = if (state is UpdateUi.Failed) C.warn else C.muted,
        below = {
            (state as? UpdateUi.Downloading)?.let { d ->
                Spacer(Modifier.height(12.dp))
                Progress(d.pct)
            }
            hint?.let {
                Text(it, color = C.warn, fontSize = 15.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 10.dp))
            }
            if (state is UpdateUi.Ready) {
                Text(
                    "Buang unduhan",
                    color = C.muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .clickable(role = Role.Button, onClick = onDiscard),
                )
            }
        },
        action = {
            when (state) {
                UpdateUi.Idle, UpdateUi.Latest -> Pill("Cek pembaruan", onClick = onCheck)
                UpdateUi.Checking -> Pill("Memeriksa…", enabled = false, onClick = {})
                is UpdateUi.Available -> Pill("Unduh ${state.release.label}", onClick = { onDownload(state.release) })
                is UpdateUi.Downloading, UpdateUi.Installing -> Unit
                is UpdateUi.Ready -> Pill("Pasang sekarang", onClick = onInstall)
                is UpdateUi.Failed -> Pill("Coba lagi", onClick = {
                    if (state.release != null) onDownload(state.release) else onCheck()
                })
            }
        },
    )
}

@Composable
private fun LogRow(
    summary: String,
    hasLogs: Boolean,
    pending: Int,
    canUpload: Boolean,
    state: LogUi,
    sharing: Boolean,
    failed: Boolean,
    onUpload: () -> Unit,
    onShare: () -> Unit,
) {
    val bad = failed || state is LogUi.Failed
    SettingRow(
        eyebrow = "LOG PERJALANAN",
        value = summary,
        note = when {
            !hasLogs -> "Log dibuat otomatis selama Room dipakai."
            failed -> "Belum ada log, atau tidak ada aplikasi yang bisa menerima file."
            state is LogUi.Failed -> state.message
            !canUpload -> "Angka teknis: delay, paket hilang, gerbang suara. Tanpa rekaman suara, dikirim sebagai satu file zip."
            pending == 0 -> "Semua log sudah terkirim ke server. Angka teknis saja, tanpa rekaman suara."
            else -> "$pending file belum terkirim. Angka teknis saja — delay, paket hilang, gerbang suara. Tanpa rekaman suara."
        },
        noteColor = if (bad) C.warn else C.muted,
        below = {
            val sending = state as? LogUi.Sending
            if (sending != null) {
                Spacer(Modifier.height(12.dp))
                Progress(if (sending.total > 0) sending.done * 100 / sending.total else null)
            }
            if (canUpload && hasLogs) {
                Text(
                    "Bagikan sebagai file (tanpa server)",
                    color = C.muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .clickable(role = Role.Button, onClick = onShare),
                )
            }
        },
        action = {
            when {
                !canUpload -> Pill("Bagikan", enabled = hasLogs && !sharing, onClick = onShare)
                state is LogUi.Sending -> Pill("Mengirim ${state.done}/${state.total}", enabled = false, onClick = {})
                state is LogUi.Sent -> Pill("Terkirim", enabled = false, onClick = {})
                state is LogUi.Failed -> Pill("Coba lagi", onClick = onUpload)
                pending > 0 -> Pill("Kirim log", enabled = hasLogs, onClick = onUpload)
                else -> Pill(if (hasLogs) "Terkirim" else "Kirim log", enabled = false, onClick = {})
            }
        },
    )
}

/**
 * Satu baris pengaturan: label kecil, nilai besar (huruf condensed seperti nama HP di layar utama),
 * keterangan, dan aksi sebagai pil di kanan. Semua isi tambahan (progress, tautan) tetap di kolom kiri
 * supaya ritme antarbaris tidak berubah.
 */
@Composable
private fun SettingRow(
    eyebrow: String,
    value: String,
    note: String,
    noteColor: Color,
    below: @Composable ColumnScope.() -> Unit = {},
    action: @Composable () -> Unit,
) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 18.dp, bottom = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f).padding(end = 14.dp)) {
                Text(eyebrow, style = Eyebrow)
                Text(value, fontFamily = Condensed, fontSize = 26.sp, color = C.ink,
                    modifier = Modifier.padding(top = 2.dp))
                Text(note, color = noteColor, fontSize = 15.sp, lineHeight = 20.sp,
                    modifier = Modifier.padding(top = 6.dp))
                below()
            }
            action()
        }
        HorizontalDivider(color = C.line)
    }
}

@Composable
private fun Progress(pct: Int?) {
    if (pct == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = C.signal, trackColor = C.line)
    } else {
        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth(),
            color = C.signal, trackColor = C.line)
    }
}

/** Tombol pil: aksi per baris, sejajar dengan nilai besar di kirinya. */
@Composable
private fun Pill(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(top = 22.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (enabled) C.signal else C.line)
            .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (enabled) C.signalInk else C.muted, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun BackButton(onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .border(1.dp, C.line, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Kembali" },
        contentAlignment = Alignment.Center,
    ) { Text("‹", color = C.ink, fontSize = 30.sp, fontWeight = FontWeight.Bold) }
}

private fun initialUpdate(c: Context): UpdateUi = when {
    Updater.isInstalling(c) -> UpdateUi.Installing
    Updater.hasStaged(c) -> UpdateUi.Ready("v${Updater.stagedVersion(c) ?: 0L}")
    else -> UpdateUi.Idle
}

private fun statusText(ui: UpdateUi): String = when (ui) {
    UpdateUi.Idle -> "Room tidak memeriksa pembaruan sendiri."
    UpdateUi.Checking -> "Menghubungi GitHub…"
    UpdateUi.Latest -> "Sudah versi terbaru."
    is UpdateUi.Available -> "Versi ${ui.release.label} tersedia · ${sizeText(ui.release.sizeBytes)}"
    is UpdateUi.Downloading -> ui.pct?.let { "Mengunduh… $it%" } ?: "Mengunduh…"
    is UpdateUi.Ready -> "Versi ${ui.label} sudah diunduh. Aplikasi akan tertutup sebentar saat dipasang."
    is UpdateUi.Failed -> ui.message
    UpdateUi.Installing -> "Memasang… aplikasi akan tertutup sendiri."
}

private fun sizeText(bytes: Long): String = when {
    bytes <= 0 -> "ukuran tidak diketahui"
    bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1_000_000.0)
    else -> "${bytes / 1024} KB"
}
