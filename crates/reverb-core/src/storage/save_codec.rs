//! Deployed DurableSaveJournal v1/v2, Java big-endian primitives and modified UTF-8.
//! The eight-byte trailer contains CRC32 as a nonnegative Java long, not CRC64.
//! Decoding is observational: filesystem identity and publication belong to save.rs.
use super::*;
use super::super::{filesystem::absolute, media::{canonical_document_tree_id, storage_key,
    MEDIASTORE_DIRECTORY_ID}};

const VERSION: u32 = 2;
const PCM_CODEC: u8 = 1;

pub(super) fn encode_manifest(record: &Manifest) -> io::Result<Vec<u8>> {
    validate(record)?;
    let mut out = Encoder::new();
    out.int(MAGIC)?;
    out.int(VERSION)?;
    out.text(&record.id)?;
    out.byte(record.stage as u8)?;
    let request = &record.request;
    out.text(&request.name)?;
    out.text(&request.destination.directory_id)?;
    out.byte(request.container as u8)?;
    out.byte(PCM_CODEC)?;
    out.int(request.format.sample_rate)?;
    out.int(u32::from(request.format.channels))?;
    out.byte(code(request.format.encoding) as u8)?;
    out.int(u32::from(request.flac_compression))?;
    out.text(&record.error)?;
    out.text(&record.creation_name)?;
    out.long(record.duration_ms)?;
    out.long(record.started)?;
    out.long(record.ended)?;
    out.long(record.duration.to_bits())?;
    for group in &record.groups { write_segments(&mut out, group)?; }
    out.int(record.pins.len() as u32)?;
    for pin in &record.pins {
        out.text(&pin.name)?;
        out.text(&pin.identity)?;
        out.long(pin.offset)?;
        out.long(pin.bytes)?;
        out.int(pin.checksum)?;
        // Empty v1 source paths remain job-local hard links on a v2 rewrite.
        out.text(&pin.source)?;
        out.text(&pin.chunk_dir)?;
        out.text(&pin.store_dir)?;
    }
    out.byte(u8::from(record.output.is_some()))?;
    if let Some(target) = &record.output {
        out.text(&target.key.id)?;
        out.text(&target.final_name)?;
        out.text(&target.mime)?;
        out.int(target.key.storage as u32)?;
        out.text(&target.key.directory_id)?;
        out.long(target.started)?;
        out.byte(u8::from(target.staging))?;
        out.text(&target.staging_name)?;
        out.text(&target.staging_identity)?;
        out.text(&target.published_identity)?;
    }
    out.byte(u8::from(record.proof.is_some()))?;
    if let Some(proof) = &record.proof {
        out.long(proof.digest.byte_count)?;
        out.put(&proof.digest.sha256)?;
        let storage = proof_storage(record);
        out.text(if storage == StorageType::File { &proof.identity } else { "" })?;
        out.text(if storage == StorageType::File { "" } else { &proof.identity })?;
    }
    Ok(out.finish())
}

