"""Keep heavy work from starving the notebook kernel (keep-alive round, K1).

Free Colab has about 2 vCPUs. Setup (pip, engine builds) and jobs (engine worker, ffmpeg) can saturate
both, which makes the kernel slow to answer Colab's own checks. Every heavy child process is therefore
started at a lower CPU and I/O priority and with its numeric thread pools capped so one core stays free.
The kernel (and with it the executing cell that does the keep-alive) runs at normal priority.

Design notes
* Priority is applied with the `nice` / `ionice` programs as a command prefix (they exec the real
  program, so the PID and process group stay the same). `preexec_fn` is deliberately not used: it runs
  Python code in a forked child of a multi-threaded process, which can deadlock.
* Each helper is probed once; if a program is missing or refuses (restricted container), the command is
  returned unchanged. A prefix must never be able to stop a job from starting.
* Thread caps use `setdefault`: a developer can still override them through the environment.
"""
import os
import shutil
import subprocess
import threading

NICE = 10
IO_CLASS, IO_LEVEL = 2, 7  # best effort, lowest level (class 3 "idle" could stall a download forever)
THREAD_VARS = ("OMP_NUM_THREADS", "MKL_NUM_THREADS", "OPENBLAS_NUM_THREADS", "NUMEXPR_NUM_THREADS",
               "VECLIB_MAXIMUM_THREADS", "ORT_NUM_THREADS")
_lock = threading.Lock()
_cache = {}


def cpus():
    try:
        return max(1, len(os.sched_getaffinity(0)))
    except (AttributeError, OSError):
        return max(1, os.cpu_count() or 1)


def thread_cap():
    """Leave one core free for the kernel; never go below one thread."""
    return max(1, cpus() - 1)


def _works(argv):
    try:
        return subprocess.run(argv, capture_output=True, timeout=5).returncode == 0
    except (OSError, subprocess.SubprocessError):
        return False


def _prefix(nice):
    key = ("prefix", nice)
    with _lock:
        if key in _cache:
            return _cache[key]
    prefix = []
    n = shutil.which("nice")
    if n and _works([n, "-n", str(nice), "true"]):
        prefix += [n, "-n", str(nice)]
    io = shutil.which("ionice")
    if io and _works([io, f"-c{IO_CLASS}", f"-n{IO_LEVEL}", "true"]):
        prefix += [io, f"-c{IO_CLASS}", f"-n{IO_LEVEL}"]
    with _lock:
        _cache[key] = prefix
    return prefix


def enabled():
    return os.environ.get("MSU_NO_PRIORITY", "") not in ("1", "true", "yes")


def low_priority(command, nice=NICE):
    """`command` (a list) prefixed so it runs niced; unchanged when disabled or unsupported."""
    command = list(command)
    if not enabled():
        return command
    return _prefix(nice) + command


def child_env(env=None):
    """Environment for a heavy child: thread pools capped (unless the caller set them), memory arenas bounded."""
    out = dict(os.environ if env is None else env)
    if enabled():
        cap = str(thread_cap())
        for name in THREAD_VARS:
            out.setdefault(name, cap)
        out.setdefault("MALLOC_ARENA_MAX", "2")
    return out


def nice_of(pid):
    """Nice value of a process (None if it is gone); used by tests and the diagnostics."""
    try:
        with open(f"/proc/{int(pid)}/stat") as handle:
            return int(handle.read().rsplit(")", 1)[1].split()[16])
    except (OSError, ValueError, IndexError):
        return None


def warm():
    """Probe `nice`/`ionice` now (session start) so no probe process ever runs during the live phase."""
    if enabled():
        _prefix(NICE)
