// Linux x86-64 host oracle replay. The analyzer itself also builds without std.
#[path = "../../app/src/main/rust/visualization.rs"]
mod visualization;
use std::{
    hint::black_box,
    io::{Cursor, Read},
};
use visualization::Analyzer;
fn cpu_ns() -> i64 {
    unsafe extern "C" {
        fn clock_gettime(id: i32, out: *mut [i64; 2]) -> i32;
    }
    let mut t = [0_i64; 2];
    assert_eq!(unsafe { clock_gettime(3, &mut t) }, 0);
    t[0] * 1_000_000_000 + t[1]
}

struct Case {
    reset: bool,
    width: usize,
    channels: i32,
    rate: i32,
    pcm: Vec<u8>,
}
impl Case {
    fn process(&self, a: &mut Analyzer) -> [f32; 9] {
        if self.reset {
            a.reset()
        }
        a.analyze(&self.pcm[7..], self.width, self.channels, self.rate)
            .unwrap()
    }
}
fn main() {
    let bytes = std::fs::read(std::env::args().nth(1).unwrap()).unwrap();
    let mut r = Cursor::new(bytes.as_slice());
    let mut a = Analyzer::default();
    assert!(a.analyze(&[], 3, 1, 48000).is_none());
    let mut workload = Vec::new();
    let mut cases = 0;
    let mut mismatches = 0;
    while r.position() < bytes.len() as u64 {
        let mut head = [0; 14];
        r.read_exact(&mut head).unwrap();
        let width = head[1] as usize;
        let channels = i32::from_be_bytes(head[2..6].try_into().unwrap());
        let rate = i32::from_be_bytes(head[6..10].try_into().unwrap());
        let len = u32::from_be_bytes(head[10..14].try_into().unwrap()) as usize;
        assert!(len <= 786432);
        let mut pcm = vec![0u8; len + 7];
        r.read_exact(&mut pcm[7..]).unwrap();
        let c = Case {
            reset: head[0] != 0,
            width,
            channels,
            rate,
            pcm,
        };
        let actual = c.process(&mut a);
        for (i, v) in actual.into_iter().enumerate() {
            let mut f = [0; 4];
            r.read_exact(&mut f).unwrap();
            let expected = f32::from_be_bytes(f);
            if expected.to_bits() != v.to_bits() {
                if mismatches < 8 {
                    eprintln!("case={cases} rate={rate} ch={channels} width={width} bin={i} expected={expected} got={v}");
                }
                mismatches += 1;
            }
        }
        if rate > 0
            && (1..=2).contains(&channels)
            && len == (rate * 8 / 1000 * channels) as usize * width
        {
            workload.push(c);
        }
        cases += 1;
    }
    assert!(cases > 0 && !workload.is_empty());
    println!(
        "cases={cases} floats={} mismatches={mismatches} scratch_bytes={}",
        cases * 9,
        std::mem::size_of::<Analyzer>()
    );
    let mut checksum = 0i64;
    for run in 0..11 {
        a.reset();
        let start = cpu_ns();
        for _ in 0..8 {
            for c in &workload {
                for f in black_box(c.process(&mut a)) {
                    checksum += f.to_bits() as i32 as i64;
                }
            }
        }
        let ns = cpu_ns() - start;
        if run >= 4 {
            println!("rust_ns_per_batch {}", ns / (8 * workload.len() as i64));
        }
    }
    println!(
        "cases={cases} workload={} checksum={checksum}",
        workload.len()
    );
    assert_eq!(mismatches, 0);
}
