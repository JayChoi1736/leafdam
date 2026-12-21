#!/usr/bin/env python3
"""Immediate account deletion over the real HTTP APIs of the local Supabase stack (TW-1..TW-4).

Run from anywhere after `supabase start` (Docker). Uses the Python standard library and the
`docker` command (SQL checks, a fault in photo deletion). See docs/withdrawal.md.

Account A is signed in on two devices, X and Y, and has a plant, schedule, watering event, growth
record and an uploaded photo; account B is the bystander. X deletes A through the delete-account
Edge Function:

* Without a recent sign-in the function refuses and nothing changes.
* With photo deletion failing (a trigger on storage.objects), X's deletion is accepted as
  withdrawn but not finished. Right after it, Y's old access token is refused on every path
  (TW-1: records, writes, table paths, photo read, upload, delete and new signed URLs, Auth),
  Y's refresh token and a new password sign-in fail (TW-2), and Y's unsent create does not reach
  the server (TW-3). Photos come first (TW-4): the photo object, records and auth user are all still
  there. Once the fault is gone, the retry with the service key deletes the photo, then the records,
  then the auth user. B is untouched.
* Without a fault (account C) the deletion finishes in the same call.
* Signing up again with A's address gives a new account that sees nothing (AC-11).

Prints one line per check and exits 1 if any check failed. SUPABASE_WORKDIR points at a stack
started from another directory. Test accounts are left behind; `supabase db reset` clears them.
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
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKDIR = pathlib.Path(os.environ.get("SUPABASE_WORKDIR") or ROOT)
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
PASSWORD = "local-only-pw-123"

status_env = subprocess.run([SUPABASE, "status", "-o", "env", "--workdir", str(WORKDIR)], cwd=ROOT,
                            capture_output=True, text=True, check=True).stdout
env = {k: v.strip().strip('"') for k, v in (line.split("=", 1) for line in status_env.splitlines() if "=" in line)}
API, ANON_KEY, SERVICE_KEY, MAILPIT = env["API_URL"], env["ANON_KEY"], env["SERVICE_ROLE_KEY"], env["MAILPIT_URL"]
REST, STORAGE, DELETE_ACCOUNT = f"{API}/rest/v1", f"{API}/storage/v1", f"{API}/functions/v1/delete-account"
PROJECT = re.search(r'^project_id = "([^"]+)"', (WORKDIR / "supabase" / "config.toml").read_text(), re.M).group(1)
checks = failures = 0


def call(method, url, token=None, body=None, headers=None, raw=None, key=ANON_KEY):
    h = {"apikey": key}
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


def sql(statement, user="postgres"):
    out = subprocess.run(["docker", "exec", "-i", f"supabase_db_{PROJECT}", "psql", "-U", user, "-d", "postgres",
                          "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-c", statement],
                         capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(f"psql failed: {out.stderr.strip()[:300]}")
    return out.stdout.strip()


def check(name, ok, detail="", fatal=False):
    """Record one check. A failed fatal check (setup) stops the run; others are counted."""
    global checks, failures
    checks += 1
    failures += not ok
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
    if fatal and not ok:
        sys.exit(1)


def message(text):
    try:
        return json.loads(text).get("message")
    except (ValueError, AttributeError):
        return None


def storage_status(response):
    """Storage answers most refusals with HTTP 400 and the real status in the body's statusCode."""
    status, text = response
    if status != 400:
        return status
    try:
        return int(json.loads(text).get("statusCode", 400))
    except (ValueError, TypeError):
        return 400


def session_id(access_token):
    payload = access_token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["session_id"]


def confirm(email):
    link = None
    for _ in range(40):
        with urllib.request.urlopen(f"{MAILPIT}/api/v1/search?query=to:{email}") as r:
            messages = json.loads(r.read())["messages"]
        if messages:
            with urllib.request.urlopen(f"{MAILPIT}/api/v1/message/{messages[0]['ID']}") as r:
                link = re.search(r"https?://\S+/auth/v1/verify\?\S+", json.loads(r.read())["Text"]).group(0)
            break
        time.sleep(0.25)
    check(f"{email}: confirmation mail arrives in the local Mailpit inbox", link is not None, fatal=True)
    no_redirect = type("NoRedirect", (urllib.request.HTTPRedirectHandler,), {"redirect_request": lambda *a, **k: None})
    try:
        urllib.request.build_opener(no_redirect).open(link)
    except urllib.error.HTTPError:
        pass


