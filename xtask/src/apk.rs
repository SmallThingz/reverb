//! Native cross-compilation and APK assembly. No Android Gradle/JVM source pipeline.
use crate::archive::{self, Layout, LIB};
use crate::brand;
use crate::components::{APP_ID, CLASSES};
use crate::paint::{self, parse_xml, ANDROID};
use crate::release::RELEASE_DEX_VERSION;
use crate::{command, dex, fail, icon_ownership, publish, release, run, write, Args, Result, Scratch};
use std::collections::BTreeSet;
use std::env;
use std::fs::{self, File};
use std::path::{Path, PathBuf};
use std::process::Command;

pub(crate) const VERSION: &str = env!("CARGO_PKG_VERSION");
pub(crate) const VERSION_CODE: &str = "11";
pub(crate) const MIN_SDK: &str = "28";
pub(crate) const TARGET_SDK: &str = "37";
const BUILD_TOOLS: &str = "37.0.0";
const NDK: &str = "29.0.14206865";
pub(crate) const RUST_TOOLCHAIN: &str = "nightly-2026-06-01";
const MANIFEST: &str = "app/src/main/AndroidManifest.xml";
const APP_RES: &str = "app/src/main/res";
const APP_ASSETS: &str = "app/src/main/assets";

pub(crate) struct Abi {
    pub(crate) name: &'static str,
    triple: &'static str,
    clang_target: &'static str,
    pub(crate) elf_class: u8,
    pub(crate) elf_machine: u16,
}

impl Abi {
    pub(crate) fn library_entry(&self) -> String {
        format!("lib/{}/{LIB}", self.name)
    }
}

pub(crate) const ABIS: &[Abi] = &[
    Abi { name: "armeabi-v7a", triple: "armv7-linux-androideabi", clang_target: "armv7a-linux-androideabi28", elf_class: 1, elf_machine: 40 },
    Abi { name: "arm64-v8a", triple: "aarch64-linux-android", clang_target: "aarch64-linux-android28", elf_class: 2, elf_machine: 183 },
    Abi { name: "x86", triple: "i686-linux-android", clang_target: "i686-linux-android28", elf_class: 1, elf_machine: 3 },
    Abi { name: "x86_64", triple: "x86_64-linux-android", clang_target: "x86_64-linux-android28", elf_class: 2, elf_machine: 62 },
    Abi { name: "riscv64", triple: "riscv64-linux-android", clang_target: "riscv64-linux-android35", elf_class: 2, elf_machine: 243 },
];

pub(crate) struct Sdk(PathBuf);

impl Sdk {
    pub(crate) fn new(provided: Option<PathBuf>) -> Result<Self> {
        let path = provided.or_else(|| env::var_os("ANDROID_HOME").map(PathBuf::from))
            .or_else(|| env::var_os("ANDROID_SDK_ROOT").map(PathBuf::from))
            .or_else(|| env::var_os("HOME").map(|home| PathBuf::from(home).join("Android/Sdk")))
            .ok_or_else(|| fail("set --sdk, ANDROID_HOME or ANDROID_SDK_ROOT"))?;
        Ok(Self(path.canonicalize().map_err(|e| fail(format!("Android SDK {}: {e}", path.display())))?))
    }

    pub(crate) fn tool(&self, tool: &str) -> Result<PathBuf> {
        let dir = self.0.join("build-tools").join(BUILD_TOOLS);
        let filename = if cfg!(windows) && tool == "apksigner" {
            "apksigner.bat".to_owned()
        } else {
            format!("{tool}{}", env::consts::EXE_SUFFIX)
        };
        require_file(&dir.join(filename), "pinned Android Build Tools executable")
    }

    fn platform(&self) -> Result<PathBuf> {
        let platforms = self.0.join("platforms");
        let primary = platforms.join(format!("android-{TARGET_SDK}.0/android.jar"));
        if primary.is_file() {
            return Ok(primary);
        }
        require_file(&platforms.join(format!("android-{TARGET_SDK}/android.jar")), "Android compile platform")
    }

