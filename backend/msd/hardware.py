"""What this runtime really has: interpreter, GPU, CUDA, FFmpeg and a NVENC encoder that actually encodes."""
import importlib.util
import platform
import shutil
import subprocess
import sys

NO_GPU_HINT = ("No GPU is allocated to this runtime, so everything runs on CPU. In Colab open Runtime > "
               "Change runtime type, pick a GPU (T4 is the usual free option), Save, run the cell again "
               "and pair the app again. Colab may have no free GPU at times.")
NVIDIA_QUERY = ["nvidia-smi", "--query-gpu=name,memory.total,memory.free,driver_version",
                "--format=csv,noheader,nounits"]
NVENC_TEST = ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
              "color=c=black:s=256x256:r=10:d=0.5", "-c:v", "h264_nvenc", "-pix_fmt", "yuv420p", "-f", "null", "-"]


def _run(cmd, run, timeout):
    try:
        return run(cmd, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.SubprocessError) as exc:
        return subprocess.CompletedProcess(cmd, 127, "", f"{type(exc).__name__}: {exc}")


def parse_nvidia_smi(text):
    gpus = []
    for line in (text or "").splitlines():
        parts = [p.strip() for p in line.split(",")]
        if len(parts) != 4 or not parts[0]:
            continue
        number = lambda s: int(float(s)) if s.replace(".", "", 1).isdigit() else None  # noqa: E731
        gpus.append({"name": parts[0], "mem_total_mb": number(parts[1]), "mem_free_mb": number(parts[2]),
                     "driver": parts[3]})
    return gpus


def gpus(run=subprocess.run):
    result = _run(NVIDIA_QUERY, run, 8)
    return parse_nvidia_smi(result.stdout) if result.returncode == 0 else []


def nvenc_test(run=subprocess.run):
    """-> (usable, reason). Listing an encoder proves nothing; this encodes a few frames with it."""
    result = _run(NVENC_TEST, run, 30)
    if result.returncode == 0:
        return True, None
    lines = [ln.strip() for ln in (result.stderr or "").splitlines() if ln.strip()]
    return False, " | ".join(lines[:3])[:400] or f"ffmpeg exit code {result.returncode}"


def ffmpeg_info(run=subprocess.run):
    version = _run(["ffmpeg", "-version"], run, 10)
    encoders = _run(["ffmpeg", "-hide_banner", "-encoders"], run, 10)
    listed = sorted({w for ln in (encoders.stdout or "").splitlines() for w in ln.split()[1:2] if "nvenc" in w})
    line = (version.stdout or "").splitlines()
    return {"version": line[0] if version.returncode == 0 and line else None, "nvenc_listed": listed}


def cuda_info():
    """CUDA as seen by this interpreter. CTranslate2 is what Faster-Whisper uses. PyTorch is not used by
    this project, so it is reported only if something already imported it (importing it costs much RAM)."""
    info = {"ctranslate2_devices": None, "ctranslate2_error": None, "torch": "not used by this backend"}
    try:
        import ctranslate2
        info["ctranslate2_devices"] = ctranslate2.get_cuda_device_count()
    except Exception as exc:  # noqa: BLE001
        info["ctranslate2_error"] = f"{type(exc).__name__}: {str(exc)[:200]}"
    torch = sys.modules.get("torch")
    if torch is not None:
        try:
            info["torch"] = f"cuda available: {torch.cuda.is_available()}"
        except Exception as exc:  # noqa: BLE001
            info["torch"] = f"error: {str(exc)[:200]}"
    elif importlib.util.find_spec("torch"):
        info["torch"] = "installed, not used by this backend"
    return info


def python_info():
    return {"version": platform.python_version(), "path": sys.executable}


def diagnostics(run=subprocess.run):
    found = gpus(run)
    ff = ffmpeg_info(run) if shutil.which("ffmpeg") else {"version": None, "nvenc_listed": []}
    usable, reason = nvenc_test(run) if found and ff["version"] else (False, "no GPU allocated" if not found else "ffmpeg missing")
    return {"python": python_info(), "gpus": found, "cuda": cuda_info(), "ffmpeg": ff,
            "nvenc_usable": usable, "nvenc_reason": reason, "hint": None if found else NO_GPU_HINT}
