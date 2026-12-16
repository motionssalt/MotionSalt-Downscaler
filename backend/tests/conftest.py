import os

os.environ["MSD_RV_URL"] = ""  # unit tests never talk to the deployed Worker
import os
import sys

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from msd.context import Context  # noqa: E402
from msd.server import create_app  # noqa: E402


class FakeProbes:
    def __init__(self):
        self.gpu_util = 50.0
        self.cpu = 0.0

    def gpu(self):
        return {"name": "Fake T4", "mem_total_mb": 15360.0, "mem_used_mb": 1000.0,
                "util": self.gpu_util, "temp_c": 55.0}

    def cpu_pct(self):
        return 3.0

    def ram(self):
        return 2000, 12000

    def disk_free_gb(self):
        return 50.0

    def tree_cpu_pct(self, pid):
        return self.cpu


@pytest.fixture
def ctx(tmp_path):
    c = Context(token="t" * 32, session_id="sess1", log_dir=str(tmp_path / "logs"),
                content_dir=str(tmp_path), probes=FakeProbes(), start_heartbeat=False)
    yield c
    c.close()


@pytest.fixture
def client(ctx):
    with TestClient(create_app(ctx)) as c:
        c.headers.update({"Authorization": "Bearer " + ctx.token})
        yield c
