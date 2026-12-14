//! One state owner per AudioRecord epoch. No callbacks, clocks, heap work or PCM pointers.
//! A sequence identifies an immutable admission record in the caller's buffer pool.

// The C ABI accepts arbitrary integers. Reject unknown opcodes without casting to enum.
const STATUS: i32 = 0;
pub const RESERVE: i32 = 1;
pub const ACK: i32 = 2;
pub const POLL: i32 = 3;
pub const TRANSFER: i32 = 4;
const DONE: i32 = 5;
const FENCE: i32 = 6;
const OPTIONAL: i32 = 7;
const STOP_FENCE: i32 = 8;
const PREFIX: i32 = 9;
const PREPARE: i32 = 10;
const MAY_EXECUTE: i32 = 11;
const RELEASE_PAUSE: i32 = 12;
const FINISH: i32 = 13;
const UNBLOCKS: i32 = 14;
const AFTER: i32 = 15;
const BEGIN_RELEASE: i32 = 16;
const END_RELEASE: i32 = 17;
const STOP: i32 = 18;
const INPUT_FAILED: i32 = 19;
const WRITER_FAILED: i32 = 20;
// Production writer claims its scratch and packet in one transition.
pub const TAKE: i32 = 21;
const KICK_READ: i32 = 22;
const RETRY_READ: i32 = 24;
const REVOKE: i32 = 25;
const RETIRE: i32 = 26;
const CLAIM_FAILURE: i32 = 27;
const READ_POSTED: i32 = 28;
const PROCESSED_FRAMES: i32 = 29;
const SETTLE_FENCE: i32 = 30;
pub const TAKE_FENCED: i32 = 31;
const SETTLE_PACKET: i32 = 32;
const COMMAND_FENCE: i32 = 33;
const EMPTY_RETRY_MS: i64 = 20;

const MAX_PACKETS: usize = 514;
const MAX_FENCES: usize = 68;
const NO_PROGRESS: u16 = 250;
// A successful packet can have at most 249 zero reads before it. All other
// dropped reads are terminal. Byte starts are contiguous while a FIFO exists.
// Store only the length and the gap to the preceding accepted sequence.
const LENGTH_BITS: u32 = 20;
const LENGTH_MASK: u32 = (1 << LENGTH_BITS) - 1;
pub const MAX_READ: i32 = 786_432;
const _: () = assert!(MAX_READ as u32 <= LENGTH_MASK && (NO_PROGRESS as u32) <= u32::MAX >> LENGTH_BITS);
pub const INVALID: i64 = -1;
pub const INPUT_STALLED: i64 = -2;

#[derive(Clone, Copy, Default)]
struct Packet {
    sequence: i64,
    start: i64,
    bytes: i32,
}

#[derive(Clone, Copy, Default)]
struct Fence {
    id: i64,
    after: i64,
    wait_for_read: bool,
    paused: bool,
}

#[derive(Clone, Copy, Eq, PartialEq)]
#[repr(i64)]
enum Terminal {
    Open,
    Exhausted,
    Stop,
    Teardown,
    WriterFailure,
    InputFailure,
}

pub struct Ring {
    pub epoch: i64,
    frame: i32,
    pub(crate) max_read: i32,
    capacity: i32,
    slots: usize,
    queue: [u32; MAX_PACKETS],
    first_start: i64,
    first_sequence: i64,
    head: usize,
    queued: usize,
    sequence: i64,
    tail: i64,
    reading: Option<Packet>,
    writing: Option<Packet>,
    transferred: bool,
    scratch_sequence: i64,
    processed_frames: i64,
    started: bool,
    read_posted: bool,
    externally_released: bool,
    retired: bool,
    failure_delivered: bool,
    empty: u16,
    high_bytes: i64,
    high_packets: usize,
    fences: [Fence; MAX_FENCES],
    controls: usize,
    fence_id: i64,
    paused: usize,
    deferred: Option<usize>,
    releasing: bool,
    terminal: Terminal,
}