    fn clang(&self) -> Result<PathBuf> {
        let host = match env::consts::OS {
            "linux" => "linux-x86_64",
            "macos" => "darwin-x86_64",
            "windows" => "windows-x86_64",
            other => return Err(fail(format!("Android NDK {NDK} has no host package for {other}"))),
        };
        let clang = self.0.join("ndk").join(NDK).join("toolchains/llvm/prebuilt").join(host).join("bin")
            .join(format!("clang{}", env::consts::EXE_SUFFIX));
        require_file(&clang, "pinned Android NDK Clang")
    }
}

fn require_file(path: &Path, label: &str) -> Result<PathBuf> {
    if !path.is_file() {
        return Err(fail(format!("{label} not found: {}", path.display())));
    }
    Ok(path.to_path_buf())
}

fn pinned_rustc(root: &Path) -> Result<PathBuf> {
    let mut which = command(root, "rustup");
    which.args(["which", "--toolchain", RUST_TOOLCHAIN, "rustc"]);
    let output = String::from_utf8(run(which)?)?;
    let path = output.trim_end_matches(['\r', '\n']);
    if path.contains(['\r', '\n']) || !Path::new(path).is_absolute() {
        return Err(fail("rustup did not return one absolute pinned rustc path"));
    }
    require_file(Path::new(path), "pinned Rust compiler")
}

fn native_path_flags(root: &Path, target_dir: &Path) -> Result<String> {
    // Strip source-location paths from all target crates, not only the final cdylib.
    let home = env::var_os("HOME").or_else(|| env::var_os("USERPROFILE")).map(PathBuf::from);
    let mut flags = Vec::with_capacity(4);
    for (path, mapped) in [
        (Some(root.to_path_buf()), "/reverb"),
        (env::var_os("CARGO_HOME").map(PathBuf::from).or_else(|| home.as_ref().map(|p| p.join(".cargo"))), "/cargo"),
        (env::var_os("RUSTUP_HOME").map(PathBuf::from).or_else(|| home.as_ref().map(|p| p.join(".rustup"))), "/rustup"),
        (Some(target_dir.to_path_buf()), "/reverb-build"),
    ] {
        if let Some(path) = path {
            let path = root.join(path);
            let text = path.to_str().filter(|p| !p.contains(['\u{1f}', '=']))
                .ok_or_else(|| fail(format!("cannot remap Rust source path {}", path.display())))?;
            flags.push(format!("--remap-path-prefix={text}={mapped}"));
        }
    }
    Ok(flags.join("\u{1f}"))
}

fn native_build(root: &Path, target_dir: &Path, clang: &Path, rustc: &Path, abi: &Abi, path_flags: &str) -> Result<PathBuf> {
    let is_riscv = abi.name == "riscv64";
    let mut cmd = command(root, "rustup");
    cmd.args(["run", RUST_TOOLCHAIN, "cargo"]);
    if is_riscv {
        cmd.args(["-Z", "build-std=std,panic_unwind"]);
    }
    cmd.args(["rustc", "--locked", "--package", "reverb-android", "--release", "--lib", "--target", abi.triple]);
    cmd.arg("--target-dir").arg(target_dir);
    let linker = format!("CARGO_TARGET_{}_LINKER", abi.triple.to_ascii_uppercase().replace('-', "_"));
    // build-std also links target crates through bare NDK Clang. Its driver target
    // must reach every target unit; explicit Cargo --target excludes host units.
    cmd.env(linker, clang)
        .env("CARGO_ENCODED_RUSTFLAGS", format!("{path_flags}\u{1f}-Clink-arg=--target={}", abi.clang_target))
        .env("RUSTC", rustc)
        .env("RUSTC_WRAPPER", "")
        .env("RUSTC_WORKSPACE_WRAPPER", "");
    cmd.arg("--")
        .args(["-Clink-arg=-Wl,-z,max-page-size=16384", "-Clink-arg=-Wl,-z,common-page-size=16384",
            "-Clink-arg=-Wl,--no-undefined"])
        .arg(format!("-Clink-arg=-Wl,-soname,{LIB}"));
    eprintln!("Cross-compiling Reverb for {}", abi.name);
    let status = cmd.status().map_err(|e| fail(format!("could not launch the Rust cross toolchain for {}: {e}", abi.name)))?;
    if !status.success() {
        let requirement = if is_riscv { "rust-src" } else { abi.triple };
        return Err(fail(format!("cross-compilation for {} failed ({status}); requires {RUST_TOOLCHAIN} with {requirement}", abi.name)));
    }
    require_file(&target_dir.join(abi.triple).join("release").join(LIB), "Rust Android library")
}

