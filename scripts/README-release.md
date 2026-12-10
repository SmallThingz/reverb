# Rust release gate

**Source-only hold:** the rewrite is not yet build/runtime-validated. Do not run
these commands until the project owner declares the full Rust implementation and
legacy executable-source retirement complete and authorizes verification. No
release, tag change, upload or F-Droid acceptance is implied by this document.

## Inputs and local candidates

Maintained application and tooling source is Rust. The Android manifest/resources
and Fastlane metadata remain platform inputs; generated DEX carries JNI component
entrypoints and the exact legacy saved-state wire ABI, not a JVM application.
The pinned build inputs are:

- Rust `nightly-2026-06-01`, including `rust-src` and the four prebuilt Android std
  targets (`armv7-linux-androideabi`, `aarch64-linux-android`, `i686-linux-android`,
  `x86_64-linux-android`). RISC-V builds std with unwind from the same source.
- Android platform `android-37.0`, Build Tools `37.0.0`, NDK `29.0.14206865`.
- A reviewed, committed root `Cargo.lock`. Its generation is still deferred during
  the hold; do not weaken `--locked` to work around its absence.
- The exact `native-ui` gitlink, offline bundle and JSON pin, with no local child
  changes. The APK consumes only its resource inputs, never its Kotlin/Gradle code.

After authorization, from the actual checkout root:

```sh
cargo +nightly-2026-06-01 run --locked -p xtask -- bootstrap-ui
cargo +nightly-2026-06-01 run --locked -p xtask -- bootstrap-ui --check
cargo +nightly-2026-06-01 run --locked -p xtask -- apk \
  --sdk "$ANDROID_SDK_ROOT" --out build/release/candidate-unsigned.apk
```

Outputs must not already exist. APK assembly always builds all five baseline
ABIs from locked Rust source; there are no partial-ABI or prebuilt-library release
inputs. It uses an invocation-owned target directory and pinned compiler, remaps
source paths and disables compiler wrappers. It keeps DEX compressed and native
libraries stored and 16 KiB aligned. Source archives cannot borrow an enclosing
repository's revision as APK provenance.

Keep an untagged candidate private. Independently rebuild the same candidate in
two clean, differently located checkouts and compare the unsigned bytes. Complete
all authorized unit, actual-artifact and device/visual/accessibility/recovery
acceptance before release. Source inspection, generated DEX equality and ELF
exports do not prove runtime error handling or UI behavior. Keep artifacts and
verification evidence outside tracked source.

After the hold is lifted and the lockfile is reviewed, run the tooling unit tests:

```sh
cargo +nightly-2026-06-01 test --locked -p xtask
```

The ELF gate's constructed-byte regressions cover JNI names, all five ABI header
layouts, page mappings, runtime program headers, callable alignment, hash lookup
and symbol versions. They use no SDK, generated fixture files or subprocesses.
This test source has not been compiled or run during the hold. Current component
metadata has no same-class native overloads, so that branch is not exercised.
These regressions do not replace real-APK, device or remaining legacy-test parity.

## Final release after acceptance

1. The version/tag owner finalizes the version, unique increasing Android code,
   changelog, docs, resource pin and lockfile **before** the release commit. Keep
   root Cargo version, manifest literal `android:versionName`/`android:versionCode`
   and `xtask` version-code metadata consistent. Never build an APK and then tag a
   later documentation commit. Never move an existing published tag or replace a
   published APK.
