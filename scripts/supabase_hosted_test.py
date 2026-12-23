#!/usr/bin/env python3
"""Checks scripts/supabase_hosted.py and the hosted path of scripts/supabase_backup.py without a
hosted project: a stub stands in for the Supabase CLI, records what it is asked to run and echoes
the credentials it was given, and a made-up credentials file stands in for the real one.

* A missing or readable-by-others credentials file, a missing value and a malformed project ref
  stop every step before the CLI runs; so do destructive and unknown steps and CLI commands.
  The credentials template of docs/supabase-hosted.md is refused until it is filled in.
* Only the credentials file feeds the CLI, whatever the caller's environment holds.
* Each step runs exactly its commands, changes nothing without --apply, and prints no credential.
* The settings pushed are the allow-listed ones, with no local-only value. config reads the CLI's
  JSON report: it pushes when only allow-listed settings would be written, whatever else differs
  on the project, and refuses a report it cannot read or a write to any other setting.
* The installed CLI itself runs `config diff` and `config push` against a stand-in for the
  Management API on 127.0.0.1 that serves an example of a new project's settings: the only write
  is the storage setting, and a second run writes nothing. HTTPS requests of the CLI to other
  hosts are sent to the stand-in as a proxy, which refuses them.
* The backup leaves out a withdrawn account by ownership and foreign keys, and keeps another
  account's rows and photo that carry the withdrawn account's id.
* Every flag the steps pass exists in the installed CLI (its --help), and the CLI loads the
  generated settings file.
* A Python without CA certificates is refused by preflight and by smoke on the hosted URL.
* With SUPABASE_WORKDIR set to a running local stack, the smoke step runs for real against it,
  with the service role's SELECT on the tables revoked as on a hosted project: the rows of the
  test account are counted through `db query --read-only`. Rows left and a count that cannot be
  read are answers of the stub. Without a stack: read-only SQL has a time limit.

Prints one line per check and exits 1 if any check failed. Needs the Supabase CLI 3.
"""
import http.server
import json
import os
import pathlib
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import tomllib

import supabase_hosted
from supabase_smoke import Checks, LocalStack, client_and_service_keys

ROOT = pathlib.Path(__file__).resolve().parent.parent
TOKEN, REF, PASSWORD = "sbp_stub_token_0123456789abcdef", "abcdefghijklmnopqrst", "stub-db-pass-Zx9!"
checks = Checks()
tmp = pathlib.Path(tempfile.mkdtemp(prefix="leafdam-hosted-test-"))
log = tmp / "calls.jsonl"


def setting(name, local, remote, declared=True):
    return {"path": name.split("."), "class": "update" if declared else "remote_only", "declared": declared, "local": local, "remote": remote}


def report(*changes, compared=("api", "auth", "database", "pooler", "realtime", "storage"), version=1):
    """The JSON of `supabase config diff --output-format json` (CLI 3.7.0), reduced to what config reads."""
    return json.dumps({"schema_version": version, "scope": {"present": list(compared), "missing": []}, "changes": list(changes)})


S3_DIFFERS = setting("storage.s3_protocol.enabled", False, True)
SITE_URL_UNDECLARED = setting("auth.site_url", "http://127.0.0.1:3000", "http://localhost:3000", declared=False)

