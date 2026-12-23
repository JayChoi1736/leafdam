#!/usr/bin/env python3
"""Backup and restore round trip on two local Supabase stacks, and backups expiring within 7 days
(scripts/supabase_backup.py, docs/supabase-hosted.md).

SUPABASE_WORKDIR is the running stack that is backed up; RESTORE_WORKDIR is a second running stack
with its own project id and ports and no account yet (a fresh `supabase start` or `db reset`).

* Accounts A and B get records and photos of different bytes and types on the source stack.
* Three more accounts with records and a photo delete themselves. For two of them photo deletion
  fails (a trigger on storage.objects), so they wait with their rows, photo and auth user (202), one
  of them for 8 days; the third is deleted at once (200).
* A also has a plant, a growth record and a photo whose ids are the user id of the account that
  waits 8 days. They are A's (user_id, object folder) and stay in the backup.
* `backup --local` writes a backup outside the repository with directories 700 and files 600,
  and removes an expired backup that was lying there. A directory inside the repository is refused.
  No file of the backup holds the address or the photo bytes of the three deleted accounts. Their
  id shows only in lines that also hold A's id: A's rows, the path of A's photo and its checksum.
* `restore-local` loads it into the restore stack, which has a table the backup does not hold that
  refers to one it replaces (a hosted project's dump has no storage.iceberg_* tables). Every table
  has the rows the source had with A and B alone, plus the session ids of the deleted accounts
  (private.withdrawn_sessions, which name no account). A and B sign in with their passwords and
  read the same records, every photo object has the same bytes and type, and B still cannot read
  A's photo. A second restore and a damaged backup are refused.
* `prune` removes backups made 6 or more days ago, so that none passes 7 days before the next day's
  run, and keeps younger ones and everything else.

The backups go to a temporary directory that is removed at the end. The source stack's test
accounts are removed; the restore stack keeps the restored data. Prints one line per check and
exits 1 if any check failed.
"""
import datetime
import json
import os
import pathlib
import shutil
import stat
import subprocess
import sys
import tempfile
import uuid

from supabase_smoke import BUCKET, Checks, LocalStack, storage_status

ROOT = pathlib.Path(__file__).resolve().parent.parent
BACKUP = [sys.executable, str(ROOT / "scripts" / "supabase_backup.py")]
if not os.environ.get("RESTORE_WORKDIR"):
    sys.exit("RESTORE_WORKDIR must name a second running stack without accounts")
source, target = LocalStack(), LocalStack(os.environ["RESTORE_WORKDIR"])
checks = Checks()
checks.need("the restore stack is another stack than the source", target.project != source.project)
checks.need("the restore stack has no account yet", target.sql("select count(*) from auth.users") == "0")
server = source.server()
backups = pathlib.Path(tempfile.mkdtemp(prefix="leafdam-backup-e2e-"))
FAULT = "e2e_backup_fail_photo_delete"
NOT_IN_BACKUP = "e2e_backup_table_not_in_backup"
DELETED = {"waiting": "waits to be deleted", "waiting-8-days": "has waited 8 days to be deleted", "finished": "was deleted"}


def clear_fault():
    source.sql(f"drop trigger if exists {FAULT} on storage.objects; drop function if exists public.{FAULT}();", user="supabase_admin")


def tool(*args, workdir=None, directory=backups):
    env = os.environ | {"LEAFDAM_BACKUP_DIR": str(directory), "SUPABASE_WORKDIR": str(workdir or source.workdir)}
    done = subprocess.run(BACKUP + list(args), env=env, capture_output=True, text=True)
    return done.returncode, (done.stdout + done.stderr).strip()


def day(ago):
    return (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=ago)).strftime("%Y%m%dT030000Z")


def fingerprints(stack):
    """Storage rows by name, owner, type and size: an
    object's version and modification time change when its bytes are uploaded again."""
    tables = stack.sql("select string_agg(format('%I.%I', schemaname, tablename), ',' order by 1) from pg_tables "
                       "where schemaname in ('public', 'private')").split(",")
    queries = {table: f"select t::text from {table} t" for table in tables}
    queries["auth.users"] = "select concat_ws('|', id, email, encrypted_password, email_confirmed_at, banned_until) from auth.users"
    queries["auth.identities"] = "select concat_ws('|', user_id, provider, provider_id) from auth.identities"
    queries["storage.objects"] = ("select concat_ws('|', bucket_id, name, owner_id, metadata ->> 'mimetype', metadata ->> 'size') "
                                  "from storage.objects")
    return {name: stack.sql(f"select count(*) || ' rows ' || coalesce(md5(string_agg(md5(r), '' order by md5(r))), '') "
                            f"from ({query}) as rows(r)") for name, query in queries.items()}


