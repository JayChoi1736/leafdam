#!/usr/bin/env python3
"""Backs up Leafdam's hosted Supabase project and restores a backup into the local stack
(docs/supabase-hosted.md). The Free plan has no automatic backups.

  backup [--local]        removes expired backups, then writes <backup dir>/<UTC time>/ with
                          schema.sql, data.sql (accounts and records), storage/growth-photos/...
                          (the photo objects) and SHA256SUMS
  prune                   removes backups made 6 or more days ago (UTC dates)
  restore-local <backup>  loads a backup into the local stack, which must have no account yet

The backup directory is LEAFDAM_BACKUP_DIR, else ~/leafdam-backups. It must lie outside the
repository; directories are 700 and files 600, because a backup holds every account's address,
password hash, records and photos.

No backup is older than 7 days, provided `backup` or `prune` runs at least once a day: a run
removes the backups that would pass 7 days before the next day's run.

A backup holds nothing of a withdrawn account, also while the server still waits to delete its
rows and photos. backup drops every row that names an account in private.withdrawals before it
writes the dump, does not download that account's photos, and leaves out the auth audit log.
So what an account left in backups is gone within 7 days of its withdrawal.

backup reads the hosted project through scripts/supabase_hosted.py (credentials file, download
only); with --local it reads the local stack instead (SUPABASE_WORKDIR names a stack configured in
another directory). restore-local only ever writes to the local stack.

Needs Python 3.11 or later, the Supabase CLI 3 and Docker.
"""
import argparse
import datetime
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse

from supabase_hosted import ROOT, Credentials, Hosted, Refusal, credentials_file, supabase_bin
from supabase_smoke import BUCKET, LocalStack

MAX_AGE_DAYS = 7
NOT_BACKED_UP = "auth.audit_log_entries"  # it keeps the address of every deleted account
BACKUP_NAME = re.compile(r"(\d{8})T\d{6}Z(\.partial)?")
COPY = re.compile(r'^COPY ("[^"]+"\."[^"]+") \((.*)\) FROM stdin;$')


def private_backup_dir():
    root = pathlib.Path(os.environ.get("LEAFDAM_BACKUP_DIR") or pathlib.Path.home() / "leafdam-backups").resolve()
    common = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "--path-format=absolute", "--git-common-dir"],
                            capture_output=True, text=True).stdout.strip()
    for checkout in {ROOT.resolve(), pathlib.Path(common).parent.resolve() if common else ROOT.resolve()}:
        if root == checkout or checkout in root.parents:
            raise Refusal(f"the backup directory {root} is inside the repository")
    root.mkdir(parents=True, exist_ok=True)
    root.chmod(0o700)
    return root


def prune(root):
    today = datetime.datetime.now(datetime.timezone.utc).date()
    for entry in sorted(root.iterdir()):
        name = BACKUP_NAME.fullmatch(entry.name)
        if name and entry.is_dir() and not entry.is_symlink():
            made = datetime.datetime.strptime(name.group(1), "%Y%m%d").date()
            older_than_max_age_by_tomorrow = (today - made).days >= MAX_AGE_DAYS - 1
            if older_than_max_age_by_tomorrow:
                shutil.rmtree(entry)
                print(f"removed expired backup {entry.name}")


def copy_rows(lines, table):
    rows = None
    for line in lines:
        if rows is None:
            header = COPY.match(line)
            if header and header.group(1) == table:
                columns = [column.strip().strip('"') for column in header.group(2).split(",")]
                rows = []
        elif line == "\\.":
            return rows
        else:
            rows.append(dict(zip(columns, line.split("\t"))))
    raise RuntimeError(f"the data dump has no table {table}")


def dump_data_in_memory(cli):
    return cli("db", "dump", "--data-only", "--use-copy", "--exclude", NOT_BACKED_UP).split("\n")


def without_withdrawn_accounts(lines):
    withdrawn = [row["user_id"] for row in copy_rows(lines, '"private"."withdrawals"')]
    kept, in_rows = [], False
    for line in lines:
        if in_rows and line == "\\.":
            in_rows = False
        elif in_rows and any(user in line for user in withdrawn):
            continue
        elif COPY.match(line):
            in_rows = True
        kept.append(line)
    return kept, len(withdrawn)


def checksums(directory):
    lines = []
    for path in sorted(p for p in directory.rglob("*") if p.is_file() and p.name != "SHA256SUMS"):
        lines.append(f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.relative_to(directory).as_posix()}")
    return "\n".join(lines) + "\n"


