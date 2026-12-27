package art.anjing.tigertv.cli

import art.anjing.tigertv.core.CoreService
import art.anjing.tigertv.core.FileLogger
import art.anjing.tigertv.core.PlaybackHistory
import art.anjing.tigertv.core.platformStorage
import art.anjing.tigertv.core.wireJson
import art.anjing.tigertv.domain.SearchResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

private const val USAGE = "用法: tigertv [--config PATH] <command> [options]"
private const val HELP = """小老虎爱看剧 (TigerTV)
$USAGE

  search <关键词>                      搜索并聚合所有资源
  fetch (--site <完整资源名> | --site-key <来源键>) --video-id <正整数>
                                      获取指定资源的详情、线路和选集
  logs [--full | --clear]              最近 50 行日志；全部查看或清空
  --help                              显示帮助
  --version                           显示版本

--config 必须放在业务命令之前，指定本地 JSON 配置并跳过远程配置。
关键词含空格时使用引号，以 - 开头时使用 search -- <关键词>。
fetch 使用搜索结果中的 site_key 和 vod_id，也可用 --site 指定唯一的完整站名。
search / fetch 输出 JSON；logs 输出文本；错误写入 stderr。
退出码: 0 成功，1 业务错误，2 参数错误。

示例:
  tigertv search "两京十五日"
  tigertv fetch --site "🎬360 资源" --video-id 123
"""

private fun cliSearch(response: SearchResponse, history: PlaybackHistory) = buildJsonObject {
    put("query", response.keyword)
    put("works", JsonArray(response.works.map { work ->
        val played = history.work(work.id)
        buildJsonObject {
            put("id", work.id)
            put("title", work.title)
            put("display_source", work.displaySourceId)
            put("sources", wireJson.encodeToJsonElement(work.sources))
            played?.site?.let { put("last_played_site", it) }
            history.recentSite?.let { put("recent_played_site", it) }
            played?.resources?.takeIf { it.isNotEmpty() }?.let { put("playback", wireJson.encodeToJsonElement(it)) }
            played?.positions?.takeIf { it.isNotEmpty() }?.let { put("playback_positions", wireJson.encodeToJsonElement(it)) }
            played?.sourceKey?.let { put("last_played_source_key", it) }
        }
    }))
}

private class Usage(message: String) : Exception(message)
private sealed interface Command {
    sealed interface Catalog : Command
    data class Search(val query: String) : Catalog
    data class Fetch(val site: String, val byKey: Boolean, val videoId: Int) : Catalog
    data class Logs(val mode: String?) : Command
}

private data class Arguments(val configPath: String?, val command: Command)

private fun parse(args: List<String>): Arguments {
    var index = 0
    var configPath: String? = null
    if (args.firstOrNull() == "--config") {
        configPath = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: throw Usage("--config 需要非空文件路径")
        index = 2
    }
    val command = args.getOrNull(index) ?: throw Usage("缺少命令")
    val rest = args.drop(index + 1)
    return when (command) {
        "search" -> {
            val literal = rest.firstOrNull() == "--"
            val values = if (literal) rest.drop(1) else rest
            if (values.size != 1 || values[0].isBlank() || (!literal && values[0].startsWith("-"))) {
                throw Usage("search 需要一个关键词；以 - 开头时使用 -- <关键词>")
            }
            Arguments(configPath, Command.Search(values[0]))
        }
        "fetch" -> {
            var site: String? = null
            var siteKey: String? = null
            var id: Int? = null
            var n = 0
            while (n < rest.size) {
                when (rest[n]) {
                    "--site" -> {
                        val value = rest.getOrNull(n + 1) ?: throw Usage("--site 缺少参数值")
                        if (site != null || value.isBlank()) throw Usage("--site 需要一个非空资源名，且只能指定一次")
                        site = value
                    }
                    "--site-key" -> {
                        val value = rest.getOrNull(n + 1) ?: throw Usage("--site-key 缺少参数值")
                        if (siteKey != null || value.isBlank()) throw Usage("--site-key 需要一个非空来源键，且只能指定一次")
                        siteKey = value
                    }
                    "--video-id" -> {
                        val value = rest.getOrNull(n + 1) ?: throw Usage("--video-id 缺少参数值")
                        if (id != null) throw Usage("--video-id 只能指定一次")
                        id = value.toIntOrNull()?.takeIf { it > 0 } ?: throw Usage("--video-id 需要正整数")
                    }
                    else -> throw Usage("未知参数: ${rest[n]}")
                }
                n += 2
            }
            if ((site == null) == (siteKey == null)) throw Usage("请指定 --site 或 --site-key 其中之一")
            Arguments(configPath, Command.Fetch(siteKey ?: site.orEmpty(), siteKey != null, id ?: throw Usage("缺少 --video-id")))
        }
        "logs" -> {
            if (configPath != null) throw Usage("logs 不使用 --config")
            if (rest.any { it != "--full" && it != "--clear" }) throw Usage("logs 仅支持 --full 和 --clear")
            if (rest.distinct().size != rest.size) throw Usage("日志参数只能指定一次")
            if ("--full" in rest && "--clear" in rest) throw Usage("--full 和 --clear 不能同时使用")
            Arguments(null, Command.Logs(rest.singleOrNull()))
        }
        else -> throw Usage("未知命令: $command")
    }
}

