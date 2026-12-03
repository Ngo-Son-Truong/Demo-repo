package com.tgvault.app.feature.preview

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.tgvault.app.core.crypto.CryptoManager
import com.tgvault.app.data.local.dao.ChunkDao
import com.tgvault.app.data.local.entity.ChunkEntity
import com.tgvault.app.data.remote.GatewayHolder
import com.tgvault.app.data.remote.TelegramGateway
import com.tgvault.app.domain.model.Node
import com.tgvault.app.domain.model.NodeStatus
import com.tgvault.app.domain.model.NodeType
import com.tgvault.app.domain.repository.NodeRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewViewModelTest {
    private lateinit var mainDispatcher: TestDispatcher

    @Before
    fun setUp() {
        mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `unencrypted image preview loads without a node cipher`() =
        runTest(mainDispatcher) {
            val imageBytes = createPng()
            val node =
                Node(
                    id = "image-1",
                    parentId = null,
                    type = NodeType.FILE,
                    name = "photo.png",
                    nameNormalized = "photo.png",
                    mimeType = "image/png",
                    sizeBytes = imageBytes.size.toLong(),
                    sha256 = null,
                    chunkCount = 1,
                    chunkSize = imageBytes.size,
                    encrypted = false,
                    status = NodeStatus.READY,
                    createdAt = 0L,
                    modifiedAt = 0L,
                    trashedAt = null,
                    trashRootId = null,
                )
            val chunk =
                ChunkEntity(
                    nodeId = node.id,
                    idx = 0,
                    plainSizeBytes = imageBytes.size.toLong(),
                    storedSizeBytes = imageBytes.size.toLong(),
                    tgChatId = 1L,
                    tgMessageId = 2L,
                    tgFileId = "file-id",
                    tgFileUniqueId = "unique-id",
                    sha256 = null,
                )
            val nodeRepository = mockk<NodeRepository>()
            coEvery { nodeRepository.getNode(node.id) } returns node
            val chunkDao = mockk<ChunkDao>()
            coEvery { chunkDao.forNode(node.id) } returns listOf(chunk)
            val gateway = mockk<TelegramGateway>()
            coEvery { gateway.resolveFilePath("file-id") } returns "remote/path"
            coEvery { gateway.download(any(), any<OutputStream>(), any(), any()) } coAnswers {
                secondArg<OutputStream>().write(imageBytes)
            }
            val gatewayHolder = GatewayHolder().apply { set(gateway) }
            val context = ApplicationProvider.getApplicationContext<Context>()
            val viewModel =
                PreviewViewModel(
                    savedStateHandle = SavedStateHandle(mapOf("nodeId" to node.id)),
                    nodeRepository = nodeRepository,
                    chunkDao = chunkDao,
                    gatewayHolder = gatewayHolder,
                    cryptoManager = mockk<CryptoManager>(relaxed = true),
                    context = context,
                )

            advanceUntilIdle()

            assertFalse(viewModel.uiState.value.loading)
            assertTrue(viewModel.uiState.value.content is PreviewContent.Image)
        }

    private fun createPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
}
