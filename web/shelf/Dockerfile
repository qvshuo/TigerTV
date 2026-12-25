FROM --platform=$BUILDPLATFORM oven/bun:1.5.0-alpine AS web
WORKDIR /app/web
COPY web/package.json web/bun.lock ./
RUN bun install --frozen-lockfile
COPY web/ ./
COPY shared /app/shared
RUN bun run build:shelf

FROM oven/bun:1.5.0 AS bun
FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl ffmpeg util-linux && rm -rf /var/lib/apt/lists/*
WORKDIR /app/web/shelf
COPY --from=bun /usr/local/bin/bun /usr/local/bin/bun
COPY --from=web /app/web/shelf/dist/ dist/
COPY web/player/public/icon-192.png dist/
COPY shared /app/shared
COPY web/common /app/web/common
COPY web/shelf/server/ server/
EXPOSE 4390
HEALTHCHECK --interval=30s --timeout=5s CMD curl -fsS http://127.0.0.1:4390/health >/dev/null
ENTRYPOINT ["flock","-n","-F","/data/worker.lock","bun","server/server.ts"]
