#!/usr/bin/env python3
"""Checks scripts/supabase_hosted.py and the hosted path of scripts/supabase_backup.py without a
hosted project: a stub stands in for the Supabase CLI, records what it is asked to run and echoes
the credentials it was given, and a made-up credentials file stands in for the real one.

* A missing or readable-by-others credentials file, a missing value and a malformed project ref
  stop every step before the CLI runs; so do destructive and unknown steps and CLI commands.
  The credentials template of docs/supabase-hosted.md is refused until it is filled in.
* Only the credentials file feeds the CLI, whatever the caller's environment holds.
* Each step runs exactly its commands, changes nothing without --apply, and prints no credential.
* The settings pushed are the allow-listed ones, with no local-only value.
* Every flag the steps pass exists in the installed CLI (its --help), and the CLI loads the
  generated settings file.
* With SUPABASE_WORKDIR set to a running local stack, the smoke step runs for real against it.

Prints one line per check and exits 1 if any check failed. Needs the Supabase CLI 3.
"""
import json
import os
import pathlib
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import tomllib

import supabase_hosted
from supabase_smoke import Checks, LocalStack, client_and_service_keys

ROOT = pathlib.Path(__file__).resolve().parent.parent
TOKEN, REF, PASSWORD = "sbp_stub_token_0123456789abcdef", "abcdefghijklmnopqrst", "stub-db-pass-Zx9!"
checks = Checks()
tmp = pathlib.Path(tempfile.mkdtemp(prefix="leafdam-hosted-test-"))
log = tmp / "calls.jsonl"

STUB = r'''#!/usr/bin/env python3
import json, os, pathlib, stat, sys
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
if words[:2] == ["projects", "api-keys"]:
    print(os.environ.get("STUB_API_KEYS", "[]"))
elif words[:2] == ["config", "diff"]:
    print(os.environ.get("STUB_DIFF", "auth.jwt_expiry: 3600 (no difference)"))
elif words[:2] == ["db", "query"] and "--read-only" in args:
    print(json.dumps({"rows": [{"sweep": os.environ.get("STUB_SWEEP", "SWEEP_OK 200 {\"finished\":0,\"pending\":0}")}]}))
elif words[:2] == ["db", "query"] and "sweep_withdrawals(true)" in " ".join(args):
    print(json.dumps({"rows": [{"request": os.environ.get("STUB_REQUEST", "SWEEP_REQUEST 41")}]}))
elif words[:2] == ["db", "dump"] and "--data-only" in args:
    print('COPY "auth"."users" ("id", "email") FROM stdin;\nu1\ta@leafdam.test\nw2\tb@leafdam.test\n\\.')
    if os.environ.get("STUB_NO_WITHDRAWALS") != "1":
        print('COPY "private"."withdrawals" ("user_id", "started_at") FROM stdin;\nw2\t2026-12-01\n\\.')
    print('COPY "storage"."objects" ("id", "bucket_id", "name") FROM stdin;\no1\tgrowth-photos\tu1/p1\no2\tgrowth-photos\tw2/p1\n\\.')
elif words[:2] == ["db", "dump"]:
    pathlib.Path(args[args.index("--file") + 1]).write_text("-- schema\n")
elif words[:2] == ["storage", "cp"] and os.environ.get("STUB_NO_PHOTOS") != "1":
    photo = pathlib.Path(words[3]) / words[2].rstrip("/").rsplit("/", 1)[1] / "p1"
    photo.parent.mkdir(parents=True)
    photo.write_bytes(b"photo")
echo = ("stub saw token " + os.environ.get("SUPABASE_ACCESS_TOKEN", "") + " and password " + os.environ.get("SUPABASE_DB_PASSWORD", "")
        + " for project " + os.environ.get("SUPABASE_PROJECT_ID", ""))
print(echo, file=sys.stderr)
if words[:2] in (["db", "push"], ["functions", "deploy"], ["config", "diff"]):
    print(echo)
sys.exit(1 if " ".join(words[:2]) == os.environ.get("STUB_FAIL") else 0)
'''
stub = tmp / "supabase"
stub.write_text(STUB)
stub.chmod(0o755)
REAL_CLI = supabase_hosted.supabase_bin()
os.environ["SUPABASE_BIN"], os.environ["STUB_LOG"] = str(stub), str(log)
every_output = []


def credentials(text, mode=0o600):
    path = tmp / "credentials"
    path.write_text(text)
    path.chmod(mode)
    return path


GOOD = f"SUPABASE_ACCESS_TOKEN={TOKEN}\nSUPABASE_PROJECT_REF={REF}\nSUPABASE_DB_PASSWORD={PASSWORD}\n"


def run(script, *args, file=None, **env):
    log.write_text("")
    environment = {k: v for k, v in os.environ.items() if not k.startswith(("SUPABASE_", "LEAFDAM_", "STUB_"))}
    environment |= {"SUPABASE_BIN": str(stub), "STUB_LOG": str(log),
                    "LEAFDAM_HOSTED_ENV_FILE": str(file or credentials(GOOD))} | env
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
code, output, calls = hosted("config")
pushed = calls[0].get("config", "") if calls else ""
checks.check("config: only config diff, from a directory of its own", code == 0 and without_workdir(calls) == [f"config diff --remote={REF}"]
             and calls[0]["args"][-1] != str(ROOT), str(without_workdir(calls)))
