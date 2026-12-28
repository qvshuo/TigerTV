#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
docker build -f web/shelf/Dockerfile -t tigertv-shelf:check .
docker run --rm --network none --tmpfs /data --volume /media --tmpfs /tmp \
  -v "$PWD/web/shelf/check.ts:/app/web/shelf/check.ts:ro" --entrypoint bun \
  tigertv-shelf:check check.ts
