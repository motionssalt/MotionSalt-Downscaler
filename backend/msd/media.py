"""URL validation, Google Drive link resolution, HTML rejection, and FFprobe inspection."""
from contextlib import contextmanager
from fractions import Fraction
import ipaddress
import json
from pathlib import Path
import re
import socket
import subprocess
from urllib.parse import parse_qs, quote, urlencode, urljoin, urlsplit
import urllib3

from .errors import ApiError

VIDEOS = {".mkv", ".mp4", ".mov", ".webm", ".avi", ".m4v", ".mpeg", ".mpg", ".ts", ".flv", ".wmv", ".ogv"}
SUBTITLES = {".srt", ".ass", ".ssa", ".sub", ".idx", ".vtt", ".smi", ".sup"}
IMAGE_SUB_CODECS = {"hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub", "pgssub", "dvdsub"}


def validate_url(url: str):
    try:
        u = urlsplit(url.strip())
        if (
            u.scheme not in ("http", "https")
            or not u.hostname
            or u.username is not None
            or u.password is not None
            or any(c.isspace() or ord(c) < 32 for c in url.strip())
            or "\\" in url
            or len(url) > 4096
        ):
            raise ValueError
    except ValueError:
        raise ApiError(422, "invalid_url", "Use a public HTTP or HTTPS link without credentials.") from None
    return u


def drive_link(url: str) -> tuple[str, bool]:
    u = validate_url(url)
    if u.hostname not in {"drive.google.com", "drive.usercontent.google.com"}:
        return url.strip(), False
    if "/drive/folders/" in u.path:
        raise ApiError(422, "invalid_drive_link", "Google Drive folder links are not supported directly; paste file or ZIP links.")
    m = re.search(r"/file/d/([A-Za-z0-9_-]+)", u.path)
    params = parse_qs(u.query)
    ident = m.group(1) if m else params.get("id", [""])[0]
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,200}", ident):
        raise ApiError(422, "invalid_drive_link", "Could not find a valid Google Drive file ID in that link.")
    q = {"id": ident, "export": "download", "confirm": "t"}
    key = params.get("resourcekey", [""])[0]
    if key:
        q["resourcekey"] = key
    return "https://drive.usercontent.google.com/download?" + urlencode(q), True


def public_addresses(host: str, port: int, allow_private: bool = False):
    records = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    addresses = list(dict.fromkeys(r[4][0] for r in records))
    if not allow_private:
        for text in addresses:
            addr = ipaddress.ip_address(text)
            if (
                not addr.is_global
                or addr.is_multicast
                or addr.is_reserved
                or getattr(addr, "ipv4_mapped", None)
                or "%" in text
            ):
                raise ApiError(422, "not_public", "Only public HTTP(S) servers can be accessed.")
    if not addresses:
        raise ApiError(422, "invalid_url", "Media server address could not be resolved.")
    return addresses


@contextmanager
def direct_response(url: str, *, method: str = "GET", headers: dict | None = None, allow_private: bool = False, timeout_s: float = 25.0):
    req_headers = dict(headers or {})
    for _ in range(7):
        u = validate_url(url)
        host = u.hostname.encode("idna").decode("ascii")
        port = u.port or (443 if u.scheme == "https" else 80)
        addresses = public_addresses(host, port, allow_private=allow_private)
        pool_cls = urllib3.HTTPSConnectionPool if u.scheme == "https" else urllib3.HTTPConnectionPool
        options = dict(assert_hostname=host, server_hostname=host, cert_reqs="CERT_REQUIRED") if u.scheme == "https" else {}
        target = quote(u.path or "/", safe="/%:@!$&'()*+,;=-._~")
        if u.query:
            target += "?" + quote(u.query, safe="/%?:@!$&'()*+,;=-._~")
        hdrs = {"Host": u.netloc, "Accept-Encoding": "identity", "User-Agent": "MotionSalt-Downscaler/1.0"}
        hdrs.update(req_headers)
        response = None
        pool = None
        for ip in addresses:
            pool = pool_cls(ip, port, timeout=urllib3.Timeout(connect=8.0, read=timeout_s), **options)
            try:
                response = pool.urlopen(method, target, headers=hdrs, preload_content=False, redirect=False, retries=False)
                break
            except (OSError, urllib3.exceptions.HTTPError):
                pool.close()
                pool = None
        if response is None or pool is None:
            raise ApiError(422, "download_failed", "Could not connect to the remote media server.")
        try:
            if response.status in (301, 302, 303, 307, 308) and response.headers.get("Location"):
                next_url = urljoin(url, response.headers["Location"])
                response.close()
                pool.close()
                url = next_url
                continue
            yield response, url
            return
        finally:
            try:
                response.close()
            except Exception:
                pass
            try:
                pool.close()
            except Exception:
                pass
    raise ApiError(422, "redirect_limit", "The media link redirected too many times.")


