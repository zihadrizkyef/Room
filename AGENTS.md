# AGENTS.md

Panduan untuk agen AI (dan manusia) yang mengerjakan repo ini.

## Apa ini

**Room** — intercom keluarga untuk satu motor. 2–3 HP Android, masing-masing tersambung ke intercom
Bluetooth (mode telepon/HFP), semua tersambung ke satu MiFi. Buka aplikasi = langsung ngobrol.

Prinsip produk yang **tidak boleh dilanggar tanpa diminta pemilik**:

- **Super simple.** Tidak ada layar isian, nama, kode room, login, atau pengaturan. Satu layar: status mic,
  daftar HP, tombol mic raksasa. Nama HP diambil otomatis dari nama perangkat.
- **Tanpa host.** Semua HP setara; satu HP mati tidak memutus yang lain.
- **Delay rendah di atas segalanya.** Setiap perubahan audio/jaringan harus dinilai dampaknya ke delay.

## Struktur

```
app/src/main/java/com/zihad/room/
  RoomEngine.kt        inti: socket UDP, thread rekam/putar/terima/tick, daftar peer, state UI
  RoomService.kt       foreground service (microphone), WiFi lock, wake lock, notifikasi
  audio/AudioRouter.kt arahkan mic & suara ke intercom Bluetooth (SCO)
  audio/JitterBuffer.kt antrean per peer, kedalaman dibatasi keras
  audio/Dsp.kt         high-pass 150 Hz, gerbang suara (VoiceGate), level meter, mixer soft-clip
  net/Packet.kt        format paket UDP (header 24 byte)
  ui/MainActivity.kt   minta izin → langsung start service; pindah antara layar Room dan Pengaturan
  ui/RoomScreen.kt     layar utama (Compose)
  ui/SettingsScreen.kt layar Pengaturan: perbarui APK & kirim log (manual, tidak ada yang otomatis)
  ui/Tokens.kt         token warna & tipografi dari mockup, dipakai kedua layar
  log/LogShare.kt      bungkus `ride-*.log` jadi zip lalu serahkan ke lembar berbagi Android (cadangan)
  log/LogUploader.kt   PUT tiap `ride-*.log` (gzip) ke Worker R2; hanya lewat tombol di Pengaturan
  log/UploadPlan.kt    pilih file yang belum terkirim (murni, ada unit test)
design/Room Prototype.html  mockup acuan visual; token warna di Tokens.kt berasal dari sini
server/                Worker Cloudflare `room-log` + `wrangler.jsonc` (satu-satunya server proyek ini)
tools/fetch-logs.py    tarik log dari R2 ke .scratch/ridelogs/ (sama seperti hasil adb pull)
tools/ana.py, minute.py, pairs.py  alat analisis log
```

## Arsitektur audio & jaringan

- **PCM 16 kHz mono, frame 20 ms, UDP unicast** langsung ke tiap peer, port `47800`. Tanpa codec:
  bandwidth WiFi lokal cukup, dan tidak ada delay/artefak encode-decode.
- **Discovery:** broadcast `HELLO` tiap 1 detik ke semua alamat broadcast interface + `255.255.255.255`.
  Peer baru dibalas `HELLO` unicast. `PING`/`PONG` tiap detik untuk angka delay (RTT/2 + antrean).
  Peer dianggap putus setelah 3 detik tanpa paket, dihapus setelah 30 detik. `BYE` saat Stop.
- **Id peer acak per sesi.** HP yang gabung lagi setelah putus mendadak dikenali lewat IP yang sama
  (atau nama sama + entri lama sudah putus) dan entri lamanya diganti — jangan sampai muncul dobel.
- **Gerbang suara:** saat tidak ada yang bicara, tidak ada paket AUDIO sama sekali. Hangover 400 ms.
  Frame pertama setelah diam diberi flag `FLAG_TALK_START` (di field `time`) supaya jeda yang disengaja
  tidak dianggap gangguan WiFi oleh jitter buffer.
- **Jitter buffer:** target 2–8 frame (40–160 ms). Kelebihan dibuang; kosong singkat menaikkan target,
  10 detik stabil menurunkannya. Loss disembunyikan dengan pengulangan frame yang dikecilkan.
- **WiFi & Bluetooth wajib:** hanya WiFi `OrbitNebula` dan intercom `X2PLUS` (lihat `Requirements.kt`).
  Salah satu tidak sesuai → tidak ada paket dikirim/diterima dan tidak ada suara diputar; UI menjelaskan
  sebabnya. SSID hanya terbaca dengan izin Lokasi + layanan Lokasi nyala. Socket dikunci ke jaringan
  WiFi itu (`Network.bindSocket`) supaya paket tidak lari ke data seluler. Kirim audio tetap ke peer yang
  ditandai "terputus" (PING/HELLO yang hilang tidak boleh menghentikan suara).
