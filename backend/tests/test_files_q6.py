import hashlib
import os

import pytest

from msd.routes_files import parse_range


@pytest.fixture
def jid(ctx):
    root = ctx.jobs.root / "jobx" / "outputs"
    (root / "sub").mkdir(parents=True)
    data = os.urandom(1_000_003)
    (root / "sub" / "Ep 01 [x].mkv").write_bytes(data)
    (root / "a.srt").write_bytes(b"1\n00:00:00,000 --> 00:00:01,000\nhi\n")
    ctx.jobs.jobs["jobx"] = {"id": "jobx", "state": "completed", "_out_root": str(root)}
    ctx._data = data
    return "jobx"


def test_parse_range():
    assert parse_range(None, 100) is None
    assert parse_range("bytes=0-9", 100) == (0, 9)
    assert parse_range("bytes=90-", 100) == (90, 99)
    assert parse_range("bytes=-10", 100) == (90, 99)
    assert parse_range("bytes=50-500", 100) == (50, 99)
    assert parse_range("bytes=0-1,5-6", 100) is None
    with pytest.raises(Exception):
        parse_range("bytes=100-", 100)


def test_full_get_and_head(client, ctx, jid):
    url = f"/api/v1/files/{jid}/sub/Ep 01 [x].mkv"
    h = client.head(url)
    assert h.status_code == 200 and h.headers["accept-ranges"] == "bytes"
    assert int(h.headers["content-length"]) == len(ctx._data)
    g = client.get(url)
    assert g.status_code == 200 and g.content == ctx._data


def test_range_206(client, ctx, jid):
    url = f"/api/v1/files/{jid}/sub/Ep 01 [x].mkv"
    r = client.get(url, headers={"Range": "bytes=1000-1999"})
    assert r.status_code == 206
    assert r.headers["content-range"] == f"bytes 1000-1999/{len(ctx._data)}"
    assert r.content == ctx._data[1000:2000]
    r = client.get(url, headers={"Range": "bytes=-5"})
    assert r.content == ctx._data[-5:]


def test_range_416_and_ifrange(client, ctx, jid):
    url = f"/api/v1/files/{jid}/sub/Ep 01 [x].mkv"
    assert client.get(url, headers={"Range": "bytes=99999999-"}).status_code == 416
    r = client.get(url, headers={"Range": "bytes=0-9", "If-Range": '"stale"'})
    assert r.status_code == 200 and len(r.content) == len(ctx._data)
    etag = client.head(url).headers["etag"]
    r = client.get(url, headers={"Range": "bytes=0-9", "If-Range": etag})
    assert r.status_code == 206


def test_listing_checksums(client, ctx, jid):
    r = client.get(f"/api/v1/files/{jid}").json()
    big = [f for f in r["files"] if f["filename"].endswith(".mkv")][0]
    assert big["sha256"] == hashlib.sha256(ctx._data).hexdigest()
    assert big["size_bytes"] == len(ctx._data)
    assert r["total_bytes"] == len(ctx._data) + 33 or r["total_bytes"] > len(ctx._data)


def test_traversal_and_auth(client, ctx, jid, tmp_path):
    (tmp_path / "secret.txt").write_text("x")
    for bad in ("../../secret.txt", "..%2F..%2Fsecret.txt", "sub", "nope.mkv"):
        assert client.get(f"/api/v1/files/{jid}/{bad}").status_code == 404
    assert client.get("/api/v1/files/nojob/a.srt").status_code == 404
    client.headers.pop("Authorization")
    assert client.get(f"/api/v1/files/{jid}/a.srt").status_code == 401
