# matching-engine

A limit order book and matching engine in Kotlin: price-time priority, the order types an exchange
needs first, a write-ahead command journal with crash recovery, and a test suite that checks the
engine against an independent reference model.

On one thread it applies about **20 million commands per second** to a single book (about 50 ns
each) on a laptop CPU. How that was measured, and what it does not tell you, is in
[Benchmark](#benchmark).

[![tests](https://github.com/vahid-01/matching-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/vahid-01/matching-engine/actions/workflows/ci.yml)

## What it does

| | |
|---|---|
| Order types | limit, market |
| Time in force | GTC (rest in the book), IOC (fill what you can, drop the rest), FOK (all or nothing) |
| Flags | post-only (rejected if it would take liquidity) |
| Order management | cancel, reduce quantity in place (keeps queue position) |
| Matching | price-time priority; trades execute at the resting order's price |
| Symbols | any number of independent books in one engine |
| Durability | write-ahead command journal with checksums; recovery by replay |
| Threading | single-writer engine thread fed by a bounded queue, with back-pressure |

Prices and quantities are integers (ticks and lots). There is no floating point anywhere in the
engine, so results are exact and identical on every machine.

## Try it

Requires JDK 21. The Gradle wrapper downloads everything else.

```bash
./gradlew installDist
build/install/matching-engine/bin/matching-engine demo
```

```text
> three sellers and two buyers rest in the book
    ...
    book:
      ask  10020  x 100   (1 orders)
      ask  10010  x 80    (2 orders)
      bid  10000  x 40    (1 orders)
      bid   9990  x 80    (1 orders)

> a buyer takes 60 at up to 10010: fills #1 fully, then part of #2 (time priority)
    accepted   #6
    trade      50 @ 10010  maker #1  taker #6 (BUY)
    trade      10 @ 10010  maker #2  taker #6 (BUY)

> an IOC buy for 100 at 10015 fills what is left at 10010 and drops the rest
    accepted   #7
    trade      20 @ 10010  maker #2  taker #7 (BUY)
    cancelled  #7  remaining 80  EXPIRED

> a fill-or-kill sell for 500 cannot be filled in full, so nothing happens
    rejected   #8  FOK_NOT_FILLABLE

> a post-only buy that would trade is rejected instead of taking liquidity
    rejected   #9  POST_ONLY_WOULD_TRADE
```

Other commands:

```bash
matching-engine bench [--commands N] [--symbols N] [--depth N] [--seed N]
matching-engine replay <journal file>
```

## Using it as a library

```kotlin
val engine = MatchingEngine(symbolCount = 1, listener = myListener)

engine.apply(Command.limit(symbolId = 0, orderId = 1, side = Side.SELL, price = 10_010, quantity = 50))
engine.apply(Command.limit(0, 2, Side.BUY, 10_010, 20, TimeInForce.IOC))
engine.apply(Command.cancel(0, 1))
```

`EventListener` receives `onAccepted`, `onRejected`, `onTrade`, `onCancelled` and `onReduced`.
To run the engine on its own thread with a journal:

```kotlin
val engine = MatchingEngine(symbolCount = 8, listener = myListener)
val journal = Journal.recover(Path.of("commands.journal"), engine) // replays what is already there
EngineRunner(engine, journal).use { runner ->
    runner.submit(command) // from any thread; blocks when the queue is full
}
```

## Design

### The engine is a deterministic state machine

It has no clock, no randomness and no threads of its own. The same commands always produce the
same books and the same events, in the same order. Three things follow from that:

- **Recovery is replay.** The journal stores commands, not state. After a crash, replaying it
  rebuilds exactly what was there. No snapshot format to keep in sync with the code.
- **Tests can compare whole runs.** `EventDigest` folds every event into a 64-bit hash; two runs
  with the same digest did the same thing.
- **Bugs reproduce.** A journal from production is a complete test case.

### Order book layout

```text
OrderBook
 ├─ bids: sorted array of price levels, best price LAST
 ├─ asks: sorted array of price levels, best price LAST
 │        └─ PriceLevel: total quantity, order count, doubly linked queue of orders (oldest first)
 └─ index: order id -> Order   (open-addressing map with primitive long keys)
```

- **Best price at the end of the array.** Matching only reads the last element; removing an
  exhausted level is a decrement. New levels and cancels mostly land near the best price, so the
  usual insert or removal moves a few array slots that are already in cache.
- **Intrusive linked queue per level.** Cancel and reduce are O(1) once the order is found, and
  the order is found by one hash lookup.
- **No allocation in steady state.** Orders and levels are pooled. The order index is a
  hand-written `long`-keyed hash map, because `HashMap<Long, Order>` would box a `Long` on every
  lookup. It uses linear probing with backward-shift deletion, so there are no tombstones and
  lookups stay short however many orders come and go.

### Journal

Fixed 48-byte records: sequence number, the command's fields, and a CRC-32. Commands are written
before they are applied.

On recovery:

- a short or damaged record **at the very end** is what a crash in the middle of a write leaves
  behind; it is cut off and the journal continues from there;
- damage **anywhere else**, or a gap in the sequence numbers, is an error. The engine refuses to
  start from a journal it cannot trust rather than silently dropping orders.

`JournalWriter.flush()` hands records to the operating system; with `forceOnFlush = true` it also
waits for the disk. The first survives a process crash, the second also survives power loss, at a
large cost in throughput. Which one you want is a business decision, so it is a parameter.

### Threading

One thread owns the engine. `EngineRunner` puts a bounded queue in front of it: any number of
threads submit, the engine thread drains a batch, journals the whole batch, then applies it. A full
queue blocks the senders. There are no locks around the books because nothing else touches them.

## Tests

```bash
./gradlew test
```

27 tests in three groups:

| Group | What it checks |
|---|---|
| `OrderBookTest` (17) | Each rule on its own: price priority, time priority, partial fills, IOC, FOK across levels, market orders, post-only, cancel, reduce, validation. |
| `RandomizedModelTest` (2) | 200,000 random commands, compared event by event against a second, deliberately naive matcher that shares no code with the engine. Plus a conservation check: every lot submitted is traded, cancelled, or still resting. |
| `JournalAndRunnerTest` (8) | Journal round trip; replay gives the same digest and the same books; a torn last record is recovered; damage in the middle is an error; four producer threads through `EngineRunner` and back out of the journal; the hash map against `java.util.HashMap`, including probe runs that wrap around the table. |

The random flow is hostile on purpose: an 11-tick price band so most orders interact, reused order
ids, cancels aimed at orders that are gone or never existed, zero quantities and prices.

To confirm the suite can fail, I broke the engine on purpose in three ways (a buy that does not
match at its own limit price, a reduce that corrupts the queue, a hash-map deletion that ignores
wrap-around). Each one turned the suite red.

## Benchmark

```bash
matching-engine bench
matching-engine bench --symbols 16 --depth 5000
```

Measured on an Intel Core i7-14650HX laptop, Windows 10, OpenJDK 21, 1 GB heap, one thread.
5 million generated commands, after five warm-up passes; throughput is the median of five runs.

| Setup | Throughput | Per command |
|---|---|---|
| 1 book, ~10,000 resting orders | 20.5 M commands/s | 49 ns |
| 16 books, ~5,000 resting orders each | 11.2 M commands/s | 90 ns |
| 1 book, with the journal (flush to OS every 1,024 commands, no fsync) | 11.9 M commands/s | 84 ns |
| 16 books, with the journal | 6.2 M commands/s | 162 ns |

The generated flow is 57% GTC limit orders, 7% IOC limit orders, 4% market orders and 32% cancels,
around a slowly moving mid price. 5 million commands produce 1.6 million trades. The seed is
fixed, so the run is reproducible and prints the same event digest every time. Throughput moves
by about 10% between runs on this machine (19 to 23 M commands/s for the first row).

What these numbers are not:

- **Not an end-to-end latency.** This is the matching core in-process. A real exchange adds a
  network gateway, risk checks, and market-data publishing; those dominate.
- **Not a real order flow.** The flow is synthetic. Real flow has bursts and much deeper books
  far from the touch.
- **Not a latency distribution.** The timer on this machine steps in 100 ns, which is twice the
  average cost of a command, so percentiles below 100 ns cannot be resolved. What the benchmark
  can say: p99 is at most 200 ns, p99.9 at most 300 ns, p99.99 about 2.5 µs, and the worst single
  command in a 5-million run was 73 µs (most likely a GC pause or the OS scheduler).
- **Not tuned.** Default G1 collector, no thread pinning, a laptop on Windows.

## Not implemented

Things a production matching engine needs that this project leaves out, on purpose:

- accounts, balances and pre-trade risk checks
- self-trade prevention (it needs account ids)
- stop orders, iceberg orders, auctions, trading halts
- tick-size and lot-size rules per symbol
- journal rotation and snapshots (replay time grows with the journal)
- a network protocol (FIX, WebSocket, gRPC) and market-data output
- replication to a standby engine

## Related

[crypto-market-data-pipeline](https://github.com/vahid-01/crypto-market-data-pipeline) is the
other half of the picture: it consumes real exchange order-book feeds, publishes them through
Kafka, and serves them over gRPC.

## License

MIT
