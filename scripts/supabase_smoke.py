#!/usr/bin/env python3
"""Smoke test of a Leafdam server over its real HTTP APIs, hosted or local (docs/supabase-hosted.md).

Two throwaway accounts made through the Auth admin API with the address already confirmed, so no
mail is sent. Account A signs in on two devices and syncs a plant, a growth record and a photo;
account B cannot read any of it; a signed photo URL opens and then expires; A deletes its account,
the other device is refused on its next request, and A's rows, photo object and auth user are gone.
Both accounts and their objects are removed at the end, also after a failure. With --expect-empty
every table, the bucket and the user list must then be empty (a server without real users).

Reads LEAFDAM_API_URL, LEAFDAM_PUBLISHABLE_KEY and LEAFDAM_SECRET_KEY (or the legacy anon and
service_role keys) from the environment. With --keys-from-stdin the two keys come from the JSON of
`supabase projects api-keys --reveal` on standard input instead. With --local the URL and keys are
those of the local stack (`supabase status`; SUPABASE_WORKDIR names a stack configured in another
directory). Never prints a key, password or token. One line per check; exit 1 when a check failed.
Python standard library only.
"""
import argparse
import base64
import json
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parent.parent
SUPABASE = os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")
BUCKET = "growth-photos"
STAMP = "2026-12-21T09:00:00+09:00"


class Checks:
    def __init__(self):
        self.total = self.failed = 0

    def check(self, name, ok, detail=""):
        """Records one check and returns ok. The detail (never a credential) shows on failure."""
        self.total += 1
        self.failed += not ok
        print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
        return bool(ok)

    def need(self, name, ok, detail=""):
        if not self.check(name, ok, detail):
            raise SystemExit(1)

    def finish(self):
        print(f"{self.total - self.failed}/{self.total} checks passed")
        print("ALL PASS" if self.failed == 0 else f"{self.failed} FAILED")
        return 1 if self.failed else 0


def new_id():
    return str(uuid.uuid4())


def session_id(access_token):
    payload = access_token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))["session_id"]


def storage_status(response):
    """Storage answers most refusals with HTTP 400 and the real status in the body's statusCode."""
    status, text = response
    if status != 400:
        return status
    try:
        return int(json.loads(text).get("statusCode", 400))
    except (ValueError, TypeError, AttributeError):
        return 400


def message(text):
    try:
        return json.loads(text).get("message")
    except (ValueError, AttributeError):
        return None