pub(super) fn decode_manifest(bytes: &[u8], id: &str) -> io::Result<Manifest> {
    if bytes.len() < 16 || !uuid_valid(id) { return Err(invalid("invalid save manifest size or ID")); }
    let mut input = Decoder::checked(bytes)?;
    if input.int()? != MAGIC { return Err(invalid("unsupported save manifest")); }
    let version = input.int()?;
    if !(1..=VERSION).contains(&version) { return Err(invalid("unsupported save manifest version")); }
    let stored_id = input.text()?;
    if stored_id != id { return Err(invalid("save manifest identity mismatch")); }
    let stage = SaveStage::read(input.byte()?)?;
    let name = input.text()?;
    let destination = destination(&input.text()?)?;
    let container = ExportFormat::from_code(input.byte()?)?;
    if input.byte()? != PCM_CODEC { return Err(invalid("unsupported save codec")); }
    let format = read_format(&mut input)?;
    let compression = input.int()?;
    if compression > 8 { return Err(invalid("invalid save FLAC compression")); }
    let request = SaveRequest { name, destination, container, format, flac_compression: compression as u8 };
    let error = input.text()?;
    let creation_name = input.text()?;
    let duration_ms = input.number()?;
    let started = input.number()?;
    let ended = input.number()?;
    let duration = input.double()?;
    let groups = [read_segments(&mut input)?, read_segments(&mut input)?, read_segments(&mut input)?];
    let count = input.count(MAX_OBJECTS)?;
    if count == 0 { return Err(invalid("unpinned save source")); }
    let mut pins = Vec::new();
    for _ in 0..count {
        let mut pin = PinProof { name: input.text()?, identity: input.text()?, offset: input.number()?,
            bytes: input.number()?, checksum: input.int()?, source: String::new(),
            chunk_dir: String::new(), store_dir: String::new() };
        if version == 2 {
            pin.source = input.text()?;
            pin.chunk_dir = input.text()?;
            pin.store_dir = input.text()?;
        }
        pins.push(pin);
    }
    let output = if input.boolean()? {
        let target_id = input.text()?;
        let final_name = input.text()?;
        let mime = input.text()?;
        let storage = StorageType::from_code(input.int()?).ok_or_else(|| invalid("invalid save output storage"))?;
        let directory_id = input.text()?;
        let started = input.number()?;
        let staging = input.boolean()?;
        Some(Target { key: AssetKey { storage, id: target_id, directory_id }, final_name, mime, started,
            staging, staging_name: input.text()?, staging_identity: input.text()?, published_identity: input.text()? })
    } else { None };
    let proof = if input.boolean()? {
        let byte_count = input.number()?;
        let mut sha256 = [0; 32];
        sha256.copy_from_slice(input.take(32)?);
        let file_key = input.text()?;
        let provider_identity = input.text()?;
        let storage = output.as_ref().map_or(request.destination.storage, |target| target.key.storage);
        // Proof has one storage-specific identity. Do not silently drop a second
        // field or reinterpret provider identity as a native FILE descriptor proof.
        let identity = if storage == StorageType::File {
            if !provider_identity.is_empty() { return Err(invalid("FILE save has provider fingerprint authority")); }
            file_key
        } else {
            if !file_key.is_empty() { return Err(invalid("provider save has FILE fingerprint authority")); }
            provider_identity
        };
        Some(Proof { identity, digest: AudioFingerprint { byte_count, sha256 } })
    } else { None };
    input.eof()?;
    let record = Manifest { id: stored_id, stage, request, error, creation_name, duration_ms,
        started, ended, duration, groups, pins, output, proof };
    validate(&record)?;
    Ok(record)
}

fn destination(id: &str) -> io::Result<Destination> {
    let storage = if id == MEDIASTORE_DIRECTORY_ID { StorageType::MediaStore }
        else if absolute(Path::new(id)) { StorageType::File }
        else if canonical_document_tree_id(id).as_deref().ok() == Some(id) { StorageType::Document }
        else { return Err(invalid("invalid save destination")); };
    Ok(Destination { storage, directory_id: id.to_owned() })
}

fn read_format(input: &mut Decoder<'_>) -> io::Result<PcmFormat> {
    let rate = input.int()?;
    let channels = input.int()?;
    let sample = u32::from(input.byte()?);
    let value = format(rate, channels, sample)?;
    valid_format(value)?;
    Ok(value)
}

fn valid_format(format: PcmFormat) -> io::Result<()> {
    if !(1..=384_000).contains(&format.sample_rate) || !(1..=2).contains(&format.channels) {
        return Err(invalid("invalid save PCM geometry"));
    }
    Ok(())
}

fn pin_name(name: &str) -> bool {
    name.strip_prefix("pcm-").is_some_and(|n| (1..=5).contains(&n.len()) && n.bytes().all(|b| b.is_ascii_digit()))
}

