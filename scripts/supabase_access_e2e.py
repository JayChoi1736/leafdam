#!/usr/bin/env python3
"""Owner-only access over the real HTTP APIs of the local Supabase stack.

Run from anywhere after `supabase start` (Docker). Uses only the Python standard library.

Signs up two accounts A and B by email, confirms them through the local Mailpit inbox, and has
A create one row in every table (through rpc/sync_write, the only client write) and one photo.
Then B (and a request without a session) tries to read, change and delete them, and every
refusal is compared with the refusal for a target that does not exist: status and body must be
identical, so a refusal never tells whether the target exists (docs/account-data-boundary.md
section 5). The two limited exceptions, Storage many-object delete and folder list, must answer
exactly `200 []` for both targets (docs/supabase-local.md). A's rows and photo bytes are read
back unchanged. Then the photo storage rules (docs/photo-storage.md): one object per photo id,
metadata only after the object, bucket limits, and 5-minute signed URLs that B cannot redirect.
Last, two devices of A run the version checks of rpc/sync_write over HTTP: resends, stale edits
and deletes, and parallel requests (docs/sync-acceptance-scenarios.md).
Prints one line per check and exits 1 if any check failed.

SUPABASE_WORKDIR points at a stack started from another directory (`supabase start --workdir`).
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
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKDIR = pathlib.Path(os.environ.get("SUPABASE_WORKDIR") or ROOT)
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
PASSWORD = "local-only-pw-123"

status_env = subprocess.run([SUPABASE, "status", "-o", "env", "--workdir", str(WORKDIR)], cwd=ROOT,
                            capture_output=True, text=True, check=True).stdout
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
# A photo's object is <user_id>/<photo id>, the same key on every try (docs/photo-storage.md).
photo_path = f"{a_id}/{ids['growth_photos']}"
photo_bytes = b"\xff\xd8leafdam-test-photo"
# Headers the app uploads with: never overwrite, a short cache lifetime.
upload_headers = {"Content-Type": "image/jpeg", "x-upsert": "false", "cache-control": "max-age=60"}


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
    """The table upsert clients used before rpc/sync_write; now refused like every table path."""
    return call("POST", f"{REST}/{table}?on_conflict=user_id,id", token, body,
                {"Prefer": f"resolution=merge-duplicates,{prefer}"})


def sync(token, table, row_data, base=None, op="upsert", request_id=None):
    """One write through rpc/sync_write; returns (status, raw body)."""
    return call("POST", f"{REST}/rpc/sync_write", token,
                {"request_id": request_id or new_id(), "table_name": table, "op": op,
                 "base_version": base, "row_data": row_data})


def answer(response):
    status, text = response
    return json.loads(text) if status == 200 else {"status": f"HTTP {status}", "body": text[:200].decode(errors="replace")}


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


# A uploads one photo, creates one row in every table (the photo's metadata once its object is up),
# and changes its own rows the supported way.
status, text = call("POST", f"{STORAGE}/object/growth-photos/{photo_path}", a, raw=photo_bytes, headers=upload_headers)
check("AC-02 A uploads a photo into own folder", status == 200, f"HTTP {status} {text[:200]!r}", fatal=True)
for table in ids:
    got = answer(sync(a, table, row(table, ids[table], a_id)))
    check(f"AC-01 A creates a {table} row through rpc/sync_write",
          got.get("status") == "applied" and got.get("server_version") == 1, str(got)[:200], fatal=True)

got = answer(sync(a, "plants", row("plants", ids["plants"], a_id) | {"name": "몬스테라 델리시오사"}, base=1))
check("AC-01 A changes own plant on version 1, server_version 1 -> 2",
      got.get("status") == "applied" and got["row"]["server_version"] == 2, str(got)[:200])
got = answer(sync(a, "care_events", {"id": ids["care_events"], "user_id": a_id}, base=1, op="delete"))
check("AC-01 A deletes own care event: tombstone at version 2",
      got.get("status") == "applied" and got["server_version"] == 2 and got["row"]["deleted_at"] is not None,
      str(got)[:200])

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
    same_refusal(f"AC-05 B sends A's queued {table} change as a table upsert",
                 upsert(table, b, row(table, row_id, a_id) | {"deleted_at": stamp}),
                 upsert(table, b, row(table, ghost, a_id) | {"deleted_at": stamp}), 403)
    same_refusal(f"AC-05 B sends A's queued {table} change through rpc/sync_write",
                 sync(b, table, row(table, row_id, a_id), base=1), sync(b, table, row(table, ghost, a_id), base=1), 403)
    same_refusal(f"AC-05 B deletes A's {table} row through rpc/sync_write",
                 sync(b, table, {"id": row_id, "user_id": a_id}, base=1, op="delete"),
                 sync(b, table, {"id": ghost, "user_id": a_id}, base=1, op="delete"), 403)
    same_refusal(f"AC-07 signed-out read of A's {table} row", call("GET", q(row_id)), call("GET", q(ghost)), 401)
    same_refusal(f"AC-07 signed-out write of A's {table} row through rpc/sync_write",
                 sync(None, table, row(table, row_id, a_id), base=1), sync(None, table, row(table, ghost, a_id), base=1), 401)

same_refusal("A's own direct table read is refused the same way (reads go through the RPC)",
             call("GET", f"{REST}/plants?id=eq.{ids['plants']}", a), call("GET", f"{REST}/plants?id=eq.{ghost}", b), 403)
same_refusal("A's own direct table write is refused the same way (writes go through the RPC)",
             upsert("plants", a, row("plants", ids["plants"], a_id)), upsert("plants", b, row("plants", ghost, b_id)), 403)
same_refusal("AC-06 B creates a row owned by A", call("POST", f"{REST}/plants", b, row("plants", new_id(), a_id)),
             call("POST", f"{REST}/plants", b, row("plants", new_id(), a_id)), 403)
same_refusal("AC-06 B creates a row owned by A through rpc/sync_write", sync(b, "plants", row("plants", new_id(), a_id)),
             sync(b, "plants", row("plants", new_id(), a_id)), 403)
got_a, got_g = answer(sync(b, "plants", row("plants", ids["plants"], b_id))), answer(sync(b, "plants", row("plants", ghost, b_id)))
check("B may create own rows with an id A also has: applied at version 1 as for an unused id",
      (got_a.get("status"), got_a.get("server_version"), got_g.get("status"), got_g.get("server_version"))
      == ("applied", 1, "applied", 1), f"{got_a} / {got_g}"[:300])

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


# Photo storage (docs/photo-storage.md). The app uploads a photo once to <user_id>/<photo id>,
# records its metadata as uploaded only after that, and other devices download it through a
# signed URL that lasts 5 minutes. Storage answers refusals with HTTP 400 and puts the real status
# in the body's statusCode.
def storage_code(response):
    try:
        return json.loads(response[1]).get("statusCode")
    except ValueError:
        return None


def fetch(url):
    """A plain GET with no apikey and no session, as anyone holding the URL would send it."""
    try:
        with urllib.request.urlopen(urllib.request.Request(url)) as response:
            return response.status, dict(response.headers), response.read()
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), error.read()


def signed_url(token, path, seconds):
    status, text = call("POST", obj(path, "sign/"), token, {"expiresIn": seconds})
    return f"{STORAGE}{json.loads(text)['signedURL']}" if status == 200 else None


def version_of(table, row_id):
    """(rows with this id, their server_version, the row) as A reads them."""
    status, rows = read_own(a)
    found = [r for r in rows[table] if r["id"] == row_id] if status == 200 else []
    return (len(found), found[0]["server_version"] if found else None, found[0] if found else None)


photo_record, photo_id = new_id(), new_id()
own = f"{a_id}/{photo_id}"
sync(a, "growth_records", row("growth_records", photo_record, a_id))
meta = row("growth_photos", photo_id, a_id) | {"record_id": photo_record, "object_path": own}
early = sync(a, "growth_photos", meta)
check("PH-02 metadata cannot say uploaded before the object is up: 400 (23514), nothing written",
      early[0] == 400 and json.loads(early[1]).get("code") == "23514" and version_of("growth_photos", photo_id)[0] == 0,
      f"{early}"[:300])
status, text = call("POST", obj(own), a, raw=photo_bytes, headers=upload_headers)
check("PH-02 A uploads the photo to <user_id>/<photo id>", status == 200, f"HTTP {status} {text[:200]!r}", fatal=True)
again = call("POST", obj(own), a, raw=b"\xff\xd8second-try", headers=upload_headers)
status, got = call("GET", obj(own, "authenticated/"), a)
check("P-2 a second upload of the same photo id is refused as a duplicate (statusCode 409); the first bytes stay",
      again[0] == 400 and storage_code(again) == "409" and status == 200 and got == photo_bytes, f"{again} HTTP {status}")
recorded = answer(sync(a, "growth_photos", meta))
check("the metadata is recorded as uploaded once the object exists",
      (recorded.get("status"), (recorded.get("row") or {}).get("upload_state")) == ("applied", "uploaded"), str(recorded)[:200])
rival_id = new_id()
rival = f"{a_id}/{rival_id}"
call("POST", obj(rival), a, raw=photo_bytes, headers=upload_headers)
second = sync(a, "growth_photos", meta | {"id": rival_id, "object_path": rival})
check("a record keeps one live photo: another device's second photo is refused with 409 (23505)",
      second[0] == 409 and json.loads(second[1]).get("code") == "23505", f"{second}"[:300])
call("DELETE", obj(rival), a)

limit = 20 * 1024 * 1024
too_big = call("POST", obj(f"{a_id}/{new_id()}"), a, raw=b"\xff" * (limit + 1), headers=upload_headers)
check("PH-05a an object over 20 MiB is refused for good (statusCode 413)",
      too_big[0] == 400 and storage_code(too_big) == "413", f"{too_big}"[:200])
at_limit_path = f"{a_id}/{new_id()}"
at_limit = call("POST", obj(at_limit_path), a, raw=b"\xff" * limit, headers=upload_headers)
check("an object of exactly 20 MiB is accepted", at_limit[0] == 200, f"{at_limit}"[:200])
call("DELETE", obj(at_limit_path), a)
not_image = call("POST", obj(f"{a_id}/{new_id()}"), a, raw=b"text", headers=upload_headers | {"Content-Type": "text/plain"})
check("PH-05a a type that is not an image is refused for good (statusCode 415)",
      not_image[0] == 400 and storage_code(not_image) == "415", f"{not_image}"[:200])

url = signed_url(a, own, 300)
url_token = urllib.parse.parse_qs(urllib.parse.urlparse(url or "").query).get("token", ["."])[0]
payload = json.loads(base64.urlsafe_b64decode(url_token.split(".")[1] + "==")) if url_token.count(".") == 2 else {}
check("A's signed URL lasts 5 minutes (exp - iat = 300 s)", payload.get("exp", 0) - payload.get("iat", 0) == 300,
      str(sorted(payload)))
status, _, got = fetch(url)
check("the signed URL serves the photo to anyone holding it, without a session", status == 200 and got == photo_bytes,
      f"HTTP {status}")
with urllib.request.urlopen(urllib.request.Request(obj(own, "authenticated/"),
                                                   headers={"apikey": ANON_KEY, "Authorization": f"Bearer {a}"})) as r:
    cache = r.headers.get("cache-control")
check("the object keeps the short cache lifetime the app sets (cache-control max-age=60)", cache == "max-age=60", str(cache))
for who, token in (("AC-04 B", b), ("AC-07 signed-out", None)):
    same_refusal(f"{who} asks for a signed URL of A's uploaded photo",
                 call("POST", obj(own, "sign/"), token, {"expiresIn": 300}),
                 call("POST", obj(f"{a_id}/{new_id()}", "sign/"), token, {"expiresIn": 300}), 400)
b_path = f"{b_id}/{new_id()}"
call("POST", obj(b_path), b, raw=photo_bytes, headers=upload_headers)
b_url = signed_url(b, b_path, 300)
status, _, _ = fetch(b_url)
forged = fetch(b_url.replace(b_path, own)) if b_url else (None, None, b"")
check("AC-04 B's own signed URL cannot be pointed at A's photo",
      status == 200 and forged[0] == 400 and forged[2] != photo_bytes, f"own HTTP {status}, forged {forged[0]} {forged[2][:120]!r}")
short = signed_url(a, own, 1)
time.sleep(2.5)
expired = fetch(short)
check("the server refuses a signed URL once it expired (InvalidJWT)",
      expired[0] == 400 and json.loads(expired[2]).get("error") == "InvalidJWT", f"{expired[0]} {expired[2][:160]!r}")
status, text = call("DELETE", obj(own), a)
gone = fetch(url)
check("I-6 once the object is deleted, a signed URL issued before and not yet expired no longer serves it "
      "(local stack, no CDN)", status == 200 and gone[0] == 400 and storage_code((gone[0], gone[2])) == "404",
      f"delete HTTP {status}, then {gone[0]} {gone[2][:160]!r}")
tomb = answer(sync(a, "growth_photos", {"id": photo_id, "user_id": a_id}, base=1, op="delete"))
check("the metadata is tombstoned after its object is gone",
      tomb.get("status") == "applied" and tomb["row"]["deleted_at"] is not None, str(tomb)[:200])


# Version checks over HTTP (docs/sync-acceptance-scenarios.md). "Device A" and "device B" are two
# devices of account A; each sends the server_version it last saw as base_version.
plant, record, event = new_id(), new_id(), new_id()
r_create = new_id()
first = sync(a, "plants", row("plants", plant, a_id), request_id=r_create)
again = sync(a, "plants", row("plants", plant, a_id), request_id=r_create)
check("SYNC-03a a create resent with the same request_id gets byte-for-byte the first answer",
      answer(first).get("status") == "applied" and again == first, f"{first} / {again}"[:300])
check("SYNC-03a the resend made no second row and no new version", version_of("plants", plant)[:2] == (1, 1),
      str(version_of("plants", plant)[:2]))

sync(a, "growth_records", row("growth_records", record, a_id) | {"plant_id": plant, "memo": "흙 마름"})
r_device_a, r_device_b = new_id(), new_id()
a_edit = sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "물 500ml"}, base=1, request_id=r_device_a)
b_first = sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "물 300ml"}, base=1, request_id=r_device_b)
b_edit = answer(b_first)
check("SYNC-06 device A's edit on version 1 applies: version 2",
      (answer(a_edit).get("status"), answer(a_edit).get("server_version")) == ("applied", 2), str(a_edit)[:200])
check("SYNC-06 device B's edit on version 1 answers 200 conflict with the current value and version 2",
      (b_edit.get("status"), b_edit.get("server_version"), (b_edit.get("row") or {}).get("memo"))
      == ("conflict", 2, "물 500ml"), str(b_edit)[:300])
count, version, current = version_of("growth_records", record)
check("SYNC-06 the server keeps device A's value", (count, version, current["memo"]) == (1, 2, "물 500ml"),
      str(current)[:200])
b_keep = answer(sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "물 300ml"}, base=2))
check("SYNC-06 5b device B keeps its value by writing on version 2: version 3",
      (b_keep.get("status"), b_keep.get("server_version")) == ("applied", 3), str(b_keep)[:200])
a_resend = sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "물 500ml"}, base=1, request_id=r_device_a)
count, version, current = version_of("growth_records", record)
check("SYNC-04 device A's resent edit gets its first answer, not a conflict, and writes nothing",
      a_resend == a_edit and (count, version, current["memo"]) == (1, 3, "물 300ml"), f"{a_resend} {current}"[:300])
b_resend = sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "물 300ml"}, base=1, request_id=r_device_b)
count, version, current = version_of("growth_records", record)
check("device B's conflicted edit resent after the row moved to version 3 gets its first answer "
      "(conflict at version 2) and writes nothing",
      b_resend == b_first and (count, version, current["memo"]) == (1, 3, "물 300ml"),
      f"{b_first} / {b_resend}"[:300])

sync(a, "care_events", row("care_events", event, a_id) | {"plant_id": plant})
sync(a, "care_events", {"id": event, "user_id": a_id, "occurred_at": "2026-12-20T08:30:00+09:00"}, base=1)
r_stale_delete = new_id()
stale_delete = sync(a, "care_events", {"id": event, "user_id": a_id}, base=1, op="delete", request_id=r_stale_delete)
a_delete = answer(stale_delete)
check("SYNC-08 device A's delete on version 1 after device B's edit is a conflict showing the live row",
      (a_delete.get("status"), a_delete.get("server_version"), (a_delete.get("row") or {}).get("deleted_at"))
      == ("conflict", 2, None), str(a_delete)[:300])
check("SYNC-08 device B's edit is still on the server", version_of("care_events", event)[2]["deleted_at"] is None)
a_delete = answer(sync(a, "care_events", {"id": event, "user_id": a_id}, base=2, op="delete"))
check("SYNC-08 5a device A deletes anyway on version 2: tombstone at version 3",
      (a_delete.get("status"), a_delete.get("server_version")) == ("applied", 3)
      and a_delete["row"]["deleted_at"] is not None, str(a_delete)[:300])
resent = sync(a, "care_events", {"id": event, "user_id": a_id}, base=1, op="delete", request_id=r_stale_delete)
check("SYNC-08 the held-back delete resent after the tombstone gets its first conflict (live row, version 2)",
      resent == stale_delete and version_of("care_events", event)[1] == 3, f"{stale_delete} / {resent}"[:300])

sync(a, "growth_records", {"id": record, "user_id": a_id}, base=3, op="delete")
stale = answer(sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "늦은 수정"}, base=3))
check("SYNC-07 a stale edit of a tombstoned record is a conflict showing the tombstone",
      (stale.get("status"), stale.get("server_version")) == ("conflict", 4)
      and stale["row"]["deleted_at"] is not None and stale["row"]["memo"] == "물 300ml", str(stale)[:300])
restored = answer(sync(a, "growth_records", {"id": record, "user_id": a_id, "memo": "늦은 수정"}, base=4))
check("SYNC-07 5b writing on the tombstone's version restores the record with the same id",
      (restored.get("status"), restored.get("server_version"), restored["row"]["deleted_at"]) == ("applied", 5, None)
      and version_of("growth_records", record)[0] == 1, str(restored)[:300])


def race(requests):
    """Send the requests at the same moment, one thread each; returns the responses in order."""
    results, gate = [None] * len(requests), threading.Barrier(len(requests))

    def run(i):
        gate.wait()
        results[i] = sync(a, **requests[i])
    threads = [threading.Thread(target=run, args=(i,)) for i in range(len(requests))]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    return results


same_request = {"table": "plants", "row_data": {"id": plant, "user_id": a_id, "name": "동시 재전송"}, "base": 1,
                "request_id": new_id()}
got = race([same_request] * 8)
check("the same request sent 8 times at once is applied once: identical answers, one version raise",
      answer(got[0]).get("status") == "applied" and all(g == got[0] for g in got)
      and version_of("plants", plant)[:2] == (1, 2), f"{[answer(g).get('status') for g in got]} {version_of('plants', plant)[:2]}")
got = race([{"table": "plants", "row_data": {"id": plant, "user_id": a_id, "name": f"기기 {i}"}, "base": 2}
            for i in range(8)])
statuses = sorted(answer(g).get("status") for g in got)
check("8 different edits on the same version at once: exactly one applies, 7 are conflicts",
      statuses == ["applied"] + ["conflict"] * 7 and version_of("plants", plant)[:2] == (1, 3),
      f"{statuses} {version_of('plants', plant)[:2]}")
twin = new_id()
creates = [{"table": "plants", "row_data": {"id": twin, "user_id": a_id, "name": f"기기 {i}"}, "request_id": new_id()}
           for i in range(8)]
got = race(creates)
statuses = sorted(answer(g).get("status") for g in got)
check("8 creates of the same id at once: exactly one applies, 7 are conflicts, one row",
      statuses == ["applied"] + ["conflict"] * 7 and version_of("plants", twin)[:2] == (1, 1),
      f"{statuses} {version_of('plants', twin)[:2]}")
sync(a, "plants", {"id": twin, "user_id": a_id, "name": "나중 수정"}, base=1)
again = [sync(a, **c) for c in creates]
check("the 8 racing creates resent after the row moved to version 2 get their first answers, conflicts included",
      again == got and version_of("plants", twin)[:2] == (1, 2),
      f"{[answer(g).get('server_version') for g in again]} {version_of('plants', twin)[:2]}")
bad = sync(a, "plants", {"id": plant, "user_id": a_id, "nickname": "몬"}, base=3)
orphan = sync(a, "care_events", row("care_events", new_id(), a_id) | {"plant_id": new_id()})
check("a malformed write is 400 (22023) and a constraint violation 409 (23503); neither writes",
      (bad[0], json.loads(bad[1])["code"], orphan[0], json.loads(orphan[1])["code"]) == (400, "22023", 409, "23503")
      and version_of("plants", plant)[:2] == (1, 3), f"{bad} {orphan}"[:300])


# HTTP requests rarely overlap closely enough to prove that a resend waits for the original. Two
# database sessions make it certain: the first keeps its sync_write open for 3 seconds, the
# second sends the same request meanwhile. It must wait and get the first answer; judged on its
# own after the first commits it would be a conflict. Uses `docker`, which `supabase start` needs.
def psql_session(script):
    project = re.search(r'^project_id\s*=\s*"([^"]+)"', (WORKDIR / "supabase/config.toml").read_text(), re.M).group(1)
    stdin = tempfile.TemporaryFile("w+")
    stdin.write(script)
    stdin.seek(0)
    return subprocess.Popen(["docker", "exec", "-i", f"supabase_db_{project}", "psql", "-U", "postgres", "-d", "postgres",
                             "-X", "-A", "-t", "-q", "-v", "ON_ERROR_STOP=1"],
                            stdin=stdin, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


payload = a.split(".")[1]
# The claims of A's real token, with its session: an ended session is refused (*_withdrawal.sql).
a_session = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["session_id"]
claims = json.dumps({"sub": a_id, "role": "authenticated", "session_id": a_session})
write = (f"begin;\nset local role authenticated;\nset local \"request.jwt.claims\" = '{claims}';\n"
         f"select public.sync_write('{new_id()}', 'plants', 'upsert', 3, "
         f"'{json.dumps({'id': plant, 'user_id': a_id, 'name': '열린 요청'}, ensure_ascii=False)}'::jsonb);\n")
first = psql_session(write + "do $$ begin perform pg_sleep(3); end $$;\ncommit;\n")
time.sleep(1)
started = time.monotonic()
second = psql_session(write + "commit;\n")
out2, err2 = second.communicate(timeout=60)
waited = time.monotonic() - started
out1, err1 = first.communicate(timeout=60)
check("a resend arriving while the original is still open waits for it and gets its answer",
      first.returncode == second.returncode == 0 and waited > 1 and out1.strip() == out2.strip()
      and json.loads(out1)["status"] == "applied" and version_of("plants", plant)[:2] == (1, 4),
      f"waited {waited:.1f}s; {out1.strip()[:120]} / {out2.strip()[:120]} {err1[:100]} {err2[:100]}")

if failures:
    print(f"{failures} of {checks} checks FAILED")
    sys.exit(1)
print(f"ALL PASS ({checks} checks)")
