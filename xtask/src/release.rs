//! Exact-tag signing and artifact gates. Verification never rewrites the APK.
use crate::apk::{self, Sdk, ABIS, MIN_SDK, TARGET_SDK, VERSION, VERSION_CODE};
use crate::archive::{self, Layout};
use crate::components::APP_ID;
use crate::paint::{parse_xml, ANDROID};
use crate::{command, dex, fail, run, Args, Result, Scratch};
use regex::Regex;
use std::env;
use std::fs::{self, File};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use zip::ZipArchive;

const SIGNER: &str = "3866bc43d3dd58bc0cfa9c716a93aaa6f34abdfaa7315a3b924079397d1decfe";
const MANIFEST: &str = "app/src/main/AndroidManifest.xml";
pub(crate) const RELEASE_DEX_VERSION: &str = "039";

fn git(root: &Path, args: &[&str]) -> Result<String> {
    let mut git = command(root, "git");
    // The checkout being signed is this filesystem tree, not a caller-supplied index or repo.
    for key in ["GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE", "GIT_NAMESPACE",
        "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_CONFIG_COUNT", "GIT_CONFIG_PARAMETERS"]
    {
        git.env_remove(key);
    }
    git.env("GIT_NO_REPLACE_OBJECTS", "1").env("GIT_OPTIONAL_LOCKS", "0");
    git.args(args);
    Ok(String::from_utf8(run(git)?)?)
}

fn hex(value: &str, len: usize) -> bool {
    value.len() == len && value.bytes().all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
}

pub(crate) fn head(root: &Path) -> Result<String> {
    let top = git(root, &["rev-parse", "--show-toplevel"])?;
    let top = top.strip_suffix('\n').unwrap_or(&top);
    let top = top.strip_suffix('\r').unwrap_or(top);
    if Path::new(top).canonicalize()? != root.canonicalize()? {
        return Err(fail(format!("{} is not the Git checkout root; refusing revision provenance from an enclosing repository", root.display())));
    }
    let out = git(root, &["rev-parse", "--verify", "HEAD"])?;
    let revision = out.trim();
    if !hex(revision, 40) {
        return Err(fail("expected a full Git SHA-1 revision"));
    }
    Ok(revision.to_owned())
}

fn check_manifest_version(root: &Path) -> Result<()> {
    let xml = fs::read_to_string(root.join(MANIFEST))?;
    let document = parse_xml(&xml)?;
    let manifest = document.root_element();
    if manifest.tag_name().name() != "manifest" || manifest.tag_name().namespace().is_some()
        || manifest.attribute("package") != Some(APP_ID)
        || manifest.attribute((ANDROID, "versionCode")) != Some(VERSION_CODE)
        || manifest.attribute((ANDROID, "versionName")) != Some(VERSION)
        || manifest.attribute((ANDROID, "versionCodeMajor")).is_some()
    {
        return Err(fail(format!("{MANIFEST}: <manifest> must declare literal package=\"{APP_ID}\", \
            android:versionCode=\"{VERSION_CODE}\" and android:versionName=\"{VERSION}\" without android:versionCodeMajor")));
    }
    Ok(())
}

pub(crate) fn exact_tag(root: &Path) -> Result<String> {
    let reference = format!("refs/tags/v{VERSION}^{{commit}}");
    let tag = git(root, &["rev-parse", "--verify", &reference])?;
    let revision = head(root)?;
    let status = git(root, &["status", "--porcelain", "--untracked-files=all", "--ignore-submodules=none"])?;
    if tag.trim() != revision || !status.trim().is_empty() {
        return Err(fail(format!("release v{VERSION} requires a clean checkout exactly at its version tag")));
    }
    check_manifest_version(root)?;
    Ok(revision)
}

fn recheck_revision(root: &Path, revision: &str) -> Result<()> {
    if exact_tag(root)? != revision {
        return Err(fail(format!("release source changed after capturing revision {revision}")));
    }
    Ok(())
}

pub(crate) struct Signing {
    revision: String,
    apksigner: PathBuf,
    store: PathBuf,
    alias: std::ffi::OsString,
    store_password: std::ffi::OsString,
    key_password: std::ffi::OsString,
}

