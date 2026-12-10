use super::{invalid_input, PcmFormat};
use std::{collections::VecDeque, io, sync::Arc};

pub const MAX_CONSECUTIVE_EMPTY_READS: u16 = 250;
const MAX_FENCES: usize = 68;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CapturePcmBudget {
    format: PcmFormat,
    max_read_bytes: usize,
    ring_bytes: usize,
    packet_count: usize,
}

impl CapturePcmBudget {
    pub fn for_format(format: PcmFormat) -> io::Result<Self> {
        format.validate()?;
        if !(7350..=96000).contains(&format.sample_rate) {
            return Err(invalid_input("Unsupported capture sample rate"));
        }
        let width = format.frame_bytes();
        let rate = format.sample_rate as usize;
        // At most 96 kHz × 8 bytes/frame; the ring and two scratch buffers
        // together never exceed 4,608,000 PCM bytes.
        let max_frames = rate.min(768 * 1024 / width);
        let shortest = (rate * 8 / 1000).max(1);
        let ring_frames = rate * 2 + max_frames * 2;
        Ok(Self {
            format, max_read_bytes: max_frames * width, ring_bytes: ring_frames * width,
            packet_count: ring_frames.div_ceil(shortest) + 2,
        })
    }

    pub fn format(self) -> PcmFormat { self.format }
    pub fn max_read_bytes(self) -> usize { self.max_read_bytes }
    pub fn ring_bytes(self) -> usize { self.ring_bytes }
    pub fn packet_count(self) -> usize { self.packet_count }
    pub fn total_pcm_bytes(self) -> usize { self.ring_bytes + self.max_read_bytes * 2 }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Terminal { Exhausted, Stop, Teardown, WriterFailure, InputFailure }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CaptureReadIdentity {
    pub input_epoch: u64,
    pub continuity_generation: u64,
    pub command_generation: u64,
    pub destination_code: u8,
    pub format: PcmFormat,
    pub started_at_nanos: u64,
    pub visualization_epoch: Option<u64>,
}

#[derive(Clone, Debug)]
pub struct Lease {
    owner: Arc<()>,
    start: u64,
    sequence: u64,
    identity: CaptureReadIdentity,
    requested_bytes: usize,
}

impl Lease {
    pub fn sequence(&self) -> u64 { self.sequence }
    pub fn identity(&self) -> CaptureReadIdentity { self.identity }
    pub fn requested_bytes(&self) -> usize { self.requested_bytes }
}

#[derive(Clone, Debug)]
pub struct Packet {
    lease: Lease,
    byte_count: usize,
    ended_at_nanos: u64,
    capture_started_at_nanos: Option<u64>,
    ended_at_millis: u64,
}

impl Packet {
    pub fn lease(&self) -> &Lease { &self.lease }
    pub fn byte_count(&self) -> usize { self.byte_count }
    pub fn ended_at_nanos(&self) -> u64 { self.ended_at_nanos }
    pub fn capture_started_at_nanos(&self) -> Option<u64> { self.capture_started_at_nanos }
    pub fn ended_at_millis(&self) -> u64 { self.ended_at_millis }
}

#[derive(Debug)]
pub struct Fence { owner: Arc<()>, id: u64 }

#[derive(Clone, Copy)]
struct FenceState { id: u64, after: u64, pause: bool, wait: bool }

struct WriterLease { packet: Packet, transferred: bool }

#[derive(Clone, Copy, Debug)]
pub struct Status {
    pub terminal: Option<Terminal>,
    pub occupied_bytes: usize,
    pub high_water_bytes: usize,
    pub occupied_packets: usize,
    pub high_water_packets: usize,
    pub reading: bool,
    pub fence: bool,
}

/// Use under the capture coordinator's mutex. Never hold that mutex over a
/// blocking device read or writer callback; leases authenticate their returns.
pub struct CapturePcmRing {
    owner: Arc<()>,
    budget: CapturePcmBudget,
    bytes: Vec<u8>,
    events: VecDeque<Packet>,
    tail: u64,
    sequence: u64,
    reading: Option<Lease>,
    writing: Option<WriterLease>,
    fences: Vec<FenceState>,
    fence_id: u64,
    deferred_pause: Option<u64>,
    paused_fences: usize,
    terminal: Option<Terminal>,
    exhaustion: Option<String>,
    forced_release: bool,
    empty_reads: u16,
    high_water_bytes: usize,
    high_water_packets: usize,
}

impl CapturePcmRing {
    pub fn new(budget: CapturePcmBudget) -> Self {
        Self {
            owner: Arc::new(()), budget, bytes: vec![0; budget.ring_bytes],
            events: VecDeque::with_capacity(budget.packet_count), tail: 0, sequence: 0,
            reading: None, writing: None, fences: Vec::with_capacity(MAX_FENCES),
            fence_id: 0, deferred_pause: None, paused_fences: 0,
            terminal: None, exhaustion: None, forced_release: false, empty_reads: 0,
            high_water_bytes: 0, high_water_packets: 0,
        }
    }