STUB = r'''#!/usr/bin/env python3
import json, os, pathlib, stat, subprocess, sys, time
args = sys.argv[1:]
if args == ["--version"]:
    print("3.7.0")
    sys.exit(0)
entry = {"args": args, "env": {k: v for k, v in os.environ.items() if k.startswith("SUPABASE_")}, "files": {}}
for flag in ("--env-file", "--file"):
    if flag in args:
        path = pathlib.Path(args[args.index(flag) + 1])
        if path.is_file():
            entry["files"][flag] = {"text": path.read_text(), "mode": stat.S_IMODE(path.stat().st_mode)}
workdir = pathlib.Path(args[args.index("--workdir") + 1])
if (workdir / "supabase" / "config.toml").is_file():
    entry["config"] = (workdir / "supabase" / "config.toml").read_text()
with open(os.environ["STUB_LOG"], "a") as log:
    log.write(json.dumps(entry) + "\n")
words = [a for a in args if not a.startswith("-")]
command = " ".join(words[:2])
pushed = pathlib.Path(os.environ["STUB_LOG"] + ".pushed")
real = {k: v for k, v in os.environ.items() if not k.startswith(("STUB_", "SUPABASE_"))}
if words[0] == "config" and os.environ.get("STUB_API"):
    api = os.environ["STUB_API"]
    refuse_other_https_hosts = {"HTTPS_PROXY": api, "HTTP_PROXY": api, "NO_PROXY": "127.0.0.1,localhost"}
    real |= refuse_other_https_hosts | {"SUPABASE_PROFILE": os.environ["STUB_PROFILE"], "SUPABASE_ACCESS_TOKEN": "sbp_" + "0" * 40,
                                        "DO_NOT_TRACK": "1"}
    sys.exit(subprocess.run([os.environ["STUB_REAL_CLI"], *args], env=real).returncode)
rows = os.environ.get("STUB_ROWS")
if command == "projects api-keys":
    print(os.environ.get("STUB_API_KEYS", "[]"))
elif command == "config diff":
    print(os.environ["STUB_DIFF_AFTER_PUSH"] if pushed.exists() else os.environ["STUB_DIFF"])
elif command == "config push":
    pushed.touch()
elif command == "db query" and "LEAFDAM_ROWS" in " ".join(args) and rows == "local":
    sys.exit(subprocess.run([os.environ["STUB_REAL_CLI"], "db", "query", words[2], "--read-only",
                             "--workdir", os.environ["STUB_STACK"]], env=real).returncode)
elif command == "db query" and "LEAFDAM_ROWS" in " ".join(args) and rows == "no answer":
    time.sleep(5)
elif command == "db query" and "LEAFDAM_ROWS" in " ".join(args) and rows == "denied":
    print(json.dumps({"_tag": "Error", "error": {"code": "DbQueryExecError",
                                                 "message": "failed to execute query: error: permission denied for table plants"}}))
    sys.exit(1)
elif command == "db query" and "LEAFDAM_ROWS" in " ".join(args):
    tables = 10 if rows == "partial" else 4
    print(json.dumps({"rows": [{"rows": f"LEAFDAM_ROWS public.{table} 1 of {tables}"} for table in ("plants", "growth_records", "growth_photos")]
                              + [{"rows": f"LEAFDAM_ROWS public.care_events 0 of {tables}"}]}))
elif command == "db query" and "LEAFDAM_FK" in " ".join(args):
    keys = ["private.withdrawals user_id auth.users id", "auth.sessions user_id auth.users id",
            "auth.mfa_amr_claims session_id auth.sessions id", "public.plants user_id auth.users id",
            "public.growth_records user_id,plant_id public.plants user_id,id"]
    answered = {"none": 0, "partial": 3}.get(os.environ.get("STUB_FOREIGN_KEYS"), len(keys))
    print(json.dumps({"rows": [{"fk": f"LEAFDAM_FK {key} of {len(keys)}"} for key in keys[:answered]]}))
elif command == "db query" and "--read-only" in args:
    print(json.dumps({"rows": [{"sweep": os.environ.get("STUB_SWEEP", "SWEEP_OK 200 {\"finished\":0,\"pending\":0}")}]}))
elif command == "db query" and "sweep_withdrawals(true)" in " ".join(args):
    print(json.dumps({"rows": [{"request": os.environ.get("STUB_REQUEST", "SWEEP_REQUEST 41")}]}))
elif command == "db dump" and "--data-only" in args:
    # u1 is an account; w2 withdrew and waits. u1 owns a plant and a record with the id w2 and the photo object u1/w2.
    # w2 owns the object u1/px in u1's folder, an unfinished upload under its own folder and one in another bucket.
    print('COPY "auth"."users" ("id", "email") FROM stdin;\nu1\ta@leafdam.test\nw2\tb@leafdam.test\n\\.')
    print('COPY "auth"."sessions" ("id", "user_id") FROM stdin;\ns1\tu1\ns2\tw2\n\\.')
    print('COPY "auth"."mfa_amr_claims" ("session_id", "id") FROM stdin;\ns1\tc1\ns2\tc2\n\\.')
    if os.environ.get("STUB_NO_WITHDRAWALS") != "1":
        print('COPY "private"."withdrawals" ("user_id", "started_at") FROM stdin;\nw2\t2026-12-01\n\\.')
    print('COPY "public"."plants" ("id", "user_id", "name") FROM stdin;\nw2\tu1\tmonstera\np9\tw2\tstuckyi\n\\.')
    print('COPY "public"."growth_records" ("id", "user_id", "plant_id") FROM stdin;\nw2\tu1\tw2\nr9\tw2\tp9\n\\.')
    print('COPY "storage"."objects" ("id", "bucket_id", "name", "owner_id") FROM stdin;\n'
          'o1\tgrowth-photos\tu1/p1\tu1\no2\tgrowth-photos\tw2/p1\tw2\no3\tgrowth-photos\tu1/w2\t\\N\no4\tgrowth-photos\tu1/px\tw2\n\\.')
    print('COPY "storage"."s3_multipart_uploads" ("id", "bucket_id", "key", "owner_id") FROM stdin;\n'
          'm1\tgrowth-photos\tu1/p5\t\\N\nm2\tgrowth-photos\tw2/p6\t\\N\nm3\tother-bucket\tx/y\tw2\n\\.')
elif command == "db dump":
    pathlib.Path(args[args.index("--file") + 1]).write_text("-- schema\n")
elif command == "storage cp" and os.environ.get("STUB_NO_PHOTOS") != "1":
    account = words[2].rstrip("/").rsplit("/", 1)[1]
    for name in {"u1": ("p1", "w2", "px"), "w2": ("p1",)}[account]:
        photo = pathlib.Path(words[3]) / account / name
        photo.parent.mkdir(parents=True, exist_ok=True)
        photo.write_bytes(b"photo of " + account.encode())
echo = ("stub saw token " + os.environ.get("SUPABASE_ACCESS_TOKEN", "") + " and password " + os.environ.get("SUPABASE_DB_PASSWORD", "")
        + " for project " + os.environ.get("SUPABASE_PROJECT_ID", ""))
print(echo, file=sys.stderr)
if command in ("db push", "functions deploy"):
    print(echo)
sys.exit(1 if command == os.environ.get("STUB_FAIL") else 0)
'''
stub = tmp / "supabase"
stub.write_text(STUB)
stub.chmod(0o755)
REAL_CLI = supabase_hosted.supabase_bin()
os.environ["SUPABASE_BIN"], os.environ["STUB_LOG"] = str(stub), str(log)
every_output = []
CA_BUNDLE = next((path for path in ("/etc/ssl/cert.pem", "/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt")
                  if os.path.isfile(path)), None)


def credentials(text, mode=0o600):
    path = tmp / "credentials"
    path.write_text(text)
    path.chmod(mode)
    return path


GOOD = f"SUPABASE_ACCESS_TOKEN={TOKEN}\nSUPABASE_PROJECT_REF={REF}\nSUPABASE_DB_PASSWORD={PASSWORD}\n"


