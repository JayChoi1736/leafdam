#!/usr/bin/env python3
"""Checks that scripts/supabase_smoke.py takes only the server's own refusal as proof of a refusal.

The smoke test runs against a local stack through a proxy on 127.0.0.1. The proxy forwards every
request, except those of the checks that something is refused, gone or empty (NEGATIVE): these get
a fault. The row counts of those checks, which are SQL, fail or time out in psql instead.

* Without a fault every check passes.
* HTTP 503, no answer in time, a connection cut in the middle of the answer, HTTP 429, the
  expected status with another error, and HTTP 500 with the expected body: each of those checks
  fails as "not verified", the smoke test exits 1, every other check passes and the test accounts
  are removed.
* A fault that changes only some answers (CHECKS_FAILED_BY) fails the checks that get a changed
  answer as "not verified", and no other check:
  - HTTP 400 alone proves only the refusals whose status is 400.
  - The body's statusCode is the status of a Storage answer only. HTTP 400 with the real status in
    statusCode proves Storage's refusals and none of Auth's or the Data API's.
  - A Storage refusal passes with its status as the HTTP status, and not with a statusCode of 503.
    A statusCode that is not three digits is no status.
  - An error code or a message in the field where another API puts it is not read.
  - The expected status and error code with another message fails the checks whose code has other
    causes (a broken signed URL, a revoked session).
  - B's rows without one of the tables that hold A's rows do not show that B reads none of them.
  The removal of the test accounts reads back that each auth user is gone and fails with that check.
* HTTP 200 where a refusal is expected fails the check as allowed, not as "not verified".
* Accounts whose deletion fails are reported as left, by the check of the removal and by the checks
  that the server is empty, and are removed afterwards.

Needs a running local stack without accounts (SUPABASE_WORKDIR, else this checkout's). Prints one
line per check and exits 1 if any check failed.
"""
import http.client
import http.server
import json
import sys
import threading
import time
import urllib.parse

from supabase_smoke import Checks, LocalStack, Server, smoke, storage_status

REFUSED = ("B's table request is refused (403)",
           "B cannot download A's photo (404)",
           "B cannot get a signed URL of A's photo (404)",
           "the photo has no public URL",
           "the signed URL no longer opens after it expired",
           "A's other device is refused on its next request (401 account_deleted)",
           "A cannot sign in again",
           "A's auth user is gone")
NEGATIVE = REFUSED + ("B reads its own plant and none of A's rows",
                      "no row of A is left in any table",
                      "no photo object of A is left",
                      "B is untouched",
                      "the test accounts and their objects are removed",
                      "every account table is empty",
                      "the photo bucket is empty",
                      "no auth user is left")
UNPROVEN = ("HTTP 503", "no answer", "cut connection", "HTTP 429", "another error", "HTTP 500 with the expected body")
EXPIRED = "the signed URL no longer opens after it expired"
SEVERAL_CAUSES = {EXPIRED, "A's other device is refused on its next request (401 account_deleted)"}
DATA_API_CHECKS = {"B's table request is refused (403)", "A's other device is refused on its next request (401 account_deleted)"}
STORAGE_404_CHECKS = {"B cannot download A's photo (404)", "B cannot get a signed URL of A's photo (404)", "the photo has no public URL"}
USER_GONE_CHECKS = {"A's auth user is gone", "the test accounts and their objects are removed"}
CHECKS_FAILED_BY = {"HTTP 400 alone": DATA_API_CHECKS | STORAGE_404_CHECKS | USER_GONE_CHECKS,
                    "HTTP 400 with the status in statusCode": DATA_API_CHECKS | USER_GONE_CHECKS,
                    "Storage's status as the HTTP status": set(),
                    "Storage's statusCode 503": STORAGE_404_CHECKS | {EXPIRED},
                    "the error code in another API's field": {*REFUSED} | USER_GONE_CHECKS,
                    "the message in another API's field": SEVERAL_CAUSES,
                    "another message": SEVERAL_CAUSES,
                    "B's rows without a table": {"B reads its own plant and none of A's rows", "B is untouched"}}
OTHER_APIS_FIELD = {"the error code in another API's field": {"error_code": "code", "code": "error_code"},
                    "the message in another API's field": {"msg": "message", "message": "msg"}}
TIMEOUT = 1

stack = LocalStack()
direct = stack.server()
stack_address = urllib.parse.urlsplit(direct.api).netloc
checks = Checks()


class Proxy(http.server.BaseHTTPRequestHandler):
    fault = None

    def answer(self):
        fault = Proxy.fault
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if fault == "no answer":
            time.sleep(4 * TIMEOUT)
            self.close_connection = True
        elif fault == "cut connection":
            self.reply(400, b"{", length=100)
            self.close_connection = True
        elif fault == "HTTP 503":
            self.reply(503, b'{"message":"fixture: service unavailable"}')
        elif fault == "HTTP 429":
            self.reply(429, b'{"code":429,"error_code":"over_request_rate_limit","msg":"fixture: too many requests"}')
        elif fault == "HTTP 200":
            self.reply(200, b"null")
        elif fault == "failed deletion" and self.command == "DELETE":
            self.reply(503, b'{"message":"fixture: service unavailable"}')
        else:
            upstream = http.client.HTTPConnection(stack_address, timeout=60)
            upstream.request(self.command, self.path, body, dict(self.headers))
            response = upstream.getresponse()
            status, text = response.status, response.read()
            upstream.close()
            if fault == "another error":
                text = json.dumps({"statusCode": str(storage_status((status, text))), "code": "TenantNotFound",
                                   "error": "fixture", "message": "fixture: another error"}).encode()
            elif fault in CHECKS_FAILED_BY:
                status, text = other_answer(fault, self.path, status, text)
            self.reply(500 if fault == "HTTP 500 with the expected body" else status, text)

    do_GET = do_POST = do_DELETE = answer

    def reply(self, status, text, length=None):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(length or len(text)))
        self.end_headers()
        self.wfile.write(text)

    def log_message(self, *args):
        pass


