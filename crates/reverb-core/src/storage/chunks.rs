//! Compatible RVCH/RVIX storage. Stable authority: payload -> mutable slot -> index;
//! retirement marker -> index -> exact-object claim -> unlink.
use super::{busy, changed, invalid, RetentionLimit, RetentionMode, LOOPING_DIRECTORY, ONE_SHOT_DIRECTORY};
use super::filesystem::{close_file, finish, hash_file, publish, read_regular, stat_identity, Dir, Stamp};
use super::pins;
use super::wire::*;
use crate::audio::{FrameSource, PcmFormat};
use std::{collections::{BTreeMap, HashMap, VecDeque}, fs::File, io,
    os::unix::fs::FileExt, path::Path, sync::Arc};

pub const CHUNK_PAYLOAD_BYTES: u64 = 1 << 20;
pub const CHUNK_HEADER_BYTES: u64 = 128;
const CHUNK_MAGIC: u32 = 0x52564348;
const INDEX_MAGIC: u32 = 0x52564958;
const INDEX_MAX: usize = 64 << 20;
const HALF: u32 = 1 << 31;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum BufferKind { OneShot, Looping }
#[derive(Clone, Copy, Debug)]
pub struct BufferSnapshot {
    pub filled_bytes: u64, pub duration_seconds: f64, pub chunk_count: usize,
    pub format: Option<PcmFormat>, pub last_write_at_ms: u64, pub full: bool,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Maintenance { Idle, Progress, Leased, Blocked }

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Geometry {
    pub id: u32, pub created: u64, pub format: PcmFormat, pub bytes: u64, pub frames: u64,
    pub checksum: u32, pub generation: u64, pub offset: u64, pub continuous: bool, pub finalized: bool,
}
impl Geometry {
    fn seconds(&self) -> f64 { self.frames as f64 / f64::from(self.format.sample_rate) }
    fn name(&self) -> String { self.id.to_string() }
    fn time_at(&self, frames: u64) -> u64 {
        self.created.saturating_add(frames.saturating_mul(1000) / u64::from(self.format.sample_rate)).min(MAX_SIGNED)
    }
}
struct Chunk { data: Geometry, lease: Arc<()>, stamp: Stamp }
struct Retired { chunk: Chunk, claim: Option<String>, marker_stamp: Stamp }
struct Active { file: File, crc: Crc, checkpoint_bytes: u64 }

#[derive(Clone, Debug)]
pub struct PcmSegment {
    pub first_frame: u64, pub frame_count: u64,
    pub timeline_start_seconds: f64, pub timeline_end_seconds: f64,
    pub timeline_start_frame: Option<u64>, pub continues_previous: bool,
    pub(super) geometry: Geometry, pub(super) prefix_bytes: u64, pub(super) prefix_crc: u32,
}
impl PcmSegment {
    pub fn format(&self) -> PcmFormat { self.geometry.format }
    pub fn chunk_id(&self) -> u32 { self.geometry.id }
    pub fn started_at_ms(&self) -> u64 { self.geometry.time_at(self.first_frame) }
}

pub struct RangeLease {
    root: Dir, chunks: Dir, owner: Arc<File>, tokens: HashMap<u32, (Arc<()>, Stamp)>,
    pub(super) groups: [Vec<PcmSegment>; 3],
    pub started_at_ms: u64, pub ended_at_ms: u64, pub duration_seconds: f64,
}
impl RangeLease {
    pub fn segments(&self) -> &[PcmSegment] { &self.groups[0] }
    pub fn leading_context(&self) -> &[PcmSegment] { &self.groups[1] }
    pub fn trailing_context(&self) -> &[PcmSegment] { &self.groups[2] }
    /// Slice this frozen timeline, retaining its exact PCM prefixes and lease owners.
    /// No live-store lookup or disk work may change the displayed parent's selection.
    pub fn acquire_sub_range(&self, start: f64, end: f64) -> io::Result<Option<RangeLease>> {
        if !start.is_finite() || !end.is_finite() || self.groups[0].is_empty() { return Ok(None); }
        let start = start.clamp(0., self.duration_seconds);
        let end = end.clamp(start, self.duration_seconds);
        if end <= start { return Ok(None); }
        let parent = &self.groups[0];
        let rate = parent[0].format().sample_rate;
        let uniform = parent[0].timeline_start_frame.is_some();
        let begin_frame = (start * f64::from(rate)).floor() as u64;
        let final_frame = if uniform && end == self.duration_seconds {
            let tail = parent.last().unwrap();
            tail.timeline_start_frame.unwrap() + tail.frame_count
        } else { (end * f64::from(rate)).ceil() as u64 };
        let mut groups: [Vec<PcmSegment>; 3] = std::array::from_fn(|_| Vec::new());
        let (mut seconds, mut frames) = (0., 0u64);
        let mut indexes: Option<(usize, usize)> = None;
        for (i, segment) in parent.iter().enumerate() {
            let (first, last) = if let Some(prefix) = segment.timeline_start_frame {
                if final_frame <= prefix { break; }
                if begin_frame >= prefix + segment.frame_count { continue; }
                (begin_frame.saturating_sub(prefix), final_frame.saturating_sub(prefix))
            } else {
                if end <= segment.timeline_start_seconds { break; }
                if start >= segment.timeline_end_seconds { continue; }
                let sr = f64::from(segment.format().sample_rate);
                (((start.max(segment.timeline_start_seconds) - segment.timeline_start_seconds) * sr).floor() as u64,
                    ((end.min(segment.timeline_end_seconds) - segment.timeline_start_seconds) * sr).ceil() as u64)
            };
            let first = first.min(segment.frame_count);
            let last = last.clamp(first, segment.frame_count);
            if last == first { continue; }
            let mut selected = segment.clone();
            selected.first_frame += first;
            selected.frame_count = last - first;
            selected.timeline_start_seconds = seconds;
            selected.timeline_start_frame = uniform.then_some(frames);
            frames += selected.frame_count;
            seconds = if uniform { frames as f64 / f64::from(rate) }
                else { seconds + selected.frame_count as f64 / f64::from(segment.format().sample_rate) };
            selected.timeline_end_seconds = seconds;
            groups[0].push(selected);
            indexes = Some((indexes.map_or(i, |(first, _)| first), i));
        }
        let Some((first, last)) = indexes else { return Ok(None); };
        let start_ms = groups[0][0].started_at_ms();
        let tail = groups[0].last().unwrap();
        let end_ms = tail.geometry.time_at(tail.first_frame + tail.frame_count);
        let cap = crate::audio::pcm::MAX_FILTER_RADIUS as u64;
        // Same-chunk context is already owned; neighboring context comes exclusively
        // from the parent's selected spans and frozen outer-context candidates.
        let mut remaining = cap.saturating_sub(groups[0][0].first_frame);
        let mut adjacent = groups[0][0].clone();
        for candidate in parent[..first].iter().rev().chain(self.groups[1].iter().rev()) {
            if remaining == 0 || !adjacent.continues_previous ||
                adjacent.chunk_id() != candidate.chunk_id().wrapping_add(1) || adjacent.format() != candidate.format() { break; }
            let available = candidate.prefix_bytes / width(&candidate.format());
            let count = remaining.min(available);
            if count == 0 { break; }
            let mut context = candidate.clone();
            context.first_frame = available - count;
            context.frame_count = count;
            context.timeline_start_seconds = 0.; context.timeline_end_seconds = 0.; context.timeline_start_frame = None;
            groups[1].push(context);
            adjacent = candidate.clone();
            remaining -= count;
        }
        groups[1].reverse();
        let tail = groups[0].last().unwrap();
        let own = tail.prefix_bytes / width(&tail.format()) - tail.first_frame - tail.frame_count;
        remaining = cap.saturating_sub(own);
        adjacent = tail.clone();
        for candidate in parent[last + 1..].iter().chain(self.groups[2].iter()) {
            if remaining == 0 || !candidate.continues_previous ||
                candidate.chunk_id() != adjacent.chunk_id().wrapping_add(1) || adjacent.format() != candidate.format() { break; }
            let count = remaining.min(candidate.prefix_bytes / width(&candidate.format()));
            if count == 0 { break; }
            let mut context = candidate.clone();
            context.first_frame = 0;
            context.frame_count = count;
            context.timeline_start_seconds = 0.; context.timeline_end_seconds = 0.; context.timeline_start_frame = None;
            groups[2].push(context);
            adjacent = candidate.clone();
            remaining -= count;
        }
        let mut tokens = HashMap::new();
        for segment in groups.iter().flatten() {
            let token = self.tokens.get(&segment.chunk_id()).ok_or_else(|| invalid("frozen PCM segment has no lease owner"))?;
            tokens.entry(segment.chunk_id()).or_insert_with(|| (Arc::clone(&token.0), token.1));
        }
        Ok(Some(RangeLease { root: self.root.clone(), chunks: self.chunks.clone(), owner: Arc::clone(&self.owner),
            tokens, groups, started_at_ms: start_ms, ended_at_ms: end_ms, duration_seconds: seconds }))
    }
    pub fn slice(&self, start: f64, end: f64) -> io::Result<Option<RangeLease>> { self.acquire_sub_range(start, end) }
    /// Read one admitted segment; range preview may restrict the supplied source further.
    pub fn read(&self, segment: usize, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        let mut source = self.segment_source(segment)?;
        source.read_frames_exact(first, bytes)
    }
    pub fn segment_source(&self, segment: usize) -> io::Result<LeasedSegment<'_>> {
        let s = self.segments().get(segment).ok_or_else(|| invalid("PCM segment index"))?;
        let (source, verified) = self.open(s)?;
        Ok(LeasedSegment { source, verified, segment: s, lease: self })
    }
    fn open(&self, s: &PcmSegment) -> io::Result<(File, Option<Stamp>)> {
        self.root.current()?;
        let token = self.tokens.get(&s.geometry.id).ok_or_else(|| invalid("PCM segment has no lease owner"))?.1;
        let end = s.geometry.offset.checked_add(s.prefix_bytes).filter(|&n| n <= MAX_SIGNED)
            .ok_or_else(|| invalid("leased PCM prefix overflow"))?;
        if s.prefix_bytes > CHUNK_PAYLOAD_BYTES { return Err(invalid("leased PCM prefix exceeds chunk bound")); }
        let name = s.geometry.name();
        let file = self.chunks.open_file(&name, libc::O_RDONLY)?;
        let verified = (|| {
            let before = self.chunks.bound(&name, &file)?;
            if !before.same_object(token) || before.len < end { return Err(changed("leased PCM changed")); }
            let checksum = crc_file(&file, s.geometry.offset, s.prefix_bytes)?;
            let after = self.chunks.bound(&name, &file)?;
            if checksum != s.prefix_crc || !after.same_object(before) || after.len < end {
                return Err(changed("leased PCM changed during prefix verification"));
            }
            // Active capture may append or seal while the frozen prefix is read.
            // Only a fully stable revision can authorize a later direct read.
            Ok((before == after).then_some(after))
        })();
        match verified {
            Ok(stamp) => Ok((file, stamp)),
            Err(primary) => Err(match close_file(file) {
                Ok(()) => primary,
                Err(close) => io::Error::new(primary.kind(), LeaseCloseError { primary, close }),
            }),
        }
    }
    pub(super) fn root_path(&self) -> &Path { &self.root.path }
    pub(super) fn describe_sealed(&self) -> io::Result<(Vec<pins::PinProof>, [Vec<PcmSegment>; 3])> {
        let mut groups = self.groups.clone();
        let mut pins: Vec<pins::PinProof> = Vec::new();
        let mut sealed = HashMap::<u32, Geometry>::new();
        for s in groups.iter_mut().flatten() {
            if let std::collections::hash_map::Entry::Vacant(e) = sealed.entry(s.geometry.id) {
                if pins.len() == MAX_OBJECTS { return Err(invalid("too many PCM source objects")); }
                let (file, _) = self.open(s)?;
                let stamp = self.chunks.bound(&s.geometry.name(), &file)?;
                let g = read_header(&file)?.filter(|g| g.finalized && g.id == s.geometry.id && g.bytes >= s.prefix_bytes &&
                    g.offset == s.geometry.offset && g.format == s.geometry.format && stamp.len == g.offset + g.bytes)
                    .ok_or_else(|| changed("save PCM source is not sealed"))?;
                pins.push(pins::PinProof { name: format!("pcm-{}", pins.len()), identity: stamp.identity(), offset: g.offset,
                    bytes: g.bytes, checksum: g.checksum, source: path_string(&self.chunks.path.join(g.name()))?,
                    chunk_dir: self.chunks.identity(), store_dir: self.root.identity() });
                e.insert(g);
            }
            s.geometry = sealed[&s.geometry.id].clone();
        }
        Ok((pins, groups))
    }
}
#[derive(Debug)]
struct LeaseCloseError { primary: io::Error, close: io::Error }
impl std::fmt::Display for LeaseCloseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; leased PCM close: {}", self.primary, self.close)
    }
}
impl std::error::Error for LeaseCloseError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
pub struct LeasedSegment<'a> {
    source: File, verified: Option<Stamp>, segment: &'a PcmSegment, lease: &'a RangeLease,
}
impl LeasedSegment<'_> {
    fn observe(&self) -> io::Result<Stamp> {
        let s = self.segment;
        self.lease.root.current()?;
        let token = self.lease.tokens.get(&s.geometry.id).ok_or_else(|| invalid("PCM segment has no lease owner"))?.1;
        let minimum = s.geometry.offset.checked_add(s.prefix_bytes).filter(|&n| n <= MAX_SIGNED)
            .ok_or_else(|| invalid("leased PCM prefix overflow"))?;
        let stamp = self.lease.chunks.bound(&s.geometry.name(), &self.source)?;
        if !stamp.same_object(token) || stamp.len < minimum { return Err(changed("leased PCM was replaced or shortened")); }
        Ok(stamp)
    }
}
impl FrameSource for LeasedSegment<'_> {
    fn format(&self) -> PcmFormat { self.segment.format() }
    fn frame_count(&self) -> u64 { self.segment.frame_count }
    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        let s = self.segment;
        let width = width(&s.geometry.format);
        if bytes.len() as u64 % width != 0 || first.checked_add(bytes.len() as u64 / width).is_none_or(|n| n > s.frame_count) {
            return Err(invalid("read outside leased PCM"));
        }
        let wanted = s.first_frame.checked_add(first).and_then(|n| n.checked_mul(width))
            .ok_or_else(|| invalid("leased PCM read offset overflow"))?;
        let until = wanted.checked_add(bytes.len() as u64).filter(|&n| n <= s.prefix_bytes)
            .ok_or_else(|| invalid("read outside acquired PCM prefix"))?;
        let verified = self.verified.take();
        let before = self.observe()?;
        if verified == Some(before) {
            self.source.read_exact_at(bytes, s.geometry.offset + wanted)?;
            let after = self.observe()?;
            if after == before { self.verified = Some(after); return Ok(()); }
        }
        // Discard an uncertified direct read. Hash the frozen prefix and retain
        // the requested bytes from that SAME bounded pass, never a later reread.
        let before = self.observe()?;
        let mut scratch = [0; 64 * 1024];
        let mut checksum = Crc::new();
        let mut at = 0;
        while at < s.prefix_bytes {
            let count = (s.prefix_bytes - at).min(scratch.len() as u64) as usize;
            self.source.read_exact_at(&mut scratch[..count], s.geometry.offset + at)?;
            checksum.update(&scratch[..count]);
            let low = at.max(wanted);
            let high = (at + count as u64).min(until);
            if low < high {
                bytes[(low - wanted) as usize..(high - wanted) as usize]
                    .copy_from_slice(&scratch[(low - at) as usize..(high - at) as usize]);
            }
            at += count as u64;
        }
        let after = self.observe()?;
        if checksum.value() != s.prefix_crc { return Err(changed("leased PCM prefix changed during read")); }
        self.verified = (before == after).then_some(after);
        Ok(())
    }
}