def run(script, *args, file=None, **env):
    log.write_text("")
    pathlib.Path(f"{log}.pushed").unlink(missing_ok=True)
    environment = {k: v for k, v in os.environ.items() if not k.startswith(("SUPABASE_", "LEAFDAM_", "STUB_", "SSL_CERT_"))}
    environment |= {"SUPABASE_BIN": str(stub), "STUB_LOG": str(log), "STUB_REAL_CLI": REAL_CLI,
                    "STUB_DIFF": report(S3_DIFFERS, SITE_URL_UNDECLARED), "STUB_DIFF_AFTER_PUSH": report(SITE_URL_UNDECLARED),
                    "LEAFDAM_HOSTED_ENV_FILE": str(file or credentials(GOOD))} | ({"SSL_CERT_FILE": CA_BUNDLE} if CA_BUNDLE else {}) | env
    done = subprocess.run([sys.executable, str(ROOT / "scripts" / script), *args], env=environment, capture_output=True, text=True)
    every_output.append(done.stdout + done.stderr)
    return done.returncode, done.stdout + done.stderr, [json.loads(line) for line in log.read_text().splitlines()]


def hosted(*args, **kwargs):
    return run("supabase_hosted.py", *args, **kwargs)


def without_workdir(calls):
    return [" ".join(call["args"][:call["args"].index("--workdir")]) for call in calls]


def refused(name, result, saying):
    code, output, calls = result
    checks.check(name, code == 2 and saying in output and calls == [], f"exit {code}, {len(calls)} CLI calls: {output[:200]}")


for step in ("preflight", "migrations", "secrets"):
    refused(f"{step}: no credentials file is refused", hosted(step, "--apply", file=tmp / "absent"), "not found")
refused("a credentials file others can read is refused", hosted("migrations", file=credentials(GOOD, 0o644)), "chmod 600")
for name in supabase_hosted.NAMES:
    without = "".join(line + "\n" for line in GOOD.splitlines() if not line.startswith(name))
    refused(f"a file without {name} is refused", hosted("migrations", "--apply", file=credentials(without)), f"no value for: {name}")
    refused(f"an empty {name} is refused", hosted("function", "--apply", file=credentials(without + f"{name}=\n")), f"no value for: {name}")
refused("a file with no value at all names all three", hosted("link", file=credentials("# nothing yet\n")),
        "no value for: " + ", ".join(supabase_hosted.NAMES))
refused("a malformed project ref is refused", hosted("migrations", file=credentials(GOOD.replace(REF, "Not-A-Ref"))), "not a project ref")
template = re.search(r"```sh\n(SUPABASE_ACCESS_TOKEN=.*?)```", (ROOT / "docs" / "supabase-hosted.md").read_text(), re.S).group(1)
refused("the documented template, not filled in, names all three", hosted("preflight", file=credentials(template)),
        "no value for: " + ", ".join(supabase_hosted.NAMES))
refused("the documented template with only the project ref filled in names the other two",
        hosted("preflight", file=credentials(template.replace("SUPABASE_PROJECT_REF=", f"SUPABASE_PROJECT_REF={REF}"))),
        "no value for: SUPABASE_ACCESS_TOKEN, SUPABASE_DB_PASSWORD")
code, output, calls = hosted("preflight", file=credentials(GOOD.replace(TOKEN, "two words")))
checks.check("a value with a space and no quotes is refused without being printed",
             code == 2 and calls == [] and "SUPABASE_ACCESS_TOKEN line" in output and "two words" not in output, f"exit {code}: {output[:200]}")
code, output, calls = run("supabase_backup.py", "backup", file=tmp / "absent", LEAFDAM_BACKUP_DIR=str(tmp / "backups"))
checks.check("backup of the hosted project: no credentials file is refused", code == 2 and calls == [] and "not found" in output, output[:200])

for step in ("reset", "db-reset", "delete", "project-delete", "unset", "prune", "repair", "unlink"):
    refused(f"step '{step}' is refused as destructive", hosted(step, "--apply"), "destructive")
refused("an unknown step is refused", hosted("deploy-everything", "--apply"), "unknown step")
guard = supabase_hosted.Hosted(supabase_hosted.Credentials(credentials(GOOD)))
log.write_text("")
for command in (["db", "reset", "--remote=" + REF], ["projects", "delete", REF], ["functions", "delete", "delete-account"],
                ["secrets", "unset", "WITHDRAWAL_SWEEP_SECRET"], ["storage", "rm", "--recursive", "ss:///growth-photos/"],
                ["migration", "repair", "--status", "reverted"], ["storage", "cp", "--recursive", "/tmp/x", "ss:///growth-photos/"],
                ["functions", "deploy", "delete-account", "--prune"], ["db", "push", "--include-all"], ["branches", "delete", "x"]):
    try:
        guard.cli(*command, quiet=True)
        refusal = None
    except supabase_hosted.Refusal as error:
        refusal = str(error)
    except RuntimeError:
        refusal = None
    checks.check(f"the CLI command '{' '.join(command[:3])}' is refused", refusal is not None and log.read_text() == "")
supabase_hosted.SQL_TIMEOUT = 1
guard.env["STUB_ROWS"] = "no answer"
try:
    said = guard.read_sql("select 'LEAFDAM_ROWS'")
except RuntimeError as error:
    said = str(error)
checks.check("read-only SQL that gets no answer in time fails", said == "supabase db query gave no answer within 1 seconds", said)

code, output, calls = hosted("migrations", SUPABASE_ACCESS_TOKEN="inherited-token", SUPABASE_DB_PASSWORD="inherited-password",
                             SUPABASE_YES="1", SUPABASE_PROJECT_ID="zzzzzzzzzzzzzzzzzzzz")
