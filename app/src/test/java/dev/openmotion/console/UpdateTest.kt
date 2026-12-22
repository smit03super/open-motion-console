package dev.openmotion.console

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class UpdateTest {
    @get:Rule val temp = TemporaryFolder()

    private val content = ByteArray(200_000) { (it * 31).toByte() }
    private val hash = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    private val base = "https://github.com/smit03super/open-motion-console/releases/download"

    private fun feed(tag: String, url: String) =
        """{"tag_name":"$tag","assets":[{"browser_download_url":"$base/notes.txt","size":3},{"browser_download_url":"$url","size":42,"digest":"sha256:ab"}]}"""

    @Test
    fun readsTheBuildFromAReleaseAndNothingElse() {
        val url = "$base/build-31/OpenMotion-31.apk"
        assertEquals(Release(31, url, 42, "ab"), Release.parse(feed("build-31", url)))
        assertNull(Release.parse(feed("v2", url)))
        assertNull("only this project's downloads", Release.parse(feed("build-31", "https://example.com/OpenMotion-31.apk")))
        assertNull(Release.parse("""{"message":"Not Found"}"""))
    }

    @Test
    fun downloadsOnceAndDropsOlderBuilds() {
        var requests = 0
        val folder = temp.root.resolve("updates")
        val files = UpdateFiles(folder) { requests++; content.inputStream() }
        val seen = ArrayList<Int>()
        val file = files.get(Release(31, "u", content.size.toLong(), hash)) { seen += it }
        assertArrayEquals(content, file.readBytes())
        assertEquals(100, seen.last())
        files.get(Release(31, "u", content.size.toLong(), hash)) {}
        assertEquals("kept from before", 1, requests)
        val next = files.get(Release(32, "u", content.size.toLong(), null)) {}
        assertEquals(listOf(next), folder.listFiles()!!.toList())
    }

    @Test
    fun damagedDownloadsAreRefused() {
        fun get(bytes: ByteArray, size: Int = content.size) =
            UpdateFiles(temp.root.resolve("updates")) { bytes.inputStream() }.get(Release(31, "u", size.toLong(), hash)) {}
        assertThrows(IOException::class.java) { get(content.copyOf(1000)) }
        assertThrows(IOException::class.java) { get(content + 1) }
        assertThrows(IOException::class.java) { get(content.clone().also { it[5]++ }) }
        assertEquals(content.size.toLong(), get(content).length())
    }
}
