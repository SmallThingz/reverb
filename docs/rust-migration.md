# Reverb Rust migration | engineering handoff

Reviewed SmallThingz/reverb at 142bae7419055ffc219f0336822dc866c1435549. The baseline review and remaining acceptance gates are separate from verified results.

**Baseline.** app/src/main: 351 Kotlin and two C files, 73,162 physical lines combined. nativeCompatibility: three files, 93 lines. Reliability (74,433 lines) and tests (113,184 lines) are separate oracles. Count the independently pinned native-ui (SmallThingz/kotlin-ui, c337da0; third_party/native-ui.json) separately. No standalone native-ui-components checkout in this baseline. Report each category before/after; moving code into a module or tests isn't deletion. Production uses Android Views, not Compose.

## Verified progress

- Android capture uses Rust queue/admission and persistence policies. On API 37 ARM64 with the screen asleep, an isolated synthetic 16-second capture reopened all 1,536,000 PCM bytes exactly. This did not open the microphone, play sound or measure battery drain.
- Rust's fused detailed timeline waveform matches the previous samples byte-for-byte and used 22–27% less thread CPU across two orderings on the same phone. This measures waveform generation, not the entire recorder.
- The separate Rust/Wasm web demo renders Home, Library and Settings using synthetic state only. It must not request a microphone, link the capture/storage crates, or ship Android resources as a hidden fallback.
- Current Android releases build at SDK 37 with a minimum of 28. The test phone uses 4 KiB pages. Checking 16 KiB native alignment in the APK is not a substitute for a 16 KiB device run.
- This is not a completed all-Rust cutover. Android-specific UI/effects, service orchestration and storage owners remain; actual long-running capture CPU, PSS, wakeups and energy still require the matching real-device acceptance tests below.

## Ownership at the Android boundary

Keep only platform entry points, framework objects and effect execution on the JVM. Rust owns policies, state transitions and work buffers. Pass typed commands, bounded batches and generation-tagged results; no per-sample JNI calls, retained local references, callbacks after teardown or unwinding across JNI.

| Adapter retained | Rust responsibilities and parity requirements |
|---|---|
| ReverbApplication, MainActivity, RecordingOpenActivity, BootResumeActivity, BootCompletedReceiver | Restore and route state. Preserve ActivityResult registration order, permission denials, interactive/unlocked and resumed + attached + shown + focused checks. Boot posts a resume notification, never a cold mic start. MainActivity.kt:61–71,295–302; BootResumeActivity.kt:312–314. |
| ReverbService (microphone + dataSync), AudioRecord, notifications; RecordingPlaybackService (mediaPlayback) | Capture/playback policies, ownership, timeout/stop/restart transitions. Android retains typed promotion, permissions including RECORD_AUDIO, while-in-use restrictions, sticky restart callbacks, audio routing and blocking I/O. ReverbService.kt:5706,5857,6027,6806. |
| Two recording and eight quick-save TileService entries | Preserve component identities, BIND_QUICK_SETTINGS_TILE, start/stop listening, unlock and click callbacks. Rust computes enabled state and action from current generation. RecordingTileService.kt:952–1009; QuickSaveTileService.kt:32–103. |
| VerifiedRecordingProvider and VerifiedRecordingFileProvider, MediaStore, ApplicationExitInfo | Preserve authorities, paths and URI grants. Rust handles publication, descriptor identity, recovery and incidents. API 30+ exit evidence, generic fallback earlier. RecordingIncidentStore.kt:1213,1872–1900. |
| Android View, IME, focus, pointer dispatch, accessibility, lifecycle | Rust owns presentation, selection, keyed reveal, gesture arbitration, layout and semantics. Preserve recycled-row cleanup, TalkBack actions, keyboard focus, cancel, multi-touch and reduced motion. Custom drawing requires equivalent virtual nodes. NativeLibraryAccessibilityBinding.kt:148–233. |

