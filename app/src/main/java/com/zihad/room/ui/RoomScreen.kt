package com.zihad.room.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zihad.room.MicRoute
import com.zihad.room.PeerUi
import com.zihad.room.Requirements
import com.zihad.room.RoomState
import com.zihad.room.net.WifiStatus

@Composable
fun RoomScreen(
    state: RoomState,
    micDenied: Boolean,
    onToggleMute: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(C.bg)
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Header(state, onStop, onOpenSettings)
        Spacer(Modifier.height(16.dp))

        if (!state.running) {
            Idle(micDenied, state.error, onStart)
            return@Column
        }

        if (state.wifi != WifiStatus.OK) {
            WifiCard(state.wifi, state.wifiName)
            Spacer(Modifier.height(12.dp))
        }
        RouteCard(state.micRoute, state.micLabel)
        // Hierarki peringatan: WiFi salah (tidak ada paket sama sekali) > intercom (suara tidak masuk
        // intercom) > antrean kirim. Yang lebih menghalangi suara harus duluan; menumpuk dua kartu
        // oranye sekaligus membuat layar penuh teks dan pesan pentingnya tenggelam. Jadi kartu antrean
        // hanya tampil kalau WiFi dan intercom sudah benar — dan memang cuma di kondisi itu Bluetooth
        // SCO ikut berebut 2,4 GHz dengan WiFi.
        if (state.selfQueue && state.wifi == WifiStatus.OK && state.micRoute == MicRoute.BLUETOOTH) {
            Spacer(Modifier.height(12.dp))
            SelfQueueCard()
        }
        Spacer(Modifier.height(20.dp))

        LazyColumn(Modifier.weight(1f)) {
            item { HorizontalDivider(color = C.line) }
            item { PeerRow(state.myName, state.myLevel, me = true, muted = state.muted, talking = state.talking) }
            items(state.peers, key = { it.id }) { PeerRow(it) }
            if (state.peers.isEmpty()) item {
                Text("Menunggu HP lain… Pastikan semua HP tersambung ke WiFi MiFi yang sama dan Room sudah dibuka.",
                    color = C.muted, fontSize = 16.sp, lineHeight = 22.sp, modifier = Modifier.padding(vertical = 20.dp, horizontal = 4.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        MuteButton(state.muted, onToggleMute)
    }
}

@Composable
private fun ActionButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(C.warn)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = C.signalInk, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
}

/** Android 10+: panel WiFi melayang di atas Room, tinggal ketuk jaringannya. */
private fun openWifi(c: Context) {
    val action = if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
    runCatching { c.startActivity(Intent(action)) }
        .onFailure { runCatching { c.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } }
}

private fun openBluetooth(c: Context) {
    runCatching { c.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
}

/** Nomor versi yang sedang jalan (sama dengan tag rilis, mis. v4). */
@Composable
private fun versionCode(): Long {
    val c = LocalContext.current
    return remember { runCatching { c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode }.getOrDefault(0L) }
}

@Composable
private fun Header(state: RoomState, onStop: () -> Unit, onOpenSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Room", fontFamily = Condensed, fontSize = 36.sp, color = C.ink)
                Text("v${versionCode()}", style = Eyebrow, modifier = Modifier.padding(start = 8.dp, bottom = 8.dp))
            }
            if (state.running) {
                val connected = state.peers.count { !it.lost } + 1
                Text(if (state.peers.isEmpty()) "WiFi · mencari HP lain" else "WiFi · $connected HP tersambung",
                    color = C.muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        SettingsButton(onOpenSettings)
        if (state.running) {
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .height(48.dp)
                    .clip(CircleShape)
                    .border(1.dp, C.line, CircleShape)
                    .clickable(role = Role.Button, onClick = onStop)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) { Text("Stop", color = C.muted, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** Ikon garis-tiga-dengan-tombol (penggeser), digambar sendiri supaya tidak butuh pustaka ikon. */
@Composable
private fun SettingsButton(onClick: () -> Unit) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .border(1.dp, C.line, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Pengaturan" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) {
            val ys = listOf(size.height * 0.18f, size.height * 0.5f, size.height * 0.82f)
            val knobs = listOf(size.width * 0.68f, size.width * 0.36f, size.width * 0.58f)
            val knob = 3.4.dp.toPx()
            ys.forEachIndexed { i, y ->
                drawLine(C.muted, Offset(0f, y), Offset(size.width, y), 1.6.dp.toPx(), StrokeCap.Round)
                drawCircle(C.ink, knob, Offset(knobs[i], y))
                drawCircle(C.bg, knob * 0.45f, Offset(knobs[i], y))
            }
        }
    }
}

@Composable
private fun WifiCard(status: WifiStatus, ssid: String) {
    val text = when (status) {
        WifiStatus.NO_WIFI -> "WiFi belum tersambung. Sambungkan HP ke ${Requirements.WIFI_SSID}."
        WifiStatus.WRONG_NETWORK -> "HP tersambung ke \"$ssid\". Room hanya jalan di WiFi ${Requirements.WIFI_SSID}."
        WifiStatus.OK -> return
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(C.warnSurface)
            .padding(16.dp)
    ) {
        Text("WIFI", style = Eyebrow)
        Text(text, color = C.ink, fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 4.dp))
        Text("Suara belum dikirim maupun diputar.", color = C.muted, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp))
        val context = LocalContext.current
        ActionButton("Pilih WiFi ${Requirements.WIFI_SSID}") { openWifi(context) }
    }
}

@Composable
private fun RouteCard(route: MicRoute, label: String) {
    val warn = route == MicRoute.PHONE
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (warn) C.warnSurface else C.surface)
            .padding(16.dp)
    ) {
        Box(Modifier.padding(top = 22.dp).size(12.dp).clip(CircleShape)
            .background(when (route) { MicRoute.BLUETOOTH -> C.live; MicRoute.PHONE -> C.warn; MicRoute.UNKNOWN -> C.muted }))
        Spacer(Modifier.width(12.dp))
        Column {
            Text("MIC & SUARA", style = Eyebrow)
            Text(label, color = C.ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            if (warn) {
                Text("Room hanya jalan dengan intercom ${Requirements.INTERCOM_NAME}, jadi suara belum dikirim maupun diputar. Nyalakan intercom, sambungannya otomatis.",
                    color = C.ink, fontSize = 15.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 6.dp))
                val context = LocalContext.current
                ActionButton("Buka pengaturan Bluetooth") { openBluetooth(context) }
            }
        }
    }
}

/**
 * Antrean kirim HP ini sendiri macet (kasus M11 12 Des): Bluetooth SCO berebut 2,4 GHz dengan WiFi,
 * sehingga paket menumpuk di antrean kirim HP ini dan HP lain tidak menerima apa pun walau aplikasi
 * tidak melaporkan error. Tanpa tombol: tidak ada satu pengaturan Android yang bisa memperbaikinya —
 * obatnya mengganti MiFi ke 5 GHz. Kartu ini hanya memberi tahu, tidak mengubah apa pun, dan tidak
 * boleh berkedip (lihat net/SelfQueueNotice).
 */
@Composable
private fun SelfQueueCard() {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(C.warnSurface)
            .padding(16.dp)
    ) {
        Text("ANTREAN KIRIM", style = Eyebrow)
        Text("Suara HP ini tertahan di WiFi — Bluetooth mengganggu WiFi. Pakai MiFi 5 GHz.",
            color = C.ink, fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 4.dp))
        Text("Paket menumpuk di HP ini, jadi HP lain mungkin tidak mendengar kamu.",
            color = C.muted, fontSize = 15.sp, lineHeight = 20.sp, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun PeerRow(peer: PeerUi) = PeerRow(
    name = peer.name, level = peer.level, me = false, muted = false, delayMs = peer.delayMs, lost = peer.lost,
)

@Composable
private fun PeerRow(
    name: String, level: Float, me: Boolean, muted: Boolean,
    talking: Boolean = false, delayMs: Int? = null, lost: Boolean = false,
) {
    Column(Modifier.padding(vertical = 14.dp, horizontal = 4.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                Text(name, fontFamily = Condensed, fontSize = 26.sp, color = if (lost) C.muted else C.ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (me) Text("HP INI", style = Eyebrow, modifier = Modifier.padding(start = 8.dp, bottom = 4.dp))
            }
            Column(horizontalAlignment = Alignment.End) {
                val (k, v) = when {
                    me -> "kamu" to when { muted -> "bisu"; talking -> "kirim"; else -> "siaga" }
                    lost -> "terputus" to "—"
                    delayMs != null -> "jaringan" to "$delayMs ms"
                    else -> "jaringan" to "…"
                }
                Text(k, color = C.muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(v, color = if (lost) C.danger else C.ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Meter(level, if (me) C.signal else C.live)
    }
    HorizontalDivider(color = C.line)
}

@Composable
private fun Meter(level: Float, on: Color) {
    val lit = (level * SEGMENTS).toInt()
    Row(Modifier.fillMaxWidth().height(10.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        repeat(SEGMENTS) { i ->
            Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(2.dp)).background(if (i < lit) on else C.line))
        }
    }
}

@Composable
private fun MuteButton(muted: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (muted) C.danger else C.live, label = "mute")
    Column(
        Modifier
            .fillMaxWidth()
            .height(132.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (muted) "Mic mati. Ketuk untuk bicara" else "Mic nyala. Ketuk untuk bisukan" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val ink = if (muted) C.ink else C.signalInk
        Text(if (muted) "MIC MATI" else "MIC NYALA", fontFamily = Condensed, fontSize = 40.sp, letterSpacing = 1.5.sp, color = ink)
        Text(if (muted) "Ketuk untuk bicara lagi" else "Ketuk untuk bisukan", fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold, color = ink.copy(alpha = 0.8f))
    }
}

@Composable
private fun Idle(micDenied: Boolean, error: String?, onStart: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Text(
            when {
                micDenied -> "Room butuh izin mic untuk bisa ngobrol."
                error != null -> error
                else -> "Menyambungkan…"
            },
            color = C.muted, fontSize = 18.sp, lineHeight = 24.sp,
        )
        Spacer(Modifier.weight(1f))
        if (micDenied || error != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(76.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(C.signal)
                    .clickable(role = Role.Button, onClick = onStart),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (micDenied) "IZINKAN MIC" else "COBA LAGI", fontFamily = Condensed, fontSize = 26.sp,
                    color = C.signalInk, textAlign = TextAlign.Center)
            }
        }
    }
}

private const val SEGMENTS = 24

@Preview(widthDp = 390, heightDp = 844)
@Composable
private fun RoomScreenPreview() {
    RoomScreen(
        state = RoomState(
            running = true, myName = "Redmi Note 12", myLevel = 0.1f,
            micRoute = MicRoute.BLUETOOTH, micLabel = "Intercom Bluetooth",
            peers = listOf(PeerUi(1, "Samsung A15", 0.3f, 42, false), PeerUi(2, "Oppo A58", 0.6f, 48, false)),
        ),
        micDenied = false, onToggleMute = {}, onStart = {}, onStop = {}, onOpenSettings = {},
    )
}

/** Ditampilkan selama update dipasang di latar belakang (bisa puluhan detik), supaya tidak dikira macet. */
@Composable
fun UpdatingScreen() {
    androidx.compose.foundation.layout.Box(
        Modifier.fillMaxSize().background(C.bg),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            androidx.compose.material3.CircularProgressIndicator(color = C.signal)
            Text("Memperbarui Room…", color = C.ink, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 20.dp))
            Text("Tunggu sebentar, aplikasi akan tertutup lalu bisa dibuka lagi.", color = C.muted,
                fontSize = 14.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp, start = 32.dp, end = 32.dp))
        }
    }
}