def sign_in(email):
    """A new session, as one more device signing in. Returns the token answer, or None when refused."""
    status, text = call("POST", f"{API}/auth/v1/token?grant_type=password", body={"email": email, "password": PASSWORD})
    return json.loads(text) if status == 200 else None


def sign_up(who):
    email = f"{who}-{uuid.uuid4().hex[:8]}@leafdam.test"
    call("POST", f"{API}/auth/v1/signup", body={"email": email, "password": PASSWORD})
    confirm(email)
    token = sign_in(email)
    check(f"{who}: signs in after confirming", token is not None, fatal=True)
    return email, token["user"]["id"], token


def new_id():
    return str(uuid.uuid4())


def sync(token, table, row_data, base=None, op="upsert"):
    return call("POST", f"{REST}/rpc/sync_write", token,
                {"request_id": new_id(), "table_name": table, "op": op, "base_version": base, "row_data": row_data})


def read_own(token):
    status, text = call("POST", f"{REST}/rpc/read_own_rows", token, {})
    return status, (json.loads(text) if status == 200 else text)


def withdrawn(sid):
    """rpc/session_withdrawn, asked without a session as a device whose session ended would."""
    status, text = call("POST", f"{REST}/rpc/session_withdrawn", body={"session_id": sid})
    return json.loads(text) if status == 200 else f"HTTP {status} {text[:120]!r}"


def counts(user_id):
    """Rows and objects the server keeps for user_id, read with SQL."""
    return {
        "rows": int(sql("select (select count(*) from public.plants where user_id = '{0}') "
                        "+ (select count(*) from public.watering_schedules where user_id = '{0}') "
                        "+ (select count(*) from public.care_events where user_id = '{0}') "
                        "+ (select count(*) from public.growth_records where user_id = '{0}') "
                        "+ (select count(*) from public.growth_photos where user_id = '{0}') "
                        "+ (select count(*) from private.sync_requests where user_id = '{0}')".format(user_id))),
        "objects": int(sql(f"select count(*) from storage.objects where name like '{user_id}/%'")),
        "user": int(sql(f"select count(*) from auth.users where id = '{user_id}'")),
        "sessions": int(sql(f"select count(*) from auth.sessions where user_id = '{user_id}'")),
        "pending": int(sql(f"select count(*) from private.withdrawals where user_id = '{user_id}'")),
    }


stamp = "2026-12-21T09:00:00+09:00"
photo_bytes = b"\xff\xd8leafdam-withdrawal-photo"
upload_headers = {"Content-Type": "image/jpeg", "x-upsert": "false", "cache-control": "max-age=60"}


def records(user_id, token):
    """A plant with a schedule, a watering event and a growth record with an uploaded photo."""
    ids = {t: new_id() for t in ("plants", "watering_schedules", "care_events", "growth_records", "growth_photos")}
    path = f"{user_id}/{ids['growth_photos']}"
    status, text = call("POST", f"{STORAGE}/object/growth-photos/{path}", token, raw=photo_bytes, headers=upload_headers)
    check(f"{user_id[:8]}: uploads a photo", status == 200, f"HTTP {status} {text[:200]!r}", fatal=True)
    plant = {"plant_id": ids["plants"]}
    rows = {
        "plants": {"name": "몬스테라"},
        "watering_schedules": plant | {"interval_days": 7, "next_due_on": "2026-12-28"},
        "care_events": plant | {"request_id": new_id(), "kind": "completed", "occurred_at": stamp,
                                "recorded_on": "2026-12-21", "recorded_zone_id": "Asia/Seoul"},
        "growth_records": plant | {"record_date": "2026-12-21", "memo": "새 잎", "client_created_at": stamp},
        "growth_photos": {"record_id": ids["growth_records"], "mime_type": "image/jpeg", "byte_size": len(photo_bytes),
                          "client_added_at": stamp, "upload_state": "uploaded", "object_path": path},
    }
    for table, data in rows.items():
        status, text = sync(token, table, {"id": ids[table], "user_id": user_id} | data)
        check(f"{user_id[:8]}: creates a {table} row", status == 200 and json.loads(text)["status"] == "applied",
              f"HTTP {status} {text[:200]!r}", fatal=True)
    return path


def delete_account(token):
    status, text = call("POST", DELETE_ACCOUNT, token, {})
    return status, (json.loads(text) if text else {})


