package io.github.vahid01.matching

/** A resting order. Instances are pooled and linked into their price level's queue. */
internal class Order {
    @JvmField var id = 0L
    @JvmField var side = Side.BUY
    @JvmField var remaining = 0L
    @JvmField var level: PriceLevel? = null
    @JvmField var prev: Order? = null
    @JvmField var next: Order? = null
}

/** All resting orders at one price, oldest first. */
internal class PriceLevel {
    @JvmField var price = 0L
    @JvmField var totalQuantity = 0L
    @JvmField var orderCount = 0
    @JvmField var head: Order? = null
    @JvmField var tail: Order? = null

    fun append(order: Order) {
        order.level = this
        order.prev = tail
        order.next = null
        if (tail == null) head = order else tail!!.next = order
        tail = order
        orderCount++
        totalQuantity += order.remaining
    }

    /** Unlinks [order]; the caller has already taken its remaining quantity off [totalQuantity]. */
    fun unlink(order: Order) {
        val p = order.prev
        val n = order.next
        if (p == null) head = n else p.next = n
        if (n == null) tail = p else n.prev = p
        order.prev = null
        order.next = null
        order.level = null
        orderCount--
    }
}

/**
 * One side of a book: price levels in a sorted array with the best price at the end.
 *
 * Bids are stored ascending and asks descending, so in both cases the best level is the last
 * element. Matching only ever touches the end of the array, and most inserts and removals happen
 * near it, so the usual cost is a short memmove over hot cache lines. A lookup is a binary search.
 */
internal class SideBook(private val bestIsHighest: Boolean) {
    private var levels = arrayOfNulls<PriceLevel>(256)
    private val pool = ArrayList<PriceLevel>()

    var size = 0
        private set

    val best: PriceLevel? get() = if (size == 0) null else levels[size - 1]

    /** [depth] 0 is the best level. */
    fun levelAt(depth: Int): PriceLevel = levels[size - 1 - depth]!!

    /** Index of [price], or `-(insertion point) - 1` when there is no such level. */
    private fun search(price: Long): Int {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val p = levels[mid]!!.price
            if (p == price) return mid
            val goesAfter = if (bestIsHighest) p < price else p > price
            if (goesAfter) low = mid + 1 else high = mid - 1
        }
        return -(low + 1)
    }

    fun getOrCreate(price: Long): PriceLevel {
        val found = search(price)
        if (found >= 0) return levels[found]!!
        val at = -(found + 1)
        if (size == levels.size) levels = levels.copyOf(size * 2)
        System.arraycopy(levels, at, levels, at + 1, size - at)
        val level = if (pool.isEmpty()) PriceLevel() else pool.removeAt(pool.size - 1)
        level.price = price
        levels[at] = level
        size++
        return level
    }

    /** Removes an empty level and returns it to the pool. */
    fun remove(level: PriceLevel) {
        val at = if (levels[size - 1] === level) size - 1 else search(level.price)
        System.arraycopy(levels, at + 1, levels, at, size - at - 1)
        size--
        levels[size] = null
        level.head = null
        level.tail = null
        level.totalQuantity = 0
        level.orderCount = 0
        pool.add(level)
    }
}

/**
 * A limit order book for one symbol with price-time priority.
 *
 * Not thread-safe by design: one thread owns a book. Steady-state operation allocates nothing,
 * because orders and price levels are pooled and the order index is a primitive-keyed map.
 */
class OrderBook(val symbolId: Int, private val listener: EventListener) {
    private val bids = SideBook(bestIsHighest = true)
    private val asks = SideBook(bestIsHighest = false)
    private val index = LongObjectMap<Order>(1 shl 16)
    private val pool = ArrayList<Order>()

    /** Number of resting orders. */
    val orderCount: Int get() = index.size

    /** Best bid price, or 0 when there are no bids. */
    fun bestBid(): Long = bids.best?.price ?: 0L

    /** Best ask price, or 0 when there are no asks. */
    fun bestAsk(): Long = asks.best?.price ?: 0L

    fun contains(orderId: Long): Boolean = index.get(orderId) != null

    /** Remaining quantity of a resting order, or 0 when it is not in the book. */
    fun remainingQuantity(orderId: Long): Long = index.get(orderId)?.remaining ?: 0L

    /** The best [maxLevels] levels of one side, best first. */
    fun depth(side: Side, maxLevels: Int = Int.MAX_VALUE): List<LevelView> {
        val book = if (side == Side.BUY) bids else asks
        val count = minOf(maxLevels, book.size)
        return List(count) { i ->
            val level = book.levelAt(i)
            LevelView(level.price, level.totalQuantity, level.orderCount)
        }
    }