    pub fn budget(&self) -> CapturePcmBudget { self.budget }

    fn ring_writer(&self) -> Option<&Packet> {
        self.writing.as_ref().filter(|w| !w.transferred).map(|w| &w.packet)
    }

    fn physical_bytes(&self) -> usize {
        // A writer failure drops the queue, leaving a gap between the claimed
        // writer packet and the read reservation. Count only their live bytes.
        let oldest = self.events.front().map(|p| &p.lease).or(self.reading.as_ref());
        oldest.map_or(0, |lease| (self.tail - lease.start) as usize)
            + self.ring_writer().map_or(0, |p| p.byte_count)
    }

    fn update_high_water(&mut self) {
        let status = self.status();
        self.high_water_bytes = self.high_water_bytes.max(status.occupied_bytes);
        self.high_water_packets = self.high_water_packets.max(status.occupied_packets);
    }

    pub fn reserve(&mut self, identity: CaptureReadIdentity, requested: usize) -> io::Result<Option<Lease>> {
        if self.terminal.is_some() || self.paused_fences != 0 { return Ok(None); }
        if self.reading.is_some() || identity.format != self.budget.format
            || requested == 0 || requested > self.budget.max_read_bytes
            || requested % self.budget.format.frame_bytes() != 0 {
            return Err(invalid_input("Invalid capture PCM reservation"));
        }
        let occupied = self.physical_bytes();
        let packets = self.events.len() + self.ring_writer().is_some() as usize;
        // Every live span is frame-aligned, so a clipped read still holds whole frames.
        let read_bytes = requested.min(self.bytes.len() - occupied);
        if packets == self.budget.packet_count || read_bytes == 0 {
            self.exhaustion = Some(format!("Capture PCM backlog exhausted: {occupied}/{} ring bytes, {packets}/{} packet slots, {requested} bytes requested",
                self.bytes.len(), self.budget.packet_count));
            self.terminal = Some(Terminal::Exhausted);
            return Ok(None);
        }
        let start = if packets == 0 { 0 } else { self.tail };
        let sequence = self.sequence.checked_add(1).ok_or_else(|| invalid_input("Capture sequence exhausted"))?;
        let tail = start.checked_add(read_bytes as u64).ok_or_else(|| invalid_input("Capture PCM offset exhausted"))?;
        let lease = Lease {
            owner: self.owner.clone(), start, sequence, identity, requested_bytes: read_bytes,
        };
        self.tail = tail;
        self.sequence = sequence;
        self.reading = Some(lease.clone());
        self.update_high_water();
        Ok(Some(lease))
    }

    fn check_lease(&self, lease: &Lease) -> io::Result<()> {
        if !Arc::ptr_eq(&lease.owner, &self.owner)
            || self.reading.as_ref().map(|r| r.sequence) != Some(lease.sequence) {
            return Err(invalid_input("Read lease is not current"));
        }
        Ok(())
    }

    pub fn complete(&mut self, lease: &Lease, source: &[u8], ended_at_nanos: u64,
        capture_started_at_nanos: Option<u64>, ended_at_millis: u64,
    ) -> io::Result<bool> {
        self.check_lease(lease)?;
        let count = source.len();
        if count > lease.requested_bytes || count % self.budget.format.frame_bytes() != 0 {
            return Err(invalid_input("Invalid capture PCM completion length"));
        }
        if count > 0 { self.empty_reads = 0; }
        else if self.terminal.is_none() {
            self.empty_reads += 1;
            if self.empty_reads == MAX_CONSECUTIVE_EMPTY_READS {
                self.terminal = Some(Terminal::InputFailure);
                // Native failure publication owns acknowledging this final lease.
                return Err(io::Error::other(format!("AudioRecord returned zero bytes on {} consecutive blocking reads", self.empty_reads)));
            }
        }
        // Exhaustion can only be latched with no read lease, and it blocks new leases.
        let keep = count > 0 && !matches!(self.terminal, Some(Terminal::Stop | Terminal::WriterFailure | Terminal::InputFailure));
        self.tail = lease.start + if keep { count as u64 } else { 0 };
        self.reading = None;
        if keep {
            let pos = (lease.start % self.bytes.len() as u64) as usize;
            let first = count.min(self.bytes.len() - pos);
            self.bytes[pos..pos+first].copy_from_slice(&source[..first]);
            self.bytes[..count-first].copy_from_slice(&source[first..]);
            self.events.push_back(Packet { lease: lease.clone(), byte_count: count, ended_at_nanos, capture_started_at_nanos, ended_at_millis });
        }
        Ok(keep)
    }

