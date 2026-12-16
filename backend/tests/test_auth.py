import pytest
from starlette.websockets import WebSocketDisconnect

from msd.auth import token_ok, extract_token


def test_token_ok_constant_time_api():
    assert token_ok("abc", "abc")
    assert not token_ok("abd", "abc")
    assert not token_ok("", "abc")
    assert not token_ok(None, "abc")


def test_extract_token_variants():
    assert extract_token({"authorization": "Bearer xyz"}) == "xyz"
    assert extract_token({"x-downscaler-token": "xyz"}) == "xyz"
    assert extract_token({}, {"token": "q"}) == "q"
    assert extract_token({}) is None


def test_rejects_missing_and_bad_tokens(client, ctx):
    bad = client.get("/api/v1/health", headers={"Authorization": "Bearer nope"})
    assert bad.status_code == 401
    assert bad.json()["error"]["code"] == "unauthorized"
    none = client.get("/api/v1/health", headers={"Authorization": ""})
    assert none.status_code == 401
    for path in ("/api/v1/capabilities", "/api/v1/logs"):
        assert client.get(path, headers={"Authorization": "Bearer x"}).status_code == 401


def test_accepts_both_header_styles(client, ctx):
    assert client.get("/api/v1/health", headers={"Authorization": "Bearer " + ctx.token}).status_code == 200
    assert client.get("/api/v1/health", headers={"Authorization": "", "X-Downscaler-Token": ctx.token}).status_code == 200


def test_query_token_not_accepted_for_http(client, ctx):
    r = client.get("/api/v1/health?token=" + ctx.token, headers={"Authorization": ""})
    assert r.status_code == 401


def test_no_cors_headers(client, ctx):
    r = client.get("/api/v1/health", headers={"Origin": "https://evil.example"})
    assert not any(h.lower().startswith("access-control-") for h in r.headers)


def test_docs_routes_disabled(client):
    for p in ("/docs", "/redoc", "/openapi.json"):
        assert client.get(p).status_code == 404


def test_websocket_bad_token_closes_4401(ctx, client):
    with client.websocket_connect("/api/v1/stream?token=wrong", headers={"Authorization": ""}) as ws:
        with pytest.raises(WebSocketDisconnect) as e:
            ws.receive_json()
        assert e.value.code == 4401


def test_websocket_no_token_closes_4401(ctx, client):
    with client.websocket_connect("/api/v1/stream", headers={"Authorization": ""}) as ws:
        with pytest.raises(WebSocketDisconnect) as e:
            ws.receive_json()
        assert e.value.code == 4401


def test_token_never_logged(ctx):
    ctx.bus.info("system", "t", "leaking " + ctx.token + " here")
    assert ctx.token not in ctx.bus.since(0)[-1]["message"]
    with open(ctx.bus.path) as f:
        assert ctx.token not in f.read()


def test_no_upload_endpoint(client):
    r = client.post("/api/v1/upload", files={"f": ("a.mp4", b"x")})
    assert r.status_code in (404, 405)
