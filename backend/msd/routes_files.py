"""Authenticated file server for a job's own outputs (Q6).

Design notes (see docs/FINDINGS.md for the Colab FAQ "media serving" caveat):
- Only files inside the job's outputs folder are served; paths are resolved and checked.
- Full HTTP Range support (single range, open-ended, suffix) so the phone can run several
  connections, resume, and re-split segments. HEAD is supported.
- A strong ETag (size+mtime) lets the client detect that a file changed between resumes.
- GET /api/v1/files/{jid} lists the files with sha256 so the client can verify integrity.
"""
import hashlib
import os
import re
from pathlib import Path

from fastapi import APIRouter, Depends, Request
from fastapi.responses import Response, StreamingResponse

from .errors import ApiError, not_found

CHUNK = 1024 * 256
_RANGE = re.compile(r"^bytes=(\d*)-(\d*)$")
_sha_cache: dict = {}


def parse_range(header, size):
    """Return (start, end_inclusive) or None for no/ignored header; raise ApiError(416) if unsatisfiable."""
    if not header:
        return None
    m = _RANGE.match(header.strip())
    if not m:
        return None  # multi-range or garbage: RFC 7233 allows ignoring it and sending 200
    a, b = m.group(1), m.group(2)
    if a == "" and b == "":
        return None
    if a == "":  # suffix
        n = int(b)
        if n == 0:
            raise ApiError(416, "range_not_satisfiable", "empty suffix range")
        return max(0, size - n), size - 1
    start = int(a)
    end = int(b) if b != "" else size - 1
    if start >= size or end < start:
        raise ApiError(416, "range_not_satisfiable", f"range outside 0..{size - 1}")
    return start, min(end, size - 1)


def sha256_of(path: Path) -> str:
    st = path.stat()
    key = (str(path), st.st_size, st.st_mtime_ns)
    hit = _sha_cache.get(key)
    if hit:
        return hit
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for blk in iter(lambda: f.read(1 << 20), b""):
            h.update(blk)
    _sha_cache[key] = h.hexdigest()
    return _sha_cache[key]


def etag_of(path: Path) -> str:
    st = path.stat()
    return f'"{st.st_size:x}-{st.st_mtime_ns:x}"'


def _iter_file(path: Path, start: int, length: int):
    with open(path, "rb") as f:
        f.seek(start)
        left = length
        while left > 0:
            data = f.read(min(CHUNK, left))
            if not data:
                break
            left -= len(data)
            yield data


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1/files", dependencies=[Depends(require_auth)])

    def out_root(jid: str) -> Path:
        with ctx.jobs.lock:
            j = ctx.jobs.jobs.get(jid)
            if not j:
                raise not_found("Job")
            return Path(j["_out_root"]).resolve()

    def resolve(jid: str, rel: str) -> Path:
        root = out_root(jid)
        p = (root / rel).resolve()
        if root != p and root not in p.parents or not p.is_file():
            raise not_found("File")
        return p

    @r.get("/{jid}")
    def list_files(jid: str, checksums: bool = True, package: bool = False):
        """package=true lists only the ZIP built by Q7; otherwise only the job's own output files."""
        root = out_root(jid)
        files = []
        if root.exists():
            for p in sorted(root.rglob("*")):
                parts = p.relative_to(root).parts
                wanted = (parts[0] == "_packages" and len(parts) == 2 and p.suffix == ".zip") if package else parts[0] != "_packages"
                if p.is_file() and wanted:
                    files.append({
                        "rel_path": str(p.relative_to(root)).replace("\\", "/"),
                        "filename": p.name,
                        "size_bytes": p.stat().st_size,
                        "etag": etag_of(p),
                        "sha256": sha256_of(p) if checksums else None,
                    })
        return {"job_id": jid, "files": files,
                "total_bytes": sum(f["size_bytes"] for f in files)}

    def serve(jid: str, rel: str, request: Request, head: bool):
        p = resolve(jid, rel)
        size = p.stat().st_size
        etag = etag_of(p)
        base = {"Accept-Ranges": "bytes", "ETag": etag, "Cache-Control": "no-store",
                "Content-Type": "application/octet-stream",
                "Content-Disposition": "attachment; filename*=UTF-8''" + _quote(p.name)}
        ir = request.headers.get("if-range")
        rng = parse_range(request.headers.get("range"), size)
        if rng and ir and ir.strip() != etag:
            rng = None  # file changed since the client started: restart from byte 0 with a 200
        if rng is None:
            hdrs = {**base, "Content-Length": str(size)}
            if head:
                return Response(status_code=200, headers=hdrs)
            return StreamingResponse(_iter_file(p, 0, size), status_code=200, headers=hdrs)
        start, end = rng
        length = end - start + 1
        hdrs = {**base, "Content-Length": str(length), "Content-Range": f"bytes {start}-{end}/{size}"}
        if head:
            return Response(status_code=206, headers=hdrs)
        return StreamingResponse(_iter_file(p, start, length), status_code=206, headers=hdrs)

    @r.get("/{jid}/{rel:path}")
    def get_file(jid: str, rel: str, request: Request):
        return serve(jid, rel, request, head=False)

    @r.head("/{jid}/{rel:path}")
    def head_file(jid: str, rel: str, request: Request):
        return serve(jid, rel, request, head=True)

    return r


def _quote(name: str) -> str:
    from urllib.parse import quote
    return quote(name, safe="")
