package com.tgvault.app.core.update

import com.tgvault.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cập nhật trong app (sideload): kiểm tra GitHub Releases mới nhất của repo,
 * so sánh tag `vX.Y.Z` với [BuildConfig.VERSION_NAME], tải APK về cache rồi
 * mở trình cài đặt hệ thống (REQUEST_INSTALL_PACKAGES).
 */
@Singleton
class UpdateChecker
    @Inject
    constructor(
        private val json: Json,
    ) {
        private val client =
            OkHttpClient
                .Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .build()

        /** Test override (MockWebServer) — production dùng [DEFAULT_RELEASES_URL]. */
        @Volatile
        internal var releasesUrl: String = DEFAULT_RELEASES_URL

        data class UpdateInfo(
            val versionName: String,
            val apkUrl: String,
            val changelog: String,
            val sizeBytes: Long,
        )

        /**
         * Kết quả kiểm tra chi tiết — phân biệt "đã là bản mới nhất" với "lỗi mạng"
         * (nút kiểm tra thủ công trong Cài đặt cần báo đúng trạng thái).
         */
        sealed interface CheckResult {
            data class Update(
                val info: UpdateInfo,
            ) : CheckResult

            data object UpToDate : CheckResult

            data object Failed : CheckResult
        }

        /** null = không có bản mới / lỗi mạng / không có asset APK. Không bao giờ ném. */
        suspend fun check(): UpdateInfo? = (checkDetailed() as? CheckResult.Update)?.info

        /** Như [check] nhưng trả đủ 3 trạng thái. Không bao giờ ném. */
        suspend fun checkDetailed(): CheckResult =
            withContext(Dispatchers.IO) {
                runCatching { fetchLatest() }
                    .fold(
                        onSuccess = { info ->
                            if (info != null) CheckResult.Update(info) else CheckResult.UpToDate
                        },
                        onFailure = {
                            Timber.w(it, "kiểm tra cập nhật thất bại")
                            CheckResult.Failed
                        },
                    )
            }

        private fun fetchLatest(): UpdateInfo? {
            val request =
                Request
                    .Builder()
                    .url(releasesUrl)
                    .header("Accept", "application/vnd.github+json")
                    .build()
            return client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) throw java.io.IOException("releases API HTTP ${resp.code}")
                val body = resp.body?.string() ?: throw java.io.IOException("releases API body rỗng")
                parseRelease(body)
            }
        }

        private fun parseRelease(body: String): UpdateInfo? {
            val obj = json.parseToJsonElement(body).jsonObject
            val version =
                obj["tag_name"]?.jsonPrimitive?.content
                    ?.removePrefix("v")
                    ?.removePrefix("V")
                    .orEmpty()
            val apk =
                obj["assets"]
                    ?.jsonArray
                    ?.map { it.jsonObject }
                    ?.firstOrNull {
                        it["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true
                    }
            val url = apk?.get("browser_download_url")?.jsonPrimitive?.content.orEmpty()
            val usable = version.isNotEmpty() && url.isNotEmpty() && isNewer(version, BuildConfig.VERSION_NAME)
            return if (usable) {
                UpdateInfo(
                    versionName = version,
                    apkUrl = url,
                    changelog = obj["body"]?.jsonPrimitive?.content?.take(MAX_CHANGELOG_CHARS).orEmpty(),
                    sizeBytes = apk?.get("size")?.jsonPrimitive?.longOrNull ?: 0L,
                )
            } else {
                null
            }
        }

        /** Tải APK về [target]; trả true khi đủ byte. onProgress nhận 0..1 (hoặc -1 nếu không rõ size). */
        suspend fun downloadApk(
            info: UpdateInfo,
            target: File,
            onProgress: (Float) -> Unit,
        ): Boolean =
            withContext(Dispatchers.IO) {
                runCatching {
                    client.newCall(Request.Builder().url(info.apkUrl).build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching false
                        val body = resp.body ?: return@runCatching false
                        target.parentFile?.mkdirs()
                        body.byteStream().use { input ->
                            target.outputStream().use { out ->
                                val buf = ByteArray(DOWNLOAD_BUFFER)
                                var written = 0L
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    written += n
                                    if (info.sizeBytes > 0) {
                                        onProgress(written.toFloat() / info.sizeBytes)
                                    }
                                }
                            }
                        }
                        info.sizeBytes <= 0 || target.length() == info.sizeBytes
                    }
                }.getOrElse {
                    Timber.w(it, "tải APK cập nhật thất bại")
                    target.delete()
                    false
                }
            }

        companion object {
            const val DEFAULT_RELEASES_URL =
                "https://api.github.com/repos/Ngo-Son-Truong/Demo-repo/releases/latest"
            private const val MAX_CHANGELOG_CHARS = 1500
            private const val DOWNLOAD_BUFFER = 64 * 1024

            /** So sánh semver đơn giản "1.2.3" — true nếu [remote] mới hơn [local]. */
            fun isNewer(
                remote: String,
                local: String,
            ): Boolean {
                val r = remote.split('.').mapNotNull { it.toIntOrNull() }
                val l = local.split('.').mapNotNull { it.toIntOrNull() }
                if (r.isEmpty() || l.isEmpty()) return false
                for (i in 0 until maxOf(r.size, l.size)) {
                    val rv = r.getOrElse(i) { 0 }
                    val lv = l.getOrElse(i) { 0 }
                    if (rv != lv) return rv > lv
                }
                return false
            }
        }
    }
