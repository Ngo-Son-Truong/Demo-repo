package com.tgvault.app.core.playback

import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.tgvault.app.data.remote.TelegramGateway
import com.tgvault.app.domain.model.Chunk
import com.tgvault.app.domain.model.Node
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * DataSource của ExoPlayer đọc TRỰC TIẾP từ các chunk trên Telegram (streaming thật):
 * - Vị trí đọc → (chunk idx, offset trong chunk) theo chunkSize đều (chunk cuối ngắn hơn).
 * - READ-THROUGH: chunk đang tải vẫn đọc được — byte nào về tới đâu phát tới đó
 *   (không chờ trọn chunk 19 MiB như trước), cache dần vào `chunk_N.part` → đủ thì đổi tên.
 * - Chunk tải qua Range request (Telegram hỗ trợ 206 — đã xác minh Q6), cache đĩa
 *   `cacheDir/stream/<nodeId>/`, LRU giữ tối đa [MAX_CACHED_CHUNKS] chunk.
 * - Prefetch chunk kế tiếp ở nền để phát mượt; tua ngược không tải lại nếu còn cache.
 *
 * Node mã hoá (M7-2): ciphertext chảy qua ống (PipedInput/Output) → Tink giải mã streaming
 * thẳng xuống file cache plaintext — không còn pha "tải xong rồi giải mã" hai bước.
 * Cache luôn là plaintext, xoá theo LRU + khi khoá app (SPEC §12).
 * Mọi lỗi được gói thành IOException để ExoPlayer đưa về trạng thái lỗi chuẩn.
 */
