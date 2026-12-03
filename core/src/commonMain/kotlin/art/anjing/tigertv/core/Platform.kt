package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import kotlin.time.Clock

interface Storage {
    fun read(path: String): String?
    fun writeAtomic(path: String, text: String)
    fun append(path: String, text: String) {
        writeAtomic(path, (read(path) ?: "") + text)
    }
    fun modifiedAt(path: String): Long? = null
}

expect fun platformStorage(): Storage
expect fun platformHttpClient(): HttpClient

fun interface Logger {
    fun log(level: String, context: String, message: String)
}

class FileLogger(private val storage: Storage, val path: String) : Logger {
    private var lineCount: Int? = null
    private var lastModified: Long? = null

    override fun log(level: String, context: String, message: String) {
        try {
            val mtime = storage.modifiedAt(path)
            val count = if (lineCount != null && mtime != null && mtime == lastModified) lineCount!!
            else storage.read(path).orEmpty().lines().count { it.isNotEmpty() }
            val timestamp = Clock.System.now().toString().take(19).replace('T', ' ')
            val entry = "$timestamp [$level] [$context]: ${message.replace('\n', ' ')}"
            if (count >= 5000) {
                val lines = storage.read(path).orEmpty().lines().filterTo(mutableListOf()) { it.isNotEmpty() }
                if (lines.size >= 5000) lines.subList(0, lines.size - 1999).clear()
                lines.add(entry)
                storage.writeAtomic(path, lines.joinToString("\n", postfix = "\n"))
                lineCount = lines.size
            } else {
                storage.append(path, "$entry\n")
                lineCount = count + 1
            }
            lastModified = storage.modifiedAt(path)
        } catch (_: Exception) {
        }
    }
}
