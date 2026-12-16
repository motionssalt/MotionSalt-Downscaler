import json
from pathlib import Path


def test_notebook_valid_json_and_targets_downscaler():
    nb_path = Path(__file__).resolve().parents[2] / "notebooks" / "MotionSalt_Downscaler_App.ipynb"
    data = json.loads(nb_path.read_text(encoding="utf-8"))
    assert data["nbformat"] == 4
    src = "".join(data["cells"][0]["source"])
    assert 'REPO = "motionssalt/MotionSalt-Downscaler"' in src
    assert "from msd.colab import run" in src
    compile(src, str(nb_path), "exec")


def test_notebook_has_no_transfer_engine_terminology():
    """Audit item 8: the Colab-facing cell must stay neutral; details live in the backend/Android app."""
    nb_path = Path(__file__).resolve().parents[2] / "notebooks" / "MotionSalt_Downscaler_App.ipynb"
    raw = nb_path.read_text(encoding="utf-8").lower()
    for word in ("torrent", "magnet", "libtorrent", "swarm", "seeder"):
        assert word not in raw, word
