"""Serve the real /api/v1/files router through a real cloudflared quick tunnel and time 1..8 range connections."""
import concurrent.futures as cf, hashlib, os, re, subprocess, sys, tempfile, threading, time, types, urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "backend"))
import uvicorn
from fastapi import FastAPI
from msd.routes_files import build_router

root = tempfile.mkdtemp()
data = os.urandom(64 * 1024 * 1024)
open(os.path.join(root, "f.bin"), "wb").write(data)
want = hashlib.sha256(data).hexdigest()
ctx = types.SimpleNamespace(jobs=types.SimpleNamespace(lock=threading.Lock(), jobs={"j": {"_out_root": root}}))
app = FastAPI()
app.include_router(build_router(ctx, lambda: None))
threading.Thread(target=uvicorn.run, args=(app,), kwargs={"port": 8765, "log_level": "error"}, daemon=True).start()

proc = subprocess.Popen(["./cloudflared", "tunnel", "--url", "http://127.0.0.1:8765", "--no-autoupdate"],
                        stderr=subprocess.PIPE, text=True)
base = None
for line in proc.stderr:
    m = re.search(r"https://[a-z0-9-]+\.trycloudflare\.com", line)
    if m:
        base = m.group(0)
        break
threading.Thread(target=lambda: [None for _ in proc.stderr], daemon=True).start()
url = base + "/api/v1/files/j/f.bin"


def part(a, b):
    req = urllib.request.Request(url, headers={"Range": f"bytes={a}-{b}", "User-Agent": "msd-bench"})
    with urllib.request.urlopen(req, timeout=120) as r:
        assert r.status == 206, r.status
        return r.read()


for _ in range(30):
    try:
        part(0, 0)
        break
    except Exception:
        time.sleep(3)

results = {}
try:
    for rnd in range(3):
        for n in (1, 2, 4, 8):
            step = len(data) // n
            t = time.time()
            with cf.ThreadPoolExecutor(n) as ex:
                got = b"".join(ex.map(lambda i: part(i * step, len(data) - 1 if i == n - 1 else (i + 1) * step - 1), range(n)))
            dt = time.time() - t
            assert hashlib.sha256(got).hexdigest() == want, "corrupt"
            results.setdefault(n, []).append(len(data) / dt / 1e6)
            print(f"round={rnd} connections={n} MB/s={results[n][-1]:.1f}", flush=True)
    for n, v in results.items():
        print(f"median connections={n} MB/s={sorted(v)[1]:.1f}")
finally:
    proc.kill()
