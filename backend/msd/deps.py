"""Live dependency state: the one place that says whether a package is usable by THIS process.

A package counts as installed only after `import` succeeded in the backend's own interpreter. pip's exit
code, a child-process probe or an earlier run are never enough.
"""
import importlib
import json
import os
import site
import sys
import threading
import time
from importlib import metadata

PACKAGES = {
    "libtorrent": {"module": "libtorrent", "pip": ["libtorrent>=2.0"]},
    # PyAV 17+ dropped a keyword faster-whisper 1.2.x passes to av.open (see docs/FINDINGS.md).
    "faster_whisper": {"module": "faster_whisper", "pip": ["faster-whisper>=1.0", "av>=11,<17"]},
}

NOT_RUN, INSTALLING, FAILED, INSTALLED, NEEDS_VERIFICATION = (
    "not_run", "installing", "failed", "installed", "needs_verification")


def refresh_import_system():
    """Make packages installed after interpreter start visible to `import`."""
    try:
        user = site.getusersitepackages()
        if site.ENABLE_USER_SITE and os.path.isdir(user) and user not in sys.path:
            site.addsitedir(user)
    except (AttributeError, OSError):
        pass
    importlib.invalidate_caches()


def load(module):
    """-> (module, None) or (None, 'ErrorType: message'). A native library can raise more than ImportError."""
    refresh_import_system()
    try:
        return importlib.import_module(module), None
    except Exception as exc:  # noqa: BLE001
        return None, f"{type(exc).__name__}: {str(exc)[:600]}"


def _constraint_problem(name):
    if name != "faster_whisper":
        return None
    try:
        version = metadata.version("av")
    except metadata.PackageNotFoundError:
        return None
    if int(version.split(".")[0]) >= 17:
        return f"av {version} is incompatible with faster-whisper (need av<17)"
    return None


class DependencyManager:
    def __init__(self, marker_path=None, session_id="", packages=None):
        self.lock = threading.RLock()
        self.packages = packages or PACKAGES
        self.marker_path = str(marker_path) if marker_path else None
        self.session_id = session_id
        self.items = {k: {"state": NOT_RUN, "version": None, "error": None} for k in self.packages}
        previous = self._read_marker()
        if previous and previous.get("session_id") != session_id:
            # The backend restarted on the same machine: what an earlier process verified proves nothing here.
            for name in previous.get("installed", []):
                if name in self.items:
                    self.items[name]["state"] = NEEDS_VERIFICATION

    def _read_marker(self):
        try:
            with open(self.marker_path, encoding="utf-8") as handle:
                return json.load(handle)
        except (OSError, TypeError, ValueError):
            return None

    def _write_marker(self):
        if not self.marker_path:
            return
        done = [k for k, v in self.items.items() if v["state"] == INSTALLED]
        try:
            with open(self.marker_path, "w", encoding="utf-8") as handle:
                json.dump({"session_id": self.session_id, "installed": done}, handle)
        except OSError:
            pass

    def _set(self, name, state, version=None, error=None):
        with self.lock:
            self.items[name] = {"state": state, "version": version, "error": error, "checked_at": time.time()}
            self._write_marker()
            return dict(self.items[name])

    def check(self, name):
        """Import now, in this process. -> (version, None) or (None, reason)."""
        problem = _constraint_problem(name)
        if problem:
            return None, problem
        module_name = self.packages[name]["module"]
        module, error = load(module_name)
        if module is None:
            return None, error
        version = getattr(module, "__version__", None)
        if not version:
            try:
                version = metadata.version(self.packages[name].get("dist", module_name.replace("_", "-")))
            except metadata.PackageNotFoundError:
                version = "ok"
        return str(version), None

    def ensure(self, name, pip_install=None):
        """Idempotent: skip pip when importable. `pip_install(argv)` must raise on failure.
        -> the record; state is `installed` only if the import worked afterwards."""
        version, error = self.check(name)
        if version:
            return dict(self._set(name, INSTALLED, version), installed_now=False)
        if pip_install is None:
            return self._set(name, NOT_RUN, error=error)
        argv = [sys.executable, "-m", "pip", "install", "--disable-pip-version-check", *self.packages[name]["pip"]]
        self._set(name, INSTALLING)
        try:
            pip_install(argv)
        except Exception as exc:  # noqa: BLE001
            return self._set(name, FAILED, error=f"pip install failed for {sys.executable}: {str(exc)[:900]}")
        version, error = self.check(name)
        if version:
            return dict(self._set(name, INSTALLED, version), installed_now=True)
        return self._set(name, FAILED, error=(
            f"pip reported success but {sys.executable} cannot use {name}: {error}. "
            "Restart the Colab runtime (Runtime > Restart session), run the cell again, then run Setup."))

    def state(self):
        with self.lock:
            states = [v["state"] for v in self.items.values()]
        for wanted in (INSTALLING, FAILED, NEEDS_VERIFICATION, NOT_RUN):
            if wanted in states:
                return wanted
        return INSTALLED

    def snapshot(self):
        with self.lock:
            return {"state": self.state(), "python": sys.executable,
                    "packages": {k: dict(v) for k, v in self.items.items()}}
