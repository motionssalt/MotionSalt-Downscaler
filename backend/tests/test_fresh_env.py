"""Integration in a brand-new virtualenv that does NOT have libtorrent: the real Setup installs it."""
import json
import os
import subprocess
import sys
from pathlib import Path

import pytest

HERE = Path(__file__).resolve().parent
BASE = ["fastapi>=0.115", "uvicorn[standard]>=0.29", "python-multipart>=0.0.9", "qrcode[pil]>=7.4",
        "requests>=2.31", "requests-toolbelt>=1.0"]


def make_env(path):
    subprocess.run([sys.executable, "-m", "venv", str(path)], check=True)
    python = str(path / "bin" / "python")
    subprocess.run([python, "-m", "pip", "install", "-q", *BASE], check=True, timeout=600)
    return python


def probe(python, content, session, setup=True, **env):
    cmd = [python, str(HERE / "fresh_env_probe.py"), str(content), session] + (["setup"] if setup else [])
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=900, env=dict(os.environ, **env))
    line = next((ln for ln in res.stdout.splitlines() if ln.startswith("PROBE ")), None)
    assert line, res.stdout[-3000:] + res.stderr[-3000:]
    out = json.loads(line[6:])
    if os.environ.get("MSD_FIXTURE_DIR"):
        Path(os.environ["MSD_FIXTURE_DIR"], f"{session}.json").write_text(json.dumps(out, indent=1))
    return out


@pytest.mark.skipif(os.name != "posix", reason="Linux runtime only")
def test_fresh_setup_restart_and_missing_dependency(tmp_path):
    python = make_env(tmp_path / "env")
    content = tmp_path / "content"
    content.mkdir()

    first = probe(python, content, "fresh")
    assert first["before"]["dependencies"]["state"] == "not_run" and first["before"]["ready"] is False
    assert first["magnet_before"]["body"]["error"]["code"] == "libtorrent_missing"
    after = first["after"]
    assert after["state"] == "done" and after["ready"] is True, after
    assert after["dependencies"]["packages"]["libtorrent"]["state"] == "installed"
    assert after["dependencies"]["python"] == python
    assert first["magnet_after"]["status"] == 202, first["magnet_after"]
    assert first["diagnostics"]["libtorrent"]["import_ok"] is True
    assert first["health"]["setup"]["ready"] is True

    restarted = probe(python, content, "restarted")  # new process, same machine
    assert restarted["before"]["dependencies"]["state"] == "needs_verification"
    assert restarted["before"]["ready"] is False
    assert restarted["after"]["ready"] is True
    subs = next(s for s in restarted["after"]["steps"] if s["id"] == "dependencies")["sub"]
    assert [s["state"] for s in subs] == ["skipped", "skipped"]  # nothing reinstalled

    # Genuinely missing: uninstall, and leave pip nowhere to get it from.
    subprocess.run([python, "-m", "pip", "uninstall", "-y", "-q", "libtorrent"], check=True)
    missing = probe(python, content, "missing", PIP_NO_INDEX="1", PIP_FIND_LINKS="")
    bad = missing["after"]
    assert bad["state"] == "failed" and bad["ready"] is False
    record = bad["dependencies"]["packages"]["libtorrent"]
    assert record["state"] == "failed" and "libtorrent" in record["error"]
    assert missing["magnet_after"]["body"]["error"]["code"] == "libtorrent_missing"
    assert missing["diagnostics"]["libtorrent"]["import_ok"] is False