    /// Acknowledge native read return after errors without admitting another byte.
    pub fn abandon(&mut self, lease: &Lease) -> io::Result<()> {
        self.check_lease(lease)?;
        self.tail = lease.start;
        self.reading = None;
        Ok(())
    }

    fn state(&self, token: &Fence) -> io::Result<&FenceState> {
        if Arc::ptr_eq(&self.owner, &token.owner) {
            if let Some(state) = self.fences.iter().find(|state| state.id == token.id) { return Ok(state); }
        }
        Err(invalid_input("Fence does not own a current capture boundary"))
    }

    fn activate_deferred(&mut self) {
        if let Some(id) = self.deferred_pause.take() {
            let state = self.fences.iter_mut().find(|state| state.id == id).unwrap();
            state.after = self.sequence;
            state.pause = true;
            self.paused_fences += 1;
        }
    }

    pub fn reserve_fence(&mut self, pause: bool, wait: bool, defer: bool) -> io::Result<Fence> {
        if self.fences.len() == MAX_FENCES || (!wait && !pause) || (defer && !(wait && pause)) {
            return Err(invalid_input("Invalid or saturated capture fence"));
        }
        let id = self.fence_id.checked_add(1).ok_or_else(|| invalid_input("Capture fence sequence exhausted"))?;
        // Freeze an earlier deferred cutover before sampling the next cut.
        self.activate_deferred();
        self.fence_id = id;
        self.fences.push(FenceState { id, after: self.sequence, pause: pause && !defer, wait });
        if defer { self.deferred_pause = Some(id); }
        else if pause { self.paused_fences += 1; }
        Ok(Fence { owner: self.owner.clone(), id })
    }

    pub fn reserve_optional_fence(&mut self) -> io::Result<Option<Fence>> {
        if self.deferred_pause.is_some() { return Ok(None); }
        self.reserve_fence(false, true, false).map(Some)
    }

    /// `only_if_reading` makes the exact Stop boundary (no native wait) conditional
    /// on a read being in flight at admission. Both paths still drain queued PCM.
    pub fn reserve_stop_fence(&mut self, only_if_reading: bool) -> io::Result<Fence> {
        self.reserve_fence(true, only_if_reading && self.reading.is_none(), false)
    }

    pub fn prefix_drained(&self, token: &Fence) -> io::Result<bool> {
        let state = self.state(token)?;
        if state.wait && self.forced_release { return Ok(false); }
        // Scratch transfer releases capacity, not the sequence's prefix ownership.
        let oldest = self.writing.as_ref().map(|w| &w.packet).or(self.events.front()).map(|p| &p.lease)
            .or_else(|| self.reading.as_ref().filter(|_| state.wait));
        Ok(oldest.is_none_or(|lease| lease.sequence > state.after))
    }

    pub fn through_sequence(&self, token: &Fence) -> io::Result<u64> { Ok(self.state(token)?.after) }

    pub fn prepare_fence(&mut self, token: &Fence) -> io::Result<bool> {
        if !self.prefix_drained(token)? { return Ok(false); }
        if self.deferred_pause == Some(token.id) { self.activate_deferred(); }
        self.prefix_drained(token)
    }

    pub fn stop_can_unblock(&self, stop: &Fence, blocked: &Fence) -> io::Result<bool> {
        let stop_state = self.state(stop)?;
        let blocked = self.state(blocked)?;
        Ok(!stop_state.wait && blocked.wait && self.reading.as_ref().is_some_and(|r| r.sequence <= blocked.after)
            && self.prefix_drained(stop)?)
    }

    pub fn fence_may_execute(&self, token: &Fence) -> io::Result<bool> {
        Ok(self.prefix_drained(token)? && self.deferred_pause != Some(token.id) && self.terminal.is_none())
    }

    pub fn release_fence_pause(&mut self, token: &Fence) -> io::Result<()> {
        if !self.prefix_drained(token)? || self.deferred_pause == Some(token.id) {
            return Err(invalid_input("Capture fence pause still owns a pending prefix"));
        }
        let state = self.fences.iter_mut().find(|f| f.id == token.id).unwrap();
        if state.pause { state.pause = false; self.paused_fences -= 1; }
        Ok(())
    }

