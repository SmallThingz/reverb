//! Recover the separately owned, pinned UI/resource checkout from an offline bundle.
use crate::{archive, command, fail, run, Args, Result, Scratch};
use serde_json::Value;
use std::collections::BTreeSet;
use std::fs;
use std::io;
use std::path::Path;
use std::process::Command;

const MODULE: &str = "native-ui";
const PIN: &str = "third_party/native-ui.json";
const BUNDLE: &str = "third_party/native-ui.bundle";
const URL_KEY: &str = "submodule.native-ui.url";

fn git_command(path: &Path) -> Command {
    let mut child = command(path, "git");
    // Target the requested checkout even when called from a Git hook. Status in
    // --check mode must not refresh the index on disk.
    child.arg("--no-optional-locks");
    for key in ["GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE",
        "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_PREFIX",
        "GIT_QUARANTINE_PATH", "GIT_NAMESPACE", "GIT_SHALLOW_FILE",
        "GIT_CONFIG", "GIT_CONFIG_COUNT", "GIT_CONFIG_PARAMETERS"]
    {
        child.env_remove(key);
    }
    child.env("GIT_NO_REPLACE_OBJECTS", "1");
    child
}

fn git(path: &Path, args: &[&str]) -> Result<String> {
    let mut child = git_command(path);
    child.args(args);
    Ok(String::from_utf8(run(child)?)?.trim_end_matches(['\r', '\n']).to_owned())
}

fn hex(value: &str, len: usize) -> bool {
    value.len() == len && value.bytes().all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
}

fn require_root(path: &Path) -> Result<()> {
    // rev-parse alone would discover an enclosing checkout for a source archive.
    path.join(".git").symlink_metadata()
        .map_err(|e| fail(format!("expected Reverb Git metadata at {}: {e}", path.display())))?;
    let top = git(path, &["rev-parse", "--show-toplevel"])?;
    if Path::new(&top).canonicalize()? != path.canonicalize()? {
        return Err(fail("expected Reverb to be the Git checkout root"));
    }
    Ok(())
}

fn check_root_pin(path: &Path, commit: &str) -> Result<bool> {
    match path.join(".git").symlink_metadata() {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(false), // source archive
        Err(e) => return Err(e.into()),
        Ok(_) => {}
    }
    require_root(path)?;
    let expected = format!("160000 {commit} 0\t{MODULE}\0");
    if git(path, &["ls-files", "--stage", "-z", "--", MODULE])? != expected {
        return Err(fail("native-ui Git index pin does not match the offline bundle"));
    }
    Ok(true)
}

fn recheck_inputs(root: &Path, pin: &[u8], modules: Option<&[u8]>, commit: &str, parent_is_git: bool) -> Result<()> {
    if fs::read(root.join(PIN))? != pin || check_root_pin(root, commit)? != parent_is_git
        || match modules {
            Some(expected) => fs::read(root.join(".gitmodules"))? != expected,
            None => false,
        }
    {
        return Err(fail("native-ui bootstrap metadata changed; existing checkout preserved"));
    }
    Ok(())
}

fn check_checkout(path: &Path, commit: &str) -> Result<()> {
    if path.is_symlink() || !path.join(".git").exists() {
        return Err(fail("native-ui is not an independent checkout; existing path preserved"));
    }
    let local = git(path, &["rev-parse", "--show-toplevel"])?;
    if Path::new(&local).canonicalize()? != path.canonicalize()?
        || git(path, &["rev-parse", "--verify", "HEAD"])? != commit
        || !git(path, &["status", "--porcelain=v1", "--untracked-files=all", "--ignore-submodules=none"])?.is_empty()
    {
        return Err(fail("native-ui has a different revision or local changes; existing checkout preserved"));
    }
    Ok(())
}

