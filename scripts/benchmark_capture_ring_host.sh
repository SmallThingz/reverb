#!/bin/bash
# JVM copy-path microbenchmark only. No AudioRecord, storage, power or scheduling simulation.
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
echo "Raw results: $out"
src=app/src/main/java/app/smallthingz/reverb
git show "${REVERB_BASELINE:-a06330718d302cffedf1ec0bdd0fda8529e6e378}:$src/CapturePcmRing.kt" > "$out/Base.kt"
cat > "$out/Bench.kt" <<'KT'
package app.smallthingz.reverb

import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.zip.CRC32

fun main() {
    val clock = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().threadId()
    check(clock.isCurrentThreadCpuTimeSupported && clock.isThreadAllocatedMemorySupported)
    for ((rate, channels, width, cadence) in listOf(listOf(44100,1,2,8),listOf(44100,1,2,1000),
        listOf(48000,2,2,1000),listOf(96000,2,4,1000))) {
        val budget = CapturePcmBudget.forFormat(rate, channels, width)
        val size = rate * cadence / 1000 * budget.frameBytes
        val q = CapturePcmRing(budget)
        val source = ByteBuffer.allocateDirect(size)
        val identity = CaptureReadIdentity(1,2,3,0,rate,channels,width,2,0)
        val data = ByteArray(size) { (it * 47 + it / 93).toByte() }
        source.put(data)
        // BASE_SCRATCH
        val crc = CRC32()
        repeat(8) { trial ->
            val count = 256 * 1024 * 1024 / size
            var checksum = 0L
            val before = clock.getThreadAllocatedBytes(id)
            val start = clock.currentThreadCpuTime
            repeat(count) { i ->
                source.put(i % size, i.toByte())
                val lease = checkNotNull(q.reserve(identity, size))
                check(q.complete(lease, source, size, 4, null, 5))
                val packet = checkNotNull(q.poll())
                val bytes = q.transferToWriter(packet)
                checksum += bytes[i % size]
                if (i == count - 1) crc.update(bytes, 0, size)
                q.completePacket(packet)
            }
            val ns = (clock.currentThreadCpuTime - start) / count
            val allocated = (clock.getThreadAllocatedBytes(id) - before) / count
            check(q.isDrained())
            if (trial >= 3) println("$size $trial $ns $allocated $checksum ${crc.value}")
        }
    }
}
KT
if grep -q 'transferToWriter(packet: Packet, target:' "$out/Base.kt"; then
    sed -e 's@// BASE_SCRATCH@val scratch = ByteArray(size)@' \
        -e 's/val bytes = q.transferToWriter(packet)/q.transferToWriter(packet, scratch); val bytes = scratch/' \
        "$out/Bench.kt" > "$out/Before.kt"
else
    cp "$out/Bench.kt" "$out/Before.kt"
fi
sed -i -e 's/q.poll()/q.takeForWriter(Long.MAX_VALUE)/' \
    -e 's/q.transferToWriter(packet)/q.writerBytes(packet)/' "$out/Bench.kt"
scripts/build-host-jni.sh "$out"
export LD_LIBRARY_PATH="$out${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
"${KOTLINC:-kotlinc}" "$src"/{CaptureReadIdentity,CaptureControlMailbox}.kt "$out"/{Base,Before}.kt -d "$out/base"
"${KOTLINC:-kotlinc}" "$src"/{CaptureReadIdentity,CaptureControlMailbox,CapturePcmRing}.kt "$out/Bench.kt" -d "$out/new"
"${KOTLIN:-kotlin}" -cp "$out/base" app.smallthingz.reverb.BeforeKt > "$out/baseline.txt"
"${KOTLIN:-kotlin}" -cp "$out/new" app.smallthingz.reverb.BenchKt > "$out/current.txt"
cd "$out"
diff <(cut -d' ' -f1,2,5,6 baseline.txt) <(cut -d' ' -f1,2,5,6 current.txt)
python3 - <<'PY'
from statistics import median
for name in ('baseline', 'current'):
    rows = [list(map(int, row.split())) for row in open(name+'.txt')]
    for size in sorted({r[0] for r in rows}):
        cpu, alloc = (median(r[i] for r in rows if r[0]==size) for i in (2,3))
        print(f'{name}: {size} PCM bytes, median {cpu} thread ns, {alloc} allocated bytes per packet')
PY
