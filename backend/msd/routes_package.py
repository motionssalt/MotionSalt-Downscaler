from fastapi import APIRouter, Depends
from pydantic import BaseModel
from .package import DEFAULT_PART_MB, PackageManager


class PackageInput(BaseModel):
    job_id: str
    zip: bool = False
    gofile: bool = False
    part_size_mb: int = DEFAULT_PART_MB
    selected_rel_paths: list[str] | None = None


def build_router(ctx, require_auth):
    packages = PackageManager(ctx)
    ctx.packages = packages
    r = APIRouter(prefix="/api/v1/package", dependencies=[Depends(require_auth)])

    @r.post("", status_code=202)
    def create(body: PackageInput):
        return packages.create(
            body.job_id,
            body.zip,
            body.gofile,
            body.part_size_mb,
            selected_rel_paths=body.selected_rel_paths,
        )

    @r.get("/{pid}")
    def get(pid: str):
        return packages.get(pid)

    @r.post("/{pid}/cancel")
    def cancel(pid: str):
        return packages.cancel(pid)

    @r.post("/{pid}/retry")
    def retry(pid: str):
        return packages.retry(pid)

    return r