fn manifest(root: &Path) -> Result<String> {
    let input = fs::read_to_string(root.join(MANIFEST))?.replace("${applicationId}", APP_ID);
    if input.contains("${") {
        return Err(fail("unresolved Android manifest placeholder"));
    }
    let doc = parse_xml(&input)?;
    let manifest = doc.root_element();
    if manifest.tag_name().name() != "manifest" {
        return Err(fail("expected <manifest>"));
    }
    let application = manifest.children().find(|n| n.has_tag_name("application"))
        .ok_or_else(|| fail("Android manifest has no application"))?;
    let mut known = BTreeSet::new();
    for node in std::iter::once(application).chain(application.children().filter(|n|
        n.is_element() && matches!(n.tag_name().name(), "activity" | "receiver" | "service" | "provider")
    )) {
        let component = node.attribute((ANDROID, "name")).ok_or_else(|| fail("manifest component has no android:name"))?;
        let name = if let Some(relative) = component.strip_prefix('.') {
            relative
        } else {
            component.strip_prefix(APP_ID).and_then(|s| s.strip_prefix('.')).unwrap_or(component)
        };
        if !known.insert(name) || !CLASSES.iter().any(|c| c.name == name && !c.abstract_class) {
            return Err(fail(format!("missing or duplicate DEX class for manifest component: {component}")));
        }
    }
    let mut additions: Vec<(usize, String)> = Vec::new();
    match manifest.attribute("package") {
        Some(APP_ID) => {}
        Some(id) => return Err(fail(format!("wrong Android manifest package: {id}"))),
        None => additions.push((manifest.range().start + "<manifest".len(), format!(" package=\"{APP_ID}\""))),
    }
    match application.attribute((ANDROID, "extractNativeLibs")) {
        Some("false") => {}
        Some(_) => return Err(fail("Android manifest must map stored native libraries in place")),
        None => additions.push((application.range().start + "<application".len(), " android:extractNativeLibs=\"false\"".into())),
    }
    if application.attribute((ANDROID, "debuggable")).is_some_and(|x| x != "false") {
        return Err(fail("production application manifest cannot be debuggable"));
    }
    let mut output = input;
    additions.sort_unstable_by_key(|(start, _)| std::cmp::Reverse(*start));
    for (offset, attribute) in additions {
        output.insert_str(offset, &attribute);
    }
    // A manifest merger would discard tools: annotations before linking.
    Ok(output.replace(" tools:targetApi=\"tiramisu\"", ""))
}

fn list(path: &Path) -> Result<Vec<PathBuf>> {
    let mut entries = fs::read_dir(path)?.map(|entry| entry.map(|e| e.path())).collect::<std::io::Result<Vec<_>>>()?;
    entries.sort();
    Ok(entries)
}

fn source_git(repo: &Path, args: &[&str]) -> Result<Vec<u8>> {
    let mut git = command(repo, "git");
    for key in ["GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE", "GIT_NAMESPACE",
        "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_CONFIG_COUNT", "GIT_CONFIG_PARAMETERS"]
    {
        git.env_remove(key);
    }
    git.env("GIT_NO_REPLACE_OBJECTS", "1").env("GIT_OPTIONAL_LOCKS", "0");
    git.args(args);
    run(git)
}

