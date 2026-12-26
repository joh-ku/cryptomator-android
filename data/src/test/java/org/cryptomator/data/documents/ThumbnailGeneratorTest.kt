package org.cryptomator.data.documents

import org.cryptomator.data.db.dao.CachedFileDao
import org.cryptomator.data.db.dao.DocumentMetadataDao
import org.cryptomator.data.db.entities.DocumentMetadataEntity
import android.provider.DocumentsContract
import org.cryptomator.domain.Cloud
import org.cryptomator.domain.CloudType
import org.cryptomator.domain.Vault
import org.cryptomator.domain.VaultPath
import org.cryptomator.domain.exception.NetworkConnectionException
import org.cryptomator.domain.repository.CloudFileReader
import org.cryptomator.domain.usecases.ProgressAware
import org.cryptomator.domain.usecases.cloud.DownloadState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File

class ThumbnailGeneratorTest {

	@TempDir
	lateinit var directory: File

	private val cloud: Cloud = mock { on { requiresNetwork() } doReturn true; on { type() } doReturn CloudType.WEBDAV }
	private val vault = Vault.aVault().withId(1L).withName("vault").withPath("/vault").withCloud(cloud).withPosition(0).withUnlocked(true).build()
	private val metadataCache: DocumentMetadataCache = mock()
	private val contentCache: DocumentContentCache = mock()
	private val streams: DocumentStreams = mock()
	private val scheduler = CloudTaskScheduler()
	private val videoThumbnails: VideoThumbnails = mock()
	private val stream: CloudFileReader = mock()
	private var isMetered = false
	private var waitForVideo: () -> Unit = { throw AssertionError() }
	private val events = VaultDocumentEvents()
	private val pending = ArrayDeque<Runnable>()
	private val made = mutableListOf<String>()

	@Test
	fun `the thumbnail asked for last is made first`() {
		listOf("a.jpg", "b.jpg", "c.jpg").forEachIndexed { index, name -> givenImage(name, id = index + 1L) }
		val inTest = generator { image -> made.add(image.readText()); JPEG }

		inTest.request(listOf(path("a.jpg")))
		inTest.request(listOf(path("b.jpg")))
		inTest.request(listOf(path("c.jpg"), path("a.jpg")))
		runPending()

		assertEquals(listOf("c.jpg", "a.jpg", "b.jpg"), made)
	}

	@Test
	fun `an image that can't be decoded isn't tried again until it changes`() {
		givenImage("a.jpg", id = 1)
		val changed = mutableListOf<Folder>()
		events.addListener { changed.add(Folder(it)) }
		val inTest = generator { image -> made.add(image.readText()); null }

		inTest.request(listOf(path("a.jpg")))
		runPending()
		inTest.request(listOf(path("a.jpg")))
		runPending()
		assertEquals(listOf("a.jpg"), made)

		givenImage("a.jpg", id = 1, lastModified = 9_000)
		inTest.request(listOf(path("a.jpg")))
		runPending()
		assertEquals(listOf("a.jpg", "a.jpg"), made)
		assertEquals(emptyList<Folder>(), changed)
	}

	@Test
	fun `a thumbnail that is done is stored and its folder is told`() {
		val metadata = givenImage("a.jpg", id = 1)
		val changed = mutableListOf<VaultPath>()
		events.addListener { changed.add(it) }
		val store = store(mock { on { loadByIds(any()) } doReturn listOf(metadata) })

		generator(store) { JPEG }.request(listOf(path("a.jpg")))
		runPending()

		assertNotNull(store.thumbnail(metadata))
		assertEquals(listOf(VaultPath(vault)), changed)
	}

	@Test
	fun `an image is read from its current copy, which is released also if it can't be read`() {
		givenImage("a.jpg", id = 1)
		givenImage("b.jpg", id = 2)
		val copyA = File(directory, "copy-a.jpg")
		val inTest = generator { image -> if (image == copyA) throw IllegalStateException("broken") else JPEG }

		inTest.request(listOf(path("a.jpg"), path("b.jpg")))
		runPending()

		verify(contentCache).release(copyA)
		verify(contentCache).release(File(directory, "copy-b.jpg"))
		verify(contentCache, never()).downloadUnrecorded(any(), any(), any())
	}