def photos(stack):
    api = stack.server()
    names = json.loads(stack.sql(f"select coalesce(json_agg(name order by name), '[]') from storage.objects where bucket_id = '{BUCKET}'"))
    return {name: api.call("GET", f"{api.storage}/object/{BUCKET}/{name}", service=True) for name in names}


try:
    a_email, a_id = server.create_account("a")
    b_email, b_id = server.create_account("b")
    a, b = server.sign_in(a_email), server.sign_in(b_email)
    checks.need("A and B sign in on the source stack", a is not None and b is not None)
    a_photo = server.add_records(a_id, a["access_token"], b"\xff\xd8leafdam-backup-A-" + os.urandom(64))
    b_photo = server.add_records(b_id, b["access_token"], b"\x89PNG\r\n\x1a\nleafdam-backup-B-" + os.urandom(4096), "image/png")
    shared_id = str(uuid.uuid4())
    a_shared_photo = server.add_records(a_id, a["access_token"], b"\xff\xd8leafdam-backup-A-shared-id-" + os.urandom(64), same_id=shared_id)
    before, before_photos = fingerprints(source), photos(source)
    _, a_rows = server.read_own(a["access_token"])
    _, b_rows = server.read_own(b["access_token"])
    checks.need("the source stack has accounts, rows and photo objects to back up",
                len(before_photos) >= 3 and all(status == 200 for status, _ in before_photos.values()), str(before))

    deleted = {}
    for who in DELETED:
        email, user = server.create_account(who, shared_id if who == "waiting-8-days" else None)
        photo = b"\xff\xd8leafdam-backup-" + who.encode() + os.urandom(64)
        server.add_records(user, server.sign_in(email)["access_token"], photo)
        deleted[who] = (email, user, photo)
    waiting = [deleted[who][1] for who in ("waiting", "waiting-8-days")]
    source.sql(f"""create function public.{FAULT}() returns trigger language plpgsql as $$
               begin raise exception 'e2e: photo delete fails'; end $$;
               create trigger {FAULT} before delete on storage.objects for each row
               when (split_part(old.name, '/', 1) in ('{waiting[0]}', '{waiting[1]}')) execute function public.{FAULT}();""",
               user="supabase_admin")
    answers = {who: server.delete_account(server.sign_in(email)["access_token"])[0] for who, (email, _, _) in deleted.items()}
    source.sql(f"update private.withdrawals set started_at = now() - interval '8 days' where user_id = '{waiting[1]}'")
    checks.need("two deleted accounts wait with their rows and photo (202), one of them for 8 days; the third is gone (200)",
                answers == {"waiting": 202, "waiting-8-days": 202, "finished": 200} and all(server.objects(user) for user in waiting)
                and source.sql("select count(*) || ',' || count(*) filter (where started_at < now() - interval '7 days') "
                               "from private.withdrawals") == "2,1", str(answers))
    checks.need("A's plant, growth record and photo have the user id of the account that has waited 8 days as their id",
                deleted["waiting-8-days"][1] == shared_id and a_shared_photo == f"{a_id}/{shared_id}"
                and source.sql(f"select count(*) from public.plants where id = '{shared_id}' and user_id = '{a_id}'") == "1")
    before["private.withdrawn_sessions"] = fingerprints(source)["private.withdrawn_sessions"]

    status, said = tool("backup", "--local", directory=ROOT / "backups-inside-the-repository")
    checks.check("a backup directory inside the repository is refused", status == 2 and not (ROOT / "backups-inside-the-repository").exists(), said)
    (backups / day(8)).mkdir()
    (backups / day(8) / "data.sql").write_text("expired")
    status, said = tool("backup", "--local")
    made = sorted(entry for entry in backups.iterdir())
    checks.need("backup --local writes one backup and removes the expired one", status == 0 and len(made) == 1, f"exit {status}: {said}")
    backup = made[0]
    modes = {stat.S_IMODE(path.stat().st_mode) for path in [backups, backup, *backup.rglob("*")] if path.is_dir()}
    file_modes = {stat.S_IMODE(path.stat().st_mode) for path in backup.rglob("*") if path.is_file()}
    checks.check("backup directories are 700 and files 600", modes == {0o700} and file_modes == {0o600}, f"{modes} {file_modes}")
    stored = {path.relative_to(backup / "storage" / BUCKET).as_posix(): path.read_bytes()
              for path in (backup / "storage" / BUCKET).rglob("*") if path.is_file()}
    checks.check("the backup holds every photo object with the same bytes",
                 stored == {name: body for name, (_, body) in before_photos.items()}, f"{len(stored)} files")
    checks.check("the backup holds the schema, the data and its checksums",
                 all((backup / name).stat().st_size > 0 for name in ("schema.sql", "data.sql", "SHA256SUMS")))
    checks.check("the backup does not hold the sweep secret's Vault entries",
                 '"vault"' not in (backup / "data.sql").read_text())
    checks.check("backup says how many accounts it left out", "left out 2 accounts" in said, said)
    data = (backup / "data.sql").read_text().split("\n")
    a_with_shared_id = [line.split("\t")[:2] for line in data if shared_id in line and a_id in line]
    checks.check("the backup keeps A's plant, growth record, photo row and photo object that share an id with a deleted account",
                 [shared_id, a_id] in a_with_shared_id and len(a_with_shared_id) >= 4 and a_shared_photo in stored, str(a_with_shared_id))
    files = {path.relative_to(backup).as_posix(): path.read_bytes() for path in backup.rglob("*") if path.is_file()}
    for who, (email, user, photo) in deleted.items():
        found = sorted({name for name, body in files.items() if email.encode() in body or photo in body
                        or any(user.encode() in line and a_id.encode() not in line for line in [name.encode(), *body.split(b"\n")])})
        checks.check(f"no file of the backup holds the address or the photo bytes of the account that {DELETED[who]}, "
                     "or its id outside a row of A", found == [], str(found))

    damaged = backups / "damaged"
    shutil.copytree(backup, damaged)
    with open(damaged / "storage" / BUCKET / a_photo, "r+b") as photo:
        photo.write(b"\x00")
    status, said = tool("restore-local", str(damaged), workdir=target.workdir)
    checks.check("a backup that does not match its checksums is refused", status == 2 and target.sql("select count(*) from auth.users") == "0", said)
    shutil.rmtree(damaged)
    target.sql(f"create table storage.{NOT_IN_BACKUP} (bucket_id text references storage.buckets (id)); "
               f"insert into storage.{NOT_IN_BACKUP} values ('{BUCKET}')", user="supabase_admin")
    status, said = tool("restore-local", str(backup), workdir=target.workdir)
    checks.need("restore-local loads the backup into the restore stack, which has a table the backup does not hold that refers to one it replaces",
                status == 0 and target.sql(f"select count(*) from storage.{NOT_IN_BACKUP}", user="supabase_admin") == "0", f"exit {status}: {said}")
    after = fingerprints(target)
    checks.check("every table has the rows the source had with A and B alone, and the session ids of the deleted accounts", after == before,
                 str({name: (before[name], after.get(name)) for name in before if before[name] != after.get(name)}))
    checks.check("every photo object has the same bytes", photos(target) == before_photos)
    restored = target.server()
    restored.password = server.password
    ra, rb = restored.sign_in(a_email), restored.sign_in(b_email)
    checks.need("A and B sign in on the restore stack with their passwords", ra is not None and rb is not None)
    checks.check("A and B read the same records as before", restored.read_own(ra["access_token"])[1] == a_rows
                 and restored.read_own(rb["access_token"])[1] == b_rows)
    request = restored.call("GET", f"{restored.storage}/object/authenticated/{BUCKET}/{b_photo}", rb["access_token"])
    checks.check("B downloads its photo with the same bytes", request == before_photos[b_photo], f"HTTP {request[0]}")
    checks.check("the photo keeps its type",
                 target.sql(f"select metadata ->> 'mimetype' from storage.objects where name = '{b_photo}'") == "image/png")
    got = storage_status(restored.call("GET", f"{restored.storage}/object/authenticated/{BUCKET}/{a_photo}", rb["access_token"]))
    checks.check("B still cannot read A's photo on the restore stack (404)", got == 404, f"status {got}")
    status, said = tool("restore-local", str(backup), workdir=target.workdir)
    checks.check("a second restore into the same stack is refused", status == 2, said)

    for name in (day(6), day(30), day(5), day(0), day(9) + ".partial", "notes"):
        (backups / name).mkdir(exist_ok=True)
    (backups / (day(10) + ".txt")).write_text("not a backup directory")
    status, said = tool("prune")
    left = sorted(entry.name for entry in backups.iterdir())
    checks.check("prune removes backups made 6 or more days ago, finished or not",
                 status == 0 and not {day(6), day(30), day(9) + ".partial"} & set(left), f"exit {status}: {left}")
    checks.check("prune keeps younger backups and everything that is not a backup",
                 set(left) == {backup.name, day(5), day(0), "notes", day(10) + ".txt"}, str(left))
finally:
    shutil.rmtree(backups, ignore_errors=True)
    clear_fault()
    target.sql(f"drop table if exists storage.{NOT_IN_BACKUP}", user="supabase_admin")
    checks.absent("the source stack's test accounts are removed", server.remove_accounts)

sys.exit(checks.finish())
