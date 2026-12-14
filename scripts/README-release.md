# Release gate

Never build first and tag a later documentation commit. F-Droid MR !50231 records
that exact failure for 0.1.1, followed by a separate dependency-metadata rejection.

## Local candidate preparation

Reverb `0.1.4` (version code 11) is in preparation for a stable release.
Before committing the candidate, finalize the exact native UI commit pin and
the matching bootstrap bundle and manifest.
Keep the candidate untagged during local preparation. From two clean checkouts of
the same candidate commit, build unsigned release APKs with the pinned toolchain
and build caches disabled. Compare their bytes. For a private signature check,
verify the assembled input with `zipalign -c -P 16 4 unsigned.apk`. With Android
SDK Build Tools 35 or later, sign a copy using `apksigner sign --alignment-preserved true`
to keep the existing ZIP padding. See the [apksigcopier FAQ](https://github.com/obfusk/apksigcopier#faq).
Repeat the alignment check on the signed APK and verify its signature and certificate.
Use `apksigcopier copy` to transfer the signature to the second unsigned build,
verify the copied signature, and require both signed APKs to match byte for byte.
Keep the APKs and evidence private.

## Required in-place upgrade compatibility

Reverb must accept updates from older releases without uninstalling, clearing
app data, or resetting settings. Preserve the application ID, developer signing
certificate, provider authorities and component identities, and advance the
public Android version code. Continue reading each deployed durable format that
the new code can encounter. Unknown or inconsistent data is not a fresh install;
fail closed without deleting it.

Before release, qualify both the immediately previous stable release and any
older supported format that crosses a migration boundary. In an isolated test
installation, seed synthetic saved recordings, rolling history, pending exports,
and non-default settings in the old build. Update without clearing data, then
verify those recordings and history byte for byte, settings and storage
ownership, and recovery of pending work across another restart. Record each
tested source version and data format. An isolated equivalent-signer QA pair
tests data migration; it does not verify production certificate continuity.
Check that continuity against the actual signed production APK separately.
Do not update an ordinary installation to collect this evidence. A fresh install,
or a restart of the same build, is not upgrade evidence.

## Final release after candidate QA

The final developer-signed APK must pass the exact-tag signing and artifact gates
below before upload.

1. Finish version, changelog, documentation and source changes. Run
   `python3 scripts/bootstrap-native-ui.py --check` after staging any UI gitlink
   update, then commit all source changes. Verify bootstrap also succeeds in a
   plain clone of the candidate before signing.
2. Create the matching `v<versionName>` tag on that clean commit; never move a
   published tag or replace an already published APK. Keep the application ID and
   existing developer signing certificate unchanged.
3. Build with the committed Gradle wrapper, JDK 21 and pinned Android toolchain.
   Pass signing credentials through process-local Gradle-property environment
   variables, not command-line arguments or tracked files. The Gradle signing
   guard requires a clean HEAD exactly matching the version tag.
4. Run unit tests and release lint, then verify the actual signed output:

   ```sh
   python3 scripts/test_verify_release.py
   python3 scripts/verify_release.py v0.1.4 \
     /path/to/reverb-0.1.4.apk \
     --build-tools ../../.android/sdk/build-tools/37.0.0
   ```

   This checks the embedded Git revision, package/version, original certificate,
   v2 signature, ZIP integrity, 16 KiB alignment, absence of dependency metadata,
   absence of debug/network permissions, and concrete runtime error allocations in
   the optimized DEX. It does not rewrite the APK.
5. Make a separate clean checkout at the same tag, build an unsigned release with
   build caches disabled, then use `apksigcopier copy` to transfer the verified
   developer signature onto that independent build. Require byte-for-byte equality
   with the release APK and verify its signature. Keep this evidence outside Git
   so recording build results cannot change the tagged revision.
6. Upload the APK and its SHA-256 alongside release notes using `--verify-tag`.
   Prereleases also require `--prerelease --latest=false`. Re-download the
   published assets and compare their bytes and checksums before reporting success.

## Prerelease ordering and F-Droid

`0.1.2-rc1` uses Android version code 3. Stable `0.1.2` uses code 4; every later
public APK must use a higher code. Never reuse a published version code.
The source-only `0.1.3-rc1` was withdrawn before APK publication; `0.1.3-rc2`
advances the app version code to 6. `0.1.3-rc3` uses code 7; `0.1.3-rc4` uses code 8.

Stable releases and release candidates are intended for F-Droid pickup as well as GitHub. Keep
`versionCode` and `versionName` as literals in `android.defaultConfig`: the current
F-Droid Gradle parser cannot resolve arbitrary variables. The signing guard reads
that same Android configuration instead of maintaining a second version constant.

Stable `0.1.3` uses code 10. The unpublished `0.1.3-rc5` used code 9.
F-Droid uses app release tags only to discover released Reverb versions. The
`0.1.4` recipe uses `submodules: true`, so Git checks out `native-ui` at the
exact commit SHA recorded in the app's gitlink. A recursive fetch can also
request earlier pins in the update range. Before the server fetch, audit that
each referenced child commit remains reachable from the child remote's
preserved `main` history.

Run `python3 scripts/check_fdroid_submodule.py <last-fdroid-version> HEAD` from
the candidate checkout. For 0.1.4, the current published F-Droid baseline is
0.1.3-rc4 (version code 8). Use its Git tag for the first argument.

```sh
python3 scripts/check_fdroid_submodule.py v0.1.3-rc4 HEAD
```

After publishing the tag and APK, verify the current upstream
`check_tags` and Gradle parser against the published tag and current central
fdroiddata metadata, then require the `Binaries` URL to resolve to that exact APK.
Check central `UpdateCheckMode` and `AutoUpdateMode` rather than assuming GitHub's
prerelease label creates a separate F-Droid beta channel. Future prereleases must
leave GitHub's latest stable release intact.

Changes to this repository's `.fdroid.yml` alone do not update central fdroiddata.
Local checker and independent rebuild success are preflight evidence, not proof
that the F-Droid server has completed its later build and publication cycle.

## Optional private APK size experiment

For a private candidate, run the pinned SDK `zipalign -z -P 16 4` after assembling
an **unsigned** APK and before invoking the existing private signer. The pre-sign
helper verifies the source revision embedded by AGP, input APK digest, and tool
digest. It compares every decoded ZIP payload and the entry metadata, allowing
DEFLATE compression hints and layout to change. Stored resources and native
libraries remain stored, and the same tool checks 16 KiB native alignment and
4-byte stored-entry alignment before the helper publishes a new file. The
assembled input is preserved. The native tool may recompress every DEFLATE
entry. There is no additional Python encoder dependency.

```sh
python3 scripts/test_prepare_release_apk.py
python3 scripts/prepare_release_apk.py ASSEMBLED_UNSIGNED.apk NEW_PRIVATE_UNSIGNED.apk \
  --zipalign /path/to/pinned/build-tools/37.0.0/zipalign \
  --source-revision FULL_BUILD_COMMIT \
  --input-sha256 ASSEMBLED_APK_SHA256 \
  --zipalign-sha256 ZIPALIGN_BINARY_SHA256 \
  --expected-output-sha256 REVIEWED_PRIVATE_UNSIGNED_SHA256
```

The expected-output argument is optional for the first measurement. Record the
first candidate digest and require it on an independent replay with the same
assembled input, tool binary and options. After preparation, retain the existing
private signing and artifact checks. Compare final signed size and performance
separately.

This step is opt-in and sits outside Gradle assemble. Keep the default release
and F-Droid paths as documented above. Public adoption requires a reviewed,
source-controlled recipe that independently applies the identical transformation
with the pinned tool before signature copying, and reproduces the final signed
APK byte for byte. The existing version/tag, clean-source and signer checks
still apply. Published signatures and APKs are outside this experiment.