checks.check("the CLI gets the file's token, password and project, not the caller's environment",
             code == 0 and [call["env"] for call in calls] == [{"SUPABASE_ACCESS_TOKEN": TOKEN, "SUPABASE_DB_PASSWORD": PASSWORD,
                                                                 "SUPABASE_PROJECT_ID": REF}], output[:200])
quoted = f'# deploy\nexport SUPABASE_ACCESS_TOKEN="{TOKEN}"\n  SUPABASE_PROJECT_REF = \'{REF}\'\nSUPABASE_DB_PASSWORD={PASSWORD}\nOTHER=x\n'
code, output, calls = hosted("migrations", file=credentials(quoted))
checks.check("quotes, export, comments and other names in the file are understood",
             code == 0 and calls[0]["env"]["SUPABASE_ACCESS_TOKEN"] == TOKEN and without_workdir(calls) == [f"db push --remote={REF} --dry-run"])
filled = template
for name, value in zip(supabase_hosted.NAMES, (TOKEN, REF, PASSWORD)):
    filled = filled.replace(f"{name}=", f"{name}={value}")
code, output, calls = hosted("migrations", file=credentials(filled))
checks.check("the documented template filled in, its comments kept, gives the three values",
             code == 0 and calls[0]["env"] == {"SUPABASE_ACCESS_TOKEN": TOKEN, "SUPABASE_DB_PASSWORD": PASSWORD, "SUPABASE_PROJECT_ID": REF},
             f"exit {code}")
commented = f"SUPABASE_ACCESS_TOKEN={TOKEN}#1  # a # inside a word stays\nSUPABASE_PROJECT_REF={REF}\t# ref\nSUPABASE_DB_PASSWORD='{PASSWORD} # x' # quoted\n"
code, output, calls = hosted("migrations", file=credentials(commented))
checks.check("a comment starts at a # after whitespace, outside quotes",
             code == 0 and calls[0]["env"] == {"SUPABASE_ACCESS_TOKEN": TOKEN + "#1", "SUPABASE_DB_PASSWORD": PASSWORD + " # x",
                                                "SUPABASE_PROJECT_ID": REF}, f"exit {code}")

code, output, calls = hosted("preflight")
checks.check("preflight runs no CLI command against the project and names the project and the settings",
             code == 0 and calls == [] and "3 values present" in output and "enable_confirmations = true" in output, output[:300])
(tmp / "no-certificates").mkdir()
(tmp / "no-certificates.pem").write_text("")
no_certificates = {"SSL_CERT_FILE": str(tmp / "no-certificates.pem"), "SSL_CERT_DIR": str(tmp / "no-certificates")}
refused("preflight: a Python without CA certificates is refused", hosted("preflight", **no_certificates), "no CA certificates")
refused("smoke --apply on the hosted URL: a Python without CA certificates is refused before the keys are read",
        hosted("smoke", "--apply", **no_certificates), "no CA certificates")
code, output, calls = hosted("link")
checks.check("link: supabase link <ref>", code == 0 and without_workdir(calls) == [f"link {REF}"], str(without_workdir(calls)))

code, output, calls = hosted("link", STUB_FAIL=f"link {REF}")
checks.check("a failed step names the command without the project ref", code == 1 and "supabase link [redacted] failed" in output, output[-200:])

code, output, calls = hosted("migrations")
checks.check("migrations: only the dry run, without --yes", code == 0 and without_workdir(calls) == [f"db push --remote={REF} --dry-run"]
             and "nothing was changed" in output, str(without_workdir(calls)))
code, output, calls = hosted("migrations", "--apply")
checks.check("migrations --apply: dry run, then push --yes, then the migration list",
             code == 0 and without_workdir(calls) == [f"db push --remote={REF} --dry-run", f"db push --remote={REF} --yes",
                                               f"migration list --remote={REF}"], str(without_workdir(calls)))
code, output, calls = hosted("migrations", "--apply", STUB_FAIL="db push")
checks.check("migrations --apply: a failed dry run stops before the push", code == 1 and len(calls) == 1, f"exit {code} {without_workdir(calls)}")

code, output, calls = hosted("function")
checks.check("function: nothing runs without --apply", code == 0 and calls == [] and "nothing was changed" in output)
code, output, calls = hosted("function", "--apply")
checks.check("function --apply: deploys delete-account only, without the platform JWT check",
             code == 0 and without_workdir(calls) == [f"functions deploy delete-account --remote={REF} --no-verify-jwt --yes"], str(without_workdir(calls)))

allowed = {"project_id": "leafdam",
           "auth": {"enable_signup": True, "enable_anonymous_sign_ins": False, "minimum_password_length": 6, "jwt_expiry": 3600,
                    "enable_refresh_token_rotation": True, "refresh_token_reuse_interval": 10, "email": {"enable_confirmations": True}},
           "storage": {"s3_protocol": {"enabled": False}}}
DIFF, PUSH = f"config diff --remote={REF} --output-format json", f"config push --remote={REF} --yes"
code, output, calls = hosted("config")
pushed = calls[0].get("config", "") if calls else ""
checks.check("config: only config diff, from a directory of its own", code == 0 and without_workdir(calls) == [DIFF]
             and calls[0]["args"][-1] != str(ROOT), str(without_workdir(calls)))
checks.check("config: names the allow-listed setting that differs with both values, and the other one by name only",
             "storage.s3_protocol.enabled: true on the project, false here" in output and "auth.site_url" in output
             and "127.0.0.1" not in output and "localhost" not in output and "nothing was changed" in output, output[:300])