def backup(local):
    root = private_backup_dir()
    prune(root)
    if local:
        workdir = pathlib.Path(os.environ.get("SUPABASE_WORKDIR") or ROOT)

        def cli(*args):
            done = subprocess.run([supabase_bin(), *args, "--workdir", str(workdir)], cwd=ROOT, capture_output=True, text=True)
            if done.returncode != 0:
                raise RuntimeError(f"supabase {' '.join(args[:2])} failed: {done.stderr.strip()[-300:]}")
            return done.stdout
    else:
        hosted = Hosted(Credentials(credentials_file()))

        def cli(*args):
            return hosted.cli(*args, hosted.remote(), quiet=True)

    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    partial = root / f"{stamp}.partial"
    partial.mkdir()
    try:
        cli("db", "dump", "--file", str(partial / "schema.sql"))
        data, withdrawn = without_withdrawn_accounts(dump_data_in_memory(cli))
        (partial / "data.sql").write_text("\n".join(data), encoding="utf-8")
        names = sorted(row["name"] for row in copy_rows(data, '"storage"."objects"') if row["bucket_id"] == BUCKET)
        (partial / "storage" / BUCKET).mkdir(parents=True)
        for account in sorted({name.split("/")[0] for name in names}):
            cli("storage", "cp", "--recursive", f"ss:///{BUCKET}/{account}/", str(partial / "storage" / BUCKET), "--experimental")
        missing = [name for name in names if not (partial / "storage" / BUCKET / name).is_file()]
        if missing:
            raise RuntimeError(f"{len(missing)} of {len(names)} photo objects in the dump were not downloaded")
        (partial / "SHA256SUMS").write_text(checksums(partial))
        for path in [partial, *partial.rglob("*")]:
            path.chmod(0o700 if path.is_dir() else 0o600)
    except BaseException:
        shutil.rmtree(partial, ignore_errors=True)
        raise
    partial.rename(root / stamp)
    accounts = len(copy_rows(data, '"auth"."users"'))
    print(f"backup {root / stamp}: {accounts} accounts, {len(names)} photo objects; "
          f"left out {withdrawn} accounts that are withdrawn and not yet deleted")


def load_rows(stack, dump):
    """Replaces the rows of every table in the dump, in one transaction as the local superuser.
    Triggers stay off, so tables load in the dump's order and the rows the migrations seeded go."""
    with open(dump, encoding="utf-8") as lines:
        tables = [header.group(1) for header in map(COPY.match, lines) if header]
    with tempfile.TemporaryFile() as errors, open(dump, "rb") as data:
        psql = subprocess.Popen(["docker", "exec", "-i", f"supabase_db_{stack.project}", "psql", "-U", "supabase_admin",
                                 "-d", "postgres", "-X", "-q", "-v", "ON_ERROR_STOP=1", "--single-transaction"],
                                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=errors)
        psql.stdin.write(f"set session_replication_role = replica;\ntruncate {', '.join(tables)};\n".encode())
        shutil.copyfileobj(data, psql.stdin)
        psql.stdin.close()
        if psql.wait() != 0:
            errors.seek(0)
            raise RuntimeError(f"loading data.sql failed, nothing was restored: {errors.read().decode(errors='replace').strip()[-400:]}")


def upload_photo_bytes(stack, backup_dir):
    """Gives every restored storage.objects row its bytes back through the Storage API; returns their number."""
    server = stack.server()
    objects = json.loads(stack.sql(
        "select coalesce(json_agg(json_build_array(name, coalesce(metadata ->> 'mimetype', 'application/octet-stream')) order by name), '[]') "
        f"from storage.objects where bucket_id = '{BUCKET}'"))
    for name, content_type in objects:
        photo = backup_dir / "storage" / BUCKET / name
        if not photo.is_file():
            raise RuntimeError(f"the backup has no file for object {name}")
        status, _ = server.call("POST", f"{server.storage}/object/{BUCKET}/{urllib.parse.quote(name)}", service=True,
                                raw=photo.read_bytes(), headers={"Content-Type": content_type, "x-upsert": "true"})
        if status != 200:
            raise RuntimeError(f"uploading {name} failed: HTTP {status}")
    return len(objects)


def restore_local(backup_dir):
    backup_dir = pathlib.Path(backup_dir).resolve()
    if not (backup_dir / "SHA256SUMS").is_file() or not (backup_dir / "data.sql").is_file():
        raise Refusal(f"{backup_dir} is not a finished backup")
    if (backup_dir / "SHA256SUMS").read_text() != checksums(backup_dir):
        raise Refusal(f"{backup_dir} does not match its SHA256SUMS; it is damaged or incomplete")
    stack = LocalStack()
    if stack.sql("select count(*) from auth.users") != "0":
        raise Refusal(f"the local stack {stack.project} already has accounts; restore into an empty stack")
    load_rows(stack, backup_dir / "data.sql")
    photos = upload_photo_bytes(stack, backup_dir)
    print(f"restored {backup_dir.name} into {stack.project}: {stack.sql('select count(*) from auth.users')} accounts, "
          f"{photos} photo objects")


def main(argv):
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("backup").add_argument("--local", action="store_true", help="back up the local stack")
    commands.add_parser("prune")
    commands.add_parser("restore-local").add_argument("backup")
    args = parser.parse_args(argv)
    try:
        if args.command == "backup":
            backup(args.local)
        elif args.command == "prune":
            prune(private_backup_dir())
        else:
            restore_local(args.backup)
    except Refusal as refusal:
        print(f"refused: {refusal}", file=sys.stderr)
        return 2
    except (RuntimeError, subprocess.CalledProcessError) as error:
        print(f"failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