2. From a clean checkout at the exact matching `v<versionName>` tag, supply
   `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and
   `RELEASE_KEY_PASSWORD` only through the private process environment. Keep the
   application ID and existing developer certificate unchanged. The commands are:

   ```sh
   cargo +nightly-2026-06-01 run --locked -p xtask -- apk \
     --sdk "$ANDROID_SDK_ROOT" --sign --out build/release/reverb-signed.apk
   cargo +nightly-2026-06-01 run --locked -p xtask -- verify-release \
     --sdk "$ANDROID_SDK_ROOT" --apk build/release/reverb-signed.apk
   ```

   The source gate binds the clean tag and literal version metadata. Actual APK
   verification checks VCS revision, package/version/SDK, known certificate and
   v2/v3 signatures, ZIP structure/payloads, compressed DEX039 equality, all five
   stored native libraries, ZIP/ELF alignment, SONAME/dependencies/JNI dynamic
   exports, and absence of debug/network permissions or forbidden dependency
   signing metadata. The gate must be source-complete before legacy deletion;
   its real artifact execution is still deferred by the hold. It does not rewrite
   the supplied APK. Keep JSON evidence in ignored or external files.
3. Build an unsigned APK in a separate clean checkout of that exact tag. On the
   tagged checkout, verify developer-signature replay onto those independent bytes:

   ```sh
   cargo +nightly-2026-06-01 run --locked -p xtask -- verify-reproducible \
     --sdk "$ANDROID_SDK_ROOT" --apk build/release/reverb-signed.apk \
     --unsigned /path/to/independent-unsigned.apk
   ```

   This copies v2/v3 signature-block data in private scratch, requires whole-file
   byte equality and re-verifies the reconstructed artifact and certificate. It
   does not modify either input. This follows the signature-copying contract
   described by [F-Droid](https://f-droid.org/docs/Reproducible_Builds/).
4. Publication remains with the existing owner. Upload only after tag verification;
   mark release candidates as prereleases without replacing the latest stable
   release. Publish the verified bytes under `v<versionName>` with asset name
   `reverb-<versionName>.apk`, matching the unchanged `Binaries` URL. Verify that
   resolved URL returns the exact bytes/checksum before reporting delivery.
   No publication is authorized by this migration.

## F-Droid: pending 0.1.4 Rust recipe and historical builds

Published recipes through 0.1.3/code 10 retain their historical Gradle/Python
commands unchanged. The pending local 0.1.4/code 11 row in [`.fdroid.yml`](../.fdroid.yml)
now uses the Rust route. Read-only checks on 2026-12-10 found no public 0.1.4
release or tag in [GitHub](https://github.com/SmallThingz/reverb/releases);
[central F-Droid metadata](https://gitlab.com/fdroid/fdroiddata/-/raw/master/metadata/app.smallthingz.reverb.yml)
still named 0.1.3/code 10. The owner authorized retaining 0.1.4/code 11 on that
unpublished evidence, not reusing a published version. If another publication is
discovered, preserve it and return the next version/code decision to the owner.
`CurrentVersion`, `CurrentVersionCode`, `Binaries`, signing keys and discovery
settings are unchanged. No tag or release was created; the existing `commit:
v0.1.4` locator is still pending the owner's final accepted release commit.

The pending row selects a manual repository-root build, with no `gradle` or
`subdir: app`. It installs `build-essential`/`rustup`, prepares platform
`android-37.0` and Build Tools `37.0.0`, and uses NDK `29.0.14206865`. Its build
phase installs the dated Rust pin, `rust-src` and four prebuilt Android targets,
then runs locked `xtask bootstrap-ui --check` and unsigned `xtask apk`. All five
ABIs are built from source; RISC-V std uses unwind. The declared output is
`build/fdroid/reverb-unsigned.apk`; it never signs or imports prebuilt libraries.
Cargo bootstrap compiles `xtask`, so it remains in `build`, not `prebuild`.
`submodules: true` materializes the resource source before scanning. These field
semantics follow the [metadata reference](https://f-droid.org/docs/Build_Metadata_Reference/).

**Unresolved inputs; do not run or claim acceptance:**

- Root `Cargo.lock` is absent during the hold. It must be generated, reviewed and
  committed in the later authorized phase, before F-Droid scanning or locked
  compilation; do not generate it in the recipe or weaken `--locked`.
- The current child pin `c337da027e385bfa3d42523c822d0a35b3f414a0` is a full
  Kotlin/Gradle reference tree, not a resource-only pin. F-Droid's
  [scanner](https://gitlab.com/fdroid/fdroidserver/-/raw/master/fdroidserver/scanner.py)
  removes Gradle wrappers and APKs regardless of the selected build method and
  requires dependency lockfiles before `build`. Removing Gradle configuration
  alone cannot protect the tracked wrappers: their removal dirties this child,
  so the subsequent bootstrap check correctly refuses it.
- No resource-only candidate was found in available local history or the 13
  advertised public child branch/tag tips inspected on 2026-12-10. The resource
  publisher must provide a real reachable child commit preserving the current
  `src/main/res`, `applications/reverb/src/main/res` and
  `applications/reverb/src/main/brand` contents and applicable license/notices,
  without executable legacy sources or prebuilt code. Then the authorized owner
  must coordinate its gitlink, a self-contained offline bundle advertising that
  commit, and the JSON commit/actual bundle digest. No replacement pin or digest
  has been invented or installed. Historical published pins must stay reachable.

Do not bypass scanner or bootstrap checks, restore removed files after scanning,
or add blanket exclusions. A new pin still needs actual scanner acceptance once
execution is authorized; resource-only intent is not proof of acceptance.

A future discovery migration can use literal manifest values explicitly:

```yaml
UpdateCheckMode: Tags
UpdateCheckData: 'app/src/main/AndroidManifest.xml|android:versionCode="([0-9]+)"|.|android:versionName="([^"]+)"'
```

Do not add a stable-only tag filter: release candidates must remain discoverable.
Before accepting the pending recipe, audit historical child-pin reachability:

```sh
cargo +nightly-2026-06-01 run --locked -p xtask -- check-fdroid-submodule PREVIOUS_FDROID_TAG HEAD
```

This audit contacts the child upstream in a disposable repository when invoked;
it is not the offline bootstrap. Only read-only public HTTP metadata was consulted
for this migration; no Git fetch, remote mutation or publication was performed.
Actual central tag discovery, scanning, build and independent signature replay
remain required later. Local metadata edits or source review do not demonstrate
central F-Droid build/publication success.

## Optional private unsigned APK repacking

The Rust helper retains the existing opt-in preparation workflow; no tag is needed
for a private candidate. It pins the reviewed input digest and embedded source
revision, invokes the pinned SDK zipalign, preserves decoded payloads/metadata
except allowed DEFLATE hints/layout and publishes a new private output without
clobbering an existing path. Native libraries/resources stay stored and aligned.

```sh
cargo +nightly-2026-06-01 run --locked -p xtask -- prepare-release \
  --sdk "$ANDROID_SDK_ROOT" --apk ASSEMBLED_UNSIGNED.apk \
  --out NEW_PRIVATE_UNSIGNED.apk --source-revision FULL_BUILD_COMMIT \
  --input-sha256 ASSEMBLED_APK_SHA256 --zipalign-sha256 ZIPALIGN_BINARY_SHA256 \
  --expected-output-sha256 REVIEWED_PRIVATE_UNSIGNED_SHA256
```

The expected output digest is optional for the first measurement. Retain it for
independent replay. Public adoption requires the identical reviewed transform in
the unsigned build recipe plus complete signature-replay equality. This optional
step does not silently alter the default APK or pending F-Droid route.
