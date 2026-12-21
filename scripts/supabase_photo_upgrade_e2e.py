#!/usr/bin/env python3
"""Photos written before the photo storage migration survive the upgrade (docs/photo-storage.md).

Before 20261221120000_photo_storage a photo's object could have any name in its owner's folder;
scripts/supabase_access_e2e.py used <user_id>/<photo id>.jpg. This script resets the local stack to
the migration before it, has account A write a plant, two growth records with memos and a photo on
each the way the earlier contract allowed (object uploaded through Storage at
<user_id>/<photo id>.jpg, metadata through rpc/sync_write), applies the rest with
`supabase migration up`, and checks over the real HTTP APIs that:

* the upgrade succeeds and keeps the memos, the photo metadata (path, state, version) and objects;
* A fetches the photo through a 5-minute signed URL at the path its metadata names, byte for byte,
  and B cannot get a link for it;
* the old photo stays writable with its path (resend, tombstone after deleting its object), but
  cannot be pointed at another non-canonical name;
* a new photo still has exactly one object, <user_id>/<photo id>: a `.jpg` name is refused.

DESTRUCTIVE: `supabase db reset` wipes the stack's data. Run it on a stack of your own
(SUPABASE_WORKDIR points at one started from another directory). With `--app` it then runs the
app's client on an emulator against the upgraded stack (PhotoUpgradeE2eTest through
scripts/e2e_local.sh, same needs as that script). Prints one line per check and exits 1 if any
check failed.
"""
import base64
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKDIR = pathlib.Path(os.environ.get("SUPABASE_WORKDIR") or ROOT)
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
PHOTO_MIGRATION = "20261221120000"
PASSWORD = "local-only-pw-123"
checks = failures = 0


def check(name, ok, detail="", fatal=False):
    """Record one check. A failed fatal check stops the run; others are counted."""
    global checks, failures
    checks += 1
    failures += not ok
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""), flush=True)
    if fatal and not ok:
        sys.exit(1)


def cli(*args):
    result = subprocess.run([SUPABASE, *args, "--workdir", str(WORKDIR)], cwd=ROOT, capture_output=True, text=True)
    return result.returncode, result.stdout + result.stderr


versions = sorted(p.name.split("_", 1)[0] for p in (WORKDIR / "supabase" / "migrations").glob("*.sql"))
before = max(v for v in versions if v < PHOTO_MIGRATION)
code, out = cli("db", "reset", "--version", before)
check(f"stack reset to {before}, the migration before the photo storage one", code == 0, out[-400:], fatal=True)

status_env = cli("status", "-o", "env")[1]
env = {k: v.strip().strip('"') for k, v in (line.split("=", 1) for line in status_env.splitlines() if "=" in line)}
API, ANON_KEY, MAILPIT = env["API_URL"], env["ANON_KEY"], env["MAILPIT_URL"]
REST, STORAGE = f"{API}/rest/v1", f"{API}/storage/v1"