pub fn budget_bytes(frame: i32, max_read: i32, capacity: i32, slots: i32) -> Option<i64> {
    let bytes = i64::from(capacity) + 2 * i64::from(max_read);
    ((1..=8).contains(&frame)
        && (1..=MAX_READ).contains(&max_read)
        && max_read % frame == 0
        && capacity >= 2 * max_read
        && capacity % frame == 0
        && bytes <= 4_608_000
        && (2..=MAX_PACKETS as i32).contains(&slots))
        .then_some(bytes)
}

impl Ring {
    pub fn new(epoch: i64, frame: i32, max_read: i32, capacity: i32, slots: i32) -> Option<Self> {
        if epoch <= 0 {
            return None;
        }
        budget_bytes(frame, max_read, capacity, slots)?;
        Some(Self {
            epoch,
            frame,
            max_read,
            capacity,
            slots: slots as usize,
            queue: [0; MAX_PACKETS],
            first_start: 0,
            first_sequence: 0,
            head: 0,
            queued: 0,
            sequence: 0,
            tail: 0,
            reading: None,
            writing: None,
            transferred: false,
            scratch_sequence: 0,
            processed_frames: 0,
            started: false,
            read_posted: false,
            externally_released: false,
            retired: false,
            failure_delivered: false,
            empty: 0,
            high_bytes: 0,
            high_packets: 0,
            fences: [Fence::default(); MAX_FENCES],
            controls: 0,
            fence_id: 0,
            paused: 0,
            deferred: None,
            releasing: false,
            terminal: Terminal::Open,
        })
    }

    fn front(&self) -> Option<Packet> {
        (self.queued != 0).then(|| Packet {
            sequence: self.first_sequence,
            start: self.first_start,
            bytes: (self.queue[self.head] & LENGTH_MASK) as i32,
        })
    }

    // A transferred packet still owns a sequence, but no longer occupies FIFO bytes.
    fn used(&self) -> i64 {
        if let Some(packet) = self.writing.as_ref().filter(|_| !self.transferred) {
            return self.tail - packet.start;
        }
        if self.queued != 0 {
            return self.tail - self.first_start;
        }
        self.reading.as_ref().map_or(0, |p| i64::from(p.bytes))
    }

    fn scratch_bytes(&self) -> i64 {
        self.writing.as_ref().filter(|_| self.transferred).map_or(0, |p| i64::from(p.bytes))
    }

    fn tail_slot(&self) -> usize {
        let raw = self.head + self.queued;
        if raw >= self.slots { raw - self.slots } else { raw }
    }

    fn offset(&self, start: i64) -> i64 {
        let capacity = i64::from(self.capacity);
        if start < capacity { start } else { start % capacity }
    }

    fn packets(&self) -> usize {
        self.queued + self.reading.is_some() as usize + self.writing.is_some() as usize
    }

    // Called only after a positive ACK owns the next read token. One
    // queued packet and no writer own at most max_read bytes and one slot.
    // The admitted budget reserves at least two max_read regions and slots.
    #[allow(dead_code)]
    pub fn inline_read_headroom(&self) -> bool {
        self.queued == 1 && self.writing.is_none()
    }

    fn drained(&self) -> bool {
        self.packets() == 0 && !self.releasing
    }

    #[allow(dead_code)] // The Android and standalone entry points use different helpers.
    pub fn can_close(&self) -> bool {
        self.drained() && self.controls == 0
    }

