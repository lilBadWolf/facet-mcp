#!/usr/bin/env python3
"""Voice fingerprints for the tool server: who is speaking, by voice alone.

    .venv/bin/python voiceprint_server.py --port 8291

POST /embed with an audio clip (WAV; anything else goes through ffmpeg) answers
    {"v": [192 floats, unit length], "speech": 2.4, "total": 3.1}
an ECAPA speaker embedding (speechbrain/spkrec-ecapa-voxceleb) of the speech in it:
the quiet parts are cut first, so a pause doesn't water the fingerprint down.
A clip with too little speech (under --min-speech seconds) answers {"speech": 0.6}
and no "v". GET /health answers {"ok": true} once the model is loaded.

The tool server (VoiceIndex) keeps the fingerprints and does the matching: cosine
similarity, the same speaker scoring well above different ones. This only turns
sound into numbers. It listens on 127.0.0.1: only the tool server, on the same
machine, talks to it.

Requirements (CPU is fine, ~0.1 s a clip on 4 cores; install.sh --voices does this):
  pip install torch torchaudio --index-url https://download.pytorch.org/whl/cpu
  pip install speechbrain soundfile numpy        (and ffmpeg on PATH for non-WAV)
"""
from __future__ import annotations

import argparse
import io
import json
import subprocess
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import numpy as np
import soundfile as sf

SR = 16000
MAX_BYTES = 8 * 1024 * 1024
MAX_SECONDS = 20


def decode(data: bytes) -> np.ndarray:
    """Audio bytes -> mono float32 at 16 kHz."""
    try:
        y, sr = sf.read(io.BytesIO(data), dtype="float32", always_2d=True)
        y = y.mean(axis=1)
    except Exception:
        out = subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error", "-i", "pipe:0",
             "-ac", "1", "-ar", str(SR), "-f", "f32le", "-"],
            input=data, check=True, capture_output=True, timeout=20).stdout
        return np.frombuffer(out, dtype=np.float32).copy()
    if sr != SR:
        import torch
        import torchaudio.functional as F
        y = F.resample(torch.from_numpy(y), sr, SR).numpy()
    return y[: MAX_SECONDS * SR]


def speech_only(y: np.ndarray, frame=0.03) -> np.ndarray:
    """Drops the quiet frames: anything well under the loud part of the clip."""
    n = int(frame * SR)
    if len(y) < n * 4:
        return y
    frames = y[: len(y) // n * n].reshape(-1, n)
    rms = np.sqrt((frames ** 2).mean(axis=1) + 1e-12)
    floor = np.percentile(rms, 20)
    loud = np.percentile(rms, 95)
    keep = rms > max(floor * 2.5, loud * 0.1, 1e-3)
    # keep a frame on each side of speech, so word edges aren't clipped
    keep = keep | np.roll(keep, 1) | np.roll(keep, -1)
    return frames[keep].reshape(-1)


class Embedder:
    def __init__(self, cache: Path):
        import torch
        from speechbrain.inference.speaker import EncoderClassifier
        torch.set_num_threads(max(1, (torch.get_num_threads() or 2)))
        self.enc = EncoderClassifier.from_hparams(
            "speechbrain/spkrec-ecapa-voxceleb", savedir=str(cache), run_opts={"device": "cpu"})
        self.lock = threading.Lock()

    def __call__(self, y: np.ndarray) -> np.ndarray:
        import torch
        with self.lock, torch.no_grad():
            e = self.enc.encode_batch(torch.from_numpy(y).unsqueeze(0)).squeeze().numpy()
        return e / (np.linalg.norm(e) + 1e-9)


def handler(emb: Embedder, min_speech: float):
    class H(BaseHTTPRequestHandler):
        def answer(self, code, obj):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.path == "/health":
                return self.answer(200, {"ok": True})
            self.answer(404, {"error": "not found"})

        def do_POST(self):
            if self.path != "/embed":
                return self.answer(404, {"error": "not found"})
            size = int(self.headers.get("Content-Length") or 0)
            if size <= 0 or size > MAX_BYTES:
                return self.answer(413, {"error": "a clip up to 8 MB"})
            data = self.rfile.read(size)
            try:
                y = decode(data)
            except Exception as e:
                return self.answer(400, {"error": f"not audio: {e}"})
            s = speech_only(y)
            out = {"speech": round(len(s) / SR, 2), "total": round(len(y) / SR, 2)}
            if out["speech"] >= min_speech:
                out["v"] = [round(float(x), 6) for x in emb(s)]
            self.answer(200, out)

        def log_message(self, fmt, *args):
            pass

    return H


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8291)
    ap.add_argument("--cache", type=Path, default=Path(__file__).resolve().parent / "models" / "ecapa")
    ap.add_argument("--min-speech", type=float, default=1.0, help="seconds of speech needed for a fingerprint")
    a = ap.parse_args()
    emb = Embedder(a.cache)
    emb(np.zeros(SR, dtype=np.float32))          # load and warm up before taking requests
    srv = ThreadingHTTPServer((a.host, a.port), handler(emb, a.min_speech))
    print(f"voiceprint on {a.host}:{a.port}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