def call(method, url, token=None, body=None, headers=None, raw=None):
    h = {"apikey": ANON_KEY}
    if token:
        h["Authorization"] = f"Bearer {token}"
    data = raw
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    h.update(headers or {})
    request = urllib.request.Request(url, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(request) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.read()


def sign_up(who):
    email = f"{who}-{uuid.uuid4().hex[:8]}@leafdam.test"
    call("POST", f"{API}/auth/v1/signup", body={"email": email, "password": PASSWORD})
    link = None
    for _ in range(40):
        with urllib.request.urlopen(f"{MAILPIT}/api/v1/search?query=to:{email}") as r:
            messages = json.loads(r.read())["messages"]
        if messages:
            with urllib.request.urlopen(f"{MAILPIT}/api/v1/message/{messages[0]['ID']}") as r:
                link = re.search(r"https?://\S+/auth/v1/verify\?\S+", json.loads(r.read())["Text"]).group(0)
            break
        time.sleep(0.25)
    check(f"{who}: confirmation mail arrives in the local Mailpit inbox", link is not None, fatal=True)
    no_redirect = type("NoRedirect", (urllib.request.HTTPRedirectHandler,), {"redirect_request": lambda *a, **k: None})
    try:
        urllib.request.build_opener(no_redirect).open(link)
    except urllib.error.HTTPError:
        pass
    status, text = call("POST", f"{API}/auth/v1/token?grant_type=password", body={"email": email, "password": PASSWORD})
    check(f"{who}: signs in after confirming", status == 200, f"HTTP {status}", fatal=True)
    token = json.loads(text)
    return token["user"]["id"], token["access_token"], email


def sync(token, table, row_data, base=None, op="upsert"):
    """One write through rpc/sync_write; returns its status ('applied', 'conflict') or 'HTTP <code> <body>'."""
    status, text = call("POST", f"{REST}/rpc/sync_write", token,
                        {"request_id": str(uuid.uuid4()), "table_name": table, "op": op,
                         "base_version": base, "row_data": row_data})
    return json.loads(text)["status"] if status == 200 else f"HTTP {status} {text[:160].decode(errors='replace')}"


def upload(token, path, data):
    return call("POST", f"{STORAGE}/object/growth-photos/{path}", token, raw=data,
                headers={"Content-Type": "image/jpeg", "x-upsert": "false"})[0]


def own_rows(token):
    status, text = call("POST", f"{REST}/rpc/read_own_rows", token, {})
    check("A reads their rows", status == 200, f"HTTP {status}", fatal=True)
    return json.loads(text)


def signed_url(token, path):
    """A link valid 300 s, as the app asks for it; None when Storage does not sign it."""
    status, text = call("POST", f"{STORAGE}/object/sign/growth-photos/{path}", token, {"expiresIn": 300})
    return f"{STORAGE}{json.loads(text)['signedURL']}" if status == 200 else None


def link_seconds(url):
    """How long a signed URL's token is valid (exp - iat), read from its JWT payload."""
    token = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)["token"][0]
    payload = token.split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    return claims["exp"] - claims["iat"]


a_id, a, a_email = sign_up("a")
b_id, b, _ = sign_up("b")
stamp = "2026-12-20T09:00:00+09:00"
plant, kept_record, gone_record, kept, gone = (str(uuid.uuid4()) for _ in range(5))
kept_path, gone_path = f"{a_id}/{kept}.jpg", f"{a_id}/{gone}.jpg"
kept_bytes = b"\xff\xd8\xff\xe0leafdam-photo-from-before-the-upgrade\xff\xd9"
gone_bytes = b"\xff\xd8\xff\xe0leafdam-photo-to-delete\xff\xd9"


def record(record_id, memo):
    return {"id": record_id, "user_id": a_id, "plant_id": plant, "record_date": "2026-12-20", "memo": memo,
            "client_created_at": stamp}


def photo(photo_id, record_id, path, size):
    return {"id": photo_id, "user_id": a_id, "record_id": record_id, "mime_type": "image/jpeg", "byte_size": size,
            "client_added_at": stamp, "upload_state": "uploaded", "object_path": path}


# --- Before the upgrade: what the earlier contract allowed --------------------------------------
check("before: A uploads two photo objects named <user_id>/<photo id>.jpg",
      [upload(a, kept_path, kept_bytes), upload(a, gone_path, gone_bytes)] == [200, 200])
written = [sync(a, "plants", {"id": plant, "user_id": a_id, "name": "몬스테라"}),
           sync(a, "growth_records", record(kept_record, "keep this note")),
           sync(a, "growth_records", record(gone_record, "delete this photo later")),
           sync(a, "growth_photos", photo(kept, kept_record, kept_path, len(kept_bytes))),
           sync(a, "growth_photos", photo(gone, gone_record, gone_path, len(gone_bytes)))]
check("before: A records a plant, two growth records and their photos", written == ["applied"] * 5, str(written),
      fatal=True)
check("before: A renames the plant: version 2",
      sync(a, "plants", {"id": plant, "user_id": a_id, "name": "몬스테라 알보"}, base=1) == "applied")

# --- The upgrade --------------------------------------------------------------------------------
code, out = cli("migration", "up")
check("supabase migration up applies the photo storage migration over the old photos",
      code == 0 and PHOTO_MIGRATION in out, out[-600:], fatal=True)
code, out = cli("migration", "list")
start = out.find("{")
listed = json.JSONDecoder().raw_decode(out[start:])[0].get("migrations", []) if code == 0 and start >= 0 else []
check("every migration is applied", [(m["local"], m["remote"]) for m in listed] == [(v, v) for v in versions], out[-600:])

# --- After the upgrade --------------------------------------------------------------------------
rows = own_rows(a)
memos = sorted(r["memo"] for r in rows["growth_records"] if r["deleted_at"] is None)
check("after: both memos are kept", memos == ["delete this photo later", "keep this note"], str(memos))
photos = {r["id"]: (r["upload_state"], r["object_path"], r["server_version"], r["deleted_at"]) for r in rows["growth_photos"]}
check("after: both photos keep state, path and version",
      photos == {kept: ("uploaded", kept_path, 1, None), gone: ("uploaded", gone_path, 1, None)}, str(photos))
