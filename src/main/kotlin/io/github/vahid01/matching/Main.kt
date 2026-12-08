package io.github.vahid01.matching

import org.HdrHistogram.Histogram
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

private const val USAGE = """matching-engine <command>

  demo                       run a short scripted session and print every event
  bench [options]            measure throughput and latency on generated order flow
      --commands N           commands in the measured run     (default 5000000)
      --symbols N            number of order books            (default 1)
      --depth N              resting orders per book          (default 10000)
      --seed N               order-flow seed                  (default 42)
  replay <journal>           rebuild the books from a journal and print a summary
"""

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "demo" -> demo()
        "bench" -> bench(args.drop(1))
        "replay" -> replay(args.getOrNull(1) ?: usageError())
        else -> usageError()
    }
}

private fun usageError(): Nothing {
    System.err.print(USAGE)
    exitProcess(2)
}

private class PrintingListener : EventListener {
    override fun onAccepted(symbolId: Int, orderId: Long) = println("    accepted   #$orderId")

    override fun onRejected(symbolId: Int, orderId: Long, reason: RejectReason) =
        println("    rejected   #$orderId  $reason")

    override fun onTrade(symbolId: Int, makerOrderId: Long, takerOrderId: Long, takerSide: Side, price: Long, quantity: Long) =
        println("    trade      $quantity @ $price  maker #$makerOrderId  taker #$takerOrderId ($takerSide)")

    override fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason) =
        println("    cancelled  #$orderId  remaining $remainingQuantity  $reason")

    override fun onReduced(symbolId: Int, orderId: Long, remainingQuantity: Long) =
        println("    reduced    #$orderId  remaining $remainingQuantity")
}

private fun printBook(book: OrderBook) {
    println("    book:")
    for (level in book.depth(Side.SELL, 5).reversed()) {
        println("      ask %6d  x %-5d (%d orders)".format(level.price, level.quantity, level.orders))
    }
    for (level in book.depth(Side.BUY, 5)) {
        println("      bid %6d  x %-5d (%d orders)".format(level.price, level.quantity, level.orders))
    }
}

private fun demo() {
    val engine = MatchingEngine(1, PrintingListener())
    val script = listOf(
        "three sellers and two buyers rest in the book" to listOf(
            Command.limit(0, 1, Side.SELL, 10_010, 50),
            Command.limit(0, 2, Side.SELL, 10_010, 30),
            Command.limit(0, 3, Side.SELL, 10_020, 100),
            Command.limit(0, 4, Side.BUY, 10_000, 40),
            Command.limit(0, 5, Side.BUY, 9_990, 80),
        ),
        "a buyer takes 60 at up to 10010: fills #1 fully, then part of #2 (time priority)" to listOf(
            Command.limit(0, 6, Side.BUY, 10_010, 60),
        ),
        "an IOC buy for 100 at 10015 fills what is left at 10010 and drops the rest" to listOf(
            Command.limit(0, 7, Side.BUY, 10_015, 100, TimeInForce.IOC),
        ),
        "a fill-or-kill sell for 500 cannot be filled in full, so nothing happens" to listOf(
            Command.limit(0, 8, Side.SELL, 9_990, 500, TimeInForce.FOK),
        ),
        "a post-only buy that would trade is rejected instead of taking liquidity" to listOf(
            Command.limit(0, 9, Side.BUY, 10_020, 10, postOnly = true),
        ),
        "order #5 is reduced to 30 (keeps its place), order #4 is cancelled" to listOf(
            Command.reduce(0, 5, 30),
            Command.cancel(0, 4),
        ),
        "a market sell for 50 takes the 30 that is left and the rest expires" to listOf(
            Command.market(0, 10, Side.SELL, 50),
        ),
    )
    for ((title, commands) in script) {
        println("\n> $title")
        commands.forEach(engine::apply)
        printBook(engine.book(0))
    }
}

private fun option(args: List<String>, name: String, default: Long): Long {
    val at = args.indexOf(name)
    return if (at < 0) default else args.getOrNull(at + 1)?.toLongOrNull() ?: usageError()
}

