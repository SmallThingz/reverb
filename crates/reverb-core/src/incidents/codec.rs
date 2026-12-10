use super::*;

pub(super) const SESSION: &str = "recording-session.bin";
pub(super) const PENDING: &str = "recording-incident-pending.bin";
pub(super) const HISTORY: &str = "recording-incidents.bin";
pub(super) const PROCESS: &str = "app-process.bin";
pub(super) const SESSION_MAX: usize = 46;
pub(super) const PENDING_MAX: usize = 7 + MAX_PENDING_CAPTURE_SESSIONS * (SESSION_MAX - 5 + 16);
// Old Java readers accepted any unsigned-short UTF byte length, then truncated to 384 UTF-16 units.
pub(super) const HISTORY_MAX: usize = 7 + MAX_HISTORY_RECORDS * (83 + u16::MAX as usize);

const SESSION_MAGIC: i32 = 0x5249_5331;
const PENDING_MAGIC: i32 = 0x5249_5031;
const HISTORY_MAGIC: i32 = 0x5249_4831;
const PROCESS_MAGIC: i32 = 0x5249_5032;

struct Input<'a>(&'a [u8]);
impl<'a> Input<'a> {
    fn take(&mut self, n: usize) -> io::Result<&'a [u8]> {
        let (head, rest) = self.0.split_at_checked(n).ok_or_else(|| invalid("truncated incident payload"))?;
        self.0 = rest;
        Ok(head)
    }
    fn exact(self) -> io::Result<()> {
        if self.0.is_empty() { Ok(()) } else { Err(invalid("trailing bytes in incident payload")) }
    }
    fn byte(&mut self) -> io::Result<u8> { Ok(self.take(1)?[0]) }
    fn short(&mut self) -> io::Result<u16> { Ok(u16::from_be_bytes(self.take(2)?.try_into().expect("short slice"))) }
    fn int(&mut self) -> io::Result<i32> { Ok(i32::from_be_bytes(self.take(4)?.try_into().expect("int slice"))) }
    fn long(&mut self) -> io::Result<i64> { Ok(i64::from_be_bytes(self.take(8)?.try_into().expect("long slice"))) }
    fn version(&mut self, magic: i32, versions: std::ops::RangeInclusive<u8>) -> io::Result<u8> {
        if self.int()? != magic { return Err(invalid("incident state magic mismatch")); }
        let version = self.byte()?;
        if !versions.contains(&version) { return Err(invalid("unsupported incident state format")); }
        Ok(version)
    }
    fn modified_utf(&mut self) -> io::Result<Option<IncidentDescription>> {
        let length = self.short()? as usize;
        let mut bytes = self.take(length)?;
        let mut units = Vec::with_capacity(length.min(MAX_DESCRIPTION_UNITS));
        let mut nonblank = false;
        while !bytes.is_empty() {
            let head = bytes[0];
            let (value, n) = match head >> 4 {
                0..=7 => (u16::from(head), 1),
                12 | 13 if bytes.get(1).is_some_and(|n| n & 0xc0 == 0x80) =>
                    ((u16::from(head & 0x1f) << 6) | u16::from(bytes[1] & 0x3f), 2),
                14 if bytes.get(1..3).is_some_and(|b| b.iter().all(|n| n & 0xc0 == 0x80)) =>
                    ((u16::from(head & 0x0f) << 12) | (u16::from(bytes[1] & 0x3f) << 6) | u16::from(bytes[2] & 0x3f), 3),
                _ => return Err(invalid("invalid Java modified UTF-8")),
            };
            nonblank |= !kotlin_whitespace(value);
            if units.len() < MAX_DESCRIPTION_UNITS { units.push(value); }
            bytes = &bytes[n..];
        }
        // Keep Java's UTF-16 code units, including unpaired surrogates in old descriptions.
        Ok(nonblank.then_some(IncidentDescription(units)))
    }
    fn marker(&mut self, has_boot: bool) -> io::Result<SessionMarker> {
        let result = SessionMarker {
            armed: self.byte()? != 0, pid: self.int()?, process_started_elapsed: self.long()?,
            armed_wall: self.long()?, armed_elapsed: self.long()?, package_last_update: self.long()?,
            boot_count: if has_boot { self.int()? } else { -1 },
        };
        validate_marker(result)?;
        Ok(result)
    }
    fn app_marker(&mut self) -> io::Result<AppMarker> {
        let marker = AppMarker { pid: self.int()?, started_wall: self.long()? };
        if marker.pid <= 0 || marker.started_wall <= 0 { return Err(invalid("invalid app process marker")); }
        Ok(marker)
    }
}
fn header(magic: i32, version: u8, capacity: usize) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(capacity);
    int(&mut bytes, magic);
    bytes.push(version);
    bytes
}
fn int(output: &mut Vec<u8>, n: i32) { output.extend(n.to_be_bytes()); }
fn long(output: &mut Vec<u8>, n: i64) { output.extend(n.to_be_bytes()); }
fn count(output: &mut Vec<u8>, n: usize) { output.extend((n as u16).to_be_bytes()); }
fn validate_marker(s: SessionMarker) -> io::Result<()> {
    if s.pid <= 0 || s.process_started_elapsed < 0 || s.armed_wall <= 0 || s.armed_elapsed < 0 || s.boot_count < -1 {
        return Err(invalid("invalid capture session marker"));
    }
    Ok(())
}
fn marker(output: &mut Vec<u8>, s: SessionMarker) {
    output.push(u8::from(s.armed));
    int(output, s.pid);
    for n in [s.process_started_elapsed, s.armed_wall, s.armed_elapsed, s.package_last_update] { long(output, n); }
    int(output, s.boot_count);
}

