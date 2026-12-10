//! Verify the frozen v0.1.2 renderer/oracle provenance without Gradle or a
//! Compose compiler. This is a historical source gate, not visual acceptance.
use crate::{fail, native_boundary::sha, Args, Result};
use regex::{NoExpand, Regex};
use serde_json::Value;
use std::{borrow::Cow, collections::BTreeMap, fs, path::Path};

const MAIN: &str = "src/main/java/app/smallthingz/reverb/";
const QA: &str = "src/reliability/java/app/smallthingz/reverb/";

fn unique_index(text: &str, marker: &str) -> Result<usize> {
    let mut hits = text.match_indices(marker);
    let (index, _) = hits.next().ok_or_else(|| fail(format!("missing exact seam: {marker:?}")))?;
    if hits.next().is_some() { return Err(fail(format!("nonunique exact seam: {marker:?}"))); }
    Ok(index)
}

fn word_regex(symbol: &str) -> Result<Regex> {
    Ok(Regex::new(&format!(r"\b{}\b", regex::escape(symbol)))?)
}

fn pin(bytes: &[u8], expected: &str, subject: &str) -> Result<()> {
    if sha(bytes) != expected { return Err(fail(format!("frozen parity provenance changed: {subject}"))); }
    Ok(())
}

fn retained_source(path: &Path) -> Result<Vec<u8>> {
    fs::read(path).map_err(|err| fail(format!(
        "verify-parity-oracle requires retained historical baseline sources and provenance metadata; use --root FROZEN_TREE after legacy removal (not a Rust runtime acceptance gate); cannot read {}: {err}",
        path.display(),
    )))
}

fn map(root: &Path, file: &str, hash: &str) -> Result<Value> {
    let bytes = retained_source(&root.join("scripts").join(file))?;
    pin(&bytes, hash, file)?;
    Ok(serde_json::from_slice(&bytes)?)
}

fn fields(value: &Value) -> Result<impl Iterator<Item = (&String, &Value)>> {
    Ok(value.as_object().ok_or_else(|| fail("invalid provenance object"))?.iter())
}

fn items(value: &Value) -> Result<impl Iterator<Item = &Value>> {
    Ok(value.as_array().ok_or_else(|| fail("invalid provenance array"))?.iter())
}

fn string(value: &Value) -> Result<&str> {
    value.as_str().ok_or_else(|| fail("invalid provenance string"))
}

fn number(value: &Value) -> Result<usize> {
    Ok(usize::try_from(value.as_u64().ok_or_else(|| fail("invalid provenance number"))?)?)
}

fn inverse(mut text: String, edits: &Value, relative: &str) -> Result<String> {
    for edit in items(edits)? {
        let (from, to, count) = (string(&edit["from"])?, string(&edit["to"])?, number(&edit["count"])?);
        let seam = || fail(format!("mechanical parity seam changed: {relative}: {from}"));
        if edit["word"].as_bool().unwrap_or(false) {
            let pattern = word_regex(from)?;
            if pattern.find_iter(&text).count() != count { return Err(seam()); }
            text = pattern.replace_all(&text, NoExpand(to)).into_owned();
        } else {
            if text.matches(from).count() != count { return Err(seam()); }
            text = text.replace(from, to);
        }
    }
    Ok(text)
}

struct Sources<'a> {
    project: &'a Path,
    backend: Value,
    normalized: BTreeMap<String, Vec<u8>>,
}

impl Sources<'_> {
    fn raw(&self, relative: &str) -> Result<Vec<u8>> {
        let relocated = relative.strip_prefix(MAIN).filter(|name| {
            matches!(*name, "AudioBlobView.kt" | "RangeDurationWheelView.kt" | "RecordingCard.kt")
        });
        retained_source(&self.project.join(relocated.map_or_else(|| relative.into(), |name| format!("{QA}{name}"))))
    }

    fn normalized(&mut self, relative: &str) -> Result<&[u8]> {
        if self.normalized.contains_key(relative) {
            return Ok(&self.normalized[relative]);
        }
        let mut bytes = self.raw(relative)?;
        let spec = self.backend["normalizations"].get(relative)
            .or_else(|| self.backend["references"].get(relative));
        if let Some(spec) = spec {
            pin(&bytes, string(&spec["compiled_sha256"])?, relative)?;
            bytes = inverse(String::from_utf8(bytes)?, &spec["inverse"], relative)?.into_bytes();
            pin(&bytes, string(&spec["normalized_sha256"])?, relative)?;
        }
        Ok(self.normalized.entry(relative.into()).or_insert(bytes))
    }
}

fn suffix<'a>(bytes: &'a [u8], marker: &str) -> Result<&'a str> {
    let text = std::str::from_utf8(bytes)?;
    Ok(&text[unique_index(text, marker)?..])
}

