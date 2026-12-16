"""Wires the domain managers onto a Context."""
from .errors import busy
from .selftest import SelfTestManager
from .setup import SetupManager


class _NoJobs:
    def active_job_id(self):
        return None

    def get(self, _id):
        return {}

    def queue_length(self):
        return 0

    def cancel_all(self):
        return 0

    def close(self):
        pass


class _NoSources:
    def __init__(self, ctx):
        self.ctx = ctx

    def create_preview(self, *_args, **_kwargs):
        if getattr(self.ctx, "memguard", None) and not self.ctx.memguard.optional_load_allowed():
            raise busy("Memory is tight; optional previews paused")
        return {}

    def shed_optional(self):
        return 0

    def close(self):
        pass


def attach(ctx):
    ctx.features = {
        "torrent": True,
        "ai_subtitles": True,
        "gofile": True,
        "range_download": True,
    }
    ctx.limits = {
        "max_concurrent_downloads": 8,
        "gofile_default_split_mb": 900,
    }
    ctx.setup = SetupManager(ctx)
    ctx.selftest = SelfTestManager(ctx)
    ctx.jobs = _NoJobs()
    ctx.sources = _NoSources(ctx)
    ctx.engine = None
    ctx.managers.append(ctx.setup)