fn write_segments(out: &mut Encoder, group: &[Segment]) -> io::Result<()> {
    out.int(group.len() as u32)?;
    for segment in group {
        let pcm = &segment.pcm;
        let g = &pcm.geometry;
        out.long(u64::from(g.id))?;
        out.text(&segment.pin)?;
        out.long(g.created)?;
        out.long(g.bytes)?;
        out.long(g.frames)?;
        out.int(g.format.sample_rate)?;
        out.int(u32::from(g.format.channels))?;
        out.byte(code(g.format.encoding) as u8)?;
        out.int(g.checksum)?;
        out.long(g.generation)?;
        out.long(g.offset)?;
        out.long(pcm.first_frame)?;
        out.long(pcm.frame_count)?;
        out.long(g.offset)?; // Segment.payloadOffsetBytes, independently checked on decode.
        out.long(pcm.prefix_bytes)?;
        out.int(pcm.prefix_crc)?;
        out.long(pcm.timeline_start_seconds.to_bits())?;
        out.long(pcm.timeline_end_seconds.to_bits())?;
        out.byte(u8::from(pcm.continues_previous))?;
        out.long(pcm.timeline_start_frame.unwrap_or(u64::MAX))?;
    }
    Ok(())
}

fn read_segments(input: &mut Decoder<'_>) -> io::Result<Vec<Segment>> {
    let count = input.count(MAX_OBJECTS)?;
    let mut group = Vec::new();
    for _ in 0..count {
        let id = u32::try_from(input.long()?).map_err(|_| invalid("invalid save PCM object ID"))?;
        let pin = input.text()?;
        if !pin_name(&pin) { return Err(invalid("invalid save pin name")); }
        let created = input.number()?;
        let bytes = input.number()?;
        let frames = input.number()?;
        let format = read_format(input)?;
        let checksum = input.int()?;
        let generation = input.long()?; // Java preserves the header generation's signed bit pattern.
        let offset = input.number()?;
        let first_frame = input.number()?;
        let frame_count = input.number()?;
        if input.number()? != offset { return Err(invalid("save segment payload offset disagrees")); }
        let prefix_bytes = input.number()?;
        let prefix_crc = input.int()?;
        let timeline_start_seconds = input.double()?;
        let timeline_end_seconds = input.double()?;
        let continues_previous = input.boolean()?;
        let timeline = input.long()?;
        let timeline_start_frame = match timeline {
            u64::MAX => None,
            value if value <= MAX_SIGNED => Some(value),
            _ => return Err(invalid("invalid save timeline frame")),
        };
        // ChunkRecord.continuesPreviousChunk is not serialized. Continuity is
        // the acquired per-segment flag above, exactly as in Kotlin recovery.
        let geometry = Geometry { id, created, format, bytes, frames, checksum, generation,
            offset, continuous: false, finalized: true };
        let pcm = PcmSegment { first_frame, frame_count, timeline_start_seconds, timeline_end_seconds,
            timeline_start_frame, continues_previous, geometry, prefix_bytes, prefix_crc };
        valid_segment(&pcm)?;
        group.push(Segment { pcm, pin });
    }
    Ok(group)
}

fn valid_segment(pcm: &PcmSegment) -> io::Result<()> {
    let g = &pcm.geometry;
    valid_format(g.format)?;
    let width = width(&g.format);
    if !g.finalized || g.created > MAX_SIGNED || g.bytes == 0 || g.bytes > MAX_SIGNED ||
        g.frames == 0 || g.bytes % width != 0 || g.bytes / width != g.frames ||
        g.offset > MAX_SIGNED - g.bytes || pcm.prefix_bytes == 0 || pcm.prefix_bytes > g.bytes ||
        pcm.prefix_bytes % width != 0 || pcm.frame_count == 0 ||
        pcm.first_frame.checked_add(pcm.frame_count).is_none_or(|end| end > pcm.prefix_bytes / width) ||
        !pcm.timeline_start_seconds.is_finite() || !pcm.timeline_end_seconds.is_finite() ||
        pcm.timeline_start_seconds < 0. || pcm.timeline_end_seconds < pcm.timeline_start_seconds ||
        pcm.timeline_start_frame.is_some_and(|frame| frame > MAX_SIGNED)
    { return Err(invalid("invalid pinned save PCM geometry")); }
    Ok(())
}

fn proof_storage(record: &Manifest) -> StorageType {
    record.output.as_ref().map_or(record.request.destination.storage, |target| target.key.storage)
}

