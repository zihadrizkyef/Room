# Kartu Task — Room

Dibuat 2026-12-12 dari analisis log perjalanan 12 Des pagi (3 HP: Galaxy M11, Oppo "zhd", Redmi A3).
Log mentah ada di `.scratch/ridelogs/{m11,oppo,redmi}/logs/`, skrip analisis di `.scratch/tools/`
(`ana.py` = ringkasan per sesi, `minute.py` = linimasa per menit). Kerjakan satu kartu per commit/PR.

Ringkasan temuan yang jadi dasar kartu-kartu ini:
- Paket hilang di jaringan 59–84% (perjalanan bagus 15 & 21 Nov: 2–7%).
- RSSI semua HP 25–30 dB lebih lemah dari perjalanan bagus (posisi MiFi?).
- Gerbang suara terbuka 96% (M11) dan 88% (Oppo) selama 48 menit → 3 HP kirim terus.
  Di Oppo `floor` macet di −89.9 dB sementara `avg` ≈ −48 dB.
- M11: HP lain menerima 0 paket dari M11 selama ±25 menit padahal M11 kirim 52/detik tanpa error;
  RTT M11 12–18 detik → antrean kirim WiFi M11 sendiri membengkak (koeksistensi BT + 2,4 GHz).
- `NetworkOnMainThreadException` saat Stop di Oppo (BYE dikirim dari main thread).

---

## A. Gerbang suara (VoiceGate) — tahan angin & frame sunyi

### A1. Abaikan frame sunyi digital saat menghitung lantai bising — ✅ selesai 13 Des
> Frame dBFS ≤ −85 tidak dipakai menginisialisasi/menurunkan lantai (`SILENT_FLOOR_DBFS` di `Dsp.kt`),
> hangover tetap mundur. Dua test baru di `DspTest` (terbukti gagal sebelum perbaikan, hijau sesudahnya).
- **Masalah:** `VoiceGate.isOpen` langsung menurunkan `floorDb` ke nilai frame terendah. Satu frame
  −90 dB (sunyi digital dari SCO) menjatuhkan lantai ke −90; naiknya cuma 0,25 dB/detik saat gerbang
  terbuka → gerbang tidak pernah menutup (terlihat di log Oppo: `floor=-89.9 avg=-48`).
- **Kerjakan:** frame ≤ −85 dBFS (atau `dbfs == -90.0`) tidak boleh mengubah `floorDb`.
- **Selesai bila:** unit test baru di `DspTest`/`VoiceGateTest`: bising −48 dB stabil diselingi frame
  nol sesekali → gerbang menutup setelah lantai menyusul; test lama tetap hijau.
- **File:** `audio/Dsp.kt`, test-nya.

### A2. Buat skenario uji gerbang dari log nyata — ✅ selesai 13 Des
> `VoiceGateWindTest` + fixture `src/test/resources/voicegate/{oppo,m11}_20261212.tsv` (baris `S`,
> tiap 2 detik). Simulasi mereproduksi log: Oppo 97,9% vs tercatat 96,9%; M11 98,5% vs 96,1%.
> Catatan: field jumlah frame di log adalah `cap`, bukan `frames`.
- **Kerjakan:** ekstrak deret `floor/avg/peak` per detik dari log 12 Des (M11 & Oppo) jadi fixture
  test (atau generator sintetis: bising angin −35…−50 dB berfluktuasi + bicara sesekali −20 dB).
- **Selesai bila:** ada test yang mereproduksi "gerbang terbuka ≥ 90%" dengan algoritma sekarang.
  Test ini jadi patokan untuk A3.

### A3. Lantai bising berbasis persentil, bukan minimum — ⏸ kode selesai, ditahan 13 Des
> Cabang `task/a3-floor-percentile` (commit `0dd3894`), **sengaja belum masuk `main`**. Lantai = P20
> dari jendela 200 frame (4 detik) lewat histogram 91 bin (O(1)/frame, tanpa alokasi); ambang buka =
> lantai + 7 dB + lebar sebaran P20→P80 (maks 18 dB), sebaran diukur dari frame di bawah ambang saja.
> Uji silang pada frame identik (pembanding = salinan algoritma lama, test-only):
>
> | HP | model sempit ±1,5 dB | model lebar (A2, mereproduksi log) |
> |---|---|---|
> | Oppo | 73,7% → **27,2%** | 98,0% → **61,3%** |
> | M11 | 69,0% → **20,4%** | 98,4% → **54,8%** |
>
> **Kenapa ditahan:** (1) model per-frame tidak terukur — di model lebar yang satu-satunya cocok dengan
> log, gerbang masih terbuka 55–61%, jadi klaim "tutup sebagian besar waktu" belum terbukti; (2) ada
> batas nyata: bicara **pelan** (lantai +12 dB) lalu bicara pelan lagi → kalimat kedua tertahan sampai
> jendela sebaran bersih (≤4 detik) = risiko "suara putus" yang AGENTS.md larang diklaim aman tanpa uji
> jalan. Perlu **F7** (log keputusan gerbang per frame) satu perjalanan untuk mengganti tebakan model
> dengan data, lalu A3 disetel dan masuk rilis berikutnya.
- **Masalah:** pelacak-minimum membuat angin yang berfluktuasi (lantai −55…−75, rata-rata −35) selalu
  dianggap suara.
