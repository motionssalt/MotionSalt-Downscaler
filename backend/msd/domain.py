"""Wires the domain managers onto a Context."""
from .jobs import JobManager
from .selftest import SelfTestManager
from .setup import SetupManager
from .sources import SourceManager
from .torrent import TorrentManager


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
    ctx.jobs = JobManager(ctx)
    ctx.engine = None
    ctx.managers.extend([ctx.setup, ctx.torrents, ctx.sources, ctx.jobs])
