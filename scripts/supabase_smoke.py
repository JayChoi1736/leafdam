#!/usr/bin/env python3
"""Smoke test of a Leafdam server over its real HTTP APIs, hosted or local (docs/supabase-hosted.md).

Two throwaway accounts made through the Auth admin API with the address already confirmed, so no
mail is sent. Account A signs in on two devices and syncs a plant, a growth record and a photo;
account B cannot read any of it; a signed photo URL opens and then expires; A deletes its account,
the other device is refused on its next request, and A's rows, photo object and auth user are gone.
Both accounts and their objects are removed at the end, also after a failure. With --expect-empty
every account table, the bucket and the user list must then be empty (a server without real users).

A check that something is refused, gone or empty passes only on the answer that proves it
(Checks.absent): the refusal the server gives for that reason, with its status and error code read
as the API that answers words them (Api), or an empty list or count. A server error, no answer in
time or any other answer fails the check as "not verified", apart from access that was allowed and
data that is left.

Rows are counted as read-only SQL, not through the Data API: on a hosted project the service
role may have no SELECT on the tables.

--local tests the local stack with its URL and keys (`supabase status`; SUPABASE_WORKDIR names a
stack configured in another directory); --legacy-keys uses its anon and service_role keys. The
hosted project is tested by `scripts/supabase_hosted.py smoke`. Never prints a key, password or
token. One line per check; exit 1 when a check failed. Python standard library only.
"""
import argparse
import base64
import http.client
import json
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import sys
import time
import typing
import urllib.error
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
BUCKET = "growth-photos"
STAMP = "2026-12-21T09:00:00+09:00"
RECORD_TABLES = ("plants", "growth_records", "growth_photos")


