#!/usr/bin/env python3
"""Checks what scripts/compat_matrix.py takes as a pass, without an emulator. Exits 1 on a wrong verdict."""
from compat_matrix import OPENED, INSTALLED, EMPTY, RECORD, REOPEN, SCENARIOS, cell, read_run

ENDED = "INSTRUMENTATION_CODE: -1\n"


def ran(test, *codes):
    """What the runner prints for one test: a block per status code, 1 when it starts and another when it ends."""
    name, method = test.split("#")
    block = f"INSTRUMENTATION_STATUS: class=app.leafdam.{name}\nINSTRUMENTATION_STATUS: test={method}\n"
    return "".join(f"{block}INSTRUMENTATION_STATUS_CODE: {code}\n" for code in codes)


def scenario(title):
    return next(scenario for scenario in SCENARIOS if scenario[0] == title)


HOST = {INSTALLED: "passed", OPENED: "passed"}
CASES = (
    ("ran and passed", read_run(ran(EMPTY, 1, 0) + ENDED) | HOST, "설치·실행", 26, "PASS"),
    ("an assertion failed", read_run(ran(EMPTY, 1, -2) + ENDED) | HOST, "설치·실행", 26, f"FAIL: {EMPTY} failed"),
    ("skipped by an assumption", read_run(ran(REOPEN, 1, -4) + ENDED), "재실행 뒤 유지", 26, f"FAIL: {REOPEN} skipped"),
    ("not for this version", read_run("OK (0 tests)\n" + ENDED), "재실행 뒤 유지", 26, f"FAIL: {REOPEN} did not run"),
    ("crashed in the test", read_run(ran(RECORD, 1) + "INSTRUMENTATION_CODE: 0\n"), "성장 사진", 26, f"FAIL: {RECORD} failed"),
    ("crashed after the test", read_run(ran(RECORD, 1, 0) + "INSTRUMENTATION_CODE: 0\n"), "성장 사진", 26, f"FAIL: {RECORD} failed"),
    ("cut off by the time limit", read_run(ran(RECORD, 1, 0) + ran(REOPEN, 1)), "성장 사진", 26, f"FAIL: {RECORD} failed"),
    ("the app did not open", read_run(ran(EMPTY, 1, 0) + ENDED) | HOST | {OPENED: "failed"}, "설치·실행", 26, "FAIL: am start failed"),
    ("the emulator did not start", {}, "성장 사진", 26, f"FAIL: {RECORD} did not run"),
    ("no permission before API 33", {}, "알림 허용", 32, "–"),
    ("permission from API 33 on", {}, "알림 허용", 33, f"FAIL: {RECORD} did not run"),
)

wrong = 0
for what, outcomes, title, version, expected in CASES:
    actual = cell(scenario(title), version, outcomes)
    print(("ok   " if actual == expected else "WRONG") + f" {what}: {actual}")
    wrong += actual != expected
raise SystemExit(1 if wrong else 0)
