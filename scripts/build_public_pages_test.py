#!/usr/bin/env python3
"""Checks scripts/build_public_pages.py and the pages it builds, in a temporary copy of the files.

* With a test address every request link opens a mail to that address, no placeholder is left, and
  every link between the pages leads to a page and heading that exist.
* The privacy policy links to the withdrawal request page.
* A missing or malformed address fails the build, names the setting and leaves no output, also
  after a build that succeeded.
* The sources hold no address, only the placeholder.

Prints one line per check and exits 1 if any check failed. Python standard library only.
"""
import html.parser
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse

from supabase_smoke import Checks

ROOT = pathlib.Path(__file__).resolve().parent.parent
PAGES = ("privacy-policy.html", "withdrawal-request.html")
ADDRESS = "withdrawal-test@example.com"
checks = Checks()


class Page(html.parser.HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.links, self.ids = [], set()
        self.source = path.read_text(encoding="utf-8")
        self.feed(self.source)

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == "a":
            self.links.append(attrs["href"])
        if "id" in attrs:
            self.ids.add(attrs["id"])


def build(address):
    environment = {name: value for name, value in os.environ.items() if name != "LEAFDAM_CONTACT_EMAIL"}
    if address is not None:
        environment["LEAFDAM_CONTACT_EMAIL"] = address
    return subprocess.run([sys.executable, str(tmp / "scripts" / "build_public_pages.py")],
                          env=environment, capture_output=True, text=True)


with tempfile.TemporaryDirectory(prefix="leafdam-public-pages-") as directory:
    tmp = pathlib.Path(directory)
    out = tmp / "build" / "public-pages"
    for name in ("scripts/build_public_pages.py", *(f"docs/{page}" for page in PAGES)):
        (tmp / name).parent.mkdir(exist_ok=True)
        shutil.copy(ROOT / name, tmp / name)

    done = build(ADDRESS)
    checks.need("a test address builds the pages", done.returncode == 0, done.stderr)
    pages = {name: Page(out / name) for name in PAGES}
    checks.check("only the two pages are built", sorted(path.name for path in out.iterdir()) == sorted(PAGES))
    checks.check("no placeholder is left", not any("{{" in page.source for page in pages.values()))

    request = pages["withdrawal-request.html"]
    mails = [urllib.parse.urlsplit(link) for link in request.links if link.startswith("mailto:")]
    checks.check("the request link opens a mail to the test address", [mail.path for mail in mails] == [ADDRESS], mails)
    checks.check("the mail has its subject and body",
                 urllib.parse.parse_qs(mails[0].query) == {
                     "subject": ["잎담 탈퇴 요청"],
                     "body": ["잎담 계정과 데이터를 지워 주세요.\r\n\r\n가입한 이메일 주소: "]}, mails[0].query)
    checks.check("the address is also written out", f"<strong>{ADDRESS}</strong>" in request.source)
    checks.check("the privacy policy links to the request page",
                 "withdrawal-request.html" in pages["privacy-policy.html"].links)
    broken = []
    for name, page in pages.items():
        for link in page.links:
            target, _, fragment = link.partition("#")
            if link.startswith("mailto:"):
                continue
            if (target or name) not in pages or (fragment and fragment not in pages[target or name].ids):
                broken.append(f"{name}: {link}")
    checks.check("every other link leads to a built page and heading", not broken, broken)

    for label, address in (("unset", None), ("empty", ""), ("blank", "  \n")):
        build(ADDRESS)
        done = build(address)
        checks.check(f"an address that is {label} fails the build and names the setting",
                     done.returncode != 0 and "LEAFDAM_CONTACT_EMAIL is not set" in done.stderr, done)
        checks.check(f"an address that is {label} leaves no output", not out.exists())
    longest_local, longest_label = "a" * 64, "b" * 63
    for address in ("qa+leafdam@example.org", "first.last@mail-1.example.co.kr",
                    f"{longest_local}@{longest_label}.example.org"):
        done = build(address)
        checks.check(f"the address {address} is accepted",
                     done.returncode == 0
                     and f"mailto:{address}?" in (out / "withdrawal-request.html").read_text(encoding="utf-8"), done)
    for address in ("not-an-address", "a@example", "a@example.com?cc=b@example.com", "a@example.com,b@example.com",
                    '"><script>@example.com', "{{LEAFDAM_CONTACT_EMAIL}}",
                    "qa..withdrawal@example.org", ".qa@example.org", "qa.@example.org", "qa@example..org",
                    "qa@.example.org", "qa@example.org.", "qa@-example.org", "qa@example-.org", "qa@example.-org",
                    "qa@example.org-", "qa@192.0.2.1", f"{longest_local}a@example.org",
                    f"qa@{longest_label}b.example.org", "qa@" + "example." * 32 + "org"):
        build(ADDRESS)
        done = build(address)
        checks.check(f"the address {address} is refused",
                     done.returncode != 0 and "LEAFDAM_CONTACT_EMAIL" in done.stderr and not out.exists(), done)

    for page in PAGES:
        found = re.findall(r"[\w.+-]+@[\w-]+\.[\w.-]+", (tmp / "docs" / page).read_text(encoding="utf-8"))
        checks.check(f"docs/{page} holds no address", not found, found)

sys.exit(checks.finish())
