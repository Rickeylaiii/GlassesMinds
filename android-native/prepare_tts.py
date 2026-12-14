"""Prepare the exact offline Android TTS assets using only Python's standard library."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import tarfile
import tempfile
import time
import urllib.request


ROOT = Path(__file__).resolve().parent
RELEASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
MELO = "https://huggingface.co/csukuangfj/vits-melo-tts-zh_en/resolve/main/"
FAST = "vits-icefall-zh-aishell3"
ARCHIVE_SHA = "ab468db3a3308cdd861495e0db2f25d79418a0c00639f74944c7cdf5dd8c6ec1"


def matches(path, expected):
    if not path.is_file():
        return False
    digest = hashlib.sha256()
    with path.open("rb") as data:
        for chunk in iter(lambda: data.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest() == expected


def download(url, path, checksum):
    print("Downloading", path.name, flush=True)
    for attempt in range(3):
        try:
            with urllib.request.urlopen(url, timeout=90) as source, path.open("wb") as out:
                shutil.copyfileobj(source, out)
            if not matches(path, checksum):
                raise ValueError(f"SHA-256 mismatch for {path.name}")
            return
        except OSError:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


def prepare(stage, missing):
    fast = {}
    for relative, checksum in missing.items():
        path = stage / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.parent.name == "fast":
            fast[path.name] = path
        else:
            base = RELEASE + "v2.0.4/" if path.suffix == ".aar" else MELO
            download(base + path.name, path, checksum)
    if fast:
        archive = stage / (FAST + ".tar.bz2")
        download(RELEASE + "tts-models/" + archive.name, archive, ARCHIVE_SHA)
        with tarfile.open(archive, "r|bz2") as bundle:
            for member in bundle:
                name = Path(member.name).name
                if member.isfile() and member.name == FAST + "/" + name and name in fast:
                    with bundle.extractfile(member) as data, fast[name].open("wb") as out:
                        shutil.copyfileobj(data, out)
    for relative, checksum in missing.items():
        if not matches(stage / relative, checksum):
            raise ValueError(f"Missing or invalid asset: {relative}")
    for relative in missing:
        dest = ROOT / "app" / relative
        dest.parent.mkdir(parents=True, exist_ok=True)
        (stage / relative).replace(dest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Verify only, without network access")
    args = parser.parse_args()
    manifest = json.loads((ROOT / "tts-checksums.json").read_text(encoding="utf-8"))
    missing = {p: sha for p, sha in manifest.items() if not matches(ROOT / "app" / p, sha)}
    if missing:
        if args.check:
            raise SystemExit("Missing or modified assets: " + ", ".join(missing))
        with tempfile.TemporaryDirectory(dir=ROOT, prefix=".tts-") as temp:
            prepare(Path(temp), missing)
    print(f"Verified {len(manifest)} TTS files.")
