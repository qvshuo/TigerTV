# 开发与发布

## 模块与状态

| 模块 | 职责与依赖 |
|---|---|
| `core/` | Kotlin Domain 保存领域模型。Core 使用 Domain 实现来源、搜索、匹配及业务策略，CoreService 提供公共入口。HistoryStore 拥有搜索历史、书签和播放进度，目录查询独立于用户记录。搜索、配置、热门推荐和封面缓存各按自己的生命周期管理。 |
| `android-tv/` | Compose TV 和 Media3 依赖 Core。ViewModel 管理搜索和媒体库，DetailSession 管理当前详情与返回焦点，PlaybackSession 管理播放尝试与恢复，DetailRequests 管理详情缓存和在途请求。Media3Controller 接收引擎事件并管理媒体预热，DanmakuState 持有当前分集的匹配、轨道和手动选择。 |
| `cli/` | Kotlin/Native 搜索、详情和日志命令，依赖 Core。 |
| `web/player/` | 浏览器历史记录导航身份和返回焦点，搜索会话拥有结果和来源进度，详情访问拥有当前选择，详情请求缓存可复用在途请求。播放控制器拥有媒体、时钟和尝试的原始位置，弹幕会话拥有请求、轨道和选择，storage 持久化用户状态。`web/common/` 保存浏览器、Gateway 与 Shelf 共用的纯工具与契约。Bun Gateway 提供静态 Web、白名单元数据及可选的白名单只读弹幕代理，媒体直连。 |
| `web/ui/` | 播放器与 TigerShelf 共用的组件和样式。 |
| `web/shelf/` | 独立局域网单进程 Bun 追更服务，复用 `web/common/`，`server/subscriptions.ts` 管理订阅与选集，`database.ts` 管理 SQLite，`queue.ts` 调度检查与保存，`storage.ts` 管理媒体目录与容量，`media.ts` 下载和封装，`library.ts` 提供目录与视频读取。管理页与服务端共用 `web/common/shelf.ts`。 |
| `shared/` | 手动维护的来源配置，以及分类、默认值、HLS、弹幕及超时的权威 JSON 定义。数据行为见[跨端契约](contract.md)及[夹具](fixtures/)。 |

活跃产品为 Android TV、Web/PWA、CLI 和独立局域网追更服务 TigerShelf。桌面和移动端使用 Web/PWA。CLI 支持 macOS arm64 和 Linux x86_64、arm64。

## CLI 使用

从 GitHub Releases 下载对应平台的 CLI 归档，解压后将 `tigertv` 放进 PATH。也可在仓库根目录运行 `bash scripts/install-cli.sh`，脚本下载发布包并验证 SHA-256。

脚本默认安装到 `~/.local/bin`，不修改 PATH。如果终端找不到 `tigertv`，将该目录加入 shell 的 PATH。

```sh
tigertv
tigertv --help
tigertv search '两京十五日'
tigertv fetch --site '🎬360 资源' --video-id 123
tigertv --config shared/LunaTV-config.json search '两京十五日'
tigertv logs
```

无参数与 `--help` 显示同一份帮助。`fetch --site-key` 使用搜索结果中的 `site_key`，`--video-id` 使用 `vod_id`。完整站名唯一时也可用 `--site`。搜索和详情输出 JSON，详情保留播放和下载线路。CLI 使用当前用户的缓存和状态目录，Linux 支持 `XDG_CACHE_HOME` 和 `XDG_STATE_HOME`。

## 来源维护

来源配置的启用条件见[跨端契约](contract.md#来源与搜索)。直接编辑 [LunaTV-config.json](../shared/LunaTV-config.json)，修改后检查 API 和详情返回的播放线路。

Web 镜像打包这份文件，修改默认名单后重新构建镜像。CLI 指定 `--config` 时读取本地文件；Core 的远程加载与缓存行为见[跨端契约](contract.md#来源与搜索)。

## 开发命令

以下验证命令供用户明确要求时使用。CI 保留自动检查。

Shelf 的离线回归只通过 `sh web/shelf/check.sh` 在隔离容器中执行。不要直接运行 `check.ts`，它会向绝对路径写入测试媒体和数据。

用 Android Studio 打开 `android-tv/`。根 Gradle 构建 Core 和 CLI，无需 Android SDK。两个 Gradle 入口共用 Wrapper、版本目录和 Java 21 配置。Android 构建的 Core 输出保持独立。

```sh
./gradlew :core:jvmTest :core:macosArm64Test :cli:linkReleaseExecutableMacosArm64
python3 scripts/check-architecture.py
python3 scripts/check-cli-contract.py cli/build/bin/macosArm64/releaseExecutable/tigertv.kexe
./android-tv/gradlew :core:jvmTest testDebugUnitTest lintDebug assembleDebug
./android-tv/gradlew connectedDebugAndroidTest
(cd web && bun install --frozen-lockfile && bun run check && bun run check:shelf && bun test && bun run build)
sh web/shelf/check.sh
```

Linux 的原生任务为 `:core:linuxX64Test`、`:cli:linkReleaseExecutableLinuxX64` 和 `:cli:linkReleaseExecutableLinuxArm64`。分别在对应架构运行同一 CLI 契约检查。Linux 发布以 Ubuntu 24.04 为基线，运行依赖 glibc、libcurl、`libcrypt.so.1`（Ubuntu 的 `libcrypt1`）和系统 CA 证书。

## 发布

在 [Gradle 版本目录](../gradle/libs.versions.toml)更新 `tigertv` 和 `androidVersionCode`。PR 和推送到 main 时执行检查。发布前在实体 TV 核对遥控器与播放，确认候选提交后用 `workflow_dispatch` 发布该提交。Release 提供双 ABI Android APK、macOS arm64 和 Linux x86_64 / arm64 CLI，附 SHA-256。

Release 成功后，工作流从同一提交构建 Web 和 Shelf 的 `linux/amd64`、`linux/arm64` 镜像，推送到 GHCR，使用 Release 标签和提交 SHA。只有当前最新 Release 的镜像才更新 `latest`。镜像发布失败时重试对应任务即可，无需重建 Release。

Android 使用 `~/.android/debug.keystore` 的 `androiddebugkey`，CI 从 Android 签名 secrets 恢复同一密钥。证书 SHA-256 为 `0d81ab7cb1a16d58d91a953fe62049eb77fc840cc544a297ae1854f54bc73b96`。发布时提升 versionCode，不生成替代密钥。CI 正式发布构建同时读取可选的 `DANMU_API_URL` secret 注入默认弹幕服务地址（push 与 PR 的 debug 构建不注入）。

[Web 部署](development/web.md) · [HLS 与真实来源验收](development/android-tv-sources.md) · [弹幕开发](development/danmu-api.md)
