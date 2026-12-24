#!/usr/bin/env python3
"""Builds the pages to publish from docs/ into build/public-pages (docs/public-pages.md).

LEAFDAM_CONTACT_EMAIL is the address that receives withdrawal requests. It replaces its
placeholder in the pages and is not stored in the repository. Without a valid address the build
fails and leaves no output, not even that of an earlier build. Python standard library only.
"""
import os
import pathlib
import re
import shutil
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "build" / "public-pages"
PAGES = ("privacy-policy.html", "withdrawal-request.html")
SETTING = "LEAFDAM_CONTACT_EMAIL"
# Only characters that need no escaping in HTML or in a mailto: link, with the dots, hyphens and
# lengths that RFC 5321 allows. Mail to any other address may not arrive.
LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
ADDRESS = re.compile(r"(?!.{255})(?=.{1,64}@)[A-Za-z0-9_+-]+(?:\.[A-Za-z0-9_+-]+)*"
                     rf"@(?:{LABEL}\.)+(?=[A-Za-z]){LABEL}")


def main():
    if OUT.exists():
        shutil.rmtree(OUT)
    address = os.environ.get(SETTING, "").strip()
    if not address:
        sys.exit(f"{SETTING} is not set. Set it to the approved contact address (docs/public-pages.md).")
    if not ADDRESS.fullmatch(address):
        sys.exit(f"{SETTING} is not a plain email address such as name@example.com.")
    OUT.mkdir(parents=True)
    for page in PAGES:
        source = (ROOT / "docs" / page).read_text(encoding="utf-8")
        (OUT / page).write_text(source.replace("{{" + SETTING + "}}", address), encoding="utf-8")
    print(f"Built {len(PAGES)} pages in {OUT}")


if __name__ == "__main__":
    main()