fn signed_inputs(root: &Path, revision: &str, ui_res: &Path) -> Result<BTreeSet<PathBuf>> {
    // A clean status alone does not rule out files hidden by ignore rules.
    let mut files = BTreeSet::new();
    let mut add = |repo: &Path, rev: &str, roots: &[&str]| -> Result<()> {
        let mut args = vec!["ls-tree", "-rz", "--name-only", "--full-tree", rev, "--"];
        args.extend_from_slice(roots);
        let out = source_git(repo, &args)?;
        for path in out.split(|&b| b == 0).filter(|path| !path.is_empty()) {
            files.insert(repo.join(std::str::from_utf8(path)?));
        }
        Ok(())
    };
    add(root, revision, &[MANIFEST, APP_RES, APP_ASSETS])?;
    let pin = String::from_utf8(source_git(root, &["rev-parse", "--verify", &format!("{revision}:native-ui")])?)?;
    let ui = root.join("native-ui");
    let reverb_res = ui_res.strip_prefix(&ui)?.to_str().ok_or_else(|| fail("invalid native-ui resource path"))?;
    // Git pathspecs use '/' even on Windows.
    add(&ui, pin.trim(), &["src/main/res", &reverb_res.replace('\\', "/")])?;
    Ok(files)
}

fn require_tracked(path: &Path, tracked: Option<&BTreeSet<PathBuf>>) -> Result<()> {
    if tracked.is_some_and(|files| !files.contains(path)) {
        return Err(fail(format!("signed APK input is not in the pinned Git tree: {}", path.display())));
    }
    Ok(())
}

fn stage_file(path: &Path, dst: &Path, tracked: Option<&BTreeSet<PathBuf>>) -> Result<()> {
    require_tracked(path, tracked)?;
    fs::create_dir_all(dst.parent().ok_or_else(|| fail("missing staging parent"))?)?;
    std::io::copy(&mut File::open(path)?, &mut File::create(dst)?)?;
    Ok(())
}

fn source_type(path: &Path) -> Result<fs::FileType> {
    let kind = path.symlink_metadata()?.file_type();
    if kind.is_symlink() {
        return Err(fail(format!("APK source inputs cannot be symlinks: {}", path.display())));
    }
    Ok(kind)
}

fn stage_res(source: &Path, stage: &Path, tracked: Option<&BTreeSet<PathBuf>>) -> Result<()> {
    if !source_type(source)?.is_dir() {
        return Err(fail(format!("not an Android resource directory: {}", source.display())));
    }
    for dir in list(source)? {
        if !source_type(&dir)?.is_dir() { continue }
        let qualifier = dir.file_name().ok_or_else(|| fail("resource folder has no name"))?;
        for path in list(&dir)? {
            if !source_type(&path)?.is_file() { continue }
            let name = path.file_name().ok_or_else(|| fail("resource file has no name"))?;
            let dst = stage.join(qualifier).join(name);
            if dst.exists() {
                return Err(fail(format!("resource path collision: {}", dst.display())));
            }
            stage_file(&path, &dst, tracked)?;
        }
    }
    Ok(())
}

fn stage_assets(source: &Path, stage: &Path, tracked: Option<&BTreeSet<PathBuf>>) -> Result<()> {
    fs::create_dir_all(stage)?;
    for path in list(source)? {
        let dst = stage.join(path.file_name().ok_or_else(|| fail("asset entry has no name"))?);
        let kind = source_type(&path)?;
        if kind.is_dir() {
            stage_assets(&path, &dst, tracked)?;
        } else if kind.is_file() {
            stage_file(&path, &dst, tracked)?;
        }
    }
    Ok(())
}

