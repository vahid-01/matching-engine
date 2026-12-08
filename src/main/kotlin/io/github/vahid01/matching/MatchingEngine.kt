package io.github.vahid01.matching

/**
 * A set of order books, one per symbol, driven by [Command]s.
 *
 * The engine is a deterministic state machine: it has no clock, no randomness and no threads of
 * its own, so replaying the same commands always rebuilds the same books and the same events.
 * That property is what makes the journal in [Journal] a complete recovery mechanism.
 */
class MatchingEngine(symbolCount: Int, private val listener: EventListener) {
    private val books = Array(symbolCount) { OrderBook(it, listener) }

    val symbolCount: Int get() = books.size

    fun book(symbolId: Int): OrderBook = books[symbolId]

    fun apply(command: Command) {
        val symbolId = command.symbolId
        if (symbolId < 0 || symbolId >= books.size) {
            listener.onRejected(symbolId, command.orderId, RejectReason.UNKNOWN_SYMBOL)
            return
        }
        val book = books[symbolId]
        when (command.kind) {
            CommandKind.NEW -> book.submit(
                command.orderId,
                command.side,
                command.type,
                command.timeInForce,
                command.postOnly,
                command.price,
                command.quantity,
            )
            CommandKind.CANCEL -> book.cancel(command.orderId)
            CommandKind.REDUCE -> book.reduce(command.orderId, command.quantity)
        }
    }

    fun checkInvariants() = books.forEach { it.checkInvariants() }
}

/**
 * Counts events and folds every one of them into a 64-bit digest.
 *
 * Two runs that produce the same digest produced the same events in the same order, which is how
 * the tests and the `replay` command check determinism without storing the whole event stream.
 */
class EventDigest : EventListener {
    var accepted = 0L
        private set
    var rejected = 0L
        private set
    var trades = 0L
        private set
    var tradedQuantity = 0L
        private set
    var cancelled = 0L
        private set
    var reduced = 0L
        private set
    var digest = -0x340d631b7bdddcdbL // FNV-1a offset basis
        private set

    private fun mix(value: Long) {
        digest = (digest xor value) * 0x100000001b3L
        digest = digest xor (digest ushr 29)
    }

    override fun onAccepted(symbolId: Int, orderId: Long) {
        accepted++
        mix(1); mix(symbolId.toLong()); mix(orderId)
    }

    override fun onRejected(symbolId: Int, orderId: Long, reason: RejectReason) {
        rejected++
        mix(2); mix(symbolId.toLong()); mix(orderId); mix(reason.ordinal.toLong())
    }

    override fun onTrade(symbolId: Int, makerOrderId: Long, takerOrderId: Long, takerSide: Side, price: Long, quantity: Long) {
        trades++
        tradedQuantity += quantity
        mix(3); mix(symbolId.toLong()); mix(makerOrderId); mix(takerOrderId)
        mix(takerSide.ordinal.toLong()); mix(price); mix(quantity)
    }

    override fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason) {
        cancelled++
        mix(4); mix(symbolId.toLong()); mix(orderId); mix(remainingQuantity); mix(reason.ordinal.toLong())
    }

    override fun onReduced(symbolId: Int, orderId: Long, remainingQuantity: Long) {
        reduced++
        mix(5); mix(symbolId.toLong()); mix(orderId); mix(remainingQuantity)
    }

    val events: Long get() = accepted + rejected + trades + cancelled + reduced

    fun summary(): String =
        "accepted=$accepted rejected=$rejected trades=$trades tradedQuantity=$tradedQuantity " +
            "cancelled=$cancelled reduced=$reduced digest=${java.lang.Long.toHexString(digest)}"
}

/** An [EventListener] that ignores everything. */
object NoOpListener : EventListener {
    override fun onAccepted(symbolId: Int, orderId: Long) {}
    override fun onRejected(symbolId: Int, orderId: Long, reason: RejectReason) {}
    override fun onTrade(symbolId: Int, makerOrderId: Long, takerOrderId: Long, takerSide: Side, price: Long, quantity: Long) {}
    override fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason) {}
    override fun onReduced(symbolId: Int, orderId: Long, remainingQuantity: Long) {}
}
