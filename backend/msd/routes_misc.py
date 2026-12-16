import shutil
import threading
from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel

from .errors import ApiError


class StopInput(BaseModel):
    release_runtime: bool = True


class Clean(BaseModel):
    sources: bool = True
    outputs: bool = False


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1", dependencies=[Depends(require_auth)])

    @r.get("/selftest")
    def selftest_status():
        return ctx.selftest.status()

    @r.post("/selftest", status_code=202)
    def selftest_start():
        return ctx.selftest.start()

    @r.get("/activity")
    def activity_log(after_rev: int = 0, limit: int = 500):
        entries = ctx.alog.entries(after_rev=after_rev, limit=max(1, min(2000, limit)))
        return {
            "entries": entries,
            "rev": ctx.alog.rev,
            "cleared_rev": ctx.alog.cleared_rev,
            "latest_line": ctx.alog.latest_line(),
        }

    @r.post("/activity/clear")
    def activity_clear():
        rev = ctx.alog.clear()
        return {"rev": rev, "cleared_rev": ctx.alog.cleared_rev}

    @r.get("/activity/export")
    def activity_export(include_diagnostics: bool = False):
        text = ctx.alog.export_text(include_diagnostics=include_diagnostics)
        return Response(
            content=text,
            media_type="text/plain; charset=utf-8",
            headers={"Content-Disposition": 'attachment; filename="motionsalt-activity.log"'},
        )

    @r.post("/shutdown", status_code=202)
    def shutdown(body: StopInput | None = None):
        if not ctx.shutdown_cb:
            raise ApiError(501, "unsupported", "Stop the server process to end this local session.")
        release = True if body is None else body.release_runtime
        first = not ctx.stopping
        ctx.stopping = True
        ctx.release_runtime = release
        cancelled = ctx.jobs.cancel_all()
        if first:
            ctx.bus.info(
                "system",
                "session",
                "Stop requested from the app" + ("; the Colab runtime will be released." if release else "."),
            )
            timer = threading.Timer(0.6, ctx.shutdown_cb)
            timer.daemon = True
            timer.start()
        return {"state": "stopping", "jobs_cancelled": cancelled, "release_runtime": release}

    @r.get("/storage")
    def storage():
        def size_mb(sub):
            root = getattr(ctx.sources, "root", None)
            if not root:
                return 0.0
            d = Path_or_dir(root) / sub
            if not d.exists():
                return 0.0
            return round(sum(p.stat().st_size for p in d.rglob("*") if p.is_file()) / 1e6, 2)

        gb = round(shutil.disk_usage(ctx.content_dir).free / 1e9, 2)
        return {
            "disk_free_gb": gb,
            "sources_mb": size_mb("sources"),
            "outputs_mb": size_mb("outputs"),
            "low_disk": gb < 1.0,
        }

    @r.delete("/storage")
    def clean(body: Clean):
        count = dict(sources=0, outputs=0)
        for enabled, manager, name in ((body.sources, ctx.sources, "sources"), (body.outputs, ctx.jobs, "outputs")):
            if enabled and hasattr(manager, "list") and hasattr(manager, "delete"):
                for entry in manager.list():
                    try:
                        manager.delete(entry["id"])
                        count[name] += 1
                    except ApiError as exc:
                        if exc.status not in (404, 409):
                            raise
        return count

    return r


def Path_or_dir(root):
    from pathlib import Path
    return Path(root)