	@Test
	fun `an image without a current copy is downloaded to a temporary file, which is deleted afterwards, also if the download fails`() {
		givenImage("a.jpg", id = 1, copy = false)
		givenImage("b.jpg", id = 2, copy = false)
		val downloaded = mutableListOf<File>()
		doAnswer { invocation ->
			val target = invocation.getArgument<File>(1)
			downloaded.add(target)
			if (invocation.getArgument<VaultPath>(0) == path("a.jpg")) throw NetworkConnectionException()
			target.writeText("downloaded")
		}.whenever(contentCache).downloadUnrecorded(any(), any(), any())
		val inTest = generator { image -> made.add(image.readText()); JPEG }

		inTest.request(listOf(path("a.jpg"), path("b.jpg")))
		runPending()

		assertEquals(listOf("downloaded"), made)
		assertEquals(2, downloaded.size)
		downloaded.forEach { assertFalse(it.exists()) }
		verify(contentCache, never()).release(any())
	}

	@Test
	fun `folders, other files and images that have their thumbnail are skipped`() {
		val store = store()
		val done = givenImage("a.jpg", id = 1)
		store.put(done, requireNotNull(store.version(done)), JPEG)
		givenImage("b.txt", id = 2, mimeType = "text/plain")
		givenImage("c", id = 3, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)
		val inTest = generator(store) { image -> made.add(image.readText()); JPEG }

		inTest.request(listOf(path("a.jpg"), path("b.txt"), path("c")))
		runPending()

		assertEquals(emptyList<String>(), made)
	}

	@Test
	fun `the outdated thumbnails are deleted once the thumbnails asked for are made`() {
		givenImage("a.jpg", id = 1)
		val store: ThumbnailStore = mock { on { version(any()) } doAnswer { "v" } }

		generator(store) { null }.request(listOf(path("a.jpg")))
		runPending()
		verify(store, never()).evict()

		givenImage("b.jpg", id = 2)
		generator(store) { JPEG }.request(listOf(path("b.jpg")))
		runPending()
		verify(store).evict()
	}

	@Test
	fun `thumbnails wait while a download someone waits for runs, and go on once it has ended`() {
		givenImage("a.jpg", id = 1)
		givenImage("b.jpg", id = 2)
		var awaited = true
		whenever(contentCache.hasAwaitedDownloads()).thenAnswer { awaited }
		val inTest = generator { image -> made.add(image.readText()); JPEG }
		val downloadsDone = argumentCaptor<() -> Unit>()
		verify(contentCache).onAwaitedDownloadsDone = downloadsDone.capture()

		inTest.request(listOf(path("a.jpg"), path("b.jpg")))
		runPending()
		assertEquals(emptyList<String>(), made)

		awaited = false
		downloadsDone.firstValue()
		runPending()
		assertEquals(listOf("a.jpg", "b.jpg"), made)
	}

	@Test
	fun `a thumbnail's download stops for a download someone waits for and is made once that has ended`() {
		givenImage("a.jpg", id = 1, copy = false)
		var awaited = false
		whenever(contentCache.hasAwaitedDownloads()).thenAnswer { awaited }
		val downloaded = mutableListOf<File>()
		doAnswer { invocation ->
			val target = invocation.getArgument<File>(1)
			downloaded.add(target)
			// someone opens a file while the first download runs
			awaited = downloaded.size == 1
			invocation.getArgument<ProgressAware<DownloadState>>(2).onProgress(mock())
			target.writeText("downloaded")
		}.whenever(contentCache).downloadUnrecorded(any(), any(), any())
		val inTest = generator { image -> made.add(image.readText()); JPEG }
		val downloadsDone = argumentCaptor<() -> Unit>()
		verify(contentCache).onAwaitedDownloadsDone = downloadsDone.capture()

		inTest.request(listOf(path("a.jpg")))
		runPending()
		assertEquals(emptyList<String>(), made)
		assertFalse(downloaded.single().exists())

		awaited = false
		downloadsDone.firstValue()
		runPending()
		assertEquals(listOf("downloaded"), made)
		assertEquals(2, downloaded.size)
	}

	@Test
	fun `a large video is streamed, not downloaded, and its stream is closed`() {
		val metadata = givenVideo()
		val store = store(mock { on { loadByIds(any()) } doReturn listOf(metadata) })
		whenever(videoThumbnails.fromStream(eq(stream), any())).thenReturn(JPEG)

		generator(store) { null }.request(listOf(path("film.mp4")))
		runPending()

		assertNotNull(store.thumbnail(metadata))
		verify(stream).close()
		verify(contentCache, never()).downloadUnrecorded(any(), any(), any())
	}

	@Test
	fun `a video with a current copy is read from it, also while the network is metered`() {
		givenVideo(copy = true)
		isMetered = true

		generator { null }.request(listOf(path("film.mp4")))
		runPending()

		verify(videoThumbnails).fromFile(File(directory, "copy-film.mp4"))
		verify(contentCache).release(File(directory, "copy-film.mp4"))
		verify(streams, never()).open(any(), anyOrNull(), any())
	}

