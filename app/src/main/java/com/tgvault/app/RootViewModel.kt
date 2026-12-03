package com.tgvault.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tgvault.app.core.indexbackup.IndexBackupManager
import com.tgvault.app.domain.repository.ConfigRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** Quyết định màn gốc: onboarding (chưa kết nối) hay app chính (SPEC §15.3 màn 1). */
@HiltViewModel
class RootViewModel
    @Inject
    constructor(
        private val configRepository: ConfigRepository,
        private val indexBackupManager: IndexBackupManager,
        private val updateChecker: com.tgvault.app.core.update.UpdateChecker,
        @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    ) : ViewModel() {
        /** null = đang đọc cấu hình (giữ splash). */
        val onboardingDone: StateFlow<Boolean?> =
            configRepository.config
                .map { it.onboardingDone }
                .stateIn(viewModelScope, SharingStarted.Eagerly, null)

        /** FR-SEC-4: bật khoá app → FLAG_SECURE (chặn screenshot/recents). */
        val appLockEnabled: StateFlow<Boolean> =
            configRepository.config
                .map { it.appLockEnabled }
                .stateIn(viewModelScope, SharingStarted.Eagerly, false)

        /** M8-3 (FR-IDX-4): revision trên cloud MỚI HƠN máy → hỏi người dùng khi mở app. */
        private val _cloudNewerRevision = MutableStateFlow<Long?>(null)
        val cloudNewerRevision: StateFlow<Long?> = _cloudNewerRevision.asStateFlow()

        // ---------------- Cập nhật trong app (GitHub Releases) ----------------

        private val _updateInfo = MutableStateFlow<com.tgvault.app.core.update.UpdateChecker.UpdateInfo?>(null)
        val updateInfo: StateFlow<com.tgvault.app.core.update.UpdateChecker.UpdateInfo?> = _updateInfo.asStateFlow()

        // null = không tải; 0..1 = đang tải; file APK sẵn sàng → updateApkReady
        private val _updateProgress = MutableStateFlow<Float?>(null)
        val updateProgress: StateFlow<Float?> = _updateProgress.asStateFlow()

        private val _updateApkReady = MutableStateFlow<java.io.File?>(null)
        val updateApkReady: StateFlow<java.io.File?> = _updateApkReady.asStateFlow()

        /** Đang kiểm tra cập nhật — nút thủ công trong Cài đặt hiện spinner. */
        private val _checkingUpdate = MutableStateFlow(false)
        val checkingUpdate: StateFlow<Boolean> = _checkingUpdate.asStateFlow()

        /** Kết quả của lần kiểm tra THỦ CÔNG không thấy bản mới (UI báo rồi consume). */
        enum class UpdateCheckResult { UP_TO_DATE, FAILED }

        private val _updateCheckResult = MutableStateFlow<UpdateCheckResult?>(null)
        val updateCheckResult: StateFlow<UpdateCheckResult?> = _updateCheckResult.asStateFlow()

        fun consumeUpdateCheckResult() {
            _updateCheckResult.value = null
        }

        private data class UpdateCheckRequest(
            val manual: Boolean,
            val betaChannel: Boolean?,
        )

        /** A manual channel choice must not disappear behind an automatic startup check. */
        private var pendingManualUpdateCheck: UpdateCheckRequest? = null

        /**
         * Kiểm tra cập nhật. manual=true (nút trong Cài đặt): không có bản mới cũng báo
         * kết quả để người dùng biết; có bản mới → [updateInfo] → dialog hiện (MainActivity).
         */
        fun checkForUpdate(
            manual: Boolean = false,
            betaChannel: Boolean? = null,
        ) {
            val request = UpdateCheckRequest(manual, betaChannel)
            if (_checkingUpdate.value) {
                if (manual) pendingManualUpdateCheck = request
                return
            }
            viewModelScope.launch {
                _checkingUpdate.value = true
                try {
                    var nextRequest: UpdateCheckRequest? = request
                    while (true) {
                        val currentRequest = nextRequest ?: break
                        nextRequest = null
                        if (currentRequest.manual) _updateCheckResult.value = null
                        runUpdateCheck(currentRequest)
                        nextRequest = pendingManualUpdateCheck
                        pendingManualUpdateCheck = null
                    }
                } finally {
                    _checkingUpdate.value = false
                }
            }
        }

        private suspend fun runUpdateCheck(request: UpdateCheckRequest) {
            val beta =
                request.betaChannel
                    ?: runCatching { configRepository.current().updateBetaChannel }
                        .getOrElse {
                            Timber.w(it, "không đọc được kênh cập nhật")
                            if (request.manual) _updateCheckResult.value = UpdateCheckResult.FAILED
                            return
                        }
            val channel =
                if (beta) {
                    com.tgvault.app.core.update.UpdateChecker.Channel.BETA
                } else {
                    com.tgvault.app.core.update.UpdateChecker.Channel.STABLE
                }
            when (val result = updateChecker.checkDetailed(channel)) {
                is com.tgvault.app.core.update.UpdateChecker.CheckResult.Update -> {
                    Timber.i("có bản mới: %s", result.info.versionName)
                    _updateInfo.value = result.info
                }
                com.tgvault.app.core.update.UpdateChecker.CheckResult.UpToDate -> {
                    if (request.manual) _updateCheckResult.value = UpdateCheckResult.UP_TO_DATE
                }
                com.tgvault.app.core.update.UpdateChecker.CheckResult.Failed -> {
                    if (request.manual) _updateCheckResult.value = UpdateCheckResult.FAILED
                }
            }
        }

        fun dismissUpdate() {
            _updateInfo.value = null
        }

        fun startUpdate() {
            val info = _updateInfo.value ?: return
            if (_updateProgress.value != null) return
            viewModelScope.launch {
                _updateProgress.value = 0f
                val target = java.io.File(context.cacheDir, "updates/tgvault-${info.versionName}.apk")
                val ok = updateChecker.downloadApk(info, target) { _updateProgress.value = it }
                _updateProgress.value = null
                if (ok) {
                    _updateApkReady.value = target
                } else {
                    _updateInfo.value = null
                }
            }
        }

        fun consumeUpdateApk() {
            _updateApkReady.value = null
            _updateInfo.value = null
        }

        init {
            viewModelScope.launch {
                // Chờ onboarding xong + gateway sẵn sàng rồi mới hỏi Telegram
                configRepository.config.collect { cfg ->
                    if (cfg.onboardingDone && cfg.chatId != null) {
                        delay(2_000)
                        runCatching {
                            val cloud = indexBackupManager.cloudRevision()
                            if (cloud != null && cloud > cfg.localRevision) {
                                Timber.i("phát hiện bản sao lưu cloud mới hơn: r$cloud > r${cfg.localRevision}")
                                _cloudNewerRevision.value = cloud
                            }
                        }.onFailure { Timber.w(it, "kiểm tra cloud revision thất bại") }
                        // Cập nhật trong app: kiểm tra GitHub Releases một lần khi mở
                        checkForUpdate()
                        return@collect // kiểm tra MỘT lần sau khi sẵn sàng
                    }
                }
            }
        }

        fun dismissCloudNewer() {
            _cloudNewerRevision.value = null
        }

        /** Khôi phục bản cloud (M8-3) — trả kết quả để UI xử lý (có thể cần passphrase). */
        suspend fun restoreCloud(passphrase: CharArray?): IndexBackupManager.RestoreResult {
            val r = indexBackupManager.restoreFromPinned(passphrase)
            if (r is IndexBackupManager.RestoreResult.Success) _cloudNewerRevision.value = null
            return r
        }
    }
