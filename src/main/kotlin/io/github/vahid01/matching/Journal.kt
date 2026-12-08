package io.github.vahid01.matching

import java.io.BufferedInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32

/**
 * Append-only command journal.
 *
 * Every command is written before it is applied. Because the engine is deterministic, replaying
 * the journal after a crash rebuilds exactly the state the engine had, with no snapshot needed.
 *
 * Record layout, 48 bytes, big-endian:
 *
 * ```
 *  0  sequence     int64   1, 2, 3, ... with no gaps
 *  8  kind         int8    CommandKind ordinal
 *  9  side         int8
 * 10  order type   int8
 * 11  time in force int8
 * 12  post only    int8
 * 13  (padding)    3 bytes
 * 16  symbol id    int32
 * 20  order id     int64
 * 28  price        int64
 * 36  quantity     int64
 * 44  crc32        int32   over bytes 0..43
 * ```
 */
object Journal {
    const val RECORD_BYTES = 48
    private const val BODY_BYTES = 44

    private val kinds = CommandKind.entries
    private val sides = Side.entries
    private val types = OrderType.entries
    private val timesInForce = TimeInForce.entries

    class CorruptJournalException(message: String) : IOException(message)

    /** [records] good records were read; [validBytes] is where the next record should be written. */
    data class ReadResult(val records: Long, val validBytes: Long, val tornBytes: Long)

    internal fun encode(sequence: Long, command: Command, target: ByteBuffer, crc: CRC32) {
        val start = target.position()
        target.putLong(sequence)
        target.put(command.kind.ordinal.toByte())
        target.put(command.side.ordinal.toByte())
        target.put(command.type.ordinal.toByte())
        target.put(command.timeInForce.ordinal.toByte())
        target.put(if (command.postOnly) 1 else 0)
        target.put(0).put(0).put(0)
        target.putInt(command.symbolId)
        target.putLong(command.orderId)
        target.putLong(command.price)
        target.putLong(command.quantity)
        crc.reset()
        crc.update(target.array(), target.arrayOffset() + start, BODY_BYTES)
        target.putInt(crc.value.toInt())
    }

    /**
     * Reads every complete, valid record in order.
     *
     * A short or damaged record at the very end is what a crash in the middle of a write leaves
     * behind; it is reported as [ReadResult.tornBytes] and otherwise ignored. Damage anywhere
     * else, or a gap in the sequence, means the file cannot be trusted and throws.
     */
    fun read(path: Path, handler: (sequence: Long, command: Command) -> Unit): ReadResult {
        val fileSize = Files.size(path)
        val record = ByteArray(RECORD_BYTES)
        val view = ByteBuffer.wrap(record)
        val crc = CRC32()
        var records = 0L
        BufferedInputStream(Files.newInputStream(path), 1 shl 16).use { input ->
            while (true) {
                val offset = records * RECORD_BYTES
                val read = input.readNBytes(record, 0, RECORD_BYTES)
                if (read < RECORD_BYTES) break
                crc.reset()
                crc.update(record, 0, BODY_BYTES)
                val isLast = offset + RECORD_BYTES + RECORD_BYTES > fileSize
                if (crc.value.toInt() != view.getInt(BODY_BYTES)) {
                    if (isLast) break
                    throw CorruptJournalException("bad checksum in record ${records + 1} at byte $offset")
                }
                val sequence = view.getLong(0)
                if (sequence != records + 1) {
                    throw CorruptJournalException("expected sequence ${records + 1} at byte $offset, found $sequence")
                }
                handler(sequence, decode(view))
                records++
            }
        }
        val validBytes = records * RECORD_BYTES
        return ReadResult(records, validBytes, fileSize - validBytes)
    }

    private fun decode(view: ByteBuffer): Command = Command(
        kind = kinds[view.get(8).toInt()],
        side = sides[view.get(9).toInt()],
        type = types[view.get(10).toInt()],
        timeInForce = timesInForce[view.get(11).toInt()],
        postOnly = view.get(12).toInt() != 0,
        symbolId = view.getInt(16),
        orderId = view.getLong(20),
        price = view.getLong(28),
        quantity = view.getLong(36),
    )

    /**
     * Rebuilds [engine] from the journal at [path] and returns a writer that continues it.
     * A torn record at the end is cut off first. A missing file is an empty journal.
     */
    fun recover(path: Path, engine: MatchingEngine, forceOnFlush: Boolean = false): JournalWriter {
        if (!Files.exists(path)) return JournalWriter(path, 1, forceOnFlush)
        val result = read(path) { _, command -> engine.apply(command) }
        if (result.tornBytes > 0) {
            FileChannel.open(path, StandardOpenOption.WRITE).use { it.truncate(result.validBytes) }
        }
        return JournalWriter(path, result.records + 1, forceOnFlush)
    }
}

/**
 * Appends commands to a journal file. Records are buffered; [flush] hands them to the operating
 * system and, with [forceOnFlush], also waits until they are on the disk.
 */
class JournalWriter(
    path: Path,
    firstSequence: Long = 1,
    private val forceOnFlush: Boolean = false,
) : AutoCloseable {
    private val channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
    private val buffer = ByteBuffer.allocate(Journal.RECORD_BYTES * 4096)
    private val crc = CRC32()

    /** Sequence number the next appended command will get. */
    var nextSequence: Long = firstSequence
        private set

    fun append(command: Command): Long {
        if (buffer.remaining() < Journal.RECORD_BYTES) write()
        val sequence = nextSequence++
        Journal.encode(sequence, command, buffer, crc)
        return sequence
    }

    fun flush() {
        write()
        if (forceOnFlush) channel.force(false)
    }

    private fun write() {
        buffer.flip()
        while (buffer.hasRemaining()) channel.write(buffer)
        buffer.clear()
    }

    override fun close() {
        flush()
        channel.close()
    }
}
