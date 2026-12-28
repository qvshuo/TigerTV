# Web/PWA 开发与部署

```sh
cd web
bun install --frozen-lockfile
bun run dev
bun run build
bun run start
```

播放器和 TigerShelf 在 `web/` 共用 Bun 依赖。播放器构建输出到 `player/dist/`，执行 `bun run build:shelf` 将管理页构建到 `shelf/dist/`。

Vite 开发时复用生产元数据处理器。PWA 只预缓存同一构建的应用外壳。在线导航读取当前站点，离线使用已安装的外壳。新版本等待用户确认更新或旧页面全部关闭后激活，更新入口在播放器以外的页面展示。播放器模块加载失败时检查更新，有新版本就绪即可在失败页更新。离线豆瓣快照用 `bun web/scripts/update-douban.mjs`（仓库根目录）更新。

Web 默认读取仓库手动维护的 [LunaTV-config.json](../../shared/LunaTV-config.json)。来源启用条件见[跨端契约](../contract.md#来源与搜索)。修改默认名单后重新构建镜像。`TIGERTV_SITES` 可从名单中按配置键选取子集。

## Compose

[Web Player](../../web/player/compose.yaml) 和 [TigerShelf](../../web/shelf/compose.yaml) 可独立部署。在各自的配置目录执行 `docker compose up -d --pull always`，默认拉取 GHCR 的 `latest`。要固定版本，在对应目录的 `.env` 中设置 `TIGERTV_IMAGE=ghcr.io/qvshuo/tigertv-web:v6.1.1` 或 `TIGERSHELF_IMAGE=ghcr.io/qvshuo/tigertv-shelf:v6.1.1`，将示例标签替换为目标 Release 标签。

Web 默认监听 `0.0.0.0:4389`。可复制 [配置示例](../../web/player/.env.example) 为同目录的 `.env`，设置监听地址、端口、来源子集、跨域来源与弹幕服务。从旧目录升级时保留原 Compose 项目名和 `.env`。

使用已有反代网络时，在 Web 配置目录放入 [compose.network.yaml](../../web/player/compose.network.yaml)，通过 `TIGERTV_PROXY_NETWORK` 指定网络并运行 `docker compose -f compose.yaml -f compose.network.yaml up -d --pull always`。反代访问 `tigertv:4389`，无需发布宿主机端口。子目录部署时反代剥离前缀，访问地址保留末尾斜杠。

从源码调试时，在仓库根目录构建本地镜像并复用同一份配置。

```sh
docker build -f web/player/Dockerfile -t tigertv-web:local .
TIGERTV_IMAGE=tigertv-web:local docker compose -f web/player/compose.yaml up -d --pull never

docker build -f web/shelf/Dockerfile -t tigertv-shelf:local .
TIGERSHELF_IMAGE=tigertv-shelf:local docker compose -f web/shelf/compose.yaml up -d --pull never
```

Gateway 限定上游来源、接口及公开豆瓣海报路径。配置响应只投影来源键和站名。元数据并发上限为 20，其中 4 个名额保留给详情，弹幕转发共享全部 20 个并发名额。可选的运行时环境变量 `DANMU_API_URL`（可在 `web/player/.env` 中配置）启用 `/api/metadata/danmaku/` 下 3 个只读弹幕接口的同源白名单转发，Gateway 为其提供 64 MiB 内存 LRU 缓存、并发请求合并（Singleflight）、按需 Gzip 响应压缩与 `X-TigerTV-Error` 上游异常分类透传，不在配置接口或前端暴露上游地址与令牌；用户在设置页填写了自定义弹幕地址时，优先直连自定义地址。豆瓣分页与缓存阈值以 [shared/product-defaults.json](../../shared/product-defaults.json) 为准。前端在详情页后台预加载播放器分块并预热目标集 HLS 清单（及自动连播尾声预热下一集清单与首片）。默认同源，`TIGERTV_WEB_ORIGIN` 只允许指定 Origin 的元数据客户端。浏览器直连媒体 CDN 和用户自定义的弹幕服务，由这些上游决定 TLS、授权、CORS 及播放兼容性。原生 HLS 在不能安全拦截清单时保留原流。

Gateway 仅接受直接 HTTPS 元数据端点，拒绝嵌套 url 参数和重定向。被拒绝的配置键会写入启动日志。

测量下载首字节、传输、解析和布局应分别记录。渲染时钟验收只证明与播放器时间一致，轨道与剧情的语义对齐仍需核对版本和广告。[弹幕与时间轴](../contract.md#播放与弹幕)
