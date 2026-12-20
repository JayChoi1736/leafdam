#!/usr/bin/env python3
"""Owner-only access over the real HTTP APIs of the local Supabase stack.

Run from anywhere after `supabase start` (Docker). Uses only the Python standard library.

Signs up two accounts A and B by email, confirms them through the local Mailpit inbox, and has
A create one row in every table and one photo. Then B (and a request without a session) tries
to read, change and delete them, and every refusal is compared with the refusal for a target
that does not exist: status and body must be identical, so a refusal never tells whether the
target exists (docs/account-data-boundary.md section 5). The two limited exceptions, Storage
many-object delete and folder list, must answer exactly `200 []` for both targets
(docs/supabase-local.md). Finally A's rows and photo bytes are read back unchanged. Prints one
line per check and exits 1 if any check failed.

The stack keeps the two test accounts and their rows; `supabase db reset` clears them.
"""
import base64
import datetime
import hashlib
import hmac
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
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
PASSWORD = "local-only-pw-123"

status_env = subprocess.run([SUPABASE, "status", "-o", "env"], cwd=ROOT, capture_output=True, text=True, check=True).stdout
env = {k: v.strip().strip('"') for k, v in (line.split("=", 1) for line in status_env.splitlines() if "=" in line)}
API, ANON_KEY, MAILPIT = env["API_URL"], env["ANON_KEY"], env["MAILPIT_URL"]
REST, STORAGE = f"{API}/rest/v1", f"{API}/storage/v1"
checks = failures = 0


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


def check(name, ok, detail="", fatal=False):
    """Record one check. A failed fatal check (setup) stops the run; others are counted."""
    global checks, failures
    checks += 1
    failures += not ok
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
    if fatal and not ok:
        sys.exit(1)


def same_refusal(name, foreign, missing, expected_status):
    """The refusal for the existing target equals the one for a missing target."""
    ok = foreign[0] == expected_status and foreign == missing
    check(f"{name}: {expected_status}, same as for a missing target", ok,
          f"existing {foreign[0]} {foreign[1][:200]!r} / missing {missing[0]} {missing[1][:200]!r}")
    return foreign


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
    return token["user"]["id"], token["access_token"]


def new_id():
    return str(uuid.uuid4())


a_id, a = sign_up("a")
b_id, b = sign_up("b")
stamp = "2026-12-20T09:00:00+09:00"
ids = {table: new_id() for table in ("plants", "watering_schedules", "care_events", "growth_records", "growth_photos")}
photo_path = f"{a_id}/{ids['growth_photos']}.jpg"
photo_bytes = b"\xff\xd8leafdam-test-photo"


def row(table, row_id, owner):
    """A full row for `table`; children point at A's real parents."""
    base = {"id": row_id, "user_id": owner}
    plant = {"plant_id": ids["plants"]}
    return base | {
        "plants": {"name": "몬스테라"},
        "watering_schedules": plant | {"interval_days": 7, "next_due_on": "2026-12-27"},
        "care_events": plant | {"request_id": str(uuid.uuid5(uuid.NAMESPACE_URL, row_id)),
                                "kind": "completed", "occurred_at": stamp,
                                "recorded_on": "2026-12-20", "recorded_zone_id": "Asia/Seoul"},
        "growth_records": plant | {"record_date": "2026-12-20", "memo": "새 잎", "client_created_at": stamp},
        "growth_photos": {"record_id": ids["growth_records"], "mime_type": "image/jpeg",
                          "byte_size": len(photo_bytes), "client_added_at": stamp,
                          "upload_state": "uploaded", "object_path": photo_path},
    }[table]


def upsert(table, token, body, prefer="return=minimal"):
    return call("POST", f"{REST}/{table}?on_conflict=user_id,id", token, body,
                {"Prefer": f"resolution=merge-duplicates,{prefer}"})


def read_own(token):
    status, text = call("POST", f"{REST}/rpc/read_own_rows", token, {})
    return status, (json.loads(text) if status == 200 else text)


