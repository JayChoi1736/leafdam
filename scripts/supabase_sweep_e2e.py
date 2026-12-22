#!/usr/bin/env python3
"""The scheduled finish of a waiting withdrawal, on the local Supabase stack (docs/withdrawal.md).

Run after `supabase start` with a sweep secret in the stack's function environment: the line
WITHDRAWAL_SWEEP_SECRET=<32 characters or more> in <stack>/supabase/functions/.env (git-ignored),
written before the stack starts. SUPABASE_WORKDIR points at a stack configured in another directory.

* Not configured, the database sends nothing: no job, no Vault entry, and no request even while a
  withdrawal waits.
* Account A deletes itself while photo deletion fails (a trigger on storage.objects): 202, and its
  photo, rows and auth user stay. The sweep is configured to run every 2 seconds. While the fault
  lasts its runs reach the function and finish nothing. Once the fault is gone the next run deletes
  the photo, the rows and the auth user. This script never calls the function itself.
* The runs after that send no request and change nothing; B is untouched. Configuring again leaves
  one job and one Vault entry per name.
* The Data API does not serve pg_net's tables or the sweep functions, and the function refuses a
  wrong secret.

The sweep is unscheduled and its Vault entries are removed at the end. Prints one line per check
and exits 1 if any check failed. Test accounts are removed.
"""
import json
import sys
import time

from supabase_smoke import Checks, LocalStack, message

stack = LocalStack()
server = stack.server()
checks = Checks()
sql = stack.sql
FUNCTION_URL = "http://kong:8000/functions/v1/delete-account"  # the function as the database container reaches it
JOB = "leafdam-finish-withdrawals"
VAULT_NAMES = "('leafdam_delete_account_url', 'leafdam_withdrawal_sweep_secret')"


def sweep_secret():
    path = stack.workdir / "supabase" / "functions" / ".env"
    if path.exists():
        for line in path.read_text().splitlines():
            if line.startswith("WITHDRAWAL_SWEEP_SECRET="):
                return line.split("=", 1)[1].strip().strip('"')
    return ""


def left(user_id):
    return {
        "rows": int(sql(f"select (select count(*) from public.plants where user_id = '{user_id}') "
                        f"+ (select count(*) from public.growth_records where user_id = '{user_id}') "
                        f"+ (select count(*) from public.growth_photos where user_id = '{user_id}')")),
        "objects": int(sql(f"select count(*) from storage.objects where name like '{user_id}/%'")),
        "user": int(sql(f"select count(*) from auth.users where id = '{user_id}'")),
        "pending": int(sql(f"select count(*) from private.withdrawals where user_id = '{user_id}'")),
    }


def responses():
    rows = sql("select coalesce(json_agg(json_build_array(status_code, content) order by id), '[]') from net._http_response")
    return [tuple(row) for row in json.loads(rows)]


def runs():
    return int(sql(f"select count(*) from cron.job_run_details d join cron.job j using (jobid) where j.jobname = '{JOB}'"))


def wait_for(done, seconds=40):
    deadline = time.time() + seconds
    while time.time() < deadline:
        if done():
            return True
        time.sleep(1)
    return done()


def clear_fault():
    sql("drop trigger if exists e2e_fail_photo_delete on storage.objects; drop function if exists public.e2e_fail_photo_delete();",
        user="supabase_admin")


def unconfigure():
    sql(f"select cron.unschedule(jobname) from cron.job where jobname in ('{JOB}', 'leafdam-trim-cron-log'); "
        f"delete from vault.secrets where name in {VAULT_NAMES};")


secret = sweep_secret()
checks.need("the stack's function environment has a sweep secret (supabase/functions/.env)", len(secret) >= 32)
unconfigure()
clear_fault()
photo = b"\xff\xd8leafdam-sweep-photo"

