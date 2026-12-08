package io.github.vahid01.matching

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.HashMap
import java.util.SplittableRandom
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JournalAndRunnerTest {
    private val directory: Path = Files.createTempDirectory("matching-engine-test")
    private val path: Path = directory.resolve("commands.journal")

    @AfterTest
    fun cleanUp() {
        Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(Files::delete)
    }

    private fun bookState(engine: MatchingEngine): List<List<LevelView>> =
        (0 until engine.symbolCount).flatMap { symbol ->
            Side.entries.map { engine.book(symbol).depth(it) }
        }

    @Test
    fun `every kind of command survives a round trip through the journal`() {
        val commands = listOf(
            Command.limit(3, 11, Side.SELL, 123_456_789_012L, 42, TimeInForce.FOK),
            Command.limit(0, 12, Side.BUY, 1, Long.MAX_VALUE, TimeInForce.GTC, postOnly = true),
            Command.market(7, 13, Side.SELL, 5, TimeInForce.IOC),
            Command.cancel(2, 14),
            Command.reduce(1, 15, 9),
        )
        JournalWriter(path).use { journal -> commands.forEach { journal.append(it) } }

        val read = ArrayList<Command>()
        val result = Journal.read(path) { sequence, command ->
            assertEquals(read.size + 1L, sequence)
            read += command
        }
        assertEquals(commands, read)
        assertEquals(Journal.ReadResult(5, 5L * Journal.RECORD_BYTES, 0), result)
    }

    @Test
    fun `replaying the journal rebuilds the same books and the same events`() {
        val flow = OrderFlow(seed = 11, symbolCount = 2, targetDepth = 300)
        val liveDigest = EventDigest()
        val live = MatchingEngine(2, liveDigest)
        JournalWriter(path).use { journal ->
            repeat(60_000) {
                val command = flow.next()
                journal.append(command)
                live.apply(command)
            }
        }

        val replayDigest = EventDigest()
        val replayed = MatchingEngine(2, replayDigest)
        val result = Journal.read(path) { _, command -> replayed.apply(command) }

        assertEquals(60_000, result.records)
        assertEquals(liveDigest.digest, replayDigest.digest)
        assertEquals(liveDigest.summary(), replayDigest.summary())
        assertEquals(bookState(live), bookState(replayed))
        replayed.checkInvariants()
    }

    @Test
    fun `a record cut short by a crash is dropped and the journal continues after it`() {
        val flow = OrderFlow(seed = 5, targetDepth = 100)
        val commands = flow.take(1_000)
        JournalWriter(path).use { journal -> commands.forEach { journal.append(it) } }
        // Simulate a crash in the middle of writing record 1000.
        Files.newByteChannel(path, StandardOpenOption.WRITE).use { it.truncate(Files.size(path) - 17) }

        val recovered = MatchingEngine(1, EventDigest())
        Journal.recover(path, recovered).use { journal ->
            assertEquals(1_000, journal.nextSequence) // 999 good records; the next one is number 1000
            journal.append(commands[999])
            recovered.apply(commands[999])
        }
        assertEquals(1_000L * Journal.RECORD_BYTES, Files.size(path))

        val expected = MatchingEngine(1, EventDigest())
        commands.forEach(expected::apply)
        assertEquals(bookState(expected), bookState(recovered))

        val reread = MatchingEngine(1, EventDigest())
        assertEquals(1_000, Journal.read(path) { _, command -> reread.apply(command) }.records)
        assertEquals(bookState(expected), bookState(reread))
    }

    @Test
    fun `damage in the middle of the journal is an error, not silent data loss`() {
        JournalWriter(path).use { journal -> OrderFlow(seed = 3).take(100).forEach { journal.append(it) } }
        val bytes = Files.readAllBytes(path)
        bytes[40 * Journal.RECORD_BYTES + 30] = (bytes[40 * Journal.RECORD_BYTES + 30] + 1).toByte()
        Files.write(path, bytes)

        val error = assertFailsWith<Journal.CorruptJournalException> { Journal.read(path) { _, _ -> } }
        assertEquals("bad checksum in record 41 at byte ${40 * Journal.RECORD_BYTES}", error.message)
    }

    @Test
    fun `recovering from a missing file starts an empty journal`() {
        val engine = MatchingEngine(1, EventDigest())
        Journal.recover(path, engine).use { journal -> assertEquals(1, journal.nextSequence) }
        assertEquals(0, engine.book(0).orderCount)
    }

    @Test
    fun `the runner gives commands from many threads one order, and the journal reproduces it`() {
        val producers = 4
        val perProducer = 20_000
        val digest = EventDigest()
        val engine = MatchingEngine(producers, digest)
        EngineRunner(engine, JournalWriter(path), queueCapacity = 256).use { runner ->
            // Each producer owns one symbol, so its commands stay valid whatever the interleaving.
            (0 until producers).map { producer ->
                thread {
                    val flow = OrderFlow(seed = 100L + producer, targetDepth = 200)
                    repeat(perProducer) { runner.submit(flow.next().copy(symbolId = producer)) }
                }
            }.forEach { it.join() }
        }
        engine.checkInvariants()
        assertEquals(0, digest.rejected)

        val replayDigest = EventDigest()
        val replayed = MatchingEngine(producers, replayDigest)
        val result = Journal.read(path) { _, command -> replayed.apply(command) }
        assertEquals((producers * perProducer).toLong(), result.records)
        assertEquals(digest.summary(), replayDigest.summary())
        assertEquals(bookState(engine), bookState(replayed))
    }

    @Test
    fun `the long-keyed map behaves like a HashMap under random use`() {
        val random = SplittableRandom(9)
        val map = LongObjectMap<String>(4)
        val expected = HashMap<Long, String>()
        repeat(200_000) { step ->
            // A small key space forces collisions, long probe runs and removals inside them.
            val key = 1L + random.nextInt(3_000) * (if (random.nextBoolean()) 1L else 1L shl 32)
            when (random.nextInt(3)) {
                0 -> {
                    map.put(key, "v$step")
                    expected[key] = "v$step"
                }
                1 -> assertEquals(expected.remove(key), map.remove(key))
                else -> assertEquals(expected[key], map.get(key))
            }
            assertEquals(expected.size, map.size)
        }
        for ((key, value) in expected) assertEquals(value, map.get(key))
        assertNull(map.get(999_999_999L))
    }

    @Test
    fun `the long-keyed map stays correct when probe runs wrap around the end of the table`() {
        // Many tiny tables (16 slots, up to 7 keys) with random keys: runs that cross the end of
        // the array are common here and rare in a big table.
        val random = SplittableRandom(21)
        repeat(3_000) {
            val keys = LongArray(7) { 1L + random.nextLong(Long.MAX_VALUE - 1) }
            val map = LongObjectMap<Long>(4)
            val expected = HashMap<Long, Long>()
            repeat(300) {
                val key = keys[random.nextInt(keys.size)]
                if (random.nextBoolean()) {
                    map.put(key, key)
                    expected[key] = key
                } else {
                    assertEquals(expected.remove(key), map.remove(key))
                }
                for (k in keys) assertEquals(expected[k], map.get(k))
            }
        }
    }
}
