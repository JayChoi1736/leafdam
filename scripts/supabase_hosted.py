#!/usr/bin/env python3
"""Deploys Leafdam's server to its hosted Supabase project, one step at a time (docs/supabase-hosted.md).

  preflight    local checks only: CLI, credentials file, migrations, function, the settings to push
  link         makes the project this checkout's default target
  migrations   lists what a push would apply (dry run); with --apply also pushes it
  function     deploys the delete-account function (with --apply)
  config       shows which of the settings the app relies on differ on the project; with --apply pushes those
  secrets      gives the function and the database a new sweep secret and schedules the sweep (with --apply)
  sweep-check  has the database call the function once and reports the answer (with --apply)
  smoke        scripts/supabase_smoke.py against the project, with throwaway accounts (with --apply)

Every step can run again. Without --apply a step changes nothing on the project: it shows what it
would do, read-only where the CLI can.

Credentials come only from the file .env-leafdam-supabase beside the repository's main checkout
(SUPABASE_ACCESS_TOKEN, SUPABASE_PROJECT_REF, SUPABASE_DB_PASSWORD; mode 600), never from the
environment or the command line. A missing value stops every step. Values are never printed. Only
the commands this script needs reach the CLI; db reset, deleting a project, a function, a secret
or an object, pruning and history repair are refused.

Needs Python 3.11 or later and the Supabase CLI 3 (SUPABASE_BIN, else `supabase`, else
~/.local/bin/supabase).
"""
import argparse
import json
import os
import pathlib
import re
import secrets
import shutil
import ssl
import stat
import subprocess
import sys
import tempfile
import time
import tomllib

import supabase_smoke

ROOT = pathlib.Path(__file__).resolve().parent.parent
NAMES = ("SUPABASE_ACCESS_TOKEN", "SUPABASE_PROJECT_REF", "SUPABASE_DB_PASSWORD")
FUNCTION = "delete-account"
SQL_TIMEOUT = 120

HOSTED_SETTINGS = {
    "auth": ("enable_signup", "enable_anonymous_sign_ins", "minimum_password_length", "jwt_expiry",
             "enable_refresh_token_rotation", "refresh_token_reuse_interval"),
    "auth.email": ("enable_confirmations",),
    "storage.s3_protocol": ("enabled",),
}
LOCAL_ONLY = re.compile(r"127\.0\.0\.1|localhost|10\.0\.2\.2|mailpit|inbucket|env\(", re.I)

ALLOWED = {("link",), ("db", "push"), ("db", "query"), ("db", "dump"), ("migration", "list"), ("functions", "deploy"),
           ("secrets", "set"), ("config", "diff"), ("config", "push"), ("projects", "api-keys"), ("storage", "cp")}
FORBIDDEN_FLAGS = {"--prune", "--include-all", "--include-seed", "--include-roles"}
DESTRUCTIVE_STEPS = {"reset", "db-reset", "delete", "project-delete", "projects-delete", "function-delete", "unset",
                     "secrets-unset", "prune", "repair", "unlink", "rm"}


class Refusal(Exception):
    """A step that must not run: credentials missing, a command outside the allowed set."""


def supabase_bin():
    return os.environ.get("SUPABASE_BIN") or shutil.which("supabase") or os.path.expanduser("~/.local/bin/supabase")


def credentials_file():
    """LEAFDAM_HOSTED_ENV_FILE, else .env-leafdam-supabase beside the main checkout (worktrees share it)."""
    if os.environ.get("LEAFDAM_HOSTED_ENV_FILE"):
        return pathlib.Path(os.environ["LEAFDAM_HOSTED_ENV_FILE"])
    common = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "--path-format=absolute", "--git-common-dir"],
                            capture_output=True, text=True)
    checkout = pathlib.Path(common.stdout.strip()).parent if common.returncode == 0 and common.stdout.strip() else ROOT
    return checkout.parent / ".env-leafdam-supabase"


class Credentials:
    """The three values of the credentials file. Refuses a file others can read, a line that is
    not NAME=value and a missing value."""

    VALUE = re.compile(r"""\s*(?:'(?P<single>[^']*)'|"(?P<double>[^"]*)"|(?P<bare>(?:[^\s#'"][^\s'"]*)?))(?P<comment>\s+#.*)?\s*""")

    def __init__(self, path):
        if not path.is_file():
            raise Refusal(f"credentials file not found: {path}")
        if stat.S_IMODE(path.stat().st_mode) & 0o077:
            raise Refusal(f"credentials file is readable by others; run: chmod 600 {path}")
        values = {}
        for line in path.read_text().splitlines():
            name = re.match(r"\s*(?:export\s+)?(\w+)\s*=", line)
            if name and name.group(1) in NAMES:
                value = self.VALUE.fullmatch(line, name.end())
                if not value:
                    raise Refusal(f"credentials file {path}: the {name.group(1)} line is not NAME=value; "
                                  "put a value with spaces or quotes in quotes, and a space before a # comment")
                values[name.group(1)] = value["single"] or value["double"] or value["bare"]
        missing = [name for name in NAMES if not values.get(name)]
        if missing:
            raise Refusal(f"credentials file {path} has no value for: {', '.join(missing)}")
        self.token, self.ref, self.password = (values[name] for name in NAMES)
        if not re.fullmatch(r"[a-z]{20}", self.ref):
            raise Refusal("SUPABASE_PROJECT_REF is not a project ref (20 lowercase letters)")


