"""Match external subtitle files to videos: exact name, language suffix, folder layout, episode pattern.

Pure functions over relative paths (strings with '/'), so the same code serves local folders, ZIP listings and
torrent file lists. Nothing here touches the disk.
"""
import posixpath
import re

SUB_EXTS = {".srt", ".ass", ".ssa", ".sub", ".idx", ".vtt", ".smi", ".sup"}
VIDEO_EXTS = {".mkv", ".mp4", ".m4v", ".avi", ".mov", ".wmv", ".flv", ".webm", ".ts", ".m2ts", ".mts", ".mpg",
              ".mpeg", ".ogv", ".3gp", ".vob", ".divx", ".rmvb", ".asf"}
SUB_DIR_NAMES = {"sub", "subs", "subtitle", "subtitles", "subtitulos", "sous-titres", "st"}

# language name/code -> ISO 639-2/B (what ffmpeg/matroska expect in `language=`)
_LANG = {}


def _reg(b, *names):
    for n in names:
        _LANG[n.lower()] = b


_reg("eng", "en", "eng", "english", "en-us", "en-gb")
_reg("fre", "fr", "fra", "fre", "french", "francais", "français", "fr-fr", "fr-ca")
_reg("spa", "es", "spa", "spanish", "espanol", "español", "es-es", "es-la", "es-mx", "latino")
_reg("ger", "de", "deu", "ger", "german", "deutsch")
_reg("ita", "it", "ita", "italian", "italiano")
_reg("por", "pt", "por", "portuguese", "pt-br", "pt-pt", "ptbr", "brazilian")
_reg("rus", "ru", "rus", "russian")
_reg("jpn", "ja", "jp", "jpn", "japanese")
_reg("kor", "ko", "kor", "korean")
_reg("chi", "zh", "zho", "chi", "chinese", "zh-hans", "zh-hant", "zh-cn", "zh-tw", "chs", "cht", "cn", "mandarin", "cantonese")
_reg("ara", "ar", "ara", "arabic")
_reg("hin", "hi", "hin", "hindi")
_reg("tur", "tr", "tur", "turkish")
_reg("pol", "pl", "pol", "polish")
_reg("dut", "nl", "nld", "dut", "dutch")
_reg("swe", "sv", "swe", "swedish")
_reg("nor", "no", "nor", "nob", "norwegian")
_reg("dan", "da", "dan", "danish")
_reg("fin", "fi", "fin", "finnish")
_reg("gre", "el", "ell", "gre", "greek")
_reg("heb", "he", "heb", "hebrew")
_reg("tha", "th", "tha", "thai")
_reg("vie", "vi", "vie", "vietnamese")
_reg("ind", "id", "ind", "indonesian")
_reg("may", "ms", "msa", "may", "malay")
_reg("cze", "cs", "ces", "cze", "czech")
_reg("hun", "hu", "hun", "hungarian")
_reg("rum", "ro", "ron", "rum", "romanian")
_reg("ukr", "uk", "ukr", "ukrainian")
_reg("bul", "bg", "bul", "bulgarian")
_reg("hrv", "hr", "hrv", "croatian")
_reg("srp", "sr", "srp", "serbian")
_reg("fil", "fil", "tl", "tagalog", "filipino")
_reg("per", "fa", "fas", "per", "persian", "farsi")
_reg("ben", "bn", "ben", "bengali")
_reg("tam", "ta", "tam", "tamil")
_reg("tel", "te", "tel", "telugu")
_reg("und", "und", "unknown")

_FLAGS = {"forced": "forced", "force": "forced", "sdh": "sdh", "cc": "sdh", "hi": "sdh", "default": "default",
          "commentary": "commentary", "signs": "forced", "songs": "forced"}
_NOISE = re.compile(
    r"\b(2160p|1440p|1080[pi]|720p|576p|540p|480p|360p|240p|144p|4k|uhd|hdr10?|hdr|dv|x26[45]|h\.?26[45]|hevc|avc|av1|"
    r"10bit|8bit|bluray|blu-ray|bdrip|brrip|bdremux|remux|web-?dl|web-?rip|webrip|hdtv|dvdrip|dvd|aac\d?(?:\.\d)?|ac3|"
    r"eac3|dd5\.?1|ddp5\.?1|dts(?:-hd)?|flac|truehd|atmos|opus|multi|dual|dub|sub|subs|subbed|proper|repack|"
    r"extended|uncut|internal|complete)\b", re.I)


