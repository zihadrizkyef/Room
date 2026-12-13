#!/usr/bin/env python3
"""Tarik log Room dari bucket Cloudflare R2 ke laptop.

Bucket-nya privat dan Worker unggah sengaja tidak punya endpoint baca, jadi skrip ini bicara langsung
ke API S3 milik R2 dengan kredensial pemilik (token yang dibuat di dashboard Cloudflare). Tanpa
dependensi: SigV4 ditandatangani sendiri memakai stdlib.

Kredensial (env, atau berkas ~/.room-r2.env berisi baris KEY=VALUE):
    R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY   [R2_BUCKET opsional, default room-logs]

Contoh:
    python tools/fetch-logs.py                      # semua log → .scratch/ridelogs/
    python tools/fetch-logs.py --since 2026-12-12   # hanya hari itu (UTC) dan sesudahnya
    python tools/fetch-logs.py --list               # tampilkan nama objek saja

Hasilnya sama dengan `adb pull`: .scratch/ridelogs/<hp>/logs/ride-*.log (gzip dibuka otomatis),
jadi ana.py / minute.py / pairs.py bisa langsung dipakai.
"""

import argparse
import datetime as dt
import gzip
import hashlib
import hmac
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

REGION = "auto"
SERVICE = "s3"
EMPTY_SHA = hashlib.sha256(b"").hexdigest()


def credentials():
    env = dict(os.environ)
    local = os.path.expanduser("~/.room-r2.env")
    if os.path.exists(local):
        with open(local, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                env.setdefault(k.strip(), v.strip().strip('"').strip("'"))
    need = ("R2_ACCOUNT_ID", "R2_ACCESS_KEY_ID", "R2_SECRET_ACCESS_KEY")
    missing = [k for k in need if not env.get(k)]
    if missing:
        sys.exit(
            "Kredensial kurang: %s\n"
            "Buat token R2 (Object Read) di dashboard Cloudflare, lalu isi ~/.room-r2.env:\n"
            "  R2_ACCOUNT_ID=...\n  R2_ACCESS_KEY_ID=...\n  R2_SECRET_ACCESS_KEY=...\n" % ", ".join(missing)
        )
    return env


def _hmac(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def signed_headers(method: str, host: str, path: str, query: dict, creds) -> dict:
    now = dt.datetime.now(dt.timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    day = now.strftime("%Y%m%d")

    canonical_uri = urllib.parse.quote(path, safe="/~")
    canonical_query = "&".join(
        f"{urllib.parse.quote(k, safe='-_.~')}={urllib.parse.quote(v, safe='-_.~')}"
        for k, v in sorted(query.items())
    )
    canonical_headers = f"host:{host}\nx-amz-content-sha256:{EMPTY_SHA}\nx-amz-date:{amz_date}\n"
    signed = "host;x-amz-content-sha256;x-amz-date"
    canonical_request = "\n".join(
        [method, canonical_uri, canonical_query, canonical_headers, signed, EMPTY_SHA]
    )

    scope = f"{day}/{REGION}/{SERVICE}/aws4_request"
    to_sign = "\n".join(
        ["AWS4-HMAC-SHA256", amz_date, scope, hashlib.sha256(canonical_request.encode()).hexdigest()]
    )
    key = _hmac(f"AWS4{creds['R2_SECRET_ACCESS_KEY']}".encode(), day)
    key = _hmac(key, REGION)
    key = _hmac(key, SERVICE)
    key = _hmac(key, "aws4_request")
    signature = hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()

    return {
        "x-amz-date": amz_date,
        "x-amz-content-sha256": EMPTY_SHA,
        "Authorization": (
            f"AWS4-HMAC-SHA256 Credential={creds['R2_ACCESS_KEY_ID']}/{scope}, "
            f"SignedHeaders={signed}, Signature={signature}"
        ),
    }


def call(method: str, host: str, path: str, query: dict, creds) -> bytes:
    url = f"https://{host}{path}"
    if query:
        url += "?" + "&".join(f"{urllib.parse.quote(k)}={urllib.parse.quote(v)}" for k, v in query.items())
    req = urllib.request.Request(url, method=method, headers=signed_headers(method, host, path, query, creds))
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.read()
    except urllib.error.HTTPError as e:
        sys.exit(f"HTTP {e.code} untuk {method} {path}: {e.read()[:300].decode('utf-8', 'replace')}")


def list_objects(host: str, bucket: str, prefix: str, creds):
    token = None
    while True:
        q = {"list-type": "2", "prefix": prefix, "max-keys": "1000"}
        if token:
            q["continuation-token"] = token
        root = ET.fromstring(call("GET", host, f"/{bucket}", q, creds))
        ns = root.tag.split("}")[0] + "}" if root.tag.startswith("{") else ""
        for item in root.findall(f"{ns}Contents"):
            yield (
                item.findtext(f"{ns}Key"),
                int(item.findtext(f"{ns}Size") or 0),
            )
        token = root.findtext(f"{ns}NextContinuationToken")
        if not token:
            return


NAME = re.compile(r"^ride-\d{8}-\d{6}-(?P<phone>[A-Za-z0-9_]+)\.log(?:\.gz)?$")


def phone_of(key: str) -> str:
    """Nama HP diambil dari nama file (sudah disanitasi aplikasi), supaya folder sama dengan adb pull."""
    m = NAME.match(key.rsplit("/", 1)[-1])
    return (m.group("phone").lower() if m else "lain")


def main() -> None:
    ap = argparse.ArgumentParser(description="Tarik log Room dari R2.")
    ap.add_argument("--out", default=".scratch/ridelogs", help="folder tujuan (default .scratch/ridelogs)")
    ap.add_argument("--since", help="hanya log dengan tanggal (UTC) >= ini, format YYYY-MM-DD")
    ap.add_argument("--device", help="hanya id HP tertentu (folder di bucket)")
    ap.add_argument("--list", action="store_true", help="tampilkan nama objek, tidak mengunduh")
    args = ap.parse_args()

    creds = credentials()
    bucket = creds.get("R2_BUCKET", "room-logs")
    host = f"{creds['R2_ACCOUNT_ID']}.r2.cloudflarestorage.com"

    keys = []
    for key, size in list_objects(host, bucket, "logs/", creds):
        day = key.split("/")[1] if key.count("/") >= 1 else ""
        if args.since and day < args.since:
            continue
        if args.device and key.split("/")[2] != args.device:
            continue
        keys.append((key, size))

    if not keys:
        print("Tidak ada objek.")
        return
    keys.sort()
    for key, size in keys:
        print(f"{size:>9}  {key}")
    if args.list:
        print(f"\n{len(keys)} objek, {sum(s for _, s in keys) / 1024:.0f} KB total")
        return

    for key, size in keys:
        dest_dir = os.path.join(args.out, phone_of(key), "logs")
        name = key.rsplit("/", 1)[-1]
        if name.endswith(".gz"):
            name = name[:-3]
        path = os.path.join(dest_dir, name)
        if os.path.exists(path) and os.path.getsize(path) > 0:
            continue   # sudah pernah ditarik; jangan timpa
        os.makedirs(dest_dir, exist_ok=True)
        raw = call("GET", host, f"/{bucket}/{key}", {}, creds)
        with open(path, "wb") as f:
            f.write(gzip.decompress(raw) if key.endswith(".gz") else raw)
        print(f"  → {path} ({len(raw)} B terunduh)")

    print(f"\n{len(keys)} objek dari bucket {bucket} → {args.out}")


if __name__ == "__main__":
    main()