- **Kerjakan:** ganti estimasi lantai dengan persentil rendah (mis. P20) dari jendela ±3–5 detik frame
  yang tidak sunyi digital; ambang buka = lantai + margin. Pertahankan hangover 400 ms dan
  `FLAG_TALK_START`.
- **Selesai bila:** test A2 menunjukkan gerbang terbuka ≤ ~30% pada bising angin, dan test "bicara di
  atas bising" tetap membuka dalam ≤ 1 frame. Tidak menambah delay (keputusan tetap per frame).
- **Catatan patokan:** `VoiceGateWindTest` sekarang menuntut simulasi ≈ log (97%, toleransi 10 poin).
  Kartu ini **wajib mengubah** assertion itu menjadi ≤ 30% — kalau tidak, test-nya akan merah.

### A4. Batas atas "terbuka terus"
- **Kerjakan:** jika gerbang terbuka > N detik (mis. 20 s) tanpa jeda, naikkan margin ambang secara
  adaptif sampai ada jeda; turunkan lagi pelan-pelan. Catat kejadiannya ke FlightLog (`EVT gate_adapt`).
- **Selesai bila:** unit test + event muncul di log.

### A5. Uji jalan 3 HP setelah A1–A4
- **Kerjakan:** rilis, jalan ≥ 20 menit dengan 3 HP + intercom, MiFi di posisi yang sama dengan
  perjalanan pembanding. Bandingkan `sent/s`, persen paket hilang, `missing` dengan log 12 Des.
- **Selesai bila:** angka dicatat di kartu ini / issue; AGENTS.md diperbarui bila ada pelajaran baru.

---

## B. BYE saat Stop

### B1. Kirim BYE dari thread jaringan — ✅ selesai 13 Des
> `sendByeAndWait()`: 3 kiriman × 15 ms di thread `room-bye`, di-join ≤100 ms, sebelum socket ditutup
> dan `peers` dikosongkan. Belum diuji di Oppo (uji lapangan: peer hilang < 1 detik, bukan 30 detik).
- **Masalah:** `send_error NetworkOnMainThreadException` di Oppo saat Stop → BYE tidak terkirim,
  HP lain baru melupakan peer setelah 30 detik.
- **Kerjakan:** kirim BYE (2–3x, beda beberapa ms) di thread latar sebelum socket ditutup; tunggu
  maksimal ±100 ms lalu tutup.
- **Selesai bila:** tidak ada `NetworkOnMainThreadException` di log Stop; HP lain mencatat peer pergi
  < 1 detik setelah Stop.
- **File:** `RoomEngine.kt` (fungsi stop).

---

## C. Antrean kirim macet (kasus M11)

### C1. Ukur umur antrean kirim sendiri — ✅ selesai 13 Des
> `net/SendQueueHealth.kt` (murni, 8 test): RTT-minimum 10 detik per peer, `selfQueue` menyala bila
> ≥ 2 peer dan min semua peer > 1.000 ms. Baris `S` dapat `selfQueue=`/`rttMin10=`, baris `P` dapat
> `rttMin10=`. Replay log M11 12 Des: menyala 19,3 dari 48 menit, pertama di menit 2:55.
> **Keterbatasan untuk C3:** 9:46–23:01 M11 hanya punya 1 peer (Redmi di-forget) → aturan "≥ 2 peer"
> mematikan status tepat di puncak macet 15.686 ms. Wajar konservatif, tapi peringatan UI akan diam.
- **Kerjakan:** dari PING/PONG, hitung RTT ke tiap peer; tambahkan ke FlightLog nilai
  "RTT minimum 10 detik terakhir" per peer. RTT ≫ normal di SEMUA peer sekaligus = antrean di HP ini.
- **Selesai bila:** baris `S` punya field baru (mis. `selfQueue=1`) yang menyala di log M11 12 Des
  bila diputar ulang lewat logika yang sama (logika dipisah ke kelas murni + unit test).