fn empty(path: &Path) -> Result<bool> {
    match path.symlink_metadata() {
        Ok(m) if m.is_dir() && !m.file_type().is_symlink() => {
            Ok(fs::read_dir(path)?.next().transpose()?.is_none())
        }
        Ok(_) => Err(fail("native-ui path conflicts with an existing file or symlink")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(true),
        Err(e) => Err(e.into()),
    }
}

pub(crate) fn cli(root: &Path, mut args: Args) -> Result<()> {
    let mut check = false;
    while let Some(flag) = args.next()? {
        match flag.as_str() {
            "--check" => check = true,
            "--help" | "-h" => {
                println!("Usage: xtask bootstrap-ui [--check]\nRestore the pinned native-ui checkout offline, or verify it without writing.");
                return Ok(());
            }
            _ => return Err(fail(format!("unknown bootstrap-ui option: {flag}"))),
        }
    }
    let pin = fs::read(root.join(PIN))?;
    let config: Value = serde_json::from_slice(&pin)?;
    if config["schema"].as_u64() != Some(1) || config["path"].as_str() != Some(MODULE)
        || config["bundle"].as_str() != Some(BUNDLE)
    {
        return Err(fail("unsupported native-ui bundle pin"));
    }
    let commit = config["commit"].as_str().filter(|s| hex(s, 40))
        .ok_or_else(|| fail("invalid native-ui pin commit"))?;
    let checksum = config["bundle_sha256"].as_str().filter(|s| hex(s, 64))
        .ok_or_else(|| fail("invalid native-ui pin digest"))?;
    let bundle = root.join(BUNDLE);
    if !bundle.is_file() || archive::sha256(&bundle)? != checksum {
        return Err(fail("native-ui bundle digest does not match its pin"));
    }
    let mut heads = git_command(root);
    heads.args(["bundle", "list-heads"]).arg(&bundle);
    if !String::from_utf8(run(heads)?)?.lines().any(|line| line.split_whitespace().next() == Some(commit)) {
        return Err(fail("native-ui bundle does not advertise the pinned commit"));
    }
    let parent_is_git = check_root_pin(root, commit)?;
    let module = root.join(MODULE);
    let initialized = empty(&module)?;
    let modules = if !check && (initialized || parent_is_git) {
        Some(fs::read(root.join(".gitmodules"))?)
    } else { None };
    if initialized {
        if check {
            return Err(fail("native-ui checkout is missing; run xtask bootstrap-ui"));
        }
        let scratch = Scratch::new(root)?;
        let child = scratch.path().join(MODULE);
        fs::create_dir(&child)?;
        git(&child, &["init", "--quiet", "--object-format=sha1"])?;
        let mut import = git_command(&child);
        import.args(["bundle", "unbundle"]).arg(&bundle);
        run(import)?;
        git(&child, &["checkout", "--quiet", "--detach", commit])?;
        check_checkout(&child, commit)?;
        // The bundle is only the offline transport; standard submodule commands
        // must still use the published locator. Never overwrite existing overrides.
        let mut locator = git_command(root);
        locator.args(["config", "--file"]).arg(root.join(".gitmodules")).args(["--get", URL_KEY]);
        let url = String::from_utf8(run(locator)?)?;
        let url = url.trim_end_matches(['\r', '\n']);
        if url.is_empty() {
            return Err(fail("native-ui upstream locator is empty"));
        }
        git(&child, &["remote", "add", "--", "origin", url])?;
        recheck_inputs(root, &pin, modules.as_deref(), commit, parent_is_git)?;
        if archive::sha256(&bundle)? != checksum || !empty(&module)? {
            return Err(fail("native-ui bootstrap inputs changed during offline import; existing work preserved"));
        }
        #[cfg(windows)]
        match fs::remove_dir(&module) {
            Ok(()) => {},
            Err(e) if e.kind() == io::ErrorKind::NotFound => {},
            Err(e) => return Err(e.into()),
        }
        // On Unix, rename replaces only an empty directory, not a nonempty tree,
        // file, or symlink. Windows requires the destination to be absent.
        fs::rename(&child, &module)?;
    }
    check_checkout(&module, commit)?;
    recheck_inputs(root, &pin, modules.as_deref(), commit, parent_is_git)?;
    if parent_is_git && !check {
        git(root, &["submodule", "init", "--", MODULE])?;
        // init may have encountered concurrent parent edits; don't migrate any
        // Git directory using inputs that no longer describe the accepted pin.
        recheck_inputs(root, &pin, modules.as_deref(), commit, parent_is_git)?;
        check_checkout(&module, commit)?;
        git(root, &["submodule", "absorbgitdirs", "--", MODULE])?;
        check_checkout(&module, commit)?;
    }
    recheck_inputs(root, &pin, modules.as_deref(), commit, parent_is_git)?;
    println!("{}", serde_json::json!({
        "status": "ready", "commit": commit, "bundle_sha256": checksum,
        "initialized": initialized, "parent_gitlink_verified": parent_is_git,
    }));
    Ok(())
}

/// F-Droid's recursive update can request historical gitlinks, not just the
/// one restored by the offline bundle. Check reachability in a disposable repo.
pub(crate) fn check_fdroid_submodule_cli(root: &Path, mut args: Args) -> Result<()> {
    const USAGE: &str = "Usage: xtask check-fdroid-submodule PREVIOUS CANDIDATE";
    let previous = args.next()?.ok_or_else(|| fail(USAGE))?;
    if matches!(previous.as_str(), "-h" | "--help") {
        println!("{USAGE}");
        return Ok(());
    }
    let candidate = args.next()?.ok_or_else(|| fail(USAGE))?;
    if args.next()?.is_some() {
        return Err(fail(USAGE));
    }
    require_root(root)?;
    let commit = |rev: &str| git(root, &["rev-parse", "--verify", "--end-of-options", &format!("{rev}^{{commit}}")]);
    let (base, tip) = (commit(&previous)?, commit(&candidate)?);
    if git(root, &["rev-parse", "--is-shallow-repository"])? == "true" {
        return Err(fail("Use a full parent checkout to inspect historical native-ui pins"));
    }
    let rows = git(root, &["log", "--full-history", "-m", "--root", "--raw", "--no-abbrev",
        "--no-renames", "--no-color", "--format=", &format!("{base}..{tip}"), "--", MODULE])?;
    let mut pins = BTreeSet::new();
    let mut record = |pin: &str| -> Result<()> {
        if !hex(pin, 40) && !hex(pin, 64) {
            return Err(fail("malformed native-ui gitlink in parent history"));
        }
        pins.insert(pin.to_owned());
        Ok(())
    };
    for row in rows.lines().filter(|line| line.starts_with(':')) {
        let mut fields = row.split_whitespace();
        if fields.nth(1) == Some("160000") {
            record(fields.nth(1).ok_or_else(|| fail("missing native-ui history gitlink"))?)?;
        }
    }
    for rev in [&base, &tip] {
        let entry = git(root, &["ls-tree", rev, "--", MODULE])?;
        let mut fields = entry.split_whitespace();
        if fields.next() == Some("160000") {
            record(fields.nth(1).ok_or_else(|| fail("missing native-ui endpoint gitlink"))?)?;
        }
    }
    if pins.is_empty() {
        return Ok(());
    }
    let url = git(root, &["config", "--blob", &format!("{tip}:.gitmodules"), "--get", URL_KEY])?;
    if url.is_empty() {
        return Err(fail("native-ui upstream locator is empty"));
    }
    let scratch = Scratch::new(&std::env::temp_dir())?;
    let object_format = git(root, &["rev-parse", "--show-object-format"])?;
    git(scratch.path(), &["init", "--quiet", "--bare", &format!("--object-format={object_format}")])?;
    let mut fetch = git_command(scratch.path());
    fetch.args(["fetch", "--quiet", "--no-tags", "--no-recurse-submodules", "--", &url]).args(&pins);
    run(fetch).map_err(|e| fail(format!(
        "Cannot fetch required historical native-ui pins from {url} for {previous}..{candidate}. \
         Preserve the parent gitlinks and restore any missing child commit.\n{e}"
    )))?;
    println!("Fetched {} distinct native-ui pins for {previous}..{candidate}.", pins.len());
    Ok(())
}