pub struct PersistentAudioChunkStore {
    no_backup: Dir, root: Dir, disk: Dir, retired_dir: Dir, owner: Arc<File>, kind: BufferKind, format: Option<PcmFormat>,
    limit: RetentionLimit, chunks: VecDeque<Chunk>, retired: BTreeMap<u32, Retired>, next: u32, generation: u64,
    marker_removals: BTreeMap<u32, (Vec<u8>, Stamp)>,
    active: Option<Active>, bytes: u64, seconds: f64, compensation: f64, last: u64, continuation: bool,
    poisoned: bool, deferred: bool, exact_trim: bool, capture_gap_index_pending: bool, events: Vec<String>,
}
impl PersistentAudioChunkStore {
    pub fn open(no_backup: &Path, kind: BufferKind) -> io::Result<Self> {
        let no_backup = Dir::open(no_backup)?;
        let (root, owner) = Self::reserve(&no_backup, kind)?;
        Self::load(no_backup, root, owner, kind)
    }
    /// Admit both stores before reading/replaying either one.
    pub fn open_pair(no_backup: &Path) -> io::Result<(Self, Self)> {
        let no_backup = Dir::open(no_backup)?;
        let (a, a_owner) = Self::reserve(&no_backup, BufferKind::OneShot)?;
        let (b, b_owner) = Self::reserve(&no_backup, BufferKind::Looping)?;
        Ok((Self::load(no_backup.clone(), a, a_owner, BufferKind::OneShot)?,
            Self::load(no_backup, b, b_owner, BufferKind::Looping)?))
    }
    fn reserve(no_backup: &Dir, kind: BufferKind) -> io::Result<(Dir, Arc<File>)> {
        let root = no_backup.sub(match kind { BufferKind::OneShot => ONE_SHOT_DIRECTORY, BufferKind::Looping => LOOPING_DIRECTORY }, true)?;
        let owner = Arc::new(root.exclusive_owner(".reverb-store-owner")?);
        Ok((root, owner))
    }
    fn load(no_backup: Dir, root: Dir, owner: Arc<File>, kind: BufferKind) -> io::Result<Self> {
        no_backup.current()?;
        let disk = root.sub("chunks", true)?;
        let retired_dir = root.sub("retired", true)?;
        let mut store = Self { no_backup, root, disk, retired_dir, owner, kind, format: None,
            limit: RetentionLimit { mode: RetentionMode::Size, value: 0 }, chunks: VecDeque::new(),
            retired: BTreeMap::new(), marker_removals: BTreeMap::new(), generation: 0, next: 0, active: None, bytes: 0, seconds: 0.,
            compensation: 0., last: 0, continuation: false, poisoned: false, deferred: true, exact_trim: false,
            capture_gap_index_pending: false, events: Vec::new() };
        store.recover()?;
        store.write_index()?;
        Ok(store)
    }
    pub fn take_recovery_incidents(&mut self) -> Vec<String> { std::mem::take(&mut self.events) }
    fn healthy(&self) -> io::Result<()> {
        if self.poisoned { return Err(changed("PCM store requires restart recovery")); }
        self.no_backup.current()?;
        self.root.current()?;
        self.disk.current()
    }
    pub fn snapshot(&self) -> BufferSnapshot {
        BufferSnapshot { filled_bytes: self.bytes, duration_seconds: self.seconds, chunk_count: self.chunks.len(),
            format: self.format, last_write_at_ms: self.last,
            full: self.kind == BufferKind::OneShot && self.limit.value != 0 && self.writable() == 0 }
    }
    pub fn configure(&mut self, limit: RetentionLimit, format: PcmFormat, deferred: bool) -> io::Result<()> {
        self.healthy()?;
        super::wire::format(format.sample_rate, u32::from(format.channels), code(format.encoding))?;
        if limit.value > MAX_SIGNED { return Err(invalid("retention out of range")); }
        let fw = width(&format);
        let limit = RetentionLimit { value: if limit.mode == RetentionMode::Size { limit.value / fw * fw } else { limit.value }, ..limit };
        if self.format != Some(format) || limit.value == 0 { self.seal()?; }
        self.continuation = false;
        self.format = Some(format);
        self.limit = limit;
        self.deferred = deferred;
        self.exact_trim = true;
        if !deferred { self.maintain()?; }
        Ok(())
    }
    fn add_totals(&mut self, bytes: i64, sec: f64) {
        self.bytes = self.bytes.saturating_add_signed(bytes);
        let correction = sec - self.compensation;
        let sum = self.seconds + correction;
        self.compensation = (sum - self.seconds) - correction;
        self.seconds = sum.max(0.);
        if self.bytes == 0 { self.seconds = 0.; self.compensation = 0.; }
    }
    fn writable(&self) -> u64 {
        let Some(format) = self.format else { return 0; };
        if self.limit.value == 0 { return 0; }
        let width = width(&format);
        if self.kind == BufferKind::Looping { return MAX_SIGNED / width * width; }
        match self.limit.mode {
            RetentionMode::Size => self.limit.value.saturating_sub(self.bytes) / width * width,
            RetentionMode::Time => {
                let rate = f64::from(format.sample_rate);
                whole_frames(self.limit.value as f64 * rate, self.seconds * rate).saturating_mul(width)
            }
        }
    }
    fn chunk_limit(&self, format: PcmFormat) -> u64 {
        let width = width(&format);
        let bound = match self.limit.mode { RetentionMode::Size => self.limit.value,
            RetentionMode::Time => self.limit.value.saturating_mul(u64::from(format.sample_rate) * width) }.min(MAX_SIGNED);
        let granularity = if bound == MAX_SIGNED { bound } else { (bound / 16).max(width) };
        granularity.min(CHUNK_PAYLOAD_BYTES) / width * width
    }
    pub fn append(&mut self, pcm: &[u8], started_at_ms: u64) -> io::Result<usize> {
        self.append_with_clock(pcm, |frames, rate| started_at_ms.saturating_add(frames.saturating_mul(1000) / u64::from(rate)).min(MAX_SIGNED))
    }
    pub fn append_with_clock(&mut self, pcm: &[u8], mut started: impl FnMut(u64, u32) -> u64) -> io::Result<usize> {
        self.healthy()?;
        let Some(format) = self.format else { return Ok(0); };
        let width = width(&format);
        if pcm.len() as u64 % width != 0 { return Err(invalid("unaligned capture append")); }
        let mut consumed = 0;
        let chunk_limit = self.chunk_limit(format);
        while consumed < pcm.len() && self.writable() >= width {
            if self.active.is_none() {
                self.create_active(format, started(consumed as u64 / width, format.sample_rate).min(MAX_SIGNED))?;
            }
            let old = self.chunks.back().unwrap().data.bytes;
            if old >= chunk_limit { self.finalize(true)?; continue; }
            let count = ((pcm.len() - consumed) as u64).min(self.writable()).min(chunk_limit - old) / width * width;
            let payload = &pcm[consumed..consumed + count as usize];
            let (offset, name) = { let g = &self.chunks.back().unwrap().data; (g.offset, g.name()) };
            let write_result = {
                let active = self.active.as_ref().unwrap();
                let before = self.disk.bound(&name, &active.file)?;
                if before != self.chunks.back().unwrap().stamp || before.len != offset + old {
                    self.poisoned = true;
                    return Err(changed("active PCM append boundary changed"));
                }
                active.file.write_all_at(payload, offset + old)
            };
            if let Err(primary) = write_result {
                self.continuation = false;
                let repaired = self.salvage_append(old, payload);
                return match repaired {
                    Ok(()) => Err(primary),
                    Err(error) => { self.poisoned = true; Err(io::Error::other(format!("{primary}; PCM append recovery: {error}"))) }
                };
            }
            self.record_write(payload)?;
            consumed += count as usize;
            if old + count == chunk_limit { self.finalize(true)?; }
            if !self.deferred && self.kind == BufferKind::Looping { self.maintain()?; }
        }
        Ok(consumed)
    }
    fn salvage_append(&mut self, old: u64, attempted: &[u8]) -> io::Result<()> {
        let chunk = &self.chunks.back().unwrap().data;
        let active = self.active.as_ref().unwrap();
        let stamp = self.disk.bound(&chunk.name(), &active.file)?;
        let start = chunk.offset + old;
        let count = stamp.len.checked_sub(start).filter(|&n| n <= attempted.len() as u64)
            .ok_or_else(|| changed("unknown partial append boundary"))?;
        if !stamp.same_object(self.chunks.back().unwrap().stamp) { return Err(changed("append inode changed")); }
        let mut actual = vec![0; count as usize];
        active.file.read_exact_at(&mut actual, start)?;
        if actual != attempted[..count as usize] { return Err(changed("partial append bytes uncertain")); }
        let aligned = count / width(&chunk.format) * width(&chunk.format);
        if count != aligned {
            self.preserve_suffix(&chunk.name(), &actual[aligned as usize..])?;
            active.file.set_len(start + aligned)?;
        }
        self.record_write(&attempted[..aligned as usize])?;
        self.sync_active_payload().map(|_| ())
    }
    fn record_write(&mut self, payload: &[u8]) -> io::Result<()> {
        let active = self.active.as_mut().unwrap();
        let chunk = self.chunks.back_mut().unwrap();
        let result = self.disk.bound(&chunk.data.name(), &active.file);
        let stamp = match result {
            Ok(s) if s.same_object(chunk.stamp) && s.len == chunk.data.offset + chunk.data.bytes + payload.len() as u64 => s,
            Ok(_) => { self.poisoned = true; return Err(changed("active file size changed")); }
            Err(e) => { self.poisoned = true; return Err(e); }
        };
        chunk.stamp = stamp;
        active.crc.update(payload);
        let frames = payload.len() as u64 / width(&chunk.data.format);
        chunk.data.bytes += payload.len() as u64;
        chunk.data.frames += frames;
        chunk.data.checksum = active.crc.value();
        self.last = chunk.data.time_at(chunk.data.frames);
        let seconds = frames as f64 / f64::from(chunk.data.format.sample_rate);
        self.add_totals(payload.len() as i64, seconds);
        Ok(())
    }
    fn create_active(&mut self, format: PcmFormat, created: u64) -> io::Result<()> {
        // IDs occupied by retired leases, corrupt files or outstanding references cannot be reused.
        let _lock = pins::mutation()?;
        let membership = pins::membership(&self.no_backup, &self.root, &self.disk)?;
        if membership.is_unknown() { return Err(busy("PCM reference ownership is uncertain")); }
        let first = self.next;
        let id = loop {
            let id = self.next;
            self.next = self.next.wrapping_add(1);
            let name = id.to_string();
            if !membership.contains(id) && !self.retired.contains_key(&id) && !self.marker_removals.contains_key(&id) &&
                self.disk.probe(&name)?.is_none() && self.retired_dir.probe(&name)?.is_none() {
                break id;
            }
            if self.next == first { return Err(invalid("PCM chunk ID space exhausted")); }
        };
        let geometry = Geometry { id, created, format, bytes: 0, frames: 0, checksum: 0,
            generation: 1, offset: CHUNK_HEADER_BYTES, continuous: self.continuation, finalized: false };
        self.continuation = false;
        let name = geometry.name();
        let initial_header = header(&geometry);
        let file = self.disk.reserve_file(&name)?;
        let mut created_stamp = None;
        let initialized = (|| -> io::Result<Stamp> {
            let created = Stamp::of(&file)?;
            created_stamp = Some(created);
            if created.len != 0 || self.disk.bound(&name, &file)? != created {
                return Err(changed("new PCM reservation changed before initialization"));
            }
            file.write_all_at(&initial_header, 0)?;
            file.sync_all()?;
            self.disk.sync()?;
            let stamp = self.disk.bound(&name, &file)?;
            if !stamp.same_object(created) || stamp.len != CHUNK_HEADER_BYTES {
                return Err(changed("new PCM header changed during initialization"));
            }
            Ok(stamp)
        })();
        let stamp = match initialized {
            Ok(stamp) => stamp,
            Err(primary) => {
                // Keep the created object pinned until cleanup has proved its exact claim.
                // Never turn a replacement at the numeric path into deletion authority.
                let cleanup = (|| -> io::Result<()> {
                    if self.disk.probe(&name)?.is_none() { return self.disk.sync(); }
                    let created = created_stamp.ok_or_else(|| changed("failed PCM creation has no object proof"))?;
                    let before = self.disk.bound(&name, &file)?;
                    if !before.same_object(created) || before.len > CHUNK_HEADER_BYTES {
                        return Err(changed("failed PCM creation changed object or length"));
                    }
                    let count = before.len as usize;
                    let mut written = [0; CHUNK_HEADER_BYTES as usize];
                    file.read_exact_at(&mut written[..count], 0)?;
                    if written[..count] != initial_header[..count] || self.disk.bound(&name, &file)? != before {
                        return Err(changed("failed PCM creation contains unowned bytes"));
                    }
                    let claim = format!(".reverb-create-delete-{}.pending", uuid()?);
                    let moved = self.disk.move_to(&name, &self.disk, &claim, false);
                    // Rename may have committed before returning an error. Reconcile only
                    // this UUID claim against the still-open original descriptor.
                    let removed = (|| -> io::Result<()> {
                        let claimed = self.disk.bound(&claim, &file)?;
                        if !claimed.same_object(created) || claimed.len != before.len || self.disk.probe(&name)?.is_some() {
                            return Err(changed("failed PCM cleanup claim is uncertain"));
                        }
                        file.read_exact_at(&mut written[..count], 0)?;
                        if written[..count] != initial_header[..count] || self.disk.bound(&claim, &file)? != claimed {
                            return Err(changed("failed PCM cleanup claim changed bytes"));
                        }
                        self.disk.sync()?;
                        if self.disk.bound(&claim, &file)? != claimed || self.disk.probe(&name)?.is_some() {
                            return Err(changed("failed PCM cleanup changed before unlink"));
                        }
                        self.disk.unlink(&claim, claimed)
                    })();
                    match removed { Ok(()) => Ok(()), Err(error) => finish(moved, Err(error)) }
                })();
                let closed = close_file(file);
                if cleanup.is_err() || closed.is_err() { self.poisoned = true; }
                return finish(finish(Err(primary), cleanup), closed);
            }
        };
        self.chunks.push_back(Chunk { data: geometry, lease: Arc::new(()), stamp });
        self.active = Some(Active { file, crc: Crc::new(), checkpoint_bytes: 0 });
        Ok(())
    }
    pub fn sync_active_payload(&mut self) -> io::Result<u64> {
        self.healthy()?;
        // Gap payloads and FINAL slots are already durable. Publish their ordering
        // even when capture is still suppressed or the new active payload is unchanged.
        if self.capture_gap_index_pending { self.write_index()?; }
        self.sync_active_payload_only()
    }
    fn sync_active_payload_only(&mut self) -> io::Result<u64> {
        let Some(active) = self.active.as_mut() else { return Ok(0); };
        let chunk = self.chunks.back_mut().unwrap();
        if active.checkpoint_bytes == chunk.data.bytes { return Ok(0); }
        let count = chunk.data.bytes - active.checkpoint_bytes;
        let result = write_slot(&self.disk, chunk, &active.file, false);
        if result.is_err() { self.poisoned = true; }
        result?;
        active.checkpoint_bytes = chunk.data.bytes;
        Ok(count)
    }
    pub fn checkpoint(&mut self) -> io::Result<()> {
        self.healthy()?;
        self.sync_active_payload_only()?;
        self.write_index()
    }
    pub fn seal(&mut self) -> io::Result<()> { self.finalize(false) }
    /// Durably end an omitted capture span; publish its index on the next sync cadence.
    pub fn seal_capture_gap(&mut self) -> io::Result<()> { self.finalize_with_index(false, true) }
    /// Seal for a pinned snapshot without introducing a capture discontinuity.
    pub fn seal_continuous(&mut self) -> io::Result<()> { self.finalize(true) }
    fn finalize(&mut self, continuous: bool) -> io::Result<()> {
        self.finalize_with_index(continuous, false)
    }
    fn finalize_with_index(&mut self, continuous: bool, defer_gap_index: bool) -> io::Result<()> {
        self.healthy()?;
        self.continuation = continuous;
        let Some(active) = self.active.take() else {
            return if !defer_gap_index && self.capture_gap_index_pending { self.write_index() } else { Ok(()) };
        };
        let chunk = self.chunks.back_mut().unwrap();
        if let Err(error) = write_slot(&self.disk, chunk, &active.file, true) {
            self.poisoned = true;
            return finish(Err(error), close_file(active.file));
        }
        if defer_gap_index { self.capture_gap_index_pending = true; }
        // Even a terminal descriptor error must not hide a successfully sealed timeline.
        let closed = close_file(active.file);
        let indexed = if defer_gap_index { Ok(()) } else { self.write_index() };
        finish(indexed, closed)
    }
    pub fn close(mut self) -> io::Result<()> { self.seal()?; self.checkpoint() }
    pub fn clear_step(&mut self) -> io::Result<Maintenance> {
        self.healthy()?;
        if self.active.is_some() { self.seal()?; }
        let Some(front) = self.chunks.front() else { self.last = 0; return Ok(Maintenance::Idle); };
        self.retire(front.data.id)?;
        if self.chunks.is_empty() { self.last = 0; }
        Ok(Maintenance::Progress)
    }
    pub fn clear(&mut self) -> io::Result<()> {
        while self.clear_step()? == Maintenance::Progress {}
        self.maintain()
    }
    pub fn maintenance_needed(&self) -> bool { !self.retired.is_empty() || !self.marker_removals.is_empty() || self.exceeded() }
    pub fn maintain(&mut self) -> io::Result<()> {
        while self.maintenance_step()? == Maintenance::Progress {}
        Ok(())
    }
    fn exceeded(&self) -> bool {
        self.limit.value > 0 && (match self.limit.mode {
            RetentionMode::Size => self.bytes > self.limit.value,
            RetentionMode::Time => {
                let boundary = if self.kind == BufferKind::Looping { self.chunks.front() } else { self.chunks.back() };
                boundary.is_some_and(|c| {
                    let g = &c.data;
                    if g.frames == 0 { self.seconds > self.limit.value as f64 } else {
                        whole_frames(self.limit.value as f64 * f64::from(g.format.sample_rate),
                            (self.seconds - g.seconds()).max(0.) * f64::from(g.format.sample_rate)) < g.frames
                    }
                })
            }
        })
    }
    pub fn maintenance_step(&mut self) -> io::Result<Maintenance> {
        self.healthy()?;
        // A pinned boundary must not starve an unrelated eligible retirement.
        let ids: Vec<_> = self.retired.keys().copied().collect();
        for id in ids { if self.cleanup_retired(id)? { return Ok(Maintenance::Progress); } }
        let ids: Vec<_> = self.marker_removals.keys().copied().collect();
        for id in ids { if self.cleanup_marker(id)? { return Ok(Maintenance::Progress); } }
        if self.exceeded() {
            self.sync_active_payload()?;
            let looping = self.kind == BufferKind::Looping;
            let choice = if looping { self.chunks.front() } else { self.chunks.back() };
            if let Some(c) = choice {
                if !c.data.finalized {
                    if looping { return Ok(Maintenance::Blocked); }
                    self.finalize(false)?;
                }
                let c = if looping { self.chunks.front().unwrap() } else { self.chunks.back().unwrap() };
                let g = &c.data;
                let drop_frames = match self.limit.mode {
                    RetentionMode::Size => self.bytes.saturating_sub(self.limit.value).min(g.bytes).div_ceil(width(&g.format)),
                    RetentionMode::Time => g.frames.saturating_sub(whole_frames(
                        self.limit.value as f64 * f64::from(g.format.sample_rate),
                        (self.seconds - g.seconds()).max(0.) * f64::from(g.format.sample_rate))),
                }.min(g.frames);
                let id = g.id;
                if drop_frames == g.frames || (looping && !self.deferred && !self.exact_trim) {
                    self.retire_checked(id)?;
                } else {
                    let selected = if looping { drop_frames..g.frames } else { 0..g.frames - drop_frames };
                    if Arc::strong_count(&c.lease) > 1 || !self.trim(id, selected)? { return Ok(Maintenance::Leased); }
                }
                return Ok(Maintenance::Progress);
            }
        }
        self.exact_trim = false;
        Ok(if self.retired.is_empty() && self.marker_removals.is_empty() { Maintenance::Idle } else { Maintenance::Leased })
    }
    fn retire_checked(&mut self, id: u32) -> io::Result<()> {
        let chunk = self.chunks.iter().find(|c| c.data.id == id).unwrap();
        let file = self.disk.open_file(&chunk.data.name(), libc::O_RDONLY)?;
        self.verify_chunk(chunk, &file)?;
        self.retire(id)
    }
    fn verify_chunk(&self, c: &Chunk, file: &File) -> io::Result<()> {
        let before = self.disk.bound(&c.data.name(), file)?;
        if before != c.stamp || before.len != c.data.offset + c.data.bytes || read_header(file)?.as_ref() != Some(&c.data) ||
            crc_file(file, c.data.offset, c.data.bytes)? != c.data.checksum ||
            self.disk.bound(&c.data.name(), file)? != before
        { return Err(changed("retention chunk failed its content proof")); }
        Ok(())
    }
    fn retire(&mut self, id: u32) -> io::Result<()> {
        let _lock = pins::mutation()?;
        let pos = self.chunks.iter().position(|c| c.data.id == id).ok_or_else(|| invalid("unknown PCM retirement"))?;
        let c = &self.chunks[pos];
        let stamp = self.disk.probe(&c.data.name())?.filter(|&s| s == c.stamp).ok_or_else(|| changed("retirement source changed"))?;
        let marker = marker(&c.data, stamp);
        let name = c.data.name();
        let result = self.retired_dir.state()?.publish(&name, marker.as_bytes());
        if result.as_ref().is_err_and(|e| !e.publication_started) { return result.map(|_| ()).map_err(io::Error::other); }
        let marker_proof = (|| {
            let stamp = self.retired_dir.probe(&name)?.ok_or_else(|| changed("retirement marker disappeared"))?;
            if read_regular(&self.retired_dir, &name, 256)?.as_deref() != Some(marker.as_bytes()) ||
                self.retired_dir.probe(&name)? != Some(stamp) { return Err(changed("retirement marker changed")); }
            Ok(stamp)
        })();
        let marker_stamp = match marker_proof {
            Ok(stamp) => stamp,
            Err(error) => { self.poisoned = true; return Err(error); }
        };
        let newest = pos + 1 == self.chunks.len();
        let c = self.chunks.remove(pos).unwrap();
        self.add_totals(-(c.data.bytes as i64), -c.data.seconds());
        if newest { self.continuation = false; }
        self.last = self.chunks.back().map_or(0, |c| c.data.time_at(c.data.frames));
        self.retired.insert(id, Retired { chunk: c, claim: None, marker_stamp });
        result.map_err(io::Error::other)?;
        self.write_index()
    }
    fn cleanup_retired(&mut self, id: u32) -> io::Result<bool> {
        let _lock = pins::mutation()?;
        let r = self.retired.get_mut(&id).unwrap();
        let numeric = id.to_string();
        if Arc::strong_count(&r.chunk.lease) > 1 || pins::protected(&self.no_backup, &self.root, &self.disk, id)? { return Ok(false); }
        self.retired_dir.sync()?;
        let marker_stamp = r.marker_stamp;
        let Some(marker_bytes) = read_regular(&self.retired_dir, &numeric, 256)? else {
            // An earlier marker unlink might have succeeded before its barrier.
            if self.disk.probe(&numeric)?.is_some() || r.claim.as_ref().map(|name| self.disk.probe(name)).transpose()?.flatten().is_some() {
                return Err(changed("PCM retirement marker missing before unlink"));
            }
            self.disk.sync()?;
            self.retired.remove(&id);
            return Ok(true);
        };
        if self.retired_dir.probe(&numeric)? != Some(marker_stamp) ||
            !marker_matches(&marker_bytes, &r.chunk.data, r.chunk.stamp) {
            return Err(changed("PCM retirement marker changed owner"));
        }
        if r.claim.is_some() && self.disk.probe(&numeric)?.is_some() {
            return Err(changed("retirement claim has a numeric counterpart"));
        }
        let name = r.claim.as_deref().unwrap_or(&numeric);
        let current = self.disk.probe(name)?;
        if let Some(stamp) = current {
            let file = self.disk.open_file(name, libc::O_RDONLY)?;
            let same = self.disk.bound(name, &file)? == stamp && marker_matches(&marker_bytes, &r.chunk.data, stamp)
                && read_header(&file)?.as_ref() == Some(&r.chunk.data)
                && stamp.len == r.chunk.data.offset + r.chunk.data.bytes
                && crc_file(&file, r.chunk.data.offset, r.chunk.data.bytes)? == r.chunk.data.checksum
                && self.disk.bound(name, &file)? == stamp;
            if !same {
                preserve_bound(&self.root, &self.disk, name, "retired-changed", &file, stamp)?;
            } else {
                if r.claim.is_none() {
                    let next = format!(".reverb-retired-delete-{}.pending", uuid()?);
                    if self.disk.bound(&numeric, &file)? != stamp { return Err(changed("retirement source replaced")); }
                    // Retain the exact claim name even when rename commits before reporting failure.
                    r.claim = Some(next.clone());
                    let moved = move_private(&self.disk, &numeric, &self.disk, &next);
                    if !self.disk.bound(&next, &file).is_ok_and(|s| s.same_object(stamp) && s.len == stamp.len) ||
                        self.disk.probe(&numeric)?.is_some() {
                        if self.disk.bound(&numeric, &file).ok() == Some(stamp) && self.disk.probe(&next)?.is_none() {
                            r.claim = None;
                        }
                        return Err(moved.err().unwrap_or_else(|| changed("retirement claim publication is uncertain")));
                    }
                }
                let claim = r.claim.as_ref().unwrap();
                self.disk.sync()?;
                let claimed = self.disk.bound(claim, &file)?;
                if !claimed.same_object(stamp) || claimed.len != stamp.len ||
                    read_header(&file)?.as_ref() != Some(&r.chunk.data) ||
                    crc_file(&file, r.chunk.data.offset, r.chunk.data.bytes)? != r.chunk.data.checksum ||
                    self.disk.bound(claim, &file)? != claimed || self.disk.probe(&numeric)?.is_some() ||
                    self.retired_dir.probe(&numeric)? != Some(marker_stamp)
                { return Err(changed("retirement claim bytes changed")); }
                self.disk.unlink(claim, claimed)?;
            }
            close_file(file)?;
        }
        if self.disk.probe(&numeric)?.is_some() ||
            r.claim.as_ref().map(|name| self.disk.probe(name)).transpose()?.flatten().is_some() {
            return Err(changed("retirement source is not absent"));
        }
        self.disk.sync()?;
        self.write_index()?;
        if self.disk.probe(&numeric)?.is_some() ||
            read_regular(&self.retired_dir, &numeric, 256)?.as_deref() != Some(marker_bytes.as_slice()) {
            return Err(changed("retirement changed before marker removal"));
        }
        self.retired_dir.unlink(&numeric, marker_stamp)?;
        self.retired.remove(&id);
        Ok(true)
    }
    fn cleanup_marker(&mut self, id: u32) -> io::Result<bool> {
        let _lock = pins::mutation()?;
        if pins::protected(&self.no_backup, &self.root, &self.disk, id)? { return Ok(false); }
        let name = id.to_string();
        if self.disk.probe(&name)?.is_some() { return Err(changed("marker-only retirement regained numeric PCM")); }
        // Startup ownership is not permanent absence proof: a claim may have appeared later.
        for entry in self.disk.entries()? {
            let entry = entry?;
            let filename = entry.file_name();
            let Some(claim) = filename.to_str().filter(|name| claim_name(name)) else { continue; };
            let file = self.disk.open_file(claim, libc::O_RDONLY)?;
            let before = self.disk.bound(claim, &file)?;
            let geometry = read_header(&file)?.ok_or_else(|| changed("unclassified PCM deletion claim"))?;
            let unchanged = self.disk.bound(claim, &file)? == before;
            close_file(file)?;
            if !unchanged || geometry.id == id {
                return Err(changed("hidden PCM claim still needs its retirement marker"));
            }
        }
        self.disk.sync()?;
        let (bytes, stamp) = &self.marker_removals[&id];
        match self.retired_dir.probe(&name)? {
            None => self.retired_dir.sync()?, // Retry a visibly completed unlink's failed barrier.
            Some(current) if current == *stamp && read_regular(&self.retired_dir, &name, 256)?.as_ref() == Some(bytes) => {
                if self.disk.probe(&name)?.is_some() { return Err(changed("marker-only PCM absence changed")); }
                self.retired_dir.unlink(&name, *stamp)?;
            }
            Some(_) => return Err(changed("marker-only retirement changed owner")),
        }
        if self.disk.probe(&name)?.is_some() { return Err(changed("PCM appeared before retirement release")); }
        self.marker_removals.remove(&id);
        Ok(true)
    }
    fn trim(&mut self, id: u32, selected: std::ops::Range<u64>) -> io::Result<bool> {
        let _lock = pins::mutation()?;
        if pins::protected(&self.no_backup, &self.root, &self.disk, id)? { return Ok(false); }
        let i = self.chunks.iter().position(|c| c.data.id == id).unwrap();
        let c = &self.chunks[i];
        let name = c.data.name();
        let source = self.disk.open_file(&name, libc::O_RDONLY)?;
        self.verify_chunk(c, &source)?;
        if !c.data.finalized || selected.start >= selected.end || selected.end > c.data.frames ||
            selected.end - selected.start == c.data.frames {
            return Err(invalid("invalid retention boundary"));
        }
        let original_proof = hash_file(&source, &mut || Ok(()))?;
        if self.disk.bound(&name, &source)? != c.stamp { return Err(changed("retention source changed during proof")); }
        let mut replacement = c.data.clone();
        let fw = width(&replacement.format);
        replacement.created = replacement.time_at(selected.start);
        replacement.frames = selected.end - selected.start;
        replacement.bytes = replacement.frames * fw;
        if selected.start != 0 { replacement.continuous = false; }
        replacement.generation = next_generation(replacement.generation);
        let temp_name = format!(".reverb-trim-{}.pending", uuid()?);
        let temp = self.disk.reserve_file(&temp_name)?;
        let mut payload = vec![0; replacement.bytes as usize];
        source.read_exact_at(&mut payload, c.data.offset + selected.start * fw)?;
        replacement.checksum = crc(&payload);
        temp.write_all_at(&header(&replacement), 0)?;
        temp.write_all_at(&payload, replacement.offset)?;
        temp.sync_all()?;
        if self.disk.bound(&name, &source)? != c.stamp { return Err(changed("retention input changed during copy")); }
        let new_stamp = self.disk.bound(&temp_name, &temp)?;
        let replacement_proof = hash_file(&temp, &mut || Ok(()))?;
        if replacement_proof.0 != replacement.offset + replacement.bytes ||
            read_header(&temp)?.as_ref() != Some(&replacement) ||
            crc_file(&temp, replacement.offset, replacement.bytes)? != replacement.checksum ||
            self.disk.bound(&temp_name, &temp)? != new_stamp || self.disk.bound(&name, &source)? != c.stamp {
            return Err(changed("retention replacement proof changed"));
        }
        // Complete both descriptor releases before publishing the replacement.
        let close_output = close_file(temp);
        match (close_output, close_file(source)) {
            (Ok(()), Ok(())) => (),
            (Err(primary), Err(other)) => return Err(io::Error::other(format!("{primary}; retention source close: {other}"))),
            (Err(error), _) | (_, Err(error)) => return Err(error),
        }
        if self.disk.probe(&temp_name)? != Some(new_stamp) || self.disk.probe(&name)? != Some(c.stamp) {
            return Err(changed("retention input changed before replacement"));
        }
        let move_result = self.disk.move_to(&temp_name, &self.disk, &name, true);
        // A rename error is not evidence that the old file survived. Classify the actual
        // live object against both complete proofs before changing runtime geometry.
        let observed = (|| -> io::Result<(Stamp, bool)> {
            let file = self.disk.open_file(&name, libc::O_RDONLY)?;
            let stamp = self.disk.bound(&name, &file)?;
            let proof = hash_file(&file, &mut || Ok(()))?;
            let geometry = read_header(&file)?;
            if self.disk.bound(&name, &file)? != stamp { return Err(changed("retention target changed during proof")); }
            if stamp.same_object(new_stamp) && proof == replacement_proof && geometry.as_ref() == Some(&replacement) {
                Ok((stamp, true))
            } else if stamp.same_object(c.stamp) && proof == original_proof && geometry.as_ref() == Some(&c.data) {
                Ok((stamp, false))
            } else { Err(changed("retention replacement is uncertain")) }
        })();
        let stamp = match observed {
            Ok((stamp, true)) => stamp,
            Ok((stamp, false)) => {
                self.chunks[i].stamp = stamp;
                return Err(move_result.err().unwrap_or_else(|| changed("retention replacement did not publish")));
            }
            Err(error) => {
                self.poisoned = true;
                return Err(match move_result {
                    Err(primary) => io::Error::other(format!("{primary}; retention target proof: {error}")),
                    Ok(()) => error,
                });
            }
        };
        let delta = replacement.bytes as i64 - c.data.bytes as i64;
        let duration = replacement.seconds() - c.data.seconds();
        self.chunks[i] = Chunk { data: replacement, lease: Arc::new(()), stamp };
        self.add_totals(delta, duration);
        if i + 1 == self.chunks.len() && selected.start == 0 { self.continuation = false; }
        self.last = self.chunks.back().map_or(0, |c| c.data.time_at(c.data.frames));
        // The replacement is already visible: snapshots must follow it even if fsync fails.
        self.disk.sync()?;
        self.write_index()?;
        Ok(true)
    }
    pub fn acquire_range(&self, start: f64, end: f64) -> io::Result<Option<RangeLease>> {
        self.healthy()?;
        if !start.is_finite() || !end.is_finite() || end <= start { return Ok(None); }
        let mut nonempty = self.chunks.iter().filter(|c| c.data.frames > 0).peekable();
        let Some(rate) = nonempty.peek().map(|c| c.data.format.sample_rate) else { return Ok(None); };
        let uniform = nonempty.clone().all(|c| c.data.format.sample_rate == rate);
        let frames_total: u64 = if uniform { nonempty.clone().map(|c| c.data.frames).sum() } else { 0 };
        let uniform = uniform && frames_total <= (1 << 53);
        let duration = if uniform { frames_total as f64 / f64::from(rate) } else { self.seconds };
        let start = start.clamp(0., duration);
        let end = end.clamp(start, duration);
        if start == end { return Ok(None); }
        let begin_frame = (start * f64::from(rate)).floor() as u64;
        let final_frame = if end == duration { frames_total } else { (end * f64::from(rate)).ceil() as u64 };
        let (mut cursor, mut seconds, mut count, mut total_frames) = (0., 0., 0u64, 0u64);
        let mut groups: [Vec<PcmSegment>; 3] = std::array::from_fn(|_| Vec::new());
        let mut tokens = HashMap::new();
        let mut indexes = None;
        let segment = |c: &Chunk, first, frames, at, until, position| PcmSegment {
            geometry: c.data.clone(), first_frame: first, frame_count: frames,
            timeline_start_seconds: at, timeline_end_seconds: until, timeline_start_frame: position,
            continues_previous: c.data.continuous, prefix_bytes: c.data.bytes, prefix_crc: c.data.checksum,
        };
        for (i, c) in self.chunks.iter().enumerate() {
            let g = &c.data;
            let next = cursor + g.seconds();
            let (first, last) = if uniform {
                (begin_frame.saturating_sub(count), final_frame.saturating_sub(count))
            } else {
                let sr = f64::from(g.format.sample_rate);
                (((start - cursor) * sr).floor() as u64, ((end - cursor) * sr).ceil() as u64)
            };
            let (first, last) = (first.min(g.frames), last.min(g.frames));
            cursor = next;
            count += g.frames;
            if last <= first { continue; }
            let frames = last - first;
            let until = if uniform { (total_frames + frames) as f64 / f64::from(rate) }
                else { seconds + frames as f64 / f64::from(g.format.sample_rate) };
            groups[0].push(segment(c, first, frames, seconds, until, uniform.then_some(total_frames)));
            seconds = until;
            total_frames += frames;
            tokens.insert(g.id, (Arc::clone(&c.lease), c.stamp));
            indexes = Some((indexes.map_or(i, |(first, _)| first), i));
        }
        let Some((mut first, mut last)) = indexes else { return Ok(None); };
        let start_ms = groups[0][0].started_at_ms();
        let tail = groups[0].last().unwrap();
        let end_ms = tail.geometry.time_at(tail.first_frame + tail.frame_count);
        // The selected segment already owns any same-chunk context. Add only adjacent,
        // uninterrupted same-format chunks up to the converter's maximum filter radius.
        let cap = crate::audio::pcm::MAX_FILTER_RADIUS as u64;
        let mut left = cap.saturating_sub(groups[0][0].first_frame);
        let mut right = cap.saturating_sub(tail.geometry.frames - tail.first_frame - tail.frame_count);
        while left > 0 && first > 0 {
            let prev = &self.chunks[first - 1];
            let next = &self.chunks[first];
            if !continuous(&prev.data, &next.data) { break; }
            let frames = prev.data.frames.min(left);
            if frames == 0 { break; }
            groups[1].push(segment(prev, prev.data.frames - frames, frames, 0., 0., None));
            tokens.insert(prev.data.id, (Arc::clone(&prev.lease), prev.stamp));
            left -= frames;
            first -= 1;
        }
        groups[1].reverse();
        while right > 0 && last + 1 < self.chunks.len() {
            let prev = &self.chunks[last];
            let next = &self.chunks[last + 1];
            if !continuous(&prev.data, &next.data) { break; }
            let frames = next.data.frames.min(right);
            if frames == 0 { break; }
            groups[2].push(segment(next, 0, frames, 0., 0., None));
            tokens.insert(next.data.id, (Arc::clone(&next.lease), next.stamp));
            right -= frames;
            last += 1;
        }
        Ok(Some(RangeLease { root: self.root.clone(), chunks: self.disk.clone(), owner: Arc::clone(&self.owner),
            tokens, groups, started_at_ms: start_ms, ended_at_ms: end_ms, duration_seconds: seconds }))
    }
    pub(super) fn seal_for_save(&mut self, lease: &RangeLease) -> io::Result<()> {
        if !Arc::ptr_eq(&self.owner, &lease.owner) { return Err(invalid("lease belongs to a different PCM store")); }
        if self.active.is_some() && self.chunks.back().is_some_and(|c| lease.tokens.contains_key(&c.data.id)) {
            self.finalize(true)?;
        }
        Ok(())
    }
    fn write_index(&mut self) -> io::Result<()> {
        let size = self.chunks.len().checked_mul(48).and_then(|n| n.checked_add(28)).filter(|&n| n <= INDEX_MAX)
            .ok_or_else(|| invalid("PCM index too large"))?;
        let generation = next_generation(self.generation);
        let mut bytes = vec![0; size];
        put32(&mut bytes, 0, INDEX_MAGIC); put32(&mut bytes, 4, 2);
        put64(&mut bytes, 8, generation); put32(&mut bytes, 16, self.next);
        put32(&mut bytes, 20, self.chunks.len() as u32);
        for (i, c) in self.chunks.iter().enumerate() {
            let at = 24 + i * 48;
            let g = &c.data;
            put32(&mut bytes, at, g.id); put32(&mut bytes, at + 4, if g.finalized { 2 } else { 1 });
            put64(&mut bytes, at + 8, g.created); put64(&mut bytes, at + 16, g.bytes); put64(&mut bytes, at + 24, g.frames);
            put32(&mut bytes, at + 32, g.format.sample_rate); put32(&mut bytes, at + 36, u32::from(g.format.channels));
            put32(&mut bytes, at + 40, code(g.format.encoding)); put32(&mut bytes, at + 44, g.checksum);
        }
        let crc = crc(&bytes[..size - 4]);
        put32(&mut bytes, size - 4, crc);
        publish(&self.root, if generation & 1 == 0 { "index.a" } else { "index.b" }, &bytes)?;
        self.generation = generation;
        self.capture_gap_index_pending = false;
        Ok(())
    }
    fn recover(&mut self) -> io::Result<()> {
        let _lock = pins::mutation()?;
        let mut index = None;
        for name in ["index.a", "index.b"] {
            let Some(stamp) = self.root.probe(name)? else { continue; };
            let file = self.root.open_file(name, libc::O_RDONLY)?;
            if self.root.bound(name, &file)? != stamp { return Err(changed("PCM index changed before read")); }
            let data = if (28..=INDEX_MAX as u64).contains(&stamp.len) {
                let mut data = vec![0; stamp.len as usize];
                file.read_exact_at(&mut data, 0)?;
                Some(data)
            } else { None };
            if self.root.bound(name, &file)? != stamp { return Err(changed("PCM index changed during read")); }
            if let Some(decoded) = data.as_deref().and_then(decode_index) {
                if index.as_ref().is_none_or(|old: &Index| decoded.generation > old.generation) { index = Some(decoded); }
            } else {
                self.events.push(format!("Malformed PCM index {name}"));
                preserve_bound(&self.root, &self.root, name, "index-corrupt", &file, stamp)?;
            }
        }
        // RVIX uses .tmp (Kotlin) or .new (Rust), never the generic AtomicFile .bak.
        // Preserve incomplete artifacts before the generic publisher can recover them.
        for name in ["index.a.new", "index.b.new", "index.a.tmp", "index.b.tmp", "index.a.bak", "index.b.bak"] {
            if let Some(stamp) = self.root.probe(name)? {
                let file = self.root.open_file(name, libc::O_RDONLY)?;
                preserve_bound(&self.root, &self.root, name, "index-incomplete", &file, stamp)?;
            }
        }
        let mut markers = BTreeMap::new();
        for entry in self.retired_dir.names()? {
            let Some(name) = entry.to_str() else { continue; };
            if let Some(id) = numeric_id(name) {
                let Some(stamp) = self.retired_dir.probe(name)? else { continue; };
                let data = read_regular(&self.retired_dir, name, 256)?.ok_or_else(|| changed("retirement marker disappeared during recovery"))?;
                if self.retired_dir.probe(name)? != Some(stamp) { return Err(changed("retirement marker changed during recovery")); }
                markers.insert(id, (data, stamp));
            }
        }
        self.retired_dir.sync()?;
        let membership = pins::membership(&self.no_backup, &self.root, &self.disk)?;
        let mut found = BTreeMap::<u32, Chunk>::new();
        let mut claims = Vec::new();
        for entry in self.disk.names()? {
            let Some(name) = entry.to_str() else {
                self.events.push("Retained non-UTF-8 PCM artifact".into()); continue;
            };
            if claim_name(name) { claims.push(name.to_owned()); continue; }
            let Some(id) = numeric_id(name) else {
                preserve(&self.root, &self.disk, name, "unrecognized")?;
                continue;
            };
            let pin = membership.contains(id);
            let Some(c) = self.recover_chunk(name, id, pin)? else {
                if !pin { preserve(&self.root, &self.disk, name, "corrupt")?; }
                self.events.push(format!("Malformed retained PCM chunk {name}"));
                continue;
            };
            if let Some((data, marker_stamp)) = markers.get(&id) {
                if marker_matches(data, &c.data, c.stamp) {
                    self.retired.insert(id, Retired { chunk: c, claim: None, marker_stamp: *marker_stamp });
                } else if !pin {
                    preserve(&self.root, &self.disk, name, "retired-ambiguous")?;
                    self.events.push(format!("Ambiguous PCM retirement for {name}"));
                }
            } else { found.insert(id, c); }
        }
        for name in claims {
            let file = self.disk.open_file(&name, libc::O_RDONLY)?;
            let stamp = self.disk.bound(&name, &file)?;
            let recognized = read_header(&file)?.filter(|g| g.finalized && stamp.len == g.offset + g.bytes);
            if let Some(g) = recognized {
                if let Some((marker, marker_stamp)) = markers.get(&g.id) {
                    if !found.contains_key(&g.id) && !self.retired.contains_key(&g.id) && self.disk.probe(&g.name())?.is_none()
                        && marker_matches(marker, &g, stamp)
                    {
                        self.retired.insert(g.id, Retired { chunk: Chunk { data: g, lease: Arc::new(()), stamp },
                            claim: Some(name), marker_stamp: *marker_stamp });
                        continue;
                    }
                }
            }
            preserve(&self.root, &self.disk, &name, "unowned-claim")?;
        }
        if let Some(ix) = index {
            self.generation = ix.generation;
            let matches = ix.rows.iter().all(|(id, created, format)| found.get(id).is_none_or(|c|
                c.data.created == *created && c.data.format == *format));
            if matches {
                self.next = ix.next;
                let mut gap = 0;
                for (id, _, _) in ix.rows {
                    if let Some(c) = found.remove(&id) {
                        if gap > 0 { self.events.push(format!("Missing {gap} interior retained PCM chunk(s)")); }
                        gap = 0;
                        self.restore(c);
                    } else if !self.chunks.is_empty() && !markers.contains_key(&id) { gap += 1; }
                }
                let mut orphan: Vec<_> = found.keys().copied().filter(|id| id.wrapping_sub(self.next) < HALF).collect();
                orphan.sort_unstable_by_key(|id| id.wrapping_sub(self.next));
                for id in orphan {
                    self.restore(found.remove(&id).unwrap());
                    self.next = id.wrapping_add(1);
                }
                for (id, c) in found {
                    if !membership.contains(id) {
                        preserve(&self.root, &self.disk, &c.data.name(), "stale-index")?;
                    }
                    self.events.push(format!("Recovered index-excluded PCM chunk {id}"));
                }
            } else { self.restore_ordered(found); }
        } else { self.restore_ordered(found); }
        // Keep missing marker IDs reserved while either known or legacy pins still own them.
        self.disk.sync()?;
        let end = self.next;
        let last = markers.keys().map(|id| id.wrapping_sub(end)).filter(|d| *d < HALF).max();
        if let Some(last) = last { self.next = end.wrapping_add(last + 1); }
        for (id, (bytes, stamp)) in markers {
            if !self.retired.contains_key(&id) && self.disk.probe(&id.to_string())?.is_none() {
                if marker_geometry(&bytes).is_some_and(|(geometry, _)| geometry.id == id) {
                    // The live timeline is restored first. Only a later one-unit pass can
                    // retire this exact marker after fresh numeric/claim/pin absence proof.
                    self.marker_removals.insert(id, (bytes, stamp));
                } else {
                    self.events.push(format!("Preserved legacy or malformed retirement marker {id}"));
                }
            }
        }
        Ok(())
    }
    fn restore(&mut self, c: Chunk) {
        self.last = c.data.time_at(c.data.frames);
        self.add_totals(c.data.bytes as i64, c.data.seconds());
        self.chunks.push_back(c);
    }
    fn restore_ordered(&mut self, found: BTreeMap<u32, Chunk>) {
        let mut rows: Vec<_> = found.into_values().collect();
        if rows.len() > 1 {
            let start = (0..rows.len()).max_by_key(|&i| rows[(i + 1) % rows.len()].data.id.wrapping_sub(rows[i].data.id)).unwrap();
            let size = rows.len();
            rows.rotate_left((start + 1) % size);
        }
        for c in rows { self.next = c.data.id.wrapping_add(1); self.restore(c); }
    }
    fn recover_chunk(&self, name: &str, id: u32, pinned: bool) -> io::Result<Option<Chunk>> {
        let file = self.disk.open_file(name, libc::O_RDONLY)?;
        let stamp = self.disk.bound(name, &file)?;
        let header = read_header(&file)?;
        if self.disk.bound(name, &file)? != stamp { return Err(changed("PCM chunk changed during header read")); }
        let Some(mut g) = header.filter(|g| g.id == id) else { return Ok(None); };
        let actual = stamp.len.saturating_sub(g.offset);
        let width = width(&g.format);
        let aligned = actual / width * width;
        if aligned == 0 || actual > CHUNK_PAYLOAD_BYTES || aligned < g.bytes { return Ok(None); }
        if g.finalized {
            if actual != g.bytes { return Ok(None); }
            return Ok(Some(Chunk { data: g, stamp, lease: Arc::new(()) }));
        }
        if pinned { return Err(busy("unfinished PCM is protected by a save reference")); }
        if crc_file(&file, g.offset, g.bytes)? != g.checksum || self.disk.bound(name, &file)? != stamp { return Ok(None); }
        let writer = self.disk.open_file(name, libc::O_RDWR)?;
        if self.disk.bound(name, &writer)? != stamp { return Err(changed("active recovery object changed")); }
        if actual != aligned {
            let mut partial = [0u8; 8];
            let length = (actual - aligned) as usize;
            writer.read_exact_at(&mut partial[..length], g.offset + aligned)?;
            self.preserve_suffix(name, &partial[..length])?;
            writer.set_len(g.offset + aligned)?;
        }
        g.bytes = aligned;
        g.frames = aligned / width;
        g.checksum = crc_file(&file, g.offset, aligned)?;
        let mut c = Chunk { data: g, stamp: self.disk.bound(name, &writer)?, lease: Arc::new(()) };
        write_slot(&self.disk, &mut c, &writer, true)?;
        Ok(Some(c))
    }
    fn preserve_suffix(&self, name: &str, suffix: &[u8]) -> io::Result<()> {
        let preserved = self.root.sub("preserved", true)?;
        let name = format!("{name}-partial-frame-{}", uuid()?);
        let output = preserved.reserve_file(&name)?;
        output.write_all_at(suffix, 0)?;
        output.sync_all()?;
        preserved.sync()
    }
}
fn continuous(before: &Geometry, after: &Geometry) -> bool {
    after.continuous && after.id == before.id.wrapping_add(1) && after.format == before.format
}
fn whole_frames(target: f64, current: f64) -> u64 {
    fn ulp(value: f64) -> f64 { f64::from_bits(value.to_bits() + 1) - value }
    (target - current + (8. * (ulp(target) + ulp(current))).min(0.25)).max(0.).floor() as u64
}
fn next_generation(value: u64) -> u64 { if value >= MAX_SIGNED { 1 } else { value + 1 } }
fn numeric_id(name: &str) -> Option<u32> { name.parse::<u32>().ok().filter(|id| id.to_string() == name) }
fn claim_name(name: &str) -> bool {
    name.strip_prefix(".reverb-retired-delete-").and_then(|s| s.strip_suffix(".pending")).is_some_and(uuid_valid)
}
pub(super) fn path_string(path: &Path) -> io::Result<String> {
    path.to_str().map(str::to_owned).ok_or_else(|| invalid("non-UTF-8 storage path"))
}
pub(super) fn crc_file(file: &File, mut at: u64, mut bytes: u64) -> io::Result<u32> {
    let mut crc = Crc::new();
    let mut scratch = [0; 64 * 1024];
    while bytes > 0 {
        let count = bytes.min(scratch.len() as u64) as usize;
        file.read_exact_at(&mut scratch[..count], at)?;
        crc.update(&scratch[..count]);
        at += count as u64;
        bytes -= count as u64;
    }
    Ok(crc.value())
}
fn ascii_number<T: std::str::FromStr>(s: &str) -> Option<T> { s.parse().ok() }
fn marker(g: &Geometry, stamp: Stamp) -> String {
    let body = format!("v3|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}", g.id, g.created, g.format.sample_rate,
        g.format.channels, code(g.format.encoding), g.bytes, g.frames, g.checksum as i32, g.generation,
        b64(stamp.identity().as_bytes()));
    format!("{body}|{}", crc(body.as_bytes()))
}
fn marker_matches(data: &[u8], g: &Geometry, stamp: Stamp) -> bool {
    marker_geometry(data).is_some_and(|(m, object)| m.id == g.id && m.created == g.created && m.format == g.format &&
        m.bytes == g.bytes && m.frames == g.frames && m.checksum == g.checksum && m.generation == g.generation &&
        object == (stamp.dev, stamp.ino))
}
fn marker_geometry(data: &[u8]) -> Option<(Geometry, (u64, u64))> {
    if data.len() > 256 { return None; }
    let raw = std::str::from_utf8(data).ok()?.trim();
    let (body, checksum) = raw.rsplit_once('|')?;
    if ascii_number(checksum) != Some(crc(body.as_bytes())) { return None; }
    let p: Vec<_> = body.split('|').collect();
    if p.len() != 11 || p[0] != "v3" { return None; }
    let format = format(ascii_number(p[3])?, ascii_number(p[4])?, ascii_number(p[5])?).ok()?;
    let g = Geometry { id: ascii_number(p[1])?, created: ascii_number(p[2])?, format,
        bytes: ascii_number(p[6])?, frames: ascii_number(p[7])?, checksum: ascii_number::<i32>(p[8])? as u32,
        generation: ascii_number(p[9])?, offset: CHUNK_HEADER_BYTES, continuous: false, finalized: true };
    if g.created > MAX_SIGNED || g.bytes > CHUNK_PAYLOAD_BYTES ||
        g.frames.checked_mul(width(&format)) != Some(g.bytes) || !(1..=MAX_SIGNED).contains(&g.generation) { return None; }
    let identity = unb64(p[10]).ok()?;
    let (dev, ino, _, _) = stat_identity(&identity)?;
    Some((g, (dev, ino)))
}
fn move_private(source: &Dir, name: &str, target: &Dir, new: &str) -> io::Result<()> {
    match source.move_to(name, target, new, false) {
        Err(e) if super::filesystem::unsupported_move(&e) && target.probe(new)?.is_none() =>
            source.move_to(name, target, new, true), // UUID-only, app-private namespace.
        result => result,
    }
}
fn preserve(root: &Dir, source: &Dir, name: &str, reason: &str) -> io::Result<()> {
    let stamp = source.probe(name)?.ok_or_else(|| changed("PCM preservation source vanished"))?;
    let file = source.open_file(name, libc::O_RDONLY)?;
    preserve_bound(root, source, name, reason, &file, stamp)
}
fn preserve_bound(root: &Dir, source: &Dir, name: &str, reason: &str, file: &File, stamp: Stamp) -> io::Result<()> {
    if source.bound(name, file)? != stamp { return Err(changed("PCM preservation source swapped")); }
    file.sync_all()?;
    let dir = root.sub("preserved", true)?;
    let label: String = name.chars().take(32).filter(char::is_ascii).collect();
    let target = format!("{label}-{reason}-{}", uuid()?);
    if source.bound(name, file)? != stamp { return Err(changed("PCM preservation source changed before move")); }
    let moved = move_private(source, name, &dir, &target);
    if dir.bound(&target, file).is_ok_and(|s| s.same_object(stamp) && s.len == stamp.len) &&
        source.probe(name)?.is_none()
    { dir.sync()?; return source.sync(); }
    Err(moved.err().unwrap_or_else(|| changed("PCM preservation postcondition changed")))
}
fn slot(g: &Geometry) -> [u8; 40] {
    let mut out = [0; 40];
    put64(&mut out, 0, g.generation); put32(&mut out, 8, if g.finalized { 2 } else { 1 });
    put32(&mut out, 12, g.checksum); put64(&mut out, 16, g.bytes); put64(&mut out, 24, g.frames);
    let sum = crc(&out[..32]); put32(&mut out, 32, sum);
    out
}
fn header(g: &Geometry) -> [u8; 128] {
    let mut out = [0; 128];
    put32(&mut out, 0, CHUNK_MAGIC); put32(&mut out, 4, 2); put32(&mut out, 8, g.id); put32(&mut out, 12, 128);
    put64(&mut out, 16, g.created); put32(&mut out, 24, g.format.sample_rate);
    put32(&mut out, 28, u32::from(g.format.channels)); put32(&mut out, 32, code(g.format.encoding));
    put32(&mut out, 36, u32::from(g.continuous));
    let sum = crc(&out[..40]); put32(&mut out, 40, sum);
    let at = if g.generation & 1 == 1 { 48 } else { 88 };
    out[at..at + 40].copy_from_slice(&slot(g));
    out
}
fn write_slot(dir: &Dir, chunk: &mut Chunk, file: &File, finalized: bool) -> io::Result<()> {
    let name = chunk.data.name();
    if dir.bound(&name, file)? != chunk.stamp { return Err(changed("chunk changed before checkpoint")); }
    file.sync_all()?;
    let mut g = chunk.data.clone();
    g.generation = next_generation(g.generation);
    g.finalized = finalized;
    file.write_all_at(&slot(&g), if g.generation & 1 == 1 { 48 } else { 88 })?;
    file.sync_all()?;
    let stamp = dir.bound(&name, file)?;
    if !stamp.same_object(chunk.stamp) || stamp.len != g.offset + g.bytes { return Err(changed("PCM checkpoint object changed")); }
    chunk.stamp = stamp;
    chunk.data = g;
    Ok(())
}
pub(super) fn read_header(file: &File) -> io::Result<Option<Geometry>> {
    let mut data = [0; 128];
    if Stamp::of(file)?.len < 128 { return Ok(None); }
    file.read_exact_at(&mut data, 0)?;
    if le32(&data, 0) != CHUNK_MAGIC || le32(&data, 4) != 2 || le32(&data, 12) != 128 || le32(&data, 40) != crc(&data[..40]) {
        return Ok(None);
    }
    let Ok(format) = format(le32(&data, 24), le32(&data, 28), le32(&data, 32)) else { return Ok(None); };
    let chosen = [48, 88].into_iter().filter_map(|at| {
        let s = &data[at..at + 40];
        let generation = le64(s, 0);
        let state = le32(s, 8);
        let bytes = le64(s, 16);
        let frames = le64(s, 24);
        if le32(s, 32) != crc(&s[..32]) || !(1..=MAX_SIGNED).contains(&generation) ||
            !matches!(state, 1 | 2) || bytes > MAX_SIGNED || frames > MAX_SIGNED { return None; }
        Some((generation, state, bytes, frames, le32(s, 12)))
    }).reduce(|a, b| if a.0 >= b.0 { a } else { b });
    let Some((generation, state, bytes, frames, checksum)) = chosen else { return Ok(None); };
    if frames.checked_mul(width(&format)) != Some(bytes) || bytes > CHUNK_PAYLOAD_BYTES || le64(&data, 16) > MAX_SIGNED {
        return Ok(None);
    }
    Ok(Some(Geometry { id: le32(&data, 8), created: le64(&data, 16), format, bytes, frames, checksum,
        generation, offset: 128, continuous: le32(&data, 36) == 1, finalized: state == 2 }))
}
struct Index { next: u32, generation: u64, rows: Vec<(u32, u64, PcmFormat)> }
fn decode_index(data: &[u8]) -> Option<Index> {
    if data.len() < 28 || le32(data, 0) != INDEX_MAGIC || le32(data, 4) != 2 { return None; }
    let count = le32(data, 20) as usize;
    if count.checked_mul(48)?.checked_add(28)? != data.len() || crc(&data[..data.len() - 4]) != le32(data, data.len() - 4) { return None; }
    let generation = le64(data, 8);
    if !(1..=MAX_SIGNED).contains(&generation) { return None; }
    let next = le32(data, 16);
    let mut rows = Vec::with_capacity(count);
    let mut ids = std::collections::HashSet::with_capacity(count);
    for row in data[24..data.len() - 4].chunks_exact(48) {
        let id = le32(row, 0);
        let fmt = format(le32(row, 32), le32(row, 36), le32(row, 40)).ok()?;
        if !ids.insert(id) || !matches!(le32(row, 4), 1 | 2) || le64(row, 16) > CHUNK_PAYLOAD_BYTES ||
            le64(row, 24) > MAX_SIGNED || le64(row, 8) > MAX_SIGNED ||
            rows.last().is_some_and(|&(prior, _, _)| !(1..HALF).contains(&id.wrapping_sub(prior)))
        { return None; }
        rows.push((id, le64(row, 8), fmt));
    }
    if rows.last().is_some_and(|&(id, _, _)| !(1..HALF).contains(&next.wrapping_sub(id))) { return None; }
    Some(Index { generation, next, rows })
}