fn splash_resources(res: &Path) -> Result<()> {
    // The source themes remain unchanged. Supply only the theme/attrs needed
    // by this app's old AndroidX resource dependency; its JVM code isn't needed.
    write(&res.join("values/xtask_splash.xml"), r#"<resources>
    <attr name="windowSplashScreenBackground" format="color|reference" />
    <attr name="windowSplashScreenAnimatedIcon" format="reference" />
    <attr name="windowSplashScreenAnimationDuration" format="integer" />
    <attr name="postSplashScreenTheme" format="reference" />
    <style name="Theme.SplashScreen" parent="@android:style/Theme.DeviceDefault.Light.NoActionBar">
        <item name="android:windowBackground">@drawable/reverb_compat_starting_window</item>
        <item name="android:windowDrawsSystemBarBackgrounds">true</item>
        <item name="android:fitsSystemWindows">false</item>
    </style>
</resources>
"#)?;
    write(&res.join("values-v31/xtask_splash.xml"), r#"<resources>
    <style name="Theme.SplashScreen" parent="@android:style/Theme.DeviceDefault.DayNight">
        <item name="android:windowNoTitle">true</item>
        <item name="android:windowActionBar">false</item>
        <item name="android:enforceNavigationBarContrast">true</item>
    </style>
</resources>
"#)?;
    write(&res.join("drawable/reverb_compat_starting_window.xml"), format!(r#"<layer-list xmlns:android="{ANDROID}" android:opacity="opaque">
    <item android:drawable="?attr/windowSplashScreenBackground" />
    <item android:width="288dp" android:height="288dp" android:gravity="center"
        android:drawable="?attr/windowSplashScreenAnimatedIcon" />
    <item android:width="410dp" android:height="410dp" android:gravity="center">
        <shape android:shape="oval">
            <solid android:color="@android:color/transparent" />
            <stroke android:width="109dp" android:color="?attr/windowSplashScreenBackground" />
        </shape>
    </item>
</layer-list>
"#))
}

fn relative<'a>(paths: &'a [PathBuf], stage: &'a Path) -> impl Iterator<Item = &'a Path> {
    paths.iter().map(move |p| p.strip_prefix(stage).expect("owned staging path"))
}

fn compile_resources(stage: &Path, aapt2: &Path, module: &str) -> Result<Vec<PathBuf>> {
    let resources = stage.join("res").join(module);
    let mut inputs = Vec::new();
    for folder in list(&resources)? {
        inputs.extend(list(&folder)?);
    }
    let output = stage.join("compiled").join(module);
    fs::create_dir_all(&output)?;
    let mut compile = command(stage, aapt2);
    compile.args(["compile", "--no-crunch", "-o"])
        .arg(output.strip_prefix(stage)?).args(relative(&inputs, stage));
    run(compile)?;
    list(&output)
}

fn aapt_resources(root: &Path, stage: &Path, sdk: &Sdk, signed_revision: Option<&str>) -> Result<PathBuf> {
    let aapt2 = sdk.tool("aapt2")?;
    let platform = sdk.platform()?;
    let ui_res = root.join(brand::UI_APP).join("src/main/res");
    let tracked = signed_revision.map(|rev| signed_inputs(root, rev, &ui_res)).transpose()?;
    let tracked = tracked.as_ref();
    require_tracked(&root.join(MANIFEST), tracked)?;
    if !source_type(&root.join(MANIFEST))?.is_file() {
        return Err(fail("Android manifest is not a regular file"));
    }
    write(&stage.join("AndroidManifest.xml"), manifest(root)?)?;
    for (module, source) in [
        ("library", root.join("native-ui/src/main/res")),
        ("reverb_ui", ui_res),
        ("app", root.join(APP_RES)),
    ] {
        stage_res(&source, &stage.join("res").join(module), tracked)?;
    }
    let assets = root.join(APP_ASSETS);
    let has_assets = match assets.symlink_metadata() {
        Ok(meta) if meta.is_dir() => {
            stage_assets(&assets, &stage.join("assets"), tracked)?;
            true
        }
        Ok(_) => return Err(fail("Android assets path is not a directory")),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => false,
        Err(err) => return Err(err.into()),
    };
    let generated = stage.join("res/generated");
    paint::foreground_resources(&generated)?;
    splash_resources(&generated)?;
    let mut base = Vec::new();
    for module in ["library", "reverb_ui", "generated"] {
        base.extend(compile_resources(stage, &aapt2, module)?);
    }
    let app = compile_resources(stage, &aapt2, "app")?;
    let mut link = command(stage, aapt2);
    link.args(["link", "-o", "resources.apk", "--manifest", "AndroidManifest.xml", "-I"])
        .arg(platform)
        .args(["--min-sdk-version", MIN_SDK, "--target-sdk-version", TARGET_SDK,
            "--version-code", VERSION_CODE, "--version-name", VERSION, "-0", "arsc", "--auto-add-overlay"])
        .args(relative(&base, stage));
    // AGP gave app translations and styles precedence over identically named
    // library resources. Link them as overlays, including same-qualifier values.
    for path in relative(&app, stage) {
        link.arg("-R").arg(path);
    }
    if has_assets {
        link.args(["-A", "assets"]);
    }
    run(link)?;
    Ok(stage.join("resources.apk"))
}

fn align_cmd(root: &Path, tool: &Path, option: &str) -> Command {
    let mut cmd = command(root, tool);
    cmd.args([option, "-P", "16", "4"]);
    cmd
}

pub(crate) fn align(root: &Path, tool: &Path, option: &str, src: &Path, dst: &Path) -> Result<()> {
    let mut cmd = align_cmd(root, tool, option);
    cmd.arg(src).arg(dst);
    run(cmd)?;
    Ok(())
}

pub(crate) fn check_alignment(root: &Path, tool: &Path, path: &Path) -> Result<()> {
    let mut cmd = align_cmd(root, tool, "-c");
    cmd.arg(path);
    run(cmd)?;
    Ok(())
}

pub(crate) fn build_cli(root: &Path, mut args: Args) -> Result<()> {
    let (mut sdk, mut out, mut sign) = (None, None, false);
    while let Some(flag) = args.next()? {
        match flag.as_str() {
            "--sdk" => sdk = Some(args.path(&flag)?),
            "--out" => out = Some(args.path(&flag)?),
            "--sign" => sign = true,
            "--dex-version" => {
                if args.string(&flag)? != RELEASE_DEX_VERSION {
                    return Err(fail(format!("production APKs require DEX {RELEASE_DEX_VERSION}")));
                }
            }
            _ => return Err(fail(format!("unknown apk option: {flag}"))),
        }
    }
    let output = out.ok_or_else(|| fail("apk requires --out APK"))?;
    if output.symlink_metadata().is_ok() {
        return Err(fail(format!("APK output already exists: {}", output.display())));
    }
    let abis: Vec<&Abi> = ABIS.iter().collect();
    let sdk = Sdk::new(sdk)?;
    let clang = sdk.clang()?;
    let zipalign = sdk.tool("zipalign")?;
    let signing = if sign { Some(release::Signing::new(root, &sdk)?) } else { None };
    let revision = if sign { release::exact_tag(root)? } else { release::head(root)? };
    let rustc = pinned_rustc(root)?;
    let dex = dex::generate(RELEASE_DEX_VERSION)?;
    brand::assets(root, true, true)?;
    icon_ownership::verify(root)?;
    let stage = Scratch::new(&root.join("build/xtask"))?;
    let apk = aapt_resources(root, stage.path(), &sdk, sign.then_some(revision.as_str()))?;
    let target_dir = stage.path().join("cargo");
    let path_flags = native_path_flags(root, &target_dir)?;
    let mut libs = Vec::with_capacity(abis.len());
    for &abi in &abis {
        let path = native_build(root, &target_dir, &clang, &rustc, abi, &path_flags)?;
        let mut file = File::open(&path)?;
        let size = file.metadata()?.len();
        archive::check_elf(&mut file, size, abi).map_err(|err| fail(format!("{}: {err}", path.display())))?;
        crate::elf_contract::check(&mut file, 0, size, abi).map_err(|err| fail(format!("{}: {err}", path.display())))?;
        libs.push((abi, file));
    }
    archive::append(&apk, &dex, &libs, &revision)?;
    let aligned = stage.path().join("aligned.apk");
    align(root, &zipalign, "-f", &apk, &aligned)?;
    check_alignment(root, &zipalign, &aligned)?;
    let layout = Layout::read(&aligned)?;
    layout.check_alignment()?;
    layout.unsigned()?;
    layout.check_inventory(&abis)?;
    archive::check_files(&aligned, &revision, &abis, Some(&dex))?;
    release::check_badging(root, &sdk, &aligned)?;
    let final_apk = if let Some(signing) = signing {
        if release::exact_tag(root)? != revision {
            return Err(fail("source changed between APK assembly and signing"));
        }
        let signed = stage.path().join("signed.apk");
        signing.sign(root, &aligned, &signed)?;
        release::verify(root, &sdk, &signed)?;
        if release::exact_tag(root)? != revision {
            return Err(fail("source changed between signed APK verification and publication"));
        }
        signed
    } else {
        aligned
    };
    publish(&final_apk, &output)?;
    println!("Wrote {} APK: {}", if sign { "signed" } else { "unsigned" }, output.display());
    Ok(())
}