    fun submit(
        orderId: Long,
        side: Side,
        type: OrderType,
        timeInForce: TimeInForce,
        postOnly: Boolean,
        price: Long,
        quantity: Long,
    ) {
        val reason = validate(orderId, type, timeInForce, postOnly, price, quantity)
        if (reason != null) {
            listener.onRejected(symbolId, orderId, reason)
            return
        }
        val opposite = if (side == Side.BUY) asks else bids
        val isMarket = type == OrderType.MARKET

        if (postOnly) {
            val best = opposite.best
            if (best != null && crosses(side, isMarket, price, best.price)) {
                listener.onRejected(symbolId, orderId, RejectReason.POST_ONLY_WOULD_TRADE)
                return
            }
        }
        if (timeInForce == TimeInForce.FOK && !canFill(opposite, side, isMarket, price, quantity)) {
            listener.onRejected(symbolId, orderId, RejectReason.FOK_NOT_FILLABLE)
            return
        }

        listener.onAccepted(symbolId, orderId)
        var remaining = quantity
        while (remaining > 0) {
            val level = opposite.best ?: break
            if (!crosses(side, isMarket, price, level.price)) break
            var maker = level.head
            while (maker != null && remaining > 0) {
                val fill = minOf(remaining, maker.remaining)
                maker.remaining -= fill
                level.totalQuantity -= fill
                remaining -= fill
                listener.onTrade(symbolId, maker.id, orderId, side, level.price, fill)
                if (maker.remaining == 0L) {
                    val next = maker.next
                    level.unlink(maker)
                    index.remove(maker.id)
                    pool.add(maker)
                    maker = next
                }
            }
            if (level.orderCount == 0) opposite.remove(level)
        }

        if (remaining == 0L) return
        if (!isMarket && timeInForce == TimeInForce.GTC) {
            val order = if (pool.isEmpty()) Order() else pool.removeAt(pool.size - 1)
            order.id = orderId
            order.side = side
            order.remaining = remaining
            (if (side == Side.BUY) bids else asks).getOrCreate(price).append(order)
            index.put(orderId, order)
        } else {
            listener.onCancelled(symbolId, orderId, remaining, CancelReason.EXPIRED)
        }
    }

    fun cancel(orderId: Long) {
        val order = index.remove(orderId)
        if (order == null) {
            listener.onRejected(symbolId, orderId, RejectReason.UNKNOWN_ORDER)
            return
        }
        val remaining = order.remaining
        val level = order.level!!
        level.totalQuantity -= remaining
        level.unlink(order)
        if (level.orderCount == 0) (if (order.side == Side.BUY) bids else asks).remove(level)
        pool.add(order)
        listener.onCancelled(symbolId, orderId, remaining, CancelReason.REQUESTED)
    }

    /** Lowers the remaining quantity of a resting order; it keeps its place in the queue. */
    fun reduce(orderId: Long, newQuantity: Long) {
        val order = index.get(orderId)
        if (order == null) {
            listener.onRejected(symbolId, orderId, RejectReason.UNKNOWN_ORDER)
            return
        }
        if (newQuantity <= 0 || newQuantity >= order.remaining) {
            listener.onRejected(symbolId, orderId, RejectReason.INVALID_QUANTITY)
            return
        }
        order.level!!.totalQuantity -= order.remaining - newQuantity
        order.remaining = newQuantity
        listener.onReduced(symbolId, orderId, newQuantity)
    }

    private fun validate(
        orderId: Long,
        type: OrderType,
        timeInForce: TimeInForce,
        postOnly: Boolean,
        price: Long,
        quantity: Long,
    ): RejectReason? = when {
        orderId <= 0 -> RejectReason.INVALID_ORDER_ID
        quantity <= 0 -> RejectReason.INVALID_QUANTITY
        type == OrderType.LIMIT && price <= 0 -> RejectReason.INVALID_PRICE
        // A market order has no price to rest at, and post-only means "rest or nothing".
        type == OrderType.MARKET && timeInForce == TimeInForce.GTC -> RejectReason.INVALID_TIME_IN_FORCE
        postOnly && (type != OrderType.LIMIT || timeInForce != TimeInForce.GTC) -> RejectReason.INVALID_TIME_IN_FORCE
        index.get(orderId) != null -> RejectReason.DUPLICATE_ORDER_ID
        else -> null
    }

    private fun crosses(takerSide: Side, isMarket: Boolean, limitPrice: Long, levelPrice: Long): Boolean =
        isMarket || (if (takerSide == Side.BUY) levelPrice <= limitPrice else levelPrice >= limitPrice)

    private fun canFill(opposite: SideBook, side: Side, isMarket: Boolean, price: Long, quantity: Long): Boolean {
        var available = 0L
        for (depth in 0 until opposite.size) {
            val level = opposite.levelAt(depth)
            if (!crosses(side, isMarket, price, level.price)) break
            available += level.totalQuantity
            if (available >= quantity) return true
        }
        return false
    }

    /**
     * Walks the whole book and throws if any internal invariant is broken. Slow; for tests.
     */
    fun checkInvariants() {
        var orders = 0
        for (side in Side.entries) {
            val book = if (side == Side.BUY) bids else asks
            var previous = 0L
            for (depth in 0 until book.size) {
                val level = book.levelAt(depth)
                check(level.orderCount > 0) { "empty level ${level.price} left in the book" }
                if (depth > 0) {
                    val worse = if (side == Side.BUY) level.price < previous else level.price > previous
                    check(worse) { "levels out of order at ${level.price}" }
                }
                previous = level.price
                var sum = 0L
                var count = 0
                var order = level.head
                var last: Order? = null
                while (order != null) {
                    check(order.remaining > 0) { "order ${order.id} rests with no quantity" }
                    check(order.level === level && order.side == side) { "order ${order.id} is mislinked" }
                    check(order.prev === last) { "broken queue at order ${order.id}" }
                    check(index.get(order.id) === order) { "order ${order.id} is not indexed" }
                    sum += order.remaining
                    count++
                    last = order
                    order = order.next
                }
                check(last === level.tail) { "wrong tail at ${level.price}" }
                check(sum == level.totalQuantity) { "level ${level.price}: total ${level.totalQuantity}, orders add up to $sum" }
                check(count == level.orderCount) { "level ${level.price}: count ${level.orderCount}, found $count" }
                orders += count
            }
        }
        check(orders == index.size) { "index has ${index.size} orders, book has $orders" }
        val bid = bestBid()
        val ask = bestAsk()
        check(bid == 0L || ask == 0L || bid < ask) { "book is crossed: bid $bid, ask $ask" }
    }
}
