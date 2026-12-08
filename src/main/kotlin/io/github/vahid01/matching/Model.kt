package io.github.vahid01.matching

/**
 * Prices and quantities are integers: a price is a number of ticks, a quantity a number of lots.
 * The engine never touches floating point, so results are exact and identical on every machine.
 */

enum class Side {
    BUY,
    SELL;

    fun opposite(): Side = if (this == BUY) SELL else BUY
}

enum class OrderType { LIMIT, MARKET }

enum class TimeInForce {
    /** Good till cancelled: whatever is not filled rests in the book. */
    GTC,

    /** Immediate or cancel: fill what is possible now, drop the rest. */
    IOC,

    /** Fill or kill: fill the whole quantity now or do nothing. */
    FOK,
}

enum class RejectReason {
    UNKNOWN_SYMBOL,
    INVALID_ORDER_ID,
    DUPLICATE_ORDER_ID,
    INVALID_PRICE,
    INVALID_QUANTITY,
    INVALID_TIME_IN_FORCE,
    POST_ONLY_WOULD_TRADE,
    FOK_NOT_FILLABLE,
    UNKNOWN_ORDER,
}

enum class CancelReason {
    /** The owner asked for it. */
    REQUESTED,

    /** The unfilled remainder of an IOC or market order. */
    EXPIRED,
}

enum class CommandKind { NEW, CANCEL, REDUCE }

/** One input to the engine. Commands are immutable, so they can cross threads and be journaled. */
data class Command(
    val kind: CommandKind,
    val symbolId: Int,
    val orderId: Long,
    val side: Side = Side.BUY,
    val type: OrderType = OrderType.LIMIT,
    val timeInForce: TimeInForce = TimeInForce.GTC,
    val postOnly: Boolean = false,
    val price: Long = 0,
    val quantity: Long = 0,
) {
    companion object {
        fun limit(
            symbolId: Int,
            orderId: Long,
            side: Side,
            price: Long,
            quantity: Long,
            timeInForce: TimeInForce = TimeInForce.GTC,
            postOnly: Boolean = false,
        ) = Command(CommandKind.NEW, symbolId, orderId, side, OrderType.LIMIT, timeInForce, postOnly, price, quantity)

        fun market(
            symbolId: Int,
            orderId: Long,
            side: Side,
            quantity: Long,
            timeInForce: TimeInForce = TimeInForce.IOC,
        ) = Command(CommandKind.NEW, symbolId, orderId, side, OrderType.MARKET, timeInForce, false, 0, quantity)

        fun cancel(symbolId: Int, orderId: Long) = Command(CommandKind.CANCEL, symbolId, orderId)

        /** Lower an order's remaining quantity to [newQuantity]; the order keeps its place in the queue. */
        fun reduce(symbolId: Int, orderId: Long, newQuantity: Long) =
            Command(CommandKind.REDUCE, symbolId, orderId, quantity = newQuantity)
    }
}

/**
 * Everything the engine reports. Calls arrive on the engine thread, in a deterministic order:
 * the same commands always produce the same calls.
 *
 * A new order produces either one [onRejected], or one [onAccepted] followed by zero or more
 * [onTrade] and, for an IOC/market remainder, one [onCancelled]. An order is fully filled when
 * its trades add up to its quantity; there is no separate "filled" event.
 */
interface EventListener {
    fun onAccepted(symbolId: Int, orderId: Long)

    fun onRejected(symbolId: Int, orderId: Long, reason: RejectReason)

    /** [price] is always the resting (maker) order's price. */
    fun onTrade(symbolId: Int, makerOrderId: Long, takerOrderId: Long, takerSide: Side, price: Long, quantity: Long)

    fun onCancelled(symbolId: Int, orderId: Long, remainingQuantity: Long, reason: CancelReason)

    fun onReduced(symbolId: Int, orderId: Long, remainingQuantity: Long)
}

/** One price level as seen from outside: for display and tests, not for the hot path. */
data class LevelView(val price: Long, val quantity: Long, val orders: Int)
