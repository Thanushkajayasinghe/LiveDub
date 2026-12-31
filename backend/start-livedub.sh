#!/usr/bin/env bash
set -e

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
CACHE_DIR="${APP_DIR}/cache"

cd "${APP_DIR}"
mkdir -p "${CACHE_DIR}"

docker build -t livedub .
docker rm -f livedub 2>/dev/null || true

EXTRA_VOLS=()
if [ -f "${APP_DIR}/cookies.txt" ]; then
  EXTRA_VOLS+=(-v "${APP_DIR}/cookies.txt:/app/cookies.txt:ro" -e "YTDLP_COOKIES_FILE=/app/cookies.txt")
fi

docker run -d \
  --name livedub \
  --network host \
  --env-file "${APP_DIR}/.env" \
  -e PORT=7878 \
  -e TZ=Asia/Colombo \
  -e OLLAMA_URL=http://127.0.0.1:11434/api/chat \
  -e OLLAMA_MODEL=translategemma:4b \
  -v "${CACHE_DIR}:/tmp/livedub_cache" \
  "${EXTRA_VOLS[@]}" \
  --restart unless-stopped \
  livedub

echo "LiveDub started:"
docker ps --filter "name=livedub"
