package net.azisaba.interchatserver

import io.ktor.utils.io.*
import io.ktor.utils.io.streams.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

object WorkingDirectory {
    val root: Path = Path.of("").toAbsolutePath()
    val images: Path = resolve("images")

    fun resolve(other: String): Path = root.resolve(other)

    fun readBytes(path: String) = resolve(path).readBytes()

    fun writeBytes(path: String, bytes: ByteArray) = resolve(path).writeBytes(bytes)

    suspend fun writeStream(path: String, channel: ByteReadChannel) {
        withContext(Dispatchers.IO) {
            FileOutputStream(resolve(path).toFile()).use {
                channel.copyTo(it.asByteWriteChannel())
            }
        }
    }
}