impl Signing {
    pub(crate) fn new(root: &Path, sdk: &Sdk) -> Result<Self> {
        let revision = exact_tag(root)?;
        let mut store = env::var_os("RELEASE_STORE_FILE").map(PathBuf::from)
            .unwrap_or_else(|| root.join("app/release.keystore"));
        if !store.is_absolute() {
            store = std::path::absolute(store)?;
        }
        if !store.is_file() {
            return Err(fail(format!("release keystore not found: {}", store.display())));
        }
        let required = |name: &str| env::var_os(name).filter(|s| !s.is_empty())
            .ok_or_else(|| fail(format!("set {name} in the process environment for release signing")));
        let alias = required("RELEASE_KEY_ALIAS")?;
        let store_password = required("RELEASE_STORE_PASSWORD")?;
        let key_password = required("RELEASE_KEY_PASSWORD")?;
        Ok(Self { revision, apksigner: sdk.tool("apksigner")?, store, alias, store_password, key_password })
    }

    pub(crate) fn sign(&self, root: &Path, unsigned: &Path, signed: &Path) -> Result<()> {
        let mut input = File::open(unsigned)?;
        let before = archive::sha256_file(&mut input)?;
        let stage = Scratch::new(&root.join("build/xtask"))?;
        let snapshot = stage.path().join("unsigned.apk");
        let mut source = private_file(&snapshot)?;
        input.rewind()?;
        io::copy(&mut input, &mut source)?;
        if archive::sha256_file(&mut source)? != before {
            return Err(fail("unsigned APK changed while snapshotting signing input"));
        }
        let layout = Layout::read_file(&mut source)?;
        layout.unsigned()?;
        layout.check_alignment()?;
        source.rewind()?;
        archive::check_revision(&mut ZipArchive::new(&mut source)?, &self.revision)?;
        if exact_tag(root)? != self.revision {
            return Err(fail("source changed before signing the assembled APK"));
        }
        let mut cmd = command(root, &self.apksigner);
        cmd.env("RELEASE_STORE_PASSWORD", &self.store_password)
            .env("RELEASE_KEY_PASSWORD", &self.key_password);
        cmd.args(["sign", "--alignment-preserved", "true", "--v1-signing-enabled", "false",
            "--v2-signing-enabled", "true", "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
            "--ks"]).arg(&self.store)
            .args(["--ks-pass", "env:RELEASE_STORE_PASSWORD", "--key-pass", "env:RELEASE_KEY_PASSWORD",
                "--ks-key-alias"]).arg(&self.alias)
            .arg("--out").arg(signed).arg(&snapshot);
        run(cmd)?;
        if archive::sha256_file(&mut source)? != before || archive::sha256_file(&mut input)? != before
            || archive::sha256(unsigned)? != before
        {
            return Err(fail("source or unsigned APK changed during signing"));
        }
        recheck_revision(root, &self.revision)?;
        Ok(())
    }
}

pub(crate) fn check_badging(root: &Path, sdk: &Sdk, apk: &Path) -> Result<()> {
    let mut dump = command(root, sdk.tool("aapt2")?);
    dump.args(["dump", "badging"]).arg(apk);
    let badging = String::from_utf8(run(dump)?)?;
    let version = format!("package: name='{APP_ID}' versionCode='{VERSION_CODE}' versionName='{VERSION}'");
    let mut packages = badging.lines().filter(|line| line.starts_with("package:"));
    let exact_sdk = |prefix: &str, expected: &str| {
        let expected = format!("'{expected}'");
        let mut values = badging.lines().filter_map(|line| line.strip_prefix(prefix));
        values.next() == Some(expected.as_str()) && values.next().is_none()
    };
    if !packages.next().is_some_and(|line| line == version || line.strip_prefix(version.as_str()).is_some_and(|s| s.starts_with(' ')))
        || packages.next().is_some() || !exact_sdk("sdkVersion:", MIN_SDK) || !exact_sdk("targetSdkVersion:", TARGET_SDK)
        || badging.contains("application-debuggable") || badging.contains("android.permission.INTERNET")
    {
        return Err(fail(format!("APK package, SDK range, version or release permission policy is wrong:\n{badging}")));
    }
    Ok(())
}

