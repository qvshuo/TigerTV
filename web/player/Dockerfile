FROM --platform=$BUILDPLATFORM oven/bun:1.5.0-alpine AS build
WORKDIR /app/web
COPY web/package.json web/bun.lock ./
RUN bun install --frozen-lockfile
COPY web/ ./
COPY shared/ /app/shared/
RUN bun run build

FROM oven/bun:1.5.0-alpine
LABEL org.opencontainers.image.title="TigerTV"
WORKDIR /app/web
COPY --from=build /app/web/player/dist/ player/dist/
COPY web/player/server/ player/server/
COPY web/common/ common/
COPY shared/ /app/shared/
USER bun
EXPOSE 4389
CMD ["bun", "player/server/index.ts"]