fn verify(root: &Path) -> Result<()> {
    let backend = map(root, "native-backend-source-map.json", "aee2fce6dd8f87f35b59da9b98061d9a9f962b81f2a1e37e5cb17c73c45caff2")?;
    let split = map(root, "native-renderer-source-map.json", "217991dba2629efe2f61b69aa506dcdd055c2ddc67b9167740ecc91dad5ef16d")?;
    let references: Vec<_> = fields(&backend["references"])?.map(|(name, _)| name.clone()).collect();
    let project = root.join("app");
    let mut source = Sources { project: &project, backend, normalized: BTreeMap::new() };
    for relative in references { source.normalized(&relative)?; }

    let mut split_inputs = BTreeMap::new();
    for (relative, expected) in fields(&split["outputs_sha256"])? {
        let bytes = source.normalized(relative)?;
        pin(bytes, string(expected)?, relative)?;
        let bytes = match split["normalizations"].get(relative) {
            None => bytes.to_vec(),
            Some(edits) => inverse(std::str::from_utf8(bytes)?.to_owned(), edits, relative)?.into_bytes(),
        };
        split_inputs.insert(relative.as_str(), bytes);
    }

    let mut released = BTreeMap::new();
    for (original, definition) in fields(&split["original_sources"])? {
        let mut bytes = Vec::new();
        for part in items(&definition["parts"])? {
            let (file, start, len) = (string(&part["file"])?, number(&part["start"])?, number(&part["length"])?);
            let payload = if let Some(bytes) = split_inputs.get(file) {
                Cow::Borrowed(bytes.as_slice())
            } else {
                let raw = source.normalized(file)?;
                if let Some(edits) = split["normalizations"].get(file) {
                    Cow::Owned(inverse(std::str::from_utf8(raw)?.to_owned(), edits, file)?.into_bytes())
                } else { Cow::Borrowed(raw) }
            };
            let span = start.checked_add(len).and_then(|end| payload.get(start..end))
                .ok_or_else(|| fail(format!("renderer split span is outside {file} for {original}")))?;
            bytes.extend_from_slice(span);
        }
        pin(&bytes, string(&definition["sha256"])?, original)?;
        released.insert(original.as_str(), bytes);
    }

    for (relative, definition) in fields(&split["declaration_oracles"])? {
        // Declaration checks start with pre-visibility-normalized split output.
        if !split_inputs.contains_key(relative.as_str()) { return Err(fail("unmapped declaration oracle")); }
        let compiled = std::str::from_utf8(source.normalized(relative)?)?;
        let text = inverse(compiled.to_owned(), &definition["inverse"], relative)?;
        let original = released.get(string(&definition["reconstructed_source"])?)
            .ok_or_else(|| fail("missing reconstructed declaration source"))?;
        let marker = string(&definition["start_marker"])?;
        let body = suffix(text.as_bytes(), marker)?;
        if body.len() != number(&definition["released_span_length"])? || body != suffix(original, marker)? {
            return Err(fail(format!("declaration does not equal the exact released source span: {relative}")));
        }
        pin(body.as_bytes(), string(&definition["body_sha256"])?, relative)?;
    }

    for (dir, file, expected) in [
        (QA, "AboutDialog.kt", "882fa4e8540ff8d0b02391644bcda12e4a8f23ad0c22597d49bfcb22bb2bf77b"),
        (MAIN, "PredictiveBackMotion.kt", "fc977cc4f385def455abe021faf4635a87b6df85cd95de4885a8a1a128fd4d24"),
        (QA, "ReverbBrandMark.kt", "c594b341689a9d8f881b2e170d72b8f2e178d1ccbfe612c515188a8287c7699e"),
        (QA, "AppSurfaceStyle.kt", "6291bd9706506e050f0007a17fedd34968c551205eca9c6eb9230fcec1ad6187"),
        (MAIN, "AppFeedback.kt", "dedfdcf5b6e5a82fedfe4147d7fbcde240cab7a414bd601199a2d86a8e0a0518"),
        (QA, "AppIcons.kt", "baeb2191e2c0e3c98de368c2ab112044abc719f2888fe5527c23d3fab4643273"),
        (QA, "ReleasedHomeFixtureOracle.kt", "5acd675302d79e1aad10f5ec603fce7d631b164834c7cd9e0773bfdc5ab5b5c1"),
        (QA, "AppTopBar.kt", "99b9f06505865ab5c72a454801e5be78fdb9e2263b1a3c01f0846111a43f5670"),
        (MAIN, "AudioBlobView.kt", "85baca91d5e481a8d49d8c6d40d70797c25920755b0d2b03ea50e975d0318de8"),
        (QA, "ReverbTheme.kt", "a4d9e0e131dc477c586a5790cde43604a067d878bf0cc8f677a88c6de05945c1"),
        (QA, "ReleasedMainScreenParityOracle.kt", "614856c6ad8a0a54027c932d44f1361003e73f1bf7faafaf7b902e9e8c6d117f"),
        (MAIN, "SettingsScreen.kt", "bff24a7b03c52f3235bca98d5c2c4da78a2f7ed369bcdb9c9195e2a8d66c92cc"),
        (QA, "ReleasedRangeFixtureOracle.kt", "cf325e83be5dfacc7a48725a5210d36fcf5f971d1c4617ca5843c65f5011b73b"),
        (MAIN, "ProgressiveWaveform.kt", "161a7086e1d49222626e2b725868fb8eb1f2489781733eb6df3e59d9822b904c"),
        (MAIN, "RangeDurationWheelView.kt", "fb2b3b433e5ce481f84d17d2206408bb8db7593d78bf484abf7e9fb7870ab62a"),
        (QA, "ReleasedLibraryFilesScreen.kt", "eee4b6985bb0ada6b8127a49ea4925055afe46bb8ea75cb067780c02e4503489"),
        (MAIN, "RecordingCard.kt", "85b5ad0f9f97b63a57024933e8b5723050ebf5cbcbfde3f7807231c7e04d1b42"),
    ] {
        let relative = format!("{dir}{file}");
        let bytes = match released.get(relative.as_str()) { Some(bytes) => bytes.as_slice(), None => source.normalized(&relative)? };
        pin(bytes, expected, &relative)?;
    }

    let src = |name: &str| format!("{MAIN}{name}.kt");
    let qa = |name: &str| format!("{QA}{name}.kt");
    for (relative, hash) in [
        (src("MainPanelPolicy"), "4091efe78b45a42b4532c361b21de89c18cf9f4b1d1af9bf04bdf396949c4582"),
        (qa("AppSurfaceStyle"), "6291bd9706506e050f0007a17fedd34968c551205eca9c6eb9230fcec1ad6187"),
        (qa("AppIcons"), "baeb2191e2c0e3c98de368c2ab112044abc719f2888fe5527c23d3fab4643273"),
    ] { pin(&source.raw(&relative)?, hash, &relative)?; }

    let main = source.normalized(&qa("ReleasedMainActivityOracle"))?;
    pin(main, "beca2d20a8a6230fb93e276cc370e8f86e08b605d40f60c4bb3698fdc1814090", "Main oracle/helper split")?;
    let mut main = std::str::from_utf8(main)?.to_owned();
    for (from, to) in [
        ("ReleasedMainActivityOracle", "MainActivity"),
        ("releasedMainOraclePanelRevealProgress", "panelRevealProgress"),
        ("releasedMainOracleShouldCommitPanelReveal", "shouldCommitPanelReveal"),
        ("releasedMainOracleShouldComposeMainPanel", "shouldComposeMainPanel"),
    ] { main = word_regex(from)?.replace_all(&main, NoExpand(to)).into_owned(); }
    pin(main.as_bytes(), "700410262137f40c16c327cc040b64f53de05ceebd8b14b9dd4d18f48cde5c15", "released MainActivity.kt")?;

    let range_path = src("RangeExportEditor");
    let range = match released.get(range_path.as_str()) { Some(bytes) => bytes.as_slice(), None => source.normalized(&range_path)? };
    let body = suffix(range, "@Composable\ninternal fun RangeExportHomeContent(")?;
    pin(body.as_bytes(), "95d015effa1b5b4c317172fa6d5df4079af778bec3cf1a29db8a5579d4c1d5a5", "released range body")?;
    pin(suffix(body.as_bytes(), "internal fun SpringFineSeekControl(")?.as_bytes(),
        "d9cbc224692db6c34fcca6c516f074b65621945e2d46a5cc7aebf531857f9a7e", "released FineSeek")?;

    let player_path = src("RecordingInlinePlayer");
    let player = match released.get(player_path.as_str()) { Some(bytes) => bytes.as_slice(), None => source.normalized(&player_path)? };
    let player = std::str::from_utf8(player)?
        .replace("internal data class InlinePlayerMediaSource(", "private data class InlinePlayerMediaSource(")
        .replace("internal fun openInlinePlayerMediaSource(", "private fun openInlinePlayerMediaSource(");
    pin(player.as_bytes(), "be40d98c8b619c4920ca5b102ad8d38b6d0a7239bca6ed3a08110cce56f78423", "released inline-player visibility")?;
    pin(source.normalized(&qa("ReleasedOnboardingScreenOracle"))?,
        "8be65c8c589678c3a5393d4cb7a73489af942e3a04cf0958845bbad5fc4c72a9", "released Onboarding")?;

    let settings_path = src("SettingsScreen");
    let settings = match released.get(settings_path.as_str()) { Some(bytes) => bytes.as_slice(), None => source.normalized(&settings_path)? };
    let group = suffix(settings, "@Composable\ninternal fun SettingsAudioGroup(")?;
    let end = unique_index(group, "@Composable\nprivate fun <T> SettingsDropdown(")?;
    pin(&group.as_bytes()[..end], "807f2fdde7f224c91153de4b74c5c03c0713bdf41689a58c984951fad1d51952", "released Settings audio group")
}

pub(crate) fn cli(root: &Path, mut args: Args) -> Result<()> {
    let mut frozen = None;
    while let Some(flag) = args.next()? {
        if flag != "--root" || frozen.is_some() { return Err(fail(format!("unknown or duplicate verify-parity-oracle option: {flag}"))); }
        frozen = Some(args.path(&flag)?);
    }
    verify(frozen.as_deref().unwrap_or(root))?;
    println!("Frozen renderer and parity oracle provenance verified");
    Ok(())
}