**Web = UI only.** Keep the separate UI-only demo with mock/host-supplied state; if shared executable logic is useful later, consider a lazy-loaded UI-only WASM module. Do not link recorder, persistence, filesystem, providers, Android services or recovery into web. Verify dependency graph and browser keyboard, pointer and accessibility behavior.

## Sequence and gates

1. **Capture ownership first (underway).** One bounded owner for PCM queue, writer handoff, backpressure, stop fences and teardown. Keep blocking AudioRecord.read; 20 ms retry only for zero reads (CaptureIoCoordinator.kt:259). Preserve existing 8 ms visualization / 40 ms foreground / 1,000 ms background cadence, capture-driven single-flight durability at 1 Hz, and no detached analyzer work (ReverbService.kt:3944–3964,5020,6657–6659,6728–6746). No polling bridge. Require CapturePcmRingTest:130–218 and CaptureFrameIdentityReliability:249–250,341,431 exact frame order/identity on both buffers, blocked writer, stop and teardown.
2. **DSP.** Gate staged FIR against RangePreviewContinuityReliability:1347–1417 raw float bits and PCM, signed taps, both directions, even/odd input, one output frame, 2,305-frame boundaries, mono/stereo and cancellation. Verify NoReplaceFileMove too, since both use reverb_file_move. Validate the Rust FFT against the test-only Kotlin analyzer, including stereo and reset behavior. Then normalization, rate conversion and WAV; WavAudioFileWriterTest:132–186 byte equality.
3. **Durability and services.** Port retention, journal replay and export publication behind descriptor adapters. Require CrashRecoveryReliability:50–60,111 exact 40,960 PCM bytes and WAV after interruption. Exercise disk full, process death, corrupt/truncated metadata, stale descriptor, denial, no-replace collision, reboot and user-resume. Never run two writers.
4. **Presentation and cleanup.** Move reducers and view models to shared Rust, then gestures/layout. Gate NativeLibraryListUpdatesTest, NativeLibraryProgressWorkTest, InlineWaveformPointerOwnerTest and ReverbHomeBufferMotionTest. Remove duplicate production paths only after parity. Keep independent test oracles until equivalent fixtures exist.

## Release checklist

- Build matched baseline and candidate release variants, identical signing/shrinking/compression. compile/target 37, min 28, NDK 29.0.14206865, CMake 3.22.1. Check armeabi-v7a, arm64-v8a, x86, x86_64 and riscv64 individually: packaged libraries, JNI symbols, load and smoke results. Record unsupported runtime coverage explicitly. Rust is required for the shuttle FIR, Library gesture policy and display analyzer. See [build prerequisites](rust-shuttle.md).
- Check ELF LOAD alignment on applicable 64-bit libraries (at least 2**14), APK via zipalign -c -P 16 -v 4, and actual 16 KiB runtime via adb shell getconf PAGE_SIZE (16384). Run scripts/README-native-boundary.md dependency + DEX verifier with scripts/native-legacy-compatibility.json; only documented compatibility exceptions. Report exact per-ABI compressed APK, installed native/DEX bytes, stripped ELF text/data, production LOC and glue separately; explain regressions. No invented size budget.
- Authorized isolated QA hardware only. Compare same device, OS, audio format, history, battery/thermal conditions and equal capture duration across baseline and candidate. Test API 28, 30+, modern foreground-service restrictions and target 37 where available. Screen off/locked, foreground, visualization, background, task removal, process death, tile actions, denied/revoked permissions, interruptions and playback. Record CPU time, wakeups, PSS, allocations, battery energy and dropped/duplicated frames. Require zero frame loss/duplication in normal capture, exact persisted output, no detached UI work or unexplained regressions. Host tests alone do not establish device efficiency.

[Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types) · [TileService](https://developer.android.com/reference/android/service/quicksettings/TileService) · [Custom view accessibility](https://developer.android.com/guide/topics/ui/accessibility/views/custom-views) · [AAudio](https://developer.android.com/ndk/guides/audio/aaudio/aaudio) · [16 KiB packaging](https://developer.android.com/guide/practices/page-sizes)
