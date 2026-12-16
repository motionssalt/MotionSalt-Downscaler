"""Routes for GitHub Actions -> Colab handoff, chunked ingest, artifact pull, and live progress telemetry."""
from __future__ import annotations

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel

from .auth import extract_token


class CreateTransferSessionInput(BaseModel):
    remote_job_id: str | None = None
    expected_files: int = 0
    source_type: str = "github_actions"
    auto_process: dict | None = None


class InitUploadInput(BaseModel):
    filename: str
    rel_path: str | None = None
    size_bytes: int = 0
    sha256: str | None = None


class CompleteUploadInput(BaseModel):
    sha256: str | None = None


class FinishTransferInput(BaseModel):
    success: bool = True
    error: str | None = None
    cancelled: bool = False


class PullArtifactInput(BaseModel):
    url: str
    expected_files: list[dict] = []


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1/transfers")

    @r.get("", dependencies=[Depends(require_auth)])
    def list_sessions():
        return {"transfers": ctx.transfers.list()}

    @r.post("/sessions", status_code=201, dependencies=[Depends(require_auth)])
    def create_session(body: CreateTransferSessionInput):
        cfg = None
        if body.auto_process is not None:
            from .routes_jobs import CreateJobInput
            cfg = CreateJobInput(
                batch_id="auto",
                **{k: v for k, v in body.auto_process.items() if k != "batch_id"},
            ).model_dump(exclude={"batch_id"})
        return ctx.transfers.create_session(
            remote_job_id=body.remote_job_id,
            expected_files=body.expected_files,
            auto_process=cfg,
            source_type=body.source_type,
        )

    @r.get("/{tid}", dependencies=[Depends(require_auth)])
    def get_session(tid: str):
        return ctx.transfers.get(tid)

    @r.post("/{tid}/pull-artifact", status_code=202, dependencies=[Depends(require_auth)])
    def pull_artifact(tid: str, body: PullArtifactInput):
        return ctx.transfers.start_artifact_pull(tid, body.url, expected_files=body.expected_files)

    # Scoped transfer_token routes (or main session token) callable by the remote downloader runner:
    def _auth_runner(tid: str, request: Request):
        tok = extract_token(request.headers, None)
        ctx.transfers.authorize_runner(tid, tok)

    @r.get("/{tid}/torrent-selection")
    def torrent_selection(tid: str, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.runner_torrent(tid)

    @r.post("/{tid}/events")
    def post_event(tid: str, payload: dict, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.ingest_event(tid, payload)

    @r.post("/{tid}/upload/init")
    def init_upload(tid: str, body: InitUploadInput, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.init_upload(tid, body.filename, body.rel_path, body.size_bytes, body.sha256)

    @r.put("/{tid}/upload/{uid}/chunk")
    async def upload_chunk(tid: str, uid: str, request: Request, offset: int = 0):
        _auth_runner(tid, request)
        raw = await request.body()
        return ctx.transfers.write_chunk(tid, uid, offset, raw)

    @r.post("/{tid}/upload/{uid}/complete")
    def complete_upload(tid: str, uid: str, body: CompleteUploadInput, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.complete_upload(tid, uid, sha256_hex=body.sha256)

    @r.post("/{tid}/finish")
    def finish_transfer(tid: str, body: FinishTransferInput, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.finish(tid, success=body.success, error=body.error, cancelled=body.cancelled)

    @r.post("/{tid}/cancel")
    def cancel_transfer(tid: str, request: Request):
        _auth_runner(tid, request)
        return ctx.transfers.cancel(tid)

    return r
