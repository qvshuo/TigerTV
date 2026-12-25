#!/bin/sh
set -eu
cd "$(dirname "$0")"
docker compose build shelf
docker run --rm --network none --tmpfs /data --tmpfs /media --tmpfs /tmp \
  -v "$PWD/check.ts:/app/web/shelf/check.ts:ro" --entrypoint bun \
  "$(docker compose config --images shelf)" check.ts
