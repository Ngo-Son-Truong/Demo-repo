package com.tgvault.app.feature.preview

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.tgvault.app.core.crypto.CryptoManager
import com.tgvault.app.core.tdlib.TdFileState
import com.tgvault.app.core.tdlib.TdSession
import com.tgvault.app.core.tdlib.TdlFileClient
import com.tgvault.app.data.local.dao.ChunkDao
import com.tgvault.app.data.local.entity.ChunkEntity
import com.tgvault.app.data.remote.GatewayHolder
import com.tgvault.app.data.remote.TelegramGateway
import com.tgvault.app.domain.model.Node
import com.tgvault.app.domain.model.NodeStatus
import com.tgvault.app.domain.model.NodeType
import com.tgvault.app.domain.repository.NodeRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `unencrypted image preview loads without a node cipher`() =
        runBlocking {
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
                    tdSession = mockk(relaxed = true),
                    tdFileClient = mockk<com.tgvault.app.core.tdlib.TdlFileClient>(relaxed = true),
                    galleryQueue = MediaGalleryQueue(),
                    context = context,
                )

            val state = withTimeout(5_000) { viewModel.uiState.first { !it.loading } }

            assertTrue(state.content is PreviewContent.Image)
        }

    @Test
    fun `MTProto completion event emitted immediately is not missed`() =
        runBlocking {
            val imageBytes = createPng()
            val node =
                Node(
                    id = "image-mtproto",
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
            val localFile = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "mtproto.png")
            localFile.writeBytes(imageBytes)
            val pending =
                TdFileState(
                    fileId = 42,
                    size = imageBytes.size.toLong(),
                    localPath = localFile.absolutePath,
                    downloadOffset = 0L,
                    downloadedPrefixSize = 0L,
                    completed = false,
                )
            val complete = pending.copy(completed = true, downloadedPrefixSize = imageBytes.size.toLong())
            val nodeRepository = mockk<NodeRepository>()
            coEvery { nodeRepository.getNode(node.id) } returns node
            val chunkDao = mockk<ChunkDao>()
            coEvery { chunkDao.forNode(node.id) } returns listOf(chunk)
            val session = mockk<TdSession>(relaxed = true)
            coEvery { session.readyClient() } returns mockk(relaxed = true)
            val tdFileClient = mockk<TdlFileClient>()
            coEvery { tdFileClient.resolveRemoteFile("file-id") } returns pending
            coEvery { tdFileClient.startDownload(42, 0L, 32) } returns pending
            every { tdFileClient.watchFile(42) } returns flowOf(complete)
            val viewModel =
                PreviewViewModel(
                    savedStateHandle = SavedStateHandle(mapOf("nodeId" to node.id)),
                    nodeRepository = nodeRepository,
                    chunkDao = chunkDao,
                    gatewayHolder = GatewayHolder(),
                    cryptoManager = mockk<CryptoManager>(relaxed = true),
                    tdSession = session,
                    tdFileClient = tdFileClient,
                    galleryQueue = MediaGalleryQueue(),
                    context = ApplicationProvider.getApplicationContext(),
                )

            val state = withTimeout(5_000) { viewModel.uiState.first { !it.loading } }

            assertTrue(state.content is PreviewContent.Image)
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
