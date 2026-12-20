package com.music.bitchord.data

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AccountAvatarCacheTest {

    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("avatar-cache-test").toFile()
        AccountAvatarCache.initForTesting(tempDir)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun `downloads once and serves cached file without hitting network again`() = runTest {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        server.enqueue(MockResponse().setBody(okio.Buffer().write(bytes)))
        val url = server.url("/avatar.png").toString()

        assertNull(AccountAvatarCache.cachedUri("acc-1", "prof-1"))

        val first = AccountAvatarCache.ensureCached("acc-1", "prof-1", url)
        assertNotNull(first)
        assertTrue(first!!.startsWith("file:"))
        assertEquals(1, server.requestCount)
        assertEquals(first, AccountAvatarCache.cachedUri("acc-1", "prof-1"))

        val second = AccountAvatarCache.ensureCached("acc-1", "prof-1", url)
        assertEquals(first, second)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `refetches when remote url changes and clears per account`() = runTest {
        val url1 = server.url("/v1.png").toString()
        val url2 = server.url("/v2.png").toString()
        server.enqueue(MockResponse().setBody("first"))
        server.enqueue(MockResponse().setBody("second"))
        server.enqueue(MockResponse().setBody("third"))

        AccountAvatarCache.ensureCached("acc-1", "prof-1", url1)
        AccountAvatarCache.ensureCached("acc-2", "prof-1", url1)
        assertEquals(2, server.requestCount)

        AccountAvatarCache.ensureCached("acc-1", "prof-1", url2)
        assertEquals(3, server.requestCount)
        assertEquals(url2, AccountAvatarCache.cachedRemoteUrl("acc-1", "prof-1"))

        AccountAvatarCache.clearAccount("acc-1")
        assertNull(AccountAvatarCache.cachedUri("acc-1", "prof-1"))
        assertNotNull(AccountAvatarCache.cachedUri("acc-2", "prof-1"))
    }
}