checks.check("config: the settings are exactly the allow-listed ones with the values of supabase/config.toml",
             pushed != "" and tomllib.loads(pushed) == allowed, pushed)
checks.check("config: no local-only value (127.0.0.1, localhost, Mailpit, env())",
             pushed != "" and not re.search(r"127\.0\.0\.1|localhost|10\.0\.2\.2|mailpit|inbucket|site_url|redirect|smtp|env\(", pushed, re.I))
code, output, calls = hosted("config", "--apply")
checks.check("config --apply: an allow-listed setting differs and an undeclared one holds a local address: diff, push --yes, diff again",
             code == 0 and without_workdir(calls) == [DIFF, PUSH, DIFF] and [call.get("config") for call in calls] == [pushed] * 3,
             f"exit {code} {without_workdir(calls)} {output[:200]}")
code, output, calls = hosted("config", "--apply", STUB_DIFF=report(SITE_URL_UNDECLARED))
checks.check("config --apply: a project that already has the settings is not pushed to",
             code == 0 and without_workdir(calls) == [DIFF] and "already has the settings" in output, f"exit {code} {without_workdir(calls)}")
code, output, calls = hosted("config", "--apply", STUB_DIFF_AFTER_PUSH=report(S3_DIFFERS))
checks.check("config --apply: a setting that still differs after the push fails the step",
             code == 1 and "still differs in: storage.s3_protocol.enabled" in output, f"exit {code} {output[:200]}")
code, output, calls = hosted("config", "--apply", STUB_DIFF_AFTER_PUSH="not the report")
checks.check("config --apply: a report that cannot be read after the push fails the step and does not say that nothing was pushed",
             code == 1 and without_workdir(calls) == [DIFF, PUSH, DIFF] and "the push ran" in output and "nothing is pushed" not in output,
             f"exit {code} {output[:200]}")
S3_UNDECLARED = setting("storage.s3_protocol.enabled", False, True, declared=False)
twice = json.loads(report(setting("auth.site_url", "http://127.0.0.1:3000", "https://leafdam.example"), SITE_URL_UNDECLARED))
for name, difference, saying in (
        ("a write of a local address to a setting outside the allow-list",
         report(S3_DIFFERS, setting("auth.site_url", "http://127.0.0.1:3000", "https://leafdam.example")), "would also write auth.site_url"),
        ("a write to any other setting", report(setting("auth.email.max_frequency", "1s", "1m0s")), "would also write auth.email.max_frequency"),
        ("an allow-listed setting that the CLI would not write", report(S3_UNDECLARED), "does not see storage.s3_protocol.enabled as declared"),
        ("a setting reported twice, as written and as left alone", json.dumps(twice), "did not give the report"),
        ("a report whose changes are not a list", json.dumps(twice | {"changes": {}}), "did not give the report"),
        ("a difference that is not the JSON report", "storage.s3_protocol.enabled [update]\n  local:  false\n  remote: true\n", "did not give the report"),
        ("a report of another schema version", report(S3_DIFFERS, version=2), "did not give the report"),
        ("a report in which auth was not compared", report(S3_DIFFERS, compared=("api", "storage")), "did not give the report")):
    code, output, calls = hosted("config", "--apply", STUB_DIFF=difference)
    checks.check(f"config --apply: {name} is refused and nothing is pushed",
                 code == 2 and without_workdir(calls) == [DIFF] and saying in output, f"exit {code} {without_workdir(calls)} {output[:200]}")


class ManagementApi(http.server.BaseHTTPRequestHandler):
    """Stands in for the Supabase Management API on 127.0.0.1: serves `settings` as the project's
    configuration, applies a write of storage's S3 protocol setting to it and records every request."""
    settings, requests = {}, []

    def answer(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode()
        self.requests.append((self.command, self.path, json.loads(body) if body else None))
        status, payload = 200, body or "{}"
        if self.command == "GET" and self.path.endswith("/config"):
            payload = json.dumps({"data": {"type": "project_config", "id": REF, "attributes": self.settings}})
        elif self.command == "GET" and self.path.endswith("/billing/addons"):
            payload = json.dumps({"selected_addons": [], "available_addons": []})
        elif self.command == "PATCH" and self.path.endswith("/config/storage"):
            self.settings["storage"]["features"]["s3_protocol"]["enabled"] = json.loads(body)["features"]["s3Protocol"]["enabled"]
        elif self.command in ("GET", "CONNECT"):
            status, payload = 404, json.dumps({"message": "not served"})
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload.encode())))
        self.end_headers()
        self.wfile.write(payload.encode())

    do_GET = do_POST = do_PATCH = do_PUT = do_DELETE = do_CONNECT = answer

    def log_message(self, *args):
        pass


