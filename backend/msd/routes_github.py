"""Authenticated routes allowing Colab to communicate directly with GitHub Actions."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel


class GitHubConfigureInput(BaseModel):
    pat: str
    owner: str
    repo: str
    default_branch: str = "main"


class GitHubDispatchInput(BaseModel):
    urls: list[str]
    colab_url: str | None = None
    transfer_mode: str = "auto"
    connections: int = 4
    job_id: str | None = None
    auto_process: dict | None = None


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1/github", dependencies=[Depends(require_auth)])

    @r.get("/status")
    def status():
        return ctx.github.status()

    @r.post("/configure")
    def configure(body: GitHubConfigureInput):
        return ctx.github.configure(
            pat=body.pat,
            owner=body.owner,
            repo=body.repo,
            default_branch=body.default_branch,
        )

    @r.delete("/configure")
    def disconnect():
        return ctx.github.disconnect()

    @r.post("/dispatch", status_code=202)
    def dispatch(body: GitHubDispatchInput, request: Request):
        cfg = None
        if body.auto_process is not None:
            from .routes_jobs import CreateJobInput
            cfg = CreateJobInput(
                batch_id="auto",
                **{k: v for k, v in body.auto_process.items() if k != "batch_id"},
            ).model_dump(exclude={"batch_id"})
        resolved_url = (body.colab_url or "").strip() or None
        if not resolved_url:
            host = request.headers.get("x-forwarded-host") or request.headers.get("host")
            proto = request.headers.get("x-forwarded-proto") or request.url.scheme or "https"
            if host and not host.startswith(("127.0.0.1", "localhost", "testserver")):
                resolved_url = f"{proto}://{host}".rstrip("/")
        return ctx.github.dispatch(
            urls=body.urls,
            colab_url=resolved_url,
            transfer_mode=body.transfer_mode,
            connections=body.connections,
            auto_process=cfg,
            job_id=body.job_id,
        )

    @r.post("/cancel/{job_id}")
    def cancel(job_id: str):
        return ctx.github.cancel(job_id)

    return r
