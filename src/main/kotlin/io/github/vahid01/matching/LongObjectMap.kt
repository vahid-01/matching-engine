package io.github.vahid01.matching

/**
 * Open-addressing hash map from a non-zero `long` to an object.
 *
 * It exists so that the order index does not box a `Long` on every lookup, the way
 * `HashMap<Long, V>` does. Linear probing, and removal by backward shift, so there are no
 * tombstones and lookups stay short however many orders come and go.
 */
internal class LongObjectMap<V : Any>(initialCapacity: Int = 1024) {
    private var keys: LongArray
    private var values: Array<Any?>
    private var mask: Int
    private var growAt: Int

    var size: Int = 0
        private set

    init {
        var capacity = 16
        while (capacity < initialCapacity * 2) capacity = capacity shl 1
        keys = LongArray(capacity)
        values = arrayOfNulls(capacity)
        mask = capacity - 1
        growAt = capacity / 2
    }

    private fun home(key: Long): Int {
        val h = key * -0x61c8864680b583ebL // 2^64 / golden ratio: spreads sequential ids
        return (h xor (h ushr 32)).toInt() and mask
    }

    @Suppress("UNCHECKED_CAST")
    fun get(key: Long): V? {
        var i = home(key)
        while (true) {
            val k = keys[i]
            if (k == key) return values[i] as V
            if (k == 0L) return null
            i = (i + 1) and mask
        }
    }

    /** Adds or replaces. [key] must not be zero: zero marks an empty slot. */
    fun put(key: Long, value: V) {
        require(key != 0L) { "key must not be zero" }
        if (size >= growAt) grow()
        var i = home(key)
        while (true) {
            val k = keys[i]
            if (k == 0L) {
                keys[i] = key
                values[i] = value
                size++
                return
            }
            if (k == key) {
                values[i] = value
                return
            }
            i = (i + 1) and mask
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun remove(key: Long): V? {
        var i = home(key)
        while (true) {
            val k = keys[i]
            if (k == 0L) return null
            if (k == key) break
            i = (i + 1) and mask
        }
        val removed = values[i] as V
        // Backward shift: pull later entries of the same probe run into the hole.
        var j = i
        while (true) {
            j = (j + 1) and mask
            val k = keys[j]
            if (k == 0L) break
            val h = home(k)
            // An entry may stay where it is only if its home lies cyclically in (i, j].
            val staysPut = if (i <= j) (h > i && h <= j) else (h > i || h <= j)
            if (staysPut) continue
            keys[i] = k
            values[i] = values[j]
            i = j
        }
        keys[i] = 0L
        values[i] = null
        size--
        return removed
    }

    @Suppress("UNCHECKED_CAST")
    private fun grow() {
        val oldKeys = keys
        val oldValues = values
        val capacity = oldKeys.size shl 1
        keys = LongArray(capacity)
        values = arrayOfNulls(capacity)
        mask = capacity - 1
        growAt = capacity / 2
        size = 0
        for (i in oldKeys.indices) {
            if (oldKeys[i] != 0L) put(oldKeys[i], oldValues[i] as V)
        }
    }
}
