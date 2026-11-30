package com.tgvault.app.core.update

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** UpdateChecker: so sánh semver, parse release JSON, tải APK (MockWebServer). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateCheckerTest {
    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: MockWebServer
    private lateinit var checker: UpdateChecker

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        checker = UpdateChecker(json)
        checker.releasesUrl = server.url("/releases/latest").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `semver so sánh đúng`() {
        assertTrue(UpdateChecker.isNewer("0.2.0", "0.1.0"))
        assertTrue(UpdateChecker.isNewer("1.0.0", "0.9.9"))
        assertTrue(UpdateChecker.isNewer("1.0.1", "1.0"))
        assertFalse(UpdateChecker.isNewer("0.1.0", "0.1.0"))
        assertFalse(UpdateChecker.isNewer("0.0.9", "0.1.0"))
        assertFalse(UpdateChecker.isNewer("abc", "0.1.0"))
    }

    @Test
    fun `release mới hơn có apk trả UpdateInfo`() =
        runTest {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(releaseJson("v99.0.0", "https://example.com/app.apk")),
            )

            val info = checker.check()

            assertEquals("99.0.0", info?.versionName)
            assertEquals("https://example.com/app.apk", info?.apkUrl)
            assertEquals(123456L, info?.sizeBytes)
        }

    @Test
    fun `release cũ hơn trả null`() =
        runTest {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(releaseJson("v0.0.1", "https://example.com/app.apk")),
            )
            assertNull(checker.check())
        }

    @Test
    fun `release không có asset apk trả null`() =
        runTest {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(releaseJson("v99.0.0", "https://example.com/app.aab")),
            )
            assertNull(checker.check())
        }

    @Test
    fun `lỗi mạng trả null không ném`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(500))
            assertNull(checker.check())
        }

    @Test
    fun `checkDetailed phân biệt lỗi mạng và đã mới nhất`() =
        runTest {
            server.enqueue(MockResponse().setResponseCode(500))
            assertEquals(UpdateChecker.CheckResult.Failed, checker.checkDetailed())

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(releaseJson("v0.0.1", "https://example.com/app.apk")),
            )
            assertEquals(UpdateChecker.CheckResult.UpToDate, checker.checkDetailed())

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(releaseJson("v99.0.0", "https://example.com/app.apk")),
            )
            val r = checker.checkDetailed()
            assertTrue(r is UpdateChecker.CheckResult.Update)
            assertEquals("99.0.0", (r as UpdateChecker.CheckResult.Update).info.versionName)
        }

    @Test
    fun `downloadApk ghi đủ byte và báo tiến độ`() =
        runTest {
            val apkBytes = ByteArray(100_000) { it.toByte() }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(okio.Buffer().write(apkBytes)),
            )
            val info =
                UpdateChecker.UpdateInfo(
                    versionName = "9.9.9",
                    apkUrl = server.url("/app.apk").toString(),
                    changelog = "",
                    sizeBytes = apkBytes.size.toLong(),
                )
            val target = File.createTempFile("update", ".apk")
            val progresses = mutableListOf<Float>()

            val ok = checker.downloadApk(info, target) { progresses.add(it) }

            assertTrue(ok)
            assertEquals(apkBytes.size.toLong(), target.length())
            assertTrue(progresses.isNotEmpty())
            assertEquals(1f, progresses.last(), 0.001f)
            target.delete()
        }

    private fun releaseJson(
        tag: String,
        assetUrl: String,
    ): String =
        """
        {
          "tag_name": "$tag",
          "body": "Sửa lỗi, cải thiện hiệu năng",
          "assets": [
            {
              "name": "${assetUrl.substringAfterLast('/')}",
              "size": 123456,
              "browser_download_url": "$assetUrl"
            }
          ]
        }
        """.trimIndent()
}