# ------------------------------------------------------------------------------------------------
# A on two devices, B beside them.
a_email, a_id, x = sign_up("a")
y = sign_in(a_email)
check("A: device Y signs in with its own session", y is not None and session_id(y["access_token"]) != session_id(x["access_token"]), fatal=True)
b_email, b_id, b = sign_up("b")
a_photo = records(a_id, y["access_token"])
b_photo = records(b_id, b["access_token"])
before = counts(a_id)
check("A has 5 rows, 1 photo object and its device sessions on the server",
      before["rows"] >= 5 and before["objects"] == 1 and before["sessions"] >= 2, str(before), fatal=True)
status, text = call("POST", f"{STORAGE}/object/sign/growth-photos/{a_photo}", y["access_token"], {"expiresIn": 300})
check("A: Y gets a 5-minute signed URL before the deletion", status == 200, f"HTTP {status}", fatal=True)
early_url = STORAGE + json.loads(text)["signedURL"]

# Re-authentication: X's session is older than 5 minutes.
sql(f"update auth.sessions set created_at = now() - interval '10 minutes' where id = '{session_id(x['access_token'])}'")
status, got = delete_account(x["access_token"])
check("reauth: a session signed in more than 5 minutes ago cannot delete the account (403 reauthentication_required)",
      status == 403 and got.get("message") == "reauthentication_required", f"HTTP {status} {got}")
check("reauth: nothing changed", counts(a_id) == before, str(counts(a_id)))
status, _ = read_own(y["access_token"])
check("reauth: Y still reads its records", status == 200, f"HTTP {status}")

# TW-4 under a fault: Storage cannot delete A's photo. The function must stop before the records.
sql(f"""create function public.e2e_fail_photo_delete() returns trigger language plpgsql as $$
        begin raise exception 'e2e: photo delete fails'; end $$;
        create trigger e2e_fail_photo_delete before delete on storage.objects for each row
        when (starts_with(old.name, '{a_id}/')) execute function public.e2e_fail_photo_delete();""", user="supabase_admin")
x = sign_in(a_email)
check("A: X signs in again to confirm (re-authentication)", x is not None, fatal=True)
status, got = delete_account(x["access_token"])
check("TW-4 fault: the deletion is accepted (202 withdrawn) while photo deletion fails", status == 202 and got == {"status": "withdrawn"},
      f"HTTP {status} {got}")
y_token, y_sid = y["access_token"], session_id(y["access_token"])

# TW-1: Y's old access token, still within its exp, is refused on every path from the first request.
status, got = read_own(y_token)
check("TW-1 Y read_own_rows: 401 account_deleted", status == 401 and message(got) == "account_deleted", f"HTTP {status} {got!r:.200}")
plant_id = new_id()
status, text = sync(y_token, "plants", {"id": plant_id, "user_id": a_id, "name": "보내지 못한 식물"})
check("TW-3 Y's unsent create: 401 account_deleted", status == 401 and message(text) == "account_deleted", f"HTTP {status} {text[:200]!r}")
check("TW-3 the create did not reach the server", sql(f"select count(*) from public.plants where id = '{plant_id}'") == "0")
status, text = call("GET", f"{REST}/plants?select=id", y_token)
check("TW-1 Y table path: 401 account_deleted", status == 401 and message(text) == "account_deleted", f"HTTP {status} {text[:200]!r}")
status, text = call("POST", f"{REST}/rpc/begin_withdrawal", y_token, {})
check("TW-1 Y cannot start another deletion: 401", status == 401, f"HTTP {status} {text[:200]!r}")
check("TW-1 Y photo read: refused (404)", storage_status(call("GET", f"{STORAGE}/object/authenticated/growth-photos/{a_photo}", y_token)) == 404)
check("TW-1 Y signed URL request: refused (404)",
      storage_status(call("POST", f"{STORAGE}/object/sign/growth-photos/{a_photo}", y_token, {"expiresIn": 300})) == 404)
status = storage_status(call("POST", f"{STORAGE}/object/growth-photos/{a_id}/{new_id()}", y_token, raw=photo_bytes, headers=upload_headers))
check("TW-1 Y photo upload: refused (403)", status == 403, f"status {status}")
status = storage_status(call("DELETE", f"{STORAGE}/object/growth-photos/{a_photo}", y_token))
check("TW-1 Y photo delete: refused (403)", status == 403, f"status {status}")
status, text = call("GET", f"{API}/auth/v1/user", y_token)
check("TW-1 Y Auth /user: refused", status in (401, 403), f"HTTP {status} {text[:200]!r}")

