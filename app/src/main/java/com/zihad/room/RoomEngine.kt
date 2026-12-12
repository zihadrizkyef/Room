package com.zihad.room

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.Network
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.zihad.room.audio.AudioRouter
import com.zihad.room.audio.Dsp
import com.zihad.room.audio.HighPass
import com.zihad.room.audio.JitterBuffer
import com.zihad.room.audio.VoiceGate
import com.zihad.room.net.Packet
import com.zihad.room.net.PacketType
import com.zihad.room.net.SelfQueueNotice
import com.zihad.room.net.SendQueueHealth
import com.zihad.room.net.WifiCheck
import com.zihad.room.net.WifiGuard
import com.zihad.room.net.WifiStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

enum class MicRoute { BLUETOOTH, PHONE, UNKNOWN }

data class PeerUi(val id: Int, val name: String, val level: Float, val delayMs: Int?, val lost: Boolean)

data class RoomState(
    val running: Boolean = false,
    val muted: Boolean = false,
    val talking: Boolean = false,
    val myName: String = "",
    val myLevel: Float = 0f,
    val micRoute: MicRoute = MicRoute.UNKNOWN,
    val micLabel: String = "",
    val peers: List<PeerUi> = emptyList(),
    val wifi: WifiStatus = WifiStatus.OK,
    val wifiName: String = "",
    /**
     * Antrean kirim HP ini sendiri sudah macet beberapa detik — bukan RTT ke satu peer yang lambat.
     * Sudah ditahan [SelfQueueNotice] supaya kartu peringatannya tidak berkedip.
     */
    val selfQueue: Boolean = false,
    val error: String? = null,
)

/** Titik temu UI ↔ service. Engine hidup selama RoomService jalan. */
object Room {
    internal val mutableState = MutableStateFlow(RoomState())
    val state: StateFlow<RoomState> = mutableState
    @Volatile internal var engine: RoomEngine? = null

    fun toggleMute() { engine?.toggleMute() }
    fun connectBluetooth() { engine?.connectBluetooth() }
}

/**
 * Intercom lokal tanpa server dan tanpa codec:
 * - Suara PCM 16 kHz mono, dikirim per 20 ms langsung (UDP unicast) ke tiap HP lain.
 *   Di WiFi lokal bandwidth-nya kecil (~256 kbps per arah), jadi tidak perlu dikompres —
 *   tidak ada delay encode/decode dan tidak ada artefak codec.
 * - Yang membebani MiFi murah adalah jumlah paket, bukan ukurannya: karena itu frame 20 ms
 *   (bukan 10) dan gerbang suara — saat tidak ada yang bicara, tidak ada paket audio sama sekali.
 * - Paket ditandai DSCP EF supaya MiFi/WiFi memasukkannya ke antrean "voice" (WMM AC_VO).
 * - HP lain ditemukan otomatis lewat broadcast HELLO tiap detik. Semua HP di WiFi yang
 *   sama = satu obrolan; tidak ada host, jadi tidak ada satu HP yang jadi titik gagal.
 */
class RoomEngine(private val context: Context) {

    private class Peer(val id: Int, @Volatile var addr: InetAddress) {
        @Volatile var name = "HP"
        @Volatile var lastSeen = SystemClock.elapsedRealtime()
        @Volatile var rttMs: Int? = null
        @Volatile var level = 0f
        // Untuk catatan perjalanan (FlightLog): dihitung per detik lalu di-reset.
        val rxAudio = AtomicLong()
        val rxGapMax = AtomicInteger()
        val pongs = AtomicLong()
        val txFrames = AtomicLong()      // frame audio yang KITA kirim ke peer ini
        val txFail = AtomicLong()
        // seq hanya naik saat pengirim benar-benar mengirim, jadi lompatan seq = paket hilang di jalan.
        @Volatile var rxLastSeq = 0
        @Volatile var rxHasSeq = false
        val rxLost = AtomicLong()        // kumulatif
        val rxReorder = AtomicLong()     // kumulatif: datang terlambat/urutan terbalik/dobel
        @Volatile var lastAudioAt = 0L
        var wasLost = false
        val buffer = JitterBuffer(minDepth = 2, maxDepth = 8, calmFramesToShrink = 500, shortGapFrames = 15)
        val lost get() = SystemClock.elapsedRealtime() - lastSeen > LOST_AFTER_MS
    }