def other_answer(fault, path, status, text):
    """The stack's answer (its status and body) as a fault of CHECKS_FAILED_BY changes it."""
    if fault == "B's rows without a table":
        if status == 200 and path.endswith("/rpc/read_own_rows"):
            text = json.dumps({table: rows for table, rows in json.loads(text).items() if table != "growth_photos"}).encode()
        return status, text
    if status < 400:
        return status, text
    error = json.loads(text)
    if fault == "another message":
        error["message"] = "fixture: another message"
    elif fault == "HTTP 400 alone":
        status = 400
        error.pop("statusCode", None)
    elif fault == "HTTP 400 with the status in statusCode":
        status, error = 400, {"statusCode": str(status)} | error
    elif fault in OTHER_APIS_FIELD:
        error = {OTHER_APIS_FIELD[fault].get(name, name): value for name, value in error.items()}
    elif fault.startswith("Storage's") and "statusCode" in error:
        status = int(error["statusCode"])
        if fault == "Storage's statusCode 503":
            error["statusCode"] = "503"
    return status, json.dumps(error).encode()


def read_sql(statement):
    if Proxy.fault == "no answer":
        return stack.sql("select pg_sleep(4)", timeout=TIMEOUT)
    if Proxy.fault in ("HTTP 503", "cut connection", "HTTP 429", "HTTP 500 with the expected body"):
        return stack.sql("select no_such_column from public.plants")
    return stack.sql("select 1" if Proxy.fault in ("another error", "HTTP 200") else statement)


proxy = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
proxy.daemon_threads = True
threading.Thread(target=proxy.serve_forever, daemon=True).start()


def run(fault=None, order=()):
    """The smoke test with the fault on the requests of the NEGATIVE checks. order is the checks'
    names in the order they run, so that a check's requests start when the line before it is out.
    Returns (exit code, {name: line}, accounts and photo objects left on the stack)."""
    server = Server(f"http://127.0.0.1:{proxy.server_port}", direct.client_key, direct.service_key, read_sql)
    lines = {}

    def emit(line):
        name = line[5:].split("  [")[0]
        lines[name] = line
        following = order[order.index(name) + 1:][:1] if name in order else []
        Proxy.fault = fault if set(following) & set(NEGATIVE) else None
        server.timeout = TIMEOUT if Proxy.fault == "no answer" else 60

    code = smoke(server, True, emit)
    left = stack.sql("select (select count(*) from auth.users) + (select count(*) from storage.objects)")
    return code, {name: line for name, line in lines.items() if line.startswith(("PASS ", "FAIL "))}, left


code, control, _ = run()
checks.need("without a fault the smoke test passes through the proxy", code == 0 and all(line.startswith("PASS") for line in control.values()),
            f"exit {code}: {[line for line in control.values() if line.startswith('FAIL')]}")
order = list(control)
checks.need("every check named here is a check of the smoke test", set(NEGATIVE) <= set(order), str(set(NEGATIVE) - set(order)))
read = [storage_status((400, json.dumps({"statusCode": stated}).encode())) for stated in ("404", 404, 404.9, " 4_04 ", "abc", True)]
checks.check("a Storage statusCode is a status only when it is three digits", read == [404, 404, None, None, None, None], str(read))

results = {fault: run(fault, order) for fault in (*UNPROVEN, "HTTP 200")}
for name in NEGATIVE:
    wrong = {fault: results[fault][1].get(name, "did not run") for fault in UNPROVEN}
    wrong = {fault: line for fault, line in wrong.items() if not (line.startswith("FAIL") and "[not verified" in line)}
    checks.check(f"'{name}' fails as not verified: {', '.join(UNPROVEN)}", not wrong, str(wrong))
for fault, (code, lines, left) in results.items():
    others = [line for name, line in lines.items() if name not in NEGATIVE and not line.startswith("PASS")]
    checks.check(f"{fault}: the smoke test exits 1, its other checks pass and it removes its accounts",
                 code == 1 and set(order) <= set(lines) and not others and left == "0",
                 f"exit {code}, not run: {sorted(set(order) - set(lines))}, failed: {others}, accounts and objects left: {left}")
allowed = {name: results["HTTP 200"][1].get(name, "did not run") for name in REFUSED}
checks.check("HTTP 200 where a refusal is expected fails the check as allowed",
             all(line.startswith("FAIL") and "not verified" not in line for line in allowed.values()), str(allowed))
for fault, unproven in CHECKS_FAILED_BY.items():
    code, lines, left = run(fault, order)
    failed = {name: line for name, line in lines.items() if line.startswith("FAIL")}
    checks.check(f"{fault}: {len(unproven)} checks fail as not verified, every other check passes",
                 code == bool(unproven) and set(failed) == unproven and all("[not verified" in line for line in failed.values())
                 and set(order) <= set(lines) and left == "0",
                 f"exit {code}, accounts and objects left: {left}, failed: {failed}, passed: {sorted(unproven - set(failed))}")
code, lines, left = run("failed deletion", order)
failed = {name: line for name, line in lines.items() if line.startswith("FAIL")}
checks.check("a test account that could not be deleted fails the removal and the empty checks as left, and is removed afterwards",
             code == 1 and left == "0" and set(failed) == {"the test accounts and their objects are removed", "every account table is empty",
                                                          "no auth user is left"}
             and not any("not verified" in line for line in failed.values()), f"exit {code}, left {left}: {failed}")

proxy.shutdown()
sys.exit(checks.finish())