    fn reserve(&mut self, request: i64, frame: i64, output: &mut [i64; 13]) -> i64 {
        // Consume the Handler token at admission, not before the lifecycle
        // and ingress locks. An intervening kick cannot preempt an empty retry.
        // Standalone FIFO clients do not opt into scheduling until KICK_READ.
        if self.started && !core::mem::take(&mut self.read_posted) {
            return 0;
        }
        if self.retired || self.terminal != Terminal::Open || self.paused != 0 {
            return 0;
        }
        if self.reading.is_some()
            || frame != self.frame as i64
            || !(1..=self.max_read as i64).contains(&request)
            || request % frame != 0
        {
            return INVALID;
        }
        let packets = self.queued + (self.writing.is_some() && !self.transferred) as usize;
        let used = self.used();
        let bytes = request.min(self.capacity as i64 - used);
        if packets == self.slots || bytes == 0 {
            self.terminal = Terminal::Exhausted;
            return 0;
        }
        let start = if packets == 0 { 0 } else { self.tail };
        let Some(tail) = start.checked_add(bytes) else {
            return INVALID;
        };
        let Some(sequence) = self.sequence.checked_add(1) else {
            return INVALID;
        };
        self.tail = tail;
        self.sequence = sequence;
        self.reading = Some(Packet {
            sequence,
            start,
            bytes: bytes as i32,
        });
        self.high_bytes = self.high_bytes.max(used + bytes + self.scratch_bytes());
        self.high_packets = self.high_packets.max(self.packets());
        output[1] = bytes;
        output[2] = start;
        sequence
    }

    fn complete(&mut self, sequence: i64, count: i64, output: &mut [i64; 13]) -> i64 {
        let Some(p) = self.reading else {
            return INVALID;
        };
        if p.sequence != sequence
            || !(0..=p.bytes as i64).contains(&count)
            || count % self.frame as i64 != 0
        {
            return INVALID;
        }
        let gap = u32::from(self.empty) + 1;
        if count > 0 {
            self.empty = 0;
        } else if self.terminal == Terminal::Open {
            self.empty += 1;
            if self.empty == NO_PROGRESS {
                // Publish the error first. The caller must still acknowledge this lease with zero.
                self.terminal = Terminal::InputFailure;
                return INPUT_STALLED;
            }
        }
        self.reading = None;
        self.tail = p.start;
        if count == 0
            || matches!(
                self.terminal,
                Terminal::Stop | Terminal::WriterFailure | Terminal::InputFailure
            )
        {
            return 0;
        }
        // At most one lease can already occupy scratch. Sequences are unique
        // for the epoch, so a retired marker can never match a later packet.
        if self.queued == 0 && self.writing.is_none() {
            self.scratch_sequence = p.sequence;
            output[1] = 1;
        }
        output[2] = self.offset(p.start);
        self.tail += count;
        if self.queued == 0 {
            self.first_sequence = p.sequence;
            self.first_start = p.start;
        }
        self.queue[self.tail_slot()] = (gap << LENGTH_BITS) | count as u32;
        self.queued += 1;
        1
    }

    fn poll(&mut self, through: i64, output: &mut [i64; 13]) -> i64 {
        if self.writing.is_some() {
            return INVALID;
        }
        let Some(p) = self.front().filter(|p| p.sequence <= through) else {
            return 0;
        };
        self.head += 1;
        if self.head == self.slots { self.head = 0; }
        self.queued -= 1;
        if self.queued != 0 {
            self.first_sequence += i64::from(self.queue[self.head] >> LENGTH_BITS);
            self.first_start += i64::from(p.bytes);
        }
        self.writing = Some(p);
        output[1] = p.bytes as i64;
        output[2] = p.start;
        p.sequence
    }

    fn freeze(&mut self) {
        if let Some(index) = self.deferred.take() {
            let f = &mut self.fences[index];
            f.after = self.sequence;
            f.paused = true;
            self.paused += 1;
        }
    }

    fn fence(&mut self, flags: i64, output: &mut [i64; 13]) -> i64 {
        // Bits: 1 pause, 2 wait for native return, 4 defer pause until first drain.
        if !matches!(flags, 1 | 2 | 3 | 7) {
            return INVALID;
        }
        let Some(index) = self.fences.iter().position(|f| f.id == 0) else {
            return INVALID;
        };
        let Some(id) = self.fence_id.checked_add(1) else {
            return INVALID;
        };
        self.freeze();
        self.fence_id = id;
        self.controls += 1;
        let paused = flags & 1 != 0 && flags & 4 == 0;
        if flags & 4 != 0 {
            self.deferred = Some(index);
        }
        self.paused += paused as usize;
        self.fences[index] = Fence {
            id,
            after: self.sequence,
            paused,
            wait_for_read: flags & 2 != 0,
        };
        output[1] = self.sequence;
        id
    }