class Hosted:
    def __init__(self, credentials):
        self.ref = credentials.ref
        self.secrets = [credentials.token, credentials.password, credentials.ref]
        # Only the file feeds the CLI: a token, password, target or approval left in the caller's
        # environment (SUPABASE_YES counts as approval of every hosted change) is dropped.
        self.env = {name: value for name, value in os.environ.items() if not name.startswith("SUPABASE_")}
        self.env |= {"SUPABASE_ACCESS_TOKEN": credentials.token, "SUPABASE_DB_PASSWORD": credentials.password,
                     "SUPABASE_PROJECT_ID": credentials.ref}

    def redact(self, text):
        for secret in self.secrets:
            text = text.replace(secret, "[redacted]")
        return text

    def cli(self, *args, workdir=ROOT, quiet=False, timeout=None):
        """Runs one allowed CLI command and returns its standard output; prints what it wrote,
        redacted, unless quiet. Raises RuntimeError when the command fails or takes longer than
        timeout seconds."""
        words = tuple(arg for arg in args if not arg.startswith("-"))
        if words[:1] not in ALLOWED and words[:2] not in ALLOWED:
            raise Refusal(f"not a command this script runs on a hosted project: supabase {' '.join(words[:2])}")
        if FORBIDDEN_FLAGS & set(args):
            raise Refusal(f"refused flag: {', '.join(sorted(FORBIDDEN_FLAGS & set(args)))}")
        if words[:2] == ("storage", "cp") and not words[2].startswith("ss:///"):
            raise Refusal("storage cp only downloads from the project")
        try:
            done = subprocess.run([supabase_bin(), *args, "--workdir", str(workdir)], env=self.env, cwd=ROOT,
                                  capture_output=True, text=True, timeout=timeout)
        except subprocess.TimeoutExpired:
            raise RuntimeError(f"supabase {' '.join(words[:2])} gave no answer within {timeout} seconds") from None
        if not quiet:
            print(self.redact(done.stdout + done.stderr), end="", flush=True)
        if done.returncode != 0:
            said = done.stderr + (done.stdout if words[:2] == ("db", "query") else "")
            detail = f": {self.redact(said).strip()[-300:]}" if quiet else ""
            raise RuntimeError(f"supabase {' '.join(words[:2])} failed (exit {done.returncode}){detail}")
        return done.stdout

    def remote(self):
        return f"--remote={self.ref}"

    def read_sql(self, statement):
        return self.cli("db", "query", statement, self.remote(), "--read-only", quiet=True, timeout=SQL_TIMEOUT)


def hosted_config():
    local = tomllib.loads((ROOT / "supabase" / "config.toml").read_text())
    lines = [f'project_id = "{local["project_id"]}"']
    for section, names in HOSTED_SETTINGS.items():
        table = local
        for part in section.split("."):
            table = table[part]
        lines += ["", f"[{section}]"]
        for name in names:
            value = table[name]
            if not isinstance(value, (bool, int)):
                raise Refusal(f"{section}.{name} is not a boolean or a number; it cannot be a hosted setting")
            lines.append(f"{name} = {str(value).lower() if isinstance(value, bool) else value}")
    text = "\n".join(lines) + "\n"
    if LOCAL_ONLY.search(text):
        raise Refusal("the hosted settings contain a local-only value")
    return text


def private_file(directory, name, content):
    path = pathlib.Path(directory) / name
    path.touch(mode=0o600)
    path.write_text(content)
    return path


def has_ca_certificates():
    paths = ssl.get_default_verify_paths()
    directory = paths.capath if paths.capath and os.path.isdir(paths.capath) else None
    return ssl.create_default_context().cert_store_stats()["x509_ca"] > 0 or bool(directory and os.listdir(directory))