fn validate(record: &Manifest) -> io::Result<()> {
    if !uuid_valid(&record.id) || record.duration_ms > MAX_SIGNED || record.started > MAX_SIGNED ||
        record.ended > MAX_SIGNED || !record.duration.is_finite() || record.duration <= 0. {
        return Err(invalid("invalid save identity or time"));
    }
    // Clock rollback is valid: ended is not required to be after started.
    valid_format(record.request.format)?;
    if record.request.flac_compression > 8 || destination(&record.request.destination.directory_id)? != record.request.destination {
        return Err(invalid("invalid save configuration"));
    }
    if record.groups[0].is_empty() || record.groups.iter().any(|g| g.len() > MAX_OBJECTS) ||
        record.pins.is_empty() || record.pins.len() > MAX_OBJECTS {
        return Err(invalid("invalid save source count"));
    }
    let mut by_name = HashMap::new();
    let mut paths = HashSet::new();
    for pin in &record.pins {
        if !pin_name(&pin.name) || pin.identity.trim().is_empty() || pin.bytes == 0 || pin.bytes > MAX_SIGNED ||
            pin.offset > MAX_SIGNED - pin.bytes || by_name.insert(pin.name.as_str(), pin).is_some() {
            return Err(invalid("invalid or duplicate save pin"));
        }
        if !pin.source.is_empty() {
            pins::checked_source(&pin.source)?;
            if pin.chunk_dir.trim().is_empty() || pin.store_dir.trim().is_empty() || !paths.insert(pin.source.as_str()) {
                return Err(invalid("duplicate save source or missing directory proof"));
            }
        }
    }
    let mut records = HashMap::new();
    for segment in record.groups.iter().flatten() {
        valid_segment(&segment.pcm)?;
        let pin = by_name.get(segment.pin.as_str()).ok_or_else(|| invalid("unowned save segment"))?;
        let geometry = &segment.pcm.geometry;
        if !pin.source.is_empty() && Path::new(&pin.source).file_name().and_then(|n| n.to_str())
            != Some(geometry.id.to_string().as_str()) {
            return Err(invalid("save source pathname disagrees with chunk ID"));
        }
        if pin.offset != geometry.offset || pin.bytes != geometry.bytes || pin.checksum != geometry.checksum {
            return Err(invalid("save pin proof disagrees with source geometry"));
        }
        let mut encoded = geometry.clone();
        encoded.continuous = false; // Not part of the deployed ChunkRecord wire layout.
        if let Some(previous) = records.insert(segment.pin.as_str(), encoded.clone()) {
            if previous != encoded { return Err(invalid("conflicting save object geometry")); }
        }
    }
    if records.len() != by_name.len() { return Err(invalid("save manifest contains unreferenced pins")); }
    if let Some(target) = &record.output {
        let key = storage_key(target.key.storage, target.key.id.clone())?;
        if key != target.key || target.started > MAX_SIGNED || target.key.directory_id != record.request.destination.directory_id ||
            target.key.storage != record.request.destination.storage {
            return Err(invalid("save output scope disagrees with destination"));
        }
    }
    if record.proof.as_ref().is_some_and(|proof| proof.digest.byte_count > MAX_SIGNED) {
        return Err(invalid("invalid save output size"));
    }
    match record.stage {
        SaveStage::Pinning | SaveStage::Queued | SaveStage::Cancelled => {
            if record.output.is_some() || record.proof.is_some() { return Err(invalid("unmaterialized save has output authority")); }
        }
        SaveStage::Writing => {
            if record.output.as_ref().is_some_and(|target| !target.staging) { return Err(invalid("partial save owns published output")); }
        }
        SaveStage::Verified | SaveStage::Publishing => {
            if record.output.as_ref().is_none_or(|target| !target.staging) ||
                record.proof.as_ref().is_none_or(|proof| proof.digest.byte_count == 0) {
                return Err(invalid("verified save lacks staging authority"));
            }
        }
        SaveStage::Published | SaveStage::Complete => {
            if record.output.as_ref().is_none_or(|target| target.staging || target.published_identity.trim().is_empty()) ||
                record.proof.as_ref().is_none_or(|proof| proof.digest.byte_count == 0) {
                return Err(invalid("published save lacks output authority"));
            }
        }
        SaveStage::Failed => {},
    }
    Ok(())
}