def new_project_settings():
    """An example of the `attributes` in the answer to GET /v2/projects/<ref>/config for a new
    project, made up from Supabase's documented defaults. No value comes from a real project."""
    return {
        "database": {"major_version": 17, "ssl_enforced": False, "postgres_settings": {},
                     "network_restrictions": {"entitlement": "allowed", "status": "applied",
                                              "allowed_cidrs": [{"address": "0.0.0.0/0", "type": "v4"}, {"address": "::/0", "type": "v6"}]}},
        "pooler": {"pool_mode": "transaction", "ignore_startup_parameters": "", "server_idle_timeout": 600, "server_lifetime": 3600,
                   "query_wait_timeout": 120, "reserve_pool_size": 0, "default_pool_size": 15, "max_client_conn": 200},
        "auth": {"site_url": "http://localhost:3000", "uri_allow_list": "", "jwt_exp": 3600, "refresh_token_rotation_enabled": True,
                 "security_refresh_token_reuse_interval": 10, "disable_signup": False, "external_anonymous_users_enabled": False,
                 "password_min_length": 6, "external_email_enabled": True, "mailer_autoconfirm": False, "smtp_max_frequency": 60,
                 "rate_limit_email_sent": 2, "sms_autoconfirm": False},
        "api": {"db_schema": "public,graphql_public", "db_extra_search_path": "public,extensions", "max_rows": 1000,
                "db_pool_acquisition_timeout": 10, "db_pool_max_lifetime": 1800, "db_pool_max_idletime": 30, "db_pool": None},
        "realtime": {"private_only": False, "max_concurrent_users": 200, "max_events_per_second": 100, "max_bytes_per_second": 100000,
                     "max_channels_per_client": 100, "max_joins_per_second": 100, "max_presence_events_per_second": 1000,
                     "max_payload_size_in_kb": 3000, "presence_enabled": False, "suspend": False, "connection_pool": 2,
                     "postgres_changes_pool": None},
        "storage": {"file_size_limit": 52428800, "upstream_target": "main", "migration_version": None,
                    "features": {"image_transformation": {"enabled": False}, "s3_protocol": {"enabled": True}, "purge_cache": {"enabled": False},
                                 "iceberg_catalog": {"enabled": False, "max_namespaces": 0, "max_tables": 0, "max_catalogs": 0},
                                 "vector_buckets": {"enabled": False, "max_buckets": 0, "max_indexes": 0}},
                    "capabilities": {"list_v2": True, "iceberg_catalog": False, "object_versioning": False}}}


api = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ManagementApi)
threading.Thread(target=api.serve_forever, daemon=True).start()
api_url = f"http://127.0.0.1:{api.server_port}"
(tmp / "profile.yaml").write_text(f"name: leafdam-test\napi_url: {api_url}\ndashboard_url: {api_url}/dashboard\nproject_host: localhost\n")


outside_hosts = set()


def installed_cli(*args, settings=None):
    """A config step run by the installed CLI against the stand-in API; returns (exit code, output, writes)."""
    if settings is not None:
        ManagementApi.settings = settings
    del ManagementApi.requests[:]
    code, output, _ = hosted("config", *args, STUB_API=api_url, STUB_PROFILE=str(tmp / "profile.yaml"))
    outside_hosts.update(path for method, path, _ in ManagementApi.requests if method == "CONNECT")
    return code, output, [request for request in ManagementApi.requests if request[0] not in ("GET", "CONNECT")]


code, output, writes = installed_cli(settings=new_project_settings())
checks.check("installed CLI, a new project: config names the storage setting as the only one to push and writes nothing",
             code == 0 and "storage.s3_protocol.enabled: true on the project, false here" in output and output.count(" on the project, ") == 1
             and "auth.site_url" in output and writes == [], f"exit {code} {writes} {output[:300]}")
code, output, writes = installed_cli("--apply")
checks.check("installed CLI, a new project: config --apply writes the storage setting and nothing else",
             code == 0 and writes == [("PATCH", f"/v1/projects/{REF}/config/storage", {"features": {"s3Protocol": {"enabled": False}}})]
             and ManagementApi.settings["auth"]["site_url"] == "http://localhost:3000", f"exit {code} {writes} {output[-300:]}")
code, output, writes = installed_cli("--apply")
checks.check("installed CLI: a second config --apply writes nothing", code == 0 and writes == [] and "already has the settings" in output,
             f"exit {code} {writes} {output[-300:]}")
other_auth = new_project_settings()
other_auth["auth"] |= {"password_min_length": 8, "mailer_autoconfirm": True}
code, output, writes = installed_cli(settings=other_auth)
checks.check("installed CLI: auth settings that differ on the project are named with both values",
             code == 0 and "auth.minimum_password_length: 8 on the project, 6 here" in output
             and "auth.email.enable_confirmations: false on the project, true here" in output and writes == [], f"exit {code} {output[:400]}")
checks.check("installed CLI: it asked for no Supabase host but the stand-in (other hosts it tried were refused)",
             not any("supabase" in host for host in outside_hosts), str(sorted(outside_hosts)))
api.shutdown()

code, output, calls = hosted("secrets")
checks.check("secrets: nothing runs without --apply", code == 0 and calls == [])
code, output, calls = hosted("secrets", "--apply")
files = [call["files"] for call in calls]
secret = re.fullmatch(r"WITHDRAWAL_SWEEP_SECRET=([0-9a-f]{64})\n", files[0].get("--env-file", {}).get("text", "")) if calls else None
checks.need("secrets --apply: the function gets a new 64-digit sweep secret from a file of mode 600",
            code == 0 and secret is not None and files[0]["--env-file"]["mode"] == 0o600, output[:200])
secret = secret.group(1)
checks.check("secrets --apply: the database gets the same secret and the function's URL, from a file of mode 600",
             files[1].get("--file") == {"text": f"select private.configure_withdrawal_sweep('https://{REF}.supabase.co/functions/v1/"
                                                f"delete-account', '{secret}');\n", "mode": 0o600})
checks.check("secrets --apply: secrets set, then db query, both with --yes for this project",
             [re.sub(r"(--env-file|--file) \S+", r"\1 <file>", c) for c in without_workdir(calls)]
             == [f"secrets set --env-file <file> --remote={REF} --yes", f"db query --file <file> --remote={REF} --yes"], str(without_workdir(calls)))
checks.check("secrets --apply: the secret is in no command line and no output, and its files are gone",
             all(secret not in " ".join(call["args"]) for call in calls) and secret not in output
             and not any(pathlib.Path(call["args"][i + 1]).exists() for call in calls for i, a in enumerate(call["args"])
                         if a in ("--env-file", "--file")))