    fn find(&self, id: i64) -> Option<usize> {
        self.fences.iter().position(|f| id > 0 && f.id == id)
    }

    fn prefix(&self, f: Fence) -> bool {
        if f.wait_for_read && self.releasing {
            return false;
        }
        let oldest = self
            .writing
            .or_else(|| self.front())
            .or(self.reading.filter(|_| f.wait_for_read));
        oldest.is_none_or(|p| p.sequence > f.after)
    }

    fn control(&mut self, op: i32, id: i64, other: i64, output: &mut [i64; 13]) -> i64 {
        let Some(index) = self.find(id) else {
            return INVALID;
        };
        let f = self.fences[index];
        match op {
            PREFIX => self.prefix(f) as i64,
            PREPARE => {
                if !self.prefix(f) {
                    return 0;
                }
                if self.deferred == Some(index) {
                    self.freeze();
                }
                self.prefix(self.fences[index]) as i64
            }
            MAY_EXECUTE => {
                if self.prefix(f) {
                    (self.terminal == Terminal::Open) as i64
                } else {
                    INVALID
                }
            }
            RELEASE_PAUSE => {
                if self.deferred == Some(index) || !self.prefix(f) {
                    return INVALID;
                }
                self.paused -= f.paused as usize;
                self.fences[index].paused = false;
                1
            }
            FINISH | SETTLE_FENCE => {
                if op == SETTLE_FENCE {
                    if other != 0 && !self.prefix(f) {
                        return 0;
                    }
                    output[1] = f.after;
                }
                if self.deferred == Some(index) {
                    self.deferred = None;
                }
                self.paused -= f.paused as usize;
                self.fences[index] = Fence::default();
                self.controls -= 1;
                if op == SETTLE_FENCE && self.terminal != Terminal::Open { 2 } else { 1 }
            }
            UNBLOCKS => {
                let Some(blocked) = self.find(other).map(|i| self.fences[i]) else {
                    return INVALID;
                };
                (!f.wait_for_read
                    && blocked.wait_for_read
                    && self.reading.is_some_and(|p| p.sequence <= blocked.after)
                    && self.prefix(f)) as i64
            }
            AFTER => f.after,
            _ => INVALID,
        }
    }

    fn schedulable(&self) -> bool {
        !self.retired && self.terminal == Terminal::Open && self.paused == 0 && self.reading.is_none()
    }

    // Claim exactly one Handler post. A new epoch waits for controls accepted
    // before installation. Only a native return can own a delayed empty retry.
    fn claim_read(&mut self, retry: bool, pending: bool) -> i64 {
        if !retry {
            if !self.started && pending {
                return 0;
            }
            self.started = true;
        } else if self.terminal == Terminal::Open && self.reading.is_some() {
            return INVALID;
        }
        if !self.schedulable() || self.read_posted {
            return 0;
        }
        self.read_posted = true;
        if retry && self.empty > 0 { 1 + EMPTY_RETRY_MS } else { 1 }
    }

    #[allow(dead_code)] // Android fast path only.
    pub fn ready_packet(&self) -> bool {
        self.queued != 0 && self.writing.is_none() && !self.retired
    }

    #[allow(dead_code)]
    pub fn claim_idle_retry(&mut self) -> i64 {
        if self.can_close() && self.empty > 0 { self.claim_read(true, false) - 1 } else { -1 }
    }

    #[allow(dead_code)]
    pub fn claim_after_audio(&mut self) -> bool {
        self.claim_read(true, false) == 1
    }