checks.check("config: the settings are exactly the allow-listed ones with the values of supabase/config.toml",
             pushed != "" and tomllib.loads(pushed) == allowed, pushed)
checks.check("config: no local-only value (127.0.0.1, localhost, Mailpit, env())",
             pushed != "" and not re.search(r"127\.0\.0\.1|localhost|10\.0\.2\.2|mailpit|inbucket|site_url|redirect|smtp|env\(", pushed, re.I))
code, output, calls = hosted("config", "--apply")
checks.check("config --apply: diff, then push --yes with the same settings",
             code == 0 and without_workdir(calls) == [f"config diff --remote={REF}", f"config push --remote={REF} --yes"]
             and [call.get("config") for call in calls] == [pushed, pushed], str(without_workdir(calls)))
refused_push = hosted("config", "--apply", STUB_DIFF='auth.site_url: "https://app" -> "http://127.0.0.1:3000"')
checks.check("config --apply: a difference naming a local-only value is not pushed",
             refused_push[0] == 2 and without_workdir(refused_push[2]) == [f"config diff --remote={REF}"], str(without_workdir(refused_push[2])))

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
checks.check("backup: schema dump, data dump without the auth audit log, photo download for the one account in it, nothing else",
             code == 0 and [re.sub(r" /\S+", " <path>", c) for c in without_workdir(calls)]
             == [f"db dump --file <path> --remote={REF}", f"db dump --data-only --use-copy --exclude auth.audit_log_entries --remote={REF}",
                 f"storage cp --recursive ss:///growth-photos/u1/ <path> --experimental --remote={REF}"], f"exit {code} {without_workdir(calls)} {output[:200]}")
checks.check("backup: one finished backup with the photo, directories 700 and files 600",
             len(made) == 1 and (made[0] / "storage" / "growth-photos" / "u1" / "p1").read_bytes() == b"photo"
             and {stat.S_IMODE(p.stat().st_mode) for p in [backups, made[0], *made[0].rglob("*")] if p.is_dir()} == {0o700}
             and {stat.S_IMODE(p.stat().st_mode) for p in made[0].rglob("*") if p.is_file()} == {0o600}, str(made))
checks.check("backup: the account in private.withdrawals is left out, rows and photo",
             len(made) == 1 and "u1\ta@leafdam.test" in (made[0] / "data.sql").read_text() and "w2" not in (made[0] / "data.sql").read_text()
             and not (made[0] / "storage" / "growth-photos" / "w2").exists() and "left out 1 accounts" in output, output[:300])
code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / "backups-incomplete"), STUB_NO_PHOTOS="1")
checks.check("backup: a photo of the dump that was not downloaded fails and leaves no backup",
             code == 1 and list((tmp / "backups-incomplete").iterdir()) == [], f"exit {code} {output[:200]}")
code, output, calls = run("supabase_backup.py", "backup", LEAFDAM_BACKUP_DIR=str(tmp / "backups-unknown"), STUB_NO_WITHDRAWALS="1")
checks.check("backup: a dump without private.withdrawals fails and leaves no backup",
             code == 1 and list((tmp / "backups-unknown").iterdir()) == [] and "private" in output, f"exit {code} {output[:200]}")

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
checks.check("smoke --apply: without keys from the project it fails before any request", code == 1 and "required" in output, output[:200])
refused("smoke --apply: an API URL that is neither the project's nor a local stack's is refused before the keys are read",
        hosted("smoke", "--apply", LEAFDAM_SMOKE_LOCAL_STACK_URL="https://elsewhere.example"), "only name a local stack")

if os.environ.get("SUPABASE_WORKDIR"):
    stack = LocalStack()
    keys = json.dumps({"keys": [{"name": "default", "type": "publishable", "api_key": stack.env["PUBLISHABLE_KEY"]},
                                {"name": "default", "type": "secret", "api_key": stack.env["SECRET_KEY"]}]})
    code, output, calls = hosted("smoke", "--apply", STUB_API_KEYS=keys, LEAFDAM_SMOKE_LOCAL_STACK_URL=stack.env["API_URL"])
    checks.check("smoke --apply: the keys go from `projects api-keys --reveal` to the smoke test, which passes on the local stack",
                 code == 0 and "ALL PASS" in output and without_workdir(calls) == [f"projects api-keys --remote={REF} --reveal --output-format json"]
                 and stack.env["SECRET_KEY"] not in output and stack.env["PUBLISHABLE_KEY"] not in output, output[-300:])
else:
    print("SKIP smoke --apply against a local stack (set SUPABASE_WORKDIR to a running stack)")

everything = "\n".join(every_output)
checks.check(f"none of the {len(every_output)} runs printed the token, the database password or the project ref",
             TOKEN not in everything and PASSWORD not in everything and REF not in everything)
checks.check("where the CLI echoed them the output says [redacted]", "stub saw token [redacted] and password [redacted] for project [redacted]" in everything)

shutil.rmtree(tmp, ignore_errors=True)
sys.exit(checks.finish())