    private val myId = Random.nextInt(1, Int.MAX_VALUE)
    private val myName = deviceName()
    private val peers = ConcurrentHashMap<Int, Peer>()
    private val running = AtomicBoolean(false)
    private val router = AudioRouter(context) { publish() }
    private val threads = mutableListOf<Thread>()

    private var socket: DatagramSocket? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var gainControl: AutomaticGainControl? = null

    @Volatile private var muted = false
    @Volatile private var myLevel = 0f
    @Volatile private var talking = false
    @Volatile private var micDevice: AudioDeviceInfo? = null
    @Volatile private var wifi = WifiCheck(WifiStatus.NO_WIFI)
    @Volatile private var intercomOk = false
    @Volatile private var present = true
    private var boundNetwork: Network? = null

    // Catatan perjalanan: penghitung per detik, ditulis tickLoop ke FlightLog lalu di-reset.
    private var flight: FlightLog? = null
    private val capFrames = AtomicLong()
    private val capOpen = AtomicLong()
    private val capSent = AtomicLong()
    private val capDb10 = AtomicLong()
    private val capPeak10 = AtomicInteger(PEAK_NONE)
    private val capGapMax = AtomicInteger()
    private val playFrames = AtomicLong()
    private val playWriteMax = AtomicInteger()
    private val sendErr = AtomicLong()
    private val pingSent = AtomicLong()
    // Deteksi antrean kirim WiFi HP ini sendiri. Hanya mengukur + mencatat (tidak mengubah cara kirim):
    // kalau RTT ke SEMUA peer meledak bersamaan, penyebabnya antrean di HP ini, bukan jaringan/peer.
    private val sendHealth = SendQueueHealth()
    @Volatile private var sendQueue = SendQueueHealth.Snapshot.EMPTY
    // Penahan kartu peringatan: selfQueue diukur tiap detik, tetapi UI hanya melihat keadaan yang sudah
    // bertahan beberapa detik supaya kartu tidak berkedip mengikuti RTT yang naik-turun sesaat.
    private val queueNotice = SelfQueueNotice()
    @Volatile private var selfQueueShown = false
    @Volatile private var gateFloor = 0.0
    @Volatile private var lastSentSeq = -1
    @Volatile private var micInfo = ""
    private var lastEvt = ""

    /** Suara hanya jalan kalau WiFi dan intercom yang diwajibkan sama-sama benar. */
    private val canTalk get() = wifi.status == WifiStatus.OK && intercomOk

