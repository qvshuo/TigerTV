@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl
import platform.posix.stat

internal actual fun stat.modifiedAtNanos(): Long = st_mtim.tv_sec * 1_000_000_000L + st_mtim.tv_nsec

actual fun platformHttpClient(): HttpClient = configureClient(HttpClient(Curl))
