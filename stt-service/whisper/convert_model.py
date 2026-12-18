"""Offline-only reproducible conversion of the exact Russian codeswitch checkpoint."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import urllib.request

from huggingface_hub import snapshot_download


def main():
    model_revision, assets_revision = sys.argv[1:]
    checkpoint = Path(snapshot_download(
        "coriollon/whisper-large-v3-turbo-russian-codeswitch",
        revision=model_revision,
        allow_patterns=["*.json", "merges.txt", "model.safetensors"],
    ))
    config = json.loads((checkpoint / "config.json").read_text())
    actual = [config.get(key) for key in ("model_type", "encoder_layers", "decoder_layers", "num_mel_bins")]
    if actual != ["whisper", 32, 4, 128]:
        raise RuntimeError(f"Unexpected Whisper architecture: {actual!r}")
    with (checkpoint / "model.safetensors").open("rb") as file:
        expected = "4b1891beb4efbdf22605046229acbc060d873c8fc32f3ec6e2e1c0ac64651056"
        if hashlib.file_digest(file, "sha256").hexdigest() != expected:
            raise RuntimeError("Whisper checkpoint SHA-256 does not match the pinned original")
    output = Path(os.environ.get("WHISPER_CONVERT_OUTPUT", "/result"))
    output.mkdir(parents=True, exist_ok=True)
    converter = os.environ.get("WHISPER_CONVERTER_PATH", "/opt/convert.py")
    with tempfile.TemporaryDirectory() as work:
        assets = Path(work) / "whisper/assets"
        assets.mkdir(parents=True)
        url = f"https://raw.githubusercontent.com/openai/whisper/{assets_revision}/whisper/assets/mel_filters.npz"
        with urllib.request.urlopen(url, timeout=30) as reply:
            filters = reply.read(1_000_000)
        if hashlib.sha256(filters).hexdigest() != "7450ae70723a5ef9d341e3cee628c7cb0177f36ce42c44b7ed2bf3325f0f6d4c":
            raise RuntimeError("Pinned Whisper mel filters SHA-256 mismatch")
        (assets / "mel_filters.npz").write_bytes(filters)
        subprocess.run([sys.executable, converter, str(checkpoint), work, str(output)], check=True)



if __name__ == "__main__":
    main()
