# Silence detector qualification

Run `scripts/silence/check.sh` from a Linux checkout with the local baseline
commit, Kotlin 2.x, JAVA_HOME pointing to a JDK and the pinned Rust toolchain.
No device, microphone, Gradle, network or captured audio is used. The script
extracts the original Kotlin analyzer and gate stream from Git into a temporary
directory. It uses the app's current packet budget and timestamp functions,
with a host-only format enum matching PCM widths.

The debug run builds the Rust algorithm with bounds/overflow checks; release
uses the real no_std static library. Both exercise the production JNI bridge.
Checks include exact graph float bits, baseline and continuation decisions,
boundary eligibility, malformed input, retained PCM bytes, gaps, coalescing
and mid-stream flushes. Calibration compares 6,048 sampled curves to the
original fitting function. Timing measures median thread CPU per 1,024-frame
stream accept after warmup (48 kHz stereo PCM16, no-op sink), including JNI,
overlap and gate policy: digital silence, repeated noise and mixed edge tones.
It is not a device, battery or complete recorder benchmark.

Rust owns PCM decoding, per-channel FFT, peak interpolation, tone fitting,
residuals, transient eligibility, boundary extension, calibration fit, detection
thresholds, hold/continuation clock and the keep/gap decision. Kotlin supplies
the original platform trigonometric tables to avoid cross-library rounding
drift, and handles preferences, diagnostic readout, packet delivery, callbacks
and publication. The clock advances once per original hop, never for an extra
edge observation. Flushing keeps its history. An uncertain sink failure is
terminal and cannot replay its prefix.
A direct workspace is reused; one call copies the admitted PCM window, never
pins a Java array across the transform, and exposes results via fixed views.
There is no fallback. The zero fast path only skips an exactly zero channel;
invalid samples still trigger retention. Android qualification must check ART,
target libm, alignment and screen-off CPU before drawing device conclusions.
