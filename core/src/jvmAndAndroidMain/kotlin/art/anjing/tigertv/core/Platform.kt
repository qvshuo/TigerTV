package art.anjing.tigertv.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

actual fun platformHttpClient(): HttpClient = configureClient(HttpClient(OkHttp))
actual fun platformStorage(): Storage = object : Storage {
    override fun read(path: String): String? = File(path).takeIf { it.isFile }?.readText()
    override fun modifiedAt(path: String): Long? = File(path).takeIf { it.isFile }?.lastModified()
    override fun append(path: String, text: String) {
        val target = File(path).absoluteFile
        requireNotNull(target.parentFile).mkdirs()
        target.appendText(text)
    }
    override fun writeAtomic(path: String, text: String) {
        val target = File(path).absoluteFile
        val parent = requireNotNull(target.parentFile)
        parent.mkdirs()
        val temp = File.createTempFile("${target.name}.tmp", ".tmp", parent)
        try {
            temp.writeText(text)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally { temp.delete() }
    }
}