again = hosted("secrets", "--apply")[2]
checks.check("secrets --apply again: a new secret replaces the old one", secret not in again[0]["files"]["--env-file"]["text"])

code, output, calls = hosted("sweep-check")
checks.check("sweep-check: nothing runs without --apply", code == 0 and calls == [])
code, output, calls = hosted("sweep-check", "--apply")
checks.check("sweep-check --apply: a forced sweep, then the answer to that request is read read-only",
             code == 0 and "SWEEP_OK" in output and len(calls) == 2 and "private.sweep_withdrawals(true)" in without_workdir(calls)[0]
             and without_workdir(calls)[0].endswith(f"--remote={REF} --yes") and "where id = 41 " in without_workdir(calls)[1]
             and "--read-only" in calls[1]["args"] and "--yes" not in calls[1]["args"], f"exit {code} {without_workdir(calls)}")
code, output, calls = hosted("sweep-check", "--apply", STUB_SWEEP="SWEEP_FAILED 401 unauthorized")
checks.check("sweep-check --apply: an answer other than 200 fails", code == 1 and "SWEEP_FAILED" in output, f"exit {code}")
code, output, calls = hosted("sweep-check", "--apply", STUB_REQUEST="")
checks.check("sweep-check --apply: a sweep that is not configured fails without waiting for an answer",
             code == 1 and len(calls) == 1 and "not configured" in output, f"exit {code} {output[:200]}")

backups = tmp / "backups"
code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(backups))
made = sorted(backups.iterdir()) if backups.is_dir() else []
checks.check("backup: schema dump, data dump without the auth audit log, the foreign keys read-only, photo download for the one account in it",
             code == 0 and [re.sub(r" /\S+", " <path>", re.sub(r"db query .* --read-only", "db query <sql> --read-only", c, flags=re.S))
                            for c in without_workdir(calls)]
             == [f"db dump --file <path> --remote={REF}", f"db dump --data-only --use-copy --exclude auth.audit_log_entries --remote={REF}",
                 f"db query <sql> --read-only --remote={REF}",
                 f"storage cp --recursive ss:///growth-photos/u1/ <path> --experimental --remote={REF}"], f"exit {code} {without_workdir(calls)} {output[:200]}")
photos = {path.relative_to(made[0] / "storage" / "growth-photos").as_posix() for path in made[0].rglob("*") if path.is_file()
          and "storage" in path.parts} if made else set()
checks.check("backup: one finished backup with the photos of the account's rows and no other file of its folder, directories 700 and files 600",
             len(made) == 1 and photos == {"u1/p1", "u1/w2"}
             and {stat.S_IMODE(p.stat().st_mode) for p in [backups, made[0], *made[0].rglob("*")] if p.is_dir()} == {0o700}
             and {stat.S_IMODE(p.stat().st_mode) for p in made[0].rglob("*") if p.is_file()} == {0o600}, f"{made} {photos}")
rows = [line for line in (made[0] / "data.sql").read_text().split("\n") if "\t" in line] if made else []
checks.check("backup: the withdrawn account's user, session, plant, record, photo rows and uploads are left out, and the claim of its session",
             not {"w2\tb@leafdam.test", "s2\tw2", "s2\tc2", "p9\tw2\tstuckyi", "r9\tw2\tp9", "o2\tgrowth-photos\tw2/p1\tw2",
                  "o4\tgrowth-photos\tu1/px\tw2", "m2\tgrowth-photos\tw2/p6\t\\N", "m3\tother-bucket\tx/y\tw2"} & set(rows)
             and "left out 1 accounts" in output, f"{rows} {output[:200]}")
checks.check("backup: the other account keeps every row, also its plant, record and photo that carry the withdrawn account's id",
             rows == ["u1\ta@leafdam.test", "s1\tu1", "s1\tc1", "w2\tu1\tmonstera", "w2\tu1\tw2",
                      "o1\tgrowth-photos\tu1/p1\tu1", "o3\tgrowth-photos\tu1/w2\t\\N", "m1\tgrowth-photos\tu1/p5\t\\N"], str(rows))
code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / "backups-incomplete"), STUB_NO_PHOTOS="1")
checks.check("backup: a photo of the dump that was not downloaded fails and leaves no backup",
             code == 1 and list((tmp / "backups-incomplete").iterdir()) == [], f"exit {code} {output[:200]}")
code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / "backups-unknown"), STUB_NO_WITHDRAWALS="1")
checks.check("backup: a dump without private.withdrawals fails and leaves no backup",
             code == 1 and list((tmp / "backups-unknown").iterdir()) == [] and "private" in output, f"exit {code} {output[:200]}")
for answer in ("none", "partial"):
    code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / f"backups-keys-{answer}"), STUB_FOREIGN_KEYS=answer)
    checks.check(f"backup: foreign keys that could not be read ({answer} of them answered) fail and leave no backup",
                 code == 1 and list((tmp / f"backups-keys-{answer}").iterdir()) == [] and "foreign keys" in output, f"exit {code} {output[:200]}")

used = {}
for step in ("link", "migrations", "function", "config", "secrets", "sweep-check"):
    for call in hosted(step, "--apply")[2]:
        words = [arg for arg in call["args"] if not arg.startswith("-")][:2]
        command = tuple(words[:1] if words[0] == "link" else words)
        used.setdefault(command, set()).update(arg.split("=")[0] for arg in call["args"] if arg.startswith("--"))
