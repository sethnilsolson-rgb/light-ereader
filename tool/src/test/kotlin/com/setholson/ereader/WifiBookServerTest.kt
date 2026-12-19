package com.setholson.ereader

import com.setholson.ereader.data.WifiBookServer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WifiBookServerTest {

    @Test
    fun serverStartsOnEphemeralPortAndServesOfflineStudyStudioAndBooksApi() {
        val tempDir: File = Files.createTempDirectory("ereader-studio-test").toFile()
        File(tempDir, "SampleBook.txt").writeText("Chapter 1\n\nHello Light Phone.")
        val server = WifiBookServer(
            booksDir = tempDir,
            repository = null,
            onBookChanged = {},
        )
        try {
            val result = server.start(preferredPorts = listOf(0))
            assertTrue(result.isSuccess, "Server should start: ${result.exceptionOrNull()}")
            assertTrue(server.isRunning)
            assertTrue(server.boundPort > 0)

            val htmlConn = (URL("http://127.0.0.1:${server.boundPort}/").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
            }
            assertEquals(200, htmlConn.responseCode)
            val html = htmlConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue(html.contains("E-Reader Study Studio"))
            assertTrue(html.contains("/api/library"))
            assertTrue(html.contains("/api/chapter"))
            assertTrue(html.contains("/api/notes"))
            assertTrue(html.contains("/api/backup/full"))
            assertFalse(html.contains("https://cdn"), "Studio HTML must be 100% offline with no external CDN links")

            val booksConn = (URL("http://127.0.0.1:${server.boundPort}/api/books").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 5_000
            }
            assertEquals(200, booksConn.responseCode)
            val booksJson = booksConn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue(booksJson.contains("SampleBook.txt"))
        } finally {
            server.stop()
            assertFalse(server.isRunning)
            tempDir.deleteRecursively()
        }
    }
}