### C2. Jangan kirim suara basi
- **Kerjakan:** saat C1 mendeteksi antrean macet, kurangi kiriman (mis. kirim hanya ke peer yang
  sedang aktif/bicara, atau lewati frame sampai RTT turun). Opsi lain untuk dievaluasi: perkecil
  `SO_SNDBUF` socket supaya antrean di sisi aplikasi tidak menumpuk.
- **Selesai bila:** unit test logika + uji di M11 dengan intercom tersambung: RTT M11 tidak lagi
  mencapai hitungan detik. Jangan klaim membaik tanpa uji jalan.

### C3. Tampilkan peringatan di UI bila HP ini sendiri macet — ✅ selesai 13 Des
> `RoomState.selfQueue` diisi dari `SendQueueHealth`, ditahan `net/SelfQueueNotice` (3 detik berturut
> supaya tidak berkedip; pulih = langsung hilang; 7 test). Kartu oranye "ANTREAN KIRIM" tanpa tombol,
> hanya tampil bila WiFi & intercom sudah benar (hierarki peringatan). Belum diuji di HP.
- **Kerjakan:** kartu peringatan oranye "Suara HP ini tertahan di WiFi — Bluetooth mengganggu WiFi.
  Pakai MiFi 5 GHz." (teks final menyesuaikan gaya UI). Tidak ada layar/tombol baru.

---

## D. Log diambil online (tanpa colok adb) — Cloudflare R2, tanpa login, tombol manual

**Keputusan pemilik (12 Des):** simpan di Cloudflare R2 lewat Worker; aplikasi tetap tanpa login;
unggah **hanya lewat tombol manual**, tidak pernah otomatis, supaya tidak mengganggu obrolan.

**Keputusan pemilik (13 Des):** tombol unggah tetap di Pengaturan dan boleh diketuk **kapan saja**,
termasuk saat sedang mengobrol. Alasannya: setelah Stop aplikasi langsung tertutup, jadi syarat "hanya
saat obrolan berhenti" (rencana D5) membuat tombol hampir tak bisa dipakai. Yang dikirim hanya log
setelah digzip — ratusan KB sekali ketuk.

**Model keamanan tanpa login** (catat juga di AGENTS.md):
- Repo & APK public → kunci unggah yang tertanam di APK **dianggap diketahui orang**. Kuncinya cuma
  penyaring bot iseng, bukan pengaman utama.
- Pengaman utama = Worker **hanya bisa menulis**: tidak ada endpoint baca, daftar, atau hapus. Bucket
  **tidak** dibuka publik (r2.dev mati, tanpa custom domain ke bucket). Membaca log hanya dari laptop
  lewat `wrangler r2 object get` / `fetch-logs` dengan akun Cloudflare pemilik.
- Jadi yang menemukan kunci **tidak bisa membaca atau menghapus** log. Risiko yang tersisa hanya
  spam (isi bucket diisi sampah / biaya). Diredam dengan: batas ukuran per file, rate limit per IP,
  batas total harian, nama objek dibuat server (tidak bisa menimpa file lain).
- Isi log yang sensitif bila bocor: nama HP, IP lokal, dan **lokasi GPS** kalau F9 dikerjakan
  (rute & rumah). Aman selama aturan "tanpa endpoint baca + bucket privat" tidak dilanggar.

### D1. Buat bucket R2 + Worker unggah — ✅ selesai 13 Des
- Bucket privat `room-logs` + Worker `room-log` di `server/` (`wrangler deploy`). URL
  `https://room-log.zihadrizkyef.workers.dev`; kunci unggah di secret `LOG_KEY` (salinan lokal
  `~/.room-log-key`). Satu rute `PUT /u/<deviceId>/<namaFile>`, header `x-room-key`, nama wajib
  `ride-*.log(.gz)`, ≤ 30 MB. Nama objek dibuat server `logs/<tanggal UTC>/<deviceId>/…`; bentrok
  diberi akhiran `-2`, `-3`.
- Uji curl 13 Des: PUT sah → 201 · tanpa kunci → 401 · `notes.txt` → 400 · isi kosong → 400 ·
  `..` di path → 404 · GET apa pun → 404. Isi objek diverifikasi lewat `wrangler r2 object get`.

### D2. Rem anti-spam — ✅ selesai 13 Des
- Rate Limiting binding 60 unggahan/60 detik per IP (`UPLOAD_LIMIT`) + batas 300 objek/hari (hitung
  prefix tanggal hari ini di R2).
