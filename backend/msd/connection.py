"""Connection code: ``MSD1.`` + base64url(JSON {"v":1,"url","token","id"}).

Pure module, shared by tests; the Android app implements the same parser against
backend/tests/vectors/connection_codes.json.
"""
import base64
import json
import re
import urllib.parse

PREFIX = "MSD1."
SCHEME = "motionsalt-downscaler"


class ConnectionCodeError(ValueError):
    pass


def _b64e(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _b64d(s: str) -> bytes:
    s = s.strip()
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def encode_code(url: str, token: str, session_id: str, rv: str = None) -> str:
    payload = {"v": 1, "url": url, "token": token, "id": session_id}
    if rv:
        payload["rv"] = rv.rstrip("/")  # optional rendezvous Worker; old apps ignore it
    return PREFIX + _b64e(json.dumps(payload, separators=(",", ":")).encode("utf-8"))


def deep_link(code: str) -> str:
    return f"{SCHEME}://connect?code={code}"


def intent_link(code: str) -> str:
    return (f"intent://connect?code={code}#Intent;scheme={SCHEME};"
            f"package=com.motionsalt.downscaler;end")


_CODE_RE = re.compile(r"MSD1\.[A-Za-z0-9_\-]+")


def extract_code(text: str) -> str:
    """Leniently pull the code out of: bare code, deep link, intent:// link, quoted/noisy text."""
    if not text or not text.strip():
        raise ConnectionCodeError("empty input")
    t = text.strip()
    # percent-decoded variants (deep link query values)
    unq = urllib.parse.unquote(t)
    # 1) as written, 2) percent-decoded, 3) with all whitespace removed (code wrapped over lines)
    for candidate in (t, unq, re.sub(r"\s+", "", unq)):
        m = _CODE_RE.search(candidate)
        if m:
            return m.group(0)
    raise ConnectionCodeError("no MSD1 connection code found")


def decode_code(text: str) -> dict:
    code = extract_code(text)
    try:
        data = json.loads(_b64d(code[len(PREFIX):]).decode("utf-8"))
    except Exception as e:  # noqa: BLE001
        raise ConnectionCodeError(f"code is not valid base64/JSON: {e}") from e
    if not isinstance(data, dict) or data.get("v") != 1:
        raise ConnectionCodeError("unsupported code version")
    for k in ("url", "token", "id"):
        if not isinstance(data.get(k), str) or not data[k]:
            raise ConnectionCodeError(f"missing field: {k}")
    if not re.match(r"^https?://[^\s/]+", data["url"]):
        raise ConnectionCodeError("url is not http(s)")
    data["url"] = data["url"].rstrip("/")
    out = {"v": 1, "url": data["url"], "token": data["token"], "id": data["id"]}
    rv = data.get("rv")
    if isinstance(rv, str) and re.match(r"^https://[^\s/]+", rv):
        out["rv"] = rv.rstrip("/")
    return out
