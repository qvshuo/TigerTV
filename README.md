<p align="center">
  <img width="128" height="128" src="assets/branding/web/logo.png" alt="TigerTV 图标">
</p>

# TigerTV · 小老虎爱看剧

多来源影视搜索与播放工具，包含 Android TV 应用、Web/PWA，以及供用户和 AI Agent 使用的命令行工具。

## 特性

- **Android TV 应用**：适配遥控器的多源搜索、选集与播放
- **Web/PWA**：在桌面和手机浏览器中搜索、播放，支持安装到设备
- **浏览播放**：豆瓣热门推荐、继续观看、自动连播和倍速记忆
- **智能弹幕**：自动匹配弹幕，也可手动选择来源和剧集
- **去广告**：自动过滤识别到的博彩插播
- **命令行工具**：搜索、获取链接、查看日志，使用 `tigertv --help` 查看命令

## 可选的 TigerShelf 媒体库

[TigerShelf · 小老虎来追剧](web/shelf/README.md) 在局域网内订阅、保存和提供视频。Android TV 在「设置 → TigerShelf」填写服务地址即可，清空并保存可关闭。Web 和 CLI 仅使用在线资源站。

```sh
docker compose -f web/shelf/compose.yaml up -d --build
```

默认使用 `web/shelf/media/`，可将已有媒体目录挂载至容器的 `/media`。打开 `http://服务器地址:4390` 管理订阅。服务无需登录，请仅在可信局域网使用。

```text
media/
  Movies/Example (2026)/Example (2026).mp4
  TV Shows/Example Show (2025)/Season 00/Example Show S00E01.mkv
  TV Shows/Example Show (2025)/Season 01/Example Show S01E01.mkv
  剧名/第01集.mkv
```

从搜索结果打开作品时，优先使用唯一匹配的本地资源。连播遇到缺集时，会按集号尝试同一作品的在线资源。下集本地已有时优先切回。手动选源和「继续观看」保留原选择。

## 截图

### Android TV

<table>
  <tr>
    <td width="50%"><img src="screenshots/androidtv-1.png" alt="Android TV 首页" width="100%"></td>
    <td width="50%"><img src="screenshots/androidtv-2.png" alt="Android TV 嫁金钗搜索结果" width="100%"></td>
  </tr>
  <tr>
    <td width="50%"><img src="screenshots/androidtv-3.png" alt="Android TV 嫁金钗作品详情" width="100%"></td>
    <td width="50%"><img src="screenshots/androidtv-4.png" alt="Android TV 嫁金钗播放界面" width="100%"></td>
  </tr>
</table>

### Web/PWA

<table>
  <tr>
    <td width="50%"><img src="screenshots/web-1.png" alt="Web 首页" width="100%"></td>
    <td width="50%"><img src="screenshots/web-2.png" alt="Web 后会友期搜索结果" width="100%"></td>
  </tr>
  <tr>
    <td width="50%"><img src="screenshots/web-3.png" alt="Web 后会友期作品详情" width="100%"></td>
    <td width="50%"><img src="screenshots/web-4.png" alt="Web 后会友期播放界面" width="100%"></td>
  </tr>
</table>

## 快速开始

### Web/PWA

克隆此仓库后，在仓库根目录运行：

```bash
docker compose -f web/player/compose.yaml up -d --build
```

打开 `http://localhost:4389` 即可使用。如需弹幕，部署 [danmu_api](https://github.com/huangxd-/danmu_api) 后，可复制 `web/player/.env.example` 为 `web/player/.env` 配置 `DANMU_API_URL` 作为服务端默认地址，或在设置页填写自定义地址。更多选项见 [Web 部署](docs/development/web.md)。

### Android TV 应用

1. 从 [Releases](https://github.com/qvshuo/TigerTV/releases) 下载 `TigerTV-AndroidTV-universal.apk`。
2. 将 APK 安装到 Android TV 设备。

**系统要求：** Android 14+。

### 命令行工具

支持 Apple 芯片的 Mac，以及 x86_64 和 arm64 的 Linux。

一键安装：

```bash
curl -fsSL https://raw.githubusercontent.com/qvshuo/TigerTV/main/scripts/install-cli.sh | bash
```

也可从 [Releases](https://github.com/qvshuo/TigerTV/releases) 下载对应平台的压缩包。安装和配置说明见 [CLI 使用](docs/README.md#cli-使用)。

#### 常用命令

```bash
# 搜索剧集
tigertv search 嫁金钗

# 获取播放 / 下载链接，使用搜索结果里的 site_key 和 vod_id
tigertv fetch --site-key iqiyizyapi.com --video-id 86767

# 查看日志
tigertv logs
```

[开发与发布](docs/README.md)