def preflight(hosted, apply):
    version = subprocess.run([supabase_bin(), "--version"], capture_output=True, text=True).stdout.strip()
    if not version.startswith("3."):
        raise Refusal(f"Supabase CLI 3 is required (found {version or 'none'}): the steps use --remote")
    if not has_ca_certificates():
        raise Refusal(f"{sys.executable} has no CA certificates, so the smoke step cannot verify the project's HTTPS "
                      "certificate; set SSL_CERT_FILE to a CA bundle (macOS: /etc/ssl/cert.pem) or use another Python")
    migrations = sorted(path.name for path in (ROOT / "supabase" / "migrations").glob("*.sql"))
    config = tomllib.loads((ROOT / "supabase" / "config.toml").read_text())
    if not (ROOT / "supabase" / "functions" / FUNCTION / "index.ts").is_file():
        raise Refusal(f"supabase/functions/{FUNCTION}/index.ts is missing")
    if config.get("functions", {}).get(FUNCTION, {}).get("verify_jwt") is not False:
        raise Refusal(f"supabase/config.toml must set verify_jwt = false for {FUNCTION} (the sweep secret is not a JWT)")
    print(f"CLI {version}; credentials: {len(NAMES)} values present")
    print(f"{len(migrations)} migrations, latest {migrations[-1]}")
    print(f"function {FUNCTION}, deployed without the platform JWT check")
    print("settings to push (step config):")
    print(hosted_config(), end="")


def link(hosted, apply):
    hosted.cli("link", hosted.ref)


def migrations(hosted, apply):
    hosted.cli("db", "push", hosted.remote(), "--dry-run")
    if apply:
        hosted.cli("db", "push", hosted.remote(), "--yes")
        hosted.cli("migration", "list", hosted.remote())


def function(hosted, apply):
    print(f"deploys supabase/functions/{FUNCTION} with --no-verify-jwt; no other function is touched")
    if apply:
        hosted.cli("functions", "deploy", FUNCTION, hosted.remote(), "--no-verify-jwt", "--yes")


def settings_to_push(report):
    """What `config push` would write, from the JSON of `config diff`: {setting: (project's value,
    this checkout's value)}. The CLI marks a setting the generated file does not declare as
    remote_only: it is not written and is only listed. Refuses a report it cannot read, a write
    outside HOSTED_SETTINGS and a setting of HOSTED_SETTINGS that the CLI sees as not declared."""
    allowed = {f"{section}.{name}" for section, names in HOSTED_SETTINGS.items() for name in names}
    try:
        difference = json.loads(report)
        compared = set(difference["scope"]["present"])
        changes = {".".join(change["path"]): change for change in difference["changes"]}
        pushed = {setting: (change.get("remote"), change["local"]) for setting, change in changes.items()
                  if not (change["class"] == "remote_only" and change["declared"] is False)}
        if (difference["schema_version"] != 1 or not {"auth", "storage"} <= compared
                or not isinstance(difference["changes"], list) or len(changes) != len(difference["changes"])):
            raise ValueError
    except (ValueError, KeyError, TypeError, AttributeError):
        raise Refusal("`supabase config diff` did not give the report this script reads (schema_version 1, with auth "
                      "and storage compared); nothing is pushed. Set the values 'preflight' lists in the dashboard instead "
                      "(docs/supabase-hosted.md)") from None
    unmanaged = sorted(set(pushed) - allowed)
    if unmanaged:
        raise Refusal(f"a push would also write {', '.join(unmanaged)}, which this script does not manage; nothing is pushed")
    left_alone = sorted(set(changes) - set(pushed))
    if allowed & set(left_alone):
        raise Refusal(f"the CLI does not see {', '.join(sorted(allowed & set(left_alone)))} as declared and would not write it; "
                      "nothing is pushed. Set the values 'preflight' lists in the dashboard instead (docs/supabase-hosted.md)")
    if left_alone:
        print(f"{len(left_alone)} settings this script does not manage differ from the CLI's defaults and stay as they are: "
              + ", ".join(left_alone))
    return pushed


def config(hosted, apply):
    with tempfile.TemporaryDirectory() as directory:
        (pathlib.Path(directory) / "supabase").mkdir()
        (pathlib.Path(directory) / "supabase" / "config.toml").write_text(hosted_config())

        def differing():
            return settings_to_push(hosted.cli("config", "diff", hosted.remote(), "--output-format", "json",
                                               workdir=directory, quiet=True))

        pushed = differing()
        for setting, (remote, local) in sorted(pushed.items()):
            print(f"{setting}: {json.dumps(remote)} on the project, {json.dumps(local)} here")
        if not pushed:
            print("the project already has the settings the app relies on")
        elif apply:
            hosted.cli("config", "push", hosted.remote(), "--yes", workdir=directory)
            try:
                still = differing()
            except Refusal:
                raise RuntimeError("the push ran, but the difference could not be read afterwards; run 'config' again") from None
            if still:
                raise RuntimeError(f"after the push the project still differs in: {', '.join(sorted(still))}")