fn check_signature_output(output: Vec<u8>, scheme: &str) -> Result<()> {
    let text = String::from_utf8(output)?;
    let certs = Regex::new(r"(?mi)^(?:Signer #\d+|V\d+(?:\.\d+)? Signer):? certificate SHA-256 digest: ([a-f0-9]{64})[ \t]*\r?$")?;
    let mut matched = certs.captures_iter(&text);
    let mut counts = text.lines().filter_map(|line| line.strip_prefix("Number of signers:").map(str::trim));
    let prefix = format!("Verified using {scheme} scheme (APK Signature Scheme {scheme}): ");
    let mut schemes = text.lines().filter_map(|line| line.strip_prefix(prefix.as_str()));
    if matched.next().is_none_or(|cert| !cert[1].eq_ignore_ascii_case(SIGNER))
        || matched.any(|cert| !cert[1].eq_ignore_ascii_case(SIGNER))
        || counts.next() != Some("1") || counts.next().is_some()
        || schemes.next() != Some("true") || schemes.next().is_some()
    {
        return Err(fail(format!("APK has the wrong signer or failed {scheme} verification:\n{text}")));
    }
    Ok(())
}

struct Verified {
    sha256: String,
    blocks: Vec<String>,
}

fn verify_at_revision(root: &Path, sdk: &Sdk, apk_path: &Path, revision: &str) -> Result<Verified> {
    // Pin the caller's object once. All parsers and SDK tools consume only the
    // private copy, never later opens of a caller-controlled pathname.
    let mut input = File::open(apk_path)?;
    let before = archive::sha256_file(&mut input)?;
    let stage = Scratch::new(&root.join("build/xtask"))?;
    let snapshot = stage.path().join("verify.apk");
    let mut source = private_file(&snapshot)?;
    input.rewind()?;
    io::copy(&mut input, &mut source)?;
    let verified = verify_owned(root, sdk, &snapshot, &mut source, revision, &before)?;
    if archive::sha256_file(&mut input)? != before {
        return Err(fail("caller APK changed during release verification"));
    }
    recheck_revision(root, revision)?;
    Ok(verified)
}

fn verify_owned(
    root: &Path, sdk: &Sdk, apk_path: &Path, source: &mut File, revision: &str, expected_sha: &str,
) -> Result<Verified> {
    if archive::sha256_file(source)? != expected_sha {
        return Err(fail("private verification APK does not match the pinned caller digest"));
    }
    let layout = Layout::read_file(source)?;
    let blocks = layout.signing_policy()?;
    let abis: Vec<_> = ABIS.iter().collect();
    layout.check_inventory(&abis)?;
    layout.check_alignment()?;
    let expected = dex::generate(RELEASE_DEX_VERSION)?;
    archive::check_files_file(source, revision, &abis, Some(&expected))?;
    check_owned_path(apk_path, source)?;
    let signer = sdk.tool("apksigner")?;
    let mut cmd = command(root, &signer);
    cmd.args(["verify", "--verbose", "--print-certs"]).arg(apk_path);
    check_signature_output(run(cmd)?, if blocks.contains(&0xf05368c0) { "v3" } else { "v2" })?;
    // For min SDK >=28 the default verifier can stop at v3, leaving the
    // F-Droid-required v2 block unchecked. Verify that block separately.
    let mut cmd = command(root, signer);
    cmd.args(["verify", "--verbose", "--print-certs", "--min-sdk-version", "24",
        "--max-sdk-version", "27"]).arg(apk_path);
    check_signature_output(run(cmd)?, "v2")?;
    apk::check_alignment(root, &sdk.tool("zipalign")?, apk_path)?;
    check_badging(root, sdk, apk_path)?;
    check_owned_path(apk_path, source)?;
    if archive::sha256_file(source)? != expected_sha {
        return Err(fail("private APK changed during release verification"));
    }
    recheck_revision(root, revision)?;
    Ok(Verified { sha256: expected_sha.to_owned(), blocks: blocks.iter().map(|id| format!("0x{id:08x}")).collect() })
}

pub(crate) fn verify(root: &Path, sdk: &Sdk, apk_path: &Path) -> Result<String> {
    Ok(verify_at_revision(root, sdk, apk_path, &exact_tag(root)?)?.sha256)
}

