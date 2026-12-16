from fastapi import APIRouter, Depends, File, Form, UploadFile
from pydantic import BaseModel


class LinksInput(BaseModel):
    urls: list[str]
    connections: int = 4
    parallel: int = 1  # files downloaded at the same time (1-4)
    # When set, every video is processed with this config as soon as it has downloaded (same fields as POST /jobs, minus batch_id).
    auto_process: dict | None = None


class MagnetInput(BaseModel):
    uri: str
    torrent_ack: bool = False
    metadata_timeout_s: float = 60.0


class TorrentSelectInput(BaseModel):
    file_indices: list[int]
    # Same meaning as LinksInput.auto_process: process every video as soon as it has finished downloading.
    auto_process: dict | None = None


class GitHubTorrentSelectInput(TorrentSelectInput):
    colab_url: str


class BatchSelectInput(BaseModel):
    selected_ids: list[str] | None = None
    select_all: bool | None = None


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1/inputs", dependencies=[Depends(require_auth)])

    @r.post("/links", status_code=202)
    def add_links(body: LinksInput):
        cfg = None
        if body.auto_process is not None:
            from .routes_jobs import CreateJobInput
            cfg = CreateJobInput(batch_id="auto", **{k: v for k, v in body.auto_process.items() if k != "batch_id"}).model_dump(exclude={"batch_id"})
        return ctx.sources.add_links(body.urls, connections=body.connections, auto_process=cfg, parallel=body.parallel)

    @r.post("/torrent/magnet", status_code=202)
    def add_magnet(body: MagnetInput):
        return ctx.torrents.add_magnet(
            body.uri,
            torrent_ack=body.torrent_ack,
            metadata_timeout_s=body.metadata_timeout_s,
        )

    @r.post("/torrent/upload", status_code=202)
    async def upload_torrent(
        file: UploadFile = File(...),
        torrent_ack: bool = Form(False),
        metadata_timeout_s: float = Form(60.0),
    ):
        raw = await file.read(10 * 1024 * 1024)
        return ctx.torrents.add_torrent_file(
            file.filename or "upload.torrent",
            raw,
            torrent_ack=torrent_ack,
            metadata_timeout_s=metadata_timeout_s,
        )

    @r.get("/torrent/{tid}")
    def torrent_status(tid: str):
        return ctx.torrents.get(tid)

    @r.post("/torrent/{tid}/retry_metadata")
    def torrent_retry_metadata(tid: str, metadata_timeout_s: float | None = None):
        return ctx.torrents.retry_metadata(tid, metadata_timeout_s=metadata_timeout_s)

    @r.post("/torrent/{tid}/select")
    def torrent_select(tid: str, body: TorrentSelectInput):
        cfg = None
        if body.auto_process is not None:
            from .routes_jobs import CreateJobInput
            cfg = CreateJobInput(batch_id="auto", **{k: v for k, v in body.auto_process.items() if k != "batch_id"}).model_dump(exclude={"batch_id"})
        return ctx.torrents.select_and_download(tid, body.file_indices, auto_process=cfg)

    @r.post("/torrent/{tid}/github-select", status_code=202)
    def github_torrent_select(tid: str, body: GitHubTorrentSelectInput):
        cfg = None
        if body.auto_process is not None:
            from .routes_jobs import CreateJobInput
            cfg = CreateJobInput(batch_id="auto", **{k: v for k, v in body.auto_process.items() if k != "batch_id"}).model_dump(exclude={"batch_id"})
        return ctx.torrents.dispatch_selected(tid, body.file_indices, colab_url=body.colab_url, auto_process=cfg)

    @r.post("/torrent/{tid}/pause")
    def torrent_pause(tid: str):
        return ctx.torrents.pause(tid)

    @r.post("/torrent/{tid}/resume")
    def torrent_resume(tid: str):
        return ctx.torrents.resume(tid)

    @r.post("/torrent/{tid}/cancel")
    def torrent_cancel(tid: str):
        return ctx.torrents.cancel(tid)

    @r.post("/torrent/{tid}/import")
    def torrent_import_to_batch(tid: str):
        return ctx.sources.import_torrent_selection(tid)

    @r.get("/batches")
    def list_batches():
        return {"batches": ctx.sources.list()}

    @r.get("/batches/{bid}")
    def get_batch(bid: str):
        return ctx.sources.get_batch(bid)

    @r.post("/batches/{bid}/select")
    def select_batch(bid: str, body: BatchSelectInput):
        return ctx.sources.select_items(bid, selected_ids=body.selected_ids, select_all=body.select_all)

    @r.post("/batches/{bid}/cancel")
    def cancel_batch(bid: str):
        return ctx.sources.cancel_batch(bid)

    @r.get("/downloads")
    def download_activity():
        return {
            "torrents": ctx.torrents.list(),
            "batches": ctx.sources.list(),
            "activity_rev": ctx.alog.rev,
            "latest_line": ctx.alog.latest_line(),
        }

    return r
