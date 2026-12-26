package org.cryptomator.data.documents

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import org.cryptomator.domain.repository.CloudFileReader
import org.cryptomator.util.named
import java.io.File
import java.io.IOException
import timber.log.Timber

private val LOG = Timber.named("VideoThumbnails")

/**
 * The box a preview fits into, so that the shorter side of a 16:9 video is about as long as that of an image's preview.
 */
private const val MAX_SIDE = 512

/**
 * Makes the previews of videos from a frame that Android considers representative, which is one near the start.
 */
class VideoThumbnails {

	/**
	 * @return a JPEG, or null if no frame of [video] can be decoded
	 */
	fun fromFile(video: File): ByteArray? {
		return thumbnail { setDataSource(video.path) }
	}

	/**
	 * Reads only the parts of [video] that are needed, see [VideoSource]. [checkGoOn] is called before each part and stops
	 * reading by throwing.
	 *
	 * @return a JPEG, or null if no frame of [video] can be decoded from what may be read of it
	 * @throws Exception what [checkGoOn] or reading [video] has thrown
	 */
	fun fromStream(video: CloudFileReader, checkGoOn: () -> Unit): ByteArray? {
		return VideoSource(video, checkGoOn).use { source ->
			val thumbnail = thumbnail { setDataSource(source) }
			// Android only logs what reading throws; a frame decoded in spite of it may be damaged
			source.failure?.let { throw it }
			thumbnail
		}
	}

	private fun thumbnail(setSource: MediaMetadataRetriever.() -> Unit): ByteArray? {
		val retriever = MediaMetadataRetriever()
		try {
			retriever.setSource()
			return frame(retriever)?.let(::toJpeg)
		} catch (e: RuntimeException) {
			LOG.i(e, "No frame can be decoded")
			return null
		} finally {
			retriever.release()
		}
	}

	private fun frame(retriever: MediaMetadataRetriever): Bitmap? {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
			return retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_SIDE, MAX_SIDE)
		}
		val frame = retriever.frameAtTime ?: return null
		val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(frame.width, frame.height))
		return Bitmap.createScaledBitmap(frame, maxOf(1, (frame.width * scale).toInt()), maxOf(1, (frame.height * scale).toInt()), true)
	}
}

/**
 * Lets Android read [video] in blocks, of which at most [MAX_BLOCKS] are fetched. Each is kept in memory until the source
 * is closed, so none is fetched twice. Beyond that limit the video seems to end, and Android makes do with what it has.
 */
internal class VideoSource(private val video: CloudFileReader, private val checkGoOn: () -> Unit) : MediaDataSource() {

	private val blocks = HashMap<Long, ByteArray>()
	private var closed = false

	/**
	 * What made reading fail, after which nothing more is read.
	 */
	@get:Synchronized
	var failure: Exception? = null
		private set

	override fun getSize(): Long {
		return video.size
	}

	@Synchronized
	@Throws(IOException::class)
	override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
		if (closed || failure != null) {
			throw IOException("Reading has ended", failure)
		}
		if (size == 0) {
			return 0
		}
		val length = minOf(size.toLong(), video.size - position).toInt()
		var copied = 0
		while (copied < length) {
			val block = block((position + copied) / BLOCK_SIZE) ?: break
			val start = ((position + copied) % BLOCK_SIZE).toInt()
			val count = minOf(block.size - start, length - copied)
			block.copyInto(buffer, offset + copied, start, start + count)
			copied += count
		}
		return if (copied > 0) copied else -1
	}

	private fun block(index: Long): ByteArray? {
		blocks[index]?.let { return it }
		if (blocks.size >= MAX_BLOCKS) {
			return null
		}
		try {
			checkGoOn()
			return video.read(index * BLOCK_SIZE, BLOCK_SIZE).also { blocks[index] = it }
		} catch (e: Exception) {
			failure = e
			throw IOException(e)
		}
	}

	@Synchronized
	override fun close() {
		closed = true
		blocks.values.forEach { it.fill(0) }
		blocks.clear()
	}

	companion object {

		/**
		 * As much as is decrypted at once, see DecryptingCloudFileReader, so that no more is fetched than counted here.
		 */
		const val BLOCK_SIZE = 1024 * 1024

		const val MAX_BLOCKS = 16
	}
}