# TW-2: no new tokens for A.
status, text = call("POST", f"{API}/auth/v1/token?grant_type=refresh_token", body={"refresh_token": y["refresh_token"]})
check("TW-2 Y refresh: refused", status in (400, 401, 403), f"HTTP {status} {text[:200]!r}")
check("TW-2 a new password sign-in of A: refused", sign_in(a_email) is None)
check("TW-2 session_withdrawn(Y's session) without a session: true", withdrawn(y_sid) is True, str(withdrawn(y_sid)))
check("session_withdrawn(unknown id): false", withdrawn(new_id()) is False, str(withdrawn(new_id())))
check("session_withdrawn(B's live session): false", withdrawn(session_id(b["access_token"])) is False)

# TW-4: photos first, so nothing else is deleted while the photo is left.
held = counts(a_id)
check("TW-4 fault: the photo object, the records and the auth user are all still there",
      held["objects"] == 1 and held["rows"] == before["rows"] and held["user"] == 1, str(held))
check("TW-4 fault: no session of A is left and the withdrawal waits", held["sessions"] == 0 and held["pending"] == 1, str(held))
status, _ = call("GET", early_url)
print(f"INFO a signed URL issued before the deletion, while the object is left: HTTP {status} (AB-12 undecided, not judged)")

# The fault passes; the service retry finishes: photo, records, auth user.
sql("drop trigger e2e_fail_photo_delete on storage.objects; drop function public.e2e_fail_photo_delete();", user="supabase_admin")
status, got = call("POST", DELETE_ACCOUNT, SERVICE_KEY, {}, key=SERVICE_KEY)
got = json.loads(got) if status == 200 else got
check("retry with the service key finishes the waiting deletion", status == 200 and got == {"finished": 1, "pending": 0}, f"HTTP {status} {got}")
done = counts(a_id)
check("TW-4 after: no photo object, record, request record, session or auth user of A is left",
      done == {"rows": 0, "objects": 0, "user": 0, "sessions": 0, "pending": 0}, str(done))
check("TW-4 after: the photo bytes are gone from Storage (service key gets 404)",
      storage_status(call("GET", f"{STORAGE}/object/growth-photos/{a_photo}", SERVICE_KEY, key=SERVICE_KEY)) == 404)
check("after: the signed URL issued before no longer opens the photo", call("GET", early_url)[0] != 200)
status, text = sync(y_token, "plants", {"id": plant_id, "user_id": a_id, "name": "보내지 못한 식물"})
check("TW-3 Y sends its create again after the account is gone: refused (401)", status == 401, f"HTTP {status} {text[:200]!r}")
check("TW-3 no row of A on the server", counts(a_id)["rows"] == 0)
check("TW-2 session_withdrawn(Y's session) stays true after the user is gone", withdrawn(y_sid) is True)
status, got = read_own(b["access_token"])
check("B is untouched: its rows", status == 200 and len(got["plants"]) == 1 and len(got["growth_photos"]) == 1, f"HTTP {status}")
status, text = call("GET", f"{STORAGE}/object/authenticated/growth-photos/{b_photo}", b["access_token"])
check("B is untouched: its photo", status == 200 and text == photo_bytes, f"HTTP {status}")

# Without a fault the deletion finishes in the same call.
c_email, c_id, c1 = sign_up("c")
records(c_id, c1["access_token"])
c2 = sign_in(c_email)
status, got = delete_account(c2["access_token"])
check("C: deletion with photos finishes at once (200 deleted)", status == 200 and got == {"status": "deleted"}, f"HTTP {status} {got}")
status, got = read_own(c1["access_token"])
check("C: the other session's next request is refused (401 account_deleted)", status == 401 and message(got) == "account_deleted",
      f"HTTP {status} {got!r:.200}")
check("C: nothing of C is left", counts(c_id) == {"rows": 0, "objects": 0, "user": 0, "sessions": 0, "pending": 0}, str(counts(c_id)))
status, got = delete_account(c1["access_token"])
check("C: deleting again with an ended session is refused (401)", status == 401, f"HTTP {status} {got}")

# AC-11: the same address signs up as a new account and sees nothing of A.
call("POST", f"{API}/auth/v1/signup", body={"email": a_email, "password": PASSWORD})
confirm(a_email)
again = sign_in(a_email)
check("AC-11 A's address signs up again as a new user id", again is not None and again["user"]["id"] != a_id)
status, got = read_own(again["access_token"])
check("AC-11 the new account sees no record", status == 200 and all(v == [] for v in got.values()), f"HTTP {status} {got!r:.200}")

print(f"{checks - failures}/{checks} checks passed")
print("ALL PASS" if failures == 0 else f"{failures} FAILED")
sys.exit(1 if failures else 0)