def set_secrets(hosted, apply):
    url = f"https://{hosted.ref}.supabase.co/functions/v1/{FUNCTION}"
    print(f"sets WITHDRAWAL_SWEEP_SECRET for {FUNCTION}, stores it and the function's URL in Vault "
          "(leafdam_withdrawal_sweep_secret, leafdam_delete_account_url) and schedules the sweep every 10 minutes")
    if not apply:
        return
    secret = secrets.token_hex(32)
    hosted.secrets.append(secret)
    with tempfile.TemporaryDirectory() as directory:
        env_file = private_file(directory, "function.env", f"WITHDRAWAL_SWEEP_SECRET={secret}\n")
        hosted.cli("secrets", "set", "--env-file", str(env_file), hosted.remote(), "--yes")
        query = private_file(directory, "sweep.sql", f"select private.configure_withdrawal_sweep('{url}', '{secret}');\n")
        hosted.cli("db", "query", "--file", str(query), hosted.remote(), "--yes")


def sweep_check(hosted, apply):
    print("has the database post to the function once (private.sweep_withdrawals(true)) and reads the answer")
    if not apply:
        return
    sent = hosted.cli("db", "query", "select 'SWEEP_REQUEST ' || private.sweep_withdrawals(true) as request",
                      hosted.remote(), "--yes", quiet=True)
    request = re.search(r"SWEEP_REQUEST (\d+)", sent)
    if not request:
        raise RuntimeError("the sweep is not configured; run 'secrets --apply' first")
    answer = ("select case when status_code = 200 then 'SWEEP_OK ' else 'SWEEP_FAILED ' end "
              "|| coalesce(status_code::text, '') || ' ' || coalesce(content, error_msg, '') as sweep "
              f"from net._http_response where id = {request.group(1)}")
    for _ in range(10):
        time.sleep(3)
        output = hosted.cli("db", "query", answer, hosted.remote(), "--read-only", quiet=True)
        if "SWEEP_" in output:
            print(hosted.redact(output), end="")
            if "SWEEP_OK" not in output:
                raise RuntimeError("the function did not accept the sweep")
            return
    raise RuntimeError("no answer from the function within 30 seconds")


def smoke(hosted, apply, expect_empty=False):
    print("creates two throwaway accounts on the project, exercises sync, photos and account deletion, and removes them")
    if not apply:
        return
    local_stack = os.environ.get("LEAFDAM_SMOKE_LOCAL_STACK_URL")
    if local_stack and not re.match(r"http://(127\.0\.0\.1|localhost)(:\d+)?/?$", local_stack):
        raise Refusal("LEAFDAM_SMOKE_LOCAL_STACK_URL may only name a local stack; the project's keys go nowhere else")
    if not local_stack and not has_ca_certificates():
        raise Refusal(f"{sys.executable} has no CA certificates; set SSL_CERT_FILE to a CA bundle or use another Python")
    keys = hosted.cli("projects", "api-keys", hosted.remote(), "--reveal", "--output-format", "json", quiet=True)
    client_key, service_key = supabase_smoke.client_and_service_keys(keys)
    if not client_key or not service_key:
        raise RuntimeError("the project's publishable and secret keys could not be read")
    hosted.secrets += [client_key, service_key]
    server = supabase_smoke.Server(local_stack or f"https://{hosted.ref}.supabase.co", client_key, service_key, hosted.read_sql)
    if supabase_smoke.smoke(server, expect_empty, emit=lambda line: print(hosted.redact(line), flush=True)):
        raise RuntimeError("the smoke test failed")


STEPS = {"preflight": preflight, "link": link, "migrations": migrations, "function": function, "config": config,
         "secrets": set_secrets, "sweep-check": sweep_check, "smoke": smoke}


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("step")
    parser.add_argument("--apply", action="store_true", help="make the step's change on the project")
    parser.add_argument("--expect-empty", action="store_true", help="smoke: the project must be empty afterwards")
    args = parser.parse_args(argv)
    redact = str
    try:
        if args.step in DESTRUCTIVE_STEPS:
            raise Refusal(f"'{args.step}' is destructive; this script never runs it")
        if args.step not in STEPS:
            raise Refusal(f"unknown step '{args.step}' (steps: {', '.join(STEPS)})")
        hosted = Hosted(Credentials(credentials_file()))
        redact = hosted.redact
        if args.step == "smoke":
            smoke(hosted, args.apply, args.expect_empty)
        else:
            STEPS[args.step](hosted, args.apply)
        if not args.apply and args.step not in ("preflight", "link"):
            print(f"nothing was changed; run '{args.step} --apply' to apply")
    except Refusal as refusal:
        print(redact(f"refused: {refusal}"), file=sys.stderr)
        return 2
    except RuntimeError as error:
        print(redact(f"failed: {error}"), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