- Diagnosis: engine mencatat statistik per peer tiap 5 detik (`adb logcat -s Room`): `missing`/`late`/
  `overflow` jitter buffer, rtt, target. Pakai ini sebelum menebak penyebab putus-putus.
- **Catatan perjalanan (`FlightLog`):** tiap sesi menulis `ride-*.log` per detik di 
  `Android/data/com.zihad.room/files/logs/` (baris `S` = HP ini, `P` = tiap peer, `EVT` = kejadian). Ambil dengan 
  `adb -s <serial> pull /sdcard/Android/data/com.zihad.room/files/logs/` lalu bandingkan 3 HP lewat cap waktu. 
  Simpan 12 file terakhir. Baca ini dulu sebelum menebak penyebab putus-putus di jalan. Tanpa kabel:
  tombol "Kirim log" di Pengaturan mengunggahnya ke R2, lalu `python tools/fetch-logs.py` di laptop.
- Paket diberi **DSCP EF** (`0xB8`) supaya masuk antrean voice WMM.
- Mic: `VOICE_COMMUNICATION`, NoiseSuppressor HP **nyala**, AutomaticGainControl **mati**.
- Android 12+: `setCommunicationDevice()`. Android ≤ 11: `startBluetoothSco()`. Mic yang *benar-benar*
  dipakai dibaca dari `AudioRecord.routedDevice` dan ditampilkan; mic HP = peringatan oranye.

## Pelajaran dari uji di HP sungguhan (jangan diulang)

- **Yang membebani MiFi murah adalah jumlah paket, bukan ukurannya.** Frame 10 ms + kirim terus di
  3 HP membuat 30–100% paket hilang. Jangan turunkan frame di bawah 20 ms atau menghapus gerbang suara
  tanpa mengukur ulang dengan 3 HP.
- **Bluetooth bisa merusak WiFi 2,4 GHz** di HP tertentu (Galaxy M11: ping 12 ms → ratusan–ribuan ms saat
  SCO aktif). Itu masalah chip, bukan aplikasi. Solusi di luar kode: MiFi 5 GHz.
- **`WIFI_MODE_FULL_LOW_LATENCY` tidak aktif di semua HP** (M11 tidak pernah). Selalu pegang juga
  `WIFI_MODE_FULL_HIGH_PERF`. Low-latency hanya aktif saat layar nyala, karena itu `FLAG_KEEP_SCREEN_ON`.
- Tipe foreground service `microphone` hanya dipakai di API 30+ (crash di API 29).
- Jangan pakai WiFi multicast/broadcast untuk audio: dikirim di basic rate dan tertahan DTIM.
- Delay yang **tidak bisa** dihilangkan aplikasi: Bluetooth HFP di dua ujung + buffer audio Android.

## Build & uji

```bash
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"   # Windows; JDK 17+ di tempat lain
./gradlew testDebugUnitTest assembleDebug
```

- Unit test (JVM murni) ada untuk `Packet`, `JitterBuffer`, `Dsp`/`VoiceGate`, `UploadPlan`. Logika
  audio/jaringan/berkas yang bisa dipisah dari Android API harus dipisah dan diberi test.
- Pasang ke banyak HP: `adb -s <serial> install -r -g app/build/outputs/apk/debug/app-debug.apk`.
- Di Git Bash, set `MSYS_NO_PATHCONV=1` sebelum `adb shell` dengan path `/sdcard/...`.
- Ukur jaringan dari HP: `adb shell ping -c 30 -i 0.2 <ip>` — bandingkan Room jalan vs mati.
- Jangan klaim kualitas suara membaik tanpa uji di jalan dengan intercom tersambung.

## Rilis & pembaruan manual

- Rilis = dua langkah: (1) naikkan `versionName` di `version.properties` (semver, mis. `2.13.0`, yang
  tampil ke pengguna); (2) push tag `v<N>` (N = versionCode, naik terus; mis. `v13`) → `.github/workflows/release.yml`
  membangun APK bertanda tangan dan membuat Release berjudul `Room <semver>` dengan asset `room.apk`.
  Tag tetap `v<N>` karena HP lama mengurainya dengan `removePrefix("v")` — jangan ubah formatnya.