pub(super) fn decode_session(bytes: &[u8]) -> io::Result<SessionMarker> {
    let mut input = Input(bytes);
    let version = input.version(SESSION_MAGIC, 2..=3)?;
    let s = input.marker(version >= 3)?;
    input.exact()?;
    Ok(s)
}
pub(super) fn encode_session(session: SessionMarker) -> io::Result<Vec<u8>> {
    validate_marker(session)?;
    let mut out = header(SESSION_MAGIC, 3, SESSION_MAX);
    marker(&mut out, session);
    Ok(out)
}

pub(super) fn decode_pending(bytes: &[u8]) -> io::Result<(u8, Vec<PendingCapture>)> {
    let mut input = Input(bytes);
    let version = input.version(PENDING_MAGIC, 1..=3)?;
    let count = input.short()? as usize;
    if count > MAX_PENDING_CAPTURE_SESSIONS { return Err(invalid("pending capture queue exceeds its limit")); }
    let mut sessions = Vec::with_capacity(count);
    for _ in 0..count {
        let marker = input.marker(version >= 3)?;
        let resumed = input.long()?;
        let ended_by = if version == 1 { 0 } else { input.long()? };
        if ended_by < 0 { return Err(invalid("invalid pending capture exit boundary")); }
        sessions.push(PendingCapture { marker, resumed, ended_by });
    }
    input.exact()?;
    Ok((version, sessions))
}
pub(super) fn encode_pending(sessions: &[PendingCapture]) -> io::Result<Vec<u8>> {
    if sessions.len() > MAX_PENDING_CAPTURE_SESSIONS { return Err(invalid("pending capture queue exceeds its limit")); }
    let mut out = header(PENDING_MAGIC, 3, 7 + sessions.len() * (SESSION_MAX - 5 + 16));
    count(&mut out, sessions.len());
    for s in sessions {
        validate_marker(s.marker)?;
        if s.ended_by < 0 { return Err(invalid("invalid pending capture exit boundary")); }
        marker(&mut out, s.marker);
        long(&mut out, s.resumed);
        long(&mut out, s.ended_by);
    }
    Ok(out)
}

fn kind(code: u8, ver: u8) -> io::Result<IncidentKind> {
    match code {
        1 => Ok(IncidentKind::UnexpectedShutdown), 2 => Ok(IncidentKind::UnexpectedError),
        3 if ver >= 4 => Ok(IncidentKind::CaptureInputObservation), _ => Err(invalid("unknown versioned incident kind")),
    }
}
fn validate_row(row: &RecordingIncident) -> io::Result<()> {
    if row.occurred_at <= 0 || row.observation_id < 0 ||
        (row.kind == IncidentKind::CaptureInputObservation &&
            (row.observation_id <= 0 || row.pid <= 0 || row.process_started_at <= 0)) {
        return Err(invalid("invalid incident identity or timestamp"));
    }
    Ok(())
}

