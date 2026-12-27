# 弹幕开发

服务由用户独立运行。自定义基址可有令牌路径，追加 API 路径时必须保留此前缀。Web 可通过运行时环境变量 `DANMU_API_URL`（在 `web/player/.env` 中配置）由 Gateway 提供同源只读白名单转发（`/api/metadata/danmaku/`），Gateway 侧具备 LRU 缓存、并发请求合并（Singleflight）、Gzip 压缩与 `X-TigerTV-Error` 错误分类透传（401/403/429 受限、408/504 超时、502 服务异常或不可达）；Android TV 发布构建可通过 GitHub Secret `DANMU_API_URL` 编译期注入内置默认地址，本地 Android Studio 开发可在已忽略的 `android-tv/local.properties` 中配置 `DANMU_API_URL`（环境变量 `DANMU_API_URL` 优先）；两端设置页均只编辑用户自定义覆盖地址、不回显默认地址，自定义地址优先。双端客户端均具备持久化轨道缓存、搜索与选集缓存、自动匹配与手动选择分离存储、瞬时异常有限重试、并发先到先显自动升级以及播放器级连播下一集预取，并在异常日志与存储键中对基址与令牌脱敏。服务内的作品与剧集 ID 不跨实例复用，来源字段也不代表作品原播平台。评论时间与参考时长以秒计，客户端不重复应用服务端偏移。[上游 danmu_api](https://github.com/huangxd-/danmu_api)

`DANMU_API_URL` 可向 `./gradlew :core:jvmTest --tests '*DanmakuLiveTest' --rerun-tasks` 提供本机测试地址。调查完整轨道时关闭服务端全量采样限制。

## 匹配与缓存的依据

- [Plex 剧集命名规则](https://support.plex.tv/articles/naming-and-organizing-your-tv-show-files/)区分季集、播出日期和特别篇。TigerTV 先确定作品，再判断分集。明确冲突直接排除。分集的结构化证据从强到弱为日期与集号字段完全一致、同日期但一方缺集号、集名同号但一方缺日期、仅服务目录序号吻合。代码中的 4 至 1 只表示上述顺序。同一作品目录里，重复的分集 ID 只计一次。最高档有多个不同 ID 时留给手选。
- 先比对规范化主标题与别名。名称近似匹配采用 [Levenshtein 编辑距离](https://nlp.stanford.edu/IR-book/html/htmledition/edit-distance-1.html)。相似度为 1 减去距离除以较长名称的长度。参考 [Apache Commons Text 的限距实现](https://github.com/apache/commons-text/blob/master/src/main/java/org/apache/commons/text/similarity/LevenshteinDistance.java)，只计算阈值允许的对角带，整行超限就停止。仅当目标与候选均无日期和明确集号时，才用名称近似度判断分集。仅文本匹配使用分差阈值。作品或分集匹配成功无法证明两个剪辑的时间轴一致。
- 内存容量不足时先清过期项，再按 [LRU](https://redis.io/docs/latest/develop/reference/eviction/) 淘汰有效项。Gateway 的原文和 gzip 副本共用字节预算，单项装不下时直接返回，避免挤掉其他缓存。
- 同键在途请求参考 [singleflight](https://pkg.go.dev/golang.org/x/sync/singleflight) 合并。手动刷新搜索跳过旧缓存和旧的普通请求，重叠刷新共享一个新请求。旧请求可向原调用方返回结果，不能覆盖新缓存。手动和自动轨道请求的超时不同，客户端分开合并。
- 目录和轨道借鉴 [RFC 9111 §4.2](https://www.rfc-editor.org/rfc/rfc9111.html#section-4.2) 的新鲜度计算。Web Gateway 用 `Age` 传递已缓存的整秒数，浏览器从本地有效期扣除这段时间。没有可读 `Age` 时从接收响应起算。写盘、回填内存和再次读取均不续期。手动选择记录与轨道内容的有效期分开处理。

[共享配置](../../shared/danmaku-selection.json)中的相似度阈值、最短长度、分差、平台顺序、时长容差、数量倍率、缓存容量和有效期均为本项目策略。改动时注明产品约束或样本依据。匹配按作品划分调参与留出样本，分别报告自动匹配准确率、覆盖率和错集数，单列同名、跨季、上下篇及特别篇。缓存按同一请求序列比较命中率、回源次数、首条弹幕等待时间和过期命中数。现有[共享夹具](../fixtures/danmaku-matching.sample.json)用于回归，不代表线上准确率。

## 会话与渲染

Android TV 的 `DanmakuState` 和 Web 的 `danmaku/session.ts` 分别持有当前会话的请求、轨道和手动选择。匹配、优先级和 Canvas 行为见[跨端契约](../contract.md#播放与弹幕)。

Android `LiveDanmakuPlaybackTest` 已精简移除；弹幕回退与渐进升级由 `DanmakuFallbackTest` 与 `DanmakuProgressiveTest` 覆盖。

## 本地目录采集

将弹幕服务地址放入本地环境变量 `DANMU_API_URL`，然后在仓库根目录运行：

```sh
bun web/scripts/collect-danmaku.ts <Gateway地址> /tmp/tigertv-danmaku-corpus
```

再次使用同一输出目录可续采。失败记录写入 `failures.jsonl`。缓存只存目录字段和集名，媒体 URL 与弹幕内容不落盘。代表样本见 [真实目录夹具](../fixtures/danmaku-catalog-capture.sample.json)。

弹幕 API 的 `episodeNumber` 有时是列表序号。集名明确写出集数或期数时优先使用集名。`seasonId` 通过 `seasons[].id` 关联季名。作品标题明确给出季数时，单个名为 `Season 1` 的分组沿用作品季数。
