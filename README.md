<p align="center">
  <img width="128" height="128" src="assets/branding/web/logo.png" alt="TigerTV 图标">
</p>

# 小老虎爱看剧（TigerTV）

在电视、电脑和手机上搜索和观看影视剧，支持多个资源站。

## 特性

- **Android TV 应用**　用遥控器搜索、选集、切换播放来源
- **Web/PWA**　在电脑或手机浏览器中观看，也可安装到设备
- **浏览与播放**　豆瓣热门推荐、继续观看、自动连播和倍速记忆
- **智能弹幕**　自动匹配弹幕，也可手动选择来源和剧集
- **去广告**　自动跳过识别到的博彩插播
- **命令行工具**　搜索剧集、获取播放和下载链接、查看日志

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

已有 TigerTV 地址，直接用浏览器打开即可。

自己搭建时，安装 Docker 后，将 [compose.yaml](web/player/compose.yaml) 下载到单独的文件夹，在该目录运行以下命令。以后更新也使用同一条命令。

```sh
docker compose up -d --pull always
```

在本机打开 [TigerTV](http://localhost:4389)。用其他设备访问时，将 `localhost` 换成服务器地址。

在浏览器菜单中选择「安装应用」或「添加到主屏幕」，下次就能从桌面直接打开。如需弹幕，可在「设置」中填写弹幕服务地址。

### Android TV 应用

1. 从 [Releases](https://github.com/qvshuo/TigerTV/releases) 下载 `TigerTV-AndroidTV-universal.apk`。
2. 将安装包传到电视上，打开并按提示安装。

应用启动时会自动检查更新，也可以在「设置」中选择「检查更新」。

**系统要求**　Android 14 及以上版本。

### 命令行工具

支持 Apple 芯片的 Mac，以及 x86_64 和 arm64 的 Linux。

运行以下命令即可安装。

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

## 小老虎来追剧（TigerShelf）

TigerShelf 是可选的家庭媒体库。订阅喜欢的剧集后，有新集时会自动保存到家里的设备上。你也可以在电视上观看自己收藏的电影和剧集。

1. 将 [TigerShelf 的 compose.yaml](web/shelf/compose.yaml) 下载到另一个文件夹，按[使用说明](web/shelf/README.md#运行)选择保存目录。用上面的命令启动服务，打开 [管理页](http://localhost:4390)。
2. 搜索剧名，选好资源站，点击「订阅并保存」。默认保存全部剧集，也可以先点选想从哪一集开始保存。
3. 在 Android TV 的「设置 → TigerShelf」中填入管理页地址，保存后即可在电视上观看。

电视会优先播放本地剧集。连播时如果缺了一集，会尝试从在线资源站接着播。移除订阅后，已保存的视频仍会保留。

目前只有 Android TV 支持连接 TigerShelf。管理页无需登录，请仅在可信的家庭网络中使用。
