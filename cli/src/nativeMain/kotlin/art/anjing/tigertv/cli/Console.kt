@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package art.anjing.tigertv.cli

import kotlinx.cinterop.*
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import platform.posix.*

internal data class CliPaths(val cache: String, val state: String, val log: String)

internal fun initializeConsole() { signal(SIGPIPE, SIG_IGN) }

internal fun output(text: String, error: Boolean = false) {
    val bytes = text.encodeToByteArray()
    if (bytes.isEmpty()) return
    val stream = if (error) stderr else stdout
    bytes.usePinned {
        val size = bytes.size.toULong()
        if (fwrite(it.addressOf(0), 1u, size, stream) != size || fflush(stream) != 0) {
            if (error) return
            terminate(if (posix_errno() == EPIPE) 0 else 1)
        }
    }
}

@OptIn(ExperimentalNativeApi::class)
internal fun cliPaths(): CliPaths? {
    fun String.asAbsoluteDir() = takeIf { it.startsWith('/') }?.let { it.trimEnd('/').ifEmpty { "/" } }
    fun absoluteEnv(name: String) = getenv(name)?.toKString()?.asAbsoluteDir()
    val macOS = Platform.osFamily == OsFamily.MACOSX
    val home = absoluteEnv("HOME")
        ?: getpwuid(getuid())?.pointed?.pw_dir?.toKString()?.asAbsoluteDir()
        ?: return null
    val xdgCache = absoluteEnv("XDG_CACHE_HOME")?.let { "$it/tigertv" }
    val xdgState = absoluteEnv("XDG_STATE_HOME")?.let { "$it/tigertv" }
    if (macOS) {
        val cache = xdgCache ?: "$home/Library/Caches/TigerTV"
        val state = xdgState ?: "$home/Library/Application Support/TigerTV"
        val log = xdgState?.let { "$it/tigertv.log" } ?: "$home/Library/Logs/TigerTV/tigertv.log"
        return CliPaths(cache, state, log)
    }
    val cache = xdgCache ?: "$home/.cache/tigertv"
    val state = xdgState ?: "$home/.local/state/tigertv"
    return CliPaths(cache, state, "$state/tigertv.log")
}

internal fun terminate(code: Int): Nothing { exit(code); error("unreachable") }