    fn apply(&mut self, op: i32, a: i64, b: i64, output: &mut [i64; 13]) -> i64 {
        match op {
            STATUS => 1,
            RESERVE => self.reserve(a, b, output),
            ACK => self.complete(a, b, output),
            POLL | TAKE | TAKE_FENCED => {
                // A later command can freeze a deferred cut. Resolve the live
                // boundary and transfer its head under one ring acquisition.
                let through = if op == TAKE_FENCED {
                    let Some(index) = self.find(a) else { return INVALID };
                    self.fences[index].after
                } else {
                    a
                };
                let result = self.poll(through, output);
                if op != POLL && result > 0 {
                    self.transferred = true;
                }
                result
            }
            TRANSFER | DONE | SETTLE_PACKET => {
                let Some(packet) = self.writing.as_ref().filter(|p| p.sequence == a) else {
                    return INVALID;
                };
                if op == TRANSFER {
                    if self.transferred {
                        return INVALID;
                    }
                    self.transferred = true;
                } else {
                    if (op == DONE && b != 0) || (op == SETTLE_PACKET && b & 1 != 0) {
                        self.processed_frames = self.processed_frames.wrapping_add(i64::from(packet.bytes / self.frame));
                    }
                    self.transferred = false;
                    self.writing = None;
                    // New arrivals post independently. Never kick the reader
                    // from here: the native return owns empty-read pacing.
                    if op == SETTLE_PACKET
                        && (self.queued > 0 || b & 2 != 0 || (b & 4 != 0 && !self.failure_delivered))
                    {
                        return 2;
                    }
                }
                1
            }
            COMMAND_FENCE => {
                let flags = match a {
                    2 | 3 | 7 => a,
                    8 if self.deferred.is_some() => return 0,
                    8 => 2,
                    10 if self.reading.is_none() => 3,
                    9 | 10 => 1,
                    _ => return INVALID,
                };
                output[2] = (flags & 2 != 0) as i64;
                self.fence(flags, output)
            }
            FENCE => self.fence(a, output),
            OPTIONAL => {
                if self.deferred.is_some() {
                    0
                } else {
                    self.fence(2, output)
                }
            }
            STOP_FENCE => self.fence(
                if a != 0 && self.reading.is_none() {
                    3
                } else {
                    1
                },
                output,
            ),
            PREFIX..=AFTER | SETTLE_FENCE => self.control(op, a, b, output),
            BEGIN_RELEASE => {
                if self.reading.is_none() || self.releasing {
                    return 0;
                }
                self.releasing = true;
                1
            }
            END_RELEASE => {
                if !self.releasing {
                    return INVALID;
                }
                self.releasing = false;
                1
            }
            KICK_READ => self.claim_read(false, a != 0),
            RETRY_READ => self.claim_read(true, false),
            RETIRE => {
                if !self.externally_released {
                    if a == 0 { return 0; }
                    if self.packets() != 0 { return INVALID; }
                }
                self.retired = true;
                self.read_posted = false;
                1
            }
            CLAIM_FAILURE => {
                if self.failure_delivered || !self.drained() {
                    return 0;
                }
                self.failure_delivered = true;
                1
            }
            READ_POSTED => self.read_posted as i64,
            PROCESSED_FRAMES => self.processed_frames,
            STOP | REVOKE => {
                self.read_posted = false;
                self.externally_released |= op == REVOKE;
                let preserve = op == STOP && a != 0;
                if self.terminal == Terminal::Open
                    || (self.terminal == Terminal::Teardown && !preserve)
                {
                    self.terminal = if !preserve {
                        Terminal::Stop
                    } else {
                        Terminal::Teardown
                    };
                }
                1
            }
            INPUT_FAILED => {
                self.read_posted = false;
                if self.terminal != Terminal::WriterFailure {
                    self.terminal = Terminal::InputFailure;
                }
                1
            }
            WRITER_FAILED => {
                self.read_posted = false;
                self.terminal = Terminal::WriterFailure;
                self.queued = 0;
                self.head = 0;
                1
            }
            _ => INVALID,
        }
    }

    // Every supported Android format has four full background reads of FIFO
    // space. Keep nonstandard stand-alone budgets as a single circular page.
    pub fn page_bytes(&self) -> i64 {
        i64::from(if self.capacity == 4 * self.max_read { self.max_read } else { self.capacity })
    }

