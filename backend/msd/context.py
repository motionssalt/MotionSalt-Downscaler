"""Everything the server shares. Managers are attached here; modules never import each other's singletons."""
import os
import time
import uuid

from .activity import Activity, Heartbeat, DEFAULT_INTERVAL
from .auth import new_token
from .dlog import ActivityLog
from .events import EventBus
from .probes import Probes


class Context:
    def __init__(self, token=None, session_id=None, log_dir=None, content_dir="/content",
                 probes=None, heartbeat_interval=DEFAULT_INTERVAL, ring_size=20000, start_heartbeat=True,
                 start_memguard=None, allow_private_urls=False):
        self.token = token or new_token()
        self.session_id = session_id or uuid.uuid4().hex[:12]
        self.content_dir = content_dir
        self.started = time.time()
        self.allow_private_urls = allow_private_urls   # tests only: loopback fixtures
        self.bus = EventBus(self.session_id, log_dir=(log_dir or os.path.join(content_dir, "logs")), ring_size=ring_size)
        self.bus.add_secret(self.token)
        self.alog = ActivityLog(self.bus)              # the clean "Download Activity" log
        self.activity = Activity()
        self.probes = probes or Probes(content_dir)
        self.heartbeat = Heartbeat(self.bus, self.activity, self.probes, interval=heartbeat_interval)
        if start_heartbeat:
            self.heartbeat.start()
        self.shutdown_cb = None
        self.stopping = False
        self.release_runtime = False
        self.on_job_change = None
        self.keepalive = None
        self.managers = []          # objects with .close(), closed in reverse order
        self._attach_domain()
        from .memguard import MemoryGuard
        self.memguard = MemoryGuard(self)
        if start_heartbeat if start_memguard is None else start_memguard:
            self.memguard.start()
        from .vitals import VitalsSampler
        self.vitals = VitalsSampler(self)
        if start_heartbeat:
            self.vitals.start()

    def _attach_domain(self):
        """Filled in as the domain modules exist (setup, library, jobs, processor, torrents...)."""
        from .domain import attach
        attach(self)

    def close(self):
        if self.heartbeat.is_alive():
            self.heartbeat.stop()
            self.heartbeat.join(5)
        self.memguard.stop()
        self.vitals.stop()
        for m in reversed(self.managers):
            try:
                m.close()
            except Exception:  # noqa: BLE001
                pass
        self.bus.close()