pub(crate) fn verify_cli(root: &Path, mut args: Args) -> Result<()> {
    let (mut apk, mut sdk) = (None, None);
    while let Some(flag) = args.next()? {
        match flag.as_str() {
            "--apk" => apk = Some(args.path(&flag)?),
            "--sdk" => sdk = Some(args.path(&flag)?),
            _ => return Err(fail(format!("unknown verify-release option: {flag}"))),
        }
    }
    let apk = apk.ok_or_else(|| fail("verify-release requires --apk APK"))?;
    let revision = exact_tag(root)?;
    let checked = verify_at_revision(root, &Sdk::new(sdk)?, &apk, &revision)?;
    let report = serde_json::to_string_pretty(&serde_json::json!({
        "tag": format!("v{VERSION}"), "commit": revision, "package": APP_ID,
        "versionName": VERSION, "versionCode": VERSION_CODE.parse::<u32>()?,
        "sha256": checked.sha256, "signerSha256": SIGNER, "signingBlocks": checked.blocks,
        "zipalign16KiB": true, "nativeAbis": ABIS.iter().map(|a| a.name).collect::<Vec<_>>(),
        "elfLoadAlign16KiB": true, "vcsRevisionMatchesTag": true, "debuggable": false,
        "networkPermission": false, "dexBridgeMatchesSource": true,
        "elfSonameMatches": true, "elfDependenciesSystemOnly": true, "jniExportsMatchDeclarations": true,
    }))?;
    recheck_revision(root, &revision)?;
    println!("{report}");
    Ok(())
}

fn copy_exact(input: &mut File, output: &mut File, length: u64) -> Result<()> {
    if io::copy(&mut input.take(length), output)? != length {
        return Err(fail("truncated APK during signature replay"));
    }
    Ok(())
}

fn private_file(path: &Path) -> Result<File> {
    let mut options = File::options();
    options.read(true).write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    Ok(options.open(path)?)
}

fn check_owned_path(path: &Path, file: &mut File) -> Result<()> {
    let path_metadata = path.symlink_metadata()?;
    let metadata = file.metadata()?;
    if !path_metadata.is_file() || !metadata.is_file() || path_metadata.len() != metadata.len() {
        return Err(fail("owned APK path is no longer the expected regular file"));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if path_metadata.dev() != metadata.dev() || path_metadata.ino() != metadata.ino() {
            return Err(fail("owned APK path was replaced after opening"));
        }
    }
    #[cfg(not(unix))]
    {
        // Without a portable inode API, bind bytes in addition to the private directory.
        if !same_bytes(file, &mut File::open(path)?)? {
            return Err(fail("owned APK path bytes differ from the open file"));
        }
    }
    Ok(())
}

fn replay_signing_block(source: &mut File, signature: &mut File, replay: &mut File) -> Result<()> {
    let unsigned_layout = Layout::read_file(source)?;
    unsigned_layout.unsigned()?;
    unsigned_layout.check_alignment()?;
    let (unsigned_cd, unsigned_eocd, _) = unsigned_layout.replay_offsets();
    let signed_layout = Layout::read_file(signature)?;
    signed_layout.signing_policy()?;
    let (signed_cd, _, block) = signed_layout.replay_offsets();
    let block = block.ok_or_else(|| fail("missing APK Signing Block"))?;
    let padding = block.checked_sub(unsigned_cd).ok_or_else(|| fail("independent APK local records exceed signed extent"))?;
    const VERITY_PAGE: u64 = 4096;
    if padding != 0 && (padding >= VERITY_PAGE || block % VERITY_PAGE != 0) {
        return Err(fail("unexpected padding before the APK Signing Block"));
    }

    source.rewind()?;
    signature.seek(SeekFrom::Start(unsigned_cd))?;
    let mut zeros = [0; VERITY_PAGE as usize];
    let zeros = &mut zeros[..padding as usize];
    signature.read_exact(zeros)?;
    if zeros.iter().any(|&b| b != 0) {
        return Err(fail("nonzero padding before the APK Signing Block"));
    }

    copy_exact(source, replay, unsigned_cd)?;
    replay.write_all(zeros)?;
    copy_exact(signature, replay, signed_cd - block)?;
    // Preserve every independent-build byte after the local records, except the
    // four EOCD bytes pointing at the now-shifted central directory.
    copy_exact(source, replay, unsigned_eocd - unsigned_cd + 16)?;
    let mut old_offset = [0; 4];
    source.read_exact(&mut old_offset)?;
    if u64::from(u32::from_le_bytes(old_offset)) != unsigned_cd {
        return Err(fail("unsigned APK central directory moved during signature replay"));
    }
    replay.write_all(&u32::try_from(signed_cd)?.to_le_bytes())?;
    io::copy(source, replay)?;
    Ok(())
}

