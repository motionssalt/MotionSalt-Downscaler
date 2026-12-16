"""Run inside a fresh virtualenv by test_fresh_env.py. Real backend, real HTTP API, real pip."""
import json
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import requests  # noqa: E402

from msd.context import Context  # noqa: E402
from msd.launcher import start_server  # noqa: E402

content, session = sys.argv[1], sys.argv[2]
ctx = Context(content_dir=content, session_id=session, start_heartbeat=False)
server = start_server(ctx)
base = f"http://127.0.0.1:{server.port}/api/v1"
auth = {"Authorization": "Bearer " + ctx.token}
get = lambda p: requests.get(base + p, headers=auth, timeout=120).json()  # noqa: E731


def magnet():
    r = requests.post(base + "/inputs/torrent/magnet", headers=auth, timeout=60, json={
        "uri": "magnet:?xt=urn:btih:" + "a" * 40, "torrent_ack": True, "metadata_timeout_s": 1})
    return {"status": r.status_code, "body": r.json()}


out = {"before": get("/setup/status"), "magnet_before": magnet()}
if len(sys.argv) > 3:
    requests.post(base + "/setup/start", headers=auth, json={"install_optional": True}, timeout=30)
    deadline = time.monotonic() + 600
    while (status := get("/setup/status"))["state"] == "running" and time.monotonic() < deadline:
        time.sleep(1)
    out.update(after=status, magnet_after=magnet(), diagnostics=get("/setup/diagnostics"),
               health=get("/health"))
server.stop()
ctx.close()
print("PROBE " + json.dumps(out))
