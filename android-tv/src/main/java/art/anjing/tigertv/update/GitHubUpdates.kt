package art.anjing.tigertv.update

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import art.anjing.tigertv.BuildConfig
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

class UpdateFileProvider : FileProvider()

private const val REPOSITORY = "qvshuo/TigerTV"
private const val APK = "TigerTV-AndroidTV-universal.apk"
private val client = OkHttpClient.Builder()
    .followSslRedirects(false)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()

internal data class Release(val version: String, val size: Long) {
    val url get() = "https://github.com/$REPOSITORY/releases/download/v$version/$APK"
}

internal sealed interface UpdateCheck {
    data object Checking : UpdateCheck
    data object Current : UpdateCheck
    data object Failed : UpdateCheck
    data class Available(val release: Release) : UpdateCheck
}

internal suspend fun checkForUpdate(): UpdateCheck = try {
    latestUpdate()?.let(UpdateCheck::Available) ?: UpdateCheck.Current
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    UpdateCheck.Failed
}

private suspend fun latestUpdate(): Release? =
    fetch("https://api.github.com/repos/$REPOSITORY/releases/latest") { input ->
        val release = JSONObject(input.bufferedReader().readText())
        val tag = release.getString("tag_name")
        require(tag.matches(Regex("""v\d+\.\d+\.\d+""")))
        val version = tag.drop(1)
        val remote = version.split('.').map(String::toInt)
        val current = BuildConfig.VERSION_NAME.split('.').map(String::toInt)
        val difference = remote.indices.firstOrNull { remote[it] != current[it] }
        if (difference == null || remote[difference] < current[difference]) return@fetch null

        val assets = release.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
            .single { it.getString("name") == APK && it.getString("state") == "uploaded" }
        Release(version, apk.getLong("size").also { require(it > 0) })
    }

internal suspend fun Release.download(context: Context, progress: (Int) -> Unit): File {
    val checksum = fetch("$url.sha256") { it.bufferedReader().readLine().orEmpty().substringBefore(' ') }
    require(checksum.matches(Regex("[a-fA-F0-9]{64}")))
    return fetch(url) { input ->
        val directory = context.cacheDir.resolve("updates").apply { mkdirs() }
        val target = directory.resolve(APK)
        val temp = File.createTempFile("download-", ".apk", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            temp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var received = 0L
                var percent = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    require(received <= size)
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    val next = (received * 100 / size).toInt()
                    if (next != percent) {
                        percent = next
                        progress(percent)
                    }
                }
                require(received == size)
            }
            require(digest.digest().toHexString().equals(checksum, ignoreCase = true))
            val manager = context.packageManager
            val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            val installed = manager.getPackageInfo(context.packageName, flags)
            val candidate = requireNotNull(manager.getPackageArchiveInfo(temp.path, flags))
            require(candidate.packageName == installed.packageName && candidate.versionName == version)
            require(candidate.longVersionCode > installed.longVersionCode)
            val signers = requireNotNull(installed.signingInfo?.apkContentsSigners)
            require(signers.isNotEmpty() && signers.contentEquals(candidate.signingInfo?.apkContentsSigners))
            if (!temp.renameTo(target)) throw IOException()
            target
        } finally {
            temp.delete()
        }
    }
}

private suspend fun <T> fetch(url: String, read: (InputStream) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("User-Agent", "TigerTV/${BuildConfig.VERSION_NAME}").build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWith(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        read(requireNotNull(it.body).byteStream())
                    }
                })
            }
        })
    }
