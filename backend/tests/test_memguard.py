import threading
import time

import pytest

from msd import memguard
from msd.memguard import MemoryGuard, level_for, tree_rss_mb


@pytest.mark.parametrize("used,total,expected", [
    (2000, 12000, "ok"), (9000, 12000, "ok"), (9700, 12000, "high"), (10900, 12000, "critical"),
    (11000, 12000, "critical"), (0, 0, "ok"), (10600, 12000, "critical"),  # <1.5 GB left
])
def test_level_table(used, total, expected):
    assert level_for(used, total) == expected


class Probes:
    def __init__(self, used):
        self.used = used

    def ram(self):
        return self.used, 12000


class FakeEngine:
    def __init__(self):
        self.paused = []

    def pid(self):
        return 4242

    def pause_for(self, seconds, still_wanted=lambda: True):
        self.paused.append(seconds)
        return True


class FakeSources:
    def __init__(self):
        self.shed = 0

    def shed_optional(self):
        self.shed += 1
        return 1


class Bus:
    def __init__(self):
        self.events = []

    def emit(self, level, source, stage, message, **kw):
        self.events.append((level, message, kw))

    def warn(self, source, stage, message, **kw):
        self.events.append(("warn", message, kw))


class Ctx:
    def __init__(self, used):
        self.probes, self.engine, self.sources, self.bus = Probes(used), FakeEngine(), FakeSources(), Bus()


def test_high_sheds_optional_load_but_does_not_slow_the_engine():
    ctx = Ctx(9800)
    g = MemoryGuard(ctx)
    assert g.step() == "high"
    assert ctx.sources.shed == 1 and ctx.engine.paused == []
    assert not g.optional_load_allowed()
    assert any("memory is high" in m for _, m, _ in ctx.bus.events)  # always says why


def test_critical_sheds_first_then_slows_with_a_cap():
    ctx = Ctx(11500)
    g = MemoryGuard(ctx, max_pause_s=4.0, pause_slice=1.5, clock=lambda: 100.0)
    assert g.step() == "critical"
    assert ctx.sources.shed == 1 and ctx.engine.paused == [1.5]
    g.step()
    assert ctx.engine.paused == [1.5, 1.5]
    g.step()  # 4.5 > 4.0 cap inside the same minute: no third pause, never starves the job
    assert ctx.engine.paused == [1.5, 1.5]


def test_recovery_is_logged_and_allows_optional_work_again():
    ctx = Ctx(11500)
    g = MemoryGuard(ctx)
    g.step()
    ctx.probes.used = 3000
    assert g.step() == "ok" and g.optional_load_allowed()
    assert any("back to normal" in m for _, m, _ in ctx.bus.events)


def test_guard_thread_survives_errors():
    ctx = Ctx(1000)
    ctx.probes.ram = lambda: (_ for _ in ()).throw(RuntimeError("boom"))
    g = MemoryGuard(ctx, interval=0.01)
    g.start()
    time.sleep(0.1)
    assert g.is_alive()
    g.stop()


def test_tree_rss_counts_children():
    import subprocess, sys
    p = subprocess.Popen([sys.executable, "-c", "import time;a=bytearray(60*1024*1024);a[::4096]=b'x'*len(a[::4096]);time.sleep(5)"])
    try:
        time.sleep(1.0)
        import os
        assert tree_rss_mb(os.getpid()) >= 60
    finally:
        p.kill()
        p.wait()


def test_previews_refused_when_memory_is_tight(ctx):
    from msd.errors import ApiError
    ctx.memguard.level = "high"
    ctx.setup.status = lambda: {"state": "done"}
    with pytest.raises(ApiError) as e:
        ctx.sources.create_preview("nope", 0, {})
    assert e.value.code == "busy"