class Server:
    def __init__(self, api, client_key, service_key, email_domain="leafdam.test"):
        self.api, self.client_key, self.service_key = api.rstrip("/"), client_key, service_key
        self.rest, self.storage = f"{self.api}/rest/v1", f"{self.api}/storage/v1"
        self.email_domain = email_domain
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
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.read()

    def create_account(self, who, user_id=None):
        """A confirmed account through the admin API (no mail), with the given id if any.
        Returns (email, user id)."""
        email = f"smoke-{who}-{uuid.uuid4().hex[:10]}@{self.email_domain}"
        status, text = self.call("POST", f"{self.api}/auth/v1/admin/users", service=True,
                                 body={"email": email, "password": self.password, "email_confirm": True}
                                 | ({"id": user_id} if user_id else {}))
        if status != 200:
            raise RuntimeError(f"admin create user: HTTP {status} {message(text)}")
        user_id = json.loads(text)["id"]
        self.created_user_ids.append(user_id)
        return email, user_id

    def sign_in(self, email):
        """A new session, as one more device signing in. None when refused."""
        status, text = self.call("POST", f"{self.api}/auth/v1/token?grant_type=password",
                                 body={"email": email, "password": self.password})
        return json.loads(text) if status == 200 else None

    def sync(self, token, table, row_data, base=None, op="upsert"):
        return self.call("POST", f"{self.rest}/rpc/sync_write", token,
                         {"request_id": new_id(), "table_name": table, "op": op, "base_version": base, "row_data": row_data})

    def read_own(self, token):
        status, text = self.call("POST", f"{self.rest}/rpc/read_own_rows", token, {})
        return status, (json.loads(text) if status == 200 else text)

    def add_records(self, user_id, token, photo, mime="image/jpeg", same_id=None):
        """A plant with a growth record and an uploaded photo, all three with the id same_id if
        given. Returns the photo's object path, or raises."""
        ids = {table: same_id or new_id() for table in ("plants", "growth_records", "growth_photos")}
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
        status, text = self.call("POST", f"{self.storage}/object/list/{BUCKET}", service=True,
                                 body={"prefix": f"{user_id}/", "limit": 1000})
        return [f"{user_id}/{entry['name']}" for entry in json.loads(text)] if status == 200 else None

    def tables(self):
        status, text = self.call("GET", f"{self.rest}/", service=True)
        return sorted(json.loads(text).get("definitions", {})) if status == 200 else []

    def row_count(self, table, user_id=None):
        query = "select=user_id" + (f"&user_id=eq.{user_id}" if user_id else "")
        request = urllib.request.Request(
            f"{self.rest}/{table}?{query}", method="HEAD",
            headers={"apikey": self.service_key, "Authorization": f"Bearer {self.service_key}",
                     "Prefer": "count=exact", "Range": "0-0"})
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return int(response.headers["Content-Range"].rsplit("/", 1)[1])
        except (urllib.error.HTTPError, KeyError, ValueError, IndexError):
            return None

    def user_exists(self, user_id):
        return self.call("GET", f"{self.api}/auth/v1/admin/users/{user_id}", service=True)[0] == 200

    def remove_accounts(self):
        clean = True
        for user_id in self.created_user_ids:
            names = self.objects(user_id)
            if names:
                self.call("DELETE", f"{self.storage}/object/{BUCKET}", service=True, body={"prefixes": names})
            status, _ = self.call("DELETE", f"{self.api}/auth/v1/admin/users/{user_id}", service=True)
            clean = clean and status in (200, 404) and self.objects(user_id) == []
        if clean:
            self.created_user_ids = []
        return clean


