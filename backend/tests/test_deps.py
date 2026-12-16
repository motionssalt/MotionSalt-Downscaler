"""Dependency state machine (packages here are stdlib modules or names that cannot exist)."""
import subprocess
import sys
from pathlib import Path

from msd.deps import DependencyManager

OK = {"json_pkg": {"module": "json", "pip": ["x"]}}
MISSING = {"nope": {"module": "msd_no_such_module_zz", "pip": ["msd-no-such-module-zz"]}}


def test_not_run_until_checked_then_installed_without_pip():
    m = DependencyManager(packages=OK)
    assert m.state() == "not_run"
    calls = []
    assert m.ensure("json_pkg", calls.append)["state"] == "installed"
    assert calls == [] and m.state() == "installed"


def test_missing_without_install_stays_not_run():
    m = DependencyManager(packages=MISSING)
    record = m.ensure("nope", None)
    assert record["state"] == "not_run" and "ModuleNotFoundError" in record["error"]


def test_pip_failure_is_failed_with_diagnostic_and_uses_this_interpreter():
    m = DependencyManager(packages=MISSING)
    seen = []

    def pip(argv):
        seen.append((argv[:4], m.state()))
        raise RuntimeError("ERROR: No matching distribution found")

    record = m.ensure("nope", pip)
    assert seen == [([sys.executable, "-m", "pip", "install"], "installing")]
    assert record["state"] == "failed" and "No matching distribution" in record["error"]


def test_pip_success_without_import_is_not_success():
    m = DependencyManager(packages=MISSING)
    record = m.ensure("nope", lambda argv: None)
    assert record["state"] == "failed" and "Restart" in record["error"]


def test_restart_needs_verification_until_checked_again(tmp_path):
    marker = tmp_path / "m.json"
    DependencyManager(marker, "first", OK).ensure("json_pkg")
    assert DependencyManager(marker, "first", OK).state() == "not_run"
    again = DependencyManager(marker, "second", OK)
    assert again.state() == "needs_verification"
    again.ensure("json_pkg")
    assert again.state() == "installed"


def test_module_installed_after_start_is_found(tmp_path, monkeypatch):
    monkeypatch.syspath_prepend(str(tmp_path))
    packages = {"late": {"module": "msd_late_module_zz", "pip": ["x"]}}
    m = DependencyManager(packages=packages)
    assert m.check("late")[0] is None
    (tmp_path / "msd_late_module_zz.py").write_text("__version__ = '9'\n")
    assert m.check("late") == ("9", None)
    sys.modules.pop("msd_late_module_zz", None)


def test_importing_torrent_module_before_libtorrent_exists_is_not_permanent():
    """The reported bug, isolated: first import fails, the package appears, the same process must see it."""
    code = (
        "import sys; sys.modules['libtorrent']=None\n"
        "from msd import torrent\n"
        "assert torrent._load_lt()\n"
        "del sys.modules['libtorrent']\n"
        "assert torrent._load_lt() is None and torrent.lt is not None\n")
    subprocess.run([sys.executable, "-c", code], check=True, cwd=Path(__file__).resolve().parents[1])