def s3(method, path, session_token, query="", body=b""):
    """A request to the S3 protocol endpoint signed the way any signed-in client could sign it:
    access key = the local tenant id, secret = the public anon key, session token = the user's JWT."""
    url = urllib.parse.urlparse(API)
    uri = "/storage/v1/s3" + urllib.parse.quote(path)
    now = datetime.datetime.now(datetime.timezone.utc)
    amz_date, day = now.strftime("%Y%m%dT%H%M%SZ"), now.strftime("%Y%m%d")
    payload = hashlib.sha256(body).hexdigest()
    h = {"host": url.netloc, "x-amz-content-sha256": payload, "x-amz-date": amz_date, "x-amz-security-token": session_token}
    if body:
        h |= {"content-md5": base64.b64encode(hashlib.md5(body).digest()).decode(), "content-type": "application/xml"}
    names = sorted(h)
    canonical = "\n".join([method, uri, query, "".join(f"{n}:{h[n]}\n" for n in names), ";".join(names), payload])
    scope = f"{day}/local/s3/aws4_request"
    key = ("AWS4" + ANON_KEY).encode()
    for part in (day, "local", "s3", "aws4_request"):
        key = hmac.new(key, part.encode(), hashlib.sha256).digest()
    to_sign = f"AWS4-HMAC-SHA256\n{amz_date}\n{scope}\n{hashlib.sha256(canonical.encode()).hexdigest()}"
    h["Authorization"] = (f"AWS4-HMAC-SHA256 Credential=stub/{scope}, SignedHeaders={';'.join(names)}, "
                          f"Signature={hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()}")
    request = urllib.request.Request(f"{API}{uri}" + (f"?{query}" if query else ""), data=body or None, method=method,
                                     headers={k: v for k, v in h.items() if k != "host"})
    try:
        with urllib.request.urlopen(request) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.read()


# A creates one row in every table, one photo, and changes its own rows the supported way.
for table in ids:
    status, text = call("POST", f"{REST}/{table}", a, row(table, ids[table], a_id))
    check(f"AC-01 A creates a {table} row with POST", status == 201, f"HTTP {status} {text[:200]!r}", fatal=True)
status, text = call("POST", f"{STORAGE}/object/growth-photos/{photo_path}", a, raw=photo_bytes,
                    headers={"Content-Type": "image/jpeg"})
check("AC-02 A uploads a photo into own folder", status == 200, f"HTTP {status} {text[:200]!r}", fatal=True)

status, text = upsert("plants", a, row("plants", ids["plants"], a_id) | {"name": "몬스테라 델리시오사"},
                      "return=representation")
check("AC-01 A changes own plant by upsert, server_version 1 -> 2",
      status == 200 and json.loads(text)[0]["server_version"] == 2, f"HTTP {status} {text[:200]!r}")
status, text = upsert("care_events", a, row("care_events", ids["care_events"], a_id) | {"deleted_at": stamp},
                      "return=representation")
check("AC-01 A deletes own care event by upsert with the tombstone",
      status == 200 and json.loads(text)[0]["deleted_at"] is not None, f"HTTP {status} {text[:200]!r}")

status, before = read_own(a)
check("AC-01 A reads own rows through rpc/read_own_rows",
      status == 200 and {t: [r["id"] for r in before[t]] for t in ids} == {t: [ids[t]] for t in ids}, str(before)[:300])
status, got = call("GET", f"{STORAGE}/object/authenticated/growth-photos/{photo_path}", a)
check("AC-02 A downloads own photo", status == 200 and got == photo_bytes, f"HTTP {status}")

# B, and requests without a session, on A's rows. Each refusal must equal the one for a missing id.
ghost = new_id()
for table, row_id in ids.items():
    q = lambda target: f"{REST}/{table}?id=eq.{target}"
    same_refusal(f"AC-03 B reads A's {table} row by id", call("GET", q(row_id), b), call("GET", q(ghost), b), 403)
    same_refusal(f"AC-03 B changes A's {table} row", call("PATCH", q(row_id), b, {"deleted_at": stamp}),
                 call("PATCH", q(ghost), b, {"deleted_at": stamp}), 403)
    same_refusal(f"AC-03 B deletes A's {table} row", call("DELETE", q(row_id), b), call("DELETE", q(ghost), b), 403)
    same_refusal(f"AC-05 B sends A's queued {table} change (upsert owned by A)",
                 upsert(table, b, row(table, row_id, a_id) | {"deleted_at": stamp}),
                 upsert(table, b, row(table, ghost, a_id) | {"deleted_at": stamp}), 403)
    same_refusal(f"AC-07 signed-out read of A's {table} row", call("GET", q(row_id)), call("GET", q(ghost)), 401)

