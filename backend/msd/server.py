"""FastAPI app factory. Token-gated, no CORS, no docs routes."""
import asyncio
import importlib
import time

from fastapi import APIRouter, Depends, FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from .auth import extract_token, token_ok
from .errors import ApiError
from .version import API_VERSION, MIN_APP_VERSION

ROUTE_MODULES = ["routes_setup", "routes_inputs", "routes_jobs", "routes_files", "routes_package", "routes_transfers", "routes_github", "routes_misc"]


def create_app(ctx):
    app = FastAPI(title="MotionSalt Downscaler backend", docs_url=None, redoc_url=None, openapi_url=None)
    app.state.ctx = ctx

    @app.exception_handler(ApiError)
    async def _api_error(_req, exc):
        return JSONResponse(exc.body(), status_code=exc.status)

    @app.exception_handler(RequestValidationError)
    async def _validation(_req, exc):
        det = [{"key": ".".join(str(x) for x in e.get("loc", [])[1:]), "message": e.get("msg", "")}
               for e in exc.errors()]
        return JSONResponse({"error": {"code": "invalid_params", "message": "invalid request",
                                       "detail": det}}, status_code=422)

    @app.exception_handler(404)
    async def _nf(_req, _exc):
        return JSONResponse({"error": {"code": "not_found", "message": "not found"}}, status_code=404)

    async def require_auth(request: Request):
        tok = extract_token(request.headers, None)
        if not token_ok(tok, ctx.token):
            raise ApiError(401, "unauthorized", "missing or wrong token")

    api = APIRouter(prefix="/api/v1", dependencies=[Depends(require_auth)])

    @api.get("/health")
    def health():  # sync: it takes locks, so it runs in a worker thread, never on the event loop
        setup = ctx.setup.status() if getattr(ctx, "setup", None) else {"state": "idle", "percent": 0, "current_step": None}
        jobs = ctx.jobs
        gpu = getattr(ctx.probes, "cached_gpu", ctx.probes.gpu)()
        return {
            "api_version": API_VERSION, "min_app_version": MIN_APP_VERSION,
            "session_id": ctx.session_id, "runtime_id": getattr(ctx, "runtime_id", ""),
            "uptime_s": round(time.time() - ctx.started, 1), "server_time": time.time(),
            "gpu": ({"available": True, **gpu} if gpu else None),
            "setup": {"state": setup.get("state"), "percent": setup.get("percent", 0),
                      "current_step": setup.get("current_step"), "ready": setup.get("ready", False),
                      "dependency_state": (setup.get("dependencies") or {}).get("state", "not_run")},
            "active_job": jobs.active_job_id() if jobs else None,
            "queue_length": jobs.queue_length() if jobs else 0,
            "disk_free_gb": ctx.probes.disk_free_gb(),
            "watchdog": ctx.heartbeat.state, "last_seq": ctx.bus.last_seq,
            "activity_rev": ctx.alog.rev,
        }

    @api.get("/capabilities")
    async def capabilities():
        return {"api_version": API_VERSION, "min_app_version": MIN_APP_VERSION,
                "features": getattr(ctx, "features", {}), "limits": getattr(ctx, "limits", {})}

    @api.get("/logs")
    async def logs(after: int = 0, limit: int = 500, wait: float = 0, vafter: int = -1):
        limit = max(1, min(5000, limit))
        wait = max(0.0, min(25.0, wait))
        evs = await asyncio.to_thread(ctx.bus.since, after, limit)
        if not evs and wait > 0:
            await ctx.bus.wait_new(after, wait)
            evs = await asyncio.to_thread(ctx.bus.since, after, limit)
        last = evs[-1]["seq"] if evs else after
        out = {"events": evs, "last_seq": ctx.bus.last_seq, "has_more": last < ctx.bus.last_seq,
               "session_id": ctx.session_id}
        if vafter >= 0:
            out["vitals"] = ctx.bus.vitals_since(vafter, 30)
            out["last_vseq"] = ctx.bus.last_vseq
        return out

    app.include_router(api)

    for name in ROUTE_MODULES:
        try:
            mod = importlib.import_module(f"msd.{name}")
        except ModuleNotFoundError as e:
            if e.name == f"msd.{name}":
                continue
            raise
        app.include_router(mod.build_router(ctx, require_auth))

    @app.websocket("/api/v1/stream")
    async def stream(ws: WebSocket):
        tok = extract_token(ws.headers, ws.query_params)
        await ws.accept()
        if not token_ok(tok, ctx.token):
            await ws.close(code=4401)
            return
        try:
            after = max(0, int(ws.query_params.get("after", "0")))
        except ValueError:
            after = 0
        try:
            vlast = int(ws.query_params.get("vafter", ctx.bus.last_vseq - 1))
        except ValueError:
            vlast = ctx.bus.last_vseq - 1
        last = after
        try:
            await ws.send_json({"kind": "hello", "last_seq": ctx.bus.last_seq, "session_id": ctx.session_id})
            while True:
                evs = await asyncio.to_thread(ctx.bus.since, last, 500)
                if evs:
                    for e in evs:
                        await ws.send_json(e)
                    last = evs[-1]["seq"]
                    continue
                vit = ctx.bus.vitals_since(vlast, 30)
                if vit:
                    for v in vit:
                        await ws.send_json(v)
                    vlast = vit[-1]["vseq"]
                    continue
                if not await ctx.bus.wait_new(last, 15):
                    await ws.send_json({"kind": "ping", "ts": time.time()})
        except (WebSocketDisconnect, RuntimeError):
            return

    return app