- **Tidak ada cek/unduh/pasang otomatis.** Semua lewat halaman Pengaturan (ikon roda gigi di kepala layar
  Room): "Cek pembaruan" → "Unduh v2.13.0" (semver dari judul Release; judul lama kembali ke `v<N>`) → "Pasang sekarang". APK yang sudah diunduh juga tidak dipasang
  saat Stop — tombolnya hanya ada di Pengaturan. Android 12+ memasang tanpa dialog (setelah izin "pasang
  aplikasi" diberikan sekali); Android 11 ke bawah minta satu ketukan. `update/Updater.kt` memblokir
  jaringan/berkas, jadi panggil dari thread latar; UI-nya di `ui/SettingsScreen.kt`.
- **Kirim log** ada di halaman yang sama dan **mengunggah ke Cloudflare R2** (bukan berbagi ke aplikasi
  lain): tiap `ride-*.log` digzip lalu `PUT` ke Worker `room-log`, satu file per permintaan; sesi yang
  masih berjalan tidak ikut, dan file yang sudah terkirim tidak dikirim ulang (tanda di prefs
  `logupload`). Hanya karena diketuk — tidak ada unggahan otomatis. Lihat bagian *Server log*.
  "Bagikan sebagai file" di baris yang sama tetap ada sebagai jalan cadangan: satu zip (+ `info.txt`) di
  `cache/share/` diserahkan ke lembar berbagi lewat `FileProvider` `${applicationId}.files`
  (`log/LogShare.kt`, `res/xml/file_paths.xml`).
- Kunci rilis ada di luar repo (`~/.room-signing`) dan di GitHub secrets `ROOM_KEYSTORE_B64` +
  `ROOM_KEYSTORE_PASSWORD`. Jangan hilang/diganti: kunci beda = HP harus uninstall dulu.
- Aturan WiFi/Bluetooth sengaja tidak memblokir bila tidak bisa diverifikasi (izin Lokasi ditolak): demi 1 klik.

## Server log (Cloudflare R2) — satu-satunya server

- `server/` berisi Worker `room-log` (Cloudflare) dengan satu rute: `PUT /u/<deviceId>/<namaFile>`,
  header `x-room-key`. Nama file wajib `ride-*.log(.gz)`, maksimal 30 MB, id HP `[A-Za-z0-9_-]{4,40}`,
  60 unggahan/menit per IP (Rate Limiting binding), 300 objek/hari. Selain PUT ke rute itu → 404.
  Objek masuk `logs/<tanggal UTC>/<deviceId>/<namaFile>`; nama bentrok diberi akhiran `-2`, `-3`.
- **Model keamanan:** repo & APK publik, jadi kunci di `BuildConfig.LOG_KEY` dianggap diketahui orang.
  Pengaman utamanya bukan kunci, tapi bentuk server: **hanya bisa menulis** — tidak ada endpoint baca,
  daftar, atau hapus, dan bucket `room-logs` tidak dibuka publik (r2.dev mati, tanpa custom domain).
  Jangan menambahkan endpoint baca "sementara": itu membocorkan nama HP, IP lokal, dan (nanti) rute GPS.
- Deploy dari laptop (wrangler sudah login): `cd server && wrangler deploy`. Kunci unggah =
  `wrangler secret put LOG_KEY` (disimpan juga di `~/.room-log-key`), URL di
  `https://room-log.zihadrizkyef.workers.dev`.
- APK butuh `ROOM_LOG_URL` + `ROOM_LOG_KEY` saat build; keduanya datang dari GitHub secrets di
  `release.yml`. Tanpa keduanya (build lokal biasa) tombolnya berubah jadi "Bagikan" — tidak crash.
  Contoh build lokal bertenaga unggah:
  `ROOM_LOG_URL=https://room-log.zihadrizkyef.workers.dev ROOM_LOG_KEY=$(cat ~/.room-log-key) ./gradlew assembleDebug`
- Tarik log dari laptop: `python tools/fetch-logs.py` (butuh token R2 Object-Read di `~/.room-r2.env`,
  variabel `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`). Hasilnya
  `.scratch/ridelogs/<hp>/logs/ride-*.log` — langsung bisa dibaca `tools/ana.py`.

## Gaya kode

- Kotlin, Compose Material3, tanpa library jaringan/audio pihak ketiga.
- Komentar dan teks UI dalam **Bahasa Indonesia**; komentar menjelaskan *kenapa*, bukan *apa*.
- `minSdk 26`, `targetSdk 36`. Cek versi API dengan `Build.VERSION.SDK_INT` dan jangan buat objek
  dari kelas API baru di luar blok pengecekan (crash `NoClassDefFoundError` di HP lama).