- Diuji dengan menurunkan batas ke 3/menit: permintaan ke-4 → 429. Batasnya "approximate" — baru
  ketat beberapa detik setelah deploy, jadi jangan dipakai sebagai jaminan keras.

### D3. Kunci & URL masuk build lewat GitHub secret — ✅ selesai 13 Des
- `ROOM_LOG_URL` + `ROOM_LOG_KEY` sudah dipasang di GitHub secrets, masuk `BuildConfig` lewat
  `release.yml`.
- Tanpa secret (build lokal biasa) tombol tidak hilang melainkan jadi "Bagikan" (lembar berbagi),
  supaya build lokal tetap bisa mengambil log tanpa server.

### D4. `LogUploader` (logika, tanpa UI) — ✅ selesai 13 Des
- `log/LogUploader.kt`: satu `PUT` per file setelah digzip, tanda "terkirim" (nama+ukuran+waktu) di
  prefs `logupload`, sesi yang masih ditulis dilewati (`FlightLog.activeName`), menyambung dari sisa
  kalau gagal di tengah. Tanpa library pihak ketiga.
- `log/UploadPlan.kt`: pemilihan file murni + 6 unit test (urut lama dulu, lewati sesi berjalan,
  tidak kirim dua kali, file yang bertambah dikirim lagi, tanda file terhapus dibuang).

### D5. Tombol "Kirim log" di layar — ✅ selesai 13 Des (beda dari rencana)
- Tombolnya tetap di baris LOG PERJALANAN pada Pengaturan — desain baris itu sudah ada, jadi tidak
  perlu mockup baru. Status: "Mengirim n/total" + bilah kemajuan, "Terkirim", "Gagal — coba lagi"
  (pesannya menerjemahkan 401/413/429/5xx).
- Beda dari rencana: tidak ditahan saat obrolan berjalan (keputusan 13 Des di atas), dan baris yang
  sama menyediakan "Bagikan sebagai file" sebagai jalan cadangan.
- Diuji ujung-ke-ujung di emulator 13 Des: 2 file contoh → kedua objek muncul di R2 dan isinya utuh
  setelah gunzip; sesi yang sedang ditulis memang dilewati; mode pesawat → pesan "Tidak ada internet"
  + "Coba lagi" → setelah jaringan kembali hanya sisa file yang dikirim.

### D6. Skrip ambil log di laptop — ✅ selesai 13 Des
- `tools/fetch-logs.py`: ListObjectsV2 + GET langsung ke API S3 R2, SigV4 ditandatangani sendiri
  (stdlib, tanpa dependensi). Hasil `.scratch/ridelogs/<hp>/logs/ride-*.log` — gzip dibuka otomatis,
  file yang sudah ada tidak ditimpa. Kredensial di `~/.room-r2.env`.
- `ana.py`, `minute.py`, `pairs.py` dipindah ke `tools/`.
- **Belum dijalankan dengan kredensial sungguhan**: token R2 (Object Read) belum dibuat. Yang sudah
  terbukti: tanpa kredensial → pesan jelas; dengan kunci palsu → R2 membalas 400 tentang panjang
  access key, artinya header SigV4 terbaca (bukan 403 tanda tangan salah).

---

## G. Memastikan penyebab putus-putus (eksperimen, bukan kode)

Temuan dari 12 sesi (lihat analisis 12 Des): putus-putus **per sesi**, bukan per HP — kalau buruk,
semua pasangan HP buruk bersamaan, termasuk Oppo↔Redmi yang tidak melibatkan M11. Sesi buruk selalu
bersamaan dengan RTT M11 naik ke hitungan detik (antrean WiFi M11 membengkak) dan/atau semua gerbang
suara terbuka terus. Dugaan: satu HP yang WiFi-nya "sakit" (koeksistensi Bluetooth) + beban paket
penuh menghabiskan airtime MiFi untuk semua HP. Restart MiFi = semua HP sambung ulang (antrean M11
bersih) + MiFi mungkin pindah channel → kadang sembuh, kadang tidak.

### G1. Perjalanan tanpa M11
- Dua kali jalan dengan kondisi mirip: (a) Oppo + Redmi saja, (b) Oppo + Redmi + M11. Bandingkan
  persen paket hilang Oppo↔Redmi. Kalau (a) bersih dan (b) rusak → M11 penyebab utama.

### G2. Posisi MiFi
- Catat posisi MiFi tiap perjalanan (saku/tas/bagasi) di nama atau catatan sesi. RSSI sesi bagus
  ≈ −20, sesi 12 Des ≈ −50.