    fun start() {
        if (!running.compareAndSet(false, true)) return
        flight = FlightLog.open(context, myName).also {
            it.event("start name=$myName id=$myId model=${Build.MANUFACTURER}_${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
                "app=${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()}")
        }
        try {
            router.start()
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                trafficClass = DSCP_EF
                bind(InetSocketAddress(PORT))
            }
            refreshWifi()
            openAudio()
        } catch (e: Exception) {
            Log.e(TAG, "Gagal mulai", e)
            stop()
            Room.mutableState.value = RoomState(error = "Gagal mulai: ${e.message}")
            return
        }
        threads += thread(name = "room-rx") { receiveLoop() }
        threads += thread(name = "room-mic") { captureLoop() }
        threads += thread(name = "room-play") { playLoop() }
        threads += thread(name = "room-tick") { tickLoop() }
        publish()
    }

    /**
     * Aman dipanggil dari thread mana pun (main thread saat [RoomService.onDestroy], atau thread lain)
     * dan lebih dari sekali: `running` memastikan hanya pemanggil pertama yang benar-benar berhenti.
     */
    fun stop() {
        if (!running.getAndSet(false)) return
        // BYE WAJIB dikirim sebelum socket ditutup dan sebelum `peers` dikosongkan — kalau socket
        // sudah tutup atau daftar peer sudah kosong, paketnya tidak pernah keluar. Dan tidak boleh
        // dari pemanggil kalau itu main thread (`RoomService.onDestroy`), karena Android melempar
        // NetworkOnMainThreadException: di Oppo BYE hilang dan HP lain baru melupakan kita setelah
        // 30 detik (peer_forgotten). Karena itu kirim di thread sementara lalu tunggu sebentar.
        sendByeAndWait()
        flight?.event("stop")
        socket?.close()
        threads.forEach { it.join(500) }
        threads.clear()
        record?.run { runCatching { stop() }; release() }
        track?.run { runCatching { stop() }; release() }
        noiseSuppressor?.release()
        gainControl?.release()
        record = null; track = null; noiseSuppressor = null; gainControl = null; socket = null
        router.stop()
        peers.clear()
        flight?.close(); flight = null
        Room.mutableState.value = RoomState()
    }

    fun toggleMute() { muted = !muted; publish() }

    fun connectBluetooth() { router.connectBluetooth(); publish() }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission")   // izin mic diminta di MainActivity sebelum service jalan
    private fun openAudio() {
        val minIn = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minIn, FRAME_BYTES * 4))
        check(rec.state == AudioRecord.STATE_INITIALIZED) { "mic tidak bisa dibuka" }
        // Peredam bising bawaan HP: nyala. Penguat otomatis: mati (ia ikut membesarkan angin).
        if (NoiseSuppressor.isAvailable()) noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
        if (AutomaticGainControl.isAvailable()) gainControl = AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = false }
        rec.addOnRoutingChangedListener({ r -> micDevice = r.routedDevice; publish() }, Handler(Looper.getMainLooper()))
        rec.startRecording()
        micDevice = rec.routedDevice
        record = rec

        val minOut = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val trk = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build())
            .setBufferSizeInBytes(maxOf(minOut, FRAME_BYTES * 3))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        trk.play()
        track = trk
    }

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rec = record ?: return
        val hp = HighPass(SAMPLE_RATE)
        val gate = VoiceGate(hangoverFrames = 400 / FRAME_MS)
        val frame = ShortArray(FRAME)
        var seq = 0
        var wasOpen = false
        var lastRead = SystemClock.elapsedRealtime()
        while (running.get()) {
            val n = rec.read(frame, 0, FRAME)
            if (n < FRAME) { if (n < 0) SystemClock.sleep(10); continue }
            val now = SystemClock.elapsedRealtime()
            capGapMax.accumulateAndGet((now - lastRead).toInt()) { a, b -> maxOf(a, b) }
            lastRead = now
            hp.process(frame)
            val open = gate.isOpen(frame)
            val db10 = (Dsp.dbfs(frame) * 10).toInt()
            capFrames.incrementAndGet(); capDb10.addAndGet(db10.toLong())
            capPeak10.accumulateAndGet(db10) { a, b -> maxOf(a, b) }
            gateFloor = gate.floor
            if (open) capOpen.incrementAndGet()
            if (muted || !open || !canTalk) { myLevel = 0f; talking = false; wasOpen = false; continue }
            capSent.incrementAndGet()
            myLevel = smooth(myLevel, Dsp.level(frame))
            talking = true
            val flags = if (wasOpen) 0L else FLAG_TALK_START
            wasOpen = true
            lastSentSeq = seq
            val data = Packet(PacketType.AUDIO, ROOM, myId, seq++, time = flags, pcm = frame).encode()
            for (p in peers.values) { if (send(data, p.addr)) p.txFrames.incrementAndGet() else p.txFail.incrementAndGet() }
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val trk = track ?: return
        val out = ShortArray(FRAME)
        val frames = ArrayList<ShortArray>(4)
        while (running.get()) {
            frames.clear()
            val audible = canTalk
            for (p in peers.values) {
                val f = p.buffer.pop()
                if (!audible) {
                    p.level = 0f
                } else if (f != null && f.isNotEmpty()) {
                    frames += f
                    p.level = smooth(p.level, Dsp.level(f))
                } else {
                    p.level *= 0.8f
                }
            }
            if (frames.isEmpty()) out.fill(0) else Dsp.mix(frames, 1f, out)
            val t0 = SystemClock.elapsedRealtime()
            if (trk.write(out, 0, FRAME) < 0) SystemClock.sleep(10)   // write blocking = jam putar
            playFrames.incrementAndGet()
            playWriteMax.accumulateAndGet((SystemClock.elapsedRealtime() - t0).toInt()) { a, b -> maxOf(a, b) }
        }
    }

    // ------------------------------------------------------------- jaringan

    private fun receiveLoop() {
        val s = socket ?: return
        val buf = ByteArray(2048)
        val dp = DatagramPacket(buf, buf.size)
        while (running.get()) {
            try { s.receive(dp) } catch (_: Exception) { break }
            val p = Packet.decode(buf, dp.length) ?: continue
            if (p.room != ROOM || p.sender == myId || wifi.status != WifiStatus.OK) continue
            if (p.type == PacketType.BYE) { peers.remove(p.sender)?.let { flight?.event("peer_bye name=${it.name}") }; continue }

            var isNew = false
            val peer = peers.computeIfAbsent(p.sender) { isNew = true; Peer(it, dp.address) }
            peer.addr = dp.address
            peer.lastSeen = SystemClock.elapsedRealtime()
            // HP yang sama gabung lagi setelah putus mendadak (tanpa BYE) membawa id baru.
            // Satu IP = satu HP, jadi entri lama dengan IP yang sama langsung diganti.
            if (isNew) {
                flight?.event("peer_new id=${p.sender} addr=${dp.address.hostAddress}")
                peers.values.removeIf { it.id != p.sender && it.addr == dp.address }
            }

            when (p.type) {
                PacketType.AUDIO -> {
                    val talkStart = p.time == FLAG_TALK_START
                    val now = SystemClock.elapsedRealtime()
                    // Jeda antar-paket hanya berarti kalau pengirim memang sedang bicara terus.
                    if (!talkStart && peer.lastAudioAt > 0) peer.rxGapMax.accumulateAndGet((now - peer.lastAudioAt).toInt()) { a, b -> maxOf(a, b) }
                    peer.lastAudioAt = now
                    peer.rxAudio.incrementAndGet()
                    if (!peer.rxHasSeq) { peer.rxHasSeq = true; peer.rxLastSeq = p.seq }
                    else {
                        val d = p.seq - peer.rxLastSeq
                        if (d > 0) { if (d > 1) peer.rxLost.addAndGet(d - 1L); peer.rxLastSeq = p.seq }
                        else peer.rxReorder.incrementAndGet()
                    }
                    peer.buffer.push(p.seq, p.pcm!!, talkStart = talkStart)
                }
                PacketType.HELLO -> {
                    peer.name = p.name.ifBlank { "HP" }
                    // IP-nya bisa berubah (DHCP); entri lama bernama sama yang sudah putus = HP ini juga.
                    peers.values.removeIf { it.id != p.sender && it.lost && it.name == peer.name }
                    // Balas langsung supaya HP baru tahu kita, walau broadcast-nya cuma lewat satu arah.
                    if (isNew) send(hello(), peer.addr)
                }
                PacketType.PING -> send(Packet(PacketType.PONG, ROOM, myId, p.seq, p.time).encode(), peer.addr)
                PacketType.PONG -> {
                    peer.pongs.incrementAndGet()
                    val rtt = ((System.nanoTime() - p.time) / 1_000_000).toInt()
                    peer.rttMs = peer.rttMs?.let { (it * 7 + rtt * 3) / 10 } ?: rtt   // rata-rata bergerak
                }
                PacketType.BYE -> Unit
            }
        }
    }

    private fun tickLoop() {
        var tick = 0
        while (running.get()) {
            if (tick % 10 == 0) {
                refreshWifi()
                present = router.intercomPresent()
                if (!intercomOk && tick % 30 == 0) router.connectBluetooth()   // intercom dinyalakan belakangan
                val hello = hello()
                broadcastAddresses().forEach { send(hello, it) }
                val now = System.nanoTime()
                sendToPeers(Packet(PacketType.PING, ROOM, myId, tick, now).encode())
                pingSent.addAndGet(peers.size.toLong())
                val nowElapsed = SystemClock.elapsedRealtime()
                val cutoff = nowElapsed - FORGET_AFTER_MS
                peers.values.filter { it.lastSeen < cutoff }.forEach { peers.remove(it.id); flight?.event("peer_forgotten name=${it.name}") }
                sampleSendQueue(nowElapsed)
                logSnapshot()
            }
            publish()
            if (tick % 50 == 0) logStats()
            tick++
            SystemClock.sleep(100)
        }
    }

    private fun hello() = Packet(PacketType.HELLO, ROOM, myId, name = myName).encode()

    /**
     * Sampel RTT sekali per detik untuk deteksi antrean kirim sendiri. Nilainya `p.rttMs` yang sudah
     * dihitung di jalur PONG — tidak ada paket baru. Disampel tiap detik (bukan hanya saat PONG datang)
     * karena justru saat antrean macet PONG jarang/tidak datang sama sekali: kalau sampel hanya masuk
     * bersama PONG, jendela 10 detik akan kosong tepat di saat paling perlu dideteksi. Akibatnya nilai
     * terakhir yang tinggi tetap terlihat sampai RTT pulih dan sampel rendah baru menggesernya.
     */
    private fun sampleSendQueue(nowElapsed: Long) {
        for (p in peers.values) {
            val rtt = p.rttMs ?: continue
            sendHealth.sample(p.id, p.name, rtt, nowElapsed)
        }
        sendQueue = sendHealth.evaluate(nowElapsed)
        // Diputuskan di sini (1×/detik), bukan di publish() yang jalan tiap 100 ms: jalur itu tidak
        // boleh menambah kerja, dan UI cukup membaca nilai terakhir.
        selfQueueShown = queueNotice.update(sendQueue.selfQueue, nowElapsed)
    }

    // Tetap kirim ke HP yang ditandai "terputus": PING/HELLO yang hilang sebentar di WiFi jelek
    // tidak boleh membuat suara kita berhenti dikirim sampai ada paket masuk lagi.
    private fun sendToPeers(data: ByteArray) {
        for (p in peers.values) send(data, p.addr)
    }

    /**
     * BYE diulang beberapa kali dengan jeda singkat karena UDP tidak menjamin sampai: satu paket
     * yang hilang di WiFi jelek membuat HP lain menunggu 30 detik sebelum lupa kita. Dikirim dari
     * thread sendiri supaya pemanggil `stop()` (biasanya main thread) tidak kena
     * NetworkOnMainThreadException; join dibatasi ±100 ms supaya Stop tetap terasa instan.
     */
    private fun sendByeAndWait() {
        val bye = runCatching { Packet(PacketType.BYE, ROOM, myId).encode() }.getOrNull() ?: return
        val sender = Thread({
            repeat(BYE_SENDS) { i ->
                runCatching { sendToPeers(bye) }
                if (i < BYE_SENDS - 1) SystemClock.sleep(BYE_REPEAT_MS)
            }
        }, "room-bye")
        sender.start()
        runCatching { sender.join(BYE_JOIN_MS) }
    }

    private fun send(data: ByteArray, to: InetAddress): Boolean {
        if (wifi.status != WifiStatus.OK) return false   // jangan pernah bocor ke WiFi lain
        return try {
            socket?.send(DatagramPacket(data, data.size, to, PORT)); true
        } catch (e: Exception) {
            if (sendErr.getAndIncrement() == 0L) flight?.event("send_error ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun broadcastAddresses(): Set<InetAddress> {
        val out = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                ni.interfaceAddresses.mapNotNullTo(out) { it.broadcast }
            }
        }
        return out
    }

    // ------------------------------------------------------------------- UI

    private fun publish() {
        if (!running.get()) return
        val mic = record?.routedDevice ?: micDevice
        val out = router.currentOutput()
        val route = when {
            !present -> if (mic != null) MicRoute.PHONE else MicRoute.UNKNOWN
            router.isIntercom(mic) || (mic == null && router.isIntercom(out)) -> MicRoute.BLUETOOTH
            mic != null -> MicRoute.PHONE
            else -> MicRoute.UNKNOWN
        }
        intercomOk = route == MicRoute.BLUETOOTH
        micInfo = "${route}/${mic?.type}/${(mic?.productName ?: "").toString().replace(' ', '_')}|out=${out?.type}"
        val label = when {
            route == MicRoute.BLUETOOTH -> "Intercom ${Requirements.INTERCOM_NAME}"
            route == MicRoute.PHONE && AudioRouter.isBluetooth(mic) ->
                "Bluetooth lain (${mic?.productName}), bukan ${Requirements.INTERCOM_NAME}"
            route == MicRoute.PHONE -> "Mic HP, ${Requirements.INTERCOM_NAME} belum tersambung"
            else -> "Menyiapkan mic…"
        }
        Room.mutableState.value = RoomState(
            running = true,
            muted = muted,
            talking = talking && !muted,
            myName = myName,
            myLevel = if (muted) 0f else myLevel,
            micRoute = route,
            micLabel = label,
            peers = peers.values.sortedBy { it.name }.map {
                PeerUi(it.id, it.name, if (it.lost) 0f else it.level,
                    it.rttMs?.let { rtt -> rtt / 2 + it.buffer.target * FRAME_MS }, it.lost)
            },
            wifi = wifi.status,
            wifiName = wifi.ssid,
            selfQueue = selfQueueShown,
        )
    }

    /** Cek WiFi dan kunci socket ke jaringan OrbitNebula supaya paket tidak lari ke jalur lain. */
    private fun refreshWifi() {
        val w = WifiGuard.check(context)
        val net = w.network.takeIf { w.status == WifiStatus.OK }
        if (net == null) {
            boundNetwork = null
        } else if (net != boundNetwork) {
            val s = socket
            if (s != null && runCatching { net.bindSocket(s) }.onFailure { Log.w(TAG, "bindSocket gagal", it) }.isSuccess) {
                boundNetwork = net
            }
        }
        wifi = w
    }

    /**
     * Satu baris ringkasan per detik ke FlightLog (+ satu baris per HP lain). Penghitung audio per detik
     * di-reset di sini; penghitung jitter buffer kumulatif (selisihnya dihitung saat analisis).
     */
    @Suppress("DEPRECATION")
    private fun logSnapshot() {
        val f = flight ?: return
        runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            val pm = context.getSystemService(PowerManager::class.java)
            val ci = wm.connectionInfo
            val frames = capFrames.getAndSet(0)
            val dbSum = capDb10.getAndSet(0)
            val avg = if (frames > 0) dbSum / 10.0 / frames else -90.0
            val peak = capPeak10.getAndSet(PEAK_NONE).let { if (it == PEAK_NONE) -90.0 else it / 10.0 }
            val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
            val label = "${wifi.status}/${intercomOk}/${present}"
            if (label != lastEvt) { f.event("state wifi=${wifi.status} intercom=$intercomOk present=$present"); lastEvt = label }
            f.line("S wifi=${wifi.status} rssi=${ci?.rssi} link=${ci?.linkSpeed} freq=${ci?.frequency} " +
                "intercom=${if (intercomOk) 1 else 0} present=${if (present) 1 else 0} muted=${if (muted) 1 else 0} mic=$micInfo " +
                "seq=$lastSentSeq cap=$frames open=${capOpen.getAndSet(0)} sent=${capSent.getAndSet(0)} floor=${d1(gateFloor)} avg=${d1(avg)} " +
                "peak=${d1(peak)} readGapMax=${capGapMax.getAndSet(0)} " +
                "play=${playFrames.getAndSet(0)} writeMax=${playWriteMax.getAndSet(0)} " +
                "underrun=${track?.underrunCount} " +
                "sendErr=${sendErr.get()} ping=${pingSent.get()} peers=${peers.size} " +
                "selfQueue=${if (sendQueue.selfQueue) 1 else 0} rttMin10=${sendQueue.minRttMs ?: -1} " +
                "screen=${if (pm.isInteractive) 1 else 0} thermal=$thermal")
            val now = SystemClock.elapsedRealtime()
            // RTT-minimum 10 detik per peer ikut di baris P supaya kelihatan peer mana yang menahan.
            val perPeerMin = sendQueue.peers.associateBy { it.id }
            for (p in peers.values) {
                val b = p.buffer
                if (p.lost != p.wasLost) { p.wasLost = p.lost; f.event("peer_${if (p.lost) "lost" else "back"} name=${p.name}") }
                f.line("P name=${p.name.replace(' ', '_')} id=${p.id} lost=${if (p.lost) 1 else 0} seenAgo=${now - p.lastSeen} " +
                    "tx=${p.txFrames.getAndSet(0)} txFail=${p.txFail.get()} rxSeq=${p.rxLastSeq} rxLost=${p.rxLost.get()} reorder=${p.rxReorder.get()} " +
                    "rx=${p.rxAudio.getAndSet(0)} rxGapMax=${p.rxGapMax.getAndSet(0)} rtt=${p.rttMs} pong=${p.pongs.get()} " +
                    "target=${b.target} depth=${b.depth()} played=${b.played} missing=${b.missing} late=${b.late} ovf=${b.overflow} " +
                    "rttMin10=${perPeerMin[p.id]?.minRttMs ?: -1}")
            }
        }
    }

    private fun d1(x: Double) = String.format(Locale.US, "%.1f", x)

    /** Statistik tiap 5 detik: `adb logcat -s Room` setelah uji di jalan untuk melihat sumber putus-putus. */
    private fun logStats() {
        Log.i(TAG, "wifi=${wifi.status} ${wifi.ssid} intercom=$intercomOk peers=${peers.size}")
        for (p in peers.values) {
            val b = p.buffer
            Log.i(TAG, "peer=${p.name} lost=${p.lost} rtt=${p.rttMs} target=${b.target} " +
                "played=${b.played} missing=${b.missing} late=${b.late} overflow=${b.overflow}")
        }
    }

    private fun deviceName(): String =
        (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL)
            .take(24)

    private fun smooth(prev: Float, now: Float) = if (now > prev) now else prev * 0.85f + now * 0.15f

    companion object {
        private const val TAG = "Room"
        private const val PEAK_NONE = -9000
        const val SAMPLE_RATE = 16_000
        const val FRAME_MS = 20
        const val FRAME = SAMPLE_RATE / 1000 * FRAME_MS
        const val FRAME_BYTES = FRAME * 2
        const val PORT = 47_800
        private const val DSCP_EF = 0xB8
        /** Di paket AUDIO, field waktu dipakai sebagai flag. */
        private const val FLAG_TALK_START = 1L
        private const val LOST_AFTER_MS = 3_000L
        private const val FORGET_AFTER_MS = 30_000L
        /** BYE saat Stop: 3 kiriman × 15 ms jeda ≈ 30 ms, ditunggu maksimal 100 ms. */
        private const val BYE_SENDS = 3
        private const val BYE_REPEAT_MS = 15L
        private const val BYE_JOIN_MS = 100L
        /** Satu room tetap: semua HP di WiFi yang sama otomatis bergabung. */
        val ROOM = Packet.roomHash("room")
    }
}
