API_VERSION = "1.0.0"
MIN_APP_VERSION = "1.0.0"
BACKEND_VERSION = "1.0.0"


def parse_semver(v: str):
    parts = (v or "0").split("-")[0].split(".")
    out = []
    for p in parts[:3]:
        try:
            out.append(int(p))
        except ValueError:
            out.append(0)
    while len(out) < 3:
        out.append(0)
    return tuple(out)
