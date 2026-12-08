package io.github.vahid01.matching

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrderBookTest {
    private val events = RecordingListener()
    private val book = OrderBook(0, events)

    private fun limit(
        id: Long,
        side: Side,
        price: Long,
        quantity: Long,
        tif: TimeInForce = TimeInForce.GTC,
        postOnly: Boolean = false,
    ) = book.submit(id, side, OrderType.LIMIT, tif, postOnly, price, quantity)

    private fun market(id: Long, side: Side, quantity: Long, tif: TimeInForce = TimeInForce.IOC) =
        book.submit(id, side, OrderType.MARKET, tif, false, 0, quantity)

    private fun expect(vararg expected: String) {
        assertEquals(expected.toList(), events.drain())
        book.checkInvariants()
    }

    @Test
    fun `a limit order that does not cross rests in the book`() {
        limit(1, Side.BUY, 100, 10)
        expect("accepted 1")
        assertEquals(100, book.bestBid())
        assertEquals(0, book.bestAsk())
        assertEquals(listOf(LevelView(100, 10, 1)), book.depth(Side.BUY))
    }

    @Test
    fun `a crossing order trades at the resting order's price`() {
        limit(1, Side.SELL, 100, 10)
        limit(2, Side.BUY, 105, 10)
        expect("accepted 1", "accepted 2", "trade maker=1 taker=2 BUY 10@100")
        assertEquals(0, book.orderCount)
    }

    @Test
    fun `better prices are filled first`() {
        limit(1, Side.SELL, 102, 10)
        limit(2, Side.SELL, 100, 10)
        limit(3, Side.SELL, 101, 10)
        events.drain()
        limit(4, Side.BUY, 102, 25)
        expect(
            "accepted 4",
            "trade maker=2 taker=4 BUY 10@100",
            "trade maker=3 taker=4 BUY 10@101",
            "trade maker=1 taker=4 BUY 5@102",
        )
        assertEquals(listOf(LevelView(102, 5, 1)), book.depth(Side.SELL))
    }

    @Test
    fun `orders at the same price are filled in arrival order`() {
        limit(1, Side.BUY, 100, 10)
        limit(2, Side.BUY, 100, 10)
        limit(3, Side.BUY, 100, 10)
        events.drain()
        limit(4, Side.SELL, 100, 15)
        expect(
            "accepted 4",
            "trade maker=1 taker=4 SELL 10@100",
            "trade maker=2 taker=4 SELL 5@100",
        )
        assertEquals(listOf(LevelView(100, 15, 2)), book.depth(Side.BUY))
        assertEquals(5, book.remainingQuantity(2))
    }

    @Test
    fun `the unfilled part of a limit order rests at its own price`() {
        limit(1, Side.SELL, 100, 10)
        limit(2, Side.BUY, 101, 30)
        expect("accepted 1", "accepted 2", "trade maker=1 taker=2 BUY 10@100")
        assertEquals(listOf(LevelView(101, 20, 1)), book.depth(Side.BUY))
        assertEquals(0, book.bestAsk())
    }

    @Test
    fun `an IOC order drops whatever it cannot fill`() {
        limit(1, Side.SELL, 100, 10)
        limit(2, Side.BUY, 100, 30, TimeInForce.IOC)
        expect("accepted 1", "accepted 2", "trade maker=1 taker=2 BUY 10@100", "cancelled 2 20 EXPIRED")
        assertEquals(0, book.orderCount)
    }

    @Test
    fun `a FOK order fills completely across levels or not at all`() {
        limit(1, Side.SELL, 100, 10)
        limit(2, Side.SELL, 101, 10)
        events.drain()

        limit(3, Side.BUY, 101, 21, TimeInForce.FOK)
        expect("rejected 3 FOK_NOT_FILLABLE")
        assertEquals(2, book.orderCount)

        limit(4, Side.BUY, 100, 20, TimeInForce.FOK) // enough quantity, but not at this price
        expect("rejected 4 FOK_NOT_FILLABLE")

        limit(5, Side.BUY, 101, 20, TimeInForce.FOK)
        expect("accepted 5", "trade maker=1 taker=5 BUY 10@100", "trade maker=2 taker=5 BUY 10@101")
        assertEquals(0, book.orderCount)
    }

    @Test
    fun `a market order walks the book and never rests`() {
        limit(1, Side.BUY, 100, 10)
        limit(2, Side.BUY, 90, 10)
        events.drain()
        market(3, Side.SELL, 50)
        expect(
            "accepted 3",
            "trade maker=1 taker=3 SELL 10@100",
            "trade maker=2 taker=3 SELL 10@90",
            "cancelled 3 30 EXPIRED",
        )
        assertEquals(0, book.orderCount)
    }

    @Test
    fun `a market order into an empty book expires whole`() {
        market(1, Side.BUY, 5)
        expect("accepted 1", "cancelled 1 5 EXPIRED")
    }

    @Test
    fun `a post-only order is rejected when it would trade and rests when it would not`() {
        limit(1, Side.SELL, 100, 10)
        events.drain()
        limit(2, Side.BUY, 100, 5, postOnly = true)
        expect("rejected 2 POST_ONLY_WOULD_TRADE")
        limit(3, Side.BUY, 99, 5, postOnly = true)
        expect("accepted 3")
        assertEquals(99, book.bestBid())
        assertEquals(10, book.remainingQuantity(1))
    }

    @Test
    fun `cancel removes the order and its empty level`() {
        limit(1, Side.BUY, 100, 10)
        limit(2, Side.BUY, 99, 10)
        limit(3, Side.BUY, 98, 10)
        events.drain()
        book.cancel(2) // a level in the middle of the side
        expect("cancelled 2 10 REQUESTED")
        assertEquals(listOf(100L, 98L), book.depth(Side.BUY).map { it.price })
        book.cancel(1)
        expect("cancelled 1 10 REQUESTED")
        assertEquals(98, book.bestBid())
        book.cancel(1)
        expect("rejected 1 UNKNOWN_ORDER")
    }

    @Test
    fun `cancelling from the middle of a queue keeps the others in order`() {
        limit(1, Side.SELL, 100, 10)
        limit(2, Side.SELL, 100, 10)
        limit(3, Side.SELL, 100, 10)
        book.cancel(2)
        events.drain()
        limit(4, Side.BUY, 100, 20)
        expect("accepted 4", "trade maker=1 taker=4 BUY 10@100", "trade maker=3 taker=4 BUY 10@100")
    }

    @Test
    fun `reduce lowers the quantity and keeps time priority`() {
        limit(1, Side.BUY, 100, 10)
        limit(2, Side.BUY, 100, 10)
        events.drain()
        book.reduce(1, 4)
        expect("reduced 1 4")
        assertEquals(listOf(LevelView(100, 14, 2)), book.depth(Side.BUY))
        limit(3, Side.SELL, 100, 6)
        expect("accepted 3", "trade maker=1 taker=3 SELL 4@100", "trade maker=2 taker=3 SELL 2@100")
    }

    @Test
    fun `reduce cannot raise the quantity or touch an unknown order`() {
        limit(1, Side.BUY, 100, 10)
        events.drain()
        book.reduce(1, 10)
        book.reduce(1, 11)
        book.reduce(1, 0)
        book.reduce(9, 1)
        expect(
            "rejected 1 INVALID_QUANTITY",
            "rejected 1 INVALID_QUANTITY",
            "rejected 1 INVALID_QUANTITY",
            "rejected 9 UNKNOWN_ORDER",
        )
        assertEquals(10, book.remainingQuantity(1))
    }

    @Test
    fun `invalid orders are rejected without touching the book`() {
        limit(1, Side.BUY, 100, 10)
        events.drain()
        limit(1, Side.SELL, 200, 5)
        limit(0, Side.BUY, 100, 5)
        limit(2, Side.BUY, 0, 5)
        limit(3, Side.BUY, 100, 0)
        market(4, Side.BUY, 5, TimeInForce.GTC)
        limit(5, Side.BUY, 100, 5, TimeInForce.IOC, postOnly = true)
        expect(
            "rejected 1 DUPLICATE_ORDER_ID",
            "rejected 0 INVALID_ORDER_ID",
            "rejected 2 INVALID_PRICE",
            "rejected 3 INVALID_QUANTITY",
            "rejected 4 INVALID_TIME_IN_FORCE",
            "rejected 5 INVALID_TIME_IN_FORCE",
        )
        assertEquals(1, book.orderCount)
    }

    @Test
    fun `an order id can be used again once its order has left the book`() {
        limit(1, Side.BUY, 100, 10)
        book.cancel(1)
        events.drain()
        limit(1, Side.SELL, 100, 10)
        expect("accepted 1")
        assertTrue(book.contains(1))
        assertFalse(book.contains(2))
    }

    @Test
    fun `a side with many levels stays sorted through inserts and removals`() {
        // More levels than the side's initial array, inserted in a scattered order.
        val prices = (1L..600L).map { 10_000 + (it * 7919) % 1500 }.distinct()
        prices.forEachIndexed { i, price -> limit(i + 1L, Side.SELL, price, 1) }
        book.checkInvariants()
        assertEquals(prices.sorted(), book.depth(Side.SELL).map { it.price })
        prices.forEachIndexed { i, _ -> if (i % 3 == 0) book.cancel(i + 1L) }
        book.checkInvariants()
        assertEquals(prices.filterIndexed { i, _ -> i % 3 != 0 }.sorted(), book.depth(Side.SELL).map { it.price })
    }
}
