# Native Android host tests

Run `./gradlew :app:compileDebugUnitTestKotlin` from the repository root to compile the host Kotlin sources. Include `:app:compileDebugUnitTestJavaWithJavac` to check the Java sources, including the switch tests. Run `./gradlew :app:testDebugUnitTest` to execute it. The debug unit-test variant uses both `app/src/test` and `app/src/testDebug`. Its test resources set API 35 as the Robolectric default. An explicit SDK on an individual suite still selects that suite’s platform.

JUnit 4 and Robolectric are declared in the application build. The debug variant supplies the real recorder, settings, tile and screen owners, Android resources, AndroidX dependencies, and the two released Parcelable wire-name readers from `src/nativeCompatibility`. Those reader classes already own their `androidx.compose.runtime` binary names. Adding a Compose runtime would introduce conflicting definitions.

AndroidJUnitRunner and AndroidX Test’s JUnit extension belong to the instrumented test APK. The measured-blob graphics test exercises the packaged JNI renderer there. `:app:assembleDebugAndroidTest` builds that artifact. Replaying it with a desktop JNI library and injected sources is a separate qualification exercise.

## Historical comparisons

The isolated reliability configuration owns `src/reference` and the released renderer oracles. Ordinary tests should exercise retained behavior through the current owner. For example, `ExportLeaseReleaseTest` prepares a real buffered export and verifies cleanup through the worker’s release callback. A baseline-specific assertion remains attributable to the historical implementation until a test exercises the corresponding current behavior.

A run that selects particular **source files** cannot establish that the complete host module compiles. Keep the migration suites in the unfiltered compilation. JUnit class selection at execution time may narrow a diagnostic run. In particular, `LegacyReverbSavedStateTest.kt` declares two JUnit classes, `LegacyReverbSavedStateTest` and `LegacyReverbSavedStateParcelTest`.

The migration inventory records the remaining behavioral coverage obligations. [Android unit-test migration inventory](android-unit-test-inventory.md)