private fun isHelpRequest(args: Array<String>): Boolean {
    val helpFlags = setOf("--help", "-h")
    val commands = setOf("search", "fetch", "logs")
    val withoutConfig = if (args.size >= 2 && args[0] == "--config" && args[1].isNotBlank()) args.drop(2) else args.toList()
    if (withoutConfig.isEmpty()) return args.isEmpty()
    return (withoutConfig.size == 1 && withoutConfig[0] in helpFlags) ||
        (withoutConfig.size == 2 && withoutConfig[0] in commands && withoutConfig[1] in helpFlags)
}

private suspend fun execute(command: Command.Catalog, core: CoreService): String = when (command) {
    is Command.Search -> {
        val response = core.catalog.search(command.query, requireCompletedSite = true)
        wireJson.encodeToString(cliSearch(response, core.history.snapshot()))
    }
    is Command.Fetch -> {
        val detail = if (command.byKey) core.catalog.fetchBySiteKey(command.site, command.videoId)
            else core.catalog.fetch(command.site, command.videoId)
        wireJson.encodeToString(detail)
    }
}

fun main(rawArgs: Array<String>) {
    initializeConsole()
    if (isHelpRequest(rawArgs)) {
        output(HELP)
        return
    }
    if (rawArgs.contentEquals(arrayOf("--version"))) { output("tigertv $VERSION\n"); return }
    val parsed = try { parse(rawArgs.toList()) } catch (e: Usage) {
        output("$USAGE\n错误: ${e.message}\n", true)
        terminate(2)
    }
    val storage = platformStorage()
    val paths = cliPaths() ?: run {
        output("错误: 无法确定用户目录\n", true)
        terminate(1)
    }
    val logger = FileLogger(storage, paths.log)
    try {
        val command = parsed.command
        val text = when (command) {
            is Command.Logs -> {
                if (command.mode == "--clear") {
                    storage.writeAtomic(paths.log, "")
                    "日志已清空"
                } else {
                    val lines = storage.read(paths.log).orEmpty().lines().filter { it.isNotEmpty() }
                    if (lines.isEmpty()) "日志文件为空"
                    else (if (command.mode == "--full") lines else lines.takeLast(50)).joinToString("\n")
                }
            }
            is Command.Catalog -> {
                val core = CoreService(paths.cache, parsed.configPath, storage, logger = logger,
                    searchCacheTtlMillis = 0, historyDirectory = paths.state)
                try {
                    runBlocking { execute(command, core) }
                } finally {
                    core.close()
                }
            }
        }
        output("$text\n")
    } catch (e: Exception) {
        val message = "错误: ${e.message ?: e.toString()}"
        logger.log("ERROR", "main", message)
        output("$message\n", true)
        terminate(1)
    }
}