try:
    checks.check("not configured: no job and no Vault entry",
                 sql(f"select (select count(*) from cron.job) + (select count(*) from vault.secrets where name in {VAULT_NAMES})") == "0")
    checks.check("not configured: the sweep returns null, also when forced",
                 sql("select private.sweep_withdrawals() is null and private.sweep_withdrawals(true) is null") == "t")

    a_email, a_id = server.create_account("a")
    b_email, b_id = server.create_account("b")
    a, b = server.sign_in(a_email), server.sign_in(b_email)
    checks.need("A and B sign in", a is not None and b is not None)
    server.add_records(a_id, a["access_token"], photo)
    b_photo = server.add_records(b_id, b["access_token"], photo)
    before = left(a_id)
    checks.need("A has rows, a photo object and an auth user", before == {"rows": 3, "objects": 1, "user": 1, "pending": 0}, str(before))

    sql(f"""create function public.e2e_fail_photo_delete() returns trigger language plpgsql as $$
            begin raise exception 'e2e: photo delete fails'; end $$;
            create trigger e2e_fail_photo_delete before delete on storage.objects for each row
            when (starts_with(old.name, '{a_id}/')) execute function public.e2e_fail_photo_delete();""", user="supabase_admin")
    status, got = server.delete_account(a["access_token"])
    checks.need("A's deletion with failing photo deletion: 202 withdrawn", status == 202 and got == {"status": "withdrawn"}, f"HTTP {status} {got}")
    waiting = before | {"pending": 1}
    checks.check("the withdrawal waits: photo, rows and auth user are still there", left(a_id) == waiting, str(left(a_id)))

    answers = len(responses())
    checks.check("not configured: the sweep returns null while a withdrawal waits",
                 sql("select private.sweep_withdrawals() is null") == "t")
    time.sleep(3)
    checks.check("not configured: no request was queued or sent",
                 len(responses()) == answers and sql("select count(*) from net.http_request_queue") == "0")

    sql(f"select private.configure_withdrawal_sweep('{FUNCTION_URL}', '{secret}', '2 seconds')")
    checks.check("configured: one job and one Vault entry per name",
                 sql(f"select (select count(*) from cron.job where jobname = '{JOB}') || ',' || "
                     f"(select count(*) from vault.secrets where name in {VAULT_NAMES})") == "1,2")
    checks.need("while the fault lasts a scheduled run reaches the function, which finishes nothing",
                wait_for(lambda: (200, '{"finished":0,"pending":1}') in responses()[answers:]), str(responses()[answers:][-3:]))
    checks.check("while the fault lasts photo, rows and auth user stay", left(a_id) == waiting, str(left(a_id)))

    clear_fault()
    gone = {"rows": 0, "objects": 0, "user": 0, "pending": 0}
    checks.check("after the fault the scheduled run alone deletes A's photo, rows and auth user",
                 wait_for(lambda: left(a_id) == gone), str(left(a_id)))
    checks.check("the function answered that run with finished 1, pending 0",
                 wait_for(lambda: (200, '{"finished":1,"pending":0}') in responses()[answers:]), str(responses()[answers:][-3:]))
    checks.check("A cannot sign in and has no account", server.sign_in(a_email) is None and not server.user_exists(a_id))

    answers, ran = len(responses()), runs()
    checks.check("the job keeps running", wait_for(lambda: runs() >= ran + 3), f"{runs()} runs")
    checks.check("with nothing waiting the later runs send no request", len(responses()) == answers, f"{len(responses()) - answers} more")
    checks.check("every run of the job succeeded",
                 sql(f"select count(*) from cron.job_run_details d join cron.job j using (jobid) "
                     f"where j.jobname = '{JOB}' and d.status <> 'succeeded'") == "0")
    request = sql("select private.sweep_withdrawals(true)")
    checks.check("a forced sweep reaches the function and finishes nothing (finished 0, pending 0)",
                 wait_for(lambda: sql(f"select status_code || ' ' || content from net._http_response where id = {request}")
                          == '200 {"finished":0,"pending":0}'))
    status, own = server.read_own(b["access_token"])
    checks.check("B is untouched: its rows", status == 200 and len(own["plants"]) == 1 and len(own["growth_photos"]) == 1, f"HTTP {status}")
    status, text = server.call("GET", f"{server.storage}/object/authenticated/growth-photos/{b_photo}", b["access_token"])
    checks.check("B is untouched: its photo", status == 200 and text == photo, f"HTTP {status}")

    sql(f"select private.configure_withdrawal_sweep('{FUNCTION_URL}', '{secret}', '2 seconds')")
    checks.check("configuring again keeps one job and one Vault entry per name",
                 sql(f"select (select count(*) from cron.job where jobname = '{JOB}') || ',' || (select count(*) from cron.job) || ',' || "
                     f"(select count(*) from vault.secrets where name in {VAULT_NAMES})") == "1,2,2")

    status, _ = server.call("GET", f"{server.rest}/http_request_queue?select=id", b["access_token"], headers={"Accept-Profile": "net"})
    checks.check("the Data API does not serve pg_net's request queue", status in (403, 404, 406), f"HTTP {status}")
    status, _ = server.call("GET", f"{server.rest}/_http_response?select=id", service=True, headers={"Accept-Profile": "net"})
    checks.check("not with the service key either", status in (403, 404, 406), f"HTTP {status}")
    for name, body in (("sweep_withdrawals", {}), ("configure_withdrawal_sweep", {"delete_account_url": "https://x.test", "sweep_secret": "x" * 32})):
        status, _ = server.call("POST", f"{server.rest}/rpc/{name}", b["access_token"], body)
        checks.check(f"a signed-in client cannot call {name}", status == 404, f"HTTP {status}")
    checks.check("no request waits in the queue with its headers", sql("select count(*) from net.http_request_queue") == "0")
    status, text = server.call("POST", f"{server.api}/functions/v1/delete-account", secret[:-1] + ("0" if secret[-1] != "0" else "1"), {})
    checks.check("the function refuses a wrong sweep secret (401)", status == 401, f"HTTP {status} {message(text)}")
    status, text = server.call("POST", f"{server.api}/functions/v1/delete-account", secret, {})
    checks.check("the function accepts the sweep secret", status == 200 and json.loads(text) == {"finished": 0, "pending": 0}, f"HTTP {status}")
finally:
    clear_fault()
    unconfigure()
    if not server.remove_accounts():
        checks.check("the test accounts are removed", False)

checks.check("afterwards nothing is scheduled and Vault holds no sweep entry",
             sql(f"select (select count(*) from cron.job) + (select count(*) from vault.secrets where name in {VAULT_NAMES})") == "0")
sys.exit(checks.finish())