fn same_bytes(left: &mut File, right: &mut File) -> Result<bool> {
    left.rewind()?;
    right.rewind()?;
    let mut remaining = left.metadata()?.len();
    if remaining != right.metadata()?.len() {
        return Ok(false);
    }
    let (mut a, mut b) = ([0; 32 * 1024], [0; 32 * 1024]);
    while remaining != 0 {
        let n = remaining.min(a.len() as u64) as usize;
        left.read_exact(&mut a[..n])?;
        right.read_exact(&mut b[..n])?;
        if a[..n] != b[..n] {
            return Ok(false);
        }
        remaining -= n as u64;
    }
    Ok(left.read(&mut a[..1])? == 0 && right.read(&mut b[..1])? == 0)
}

pub(crate) fn reproducible_cli(root: &Path, mut args: Args) -> Result<()> {
    let (mut sdk, mut signed, mut unsigned) = (None, None, None);
    while let Some(flag) = args.next()? {
        let destination = match flag.as_str() {
            "--sdk" => &mut sdk,
            "--apk" => &mut signed,
            "--unsigned" => &mut unsigned,
            _ => return Err(fail(format!("unknown verify-reproducible option: {flag}"))),
        };
        if destination.is_some() { return Err(fail(format!("repeated {flag}"))) }
        *destination = Some(args.path(&flag)?);
    }
    let signed = signed.ok_or_else(|| fail("verify-reproducible requires --apk SIGNED"))?;
    let unsigned = unsigned.ok_or_else(|| fail("verify-reproducible requires --unsigned independently built APK"))?;
    let revision = exact_tag(root)?;
    let sdk = Sdk::new(sdk)?;
    let mut signed = File::open(signed)?;
    let mut unsigned = File::open(unsigned)?;
    let signed_sha = archive::sha256_file(&mut signed)?;
    let unsigned_sha = archive::sha256_file(&mut unsigned)?;
    let stage = Scratch::new(&root.join("build/xtask"))?;
    let replay_path = stage.path().join("signature-replay.apk");
    let mut replay = private_file(&replay_path)?;
    replay_signing_block(&mut unsigned, &mut signed, &mut replay)?;
    if !same_bytes(&mut signed, &mut replay)? {
        return Err(fail("independent unsigned build does not reproduce the developer-signed APK byte for byte"));
    }
    // Only the owned replay path goes to SDK tools. It has the unsigned build's
    // exact local entry offsets and must be byte-identical to the pinned signed APK.
    if verify_owned(root, &sdk, &replay_path, &mut replay, &revision, &signed_sha)?.sha256 != signed_sha
        || archive::sha256_file(&mut signed)? != signed_sha || archive::sha256_file(&mut unsigned)? != unsigned_sha
    {
        return Err(fail("an APK changed during reproducibility verification"));
    }
    let report = serde_json::to_string_pretty(&serde_json::json!({
        "tag": format!("v{VERSION}"), "commit": revision, "sha256": signed_sha,
        "unsignedSha256": unsigned_sha, "byteForByte": true, "signerSha256": SIGNER,
    }))?;
    recheck_revision(root, &revision)?;
    println!("{report}");
    Ok(())
}