	@Test
	fun `a small video is downloaded like an image`() {
		givenVideo(size = DocumentStreams.MIN_SIZE - 1)

		generator { null }.request(listOf(path("film.mp4")))
		runPending()

		verify(contentCache).downloadUnrecorded(eq(path("film.mp4")), any(), any())
		verify(videoThumbnails).fromFile(any())
	}

	@Test
	fun `nothing of a video is fetched while the network is metered, but it is tried again later`() {
		givenVideo()
		isMetered = true
		val inTest = generator { null }

		inTest.request(listOf(path("film.mp4")))
		runPending()
		verify(streams, never()).open(any(), anyOrNull(), any())
		verify(contentCache, never()).downloadUnrecorded(any(), any(), any())

		isMetered = false
		inTest.request(listOf(path("film.mp4")))
		runPending()
		verify(videoThumbnails).fromStream(eq(stream), any())
	}

	@Test
	fun `a large video that can't be streamed isn't downloaded`() {
		givenVideo()
		whenever(streams.open(any(), anyOrNull(), any())).thenReturn(null)

		generator { null }.request(listOf(path("film.mp4")))
		runPending()

		verify(contentCache, never()).downloadUnrecorded(any(), any(), any())
	}

	@Test
	fun `a video whose reading failed is tried again, unlike one that can't be decoded`() {
		givenVideo()
		whenever(videoThumbnails.fromStream(any(), any())).thenAnswer { throw NetworkConnectionException() }.thenReturn(null)
		val inTest = generator { null }

		repeat(3) {
			inTest.request(listOf(path("film.mp4")))
			runPending()
		}

		verify(videoThumbnails, times(2)).fromStream(any(), any())
		verify(stream, times(2)).close()
	}

	@Test
	fun `a thumbnail stops for a video that is played and is made once that has ended`() {
		givenVideo()
		var played = false
		whenever(streams.isVideoPlayed()).thenAnswer { played }
		var attempts = 0
		whenever(videoThumbnails.fromStream(any(), any())).thenAnswer {
			played = ++attempts == 1
			it.getArgument<() -> Unit>(1)()
			JPEG
		}
		waitForVideo = {
			assertEquals(1, attempts)
			played = false
		}

		generator { null }.request(listOf(path("film.mp4")))
		runPending()

		assertEquals(2, attempts)
	}

	@Test
	fun `a thumbnail that is done after its vault was locked is dropped`() {
		val metadata = givenVideo()
		val store = store()
		var locked = false
		scheduler.isLocked = { locked }
		whenever(videoThumbnails.fromStream(any(), any())).thenAnswer { locked = true; JPEG }

		generator(store) { null }.request(listOf(path("film.mp4")))
		runPending()

		assertNull(store.thumbnail(metadata))
	}

	private fun givenVideo(size: Long = DocumentStreams.MIN_SIZE, copy: Boolean = false): DocumentMetadataEntity {
		whenever(streams.open(eq(path("film.mp4")), anyOrNull(), eq(true))).thenReturn(stream)
		return givenImage("film.mp4", id = 1, mimeType = "video/mp4", copy = copy).apply { this.size = size }
	}

	private data class Folder(val path: VaultPath)

	private fun givenImage(name: String, id: Long, lastModified: Long = 5_000, mimeType: String = "image/jpeg", copy: Boolean = true): DocumentMetadataEntity {
		val metadata = DocumentMetadataEntity().apply {
			this.id = id
			vaultId = 1L
			path = name
			parentPath = ""
			this.name = name
			this.mimeType = mimeType
			this.lastModified = lastModified
		}
		whenever(metadataCache.cachedDocument(path(name))).thenReturn(metadata)
		whenever(contentCache.currentCopy(eq(path(name)), any())).thenReturn(if (copy) File(directory, "copy-$name").apply { writeText(name) } else null)
		return metadata
	}

	private fun store(metadataDao: DocumentMetadataDao = mock()): ThumbnailStore {
		return ThumbnailStore(File(directory, "thumbnails"), metadataDao, mock<CachedFileDao>(), directory)
	}

	private fun generator(store: ThumbnailStore = store(), makeThumbnail: (File) -> ByteArray?): ThumbnailGenerator {
		return ThumbnailGenerator(store, metadataCache, contentCache, streams, scheduler, events, File(directory, "tmp"), { isMetered }, { pending.addLast(it) }, videoThumbnails, { waitForVideo() }, makeThumbnail)
	}

	private fun runPending() {
		while (pending.isNotEmpty()) {
			pending.removeFirst().run()
		}
	}

	private fun path(path: String): VaultPath {
		return VaultPath(vault, path)
	}

	companion object {

		private val JPEG = byteArrayOf(1, 2, 3)
	}
}
