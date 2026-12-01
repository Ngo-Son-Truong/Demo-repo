package com.tgvault.app.core.playback

import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.tgvault.app.core.tdlib.TdFileClient
import com.tgvault.app.core.tdlib.TdFileState
import com.tgvault.app.domain.model.Chunk
import com.tgvault.app.domain.model.Node
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.runBlocking
import timber.log.Timber
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DataSource ExoPlayer phát video qua **TDLib (MTProto trực tiếp từ Datacenter)** —
 * thay cho Bot API khi người dùng bật trong Cài đặt (nhanh hơn hẳn vì không qua
 * server trung gian api.telegram.org).
 *
 * Mô hình:
 * - Bot API file_id → TDLib `getRemoteFile` → file nội bộ → `downloadFile(offset, limit=0)`
 *   tải dần vào cache của TDLib; ta ĐỌC XUYÊN prefix đã tải (read-through) qua file local.
 * - Byte đọc được nằm trong cửa sổ [downloadOffset, downloadOffset+prefix): mở ở giữa chunk
 *   thì đặt offset = vị trí cần (TDLib tải từ đó về cuối), tua NGƯỢC trước cửa sổ thì
 *   gọi lại downloadFile với offset mới (TDLib chuyển cửa sổ, giữ nguyên phần đã tải).
 * - Prefetch: chunk kế khởi động khi chunk hiện tại được 50% + dây chuyền tới hết file;
 *   download của TDLib TIẾP TỤC ngầm cả khi DataSource close (cache của TDLib) — chỉ dừng
 *   khi [shutdown] bật (player bị huỷ).
 */
