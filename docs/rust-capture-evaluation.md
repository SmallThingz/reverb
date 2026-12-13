# Capture boundary decision: keep one-copy Kotlin for now

Do not ship either per-packet JNI prototype. Combining writer claim and
transfer cuts the crossing count from five to four, but still costs over
twice as much on short reads. One-second batches show no consistent gain.
Revisit when the native owner can also consume PCM rather than returning
each packet to a JVM writer. Keep blocking reads, admission epochs, stop
fences, and capture-driven durability independent of that choice.

## Idle handoff, median thread CPU nanoseconds per packet

| PCM bytes | One-copy Kotlin | Five JNI calls | Four JNI calls | Final batch CRC32 |
| ---: | ---: | ---: | ---: | ---: |
| 704 | 63 | 256 | 136 | 3991948318 |
| 88,200 | 1,670 | 1,843 | 1,739 | 2274135536 |
| 192,000 | 3,600 | 3,821 | 3,701 | 2115231771 |
| 768,000 | 17,231 | 17,337 | 17,031 | 660010660 |

The five-call route uses native metadata and JVM payload staging. The
four-call route owns FIFO storage in Rust: reserve, acknowledge and stage,
claim and transfer, then finish. Each route copies idle PCM once from a
direct input to writer scratch. Timings include packet ownership, payload
movement and checking a changing byte. Each trial also compared the entire
last batch byte-for-byte outside timing. Median of five JVM medians, each
with three warmups and seven timed trials in alternating order.

## Reproduction outside the shipping tree

Use a disposable checkout of Reverb 142bae7 with the one-copy patch
(reverb-capture.patch, SHA-256
e9b9d0d343cacc912fa2f8a72db7217e5e5173d81e60e6dc000833e3d242497c).
Apply the separate evaluation artifact reverb-capture-eval-combined.patch
(SHA-256 54d09042e5bfc7bc4336dd3cec7dfc37be46b37fa171211b6918c198302c4605).
Linux x86_64, JAVA_HOME set to JDK 21, Kotlin/JVM 2.4, GCC 14.2,
rustup nightly-2025-09-18, frozen release build.

    for i in 1 2 3 4 5; do native/capture/tests/replay.sh; done
    REVERB_BASELINE=142bae7 native/capture/tests/replay.sh

The second command checks the original two-copy oracle, not the timing
baseline above. Both Kotlin versions matched all 9,495 metadata transitions
(trace SHA-256 f1015b99001291598033fbefdcf21e84acf0a53f308869340b516478ebcc279c).
Separate PCM checks covered FIFO wrap and exhaustion with an active writer,
stale epochs, partial reads, stop and failures. A JVM -Xcheck:jni rerun
matched the trace. Test bridges linked for all five Android ABIs. No APK
or device run: this does not measure AudioRecord, persistence, scheduling,
screen-off CPU, wakeups, battery, or Android memory use.