class LocalStack:
    def __init__(self, workdir=None):
        self.workdir = pathlib.Path(workdir or os.environ.get("SUPABASE_WORKDIR") or ROOT)
        status = subprocess.run([SUPABASE, "status", "-o", "env", "--workdir", str(self.workdir)], cwd=ROOT,
                                capture_output=True, text=True, check=True).stdout
        self.env = {k: v.strip().strip('"') for k, v in (line.split("=", 1) for line in status.splitlines() if "=" in line)}
        self.project = re.search(r'^project_id = "([^"]+)"', (self.workdir / "supabase" / "config.toml").read_text(), re.M).group(1)

    def server(self):
        env = self.env
        return Server(env["API_URL"], env.get("PUBLISHABLE_KEY") or env["ANON_KEY"], env.get("SECRET_KEY") or env["SERVICE_ROLE_KEY"])

    def sql(self, statement, user="postgres"):
        out = subprocess.run(["docker", "exec", "-i", f"supabase_db_{self.project}", "psql", "-U", user, "-d", "postgres",
                              "-X", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-c", statement], capture_output=True, text=True)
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
    status, own = server.read_own(y["access_token"])
    checks.check("A syncs a plant, a growth record and a photo and reads them back",
                 status == 200 and len(own["plants"]) == 1 and len(own["growth_photos"]) == 1, f"HTTP {status}")
    status, text = server.call("GET", f"{server.storage}/object/authenticated/{BUCKET}/{path}", x["access_token"])
    checks.check("A's other device downloads the same photo bytes", status == 200 and text == photo, f"HTTP {status}")

    b_plant = new_id()
    server.sync(b["access_token"], "plants", {"id": b_plant, "user_id": b_id, "name": "스투키"})

    def only_bs_plant():
        status, rows = server.read_own(b["access_token"])
        return status == 200 and [p["id"] for p in rows["plants"]] == [b_plant] and rows["growth_photos"] == []

    checks.check("B reads its own plant and none of A's rows", only_bs_plant())
    status, _ = server.call("GET", f"{server.rest}/plants?select=id", b["access_token"])
    checks.check("B's table request is refused (403)", status == 403, f"HTTP {status}")
    got = storage_status(server.call("GET", f"{server.storage}/object/authenticated/{BUCKET}/{path}", b["access_token"]))
    checks.check("B cannot download A's photo (404)", got == 404, f"status {got}")
    got = storage_status(server.call("POST", f"{server.storage}/object/sign/{BUCKET}/{path}", b["access_token"], {"expiresIn": 60}))
    checks.check("B cannot get a signed URL of A's photo (404)", got == 404, f"status {got}")
    status, _ = server.call("GET", f"{server.storage}/object/public/{BUCKET}/{path}")
    checks.check("the photo has no public URL", status != 200, f"HTTP {status}")

    status, text = server.call("POST", f"{server.storage}/object/sign/{BUCKET}/{path}", y["access_token"], {"expiresIn": 3})
    checks.need("A gets a signed URL for 3 seconds", status == 200, f"HTTP {status}")
    signed = server.storage + json.loads(text)["signedURL"]
    status, text = server.call("GET", signed)
    checks.check("the signed URL opens the photo without a session", status == 200 and text == photo, f"HTTP {status}")
    time.sleep(6)
    status, _ = server.call("GET", signed)
    checks.check("the signed URL no longer opens after it expired", status != 200, f"HTTP {status}")

    status, got = server.delete_account(x["access_token"])
    checks.check("A deletes its account: 200 deleted", status == 200 and got == {"status": "deleted"}, f"HTTP {status} {got}")
    status, text = server.read_own(y["access_token"])
    checks.check("A's other device is refused on its next request (401 account_deleted)",
                 status == 401 and message(text) == "account_deleted", f"HTTP {status}")
    checks.check("A cannot sign in again", server.sign_in(a_email) is None)
    left = {table: server.row_count(table, a_id) for table in server.tables()}
    checks.check("no row of A is left in any table", left != {} and all(count == 0 for count in left.values()), str(left))
    checks.check("no photo object of A is left", server.objects(a_id) == [], str(server.objects(a_id)))
    checks.check("A's auth user is gone", not server.user_exists(a_id))
    checks.check("B is untouched", only_bs_plant())

    checks.check("the test accounts and their objects are removed", server.remove_accounts())
    if expect_empty:
        counts = {table: server.row_count(table) for table in server.tables()}
        checks.check("every table is empty", counts != {} and all(count == 0 for count in counts.values()), str(counts))
        status, text = server.call("POST", f"{server.storage}/object/list/{BUCKET}", service=True, body={"prefix": "", "limit": 10})
        checks.check("the photo bucket is empty", status == 200 and json.loads(text) == [], f"HTTP {status}")
        status, text = server.call("GET", f"{server.api}/auth/v1/admin/users?per_page=1", service=True)
        checks.check("no auth user is left", status == 200 and json.loads(text).get("users") == [], f"HTTP {status}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--keys-from-stdin", action="store_true",
                        help="read the keys from `supabase projects api-keys --reveal` JSON on standard input")
    parser.add_argument("--expect-empty", action="store_true", help="afterwards every table, the bucket and the user list must be empty")
    parser.add_argument("--local", action="store_true", help="test the local stack (SUPABASE_WORKDIR, else this checkout)")
    args = parser.parse_args()
    if args.local:
        server = LocalStack().server()
    else:
        api = os.environ.get("LEAFDAM_API_URL", "")
        if args.keys_from_stdin:
            client_key, service_key = client_and_service_keys(sys.stdin.read())
        else:
            client_key, service_key = os.environ.get("LEAFDAM_PUBLISHABLE_KEY"), os.environ.get("LEAFDAM_SECRET_KEY")
        if not api or not client_key or not service_key:
            sys.exit("smoke: the server URL (LEAFDAM_API_URL) and both keys are required")
        server = Server(api, client_key, service_key, os.environ.get("LEAFDAM_SMOKE_EMAIL_DOMAIN", "leafdam.test"))

    checks = Checks()
    try:
        run(server, checks, args.expect_empty)
    except RuntimeError as error:
        checks.check("the run finishes", False, str(error))
    finally:
        if server.created_user_ids and not server.remove_accounts():
            checks.check("the test accounts and their objects are removed after a failure", False)
    sys.exit(checks.finish())


if __name__ == "__main__":
    main()
