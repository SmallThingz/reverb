package app.smallthingz.reverb

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** Lanes are exclusive through a batch, including stolen groups. Return detached results:
 * the next read can reuse its lane's scratch before ordered consumption starts. */
internal fun <I, O> forEachOrderedStartupRead(
    inputs: Array<I>,
    parallelism: Int,
    batchSize: Int = 256,
    read: (input: I, lane: Int) -> O,
    consume: (O) -> Unit,
) {
    require(parallelism in 1..4 && batchSize > 0)
    if (parallelism == 1 || inputs.size < batchSize) {
        inputs.forEach { consume(read(it, 0)) }
        return
    }
    val executor = Executors.newFixedThreadPool(parallelism - 1) { task ->
        Thread(task, "ReverbHistoryRead").apply { isDaemon = true }
    }
    try {
        // The owner joins every submitted reader and consumes the batch before reuse.
        val results = arrayOfNulls<Any?>(batchSize)
        val pending = ArrayList<Future<*>>(parallelism - 1)
        val next = AtomicInteger()
        var start = 0
        while (start < inputs.size) {
            val count = minOf(batchSize, inputs.size - start)
            val batchStart = start
            next.set(parallelism)
            fun readPartition(partition: Int) {
                if (partition < count) results[partition] = read(inputs[batchStart + partition], partition)
                // Small shared groups let fast cores help slower cores without one task per file.
                while (true) {
                    val first = next.getAndAdd(8)
                    if (first >= count) break
                    for (index in first until minOf(first + 8, count)) {
                        results[index] = read(inputs[batchStart + index], partition)
                    }
                }
            }
            var failure: Throwable? = null
            fun failed(error: Throwable) {
                val primary = failure
                if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
            }
            try {
                for (partition in 1 until parallelism) pending += executor.submit { readPartition(partition) }
                readPartition(0)
            } catch (error: Throwable) {
                failed(error)
            }
            var interrupted = false
            for (future in pending) {
                while (true) {
                    try {
                        future.get()
                        break
                    } catch (error: InterruptedException) {
                        // Do not abandon readers behind teardown or start mutating their paths.
                        interrupted = true
                        failed(error)
                    } catch (error: ExecutionException) {
                        failed(error.cause ?: error)
                        break
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            failure?.let { throw it }
            pending.clear()
            for (i in 0 until count) {
                @Suppress("UNCHECKED_CAST")
                consume(results[i] as O)
                results[i] = null
            }
            start += count
        }
    } finally {
        // Every submitted read has reached terminal before the consumer or an error can escape.
        executor.shutdown()
    }
}
