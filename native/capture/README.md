# Android capture ownership candidate

Standalone parity gate, **not linked into the app**. The current service still
runs exactly one Kotlin queue. This Rust implementation is intended to replace
its ownership decisions, not run beside it in production.

## Ownership contract

- One handle per immutable input epoch. Keep the pointer in trusted native glue,
  not a Java-visible integer. Serialize every operation and lifetime transition
  under the same lock. Epoch checks reject late callbacks to a live owner;
  they cannot validate a dangling address. Do not retain a lock across a
  blocking microphone read, disk write, Android callback or other external code.
- The caller retains the original destination, timestamps, admission identity
  and format for each sequence. Validate byte limits, alignment, generation
  and backing storage **before** ACK. A positive accepted ACK gives a staging
  decision and offset. Under the same lock, copy from direct buffer offset zero
  to the existing writer scratch when idle, else to the wrapping FIFO.
  Before releasing the lock after TRANSFER, copy a non-staged packet to
  scratch. The sink owns those bytes until DONE, including on exception.
  No service should dispatch the above with five separate test JNI calls:
  coalesce POLL + TRANSFER and move storage inside Rust at integration.
- The ring charges idle staged packets until TRANSFER, regardless of when the
  writer is scheduled. Capacity, byte high water and descriptor exhaustion
  therefore follow the original Kotlin queue. The Rust state stores up to
  514 metadata slots and 68 fences in one allocation. It allocates **no PCM**.
- Failed native reads still require ACK(0). On the 250th consecutive zero
  read, publish the input failure before the final ACK(0). Forced release
  holds full fences until END_RELEASE. STOP drops an outstanding read;
  generic teardown permits it. A writer failure discards queued packets but
  does not silently acknowledge a reader or writer. Finish all fences and
  drain before close; reopen with a fresh epoch, never reset in place.
- Keep Android AudioRecord blocking reads, 8/40/1000 ms cadence, service and
  foreground permissions, 20 ms retry, stop deadlines and capture-driven
  1 Hz durability schedule outside this synchronous state machine.

## Reproduce

Linux with a JDK 21 JAVA_HOME, Kotlin/JVM (tested 2.4), C compiler and
rustup nightly-2025-09-18 installed. No third-party crates or SDK required.

    native/capture/tests/replay.sh
    REVERB_BASELINE=142bae7 native/capture/tests/replay.sh

The host-only C bridge is intentionally serialized, single-instance and
test-only. Each trace row contains epoch, operation, a, b and the thirteen
Kotlin oracle values described in capture.h. The replay checks Rust responses
after every step and separately checks byte identity using the offsets and
staging decisions. Timing output is a host boundary microbenchmark, not
comparable recorder throughput: Kotlin copies a tiny payload; the JNI test
only moves metadata and exports debug status.

Before replacing Kotlin, qualify real Android lock/retirement interleavings,
partial reads, file durability and screen-off behavior. Run Android reliability
selectors capture_frame_identity, capture_settings_drain,
capture_teardown_identity, capture_prepared_storage_memory,
capture_preview_concurrency and the process-death recovery pair.
After cutover keep the Kotlin implementation solely as a test oracle.