@UnstableApi
class TdStreamDataSource(
    private val node: Node,
    private val chunks: List<Chunk>,
    private val td: TdFileClient,
    private val prefetchExecutor: Executor,
    private val shutdown: AtomicBoolean = AtomicBoolean(false),
) : DataSource {
    private var opened = false
    private var position = 0L
    private var bytesRemaining = 0L
    private var currentReader: RandomAccessFile? = null
    private var currentChunkIdx = -1

    private val states = HashMap<Int, ChunkState>()

    @Volatile
    private var lastPrefetchIdx = -1

    private var streamExecutor = Executors.newCachedThreadPool()

    /** Trạng thái cửa sổ tải của một chunk — reader chờ trên [lock] khi cần byte chưa về. */
    private inner class ChunkState(
        val idx: Int,
    ) {
        val lock = Object()

        @Volatile
        var fileId = -1

        @Volatile
        var localPath: String? = null

        @Volatile
        var windowStart = 0L

        @Volatile
        var prefix = 0L

        @Volatile
        var completed = false

        @Volatile
        var failure: IOException? = null

        @Volatile
        var started = false

        @Volatile
        var overlapFired = false

        /** Byte xa nhất đọc được tính từ [within] (chỉ hợp lệ khi within >= windowStart). */
        fun readableEnd(
            within: Long,
            chunkLen: Long,
        ): Long =
            when {
                completed -> chunkLen
                within >= windowStart -> minOf(chunkLen, windowStart + prefix)
                else -> 0L
            }

        fun update(s: TdFileState) {
            synchronized(lock) {
                fileId = s.fileId
                if (s.localPath.isNotBlank()) localPath = s.localPath
                windowStart = s.downloadOffset
                prefix = s.downloadedPrefixSize
                completed = s.completed
                lock.notifyAll()
            }
        }

        fun fail(cause: Throwable) {
            synchronized(lock) {
                if (failure == null) failure = IOException("td chunk $idx tải lỗi: ${cause.message}", cause)
                lock.notifyAll()
            }
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        val total = node.sizeBytes
        position = dataSpec.position.coerceIn(0L, total)
        bytesRemaining = total - position
        if (streamExecutor.isShutdown) streamExecutor = Executors.newCachedThreadPool()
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
            Timber.w(e, "td stream read lỗi tại %d", position)
            throw IOException("đọc td stream thất bại tại $position: ${e.message}", e)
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

        val st = ensureChunk(chunkIdx, within, PRIORITY_FOREGROUND)
        // Tua ngược trước cửa sổ tải hiện tại → chuyển cửa sổ TDLib về vị trí cần
        if (!st.completed && st.fileId >= 0 && within < st.windowStart) {
            runBlocking { td.startDownload(st.fileId, within, PRIORITY_FOREGROUND) }?.let(st::update)
        }

        val end = waitReadable(st, within, chunkLen)
        val path = st.localPath ?: throw IOException("chunk $chunkIdx chưa có file local trong TDLib")
        val reader = readerFor(chunkIdx, path)
        reader.seek(within)

        val want = minOf(readLength.toLong(), chunkLen - within, end - within, bytesRemaining).toInt()
        if (want <= 0) return C.RESULT_END_OF_INPUT
        val got = reader.read(buffer, offset, want)
        if (got <= 0) return C.RESULT_END_OF_INPUT

        position += got
        bytesRemaining -= got
        return got
    }

    /** Chờ tới khi [within] có ít nhất 1 byte đọc được (hoặc xong/lỗi/đóng). */
    private fun waitReadable(
        st: ChunkState,
        within: Long,
        chunkLen: Long,
    ): Long {
        synchronized(st.lock) {
            while (opened &&
                st.failure == null &&
                st.readableEnd(within, chunkLen) <= within
            ) {
                st.lock.wait()
            }
            st.failure?.let { throw it }
        }
        val end = st.readableEnd(within, chunkLen)
        if (end <= within) throw IOException("stream đóng trong lúc chờ byte của chunk ${st.idx}")
        return end
    }

    @Synchronized
    private fun readerFor(
        chunkIdx: Int,
        path: String,
    ): RandomAccessFile {
        if (currentChunkIdx == chunkIdx && currentReader != null) return currentReader!!
        currentReader?.close()
        currentReader = RandomAccessFile(java.io.File(path), "r")
        currentChunkIdx = chunkIdx
        return currentReader!!
    }

    /** Đảm bảo chunk đang được TDLib tải (resolve remote id + startDownload + theo dõi). */
    private fun ensureChunk(
        idx: Int,
        fromOffset: Long,
        priority: Int,
    ): ChunkState {
        val st = synchronized(states) { states.getOrPut(idx) { ChunkState(idx) } }
        if (st.started) return st
        st.started = true
        streamExecutor.execute { runChunk(st, fromOffset, priority) }
        return st
    }

    /** Nhiệm vụ nền: resolve → startDownload → collect updateFile tới khi xong/đóng. */
    private fun runChunk(
        st: ChunkState,
        fromOffset: Long,
        priority: Int,
    ) {
        runBlocking {
            try {
                val chunk = chunks[st.idx]
                val remoteId = chunk.tgFileId ?: throw IOException("chunk ${st.idx} chưa có fileId")
                val resolved =
                    td.resolveRemoteFile(remoteId)
                        ?: throw IOException("TDLib không resolve được file của chunk ${st.idx}")
                st.update(resolved)
                td.startDownload(resolved.fileId, fromOffset, priority)?.let(st::update)
                td.watchFile(resolved.fileId)
                    .takeWhile { s ->
                        st.update(s)
                        maybeOverlapPrefetch(st, s)
                        !s.completed && !shutdown.get()
                    }
                    .collect()
                if (shutdown.get()) {
                    td.cancelDownload(resolved.fileId)
                } else {
                    onChunkComplete(st.idx)
                }
            } catch (e: Exception) {
                st.fail(e)
            }
        }
    }

    /** Chunk được 50% → khởi động chunk kế ngay (hai chunk hút băng thông chồng nhau). */
    private fun maybeOverlapPrefetch(
        st: ChunkState,
        s: TdFileState,
    ) {
        if (st.overlapFired) return
        val chunkLen = chunks[st.idx].plainSizeBytes
        val covered = if (s.completed) chunkLen else s.downloadOffset + s.downloadedPrefixSize
        if (covered * 2 >= chunkLen) {
            st.overlapFired = true
            prefetch(st.idx + 1)
        }
    }

    /** Dây chuyền tới hết file — giống chiến lược tải-trọn-video của NodeStreamDataSource. */
    private fun onChunkComplete(idx: Int) {
        val next = idx + 1
        if (next < chunks.size && !shutdown.get()) prefetch(next)
    }

    private fun prefetch(nextIdx: Int) {
        if (nextIdx >= chunks.size || lastPrefetchIdx == nextIdx || shutdown.get()) return
        lastPrefetchIdx = nextIdx
        prefetchExecutor.execute {
            runCatching { ensureChunk(nextIdx, 0L, PRIORITY_BACKGROUND) }
                .onFailure { Timber.w(it, "td prefetch chunk %d lỗi", nextIdx) }
        }
    }

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        // Không cần báo cáo băng thông
    }

    override fun getUri() = "tgvault://tdstream/${node.id}".toUri()

    override fun close() {
        opened = false
        // KHÔNG cancel download TDLib: cứ để TDLib đổ đầy cache của nó — lần mở sau
        // (chu kỳ load task của ExoPlayer) đọc tiếp ngay. Chỉ shutdown mới cancel.
        synchronized(states) {
            states.values.forEach { st -> synchronized(st.lock) { st.lock.notifyAll() } }
        }
        currentReader?.close()
        currentReader = null
        currentChunkIdx = -1
    }

    /** Factory cho DefaultMediaSourceFactory: một node = một stream TDLib. */
    @UnstableApi
    class Factory(
        private val node: Node,
        private val chunks: List<Chunk>,
        private val td: TdFileClient,
    ) : ShutdownableDataSourceFactory {
        private val executor: Executor = Executors.newSingleThreadExecutor()
        private val shutdown = AtomicBoolean(false)

        override fun shutdown() {
            shutdown.set(true)
        }

        override fun createDataSource(): DataSource =
            TdStreamDataSource(
                node = node,
                chunks = chunks,
                td = td,
                prefetchExecutor = executor,
                shutdown = shutdown,
            )
    }

    companion object {
        /** Chunk đang phát — ưu tiên tối đa. */
        private const val PRIORITY_FOREGROUND = 32

        /** Chunk prefetch ngầm — thấp hơn foreground nhưng vẫn cao. */
        private const val PRIORITY_BACKGROUND = 16
    }
}