same_refusal("A's own direct table read is refused the same way (reads go through the RPC)",
             call("GET", f"{REST}/plants?id=eq.{ids['plants']}", a), call("GET", f"{REST}/plants?id=eq.{ghost}", b), 403)
same_refusal("AC-06 B creates a row owned by A", call("POST", f"{REST}/plants", b, row("plants", new_id(), a_id)),
             call("POST", f"{REST}/plants", b, row("plants", new_id(), a_id)), 403)
status_a, _ = call("POST", f"{REST}/plants", b, row("plants", ids["plants"], b_id))
status_g, _ = call("POST", f"{REST}/plants", b, row("plants", ghost, b_id))
check("B may create own rows with an id A also has: 201 as for an unused id", status_a == status_g == 201,
      f"{status_a} / {status_g}")

status, b_rows = read_own(b)
check("AC-03 rpc/read_own_rows gives B only B's rows",
      status == 200 and sorted(r["id"] for r in b_rows["plants"]) == sorted([ids["plants"], ghost])
      and all(r["user_id"] == b_id for t in ids for r in b_rows[t]), str(b_rows)[:300])
status, text = read_own(None)
check("AC-07 rpc/read_own_rows refuses a request without a session", status == 401, f"HTTP {status}")
status, text = call("GET", f"{REST}/plants?id=eq.{ids['plants']}&user_id=eq.{a_id}&select=name",
                    env["SERVICE_ROLE_KEY"])
check("server-side jobs (service_role) still read tables directly",
      status == 200 and json.loads(text) == [{"name": "몬스테라 델리시오사"}], f"HTTP {status} {text[:200]!r}")

# B, and requests without a session, on A's photo. Same comparison with a missing key in A's folder.
missing = f"{a_id}/{new_id()}.jpg"
obj = lambda path, kind="": f"{STORAGE}/object/{kind}growth-photos/{path}"
jpeg = {"Content-Type": "image/jpeg"}
same_refusal("AC-04 B downloads A's photo", call("GET", obj(photo_path, "authenticated/"), b),
             call("GET", obj(missing, "authenticated/"), b), 400)
same_refusal("AC-12c B asks for a signed URL of A's photo", call("POST", obj(photo_path, "sign/"), b, {"expiresIn": 300}),
             call("POST", obj(missing, "sign/"), b, {"expiresIn": 300}), 400)
same_refusal("AC-04 B overwrites A's photo", call("PUT", obj(photo_path), b, raw=b"x", headers=jpeg),
             call("PUT", obj(missing), b, raw=b"x", headers=jpeg), 400)
same_refusal("AC-04 B uploads over A's photo with upsert", call("POST", obj(photo_path), b, raw=b"x", headers=jpeg | {"x-upsert": "true"}),
             call("POST", obj(missing), b, raw=b"x", headers=jpeg | {"x-upsert": "true"}), 400)
deleted = same_refusal("AC-04 B deletes A's photo", call("DELETE", obj(photo_path), b), call("DELETE", obj(missing), b), 400)
check("AC-04 the photo delete refusal is a permission error", json.loads(deleted[1]).get("statusCode") == "403", deleted[1])
same_refusal("AC-07 signed-out delete of A's photo", call("DELETE", obj(photo_path)), call("DELETE", obj(missing)), 400)
same_refusal("AC-04 B moves A's photo into B's folder",
             call("POST", f"{STORAGE}/object/move", b, {"bucketId": "growth-photos", "sourceKey": photo_path, "destinationKey": f"{b_id}/m.jpg"}),
             call("POST", f"{STORAGE}/object/move", b, {"bucketId": "growth-photos", "sourceKey": missing, "destinationKey": f"{b_id}/m.jpg"}), 400)