class Checks:
    def __init__(self, emit=print):
        self.total = self.failed = 0
        self.emit = emit

    def check(self, name, ok, detail=""):
        """Records one check and returns ok. The detail (never a credential) shows on failure."""
        self.total += 1
        self.failed += not ok
        self.emit(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
        return bool(ok)

    def need(self, name, ok, detail=""):
        if not self.check(name, ok, detail):
            raise SystemExit(1)

    def absent(self, name, find):
        """Records a check that something is refused, gone or empty. find() returns None when the
        server's answer proves that, else what it found. Whatever it raises (another error, no
        answer, an answer it cannot read) proves neither: the check then fails as "not verified"."""
        try:
            found = find()
        except Exception as error:
            return self.check(name, False, f"not verified: {error if isinstance(error, RuntimeError) else repr(error)}")
        return self.check(name, found is None, found)

    def finish(self):
        self.emit(f"{self.total - self.failed}/{self.total} checks passed")
        self.emit("ALL PASS" if self.failed == 0 else f"{self.failed} FAILED")
        return 1 if self.failed else 0


def new_id():
    return str(uuid.uuid4())


def session_id(access_token):
    payload = access_token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["session_id"]


def storage_status(response):
    """The status of a Storage answer. Storage answers most refusals with HTTP 400 and the real
    status in the body's statusCode. None when that field is no status or the HTTP status is
    another one."""
    status, text = response
    stated = error_field(text, "statusCode")
    if stated is None:
        return status
    if not re.fullmatch("[0-9]{3}", str(stated)):
        return None
    return int(stated) if status in (400, int(stated)) else None


def error_field(text, *names):
    """The first of these fields that a JSON error body has, else None."""
    try:
        body = json.loads(text)
        return next((body[name] for name in names if name in body), None)
    except (ValueError, TypeError):
        return None


def message(text):
    return error_field(text, "message", "msg")


class Api(typing.NamedTuple):
    """How one of the server's APIs words an error: the body fields with its error code and its
    message. status_in_body: the status of its answers is storage_status, not the HTTP status."""
    code: str
    message: str
    status_in_body: bool = False


DATA_API = Api("code", "message")
AUTH = Api("error_code", "msg")
STORAGE = Api("code", "message", status_in_body=True)


class Refusal(typing.NamedTuple):
    """The answer that proves a refusal: the API that gives it, its status, its error code and,
    where the code has other causes too, its message."""
    api: Api
    statuses: tuple
    code: str
    message: str | None = None


# As local Supabase answers (docs/supabase-hosted.md). Supabase's list of Storage error codes gives
# InvalidJWT the status 401, the local stack 400.
NO_TABLE_ACCESS = Refusal(DATA_API, (403,), "42501")
ACCOUNT_DELETED = Refusal(DATA_API, (401,), "PT401", "account_deleted")
NO_SUCH_OBJECT = Refusal(STORAGE, (404,), "NoSuchKey")
NO_PUBLIC_BUCKET = Refusal(STORAGE, (404,), "NoSuchBucket")
URL_EXPIRED = Refusal(STORAGE, (400, 401), "InvalidJWT", '"exp" claim timestamp check failed')
WRONG_CREDENTIALS = Refusal(AUTH, (400,), "invalid_credentials")
NO_SUCH_USER = Refusal(AUTH, (404,), "user_not_found")


def refused(response, refusal):
    """None when the response is this refusal, read as its API words it, else the success it is.
    Raises RuntimeError for any other answer, which proves neither."""
    status, text = response
    if 200 <= status < 300:
        return f"allowed: HTTP {status}"
    api = refusal.api
    if ((storage_status(response) if api.status_in_body else status) in refusal.statuses
            and error_field(text, api.code) == refusal.code
            and refusal.message in (None, error_field(text, api.message))):
        return None
    said = {name: value for name in ("statusCode", "error_code", "code", "message", "msg")
            if (value := error_field(text, name)) is not None}
    wanted = f"{' or '.join(map(str, refusal.statuses))} {refusal.code} {refusal.message or ''}".rstrip()
    raise RuntimeError(f"HTTP {status} {said!r:.200} instead of {wanted}")


def read_answer(response, what, valid):
    """The JSON of a 200 answer for which valid(JSON) holds. Raises RuntimeError for any other answer."""
    status, text = response
    try:
        if status == 200 and valid(answer := json.loads(text)):
            return answer
    except ValueError:
        pass
    raise RuntimeError(f"{what} could not be read: HTTP {status} {message(text)!r:.120}")


class Server:
    def __init__(self, api, client_key, service_key, read_sql):
        """read_sql(statement) returns the output of a read-only SQL statement run on the server's
        database, or raises RuntimeError."""
        self.api, self.client_key, self.service_key = api.rstrip("/"), client_key, service_key
        self.rest, self.storage = f"{self.api}/rest/v1", f"{self.api}/storage/v1"
        self.read_sql = read_sql
        self.timeout = 60
        self.password = secrets.token_urlsafe(18)
        self.created_user_ids = []

    def call(self, method, url, token=None, body=None, headers=None, raw=None, service=False):
        key = self.service_key if service else self.client_key
        h = {"apikey": key}
        if service or token:
            h["Authorization"] = f"Bearer {key if service else token}"
        data = raw
        if body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        h.update(headers or {})
        request = urllib.request.Request(url, data=data, method=method, headers=h)
        try:
            try:
                response = urllib.request.urlopen(request, timeout=self.timeout)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                return response.status, response.read()
        except (OSError, http.client.HTTPException) as error:
            raise RuntimeError(f"no answer from the server: {getattr(error, 'reason', error)}") from None

    def create_account(self, who, user_id=None):
        """A confirmed account through the admin API (no mail), with the given id if any.
        Returns (email, user id)."""
        email = f"smoke-{who}-{uuid.uuid4().hex[:10]}@leafdam.test"
        status, text = self.call("POST", f"{self.api}/auth/v1/admin/users", service=True,
                                 body={"email": email, "password": self.password, "email_confirm": True}
                                 | ({"id": user_id} if user_id else {}))
        if status != 200:
            raise RuntimeError(f"admin create user: HTTP {status} {message(text)}")
        user_id = json.loads(text)["id"]
        self.created_user_ids.append(user_id)
        return email, user_id

    def request_session(self, email):
        return self.call("POST", f"{self.api}/auth/v1/token?grant_type=password", body={"email": email, "password": self.password})

    def sign_in(self, email):
        """A new session, as one more device signing in. None when the server knows no such address
        and password."""
        response = self.request_session(email)
        if refused(response, WRONG_CREDENTIALS) is None:
            return None
        return read_answer(response, "the session", lambda answer: isinstance(answer, dict) and "access_token" in answer)

    def sync(self, token, table, row_data, base=None, op="upsert"):
        return self.call("POST", f"{self.rest}/rpc/sync_write", token,
                         {"request_id": new_id(), "table_name": table, "op": op, "base_version": base, "row_data": row_data})

    def request_own_rows(self, token):
        return self.call("POST", f"{self.rest}/rpc/read_own_rows", token, {})

    def read_own(self, token):
        status, text = self.request_own_rows(token)
        return status, (json.loads(text) if status == 200 else text)

    def add_records(self, user_id, token, photo, mime="image/jpeg", same_id=None):
        """A plant with a growth record and an uploaded photo, all three with the id same_id if
        given. Returns the photo's object path, or raises."""
        ids = {table: same_id or new_id() for table in RECORD_TABLES}
        path = f"{user_id}/{ids['growth_photos']}"
        status, text = self.call("POST", f"{self.storage}/object/{BUCKET}/{path}", token, raw=photo,
                                 headers={"Content-Type": mime, "x-upsert": "false", "cache-control": "max-age=60"})
        if status != 200:
            raise RuntimeError(f"photo upload: HTTP {status} {message(text)}")
        rows = {
            "plants": {"name": "몬스테라"},
            "growth_records": {"plant_id": ids["plants"], "record_date": "2026-12-21", "memo": "새 잎", "client_created_at": STAMP},
            "growth_photos": {"record_id": ids["growth_records"], "mime_type": mime, "byte_size": len(photo),
                              "client_added_at": STAMP, "upload_state": "uploaded", "object_path": path},
        }
        for table, data in rows.items():
            status, text = self.sync(token, table, {"id": ids[table], "user_id": user_id} | data)
            if status != 200 or json.loads(text)["status"] != "applied":
                raise RuntimeError(f"sync_write {table}: HTTP {status} {message(text)}")
        return path

    def delete_account(self, token):
        status, text = self.call("POST", f"{self.api}/functions/v1/delete-account", token, {})
        try:
            return status, json.loads(text)
        except ValueError:
            return status, {}

    def objects(self, user_id):
        return [f"{user_id}/{name}" for name in self.names_in_bucket(f"{user_id}/")]

    def names_in_bucket(self, prefix):
        listing = self.call("POST", f"{self.storage}/object/list/{BUCKET}", service=True, body={"prefix": prefix, "limit": 1000})
        entries = read_answer(listing, "the photo objects",
                              lambda answer: isinstance(answer, list) and all(isinstance(entry, dict) and "name" in entry for entry in answer))
        return [entry["name"] for entry in entries]

    def row_counts(self, user_id=None):
        """{schema.table: rows} for every public and private table with a user_id column: the
        rows of one account, or all rows. Raises RuntimeError when they cannot be read, also
        when the answer does not hold every table."""
        count = "select count(*) as n from %I.%I" + (f" where user_id = '{uuid.UUID(user_id)}'" if user_id else "")
        output = self.read_sql(
            "select 'LEAFDAM_ROWS ' || n.nspname || '.' || r.relname || ' ' || (xpath('/row/n/text()', "
            f"query_to_xml(format($count${count}$count$, n.nspname, r.relname), false, true, '')))[1]::text "
            "|| ' of ' || count(*) over () as rows "
            "from pg_attribute a join pg_class r on r.oid = a.attrelid join pg_namespace n on n.oid = r.relnamespace "
            "where a.attname = 'user_id' and not a.attisdropped and r.relkind = 'r' and n.nspname in ('public', 'private')")
        answers = re.findall(r"LEAFDAM_ROWS (\S+) (\d+) of (\d+)", output)
        counts = {table: int(rows) for table, rows, _ in answers}
        if not counts or {int(tables) for _, _, tables in answers} != {len(counts)}:
            raise RuntimeError(f"the answer holds {len(counts)} tables and is not complete")
        return counts

    def rows_left(self, user_id=None):
        left = {table: count for table, count in self.row_counts(user_id).items() if count}
        return f"rows left: {left}" if left else None

    def user_exists(self, user_id):
        return refused(self.call("GET", f"{self.api}/auth/v1/admin/users/{user_id}", service=True), NO_SUCH_USER) is not None

    def has_users(self):
        users = self.call("GET", f"{self.api}/auth/v1/admin/users?per_page=1", service=True)
        return read_answer(users, "the auth users", lambda answer: isinstance(answer, dict) and isinstance(answer.get("users"), list))["users"] != []

    def remove_accounts(self):
        """Deletes the created accounts and their objects. None when none of them is there any more,
        else what is left. Raises RuntimeError when that could not be read for one of them, after
        trying them all."""
        unread = None
        for user_id in list(self.created_user_ids):
            try:
                names = self.objects(user_id)
                if names:
                    self.call("DELETE", f"{self.storage}/object/{BUCKET}", service=True, body={"prefixes": names})
                self.call("DELETE", f"{self.api}/auth/v1/admin/users/{user_id}", service=True)
                if not self.objects(user_id) and not self.user_exists(user_id):
                    self.created_user_ids.remove(user_id)
            except RuntimeError as error:
                unread = error
        if unread:
            raise unread
        return f"accounts or objects left: {len(self.created_user_ids)}" if self.created_user_ids else None


class LocalStack:
    def __init__(self, workdir=None):
        self.workdir = pathlib.Path(workdir or os.environ.get("SUPABASE_WORKDIR") or ROOT)
        status = subprocess.run([SUPABASE, "status", "-o", "env", "--workdir", str(self.workdir)], cwd=ROOT,
                                capture_output=True, text=True, check=True).stdout
        self.env = {k: v.strip().strip('"') for k, v in (line.split("=", 1) for line in status.splitlines() if "=" in line)}
        self.project = re.search(r'^project_id = "([^"]+)"', (self.workdir / "supabase" / "config.toml").read_text(), re.M).group(1)

    def server(self, legacy_keys=False):
        env = self.env
        new_keys = not legacy_keys and env.get("PUBLISHABLE_KEY") and env.get("SECRET_KEY")
        client_key, service_key = (env["PUBLISHABLE_KEY"], env["SECRET_KEY"]) if new_keys else (env["ANON_KEY"], env["SERVICE_ROLE_KEY"])
        return Server(env["API_URL"], client_key, service_key, self.sql)

    def sql(self, statement, user="postgres", timeout=120):
        try:
            out = subprocess.run(["docker", "exec", "-i", f"supabase_db_{self.project}", "psql", "-U", user, "-d", "postgres",
                                  "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-c", statement], capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise RuntimeError(f"psql gave no answer within {timeout} seconds") from None
        if out.returncode != 0:
            raise RuntimeError(f"psql failed: {out.stderr.strip()[:300]}")
        return out.stdout.strip()


def client_and_service_keys(api_keys_json):
    """From `supabase projects api-keys --reveal` JSON: the publishable and secret keys named
    `default`, else the legacy anon and service_role keys. (None, None) when it is not JSON."""
    found = {}

    def walk(node):
        if isinstance(node, dict):
            key, kind, name = node.get("api_key"), node.get("type"), node.get("name")
            if isinstance(key, str) and key:
                found[(kind, name)] = key
            for value in node.values():
                walk(value)
        elif isinstance(node, list):
            for value in node:
                walk(value)

    try:
        walk(json.loads(api_keys_json))
    except ValueError:
        return None, None

    def pick(kind, legacy_name):
        return found.get((kind, "default")) or next((k for (_, n), k in found.items() if n == legacy_name), None)

    return pick("publishable", "anon"), pick("secret", "service_role")


def run(server, checks, expect_empty):
    photo = b"\xff\xd8leafdam-smoke-" + secrets.token_bytes(24)
    status, _ = server.call("GET", f"{server.api}/auth/v1/health")
    checks.need("the server answers with the client key (auth health)", status == 200, f"HTTP {status}")

    a_email, a_id = server.create_account("a")
    b_email, b_id = server.create_account("b")
    checks.check("two confirmed accounts exist without a mail being sent (admin API)", True)
    x, y, b = server.sign_in(a_email), server.sign_in(a_email), server.sign_in(b_email)
    checks.need("A signs in on two devices and B on one", all(s is not None for s in (x, y, b)))
    checks.check("A's two devices hold different sessions", session_id(x["access_token"]) != session_id(y["access_token"]))

    path = server.add_records(a_id, y["access_token"], photo)
    b_plant = new_id()
    server.sync(b["access_token"], "plants", {"id": b_plant, "user_id": b_id, "name": "스투키"})
    status, own = server.read_own(y["access_token"])
    checks.check("A syncs a plant, a growth record and a photo and reads them back",
                 status == 200 and len(own["plants"]) == 1 and len(own["growth_photos"]) == 1, f"HTTP {status}")
    try:
        counted = server.row_counts(a_id)
    except RuntimeError as error:
        counted = f"not verified: {error}"
    checks.check("read-only SQL counts A's plant, growth record and photo rows",
                 isinstance(counted, dict) and [counted.get(f"public.{table}") for table in RECORD_TABLES] == [1, 1, 1],
                 str(counted))
    checks.check("the service key lists A's photo object", server.objects(a_id) == [path])
    status, text = server.call("GET", f"{server.storage}/object/authenticated/{BUCKET}/{path}", x["access_token"])
    checks.check("A's other device downloads the same photo bytes", status == 200 and text == photo, f"HTTP {status}")

    def other_than_bs_plant():
        rows = read_answer(server.request_own_rows(b["access_token"]), "B's rows", lambda answer: isinstance(answer, dict)
                           and set(RECORD_TABLES) <= answer.keys() and all(isinstance(rows, list) for rows in answer.values()))
        read = {table: [row["id"] for row in rows[table]] for table in rows if rows[table]}
        return None if read == {"plants": [b_plant]} else f"B reads {read}"

    checks.absent("B reads its own plant and none of A's rows", other_than_bs_plant)
    checks.absent("B's table request is refused (403)",
                  lambda: refused(server.call("GET", f"{server.rest}/plants?select=id", b["access_token"]), NO_TABLE_ACCESS))
    checks.absent("B cannot download A's photo (404)", lambda: refused(
        server.call("GET", f"{server.storage}/object/authenticated/{BUCKET}/{path}", b["access_token"]), NO_SUCH_OBJECT))
    checks.absent("B cannot get a signed URL of A's photo (404)", lambda: refused(
        server.call("POST", f"{server.storage}/object/sign/{BUCKET}/{path}", b["access_token"], {"expiresIn": 60}), NO_SUCH_OBJECT))
    checks.absent("the photo has no public URL",
                  lambda: refused(server.call("GET", f"{server.storage}/object/public/{BUCKET}/{path}"), NO_PUBLIC_BUCKET))

    status, text = server.call("POST", f"{server.storage}/object/sign/{BUCKET}/{path}", y["access_token"], {"expiresIn": 3})
    checks.need("A gets a signed URL for 3 seconds", status == 200, f"HTTP {status}")
    signed = server.storage + json.loads(text)["signedURL"]
    status, text = server.call("GET", signed)
    checks.check("the signed URL opens the photo without a session", status == 200 and text == photo, f"HTTP {status}")
    time.sleep(6)
    checks.absent("the signed URL no longer opens after it expired", lambda: refused(server.call("GET", signed), URL_EXPIRED))

    status, got = server.delete_account(x["access_token"])
    checks.check("A deletes its account: 200 deleted", status == 200 and got == {"status": "deleted"}, f"HTTP {status} {got}")
    checks.absent("A's other device is refused on its next request (401 account_deleted)",
                  lambda: refused(server.request_own_rows(y["access_token"]), ACCOUNT_DELETED))
    checks.absent("A cannot sign in again", lambda: refused(server.request_session(a_email), WRONG_CREDENTIALS))
    checks.absent("no row of A is left in any table", lambda: server.rows_left(a_id))
    checks.absent("no photo object of A is left", lambda: server.objects(a_id) or None)
    checks.absent("A's auth user is gone", lambda: "the auth user exists" if server.user_exists(a_id) else None)
    checks.absent("B is untouched", other_than_bs_plant)

    checks.absent("the test accounts and their objects are removed", server.remove_accounts)
    if expect_empty:
        checks.absent("every account table is empty", server.rows_left)
        checks.absent("the photo bucket is empty", lambda: "the bucket has objects" if server.names_in_bucket("") else None)
        checks.absent("no auth user is left", lambda: "an auth user exists" if server.has_users() else None)


def smoke(server, expect_empty, emit=print):
    """Runs the checks until one that the rest depend on fails, removes the test accounts and
    returns 1 when a check failed, else 0."""
    checks = Checks(emit)
    try:
        run(server, checks, expect_empty)
    except SystemExit:
        pass
    except Exception as error:
        checks.check("the run finishes", False, f"{type(error).__name__}: {error}")
    if server.created_user_ids:
        checks.absent("the test accounts and their objects are removed after a failure", server.remove_accounts)
    return checks.finish()


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--local", action="store_true", help="test the local stack (SUPABASE_WORKDIR, else this checkout)")
    parser.add_argument("--legacy-keys", action="store_true", help="use the local stack's anon and service_role keys")
    parser.add_argument("--expect-empty", action="store_true", help="afterwards every account table, the bucket and the user list must be empty")
    args = parser.parse_args()
    if not args.local:
        sys.exit("smoke: pass --local for the local stack; the hosted project is tested by scripts/supabase_hosted.py smoke")
    sys.exit(smoke(LocalStack().server(args.legacy_keys), args.expect_empty))


if __name__ == "__main__":
    main()
