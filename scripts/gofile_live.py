"""One real guest upload of random data (2 parts) to GoFile, to check the live API shape. Prints no tokens."""
import os, sys, tempfile
from pathlib import Path
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "backend"))
from msd.package import split_file, upload_one

d = Path(tempfile.mkdtemp())
(d / "msd-test.bin").write_bytes(os.urandom(2_500_000))
parts = split_file(d / "msd-test.bin", 1_500_000, d / "p")
token = folder = None
links = set()
for p in parts:
    data = upload_one(p, token, folder)
    token = token or data.get("guestToken")
    folder = folder or data.get("parentFolder")
    links.add(data["downloadPage"])
    print(f"uploaded {p.name}: reply keys={sorted(data)} folder_reused={data.get('parentFolder') == folder}", flush=True)
print(f"parts={len(parts)} distinct_links={len(links)} guest_token_returned={bool(token)}")