# Limited exception (docs/supabase-local.md): many-object delete and folder list answer exactly
# `200 []` for A's key or folder and for a missing one alike, and remove or show nothing. They are
# not refusals, so clients never read them as a permission answer. A's own calls come first so an
# endpoint that always answered [] could not pass.
def bulk_delete(token, key):
    return call("DELETE", f"{STORAGE}/object/growth-photos", token, {"prefixes": [key]})


def list_folder(token, folder, search=""):
    return call("POST", f"{STORAGE}/object/list/growth-photos", token, {"prefix": folder, "search": search, "limit": 100})


def names(response):
    status, text = response
    return status, [entry["name"] for entry in json.loads(text)] if status == 200 else text


def same_empty(name, foreign, missing):
    try:
        empty = json.loads(foreign[1]) == []
    except ValueError:
        empty = False
    check(f"{name}: exactly 200 [], same as for a missing target", foreign[0] == 200 and empty and foreign == missing,
          f"existing {foreign[0]} {foreign[1][:200]!r} / missing {missing[0]} {missing[1][:200]!r}")


photo_name, missing_name, ghost_folder = photo_path.split("/")[1], missing.split("/")[1], new_id()
check("AC-02 A lists own folder and sees the photo", names(list_folder(a, a_id)) == (200, [photo_name]),
      str(names(list_folder(a, a_id))))
spare = f"{a_id}/{new_id()}.jpg"
status, _ = call("POST", obj(spare), a, raw=photo_bytes, headers=jpeg)
removed = names(bulk_delete(a, spare)) if status == 200 else (status, "spare upload failed")
check("AC-02 A's many-object delete removes own spare photo", removed == (200, [spare]), str(removed))
for who, token in (("AC-04 B", b), ("AC-07 signed-out", None)):
    same_empty(f"{who} many-object delete of A's photo", bulk_delete(token, photo_path), bulk_delete(token, missing))
    same_empty(f"{who} folder list of A's folder", list_folder(token, a_id), list_folder(token, ghost_folder))
    same_empty(f"{who} folder list searching A's photo name",
               list_folder(token, a_id, photo_name), list_folder(token, a_id, missing_name))
status, got = call("GET", f"{STORAGE}/object/authenticated/growth-photos/{photo_path}", a)
check("A's photo bytes are unchanged after the many-object deletes and lists", status == 200 and got == photo_bytes,
      f"HTTP {status}")
check("A's folder still lists only the photo", names(list_folder(a, a_id)) == (200, [photo_name]),
      str(names(list_folder(a, a_id))))


# The S3 protocol is off (supabase/config.toml). When it was on, B's signed S3 delete got 403 for
# A's key and 204 for a missing key, and a multi-delete listed AccessDenied vs Deleted.
def s3_both(method, path_for, query="", body_for=lambda key: b""):
    """B's S3 request on A's key and on the missing key; the echoed key is masked before comparing."""
    return [(status, text.replace(key.encode(), b"<key>"))
            for key in (photo_path, missing)
            for status, text in [s3(method, path_for(key), b, query, body_for(key))]]


same_refusal("AC-04 B's S3 read of A's photo: route absent", *s3_both("GET", lambda k: f"/growth-photos/{k}"), 404)
same_refusal("AC-04 B's S3 delete of A's photo: route absent", *s3_both("DELETE", lambda k: f"/growth-photos/{k}"), 404)
same_refusal("AC-04 B's S3 multi-delete of A's photo: route absent",
             *s3_both("POST", lambda k: "/growth-photos", "delete=",
                      lambda k: f"<Delete><Object><Key>{k}</Key></Object></Delete>".encode()), 404)

# Nothing of A's changed.
status, after = read_own(a)
check("A's rows are unchanged after every refused request", status == 200 and after == before)
status, got = call("GET", f"{STORAGE}/object/authenticated/growth-photos/{photo_path}", a)
check("A's photo bytes are unchanged", status == 200 and got == photo_bytes, f"HTTP {status}")
status, text = call("DELETE", obj(photo_path), a)
check("AC-02 A deletes own photo", status == 200, f"HTTP {status} {text[:200]!r}")
status, _ = call("GET", obj(photo_path, "authenticated/"), a)
check("A's deleted photo is gone", status == 400)
if failures:
    print(f"{failures} of {checks} checks FAILED")
    sys.exit(1)
print(f"ALL PASS ({checks} checks)")
