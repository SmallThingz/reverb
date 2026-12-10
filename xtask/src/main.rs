mod apk;
mod archive;
mod bootstrap;
mod brand;
mod components;
mod dex;
mod dex_compat;
mod elf_contract;
mod icon_ownership;
mod native_boundary;
mod parity_oracle;
mod paint;
mod release;

use std::error::Error;
use std::ffi::OsString;
use std::fs::{self, File, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};

type Result<T> = std::result::Result<T, Box<dyn Error + Send + Sync>>;

fn fail(msg: impl Into<String>) -> Box<dyn Error + Send + Sync> {
    Box::new(io::Error::other(msg.into()))
}

const HELP: &str = "\
Reverb's Rust Android tooling. Run from the repository: cargo run --locked -p xtask -- <command>
  apk --out APK [--sdk DIR] [--sign] [--dex-version 039]
  dex --out FILE [--dex-version 035|039]
  brand [--check] [--android-only]
  brand-plate [--check]
  bootstrap-ui [--check]
  check-fdroid-submodule PREVIOUS CANDIDATE
  verify-release --apk APK [--sdk DIR]
  verify-reproducible --apk SIGNED --unsigned APK [--sdk DIR]
  prepare-release --apk UNSIGNED --out APK --source-revision REV --input-sha256 DIGEST
      --zipalign-sha256 DIGEST [--expected-output-sha256 DIGEST] [--sdk DIR]
  verify-native-boundary --apk APK --output NEW_REPORT
      [--dependencies HISTORICAL_REPORT [--legacy-compatibility-manifest FILE] [--root FROZEN_TREE]]
  verify-parity-oracle [--root FROZEN_TREE]
  verify-icon-ownership

APK builds all five baseline ABIs from locked source in a non-debuggable release profile.
--sign builds from a clean exact version tag; uses RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD,
RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD from the environment (never from CLI arguments).
Native builds use the source-pinned nightly; RISC-V also requires its rust-src component.
Run bootstrap-ui after a plain clone, before apk, brand or brand-plate.
The parity oracle reads frozen historical sources; it is not Rust runtime acceptance.
ANDROID_HOME or ANDROID_SDK_ROOT selects the SDK if --sdk is omitted.
";

struct Args(std::vec::IntoIter<OsString>);

impl Args {
    fn next(&mut self) -> Result<Option<String>> {
        self.0.next().map(|s| s.into_string().map_err(|s| fail(format!("invalid option: {s:?}")))).transpose()
    }

    fn value(&mut self, flag: &str) -> Result<OsString> {
        self.0.next().ok_or_else(|| fail(format!("{flag} requires a value")))
    }

    fn string(&mut self, flag: &str) -> Result<String> {
        self.value(flag)?.into_string().map_err(|_| fail(format!("{flag} requires UTF-8 text")))
    }

    fn path(&mut self, flag: &str) -> Result<PathBuf> {
        std::path::absolute(PathBuf::from(self.value(flag)?)).map_err(Into::into)
    }
}

fn run(mut command: Command) -> Result<Vec<u8>> {
    let label = command.get_program().to_string_lossy().into_owned();
    let out = command.output().map_err(|err| fail(format!("could not run {label}: {err}")))?;
    if !out.status.success() {
        return Err(fail(format!(
            "{label} failed ({}):\n{}{}",
            out.status, String::from_utf8_lossy(&out.stdout), String::from_utf8_lossy(&out.stderr),
        )));
    }
    Ok(out.stdout)
}

fn command(root: &Path, program: impl AsRef<std::ffi::OsStr>) -> Command {
    let mut command = Command::new(program);
    command.current_dir(root);
    for key in ["RELEASE_STORE_PASSWORD", "RELEASE_KEY_PASSWORD"] {
        command.env_remove(key);
    }
    command
}

fn write(path: &Path, bytes: impl AsRef<[u8]>) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    fs::write(path, bytes).map_err(|err| fail(format!("could not write {}: {err}", path.display())))
}

struct Scratch(PathBuf);