@UnstableApi
class NodeStreamDataSource(
    private val node: Node,
    private val chunks: List<Chunk>,
    private val gateway: TelegramGateway,
    private val nodeCacheDir: File,
    private val prefetchExecutor: Executor,
    private val cipher: com.tgvault.app.core.crypto.NodeCipher? = null,
) : DataSource {
    private var opened = false
    private var position = 0L
    private var bytesRemaining = 0L
    private var currentReader: RandomAccessFile? = null
    private var currentChunkIdx = -1

    /** Chống spam prefetch: chunk kế đã được xếp hàng trong phiên open() hiện tại. */
    @Volatile
    private var lastPrefetchIdx = -1

    /** chunk idx → tiến trình tải đang chạy (file .part, byte về dần). */
    private val partials = HashMap<Int, PartialChunk>()

    // ExoPlayer đóng DataSource khi buffer đầy rồi MỞ LẠI cùng instance khi cần thêm dữ liệu —
    // executor shutdown trong close() phải được dựng lại ở open() kế tiếp.
    private var streamExecutor = Executors.newCachedThreadPool()

    /** Trạng thái một chunk đang tải dở — reader chờ trên [lock] khi cần byte chưa về. */
    private inner class PartialChunk(
        val idx: Int,
    ) {
        val lock = Object()
        val partFile = File(nodeCacheDir, "chunk_$idx.part")

        @Volatile
        var available = 0L

        @Volatile
        var done = false

        @Volatile
        var failure: IOException? = null

        fun fail(cause: Throwable) {
            synchronized(lock) {
                if (failure == null) failure = IOException("chunk $idx tải lỗi: ${cause.message}", cause)
                done = true
                lock.notifyAll()
            }
        }

        fun addBytes(count: Int) {
            synchronized(lock) {
                available += count
                lock.notifyAll()
            }
        }

        fun finishOk() {
            synchronized(lock) {
                done = true
                lock.notifyAll()
            }
        }

        /** Còn phải chờ byte: chưa đủ, chưa xong, chưa lỗi và stream còn mở. */
        fun waitingForMore(
            need: Long,
            streamOpened: Boolean,
        ): Boolean = available < need && !done && failure == null && streamOpened
    }

    override fun open(dataSpec: DataSpec): Long {
        val total = node.sizeBytes
        position = dataSpec.position.coerceIn(0L, total)
        bytesRemaining = total - position
        if (streamExecutor.isShutdown) {
            streamExecutor = Executors.newCachedThreadPool()
        }
        lastPrefetchIdx = -1
        opened = true
        return bytesRemaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        readLength: Int,
    ): Int {
        if (readLength == 0) return 0
        if (!opened || bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        return try {
            readInternal(buffer, offset, readLength)
        } catch (e: Exception) {
            Timber.w(e, "stream read lỗi tại %d", position)
            throw IOException("đọc chunk stream thất bại tại $position: ${e.message}", e)
        }
    }

    private fun readInternal(
        buffer: ByteArray,
        offset: Int,
        readLength: Int,
    ): Int {
        val chunkSize = node.chunkSize.toLong()
        val chunkIdx = (position / chunkSize).toInt()
        val within = position % chunkSize
        val chunkLen = chunks[chunkIdx].plainSizeBytes

        // Chờ tới khi có ít nhất 1 byte mới tại vị trí cần đọc (read-through)
        val avail = waitForBytes(chunkIdx, within + 1)
        val reader = readerFor(chunkIdx)
        reader.seek(within)

        val want = minOf(readLength.toLong(), chunkLen - within, avail - within, bytesRemaining).toInt()
        if (want <= 0) return C.RESULT_END_OF_INPUT
        val got = reader.read(buffer, offset, want)
        if (got <= 0) return C.RESULT_END_OF_INPUT

        position += got
        bytesRemaining -= got

        // Prefetch SỚM chunk kế — hai nhịp:
        //  (a) chunk hiện tại đã cache đủ → mạng đang rảnh, tải trước chunk kế NGAY,
        //      không đợi tới byte cuối (trước đây chỉ prefetch ở ranh giới → chunk kế
        //      bắt đầu tải đúng lúc playback cần nó → khựng 1-2s ở mỗi ranh giới);
        //  (b) chạm byte cuối chunk hiện tại → fallback nếu (a) chưa kịp chạy.
        if (chunkIdx + 1 < chunks.size && (isComplete(chunkIdx) || within + got >= chunkLen)) {
            prefetch(chunkIdx + 1)
        }
        return got
    }

    /**
     * Số byte plaintext sẵn sàng của [chunkIdx], chặn tới khi có ≥ [need] byte
     * (hoặc tải xong/lỗi). Ném IOException khi tải lỗi hoặc thiếu byte sau khi xong.
     */
    private fun waitForBytes(
        chunkIdx: Int,
        need: Long,
    ): Long {
        val chunkLen = chunks[chunkIdx].plainSizeBytes
        if (isComplete(chunkIdx)) return chunkLen
        val holder = ensureStreaming(chunkIdx)
        synchronized(holder.lock) {
            while (holder.waitingForMore(need, opened)) {
                holder.lock.wait()
            }
            holder.failure?.let { throw it }
        }
        // done mà thiếu byte → coi như lỗi thay vì trả EOF giữa chừng
        if (holder.available < need && holder.done) {
            throw IOException("chunk $chunkIdx tải thiếu: ${holder.available}/$chunkLen")
        }
        return maxOf(holder.available, completeLength(chunkIdx))
    }

    @Synchronized
    private fun readerFor(chunkIdx: Int): RandomAccessFile {
        if (currentChunkIdx == chunkIdx && currentReader != null) return currentReader!!
        currentReader?.close()
        val file =
            if (isComplete(chunkIdx)) {
                chunkFile(chunkIdx).also { it.setLastModified(System.currentTimeMillis()) }
            } else {
                ensureStreaming(chunkIdx).partFile
            }
        currentReader =
            try {
                RandomAccessFile(file, "r")
            } catch (e: java.io.FileNotFoundException) {
                // Race: .part vừa rename thành cache hoàn chỉnh giữa lúc check và mở file
                // (prefetch dây chuyền làm rename xảy ra sớm hơn) → mở lại bản final.
                RandomAccessFile(chunkFile(chunkIdx), "r")
            }
        currentChunkIdx = chunkIdx
        return currentReader!!
    }

    /** Bắt đầu (hoặc lấy) tiến trình tải chunk — trả ngay, download chạy trên streamExecutor. */
    private fun ensureStreaming(chunkIdx: Int): PartialChunk =
        synchronized(partials) {
            partials.getOrPut(chunkIdx) {
                val holder = PartialChunk(chunkIdx)
                if (isComplete(chunkIdx)) {
                    holder.available = chunks[chunkIdx].plainSizeBytes
                    holder.finishOk()
                } else {
                    streamExecutor.execute { downloadChunk(holder) }
                }
                holder
            }
        }

    /** Tải chunk về file .part (byte về dần); xong → rename thành cache hoàn chỉnh. */
    private fun downloadChunk(holder: PartialChunk) {
        val chunkIdx = holder.idx
        val chunk = chunks[chunkIdx]
        try {
            nodeCacheDir.mkdirs()
            runBlocking {
                val fileId = chunk.tgFileId ?: throw IOException("chunk $chunkIdx chưa có fileId")
                val path = gateway.resolveFilePath(fileId)
                // Resume: .part còn sót từ lần tải trước → tải tiếp từ byte đã có
                // (chỉ plaintext; luồng mã hoá Tink bắt buộc đọc lại từ đầu).
                if (cipher != null) holder.partFile.delete()
                val resumeFrom =
                    if (cipher == null && holder.partFile.exists()) {
                        holder.partFile.length().coerceIn(0L, chunk.plainSizeBytes)
                    } else {
                        0L
                    }
                if (resumeFrom == chunk.plainSizeBytes) {
                    holder.available = resumeFrom
                } else {
                    val append = resumeFrom > 0
                    java.io.FileOutputStream(holder.partFile, append).use { rawOut ->
                        val sink = CountingOutputStream(rawOut, holder)
                        if (append) holder.available = resumeFrom
                        if (cipher == null) {
                            gateway.download(path, sink, resumeFrom until chunk.plainSizeBytes)
                            sink.flush()
                        } else {
                            downloadEncrypted(path, chunkIdx, sink)
                        }
                    }
                }
            }
            // Dù đang đóng DataSource: vẫn cố rename vào cache nếu đã đủ byte (phục vụ lần mở sau)
            finishChunk(holder)
        } catch (e: Exception) {
            // Giữ .part để lần thử sau resume qua Range; chỉ fail holder để reader hiện tại thoát
            holder.fail(e)
            if (cipher != null) holder.partFile.delete()
            synchronized(partials) { if (partials[chunkIdx] === holder) partials.remove(chunkIdx) }
        }
    }

    /** Ciphertext → ống → Tink giải mã streaming thẳng xuống sink (plaintext về dần). */
    private suspend fun downloadEncrypted(
        path: String,
        chunkIdx: Int,
        sink: OutputStream,
    ) {
        val aad = com.tgvault.app.core.crypto.CryptoScheme.chunkAad(node.id, chunkIdx, node.chunkCount)
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut, PIPE_BUFFER_BYTES)
        val decryptError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val decryptThread =
            thread(name = "tgvault-dec-$chunkIdx") {
                try {
                    cipher!!.newDecryptingStream(pipeIn, aad).use { dec -> dec.copyTo(sink) }
                    sink.flush()
                } catch (e: Throwable) {
                    decryptError.set(e)
                    // Đóng đầu vào để gateway.download thoát khỏi ghi ống ngay
                    runCatching { pipeIn.close() }
                }
            }
        var downloadError: Exception? = null
        try {
            gateway.download(path, pipeOut, null)
        } catch (e: Exception) {
            downloadError = e
        } finally {
            runCatching { pipeOut.close() }
        }
        try {
            decryptThread.join()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("giải mã chunk $chunkIdx bị gián đoạn", e)
        }
        decryptError.get()?.let { throw IOException("giải mã chunk $chunkIdx lỗi: ${it.message}", it) }
        if (downloadError != null) throw downloadError
    }

    /** Download xong: đủ byte → rename .part → cache chính thức; thiếu → lỗi. */
    private fun finishChunk(holder: PartialChunk) {
        val chunkIdx = holder.idx
        val chunk = chunks[chunkIdx]
        if (holder.available == chunk.plainSizeBytes) {
            val target = chunkFile(chunkIdx)
            if (holder.partFile.renameTo(target)) {
                target.setLastModified(System.currentTimeMillis())
                evictOldChunks()
            }
            // renameTo thất bại: giữ .part — lần sau resumeFrom == full → thử rename lại
            holder.finishOk()
            // Prefetch DÂY CHUYỀN: chunk này vừa đủ → tải tiếp chunk kế nếu nó vẫn nằm
            // sát vị trí đang phát. Pipeline luôn chạy trước playback 1-2 chunk lúc mạng
            // rảnh, nhưng không tải lan ra xa vô hạn (tua xa/đóng stream thì dừng chuỗi).
            val next = chunkIdx + 1
            if (next < chunks.size && next - currentChunkIdx in 1..PREFETCH_AHEAD_CHUNKS) {
                prefetch(next)
            }
        } else {
            // Thiếu byte (đứt mạng): giữ .part để resume; fail holder để reader/report lỗi
            holder.fail(IOException("chunk $chunkIdx tải thiếu: ${holder.available}/${chunk.plainSizeBytes}"))
        }
        synchronized(partials) { if (partials[chunkIdx] === holder) partials.remove(chunkIdx) }
    }

    private fun prefetch(nextIdx: Int) {
        if (lastPrefetchIdx == nextIdx || isComplete(nextIdx)) return
        lastPrefetchIdx = nextIdx
        prefetchExecutor.execute {
            runCatching { ensureStreaming(nextIdx) }
                .onFailure { Timber.w(it, "prefetch chunk %d lỗi", nextIdx) }
        }
    }

    private fun isComplete(idx: Int): Boolean = completeLength(idx) == chunks[idx].plainSizeBytes

    private fun completeLength(idx: Int): Long {
        val f = chunkFile(idx)
        return if (f.exists()) f.length() else -1L
    }

    /** LRU: giữ tối đa MAX_CACHED_CHUNKS chunk, xoá chunk cũ nhất theo lastModified. */
    private fun evictOldChunks() {
        val files =
            nodeCacheDir.listFiles { f ->
                f.name.startsWith("chunk_") && f.extension != "tmp" && f.extension != "part"
            } ?: return
        if (files.size <= MAX_CACHED_CHUNKS) return
        val activeName = "chunk_$currentChunkIdx"
        files.sortedBy { it.lastModified() }
            .filter { it.name != activeName }
            .take(files.size - MAX_CACHED_CHUNKS)
            .forEach { it.delete() }
    }

    private fun chunkFile(idx: Int) = File(nodeCacheDir, "chunk_$idx")

    /** Sink đếm byte: mỗi lần ghi → cập nhật [PartialChunk.available] + đánh thức reader. */
    private inner class CountingOutputStream(
        out: OutputStream,
        private val holder: PartialChunk,
    ) : OutputStream() {
        private val delegate = out

        override fun write(b: Int) {
            delegate.write(b)
            holder.addBytes(1)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            delegate.write(b, off, len)
            holder.addBytes(len)
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        // Không cần báo cáo băng thông — analytics ngoài phạm vi SPEC
    }

    override fun getUri() = "tgvault://stream/${node.id}".toUri()

    override fun close() {
        opened = false
        // KHÔNG giết download ngầm: để chúng đổ đầy file .part — lần open() sau resume
        // từ đúng byte đã tải thay vì tải lại từ 0 (đây là nguồn gốc khựng định kỳ).
        synchronized(partials) {
            partials.values.forEach { p -> synchronized(p.lock) { p.lock.notifyAll() } }
        }
        currentReader?.close()
        currentReader = null
        currentChunkIdx = -1
    }

    /** Factory cho DefaultMediaSourceFactory: một node = một stream. */
    @UnstableApi
    class Factory(
        private val node: Node,
        private val chunks: List<Chunk>,
        private val gateway: TelegramGateway,
        private val streamCacheRoot: File,
        private val cipher: com.tgvault.app.core.crypto.NodeCipher? = null,
    ) : androidx.media3.datasource.DataSource.Factory {
        // Executor dùng chung cho mọi DataSource của node này; player release → DataSource đóng.
        private val executor: Executor = Executors.newSingleThreadExecutor()

        override fun createDataSource(): DataSource =
            NodeStreamDataSource(
                node = node,
                chunks = chunks,
                gateway = gateway,
                nodeCacheDir = File(streamCacheRoot, node.id),
                prefetchExecutor = executor,
                cipher = cipher,
            )
    }

    companion object {
        /** Tối đa 4 chunk cache (đang phát + tối đa 2 chunk prefetch + dư 1). */
        const val MAX_CACHED_CHUNKS = 4

        /** Prefetch dây chuyền chỉ lan tối đa 2 chunk phía trước vị trí đang phát. */
        private const val PREFETCH_AHEAD_CHUNKS = 2
        private const val PIPE_BUFFER_BYTES = 512 * 1024
    }
}
