package org.cryptomator.data.documents

import org.cryptomator.domain.exception.NetworkConnectionException
import org.cryptomator.domain.repository.CloudFileReader
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class VideoSourceTest {

	private val content = ByteArray(VideoSource.BLOCK_SIZE * 2 + 100) { (it * 31 + it / 251).toByte() }
	private val fetched = mutableListOf<ByteArray>()
	private var length = content.size.toLong()
	private var read: (Long, Int) -> ByteArray = { position, count -> content.copyOfRange(position.toInt(), minOf(content.size, position.toInt() + count)) }
	private val inTest = VideoSource(object : CloudFileReader {
		override val size get() = length
		override fun read(position: Long, length: Int) = this@VideoSourceTest.read(position, length).also(fetched::add)
		override fun close() {}
	}) { checkGoOn() }
	private var checkGoOn: () -> Unit = {}

	@Test
	fun `reads across blocks, each of which is fetched once`() {
		val buffer = ByteArray(content.size + 20)

		assertEquals(content.size, inTest.readAt(0, buffer, 10, content.size + 10))
		assertArrayEquals(content, buffer.copyOfRange(10, 10 + content.size))
		assertEquals(50, inTest.readAt(VideoSource.BLOCK_SIZE - 25L, buffer, 0, 50))
		assertArrayEquals(content.copyOfRange(VideoSource.BLOCK_SIZE - 25, VideoSource.BLOCK_SIZE + 25), buffer.copyOf(50))

		assertEquals(3, fetched.size)
	}

	@Test
	fun `nothing is read at and after the end`() {
		assertEquals(-1, inTest.readAt(length, ByteArray(1), 0, 1))
		assertEquals(-1, inTest.readAt(length + 5_000_000_000, ByteArray(1), 0, 1))
		assertEquals(0, fetched.size)
	}

	@Test
	fun `the video seems to end once the limit is reached, but what was fetched can still be read`() {
		length = 100L * VideoSource.BLOCK_SIZE
		read = { _, count -> ByteArray(count) }

		val results = (0L until 20).map { inTest.readAt(it * VideoSource.BLOCK_SIZE, ByteArray(1), 0, 1) }

		assertEquals(List(VideoSource.MAX_BLOCKS) { 1 } + List(20 - VideoSource.MAX_BLOCKS) { -1 }, results)
		assertEquals(1, inTest.readAt(0, ByteArray(1), 0, 1))
		assertEquals(VideoSource.MAX_BLOCKS, fetched.size)
	}

	@Test
	fun `a failure is kept and ends reading`() {
		val failure = NetworkConnectionException()
		var attempts = 0
		read = { _, _ -> attempts++; throw failure }

		repeat(2) { assertThrows<IOException> { inTest.readAt(0, ByteArray(1), 0, 1) } }

		assertSame(failure, inTest.failure)
		assertEquals(1, attempts)
	}

	@Test
	fun `nothing is fetched if it must not go on`() {
		checkGoOn = { throw IllegalStateException("stop") }

		assertThrows<IOException> { inTest.readAt(0, ByteArray(1), 0, 1) }

		assertEquals(0, fetched.size)
	}

	@Test
	fun `closing wipes what was read`() {
		inTest.readAt(0, ByteArray(1), 0, 1)

		inTest.close()

		assertTrue(fetched.single().all { it == 0.toByte() })
		assertThrows<IOException> { inTest.readAt(0, ByteArray(1), 0, 1) }
	}
}