for call in run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / "backups-flags"))[2] + \
        hosted("smoke", "--apply", STUB_API_KEYS="[]")[2]:
    words = [arg for arg in call["args"] if not arg.startswith("-")][:2]
    used.setdefault(tuple(words), set()).update(arg.split("=")[0] for arg in call["args"] if arg.startswith("--"))
unknown = []
for command, flags in sorted(used.items()):
    help_text = subprocess.run([REAL_CLI, *command, "--help"], capture_output=True, text=True)
    listed = set(re.findall(r"(?m)^\s+(--[a-z-]+)", help_text.stdout))
    unknown += [f"{' '.join(command)} {flag}" for flag in sorted(flags - listed)] if help_text.returncode == 0 else [f"{' '.join(command)} (no such command)"]
checks.check(f"the installed CLI has every command and flag the steps use ({len(used)} commands)", len(used) == 11 and unknown == [], str(unknown))
settings = tmp / "settings"
(settings / "supabase").mkdir(parents=True)
(settings / "supabase" / "config.toml").write_text(supabase_hosted.hosted_config())
loaded = subprocess.run([REAL_CLI, "status", "--workdir", str(settings)], capture_output=True, text=True)
checks.check("the installed CLI loads the generated settings without a config error or an unknown key",
             not re.search(r"CliConfig|does not recognize|Invalid ", loaded.stdout + loaded.stderr), (loaded.stdout + loaded.stderr)[:300])

listing = [{"name": "anon", "type": "legacy", "api_key": "legacy-anon"}, {"name": "service_role", "type": "legacy", "api_key": "legacy-service"},
           {"name": "default", "type": "publishable", "api_key": "sb_publishable_x"}, {"name": "default", "type": "secret", "api_key": "sb_secret_x"}]
checks.check("the smoke test takes the default publishable and secret keys, from a list or an envelope",
             client_and_service_keys(json.dumps(listing)) == ("sb_publishable_x", "sb_secret_x")
             and client_and_service_keys(json.dumps({"keys": listing, "target": {}})) == ("sb_publishable_x", "sb_secret_x"))
checks.check("else the legacy anon and service_role keys", client_and_service_keys(json.dumps(listing[:2])) == ("legacy-anon", "legacy-service"))
code, output, calls = hosted("smoke", "--apply", STUB_API_KEYS="[]")
checks.check("smoke --apply: without keys from the project it fails before any request", code == 1 and len(calls) == 1, f"exit {code} {output[:200]}")
refused("smoke --apply: an API URL that is neither the project's nor a local stack's is refused before the keys are read",
        hosted("smoke", "--apply", LEAFDAM_SMOKE_LOCAL_STACK_URL="https://elsewhere.example"), "only name a local stack")

if os.environ.get("SUPABASE_WORKDIR"):
    stack = LocalStack()
    keys = json.dumps({"keys": [{"name": "default", "type": "publishable", "api_key": stack.env["PUBLISHABLE_KEY"]},
                                {"name": "default", "type": "secret", "api_key": stack.env["SECRET_KEY"]}]})
    API_KEYS, ROWS = f"projects api-keys --remote={REF} --reveal --output-format json", f"db query <sql> --remote={REF} --read-only"

    def smoke(rows, *flags):
        code, output, calls = hosted("smoke", "--apply", *flags, STUB_API_KEYS=keys, STUB_ROWS=rows, STUB_STACK=str(stack.workdir),
                                     LEAFDAM_SMOKE_LOCAL_STACK_URL=stack.env["API_URL"])
        return code, output, [re.sub(r"db query .* --remote", "db query <sql> --remote", call, flags=re.S) for call in without_workdir(calls)]

    def table_select(change):
        stack.sql(f"{change} select on all tables in schema public {'from' if change == 'revoke' else 'to'} service_role", user="supabase_admin")

    table_select("revoke")
    try:
        code, output, calls = smoke("local")
        checks.check("smoke --apply, the service role may not SELECT from the tables: the stack's rows are counted with read-only SQL and it passes",
                     code == 0 and "ALL PASS" in output and "PASS no row of A is left in any table" in output and calls == [API_KEYS, ROWS, ROWS]
                     and stack.env["SECRET_KEY"] not in output and stack.env["PUBLISHABLE_KEY"] not in output, f"exit {code} {calls} {output[-400:]}")
        for answer, reason in (("denied", "permission denied"), ("partial", "is not complete")):
            code, output, calls = smoke(answer, "--expect-empty")
            unread = [line for line in output.splitlines() if line.startswith("FAIL") and "[not verified: " in line and reason in line]
            checks.check(f"smoke --apply, a count that cannot be read ({answer}): the three row checks fail as not verified, with the reason",
                         code == 1 and len(unread) == 3 and "rows left" not in output, f"exit {code} {output[-600:]}")
        code, output, calls = smoke("left", "--expect-empty")
        left = [line for line in output.splitlines()
                if line.startswith("FAIL") and "rows left: {'public.plants': 1, 'public.growth_records': 1, 'public.growth_photos': 1}" in line]
        checks.check("smoke --apply, rows that are left: the two row checks fail and name the tables",
                     code == 1 and len(left) == 2 and "not verified" not in output, f"exit {code} {output[-600:]}")
    finally:
        table_select("grant")
else:
    print("SKIP smoke --apply against a local stack (set SUPABASE_WORKDIR to a running stack)")

everything = "\n".join(every_output)
checks.check(f"none of the {len(every_output)} runs printed the token, the database password or the project ref",
             TOKEN not in everything and PASSWORD not in everything and REF not in everything)
checks.check("where the CLI echoed them the output says [redacted]", "stub saw token [redacted] and password [redacted] for project [redacted]" in everything)

shutil.rmtree(tmp, ignore_errors=True)
sys.exit(checks.finish())