### G3. Channel MiFi
- Kunci channel MiFi (mis. 1, 6, 11 bergantian) daripada auto; catat channel tiap perjalanan.
  Atau coba MiFi 5 GHz bila ada.

### G4. Setelah A (gerbang suara) rilis
- Ulangi G1(b). Kalau gerbang tidak lagi terbuka terus, beban paket turun drastis → cek apakah sesi
  dengan M11 jadi stabil.

---

## F. Log sedalam-dalamnya

> Aplikasi pribadi → tidak ada batas privasi. Batasnya hanya: **tidak boleh menambah delay audio**
> (tulis log di thread terpisah, antrean tanpa blok; thread audio hanya menaruh angka ke ring buffer)
> dan ukuran file (kompres; unggah lewat D).

### F1. Infrastruktur log berkecepatan tinggi
- **Kerjakan:** penulis log di thread sendiri dengan ring buffer bebas-lock; format biner ringkas atau
  teks bergzip; rotasi berdasarkan total ukuran (mis. 200 MB) bukan "12 file terakhir".
- **Selesai bila:** benchmark/unit test: menulis 1.000 event/detik tidak menambah `readGapMax`/
  `writeMax` di thread audio.

### F2. Jejak per paket (pcap versi aplikasi)
- **Kerjakan:** tiap paket kirim/terima: waktu (elapsedRealtimeNanos), tipe, peer, seq, ukuran,
  hasil `send()`; untuk terima: waktu tiba + `time` pengirim. Memungkinkan hitung delay satu arah dan
  pola hilang (beruntun vs acak).
- **Selesai bila:** skrip analisis bisa menggambar delay satu arah per paket antar 2 HP.

### F3. Sinkronisasi jam antar HP
- **Kerjakan:** dari PING/PONG catat offset jam tiap peer (gaya NTP: min RTT → offset). Tulis ke log
  supaya log 3 HP bisa dijajarkan di skala milidetik, bukan sekadar detik.

### F4. Statistik kernel/jaringan per detik
- **Kerjakan:** baca `/proc/net/snmp` (Udp: InErrors, RcvbufErrors, SndbufErrors), `/proc/net/dev`
  (paket/drop interface wlan0), ukuran antrean socket bila terbaca. Bedakan "hilang di udara" vs
  "dibuang HP sendiri".
- **Catatan:** sebagian file `/proc` dibatasi di Android 10+; catat apa yang bisa terbaca per HP.

### F5. Detail WiFi
- **Kerjakan:** BSSID, channel, lebar kanal, tx/rx link speed (API 29+), standar WiFi, status
  low-latency/high-perf lock benar-benar aktif, hasil scan berkala (jumlah AP & kekuatan di channel
  yang sama = interferensi). Scan hanya saat tidak ngobrol atau sangat jarang (scan bisa ganggu delay).

### F6. Detail Bluetooth/audio
- **Kerjakan:** setiap perubahan: mode `AudioManager`, communication device, status SCO, codec/profil
  HFP (bila terbaca), sample rate efektif, `routedDevice` rekam & putar, `AudioTrack` underrun,
  latency `AudioTrack` (getTimestamp), event headset connect/disconnect.

### F7. Detail gerbang suara per frame
- **Kerjakan:** per frame 20 ms: dB, lantai, keputusan buka/tutup (biner ringkas). Wajib untuk
  menyetel A3/A4 dari data jalan sungguhan.

### F8. Rekaman audio pendek untuk diagnosis
- **Kerjakan:** simpan potongan PCM (mis. 10 detik) mic sendiri dan hasil mix yang diputar saat
  kejadian tertentu: gerbang terbuka > 20 s, `missing` melonjak, peer putus. Simpan sebagai WAV,
  ikut terunggah (D). Batasi jumlah per sesi.

### F9. Konteks perjalanan
- **Kerjakan:** lokasi GPS + kecepatan tiap detik (izin Lokasi sudah ada), baterai & status cas,
  suhu/thermal, CPU, layar nyala/mati, mode hemat daya, Doze. Untuk mencocokkan putus-putus dengan
  tempat/kecepatan/posisi MiFi.

### F10. Crash & logcat
- **Kerjakan:** `Thread.setDefaultUncaughtExceptionHandler` menulis stack trace ke log; tangkap
  logcat proses sendiri (`logcat --pid`) ke file per sesi.

### F11. Perbarui alat analisis
- **Kerjakan:** `tools/ana.py`/`minute.py` membaca format baru (F2–F9) dan membuat laporan per
  perjalanan (ringkasan + grafik sederhana). Dokumentasikan format log di AGENTS.md.
