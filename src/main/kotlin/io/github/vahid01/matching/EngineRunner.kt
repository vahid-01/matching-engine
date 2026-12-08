package io.github.vahid01.matching

import java.util.concurrent.ArrayBlockingQueue

/**
 * Runs a [MatchingEngine] on its own thread, fed from a bounded queue.
 *
 * Any number of threads may call [submit]; the single engine thread gives the commands one total
 * order, writes them to the journal, and only then applies them. When the queue is full, [submit]
 * blocks, which pushes back on whoever is sending instead of growing memory without limit.
 *
 * Listener callbacks run on the engine thread.
 */
class EngineRunner(
    private val engine: MatchingEngine,
    private val journal: JournalWriter? = null,
    queueCapacity: Int = 1 shl 16,
) : AutoCloseable {
    private val queue = ArrayBlockingQueue<Command>(queueCapacity)
    private val thread = Thread(::run, "matching-engine")

    @Volatile
    private var failure: Throwable? = null

    @Volatile
    private var closed = false

    /** Commands applied so far. Updated by the engine thread after each batch. */
    @Volatile
    var applied = 0L
        private set

    init {
        thread.start()
    }

    fun submit(command: Command) {
        check(!closed) { "runner is closed" }
        failure?.let { throw IllegalStateException("engine thread failed", it) }
        queue.put(command)
    }

    private fun run() {
        val batch = ArrayList<Command>(MAX_BATCH)
        try {
            var running = true
            while (running) {
                batch.add(queue.take())
                queue.drainTo(batch, MAX_BATCH - 1)
                var count = batch.size
                for (i in 0 until count) {
                    if (batch[i] === STOP) {
                        count = i
                        running = false
                        break
                    }
                }
                // Write-ahead: the whole batch reaches the journal before any of it is applied.
                if (journal != null) {
                    for (i in 0 until count) journal.append(batch[i])
                    journal.flush()
                }
                for (i in 0 until count) engine.apply(batch[i])
                applied += count
                batch.clear()
            }
        } catch (t: Throwable) {
            failure = t
        }
    }

    /** Stops accepting commands, lets the engine finish what is queued, and closes the journal. */
    override fun close() {
        if (closed) return
        closed = true
        if (thread.isAlive) {
            // If the engine thread died, nothing drains the queue; do not wait on it forever.
            while (!queue.offer(STOP, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (!thread.isAlive) break
            }
            thread.join()
        }
        journal?.close()
        failure?.let { throw IllegalStateException("engine thread failed", it) }
    }

    private companion object {
        const val MAX_BATCH = 1024
        val STOP = Command(CommandKind.CANCEL, -1, -1)
    }
}