    // -1: already in scratch, 0..3: exclusive whole page to exchange,
    // otherwise pack contiguous length (20 bits), local offset (24 bits)
    // and two 2-bit page indices. A packet crosses at most one boundary.
    fn transfer_plan(&self, sequence: i64, offset: i64, length: i64) -> i64 {
        if sequence == self.scratch_sequence {
            return -1;
        }
        let size = self.page_bytes();
        let page = i64::from(offset >= size)
            + i64::from(offset >= size * 2)
            + i64::from(offset >= size * 3);
        let local = offset - page * size;
        if local == 0 && length == size {
            return page;
        }
        let next = if size == i64::from(self.capacity) { 0 } else { (page + 1) & 3 };
        let first = length.min(size - local);
        (first << 28) | (local << 4) | (next << 2) | page
    }

    // The Android adapter only needs a VM reference slot and a transfer plan.
    #[allow(dead_code)] // The standalone C replay uses the full logical positions.
    pub fn vm_step(&mut self, op: i32, a: i64, b: i64, reply: &mut [i64; 13]) -> i64 {
        let slot = if op == ACK { self.tail_slot() } else { self.head };
        self.step_into(op, a, b, reply, op == STATUS);
        if op == RESERVE && reply[0] == 0 && self.terminal == Terminal::Exhausted {
            reply[1] = self.used();
            reply[2] = self.queued as i64 + i64::from(self.writing.is_some() && !self.transferred);
        }
        if reply[0] > 0 {
            let plan = match op {
                ACK => Some((a, reply[2], b)),
                TAKE | TAKE_FENCED | TRANSFER => self.writing.map(|p| {
                    (p.sequence, self.offset(p.start), i64::from(p.bytes))
                }),
                _ => None,
            };
            if let Some((sequence, offset, length)) = plan {
                reply[1] = self.transfer_plan(sequence, offset, length);
            }
        }
        slot as i64
    }

    pub fn step(&mut self, op: i32, a: i64, b: i64) -> [i64; 13] {
        let mut reply = [0; 13];
        self.step_into(op, a, b, &mut reply, true);
        reply
    }

    fn step_into(&mut self, op: i32, a: i64, b: i64, reply: &mut [i64; 13], snapshot: bool) {
        reply[1] = 0;
        reply[2] = 0;
        reply[0] = self.apply(op, a, b, reply);
        reply[3] = self.terminal as i64;
        // Only diagnostics and the C replay need the full accounting snapshot.
        // Real-time admission and writing read just terminal and wake flags.
        if snapshot {
            reply[4] = self.used() + self.scratch_bytes();
            reply[5] = self.high_bytes;
            reply[6] = self.packets() as i64;
            reply[7] = self.high_packets as i64;
            reply[8] = self.reading.is_some() as i64;
            reply[9] = (self.controls > 0) as i64;
        }
        reply[10] = self.schedulable() as i64;
        reply[11] = self.drained() as i64;
        reply[12] = (self.queued > 0) as i64;
    }
}

#[cfg(test)]
mod test_inline_read {
    use super::*;

    #[test]
    fn inline_only_from_one_ready_packet_without_active_writer() {
        let mut ring = Ring::new(1, 2, 8, 16, 2).unwrap();
        assert!(!ring.inline_read_headroom());
        let first = ring.step(RESERVE, 8, 2)[0];
        ring.step(ACK, first, 8);
        assert!(ring.inline_read_headroom());
        let second = ring.step(RESERVE, 8, 2)[0];
        assert!(second > 0);
        ring.step(ACK, second, 8);
        assert!(!ring.inline_read_headroom());
        assert_eq!(ring.step(TAKE, i64::MAX, 0)[0], first);
        assert!(!ring.inline_read_headroom());
        assert_eq!(ring.step(SETTLE_PACKET, first, 1)[0], 2);
        assert!(ring.inline_read_headroom());
    }
}
