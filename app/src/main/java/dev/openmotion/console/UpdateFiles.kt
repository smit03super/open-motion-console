package dev.openmotion.console

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Downloads builds into [folder], keeping only the newest. A file gets its final name once it is whole and checked. */
class UpdateFiles(private val folder: File, private val open: (String) -> InputStream) {

    fun clear() {
        folder.deleteRecursively()
    }

    /** The build's file, from an earlier download if there is one. [progress] gets 0..100. */
    fun get(release: Release, progress: (Int) -> Unit): File {
        val file = File(folder, "OpenMotion-${release.build}.apk")
        if (file.exists() && matches(file, release)) return file
        clear()
        if (!folder.mkdirs()) throw IOException("no room for the update")
        val part = File(folder, "download.part")
        open(release.url).use { input -> part.outputStream().use { copy(input, it, release.size, progress) } }
        if (!matches(part, release)) {
            part.delete()
            throw IOException("incomplete or damaged")
        }
        if (!part.renameTo(file)) throw IOException("could not store the update")
        return file
    }

    private fun copy(input: InputStream, output: OutputStream, size: Long, progress: (Int) -> Unit) {
        val buffer = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            total += n
            if (total > size) throw IOException("larger than announced")
            output.write(buffer, 0, n)
            progress((total * 100 / size).toInt())
        }
    }

    private fun matches(file: File, release: Release): Boolean {
        if (file.length() != release.size) return false
        val wanted = release.sha256 ?: return true
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.equals(wanted, ignoreCase = true)
    }

    private companion object {
        const val BUFFER = 64 * 1024
    }
}