impl Scratch {
    fn new(parent: &Path) -> Result<Self> {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        fs::create_dir_all(parent)?;
        loop {
            let path = parent.join(format!(
                ".reverb-xtask-{}-{}",
                std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed),
            ));
            let mut builder = fs::DirBuilder::new();
            #[cfg(unix)]
            {
                use std::os::unix::fs::DirBuilderExt;
                builder.mode(0o700);
            }
            match builder.create(&path) {
                Ok(()) => return Ok(Self(path)),
                Err(err) if err.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(err) => return Err(err.into()),
            }
        }
    }

    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        if let Err(err) = fs::remove_dir_all(&self.0) {
            if err.kind() != io::ErrorKind::NotFound {
                eprintln!("Could not clean owned scratch directory {}: {err}", self.0.display());
            }
        }
    }
}

fn publish(source: &Path, out: &Path) -> Result<()> {
    let parent = out.parent().ok_or_else(|| fail("missing output parent"))?;
    let staging = Scratch::new(parent)?;
    let temp = staging.path().join("artifact");
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&temp)?;
    io::copy(&mut File::open(source)?, &mut file)?;
    file.sync_all()?;
    drop(file);
    // Output becomes visible in one operation, and a concurrent publisher cannot be overwritten.
    fs::hard_link(&temp, out).map_err(|err| fail(format!("could not publish {}: {err}", out.display())))?;
    Ok(())
}

fn real_main() -> Result<()> {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .parent().ok_or_else(|| fail("xtask is not inside the repository"))?;
    let mut args = Args(std::env::args_os().skip(1).collect::<Vec<_>>().into_iter());
    match args.next()?.as_deref() {
        None | Some("-h" | "--help" | "help") => print!("{HELP}"),
        Some("apk") => apk::build_cli(root, args)?,
        Some("verify-release") => release::verify_cli(root, args)?,
        Some("verify-reproducible") => release::reproducible_cli(root, args)?,
        Some("prepare-release") => release::prepare_cli(root, args)?,
        Some("bootstrap-ui") => bootstrap::cli(root, args)?,
        Some("check-fdroid-submodule") => bootstrap::check_fdroid_submodule_cli(root, args)?,
        Some("verify-native-boundary") => native_boundary::cli(root, args)?,
        Some("verify-parity-oracle") => parity_oracle::cli(root, args)?,
        Some("verify-icon-ownership") => icon_ownership::cli(root, args)?,
        Some("brand-plate") => {
            let mut check = false;
            while let Some(flag) = args.next()? {
                match flag.as_str() {
                    "--check" => check = true,
                    _ => return Err(fail(format!("unknown brand-plate option: {flag}"))),
                }
            }
            let count = brand::plate_assets(root, check)?;
            println!("{} {count} brand plate assets", if check { "Verified" } else { "Updated" });
        }
        Some("brand") => {
            let (mut check, mut android_only) = (false, false);
            while let Some(flag) = args.next()? {
                match flag.as_str() {
                    "--check" => check = true,
                    "--android-only" => android_only = true,
                    _ => return Err(fail(format!("unknown brand option: {flag}"))),
                }
            }
            let count = brand::assets(root, check, android_only)?;
            println!("{} {count} generated brand assets", if check { "Verified" } else { "Updated" });
        }
        Some("dex") => {
            let (mut output, mut version) = (None, release::RELEASE_DEX_VERSION.to_owned());
            while let Some(flag) = args.next()? {
                match flag.as_str() {
                    "--out" => output = Some(args.path(&flag)?),
                    "--dex-version" => version = args.string(&flag)?,
                    _ => return Err(fail(format!("unknown dex option: {flag}"))),
                }
            }
            let output = output.ok_or_else(|| fail("dex requires --out FILE"))?;
            let bytes = dex::generate(&version)?;
            let scratch = Scratch::new(&root.join("build/xtask"))?;
            let path = scratch.path().join("classes.dex");
            write(&path, bytes)?;
            publish(&path, &output)?;
            println!("Wrote DEX {version} to {}", output.display());
        }
        Some(other) => return Err(fail(format!("unknown command: {other}; run with --help"))),
    }
    Ok(())
}

fn main() -> std::process::ExitCode {
    match real_main() {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("xtask: {err}");
            std::process::ExitCode::FAILURE
        }
    }
}
