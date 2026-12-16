"""GPU detection. No GPU exists in CI: parsing is tested with nvidia-smi/ffmpeg output formats, the CPU
paths are run for real. Anything needing hardware is skipped and reported as NOT RUN, never passed."""
import shutil
import subprocess

import pytest

from msd import hardware
from msd.processor import process_video_item

SMI = "Tesla T4, 15360, 15095, 550.54.15\n"
ENCODERS = """Encoders:
 V..... = Video
 ------
 V....D h264_nvenc           NVIDIA NVENC H.264 encoder (codec h264)
 V....D hevc_nvenc           NVIDIA NVENC hevc encoder (codec hevc)
"""


def fake(returncode=0, stdout="", stderr=""):
    return lambda cmd, **kw: subprocess.CompletedProcess(cmd, returncode, stdout, stderr)


def test_parse_any_gpu_not_only_t4():
    assert hardware.parse_nvidia_smi(SMI)[0] == {
        "name": "Tesla T4", "mem_total_mb": 15360, "mem_free_mb": 15095, "driver": "550.54.15"}
    two = hardware.parse_nvidia_smi("NVIDIA L4, 23034, 22800, 550.1\nTesla V100-SXM2-16GB, 16384, [N/A], 550.1\n")
    assert [g["name"] for g in two] == ["NVIDIA L4", "Tesla V100-SXM2-16GB"] and two[1]["mem_free_mb"] is None


def test_no_gpu_messages_parse_to_nothing():
    assert hardware.gpus(fake(9, "NVIDIA-SMI has failed because it couldn't communicate with the NVIDIA driver.\n")) == []
    assert hardware.gpus(fake(0, "No devices were found\n")) == []


def test_missing_nvidia_smi_is_no_gpu():
    def missing(cmd, **kw):
        raise FileNotFoundError("nvidia-smi")
    assert hardware.gpus(missing) == []


def test_listed_is_not_usable():
    assert hardware.ffmpeg_info(fake(0, ENCODERS))["nvenc_listed"] == ["h264_nvenc", "hevc_nvenc"]
    usable, reason = hardware.nvenc_test(fake(1, "", "[h264_nvenc] Cannot load libcuda.so.1\n"))
    assert not usable and "libcuda" in reason


@pytest.mark.skipif(bool(hardware.gpus()), reason="CPU-only expectation")
def test_real_cpu_runtime_never_claims_gpu():
    found = hardware.diagnostics()
    assert found["gpus"] == [] and found["nvenc_usable"] is False and "No GPU" in found["hint"]
    assert hardware.nvenc_test()[0] is False


@pytest.mark.skipif(not hardware.gpus(), reason="NOT RUN: needs an NVIDIA GPU")
def test_real_gpu_nvenc_encodes():
    assert hardware.nvenc_test()[0] is True


@pytest.mark.skipif(not shutil.which("ffmpeg") or bool(hardware.gpus()), reason="needs ffmpeg and no GPU")
def test_real_nvenc_failure_falls_back_to_libx264(tmp_path):
    src = tmp_path / "in.mkv"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=640x480:d=1", "-f", "lavfi", "-i",
                    "sine=d=1", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", str(src)], check=True)
    # nvenc_available=True forces a real h264_nvenc attempt, which really fails without a GPU.
    result = process_video_item({"abs_path": str(src), "id": "a", "filename": "in.mkv"}, {"target_height": "240p", "use_nvenc": True},
                                tmp_path / "out", tmp_path / "work", nvenc_available=True)
    assert result["encoder"] == "libx264" and result["encoder_fallback_reason"]
    assert result["verification"]["output_resolution"].endswith("240")
