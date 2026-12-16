"""Wires the domain managers onto a Context."""
from .selftest import SelfTestManager
from .setup import SetupManager
from .sources import SourceManager
from .torrent import TorrentManager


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
    ctx.torrents = TorrentManager(ctx)
    ctx.sources = SourceManager(ctx)
    ctx.jobs = _NoJobs()
    ctx.engine = None
    ctx.managers.extend([ctx.setup, ctx.torrents, ctx.sources])