def ext_of(path):
    return posixpath.splitext(path)[1].lower()


def is_video(path):
    return ext_of(path) in VIDEO_EXTS


def is_subtitle(path):
    return ext_of(path) in SUB_EXTS


def lang_code(token):
    return _LANG.get(token.lower().strip("[]()"))


def parse_sub_name(path):
    """-> {stem, lang, lang_raw, forced, sdh, default}: `stem` is the name with language/flag tokens removed."""
    base = posixpath.basename(path)
    stem = posixpath.splitext(base)[0]
    flags = {"forced": False, "sdh": False, "default": False, "commentary": False}
    lang = lang_raw = None
    # numbered prefix used by "Subs/<video>/2_English.srt" style packs: the folder carries the video name
    m = re.match(r"^\d+[_\-. ]+([A-Za-z\-]+)$", stem)
    if m and lang_code(m.group(1)):
        return {"stem": "", "lang": lang_code(m.group(1)), "lang_raw": m.group(1), **flags}
    # Peel recognised tokens off the end, separated by . _ - space or wrapped in brackets.
    while True:
        m = re.search(r"(?:[\s._\-]+|^)\[?\(?([A-Za-z][A-Za-z\-]{0,11})\]?\)?$", stem)
        if not m or m.start() == 0 and m.group(0) == stem and len(stem) > 12:
            break
        tok = m.group(1)
        low = tok.lower()
        if low in _FLAGS:
            flags[_FLAGS[low]] = True
        elif lang is None and lang_code(low):
            lang, lang_raw = lang_code(low), tok
        else:
            break
        stem = stem[:m.start()]
        if not stem:
            stem = posixpath.splitext(base)[0]
            break
    return {"stem": stem, "lang": lang, "lang_raw": lang_raw, **flags}


def normalize(text):
    t = re.sub(r"\[[^\]]*\]|\([^)]*\)|\{[^}]*\}", " ", text)
    t = _NOISE.sub(" ", t)
    t = re.sub(r"[^0-9A-Za-z\u00C0-\uFFFF]+", " ", t.lower())
    return re.sub(r"\s+", " ", t).strip()


_EP_PATTERNS = [
    re.compile(r"(?i)\bs(\d{1,2})[ ._-]?e(\d{1,3})(?:[ ._-]?e?(\d{1,3}))?\b"),
    re.compile(r"(?i)\b(\d{1,2})x(\d{2,3})\b"),
    re.compile(r"(?i)\b(?:ep|episode|e)[ ._-]?(\d{1,3})\b"),
    re.compile(r"(?:^|[\s._\-\]\)])-\s*(\d{2,3})(?:v\d)?(?=[\s._\-\[\(]|$)"),
]


def episode_key(name):
    """(season|None, episode) from the common naming patterns, or None."""
    stem = posixpath.splitext(posixpath.basename(name))[0]
    for i, rx in enumerate(_EP_PATTERNS):
        m = rx.search(stem)
        if m:
            if i in (0, 1):
                return (int(m.group(1)), int(m.group(2)))
            return (None, int(m.group(1)))
    return None


def _show_title(stem):
    """Name part before the episode marker, normalised (for 'same show' checks)."""
    for rx in _EP_PATTERNS:
        m = rx.search(stem)
        if m:
            return normalize(stem[:m.start()])
    return normalize(stem)


def _same_season(a, b):
    return a is None or b is None or a == b


def _dir(path):
    return posixpath.dirname(path)


def _folder_relation(video, sub):
    """'same' | 'subdir' | 'named' | 'sibling' | None"""
    vd, sd = _dir(video), _dir(sub)
    if vd == sd:
        return "same"
    vstem = posixpath.splitext(posixpath.basename(video))[0].lower()
    parts = sd[len(vd):].strip("/").split("/") if (vd == "" or sd.startswith(vd + "/")) and sd != vd else None
    if parts is not None:
        if parts[0].lower() in SUB_DIR_NAMES:
            if len(parts) == 1:
                return "subdir"
            if normalize(parts[-1]) == normalize(vstem):
                return "named"
            return None
        if len(parts) == 1 and normalize(parts[0]) == normalize(vstem):
            return "named"
    # Subs folder next to the video's folder ("Show/Season 1/ep.mkv" + "Show/Subs/ep/...")
    if _dir(vd) == _dir(sd) and posixpath.basename(sd).lower() in SUB_DIR_NAMES:
        return "sibling"
    if posixpath.basename(sd).lower() in SUB_DIR_NAMES and sd.startswith(_dir(vd)):
        return "sibling"
    return None


