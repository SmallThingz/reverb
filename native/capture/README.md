# Android capture ownership

The app links `ring.rs` into the Rust shuttle. The standalone C API in
`capture.h` is a test harness, not a second queue in the service.

## Ownership contract

- Each input has a private direct buffer containing the Rust state and a
  native-endian reply. The active reader and fences keep it live through a
  late return. A lease alone cannot retain a retired ring or its PCM. No
  native address, JNI reference or PCM pointer is retained. The ring monitor serializes every operation, including
  copies and reference-slot updates, but never a blocking microphone read,
  writer callback or Android lifecycle transition.
- Rust owns FIFO admission, sequence ordering, byte and descriptor accounting,
  scratch ownership, zero-read policy, fence cutovers, forced release and
  terminal state. Up to 514 queued descriptors and 68 fences fit in under 4 KiB.
  Descriptors store a 20-bit length and the gap from the previous accepted
  sequence (at most 249 empty reads before a successful read). The front
  stores the full sequence and logical byte start.
- The VM retains capture identity and timestamps on the original lease. ACK
  stages idle reads directly into the existing writer scratch, otherwise
  into the wrapping byte FIFO. Every supported Android format preallocates
  four background-read pages and a separate writer scratch. Rust can grant
  an aligned, full-page backlog packet exclusively to the writer. TAKE then
  exchanges that page with free scratch under the ring monitor, without a
  second PCM copy. Smaller or unaligned reads use up to two slices from the
  Rust transfer plan; nonstandard budgets use one circular page. Only DONE
  releases scratch, even if the sink throws. No PCM array may be borrowed
  beyond the callback. Split operations remain for ownership-boundary tests.
- Failed reads still require ACK(0). On the 250th consecutive zero read,
  publish the input failure before the final ACK(0). Forced release holds
  full fences until END_RELEASE. STOP drops an outstanding read; generic
  teardown permits it. A writer failure discards queued packets but cannot
  silently acknowledge a reader or writer.
- The input epoch owns read-post claims, the first-read control barrier,
  the 20 ms empty retry, forced retirement, one-shot failure delivery and
  processed frames. Only a successful callback credits frames at DONE.
  Android owns Handler dispatch, AudioRecord, foreground permissions and
  clocks. Neither a callback nor an Android post runs under the ring lock.

## Control mailbox

One service-lifetime Rust mailbox keeps all 68 slots in acceptance order,
including claimed and running commands. A normal command cannot consume a
Stop, drain, emergency or terminal reservation. On a dispatch failure only
waiting and claimed slots become rejectable; rejection follows the same FIFO
without constructing a list. The VM binds callback references to slots under
the existing mailbox monitor. Its fence factory may acquire the ring monitor;
neither Rust owner invokes a callback. A single writer
post covers all wakes until entry; failure revokes that post and grants only
one cleanup owner. An empty mailbox skips the ticket search.

A normal positive read has four Rust transitions: reserve, publish with
writer/read post grants, enter writer with TAKE, and settle. The paired steps
take the mailbox monitor before the ring monitor. A pending control or a
missing packet leaves the writer grant intact for regular fence dispatch.
The split queue entry points still support recovery and boundary tests.

A started-service lifetime can span both a command and a later completion.
Rust tracks the live count and close gate separately from the mailbox slots.
Each completion carries its own phase. A worker can claim initial execution
or rejection under the ticket monitor alone; settlement takes the ledger
lock before the ticket monitor. A stale command cannot release a later one.
UI delivery is independent: retiring a receiver preserves one eventual
fallback. Both accepted and undelivered terminals unlink the receiver.

## Reproduce

Linux with a JDK 21 JAVA_HOME, Kotlin/JVM (tested 2.4), C compiler and
rustup nightly-2025-09-18 installed. No SDK required for these checks:

    native/capture/tests/replay.sh
    REVERB_BASELINE=a063307 native/capture/tests/replay.sh
    bash scripts/reader-owner/check.sh
    bash scripts/benchmark_capture_ring_host.sh

Compare both trace hashes. The first checks production JNI against the
standalone state machine; the second uses the pre-cutover Kotlin queue as
an independent oracle. The replay checks replies after every transition
and byte identity using the staging and offset decisions. The host benchmark
compares full packet handoffs, not Android recorder throughput, RAM or power.
Run CaptureRingOwnershipTest for concurrent producer/consumer wrap, forced
release and late callback coverage. Device qualification still requires
the capture reliability selectors and screen-off tests.


In the isolated Android reliability APK, `capture_ingest_benchmark` exercises
the real Handler pump at four fixed payload sizes, with read/writer thread
CPU, copy identity and clock calibration. `capture_ingest_costs` separately
times empty polls, drained flags, direct-to-array copies and the *split* queue
API. Both selectors use synthetic PCM and write app-private JSON. Neither
selector opens a microphone. Do not sum/subtract microkernel medians to infer
the cost of a concurrent handoff or treat saturated runs as battery tests.
