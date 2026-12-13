# Display analyzer parity probe

The standalone Rust analyzer has no heap allocations and consumes a borrowed PCM
slice. It is **not** selected by the production Android app. It does not alter
recording or improve the background path. The existing Kotlin analyzer remains
the oracle until device qualification.

On Linux x86-64 with Rust 1.90+, a JDK and Kotlin 2.x:

    scripts/visualization/check.sh

The Kotlin oracle compiles the actual AudioVisualizationAnalyzer.kt with minimal
host-only DTOs, generates deterministic synthetic PCM and expected outputs, and
replays the 8 ms subset after warm-up. The Rust runner checks the raw bits of
the activity value and all eight shape bins for **every** fixture. Cases include
short and incomplete frames, nonzero offsets, 8-bit/16-bit/float, nonfinite
floats, silence, stationary noise, transients, tones, phase opposition, channel
changes, unsupported-channel fallback, rate changes, reset and long reads.
JVM and Rust thread CPU results exclude Android, JNI, hardware input and rendering;
differences include the Kotlin frame and array creation. Compare medians, not
single samples. The shell also compiles the Rust module in a no_std wrapper.

## Integration contract

* Place the module under the same existing native library as the other Rust
  logic. Link libm. Do not add another library load or a second PCM queue.
* Admit a batch only after the current registration, command and epoch checks
  in ReverbService.publishVisualization. Keep analyzer state exclusively on
  the audio owner. Create lazily, reset on actual epoch changes, release at
  detach/teardown, and skip all analysis, work and allocation when detached.
* Pass the validated byte slice (width **in bytes**, not Android format code),
  channels and applied sample rate in one synchronous call per admitted read.
  No JNI callbacks, buffer pin across I/O, or retained borrowed pointers. Copy
  the eight bins into an immutable-by-ownership frame with the original slot,
  silence flag and command/continuity generations. Preserve EMPTY for incomplete
  frames; invalid width is an input error, not silence.
* Test against the Kotlin oracle on all target ABIs; libm rounding may differ.
  Keep the Kotlin reflection-based FFT test as a reference and add an equivalent
  Rust probe before removing it. Exercise epoch teardown, late callback rejection,
  UI frame freshness, recording during visualization failure, and detached idle
  CPU/RAM separately. Do not enable a backend solely on host timing.

## Experimental JNI path (off by default)

Enable only for device qualification using both Gradle properties
`-PreverbRust=true -PreverbRustVisualization=true`. This adds two JNI exports to
the existing DSO. The private direct buffers contain aligned analyzer state and
6 KiB of PCM scratch (grows for larger reads). Each admitted nonempty batch
copies only the input region, clears the scratch after use and returns activity
plus eight bins in one JNI call. No steady-state allocations beyond the existing
published frame and bins. The final lease reset drops both buffers on the audio
owner; actual memory reclamation follows VM collection.

On Linux x86-64 set JAVA_HOME to a JDK, use the project's pinned Rust toolchain,
then run `scripts/visualization/check-jni.sh`. It compares full Kotlin vs JNI
fixture streams and warmed CPU checksums, including offset copies, frame/bins
allocation and metadata ownership checks. These host DTO tests do not exercise
the Android Service, ART, R8 or target libm. The device gates above still apply.
