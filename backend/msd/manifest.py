"""Q8 resume manifest: finished items are recorded on the runtime disk so a rerun can skip them.

The manifest and the outputs live on the Colab runtime. If the runtime is lost both are gone, and
nothing here can bring them back: files must be processed again.
"""
import hashlib
import json
import os
import shutil
import threading
from pathlib import Path

_lock = threading.Lock()
_IGNORED = {"target_height_label"}


def key_for(item: dict, config: dict) -> str:
    probe = item.get("probe") or {}
    ident = {
        "name": item.get("filename"),
        "size": probe.get("size_bytes"),
        "duration": probe.get("duration_s"),
        "subs": sorted(str(s.get("filename") or s.get("path") or s) for s in item.get("external_subtitles") or []),
        "config": {k: v for k, v in config.items() if k not in _IGNORED},
    }
    return hashlib.sha256(json.dumps(ident, sort_keys=True, default=str).encode()).hexdigest()


class Manifest:
    def __init__(self, path):
        self.path = Path(path)

    def _read(self) -> dict:
        try:
            return json.loads(self.path.read_text())
        except (OSError, ValueError):
            return {}

    def record(self, key: str, out_root: Path, rel_paths: list[str], result: dict):
        files = [{"path": str(out_root / r), "rel": r, "size": (out_root / r).stat().st_size} for r in rel_paths]
        with _lock:
            data = self._read()
            data[key] = {"files": files, "result": result}
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(data, default=str))
            os.replace(tmp, self.path)

    def reuse(self, key: str, out_root: Path):
        """Return (result, None) after linking finished files into out_root, or (None, reason)."""
        entry = self._read().get(key)
        if not entry:
            return None, None
        for f in entry["files"]:
            p = Path(f["path"])
            if not p.is_file() or p.stat().st_size != f["size"]:
                return None, "Finished files from an earlier run are no longer on this runtime; processing again."
        for f in entry["files"]:
            dst = out_root / f["rel"]
            if dst.exists():
                continue
            dst.parent.mkdir(parents=True, exist_ok=True)
            try:
                os.link(f["path"], dst)
            except OSError:
                shutil.copy2(f["path"], dst)
        return entry["result"], None