def score(video, sub):
    """(score, reason) of attaching `sub` to `video`; 0 means no relation."""
    rel = _folder_relation(video, sub)
    info = parse_sub_name(sub)
    vstem = posixpath.splitext(posixpath.basename(video))[0]
    if rel is None:
        return 0, ""
    if info["stem"] and normalize(info["stem"]) == normalize(vstem) and normalize(vstem):
        return (100 if rel in ("same", "subdir", "named") else 90), "same name" + (" + language suffix" if info["lang"] else "")
    vk, sk = episode_key(video), episode_key(sub if info["stem"] else posixpath.dirname(sub) + "/" + vstem)
    if info["stem"] == "":  # "Subs/<video stem>/2_English.srt": the folder carries the name
        if rel == "named":
            return 95, "folder named like the video"
        sk = episode_key(posixpath.basename(_dir(sub)))
    if vk and sk and vk[1] == sk[1] and _same_season(vk[0], sk[0]):
        vt, st = _show_title(vstem), _show_title(info["stem"] or posixpath.basename(_dir(sub)))
        if rel in ("same", "subdir", "named") and (not vt or not st or vt == st or vt in st or st in vt or rel != "same" or True):
            if not vt or not st or vt == st or vt in st or st in vt:
                return 80, "same show and episode"
            if rel in ("same", "subdir", "named"):
                return 65, "same episode number in the same folder"
        return 0, ""
    return 0, ""


def match_subtitles(videos, subs):
    """videos, subs: lists of relative paths. -> {"matches": {video: [ {path, lang, forced, sdh, score, reason} ]},
    "unmatched": [sub paths], "ambiguous": [sub paths]}. Companion `.sub` of an `.idx` is attached to the idx."""
    subs = list(subs)
    idx_stems = {posixpath.splitext(s)[0].lower() for s in subs if ext_of(s) == ".idx"}
    companions = {s for s in subs if ext_of(s) == ".sub" and posixpath.splitext(s)[0].lower() in idx_stems}
    primary = [s for s in subs if s not in companions]
    matches = {v: [] for v in videos}
    unmatched, ambiguous = [], []
    for s in primary:
        scored = sorted(((score(v, s), v) for v in videos), key=lambda t: -t[0][0])
        scored = [t for t in scored if t[0][0] > 0]
        if scored:
            top = scored[0][0][0]
            best = [t for t in scored if t[0][0] == top]
            if len(best) == 1:
                (sc, reason), v = best[0]
                info = parse_sub_name(s)
                entry = {"path": s, "lang": info["lang"], "forced": info["forced"], "sdh": info["sdh"],
                         "default": info["default"], "score": sc, "reason": reason}
                if ext_of(s) == ".idx":
                    entry["companion"] = next((c for c in companions if posixpath.splitext(c)[0].lower() == posixpath.splitext(s)[0].lower()), None)
                matches[v].append(entry)
                continue
            ambiguous.append(s)
            continue
        unmatched.append(s)
    # One video and one subtitle folder: attach strays that have no episode information at all.
    if len(videos) == 1 and unmatched:
        v = videos[0]
        still = []
        for s in unmatched:
            if episode_key(s) is None and _folder_relation(v, s) in ("same", "subdir", "sibling"):
                info = parse_sub_name(s)
                matches[v].append({"path": s, "lang": info["lang"], "forced": info["forced"], "sdh": info["sdh"],
                                   "default": info["default"], "score": 40, "reason": "only video in the folder"})
            else:
                still.append(s)
        unmatched = still
    for v in matches:
        matches[v].sort(key=lambda e: (-e["score"], e["lang"] or "zzz", e["path"]))
    return {"matches": matches, "unmatched": unmatched, "ambiguous": ambiguous}
