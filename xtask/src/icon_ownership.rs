//! Baseline platform drawables are immutable; product glyphs belong to the
//! shared UI renderer, not source-set or qualifier overrides in app resources.
use crate::{fail, native_boundary::sha, Args, Result};
use std::{fs, path::Path};

const ANDROID: &str = "http://schemas.android.com/apk/res/android";
const PLATFORM: [(&str, &str); 6] = [
    ("ic_github.xml", "46cd349d917e22cd8e86a15a1658e079668ee5acafa077b28f19745899f842c8"),
    ("ic_qs_quick_save.xml", "529f1ff398afc235ee79d1f81e08155d68f63f4f181c43ad52193a6980ee31f2"),
    ("ic_qs_looping.xml", "4542d191b313a556f708b896779c072bd9be8dba46b12f1363dc9f9d7af58c0b"),
    ("ic_qs_one_shot.xml", "61c2935080dfb6a01eb1cbf66eec067c68b48dbbe60b623de6b4969bac17201e"),
    ("ic_notification_recording.xml", "ef19c6d1906595e1112868c16988723b819177fc515248765702e58d0fed2fda"),
    ("ic_notification_saved.xml", "955919032700d5e0012f8e40e711c7354b81fb8891a9aa3cdb77cefc239766f3"),
];
const BRAND: [&str; 5] = [
    "ic_launcher_background.xml", "ic_launcher_foreground.xml", "ic_launcher_monochrome.xml",
    "reverb_splash_foreground.xml", "reverb_splash_vector.xml",
];

fn inspect_resources(dir: &Path, canonical: &Path) -> Result<()> {
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        let kind = entry.file_type()?;
        if kind.is_dir() { inspect_resources(&path, canonical)?; continue; }
        if kind.is_symlink() {
            return Err(fail(format!("unexpected symlink in app resources: {}", path.display())));
        }
        let name = entry.file_name();
        let id = name.to_str().ok_or_else(|| fail("non-UTF-8 resource name"))?;
        let canonical_file = path.parent() == Some(canonical);
        let drawable_dir = dir.file_name().and_then(|name| name.to_str()).unwrap_or_default();
        // Android resolves all extensions (including .9.png) by resource ID.
        // Reject bitmap/qualifier overrides before the XML-only geometry scan.
        if drawable_dir == "drawable" || drawable_dir.starts_with("drawable-") {
            let resource_id = id.split('.').next();
            if let Some((pinned, _)) = PLATFORM.iter().find(|(file, _)| file.strip_suffix(".xml") == resource_id) {
                if !kind.is_file() || !canonical_file || id != *pinned {
                    return Err(fail(format!("platform icon override: {}", path.display())));
                }
            }
        }
        if !kind.is_file() || path.extension().is_none_or(|ext| ext != "xml") { continue; }
        let platform = PLATFORM.iter().any(|(name, _)| *name == id);
        if canonical_file && (platform || BRAND.contains(&id)) { continue; }
        let text = fs::read_to_string(&path)?;
        let doc = roxmltree::Document::parse(&text)
            .map_err(|err| fail(format!("cannot parse {}: {err}", path.display())))?;
        if doc.descendants().any(|node| node.attribute((ANDROID, "pathData")).is_some()) {
            return Err(fail(format!("app-owned vector geometry: {}", path.display())));
        }
        // Resource aliases can replace a drawable without containing any paths.
        for node in doc.root_element().children().filter(|node| node.has_tag_name("item")) {
            if node.attribute("type") == Some("drawable") && node.attribute("name").is_some_and(|alias| {
                PLATFORM.iter().any(|(file, _)| file.strip_suffix(".xml") == Some(alias))
            }) {
                return Err(fail(format!("platform icon alias: {}", path.display())));
            }
        }
    }
    Ok(())
}

pub(crate) fn verify(root: &Path) -> Result<()> {
    let source = root.join("app/src");
    let canonical = source.join("main/res/drawable");
    for (name, expected) in PLATFORM {
        let file = canonical.join(name);
        if sha(&fs::read(&file)?) != expected {
            return Err(fail(format!("platform icon changed: {}", file.display())));
        }
    }
    for entry in fs::read_dir(source)? {
        let dir = entry?.path().join("res");
        match fs::symlink_metadata(&dir) {
            Ok(meta) if meta.is_dir() => inspect_resources(&dir, &canonical)?,
            Ok(_) => return Err(fail(format!("not a regular source-set resource directory: {}", dir.display()))),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
            Err(err) => return Err(err.into()),
        }
    }
    Ok(())
}

pub(crate) fn cli(root: &Path, mut args: Args) -> Result<()> {
    if let Some(flag) = args.next()? { return Err(fail(format!("unknown verify-icon-ownership option: {flag}"))); }
    verify(root)?;
    println!("Platform icon artwork and app resource ownership verified");
    Ok(())
}
