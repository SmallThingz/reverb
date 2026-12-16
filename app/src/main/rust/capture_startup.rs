//! Cold recorder startup graphs. A node selects the next platform effect from
//! its observed verdict. Native code never waits for, calls or retains the JVM.
const DENY: u8 = (-1i8) as u8;
const ACCEPT: u8 = (-2i8) as u8;

// Effect ordinals are CaptureLifetime.StartupEffect. Successors are local row
// indices: the two CURRENT observations deliberately straddle adoption.
const BOOTSTRAP: [[u8; 3]; 12] = [
    [0, DENY, 1],  // create both store owners, no admission yet
    [1, DENY, 2],  // notification channel
    [2, DENY, 3],  // discover an existing Boot offer
    [3, DENY, 4],  // handler and capture coordinator
    [4, DENY, 5],  // export executor
    [5, DENY, 6],  // durable admission executor
    [6, DENY, 7],  // register then schedule durable-save recovery
    [7, DENY, 8],  // durability executor
    [8, DENY, 9],  // Clear/retention executor
    [9, 10, 11],   // load the durable capture intent
    [10, DENY, 11], // preserve the storage failure and still queue configuration
    [11, DENY, ACCEPT],
];
const PREPARE: [[u8; 3]; 8] = [
    [12, DENY, 1], // wait for both exact directories before either store lock
    [13, DENY, 2], // destruction here never claims pending publication
    [14, DENY, 3], // admit stores
    [15, DENY, 4], // load requested configuration
    [16, DENY, 5], // configure retained stores
    [17, DENY, 6], // resolve destination, possibly advancing generation
    [18, DENY, 7], // sync One-shot fullness
    [19, DENY, ACCEPT], // only now publish readiness
];
const PREPARE_FAILED: [[u8; 3]; 3] = [
    [20, DENY, 1], // retire initialization pending before reporting
    [13, DENY, 2], // no pause/report when already destroying
    [21, DENY, ACCEPT],
];
const CLAIM_ADOPTION: [[u8; 3]; 2] = [
    [13, DENY, 1], // still no pending retirement on this early shutdown
    [22, DENY, ACCEPT], // enter adoption's owned, cancellable finally boundary
];
const ADOPT: [[u8; 3]; 7] = [
    [13, DENY, 1], // recheck after entering, then finally retires even on refusal
    [23, DENY, 2], // read durable intent once, on the ordered writer
    [24, DENY, 3], // initial automatic-start policy using fresh lifecycle facts
    [25, DENY, 4], // sample signed command generation after prior initialization
    [26, 6, 5],    // resample lifecycle facts, preserve the sticky writer fence
    [27, DENY, ACCEPT], // already logically listening, enqueue current generation
    [28, DENY, ACCEPT], // ordinary startup on the current ordered owner
];
const PROGRAMS: [&[[u8; 3]]; 5] = [&BOOTSTRAP, &PREPARE, &PREPARE_FAILED, &CLAIM_ADOPTION, &ADOPT];
const ROWS: usize = BOOTSTRAP.len() + PREPARE.len() + PREPARE_FAILED.len()
    + CLAIM_ADOPTION.len() + ADOPT.len();
pub(super) const BYTES: usize = PROGRAMS.len() + ROWS * 3 + 32;

pub(super) const fn append(table: &mut [u8], offset: usize) {
    let row_base = offset + PROGRAMS.len();
    let mut program = 0;
    let mut row = 0;
    while program < PROGRAMS.len() {
        table[offset + program] = row as u8;
        let mut step = 0;
        while step < PROGRAMS[program].len() {
            let [effect, no, yes] = PROGRAMS[program][step];
            table[row_base + row * 3] = effect;
            table[row_base + row * 3 + 1] = no;
            table[row_base + row * 3 + 2] = yes;
            step += 1;
            row += 1;
        }
        program += 1;
    }
    let mut key = 0;
    while key < 32 {
        // Same existing AUTO_START bit; startup has no timeout veto, retry or
        // foreground budget. The new fifth observation is logical listening.
        let lifetime_key = (key & 3) | ((key & 12) << 1);
        let auto = table[lifetime_key] & 2 != 0;
        table[row_base + ROWS * 3 + key] = (auto as u8) | (((auto && key & 16 != 0) as u8) << 1);
        key += 1;
    }
}
