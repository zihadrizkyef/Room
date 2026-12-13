/**
 * Worker unggah log Room. Hanya menulis ke bucket R2 privat.
 *
 * Satu-satunya rute: `PUT /u/<deviceId>/<namaFile>` dengan header `x-room-key`. Tidak ada GET,
 * daftar, atau hapus — membaca log hanya dari laptop memakai kredensial R2 pemilik
 * (`tools/fetch-logs.py`). Jadi kunci yang tertanam di APK hanya bisa menambah file, bukan
 * membaca atau menghapusnya.
 *
 * Isi yang diterima: teks angka teknis hasil gzip dari HP (nama HP, IP lokal, statistik paket).
 * Nama HP ada di nama file, jadi tidak perlu metadata tambahan untuk tahu HP mana.
 */

const MAX_BYTES = 30 * 1024 * 1024;   // satu file; log per sesi jauh di bawah ini
const MAX_PER_DAY = 300;              // total unggahan per hari (rem biaya)
const DEVICE = /^[A-Za-z0-9_-]{4,40}$/;
const NAME = /^ride-[A-Za-z0-9._-]{1,90}\.log(\.gz)?$/;

export default {
  async fetch(req, env) {
    if (req.method !== "PUT") return notFound();
    const m = new URL(req.url).pathname.match(/^\/u\/([^/]+)\/([^/]+)$/);
    if (!m) return notFound();
    const [, device, name] = m;

    if (!same(req.headers.get("x-room-key"), env.LOG_KEY)) return json({ error: "kunci salah" }, 401);
    if (!DEVICE.test(device) || !NAME.test(name)) return json({ error: "nama tidak sah" }, 400);

    const declared = Number(req.headers.get("content-length") ?? 0);
    if (declared > MAX_BYTES) return json({ error: "terlalu besar" }, 413);

    // Rem per IP: 60 unggahan per menit. Dilewati kalau binding tidak ada (dev lokal).
    const ip = req.headers.get("cf-connecting-ip") ?? "?";
    if (env.UPLOAD_LIMIT) {
      const { success } = await env.UPLOAD_LIMIT.limit({ key: ip });
      if (!success) return json({ error: "terlalu sering" }, 429);
    }

    const day = new Date().toISOString().slice(0, 10);
    if (await dayIsFull(env, day)) return json({ error: "kuota harian habis" }, 429);

    const body = await req.arrayBuffer();
    if (body.byteLength === 0) return json({ error: "isi kosong" }, 400);
    if (body.byteLength > MAX_BYTES) return json({ error: "terlalu besar" }, 413);

    const key = await freeKey(env, day, device, name);
    if (!key) return json({ error: "nama bentrok" }, 409);

    await env.LOGS.put(key, body, {
      httpMetadata: { contentType: "application/gzip" },
      customMetadata: { uploaded: new Date().toISOString(), ip, ua: (req.headers.get("user-agent") ?? "").slice(0, 120) },
    });
    return json({ ok: true, key }, 201);
  },
};

/** Nama objek dibuat server supaya unggahan tidak bisa menimpa file lain. */
async function freeKey(env, day, device, name) {
  const ext = name.endsWith(".gz") ? ".log.gz" : ".log";
  const base = name.slice(0, name.length - ext.length);
  for (let i = 1; i < 50; i++) {
    const key = `logs/${day}/${device}/${i === 1 ? base : `${base}-${i}`}${ext}`;
    if (!(await env.LOGS.head(key))) return key;
  }
  return null;
}

async function dayIsFull(env, day) {
  const listed = await env.LOGS.list({ prefix: `logs/${day}/`, limit: 1000 });
  return listed.objects.length >= MAX_PER_DAY;
}

function same(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const json = (body, status) =>
  new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });

// Selain PUT ke rute yang benar: 404, termasuk GET — tidak ada jalan membaca lewat Worker.
const notFound = () => json({ error: "tidak ada" }, 404);
