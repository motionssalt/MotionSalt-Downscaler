"""Wires the domain managers onto a Context."""
import os

from .deps import DependencyManager
from .github_bridge import GitHubActionsBridge
from .jobs import JobManager
from .selftest import SelfTestManager
from .setup import SetupManager
from .sources import SourceManager
from .torrent import TorrentManager
from .transfers import TransferManager


def attach(ctx):
    ctx.features = {
        "torrent": True,
        "ai_subtitles": True,
        "gofile": True,
        "range_download": True,
        "github_transfers": True,
        "github_bridge": True,
    }
    ctx.limits = {
        "max_concurrent_downloads": 8,
        "gofile_default_split_mb": 900,
    }
    ctx.deps = DependencyManager(os.path.join(ctx.content_dir, ".msd-deps.json"), ctx.session_id)
    ctx.setup = SetupManager(ctx)
    ctx.selftest = SelfTestManager(ctx)
    ctx.torrents = TorrentManager(ctx)
    ctx.sources = SourceManager(ctx)
    ctx.jobs = JobManager(ctx)
    ctx.transfers = TransferManager(ctx)
    ctx.github = GitHubActionsBridge(ctx)
    ctx.engine = None
    ctx.managers.extend([ctx.setup, ctx.torrents, ctx.sources, ctx.jobs, ctx.transfers, ctx.github])
