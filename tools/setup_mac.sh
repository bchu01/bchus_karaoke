#!/bin/bash
# One-time setup for adding songs to Bchu's Karaoke "My Songs" from this Mac.
# Installs: ffmpeg (audio/video conversion), yt-dlp (downloads), and Demucs (Meta's AI that
# separates vocals from music) in a private Python environment at tools/.venv.
set -euo pipefail
cd "$(dirname "$0")"

echo "==> Installing ffmpeg, yt-dlp and Python 3.12 with Homebrew"
brew install ffmpeg yt-dlp python@3.12

PY="$(brew --prefix python@3.12)/bin/python3.12"
echo "==> Creating tools/.venv"
"$PY" -m venv .venv
.venv/bin/pip install --quiet --upgrade pip
echo "==> Installing Demucs and PyTorch (a few hundred MB)"
.venv/bin/pip install --quiet "torch==2.5.1" "torchaudio==2.5.1" "demucs==4.0.1" soundfile numpy

echo "==> Downloading the AI model once (~80 MB)"
.venv/bin/python -c "from demucs.pretrained import get_model; get_model('htdemucs'); print('model ready')"

echo
echo "Done. Add a song with:"
echo '  python3 tools/add_song.py "https://www.youtube.com/watch?v=..."'
