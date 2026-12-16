import hmac
import secrets


def new_token() -> str:
    return secrets.token_urlsafe(24)


def token_ok(supplied, expected) -> bool:
    if not supplied or not expected:
        return False
    return hmac.compare_digest(str(supplied).encode("utf-8"), str(expected).encode("utf-8"))


def extract_token(headers, query=None):
    """Bearer header, X-Downscaler-Token header, or ?token= (WebSocket)."""
    auth = headers.get("authorization") or ""
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    x = headers.get("x-downscaler-token")
    if x:
        return x.strip()
    if query is not None:
        return query.get("token")
    return None