private fun bench(args: List<String>) {
    val commandCount = option(args, "--commands", 5_000_000).toInt()
    val symbols = option(args, "--symbols", 1).toInt()
    val depth = option(args, "--depth", 10_000).toInt()
    val seed = option(args, "--seed", 42)

    println("generating order flow: seed $seed, $symbols symbol(s), about $depth resting orders per book")
    val flow = OrderFlow(seed, symbols, depth)
    // Commands that fill the books to their working depth; replayed before every run, not measured.
    val prefillList = ArrayList<Command>()
    while (flow.restingOrders() < depth.toLong() * symbols * 95 / 100 && prefillList.size < depth * symbols * 100) {
        prefillList += flow.next()
    }
    val prefill = prefillList.toTypedArray()
    val restingAtStart = flow.restingOrders()
    val commands = flow.take(commandCount)
    println("  ${prefill.size} prefill commands, ${commands.size} measured commands, " +
        "$restingAtStart resting orders at the start, ${flow.restingOrders()} at the end")

    val cancels = commands.count { it.kind == CommandKind.CANCEL }
    val markets = commands.count { it.kind == CommandKind.NEW && it.type == OrderType.MARKET }
    val immediate = commands.count { it.kind == CommandKind.NEW && it.type == OrderType.LIMIT && it.timeInForce != TimeInForce.GTC }
    val gtc = commands.size - cancels - markets - immediate
    println("  mix: %.0f%% limit GTC, %.0f%% limit IOC, %.0f%% market, %.0f%% cancel".format(
        100.0 * gtc / commands.size, 100.0 * immediate / commands.size,
        100.0 * markets / commands.size, 100.0 * cancels / commands.size))

    fun freshEngine(listener: EventListener): MatchingEngine {
        val engine = MatchingEngine(symbols, listener)
        prefill.forEach(engine::apply)
        return engine
    }

    repeat(5) { // let the JIT compile the hot paths
        val engine = freshEngine(EventDigest())
        commands.forEach(engine::apply)
    }

    println("\nthroughput (no per-command timing), 5 runs:")
    val rates = ArrayList<Double>()
    var digest = EventDigest()
    repeat(5) { run ->
        digest = EventDigest()
        val engine = freshEngine(digest)
        val before = digest.events
        System.gc()
        val start = System.nanoTime()
        for (command in commands) engine.apply(command)
        val seconds = (System.nanoTime() - start) / 1e9
        val rate = commands.size / seconds
        rates += rate
        println("  run ${run + 1}: %,.0f commands/s, %,.0f events/s".format(rate, (digest.events - before) / seconds))
    }
    println("  median: %,.0f commands/s (%.0f ns per command)".format(rates.sorted()[2], 1e9 / rates.sorted()[2]))
    println("  ${digest.summary()}")

    println("\nlatency per command (one System.nanoTime() pair around each apply):")
    val histogram = Histogram(1, 10_000_000_000L, 3)
    val engine = freshEngine(EventDigest())
    System.gc()
    for (command in commands) {
        val start = System.nanoTime()
        engine.apply(command)
        histogram.recordValue(maxOf(1, System.nanoTime() - start))
    }
    println("  timer step on this machine: ${timerStepNanos()} ns")
    for (percentile in listOf(50.0, 90.0, 99.0, 99.9, 99.99)) {
        println("  p%-6s %,8d ns".format(percentile.toString(), histogram.getValueAtPercentile(percentile)))
    }
    println("  max     %,8d ns".format(histogram.maxValue))

    println("\nwith the journal (buffered, flushed to the OS every 1024 commands, no fsync):")
    val path = Files.createTempFile("matching-bench", ".journal")
    try {
        val journaled = freshEngine(EventDigest())
        System.gc()
        val start = System.nanoTime()
        JournalWriter(path).use { journal ->
            for (i in commands.indices) {
                journal.append(commands[i])
                if (i and 1023 == 1023) journal.flush()
                journaled.apply(commands[i])
            }
        }
        val seconds = (System.nanoTime() - start) / 1e9
        println("  %,.0f commands/s, journal size %,d bytes".format(commands.size / seconds, Files.size(path)))
    } finally {
        Files.deleteIfExists(path)
    }
}

/** Smallest non-zero difference between two consecutive System.nanoTime() readings. */
private fun timerStepNanos(): Long {
    var smallest = Long.MAX_VALUE
    repeat(100_000) {
        val a = System.nanoTime()
        var b = System.nanoTime()
        while (b == a) b = System.nanoTime()
        smallest = minOf(smallest, b - a)
    }
    return smallest
}

private fun replay(file: String) {
    val path = Path.of(file)
    var symbols = 1
    Journal.read(path) { _, command -> symbols = maxOf(symbols, command.symbolId + 1) }
    val digest = EventDigest()
    val engine = MatchingEngine(symbols, digest)
    val start = System.nanoTime()
    val result = Journal.read(path) { _, command -> engine.apply(command) }
    val seconds = (System.nanoTime() - start) / 1e9
    engine.checkInvariants()
    println("replayed ${result.records} commands in %.3f s".format(seconds))
    if (result.tornBytes > 0) println("ignored ${result.tornBytes} bytes of an incomplete record at the end")
    println(digest.summary())
    for (symbol in 0 until symbols) {
        val book = engine.book(symbol)
        println("symbol $symbol: ${book.orderCount} resting orders, best bid ${book.bestBid()}, best ask ${book.bestAsk()}")
    }
}