# content_version (20261221210000_care_schedules.sql) starts at each old row's server_version.
versions_now = [(r["server_version"], r["content_version"]) for r in rows["plants"]]
check("after: the renamed plant has content_version 2, its server_version", versions_now == [(2, 2)], str(versions_now))
check("after: a change of the plant made on version 1, before the rename, is still a conflict",
      sync(a, "plants", {"id": plant, "user_id": a_id, "name": "늦은 이름"}, base=1) == "conflict")

url = signed_url(a, kept_path)
check("after: A gets a 5-minute link at the path the metadata names", url is not None and link_seconds(url) == 300)
status, body = call("GET", url) if url else (None, b"")
check("after: the link serves the old photo byte for byte", (status, body) == (200, kept_bytes), f"HTTP {status}")
check("after: B gets no link for A's old photo, as for a missing key",
      signed_url(b, kept_path) is None and signed_url(b, f"{a_id}/{uuid.uuid4()}.jpg") is None)

check("after: resending the old photo's metadata with its path is applied",
      sync(a, "growth_photos", photo(kept, kept_record, kept_path, len(kept_bytes)), base=1) == "applied")
other_jpg = f"{a_id}/{kept}.png"
check("after: A uploads another object to point the old photo at", upload(a, other_jpg, kept_bytes) == 200)
moved = sync(a, "growth_photos", photo(kept, kept_record, other_jpg, len(kept_bytes)), base=2)
check("after: the old photo cannot be pointed at another non-canonical object", moved.startswith("HTTP 400"), moved)

status = call("DELETE", f"{STORAGE}/object/growth-photos/{gone_path}", a)[0]
check("after: A deletes the other old photo's object", status == 200, f"HTTP {status}")
check("after: and tombstones its metadata", sync(a, "growth_photos", {"id": gone, "user_id": a_id}, base=1, op="delete") == "applied")

new_photo, new_record = str(uuid.uuid4()), str(uuid.uuid4())
check("after: A records a new growth record", sync(a, "growth_records", record(new_record, "new photo")) == "applied")
check("after: A uploads a new photo's object as <user_id>/<photo id>.jpg", upload(a, f"{a_id}/{new_photo}.jpg", kept_bytes) == 200)
refused = sync(a, "growth_photos", photo(new_photo, new_record, f"{a_id}/{new_photo}.jpg", len(kept_bytes)))
check("after: a new photo cannot be recorded at a .jpg name", refused.startswith("HTTP 400"), refused)
check("after: A uploads it as <user_id>/<photo id>", upload(a, f"{a_id}/{new_photo}", kept_bytes) == 200)
check("after: and records it there",
      sync(a, "growth_photos", photo(new_photo, new_record, f"{a_id}/{new_photo}", len(kept_bytes))) == "applied")

rows = own_rows(a)
final = {r["id"]: (r["object_path"], r["deleted_at"] is None) for r in rows["growth_photos"]}
check("after: the old photo is live at its .jpg path, the deleted one is a tombstone, the new one canonical",
      final == {kept: (kept_path, True), gone: (gone_path, False), new_photo: (f"{a_id}/{new_photo}", True)}, str(final))
url = signed_url(a, kept_path)
check("after: the old photo still downloads", url is not None and call("GET", url) == (200, kept_bytes))

if "--app" in sys.argv[1:] and failures == 0:
    # The app's own client on an empty emulator device, against this upgraded stack (kept, not reset).
    app_env = os.environ | {"SUPABASE_WORKDIR": str(WORKDIR), "E2E_RESET": "0",
                            "E2E_ARGS": f"legacyEmail={a_email} legacyPassword={PASSWORD} legacyPath={kept_path}"}
    code = subprocess.run([str(ROOT / "scripts" / "e2e_local.sh"), "PhotoUpgradeE2eTest"], cwd=ROOT, env=app_env).returncode
    check("app: an empty device gets the old photo from its path and deletes it there (PhotoUpgradeE2eTest)",
          code == 0, f"scripts/e2e_local.sh exit {code}")

print(f"{checks - failures}/{checks} checks passed")
print("ALL PASS" if failures == 0 else "FAIL")
sys.exit(1 if failures else 0)
