package io.github.vahid01.matching

import java.util.SplittableRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Feeds the same random commands to the real book and to [ReferenceBook] and requires the two to
 * produce identical events and identical books, command after command.
 *
 * The command mix is deliberately hostile: a narrow price band so that most orders interact,
 * every order type and time in force, cancels and reduces aimed at live, dead and never-seen
 * orders, reused ids, and invalid values.
 */
class RandomizedModelTest {
    private fun randomCommand(random: SplittableRandom, known: ArrayList<Long>, nextId: () -> Long): Command {
        fun someKnownId(): Long = when {
            known.isEmpty() || random.nextInt(20) == 0 -> 1_000_000L + random.nextInt(50) // never used
            else -> known[random.nextInt(known.size)]
        }
        val side = if (random.nextBoolean()) Side.BUY else Side.SELL
        val quantity = if (random.nextInt(60) == 0) 0L else 1L + random.nextInt(40)
        return when (random.nextInt(100)) {
            in 0..54 -> {
                // Usually a fresh id; sometimes one that was used before (live or not).
                val id = if (random.nextInt(25) == 0) someKnownId() else nextId().also { known += it }
                val price = if (random.nextInt(80) == 0) 0L else 95L + random.nextInt(11)
                val tif = when (random.nextInt(10)) {
                    0, 1 -> TimeInForce.IOC
                    2 -> TimeInForce.FOK
                    else -> TimeInForce.GTC
                }
                Command.limit(0, id, side, price, quantity, tif, postOnly = random.nextInt(8) == 0)
            }
            in 55..62 -> {
                val tif = TimeInForce.entries[random.nextInt(3)] // GTC is invalid here, on purpose
                Command.market(0, nextId().also { known += it }, side, quantity, tif)
            }
            in 63..87 -> Command.cancel(0, someKnownId())
            else -> Command.reduce(0, someKnownId(), random.nextInt(45).toLong())
        }
    }

    private fun runAgainstReference(seed: Long, commands: Int) {
        val random = SplittableRandom(seed)
        val actualEvents = RecordingListener()
        val expectedEvents = RecordingListener()
        val book = OrderBook(0, actualEvents)
        val reference = ReferenceBook(expectedEvents)
        val known = ArrayList<Long>()
        var id = 0L
        var trades = 0
        var rested = 0

        repeat(commands) { step ->
            val command = randomCommand(random, known) { ++id }
            reference.apply(command)
            when (command.kind) {
                CommandKind.NEW -> book.submit(
                    command.orderId, command.side, command.type, command.timeInForce,
                    command.postOnly, command.price, command.quantity,
                )
                CommandKind.CANCEL -> book.cancel(command.orderId)
                CommandKind.REDUCE -> book.reduce(command.orderId, command.quantity)
            }
            val expected = expectedEvents.drain()
            val actual = actualEvents.drain()
            if (expected != actual) {
                fail("seed $seed, step $step, $command\n  expected: $expected\n  actual:   $actual")
            }
            trades += actual.count { it.startsWith("trade") }
            rested = maxOf(rested, book.orderCount)
            if (step % 500 == 0 || step == commands - 1) {
                book.checkInvariants()
                assertEquals(reference.depth(Side.BUY), book.depth(Side.BUY), "bids, seed $seed, step $step")
                assertEquals(reference.depth(Side.SELL), book.depth(Side.SELL), "asks, seed $seed, step $step")
                assertEquals(reference.restingCount(), book.orderCount)
            }
        }
        // Guard against a generator that stops exercising the interesting paths.
        assertTrue(trades > commands / 20, "only $trades trades in $commands commands")
        assertTrue(rested > 10, "the book never held more than $rested orders")
    }

    @Test
    fun `the book matches the reference model on random order flow`() {
        for (seed in 1L..8L) runAgainstReference(seed, 25_000)
    }

    @Test
    fun `every traded lot leaves exactly one maker and one taker`() {
        // Conservation: quantity entering the book = traded twice (maker + taker) + cancelled + resting.
        val digest = EventDigest()
        val engine = MatchingEngine(3, digest)
        val flow = OrderFlow(seed = 7, symbolCount = 3, targetDepth = 500)
        var submitted = 0L
        var cancelledQuantity = 0L
        val counting = object : EventListener by NoOpListener {
            override fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason) {
                cancelledQuantity += remainingQuantity
            }
        }
        val shadow = MatchingEngine(3, counting)
        repeat(200_000) {
            val command = flow.next()
            if (command.kind == CommandKind.NEW) submitted += command.quantity
            engine.apply(command)
            shadow.apply(command)
        }
        engine.checkInvariants()
        val resting = (0 until 3).sumOf { symbol ->
            Side.entries.sumOf { side -> engine.book(symbol).depth(side).sumOf { it.quantity } }
        }
        assertEquals(0, digest.rejected, "generated flow should contain no rejects")
        assertEquals(submitted, 2 * digest.tradedQuantity + cancelledQuantity + resting)
        assertTrue(digest.trades > 10_000)
    }
}
