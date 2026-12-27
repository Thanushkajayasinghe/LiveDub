#!/usr/bin/env bash
set -e

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
CACHE_DIR="${APP_DIR}/cache"

cd "${APP_DIR}"
mkdir -p "${CACHE_DIR}"

docker build -t livedub .
docker rm -f livedub 2>/dev/null || true

docker run -d \
  --name livedub \
  --network host \
  --env-file "${APP_DIR}/.env" \
  -e PORT=7878 \
  -e TZ=Asia/Colombo \
  -e OLLAMA_URL=http://127.0.0.1:11434/api/chat \
  -e OLLAMA_MODEL=translategemma:4b \
  -v "${CACHE_DIR}:/tmp/livedub_cache" \
  --restart unless-stopped \
  livedub

echo "LiveDub started:"
docker ps --filter "name=livedub"
