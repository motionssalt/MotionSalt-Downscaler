import time

from fastapi import APIRouter, Depends
from pydantic import BaseModel

from . import hardware


class Start(BaseModel):
    install_optional: bool = True


class Retry(BaseModel):
    step: str | None = None
    install_optional: bool = True


def build_router(ctx, require_auth):
    router = APIRouter(prefix="/api/v1/setup", dependencies=[Depends(require_auth)])

    @router.get("/status")
    def status():
        return ctx.setup.status()

    @router.get("/diagnostics")
    def diagnostics():  # sync on purpose: it runs subprocesses, so FastAPI uses a worker thread
        setup = ctx.setup.status()
        torrent_version, torrent_error = ctx.deps.check("libtorrent")
        return dict(
            hardware.diagnostics(),
            libtorrent={"version": torrent_version, "import_ok": torrent_version is not None, "error": torrent_error},
            dependencies=setup["dependencies"],
            setup_state=setup["state"],
            ready=setup["ready"],
            connection={"session_id": ctx.session_id, "uptime_s": round(time.time() - ctx.started, 1)},
        )

    @router.post("/start", status_code=202)
    def start(body: Start = Start()):
        return ctx.setup.start(install_optional=body.install_optional)

    @router.post("/retry", status_code=202)
    def retry(body: Retry = Retry()):
        return ctx.setup.start(retry=True, step=body.step, install_optional=body.install_optional)

    return router