pub(super) fn decode_history(bytes: &[u8]) -> io::Result<Vec<RecordingIncident>> {
    let mut input = Input(bytes);
    let ver = input.version(HISTORY_MAGIC, 1..=4)?;
    let n = input.short()? as usize;
    if n > if ver <= 2 { MAX_VISIBLE_INCIDENTS } else { MAX_HISTORY_RECORDS } {
        return Err(invalid("incident history exceeds its record limit"));
    }
    let mut rows = Vec::with_capacity(n);
    for _ in 0..n {
        let kind = kind(input.byte()?, ver)?;
        let occurred_at = input.long()?;
        let row = if ver == 1 { RecordingIncident::new(kind, occurred_at) } else {
            RecordingIncident {
                kind, occurred_at, resumed_at: input.long()?, acknowledged_at: input.long()?,
                exit_reason: input.int()?, exit_status: input.int()?, pid: input.int()?, importance: input.int()?,
                pss_kb: input.long()?, rss_kb: input.long()?, process_started_at: input.long()?,
                capture_armed_at: input.long()?, description: input.modified_utf()?,
                observation_id: if ver >= 4 { input.long()? } else { 0 },
            }
        };
        validate_row(&row)?;
        rows.push(row);
    }
    input.exact()?;
    validate_history(&rows)?;
    Ok(rows)
}
fn validate_history(rows: &[RecordingIncident]) -> io::Result<()> {
    if rows.len() > MAX_HISTORY_RECORDS || rows.iter().filter(|row| !row.deleted()).count() > MAX_VISIBLE_INCIDENTS {
        return Err(invalid("incident history exceeds its bounded capacity"));
    }
    Ok(())
}
pub(super) fn encode_history(rows: &[RecordingIncident]) -> io::Result<Vec<u8>> {
    validate_history(rows)?;
    let mut out = header(HISTORY_MAGIC, 4, 7 + rows.len() * 100);
    count(&mut out, rows.len());
    for i in rows {
        validate_row(i)?;
        out.push(i.kind as u8);
        for n in [i.occurred_at, i.resumed_at, i.acknowledged_at] { long(&mut out, n); }
        for n in [i.exit_reason, i.exit_status, i.pid, i.importance] { int(&mut out, n); }
        for n in [i.pss_kb, i.rss_kb, i.process_started_at, i.capture_armed_at] { long(&mut out, n); }
        let units = i.description.as_ref().map_or(&[][..], |d| d.0.as_slice());
        let units = &units[..units.len().min(MAX_DESCRIPTION_UNITS)];
        let length = units.iter().map(|&n| if (1..=0x7f).contains(&n) { 1 } else if n <= 0x7ff { 2 } else { 3 }).sum();
        count(&mut out, length);
        for &n in units {
            match n {
                1..=0x7f => out.push(n as u8),
                0..=0x7ff => out.extend([0xc0 | (n >> 6) as u8, 0x80 | (n & 0x3f) as u8]),
                _ => out.extend([0xe0 | (n >> 12) as u8, 0x80 | ((n >> 6) & 0x3f) as u8, 0x80 | (n & 0x3f) as u8]),
            }
        }
        long(&mut out, i.observation_id);
    }
    Ok(out)
}

pub(super) fn decode_process(bytes: &[u8]) -> io::Result<ProcessState> {
    decode_process_stream(&mut &*bytes, bytes.len() as u64).map(|wire| wire.process)
}
pub(super) struct ProcessWire { pub process: ProcessState, pub digest: [u8; 32] }
pub(super) fn decode_process_stream(reader: &mut impl io::Read, length: u64) -> io::Result<ProcessWire> {
    fn read<const N: usize>(reader: &mut impl io::Read, hash: &mut crate::audio::Sha256) -> io::Result<[u8; N]> {
        let mut bytes = [0; N];
        reader.read_exact(&mut bytes)?;
        hash.update(&bytes);
        Ok(bytes)
    }
    let mut hash = crate::audio::Sha256::new();
    let header = read::<17>(reader, &mut hash)?;
    let mut input = Input(&header);
    let ver = input.version(PROCESS_MAGIC, 1..=2)?;
    let current = input.app_marker()?;
    input.exact()?;
    let count = if ver == 1 { 0 } else {
        usize::try_from(i32::from_be_bytes(read::<4>(reader, &mut hash)?)).map_err(|_| invalid("negative app exit count"))?
    };
    let expected = (count as u64).checked_mul(20).and_then(|n| n.checked_add(if ver == 1 { 17 } else { 21 }))
        .ok_or_else(|| invalid("app exit count overflow"))?;
    if length != expected {
        return Err(invalid("incorrect app exit record length"));
    }
    let mut pending: Vec<PendingAppExit> = Vec::with_capacity(count.min(MAX_PENDING_APP_PROCESSES));
    for _ in 0..count {
        let bytes = read::<20>(reader, &mut hash)?;
        let mut input = Input(&bytes);
        let owner = PendingAppExit { marker: input.app_marker()?, ended_by: input.long()? };
        input.exact()?;
        if owner.ended_by <= 0 { return Err(invalid("invalid app exit boundary")); }
        if pending.len() < MAX_PENDING_APP_PROCESSES {
            pending.push(owner);
        } else if let Some((index, old)) = pending.iter().enumerate().min_by_key(|(_, p)| p.age()) {
            if owner.age() > old.age() { pending[index] = owner; }
        }
    }
    let mut trailing = [0];
    loop {
        match reader.read(&mut trailing) {
            Ok(0) => break,
            Ok(_) => return Err(invalid("trailing bytes in app process payload")),
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        }
    }
    if count > MAX_PENDING_APP_PROCESSES { pending.sort_by_key(|p| p.age()); }
    Ok(ProcessWire { process: ProcessState { current, pending, oversized: count > MAX_PENDING_APP_PROCESSES },
        digest: hash.finish() })
}
pub(super) fn encode_process(s: &ProcessState) -> io::Result<Vec<u8>> {
    if s.pending.len() > MAX_PENDING_APP_PROCESSES { return Err(invalid("too many pending app exits")); }
    let mut out = header(PROCESS_MAGIC, 2, 21 + s.pending.len() * 20);
    int(&mut out, s.current.pid);
    long(&mut out, s.current.started_wall);
    int(&mut out, s.pending.len() as i32);
    for p in &s.pending {
        int(&mut out, p.marker.pid);
        long(&mut out, p.marker.started_wall);
        long(&mut out, p.ended_by);
    }
    Ok(out)
}
