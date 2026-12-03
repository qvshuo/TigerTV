@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package art.anjing.tigertv.core

import kotlinx.cinterop.*
import platform.posix.*

private fun ensureParentDirs(path: String) {
    val directory = path.substringBeforeLast('/', ".")
    var parent = if (directory.startsWith('/')) "/" else ""
    for (part in directory.split('/').filter { it.isNotEmpty() }) {
        parent = if (parent.endsWith('/') || parent.isEmpty()) parent + part else "$parent/$part"
        mkdir(parent, 0x1ED.convert())
    }
}

internal expect fun stat.modifiedAtNanos(): Long

actual fun platformStorage(): Storage = object : Storage {
    override fun read(path: String): String? = memScoped {
        val info = alloc<stat>()
        if (stat(path, info.ptr) != 0 || (info.st_mode.toInt() and S_IFMT) != S_IFREG) return null
        val file = fopen(path, "rb") ?: return null
        try {
            fseek(file, 0, SEEK_END)
            val size = ftell(file)
            check(size in 0..(MAX_RESPONSE_SIZE * 4).toLong()) { "File too large" }
            rewind(file)
            val bytes = ByteArray(size.toInt())
            if (bytes.isNotEmpty()) bytes.usePinned { check(fread(it.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong()) }
            bytes.decodeToString()
        } finally { fclose(file) }
    }
    override fun modifiedAt(path: String): Long? = memScoped {
        val info = alloc<stat>()
        if (stat(path, info.ptr) != 0 || (info.st_mode.toInt() and S_IFMT) != S_IFREG) return null
        info.modifiedAtNanos()
    }
    override fun append(path: String, text: String) {
        if (text.isEmpty()) return
        ensureParentDirs(path)
        val file = fopen(path, "ab") ?: error("Cannot append to $path")
        try {
            val bytes = text.encodeToByteArray()
            bytes.usePinned { pinned ->
                check(fwrite(pinned.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong()) { "Cannot append to $path" }
            }
        } finally { fclose(file) }
    }
    override fun writeAtomic(path: String, text: String) = memScoped {
        ensureParentDirs(path)
        val template = "$path.XXXXXX".cstr.getPointer(this)
        val fd = mkstemp(template)
        check(fd >= 0) { "Cannot create temporary file for $path" }
        val temp = template.toKString()
        var closed = false
        var renamed = false
        try {
            val bytes = text.encodeToByteArray()
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val count = write(fd, pinned.addressOf(offset), (bytes.size - offset).toULong())
                    if (count < 0 && posix_errno() == EINTR) continue
                    check(count > 0) { "Cannot write $path" }
                    offset += count.toInt()
                }
            }
            closed = true
            check(close(fd) == 0) { "Cannot close $path" }
            check(rename(temp, path) == 0) { "Cannot replace $path" }
            renamed = true
        } finally {
            if (!closed) close(fd)
            if (!renamed) unlink(temp)
        }
    }
}