pub(crate) fn prepare_cli(root: &Path, mut args: Args) -> Result<()> {
    let (mut sdk, mut path, mut out) = (None, None, None);
    let (mut revision, mut input_sha, mut tool_sha, mut expected_output_sha) = (None, None, None, None);
    while let Some(flag) = args.next()? {
        match flag.as_str() {
            "--apk" => path = Some(args.path(&flag)?),
            "--out" => out = Some(args.path(&flag)?),
            "--sdk" => sdk = Some(args.path(&flag)?),
            "--source-revision" => revision = Some(args.string(&flag)?),
            "--input-sha256" => input_sha = Some(args.string(&flag)?),
            "--zipalign-sha256" => tool_sha = Some(args.string(&flag)?),
            "--expected-output-sha256" => expected_output_sha = Some(args.string(&flag)?),
            _ => return Err(fail(format!("unknown prepare-release option: {flag}"))),
        }
    }
    let input = path.ok_or_else(|| fail("prepare-release requires --apk UNSIGNED"))?;
    let output = out.ok_or_else(|| fail("prepare-release requires --out APK"))?;
    let revision = revision.filter(|s| hex(s, 40)).ok_or_else(|| fail("provide a full --source-revision"))?;
    let input_sha = input_sha.filter(|s| hex(s, 64)).ok_or_else(|| fail("provide --input-sha256"))?;
    let tool_sha = tool_sha.filter(|s| hex(s, 64)).ok_or_else(|| fail("provide --zipalign-sha256"))?;
    if expected_output_sha.as_deref().is_some_and(|s| !hex(s, 64)) {
        return Err(fail("invalid --expected-output-sha256"));
    }
    match output.symlink_metadata() {
        Ok(_) => return Err(fail(format!("candidate output already exists: {}", output.display()))),
        Err(err) if err.kind() == io::ErrorKind::NotFound => {}
        Err(err) => return Err(err.into()),
    }
    // Private preparation accepts an untagged APK from a separate checkout.
    // Bind the claimed source revision to the input APK, not to this checkout's HEAD.
    let checkout_revision = head(root)?;
    let zipalign = Sdk::new(sdk)?.tool("zipalign")?;
    if archive::sha256(&zipalign)? != tool_sha {
        return Err(fail("zipalign SHA-256 does not match reviewed value"));
    }
    let stage = Scratch::new(output.parent().ok_or_else(|| fail("missing output parent"))?)?;
    let snapshot = stage.path().join("input.apk");
    let mut source = private_file(&snapshot)?;
    io::copy(&mut File::open(&input)?, &mut source)?;
    if archive::sha256_file(&mut source)? != input_sha {
        return Err(fail("input APK SHA-256 does not match reviewed value"));
    }
    let original = Layout::read_file(&mut source)?;
    original.unsigned()?;
    let (entries, original_dex_size) = {
        source.rewind()?;
        let mut zip = ZipArchive::new(&mut source)?;
        archive::check_revision(&mut zip, &revision)?;
        let dex_size = zip.by_name("classes.dex")?.compressed_size();
        (zip.len(), dex_size)
    };
    let candidate = stage.path().join("candidate.apk");
    apk::align(root, &zipalign, "-z", &snapshot, &candidate)?;
    if !candidate.symlink_metadata()?.is_file() {
        return Err(fail("zipalign output must be a regular file, not a symlink"));
    }
    let mut prepared = File::options().read(true).write(true).open(&candidate)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        prepared.set_permissions(fs::Permissions::from_mode(0o600))?;
    }
    let candidate_layout = Layout::read_file(&mut prepared)?;
    candidate_layout.check_alignment()?;
    let changed_hints = original.compare_repacked_files(&candidate_layout, &mut source, &mut prepared)?;
    apk::check_alignment(root, &zipalign, &candidate)?;
    let candidate_dex_size = {
        prepared.rewind()?;
        ZipArchive::new(&mut prepared)?.by_name("classes.dex")?.compressed_size()
    };
    let output_sha = archive::sha256_file(&mut prepared)?;
    if expected_output_sha.as_deref().is_some_and(|s| s != output_sha) {
        return Err(fail("output digest differs from reviewed value"));
    }
    let input_size = source.metadata()?.len();
    let size = prepared.metadata()?.len();
    let report = serde_json::to_string_pretty(&serde_json::json!({
        "source_revision": revision, "input_sha256": input_sha, "zipalign_sha256": tool_sha,
        "output_sha256": output_sha, "output_bytes": size, "saved_bytes": i64::try_from(input_size)? - i64::try_from(size)?,
        "entries": entries, "deflate_hint_changes": changed_hints,
        "original_dex_packed_bytes": original_dex_size, "candidate_dex_packed_bytes": candidate_dex_size,
    }))?;
    prepared.sync_all()?;
    if archive::sha256_file(&mut source)? != input_sha
        || archive::sha256(&input)? != input_sha || archive::sha256(&zipalign)? != tool_sha
        || head(root)? != checkout_revision
    {
        return Err(fail("input APK, zipalign or checkout HEAD changed during preparation"));
    }
    check_owned_path(&candidate, &mut prepared)?;
    // Publish the verified candidate itself, never a subsequent copy or replacement.
    fs::hard_link(&candidate, &output).map_err(|err| fail(format!("could not publish {}: {err}", output.display())))?;
    println!("{report}");
    Ok(())
}