    pub fn complete_fence(&mut self, token: Fence) -> io::Result<()> {
        let id = self.state(&token)?.id;
        if self.deferred_pause == Some(id) { self.deferred_pause = None; }
        let i = self.fences.iter().position(|f| f.id == id).unwrap();
        if self.fences.remove(i).pause { self.paused_fences -= 1; }
        Ok(())
    }

    /// Revoke unreturned PCM at the same boundary that claims native cleanup.
    pub fn begin_forced_stop_release(&mut self) -> bool {
        if self.reading.is_none() || self.forced_release { return false; }
        self.forced_release = true;
        self.stop(false);
        true
    }

    pub fn finish_forced_stop_release(&mut self) -> io::Result<()> {
        if !self.forced_release { return Err(invalid_input("No pending forced recorder release")); }
        self.forced_release = false;
        Ok(())
    }

    pub fn poll(&mut self, through: u64) -> io::Result<Option<Packet>> {
        if self.writing.is_some() { return Err(invalid_input("Another capture packet owns the writer")); }
        if self.events.front().is_none_or(|p| p.lease.sequence > through) { return Ok(None); }
        let packet = self.events.pop_front();
        self.writing = packet.clone().map(|packet| WriterLease { packet, transferred: false });
        Ok(packet)
    }

    fn check_packet<'a>(writing: &'a mut Option<WriterLease>, packet: &Packet) -> io::Result<&'a mut WriterLease> {
        writing.as_mut().filter(|w| Arc::ptr_eq(&w.packet.lease.owner, &packet.lease.owner)
            && w.packet.lease.sequence == packet.lease.sequence)
            .ok_or_else(|| invalid_input("Capture packet does not own the writer"))
    }

    pub fn transfer_to_writer(&mut self, packet: &Packet, target: &mut [u8]) -> io::Result<()> {
        let writer = Self::check_packet(&mut self.writing, packet)?;
        let count = writer.packet.byte_count;
        if self.terminal == Some(Terminal::WriterFailure) {
            return Err(io::Error::other("Capture writer failed before PCM transfer"));
        }
        if writer.transferred || target.len() < count {
            return Err(invalid_input("Invalid writer scratch transfer"));
        }
        let pos = (writer.packet.lease.start % self.bytes.len() as u64) as usize;
        let first = count.min(self.bytes.len() - pos);
        target[..first].copy_from_slice(&self.bytes[pos..pos+first]);
        target[first..count].copy_from_slice(&self.bytes[..count-first]);
        writer.transferred = true;
        Ok(())
    }

    pub fn complete_packet(&mut self, packet: Packet) -> io::Result<()> {
        Self::check_packet(&mut self.writing, &packet)?;
        self.writing = None;
        Ok(())
    }

    pub fn stop(&mut self, preserve_in_flight: bool) {
        if self.terminal.is_none() || (self.terminal == Some(Terminal::Teardown) && !preserve_in_flight) {
            self.terminal = Some(if preserve_in_flight { Terminal::Teardown } else { Terminal::Stop });
        }
    }

    pub fn input_failed(&mut self) {
        if self.terminal != Some(Terminal::WriterFailure) { self.terminal = Some(Terminal::InputFailure); }
    }

    pub fn writer_failed(&mut self) {
        self.terminal = Some(Terminal::WriterFailure);
        self.events.clear();
    }

    pub fn exhaustion_failure(&self) -> Option<&str> {
        (self.terminal == Some(Terminal::Exhausted)).then_some(self.exhaustion.as_deref()).flatten()
    }

    pub fn can_schedule_read(&self) -> bool {
        self.terminal.is_none() && self.paused_fences == 0 && self.reading.is_none()
    }

    pub fn should_reschedule_read(&self) -> io::Result<bool> {
        if self.terminal.is_some() { return Ok(false); }
        if self.reading.is_some() { return Err(invalid_input("Reader did not acknowledge its lease")); }
        Ok(self.paused_fences == 0)
    }

    pub fn has_queued_packets(&self) -> bool { !self.events.is_empty() }

    pub fn is_drained(&self) -> bool {
        self.reading.is_none() && self.writing.is_none() && self.events.is_empty() && !self.forced_release
    }

    pub fn status(&self) -> Status {
        Status {
            terminal: self.terminal,
            occupied_bytes: self.physical_bytes()
                + self.writing.as_ref().filter(|w| w.transferred).map_or(0, |w| w.packet.byte_count),
            high_water_bytes: self.high_water_bytes,
            occupied_packets: self.events.len() + self.writing.is_some() as usize + self.reading.is_some() as usize,
            high_water_packets: self.high_water_packets,
            reading: self.reading.is_some(),
            fence: !self.fences.is_empty(),
        }
    }
}
