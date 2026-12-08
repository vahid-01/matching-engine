package io.github.vahid01.matching

import java.util.SplittableRandom

/**
 * Generates a reproducible stream of commands that looks like exchange order flow: mostly passive
 * limit orders and cancels around a slowly moving mid price, plus a smaller share of orders that
 * cross the spread.
 *
 * The generator runs its own engine while it generates, so that every cancel targets an order
 * that is really resting at that point. The same seed always gives the same commands.
 */
class OrderFlow(
    seed: Long,
    private val symbolCount: Int = 1,
    /** Resting orders per symbol the flow hovers around. */
    private val targetDepth: Int = 10_000,
) {
    private val random = SplittableRandom(seed)
    private val shadow = MatchingEngine(symbolCount, NoOpListener)
    private val mid = LongArray(symbolCount) { 100_000L + 10_000L * it }
    private val resting = Array(symbolCount) { LongList() }
    private var nextOrderId = 1L

    /** Resting orders across all symbols right now. */
    fun restingOrders(): Int = (0 until symbolCount).sumOf { shadow.book(it).orderCount }

    fun next(): Command {
        val symbol = if (symbolCount == 1) 0 else random.nextInt(symbolCount)
        if (random.nextInt(50) == 0) mid[symbol] += if (random.nextBoolean()) 1 else -1

        val book = shadow.book(symbol)
        val roll = random.nextInt(100)
        // Below the target depth the flow adds more than it cancels; above it, the reverse.
        val passiveBelow = if (book.orderCount < targetDepth) 58 else 40
        val command = when {
            roll < passiveBelow -> passive(symbol)
            roll < 86 -> cancel(symbol) ?: passive(symbol)
            roll < 96 -> aggressiveLimit(symbol)
            else -> Command.market(symbol, nextOrderId++, randomSide(), 1L + random.nextInt(100))
        }
        shadow.apply(command)
        if (command.kind == CommandKind.NEW && command.timeInForce == TimeInForce.GTC &&
            book.contains(command.orderId)
        ) {
            resting[symbol].add(command.orderId)
        }
        return command
    }

    fun take(count: Int): Array<Command> = Array(count) { next() }

    private fun randomSide(): Side = if (random.nextBoolean()) Side.BUY else Side.SELL

    private fun passive(symbol: Int): Command {
        val side = randomSide()
        // Most orders sit close to the mid; a few sit far away.
        val offset = 1 + minOf(random.nextInt(40), random.nextInt(40))
        val price = if (side == Side.BUY) mid[symbol] - offset else mid[symbol] + offset
        return Command.limit(symbol, nextOrderId++, side, price, 1L + random.nextInt(100))
    }

    private fun aggressiveLimit(symbol: Int): Command {
        val side = randomSide()
        val through = 1 + random.nextInt(4)
        val price = if (side == Side.BUY) mid[symbol] + through else mid[symbol] - through
        val timeInForce = if (random.nextInt(3) == 0) TimeInForce.GTC else TimeInForce.IOC
        return Command.limit(symbol, nextOrderId++, side, price, 1L + random.nextInt(150), timeInForce)
    }

    private fun cancel(symbol: Int): Command? {
        val candidates = resting[symbol]
        val book = shadow.book(symbol)
        while (candidates.size > 0) {
            val orderId = candidates.removeSwap(random.nextInt(candidates.size))
            if (book.contains(orderId)) return Command.cancel(symbol, orderId)
        }
        return null
    }

    private class LongList {
        private var items = LongArray(1024)
        var size = 0
            private set

        fun add(value: Long) {
            if (size == items.size) items = items.copyOf(size * 2)
            items[size++] = value
        }

        /** Removes the element at [index] by moving the last one into its place. */
        fun removeSwap(index: Int): Long {
            val value = items[index]
            items[index] = items[--size]
            return value
        }
    }
}
