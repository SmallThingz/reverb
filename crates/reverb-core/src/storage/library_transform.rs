//! Accepted selected-recording transforms retain source binding through publication.
use super::*;
use std::{cell::RefCell, io::Read};
impl Library {
    pub fn trim(&self, selected: &Recording, destination: &Destination, start_ms: u64, end_ms: u64,
        format: ExportFormat, level: u8, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        let mut owner = self.reserve_mutation(selected)?;
        self.trim_reserved(&mut owner, destination, start_ms, end_ms, format, level, check)
    }
    pub fn recompress(&self, selected: &Recording, destination: &Destination, format: ExportFormat, level: u8,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        let mut owner = self.reserve_mutation(selected)?;
        self.recompress_reserved(&mut owner, destination, format, level, check)
    }
    pub fn trim_reserved(&self, owner: &mut Mutation, destination: &Destination, start_ms: u64, end_ms: u64,
        format: ExportFormat, level: u8, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.owns(&owner.permit)?;
        self.convert(&owner.selected, destination, start_ms, Some(end_ms), format, level, true, check, &mut || Ok(()))
    }
    pub fn recompress_reserved(&self, owner: &mut Mutation, destination: &Destination, format: ExportFormat, level: u8,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.recompress_reserved_fenced(owner, destination, format, level, check, &mut || Ok(()))
    }
    /// Claim the accepted service export atomically after source/staging proof and
    /// before granting recovery authority. No revocable check runs after this fence.
    pub fn recompress_reserved_fenced(&self, owner: &mut Mutation, destination: &Destination,
        format: ExportFormat, level: u8, check: &mut dyn FnMut() -> io::Result<()>,
        before_publish: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.owns(&owner.permit)?;
        self.convert(&owner.selected, destination, 0, None, format, level, false, check, before_publish)
    }
    pub fn recompress_reserved_from_catalog(&self, owner: &mut SelectorMutation, destination: &Destination,
        format: ExportFormat, level: u8, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.recompress_reserved_from_catalog_fenced(owner, destination, format, level, check, &mut || Ok(()))
    }
    pub fn recompress_reserved_from_catalog_fenced(&self, owner: &mut SelectorMutation, destination: &Destination,
        format: ExportFormat, level: u8, check: &mut dyn FnMut() -> io::Result<()>,
        before_publish: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.owns(&owner.permit)?;
        let selected = self.catalog.find(&owner.permit.id, false)?.ok_or_else(|| changed("selected recording unavailable"))?;
        if !valid_key(&selected.key, &self.media.roots) || selected.missing_since_ms.is_some() ||
            !identity_matches(selected.key.storage, &owner.identity, &selected.identity) || hidden(&selected.display_name)
        { return Err(changed("cold recompression selector changed")); }
        self.convert(&selected, destination, 0, None, format, level, false, check, before_publish)
    }
    fn convert(&self, selected: &Recording, destination: &Destination, start_ms: u64, end_ms: Option<u64>,
        format: ExportFormat, level: u8, trim: bool, check: &mut dyn FnMut() -> io::Result<()>,
        before_publish: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        if selected.identity.is_empty() || end_ms.is_some_and(|end| end <= start_ms) {
            return Err(invalid("recording trim range or identity unavailable"));
        }
        if selected.missing_since_ms.is_some() { return Err(changed("selected recording is missing")); }
        check()?;
        let mut source_read = Some(self.selected_read(&selected.key, &selected.identity)?);
        let result = (|| {
        let read = source_read.as_mut().ok_or_else(|| changed("conversion source already released"))?;
        read.ensure_seekable_checked(check)?;
        read.bound()?;
        if read.file.metadata()?.len() != selected.size_bytes { return Err(changed("selected recording size changed")); }
        self.require_exported_visibility(&selected.key)?;
        let mut magic = [0; 4];
        read.file.read_exact(&mut magic)?;
        read.file.seek(SeekFrom::Start(0))?;
        let source = if &magic == b"fLaC" {
            let info = FlacReader::new(&mut read.file)?.info();
            MediaLayout { container: ExportFormat::Flac, format: info.format, frames: info.frame_count }
        } else {
            let layout = audio::WavReader::new_checked(&mut read.file, &mut *check)?.layout();
            MediaLayout { container: ExportFormat::Wav, format: layout.format, frames: layout.frame_count() }
        };
        if source.frames == 0 { return Err(invalid("recording conversion source is empty")); }
        if format == ExportFormat::Flac && source.format.encoding == SampleEncoding::F32 {
            return Err(invalid("FLAC recompression does not support floating-point PCM"));
        }
        let output_pcm = if format == ExportFormat::Flac && source.format.encoding == SampleEncoding::U8 {
            PcmFormat { encoding: SampleEncoding::I16, ..source.format }
        } else { source.format };
        let limit = frame_limit(format, output_pcm, level)?;
        let nearest = format == ExportFormat::Wav && source.container == ExportFormat::Wav &&
            !selected.display_name.rsplit_once('.').is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("flac"));
        let frames = match end_ms {
            Some(end) => audio::wav::trim_frame_range(source.format, source.frames, start_ms..end,
                if nearest { audio::wav::FrameRounding::Nearest } else { audio::wav::FrameRounding::Floor })?,
            None if start_ms == 0 => 0..source.frames,
            None => return Err(invalid("unbounded conversion cannot start after zero")),
        };
        let (first, end) = (frames.start, frames.end);
        if end - first > limit { return Err(invalid("recording conversion exceeds container capacity")); }
        let base = selected.display_name.rsplit_once('.').map(|p| p.0).unwrap_or(&selected.display_name);
        let ending = format!(" {}.{}", if trim { "trim" } else { "recompressed" }, format.extension());
        // Leave room for the largest baseline collision suffix without truncating
        // the generated trim/recompressed suffix or splitting a UTF-8 code point.
        let base = sanitize(base);
        let mut count = MAX_NAME.saturating_sub(13 + ending.len()).min(base.len());
        while !base.is_char_boundary(count) { count -= 1; }
        let name = format!("{}{ending}", &base[..count]);
        let started = selected.started_at_ms.saturating_add(duration_ms(first, source.format)).min(MAX_SIGNED);
        let stage_name = self.stage_name(&name, &uuid()?)?;
        let (target, output) = self.create_stage(destination, &stage_name, &name, started, format.mime_type(), &mut |_| Ok(()))?;
        let _stage_owner = match self.reserve_output(&target.key) {
            Ok(owner) => owner, Err(error) => return settle(Err(error), output.finish()),
        };
        let encoded = (|| {
            let mut writer = EncoderFile::new(&output, format, output_pcm, level, end - first)?;
            read.file.seek(SeekFrom::Start(0))?;
            {
                let gate = RefCell::new(&mut *check);
                let mut admission = || (*gate.borrow_mut())();
                match source.container {
                    ExportFormat::Flac => {
                        // One full-range call owns STREAMINFO MD5 and exact EOF;
                        // splitting a full conversion into small reads loses that proof.
                        FlacReader::new(&mut read.file)?.read_frames(first, end - first, &mut admission, |pcm| {
                            writer.write_checked(pcm, &mut **gate.borrow_mut())
                        })?;
                    }
                    ExportFormat::Wav => {
                        let mut frames = audio::WavReader::new_checked(&mut read.file, &mut admission)?;
                        let mut widened = Vec::new();
                        audio::wav::copy_frames(&mut frames, first..end, &mut admission, |pcm| {
                            if source.format == output_pcm { return writer.write_checked(pcm, &mut **gate.borrow_mut()); }
                            widened.clear();
                            widened.reserve(pcm.len() * 2);
                            for value in pcm { widened.extend_from_slice(&((i16::from(*value) - 128) << 8).to_le_bytes()); }
                            writer.write_checked(&widened, &mut **gate.borrow_mut())
                        })?;
                    }
                }
            }
            writer.finish(check)
        })();
        let encoded = match encoded { Ok(value) => value, Err(error) => return settle(Err(error), output.finish()) };
        let layout = encoded.layout();
        if layout.frames != end - first || layout.format != output_pcm || layout.container != format {
            return settle(Err(changed("converted output geometry changed")), output.finish());
        }
        let proof = self.verify_encoded(&target, output, &encoded, check)?;
        let mut marker = None;
        let (mut checker_rejected, mut claim_rejected, mut source_finished, mut claimed) = (false, false, false, false);
        let publication = {
            let gate = RefCell::new(|| {
                let result = check();
                if result.is_err() { checker_rejected = true; }
                result
            });
            self.publish_stage(&target, &proof, false, &mut |_| {
                (*gate.borrow_mut())()?;
                source_read.take().ok_or_else(|| changed("conversion source already released"))?.finish()?;
                source_finished = true;
                if let Err(error) = before_publish() { claim_rejected = true; return Err(error); }
                claimed = true;
                // The generic marker still binds the name encoded in staging;
                // the selected collision name is owned by this publication call.
                marker = Some(self.remember_verified(&target, &proof, None)?);
                Ok(())
            }, &mut || (*gate.borrow_mut())())
        };
        let (published, proof) = match publication {
            Ok(published) => published,
            Err(primary) => {
                // Only an actual caller rejection grants cleanup, not an I/O error
                // with a cancellation-like kind. The namespace is no longer held.
                if !claimed && (checker_rejected || claim_rejected) {
                    if let Some(read) = source_read.take() {
                        if let Err(terminal) = read.finish() { return settle(Err(primary), Err(terminal)); }
                        source_finished = true;
                    }
                    if source_finished {
                        return settle(Err(primary), self.discard_verified_staging(&target, &proof, &mut || Ok(())));
                    }
                }
                return Err(primary);
            }
        };
        let _published_owner = if published.key.id != target.key.id { Some(self.reserve_output(&published.key)?) } else { None };
        let check = &mut || Ok(());
        let row = self.recording_for(&published, &proof, encoded.layout());
        let registration = self.register(&row, &[])?;
        let cataloged = registration.cataloged();
        self.finish_copies(&row, registration, check)?;
        let marker = marker.ok_or_else(|| changed("conversion publication lost its marker"))?;
        self.journal.replace(JournalKind::VerifiedStaging, Some(&marker), None)?;
        Ok(row)
        })();
        match source_read.take() { Some(read) => settle(result, read.finish()), None => result }
    }

}
