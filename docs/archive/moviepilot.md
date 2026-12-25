# 用 MoviePilot V3 订阅 TigerTV 六分类

使用已安装 Docker Compose 的 Linux 主机和现有 RSSHub 即可。先验证榜单识别，再配置资源获取。可将整理目录挂载给 TigerShelf。

## 启动

在家庭服务器运行以下命令。示例使用 13000 端口，请仅在可信网络开放，首次启动后立即初始化管理员。

```sh
mkdir -p ~/Lab/MoviePilot/config
cd ~/Lab/MoviePilot
cat > compose.yaml <<'YAML'
services:
  moviepilot:
    image: jxxghp/moviepilot-v3:latest
    restart: unless-stopped
    ports:
      - "13000:3000"
    environment:
      TZ: Asia/Shanghai
    volumes:
      - ./config:/config
YAML
docker compose up -d
docker compose ps
```

打开 `http://服务器局域网地址:13000`，创建管理员、设置密码并保存 API Key。使用默认 SQLite 即可。页面打不开时，在同一目录运行 `docker compose logs --tail 60 moviepilot`，请勿公开完整日志。

## 先完成站点认证

管理员登录和 MoviePilot 站点认证是两件事。官方「豆瓣榜单订阅」（DoubanRank）要求认证等级至少为 2。等级不足时，市场会隐藏该插件。

1. 在设置中查找「用户认证」或「认证站点」，选择自己已有账号且受支持的认证站点，按页面提示填写该站点要求的参数。RSSHub、OpenList 和 115 的访问凭据不能代替站点认证。
2. 保存后确认站点认证成功。进入插件市场，在市场内搜索「豆瓣榜单订阅」。顶部全局搜索用于搜索影视。
3. 如果仍找不到，检查插件市场仓库是否包含 `https://github.com/jxxghp/MoviePilot-Plugins`，清除市场筛选条件后刷新。没有符合条件的站点账号时，先跳过后续插件配置。

参考 [V3 官方插件清单](https://github.com/jxxghp/MoviePilot-Plugins/blob/main/package.v3.json) 和 [MoviePilot 的插件认证规则](https://github.com/jxxghp/MoviePilot/blob/v3/app/runtime/extensions/plugin/access.py)。

## 配置榜单

1. 在插件市场安装官方「豆瓣榜单订阅」。保持内置热门榜单未选中，评分门槛留空。
2. 在「自定义榜单地址」中填写以下六行，将 rsshub.example.org 替换成自己的 RSSHub 域名。建议先只填第一行，关闭自动下载，运行一次核对订阅历史。
3. 核对无误后填齐六行，启用插件。将周期设为 `0 */6 * * *`，每六小时更新一次。

```text
https://rsshub.example.org/douban/list/tv_domestic
https://rsshub.example.org/douban/list/tv_variety_show
https://rsshub.example.org/douban/list/tv_american
https://rsshub.example.org/douban/list/tv_korean
https://rsshub.example.org/douban/list/tv_japanese
https://rsshub.example.org/douban/list/tv_animation
```

每类最多 50 条。两端缓存更新时间可能不同。如果 RSS 条目的 link 为空，插件会尝试用片名和描述中的年份识别。检查同名作品及第二季等续作是否匹配正确。已有订阅、媒体库已存在、评分过滤和识别失败都会影响订阅数。退出榜单不会自动取消已创建的订阅。

## 接入媒体库

RSS 只提供片单。自动获取还需要可用的授权来源和下载方式。若使用 115，请在 MoviePilot 存储管理中使用官方开放平台授权。先用一条有权获取的资源验证云端离线下载、同盘整理和播放，避免启用本地下载再上传的流程。仅添加 115 存储不会自动把订阅发送到 115 离线下载。

将包含 Movies、TV Shows 的目录挂载到 TigerShelf 的 `/media`，在 Android TV 设置中填写 TigerShelf 地址。

参考 [MoviePilot V3 安装说明](https://github.com/jxxghp/MoviePilot/tree/v3)、[初始化流程](https://github.com/jxxghp/MoviePilot/blob/v3/docs/v2-to-v3-overview.md)、[豆瓣榜单订阅](https://github.com/jxxghp/MoviePilot-Plugins/tree/main/plugins.v3/doubanrank) 和 [RSSHub 豆瓣榜单实现](https://github.com/DIYgod/RSSHub/blob/master/lib/routes/douban/other/list.ts)。
