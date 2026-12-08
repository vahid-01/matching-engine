package io.github.vahid01.matching

/** Records every event as a readable line, so tests can compare whole event streams. */
class RecordingListener : EventListener {
    val events = ArrayList<String>()

    override fun onAccepted(symbolId: Int, orderId: Long) {
        events += "accepted $orderId"
    }

    override fun onRejected(symbolId: Int, orderId: Long, reason: RejectReason) {
        events += "rejected $orderId $reason"
    }

    override fun onTrade(symbolId: Int, makerOrderId: Long, takerOrderId: Long, takerSide: Side, price: Long, quantity: Long) {
        events += "trade maker=$makerOrderId taker=$takerOrderId $takerSide $quantity@$price"
    }

    override fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason) {
        events += "cancelled $orderId $remainingQuantity $reason"
    }

    override fun onReduced(symbolId: Int, orderId: Long, remainingQuantity: Long) {
        events += "reduced $orderId $remainingQuantity"
    }

    fun drain(): List<String> = events.toList().also { events.clear() }
}

/**
 * The obviously-correct matcher the real book is checked against.
 *
 * It keeps every resting order in one plain list in arrival order and rescans it for each
 * decision. It shares no code and no data structure with [OrderBook]; it only follows the same
 * rules. It is far too slow for real use, which is the point: there is little in it to get wrong.
 */
class ReferenceBook(private val listener: EventListener) {
    private class Resting(val id: Long, val side: Side, val price: Long, var quantity: Long)

    private val orders = ArrayList<Resting>()

    private fun crossing(side: Side, market: Boolean, price: Long): List<Resting> =
        orders.filter { it.side != side && (market || if (side == Side.BUY) it.price <= price else it.price >= price) }
            // Best price first; the sort is stable, so equal prices stay in arrival order.
            .sortedBy { if (side == Side.BUY) it.price else -it.price }

    fun apply(command: Command) {
        val id = command.orderId
        when (command.kind) {
            CommandKind.CANCEL -> {
                val order = orders.firstOrNull { it.id == id }
                    ?: return listener.onRejected(0, id, RejectReason.UNKNOWN_ORDER)
                orders.remove(order)
                listener.onCancelled(0, id, order.quantity, CancelReason.REQUESTED)
            }
            CommandKind.REDUCE -> {
                val order = orders.firstOrNull { it.id == id }
                    ?: return listener.onRejected(0, id, RejectReason.UNKNOWN_ORDER)
                if (command.quantity <= 0 || command.quantity >= order.quantity) {
                    return listener.onRejected(0, id, RejectReason.INVALID_QUANTITY)
                }
                order.quantity = command.quantity
                listener.onReduced(0, id, command.quantity)
            }
            CommandKind.NEW -> submit(command)
        }
    }

    private fun submit(c: Command) {
        val market = c.type == OrderType.MARKET
        val reason = when {
            c.orderId <= 0 -> RejectReason.INVALID_ORDER_ID
            c.quantity <= 0 -> RejectReason.INVALID_QUANTITY
            !market && c.price <= 0 -> RejectReason.INVALID_PRICE
            market && c.timeInForce == TimeInForce.GTC -> RejectReason.INVALID_TIME_IN_FORCE
            c.postOnly && (market || c.timeInForce != TimeInForce.GTC) -> RejectReason.INVALID_TIME_IN_FORCE
            orders.any { it.id == c.orderId } -> RejectReason.DUPLICATE_ORDER_ID
            else -> null
        }
        if (reason != null) return listener.onRejected(0, c.orderId, reason)

        val makers = crossing(c.side, market, c.price)
        if (c.postOnly && makers.isNotEmpty()) {
            return listener.onRejected(0, c.orderId, RejectReason.POST_ONLY_WOULD_TRADE)
        }
        if (c.timeInForce == TimeInForce.FOK && makers.sumOf { it.quantity } < c.quantity) {
            return listener.onRejected(0, c.orderId, RejectReason.FOK_NOT_FILLABLE)
        }
        listener.onAccepted(0, c.orderId)
        var remaining = c.quantity
        for (maker in makers) {
            if (remaining == 0L) break
            val fill = minOf(remaining, maker.quantity)
            maker.quantity -= fill
            remaining -= fill
            listener.onTrade(0, maker.id, c.orderId, c.side, maker.price, fill)
            if (maker.quantity == 0L) orders.remove(maker)
        }
        if (remaining == 0L) return
        if (!market && c.timeInForce == TimeInForce.GTC) {
            orders += Resting(c.orderId, c.side, c.price, remaining)
        } else {
            listener.onCancelled(0, c.orderId, remaining, CancelReason.EXPIRED)
        }
    }

    fun restingCount(): Int = orders.size

    fun depth(side: Side): List<LevelView> =
        orders.filter { it.side == side }
            .groupBy { it.price }
            .map { (price, atPrice) -> LevelView(price, atPrice.sumOf { it.quantity }, atPrice.size) }
            .sortedBy { if (side == Side.BUY) -it.price else it.price }
}
