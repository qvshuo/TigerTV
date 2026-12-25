# TigerTV 工程约定

- 活跃产品为 Android TV、Web/PWA、原生 CLI 和独立局域网追更服务 TigerShelf（`web/shelf/`）。Android TV 和 CLI 依赖 Kotlin Core，Core 依赖 Domain，Domain 不得反向依赖 Core、网络或存储。`web/ui/` 存放播放器与追更服务共用的组件和样式。`web/common/` 仅放纯工具与契约，由浏览器、Bun Gateway 和 Shelf 共用；浏览器不得依赖服务器或 Shelf 代码，Shelf 后端不得依赖 Web UI 或 Gateway。
- 新增实现前搜索现有调用方。一个业务概念只保留一份定义，同一职责只保留一种实现。迁移所有真实调用方后删除旧实现。每份可变状态明确读写所有者和生命周期，保留取消传播及播放会话隔离。
- 跨端规则和默认值以 `shared/` 为准，行为以[契约](docs/contract.md)与[夹具](docs/fixtures/)为准。平台各自实现播放和 UI。没有实际调用方或外部契约的兼容、转发与包装应删除。
- Web Gateway（`web/player/server/`）只提供 Web、白名单元数据及可选的白名单只读弹幕代理（由运行时环境变量配置）。媒体清单、分片、视频和密钥由客户端直连。弹幕服务独立部署。私有 API 地址、令牌、真实临时媒体 URL 和原始日志不得入库。
- 去广告限打断剧情的博彩插播。生产规则必须跨作品复用。片名、集数、固定时间点和完整 URI 不得作为指纹。按[验收口径](docs/development/android-tv-sources.md#博彩插播验收口径)报告效果。
- 默认不写注释。通过命名、类型和结构表达意图。仅保留代码无法表达的重要约定、隐含约束和特殊行为，以及必要的版权、许可证和生成标记。
- 默认不新增测试。只有明确的高风险回归且现有契约夹具或静态约束无法覆盖时，才考虑最小必要测试。保留有价值的夹具，不为覆盖率添加测试或框架。测试、构建、Lint、类型检查、E2E 和其他验证仅在用户明确要求时执行。交付时说明未执行的验证。
- Android TV 优先使用原生 TV Material 和 D-pad，保留返回焦点与播放会话边界。不修改 Android Studio 或 AVD 窗口设置，不用 `-no-window` 启动模拟器。通用 APK 同时包含 `armeabi-v7a` 和 `arm64-v8a`。
- 保留用户未提交的工作、截图、IDE 改动、工具链诊断和发布能力。签名只用指定证书，每次发布增加 versionCode。提交、推送、发布和部署须获明确授权。入口与命令见[开发与发布](docs/README.md)。