def looks_like_html(content_type: str | None, head_bytes: bytes) -> bool:
    ct = (content_type or "").lower()
    if "text/html" in ct or "application/xhtml" in ct:
        return True
    sample = head_bytes.lstrip()[:128].lower()
    return sample.startswith((b"<!doctype html", b"<html", b"<head", b"<script"))


def _num(value, cast):
    try:
        return cast(value)
    except (ValueError, TypeError, ZeroDivisionError):
        return None


def _bit_depth(stream: dict) -> int:
    bpc = _num(stream.get("bits_per_raw_sample"), int)
    if bpc:
        return bpc
    pix = (stream.get("pix_fmt") or "").lower()
    if "12" in pix:
        return 12
    if "10" in pix or "p010" in pix or "yuv420p10" in pix:
        return 10
    return 8


def inspect_video(path: str | Path) -> dict:
    p = Path(path)
    try:
        proc = subprocess.run(
            [
                "ffprobe",
                "-v",
                "error",
                "-protocol_whitelist",
                "file,pipe",
                "-show_streams",
                "-show_format",
                "-show_chapters",
                "-of",
                "json",
                str(p),
            ],
            capture_output=True,
            text=True,
            timeout=30,
            check=True,
        )
        data = json.loads(proc.stdout)
    except (subprocess.SubprocessError, ValueError, OSError) as exc:
        raise ApiError(422, "not_media", f"{p.name}: not a readable media file ({exc}).") from None

    streams = data.get("streams", [])
    vstreams = [s for s in streams if s.get("codec_type") == "video" and not s.get("disposition", {}).get("attached_pic")]
    if not vstreams:
        raise ApiError(422, "not_media", f"{p.name}: no video stream found.")
    vs = vstreams[0]
    w, h = int(vs.get("width") or 0), int(vs.get("height") or 0)
    if w < 1 or h < 1:
        raise ApiError(422, "not_media", f"{p.name}: invalid video dimensions.")
    rotation = next((d.get("rotation", 0) for d in vs.get("side_data_list", []) if "rotation" in d), 0)
    if int(rotation) % 180:
        w, h = h, w

    fmt = data.get("format", {})
    duration_s = _num(fmt.get("duration") or vs.get("duration"), float)
    fps = _num(vs.get("avg_frame_rate"), lambda v: round(float(Fraction(v)), 3))
    bit_depth = _bit_depth(vs)
    transfer = (vs.get("color_transfer") or "").lower()
    primaries = (vs.get("color_primaries") or "").lower()
    is_hdr = transfer in {"smpte2084", "arib-std-b67"} or primaries == "bt2020"

    audio_tracks = []
    for i, s in enumerate(s for s in streams if s.get("codec_type") == "audio"):
        tags = s.get("tags") or {}
        audio_tracks.append(
            {
                "index": s.get("index"),
                "order": i,
                "codec": s.get("codec_name"),
                "channels": s.get("channels"),
                "channel_layout": s.get("channel_layout"),
                "language": tags.get("language"),
                "title": tags.get("title"),
            }
        )

    subtitle_tracks = []
    for i, s in enumerate(s for s in streams if s.get("codec_type") == "subtitle"):
        tags = s.get("tags") or {}
        disp = s.get("disposition") or {}
        cname = (s.get("codec_name") or "").lower()
        subtitle_tracks.append(
            {
                "index": s.get("index"),
                "order": i,
                "codec": cname,
                "language": tags.get("language"),
                "title": tags.get("title"),
                "default": bool(disp.get("default", 0)),
                "forced": bool(disp.get("forced", 0)),
                "is_image_sub": cname in IMAGE_SUB_CODECS,
            }
        )

    attachments = []
    for s in streams:
        if s.get("codec_type") == "attachment":
            tags = s.get("tags") or {}
            attachments.append(
                {
                    "index": s.get("index"),
                    "filename": tags.get("filename"),
                    "mimetype": tags.get("mimetype"),
                }
            )

    container = (fmt.get("format_name") or p.suffix.lstrip(".")).split(",")[0]
    return {
        "filename": p.name,
        "size_bytes": p.stat().st_size,
        "container": container,
        "width": w,
        "height": h,
        "resolution": f"{w}x{h}",
        "duration_s": round(duration_s, 3) if duration_s is not None else None,
        "fps": fps,
        "video_codec": vs.get("codec_name"),
        "pix_fmt": vs.get("pix_fmt"),
        "bit_depth": bit_depth,
        "is_hdr": is_hdr,
        "color_space": vs.get("color_space"),
        "color_transfer": vs.get("color_transfer"),
        "color_primaries": vs.get("color_primaries"),
        "audio_tracks": audio_tracks,
        "audio_count": len(audio_tracks),
        "subtitle_tracks": subtitle_tracks,
        "subtitle_count": len(subtitle_tracks),
        "chapters_count": len(data.get("chapters", [])),
        "attachments": attachments,
        "attachments_count": len(attachments),
    }
