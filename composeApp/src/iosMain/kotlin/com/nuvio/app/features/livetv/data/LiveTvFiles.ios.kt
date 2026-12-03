@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.nuvio.app.features.livetv.data

// Nuvio iOS Live TV storage: playlists, guides and small state in Application Support.
import com.nuvio.app.core.concurrent.appIoDispatcher
import com.nuvio.app.features.livetv.model.PlaylistSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUserDomainMask
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIDevice
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import platform.zlib.gzclose
import platform.zlib.gzopen
import platform.zlib.gzread

internal actual object LiveTvFiles {
    private val http: HttpClient by lazy {
        HttpClient(Darwin) {
            followRedirects = true
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 20_000
                requestTimeoutMillis = 30 * 60_000
                socketTimeoutMillis = 4 * 60_000
            }
        }
    }

    private val root: String by lazy {
        val base = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: NSTemporaryDirectory()
        "$base/livetv".also { NSFileManager.defaultManager.createDirectoryAtPath(it, true, null, null) }
    }

    private fun dirPath(dir: String): String {
        val path = "$root/$dir"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        return path
    }

    private fun filePath(dir: String, name: String): String = dirPath(dir) + "/" + name

    private fun sizeOf(path: String): Long {
        val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return 0L
        return (attributes["NSFileSize"] as? Number)?.toLong() ?: 0L
    }

    private fun modifiedAt(path: String): Long {
        val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return 0L
        val date = attributes["NSFileModificationDate"] as? NSDate ?: return 0L
        return (date.timeIntervalSince1970 * 1000.0).toLong()
    }

    private fun touch(path: String) {
        NSFileManager.defaultManager.setAttributes(
            mapOf<Any?, Any?>("NSFileModificationDate" to NSDate()),
            path,
            null,
        )
    }

    private fun readBytes(path: String): ByteArray? {
        val file = fopen(path, "rb") ?: return null
        try {
            val chunks = ArrayList<ByteArray>()
            var total = 0
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = buffer.usePinned { fread(it.addressOf(0), 1.convert(), buffer.size.convert(), file) }.toInt()
                if (count <= 0) break
                chunks += buffer.copyOf(count)
                total += count
            }
            val out = ByteArray(total)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(out, offset)
                offset += chunk.size
            }
            return out
        } finally {
            fclose(file)
        }
    }

    private fun readText(path: String): String? = readBytes(path)?.decodeToString()

    private fun writeBytes(path: String, bytes: ByteArray): Boolean {
        val file = fopen(path, "wb") ?: return false
        return try {
            val written = bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), file) }.toLong()
            written == bytes.size.toLong()
        } finally {
            fclose(file)
        }
    }

    private fun writeTextFile(path: String, text: String): Boolean = writeBytes(path, text.encodeToByteArray())

    private fun firstBytes(path: String, max: Int): ByteArray? {
        val file = fopen(path, "rb") ?: return null
        try {
            val buffer = ByteArray(max)
            val count = buffer.usePinned { fread(it.addressOf(0), 1.convert(), buffer.size.convert(), file) }.toInt()
            return if (count <= 0) ByteArray(0) else buffer.copyOf(count)
        } finally {
            fclose(file)
        }
    }

    private fun isGzip(path: String): Boolean {
        val head = firstBytes(path, 2) ?: return false
        return head.size == 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()
    }

    private fun gunzip(source: String, destination: String): Boolean {
        val input = gzopen(source, "rb") ?: return false
        val output = fopen(destination, "wb")
        if (output == null) {
            gzclose(input)
            return false
        }
        val buffer = ByteArray(64 * 1024)
        return try {
            while (true) {
                val count = buffer.usePinned { gzread(input, it.addressOf(0), buffer.size.convert()) }
                if (count <= 0) break
                buffer.usePinned { fwrite(it.addressOf(0), 1.convert(), count.convert(), output) }
            }
            true
        } finally {
            fclose(output)
            gzclose(input)
        }
    }

    private fun sameContent(a: String, b: String): Boolean {
        if (sizeOf(a) != sizeOf(b)) return false
        val fileA = fopen(a, "rb") ?: return false
        val fileB = fopen(b, "rb") ?: run { fclose(fileA); return false }
        try {
            val bufferA = ByteArray(64 * 1024)
            val bufferB = ByteArray(64 * 1024)
            while (true) {
                val countA = bufferA.usePinned { fread(it.addressOf(0), 1.convert(), bufferA.size.convert(), fileA) }.toInt()
                val countB = bufferB.usePinned { fread(it.addressOf(0), 1.convert(), bufferB.size.convert(), fileB) }.toInt()
                if (countA != countB) return false
                if (countA <= 0) return true
                if (!bufferA.copyOf(countA).contentEquals(bufferB.copyOf(countB))) return false
            }
        } finally {
            fclose(fileA)
            fclose(fileB)
        }
    }

    private fun move(from: String, to: String): Boolean {
        remove(to)
        if (rename(from, to) == 0) return true
        val bytes = readBytes(from) ?: return false
        return writeBytes(to, bytes).also { if (it) remove(from) }
    }

    private fun ensureMoved(from: String, to: String) {
        if (!move(from, to)) error("Couldn't save the downloaded file")
    }

    private fun notAPlaylist(head: ByteArray): String? {
        if (head.isEmpty()) return null
        val text = head.decodeToString()
        if (text.contains("#EXTM3U", ignoreCase = true) || text.contains("#EXTINF", ignoreCase = true)) return null
        val binary = head.take(1024).any { byte ->
            val value = byte.toInt() and 0xff
            value == 0 || value < 0x09
        }
        if (binary) return "a video or other file"
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("<")) return "a web page"
        return null
    }

    private fun validUtf8Prefix(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return 0
        var index = bytes.size - 1
        var continuation = 0
        while (index >= 0 && continuation < 3 && (bytes[index].toInt() and 0xC0) == 0x80) {
            index--
            continuation++
        }
        if (index < 0) return bytes.size
        val lead = bytes[index].toInt() and 0xFF
        val needed = when {
            lead < 0x80 -> 1
            lead in 0xC0..0xDF -> 2
            lead in 0xE0..0xEF -> 3
            lead in 0xF0..0xF7 -> 4
            else -> 1
        }
        return if (index + needed <= bytes.size) bytes.size else index
    }

    private fun describe(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("timeout", ignoreCase = true) -> "The provider took too long to answer (timeout). It may be busy; try again later."
            message.contains("unresolved", ignoreCase = true) || message.contains("host", ignoreCase = true) ->
                "Couldn't find the provider's server. Check the address, your internet, or try again later."
            message.contains("connect", ignoreCase = true) -> "Couldn't connect to the provider's server."
            message.isNotBlank() -> message
            else -> error::class.simpleName ?: "Download failed"
        }
    }

    actual fun exists(dir: String, name: String): Boolean =
        NSFileManager.defaultManager.fileExistsAtPath(filePath(dir, name))

    actual fun lastModified(dir: String, name: String): Long =
        filePath(dir, name).let { if (exists(dir, name)) modifiedAt(it) else 0L }

    actual fun size(dir: String, name: String): Long =
        filePath(dir, name).let { if (exists(dir, name)) sizeOf(it) else 0L }

    actual fun delete(dir: String, name: String) {
        NSFileManager.defaultManager.removeItemAtPath(filePath(dir, name), null)
    }

    actual fun list(dir: String): List<String> {
        val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(dirPath(dir), null) ?: return emptyList()
        return names.mapNotNull { it as? String }.filter { name ->
            val path = filePath(dir, name)
            val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, null) ?: return@filter false
            (attributes["NSFileType"] as? String) == "NSFileTypeRegular"
        }
    }

    actual fun replace(dir: String, from: String, to: String): Boolean =
        move(filePath(dir, from), filePath(dir, to))

    actual suspend fun download(
        url: String,
        dir: String,
        name: String,
        userAgent: String,
        checkPlaylist: Boolean,
        onProgress: ((bytes: Long) -> Unit)?,
    ): Boolean = withContext(appIoDispatcher) {
        val target = filePath(dir, name)
        val raw = filePath(dir, "$name.download")
        val decoded = filePath(dir, "$name.part")
        try {
            var total = 0L
            http.prepareGet(PlaylistSource.tidyLink(url)) {
                header(HttpHeaders.UserAgent, userAgent.ifBlank { XtreamClient.DEFAULT_UA })
                header(HttpHeaders.Accept, "*/*")
                timeout {
                    requestTimeoutMillis = (if (dir == LiveTvDirs.EPG) 30 else 5) * 60_000L
                    socketTimeoutMillis = (if (dir == LiveTvDirs.EPG) 4 else 90) * 1_000L
                    connectTimeoutMillis = 20_000L
                }
            }.execute { response ->
                val status = response.status.value
                if (checkPlaylist && (status == 403 || status == 406)) {
                    throw NotAPlaylistException("an error (${XtreamClient.httpError(status)})")
                }
                if (status !in 200..299) throw HttpStatusException(status, XtreamClient.httpError(status))
                val channel = response.bodyAsChannel()
                val out = fopen(raw, "wb") ?: error("Couldn't write the downloaded file")
                try {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = channel.readAvailable(buffer, 0, buffer.size)
                        if (count < 0) break
                        if (count == 0) continue
                        buffer.usePinned { fwrite(it.addressOf(0), 1.convert(), count.convert(), out) }
                        total += count
                        onProgress?.invoke(total)
                    }
                } finally {
                    fclose(out)
                }
            }
            if (total == 0L) error("Empty response")
            if (isGzip(raw)) {
                if (!gunzip(raw, decoded)) error("Couldn't read the compressed file")
            } else {
                ensureMoved(raw, decoded)
            }
            if (checkPlaylist) {
                notAPlaylist(firstBytes(decoded, 16 * 1024) ?: ByteArray(0))?.let { throw NotAPlaylistException(it) }
            }
            val changed = !NSFileManager.defaultManager.fileExistsAtPath(target) || !sameContent(target, decoded)
            ensureMoved(decoded, target)
            touch(target)
            changed
        } catch (error: CancellationException) {
            throw error
        } catch (error: NotAPlaylistException) {
            throw error
        } catch (error: HttpStatusException) {
            throw error
        } catch (error: Throwable) {
            throw IllegalStateException(describe(error), error)
        } finally {
            remove(raw)
            remove(decoded)
        }
    }

    actual fun writeText(dir: String, name: String, text: String): Boolean {
        val target = filePath(dir, name)
        val temp = filePath(dir, "$name.tmp")
        if (!writeTextFile(temp, text)) error("Couldn't write the file")
        val changed = !NSFileManager.defaultManager.fileExistsAtPath(target) || !sameContent(target, temp)
        ensureMoved(temp, target)
        touch(target)
        return changed
    }

    actual suspend fun writeTextStream(
        dir: String,
        name: String,
        publish: (() -> Unit) -> Unit,
        producer: suspend ((String) -> Unit) -> Unit,
    ): Boolean = withContext(appIoDispatcher) {
        val target = filePath(dir, name)
        val temp = filePath(dir, "$name.stalker.tmp")
        val out = fopen(temp, "wb") ?: error("Couldn't write the file")
        try {
            producer { chunk ->
                val bytes = chunk.encodeToByteArray()
                if (bytes.isNotEmpty()) {
                    bytes.usePinned { fwrite(it.addressOf(0), 1.convert(), bytes.size.convert(), out) }
                }
            }
        } finally {
            fclose(out)
        }
        val changed = !NSFileManager.defaultManager.fileExistsAtPath(target) || !sameContent(target, temp)
        publish {
            ensureMoved(temp, target)
            touch(target)
        }
        remove(temp)
        changed
    }

    actual fun <T> readChunks(dir: String, name: String, block: (Sequence<String>) -> T): T? {
        val path = filePath(dir, name)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return null
        val file = fopen(path, "rb") ?: return null
        try {
            val sequence = sequence<String> {
                var carry = ByteArray(0)
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = buffer.usePinned { fread(it.addressOf(0), 1.convert(), buffer.size.convert(), file) }.toInt()
                    if (count <= 0) break
                    val bytes = if (carry.isEmpty()) buffer.copyOf(count) else carry + buffer.copyOf(count)
                    val cut = validUtf8Prefix(bytes)
                    if (cut > 0) yield(bytes.decodeToString(0, cut))
                    carry = bytes.copyOfRange(cut, bytes.size)
                }
                if (carry.isNotEmpty()) yield(carry.decodeToString())
            }
            return block(sequence)
        } finally {
            fclose(file)
        }
    }

    actual fun readSmall(dir: String, name: String): String? {
        if (name == "cloud_base.json" || name == "drive_base.json") return null
        return readText(filePath(dir, name))
    }

    actual fun writeSmall(dir: String, name: String, text: String) {
        if (name == "cloud_base.json" || name == "drive_base.json") return
        writeTextFile(filePath(dir, name), text)
    }

    actual fun readSmallAtomic(dir: String, name: String, maxBytes: Int): String? {
        val path = filePath(dir, name)
        if (!NSFileManager.defaultManager.fileExistsAtPath(path) || sizeOf(path) > maxBytes) return null
        return readText(path)
    }

    actual fun writeSmallAtomic(dir: String, name: String, text: String, canCommit: () -> Boolean): Boolean {
        if (!canCommit()) return false
        val target = filePath(dir, name)
        val temp = filePath(dir, "$name.atomic.tmp")
        if (!writeTextFile(temp, text)) return false
        if (!canCommit()) {
            remove(temp)
            return false
        }
        if (!move(temp, target)) return false
        touch(target)
        return readText(target) == text
    }

    actual val deviceName: String
        get() = UIDevice.currentDevice.name.ifBlank { "iPhone" }
}
