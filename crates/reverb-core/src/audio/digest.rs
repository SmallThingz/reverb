//! Streaming SHA-256 for byte proofs and MD5 for FLAC's decoded PCM checksum.
#[derive(Clone)]
struct Blocks {
    tail: [u8; 64],
    len: u64,
}

impl Blocks {
    fn new() -> Self { Self { tail: [0; 64], len: 0 } }

    fn update(&mut self, mut data: &[u8], mut block: impl FnMut(&[u8; 64])) {
        let filled = self.len as usize & 63;
        self.len = self.len.wrapping_add(data.len() as u64);
        if filled != 0 {
            let take = data.len().min(64 - filled);
            self.tail[filled..filled + take].copy_from_slice(&data[..take]);
            if take < 64 - filled { return; }
            block(&self.tail);
            data = &data[take..];
        }
        let mut chunks = data.chunks_exact(64);
        for bytes in &mut chunks { block(bytes.try_into().unwrap()); }
        let rest = chunks.remainder();
        self.tail[..rest.len()].copy_from_slice(rest);
    }

    fn finish(&mut self, little_endian: bool, mut block: impl FnMut(&[u8; 64])) {
        let filled = self.len as usize & 63;
        self.tail[filled] = 0x80;
        self.tail[filled + 1..].fill(0);
        if filled >= 56 {
            block(&self.tail);
            self.tail.fill(0);
        }
        let bits = self.len.wrapping_mul(8);
        self.tail[56..].copy_from_slice(&if little_endian { bits.to_le_bytes() } else { bits.to_be_bytes() });
        block(&self.tail);
    }
}

pub(super) struct Md5(Blocks, [u32; 4]);

impl Md5 {
    pub(super) fn new() -> Self { Self(Blocks::new(), [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476]) }

    fn step(state: &mut [u32; 4], bytes: &[u8; 64]) {
        const K: [u32; 64] = [
            0xd76aa478,0xe8c7b756,0x242070db,0xc1bdceee,0xf57c0faf,0x4787c62a,0xa8304613,0xfd469501,
            0x698098d8,0x8b44f7af,0xffff5bb1,0x895cd7be,0x6b901122,0xfd987193,0xa679438e,0x49b40821,
            0xf61e2562,0xc040b340,0x265e5a51,0xe9b6c7aa,0xd62f105d,0x02441453,0xd8a1e681,0xe7d3fbc8,
            0x21e1cde6,0xc33707d6,0xf4d50d87,0x455a14ed,0xa9e3e905,0xfcefa3f8,0x676f02d9,0x8d2a4c8a,
            0xfffa3942,0x8771f681,0x6d9d6122,0xfde5380c,0xa4beea44,0x4bdecfa9,0xf6bb4b60,0xbebfbc70,
            0x289b7ec6,0xeaa127fa,0xd4ef3085,0x04881d05,0xd9d4d039,0xe6db99e5,0x1fa27cf8,0xc4ac5665,
            0xf4292244,0x432aff97,0xab9423a7,0xfc93a039,0x655b59c3,0x8f0ccc92,0xffeff47d,0x85845dd1,
            0x6fa87e4f,0xfe2ce6e0,0xa3014314,0x4e0811a1,0xf7537e82,0xbd3af235,0x2ad7d2bb,0xeb86d391,
        ];
        const S: [[u32; 4]; 4] = [[7,12,17,22],[5,9,14,20],[4,11,16,23],[6,10,15,21]];
        let x: [u32; 16] = std::array::from_fn(|i| u32::from_le_bytes(bytes[i*4..i*4+4].try_into().unwrap()));
        let [mut a, mut b, mut c, mut d] = *state;
        for i in 0..64 {
            let (f, g) = match i / 16 {
                0 => ((b & c) | (!b & d), i),
                1 => ((d & b) | (!d & c), (5*i+1)%16),
                2 => (b ^ c ^ d, (3*i+5)%16),
                _ => (c ^ (b | !d), 7*i%16),
            };
            let next = b.wrapping_add(a.wrapping_add(f).wrapping_add(K[i]).wrapping_add(x[g]).rotate_left(S[i/16][i%4]));
            [a,b,c,d] = [d,next,b,c];
        }
        for (word, v) in state.iter_mut().zip([a,b,c,d]) { *word = word.wrapping_add(v); }
    }

    pub(super) fn update(&mut self, bytes: &[u8]) {
        let state = &mut self.1;
        self.0.update(bytes, |b| Self::step(state, b));
    }

    pub(super) fn finish(mut self) -> [u8; 16] {
        let state = &mut self.1;
        self.0.finish(true, |b| Self::step(state, b));
        let mut result = [0; 16];
        for (out, word) in result.chunks_exact_mut(4).zip(self.1) { out.copy_from_slice(&word.to_le_bytes()); }
        result
    }
}

pub(crate) struct Sha256(Blocks, [u32; 8]);

impl Sha256 {
    pub(crate) fn new() -> Self {
        Self(Blocks::new(), [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19])
    }

    fn step(state: &mut [u32; 8], bytes: &[u8; 64]) {
        const K: [u32; 64] = [
            0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
            0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
            0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
            0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
            0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
            0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
            0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
            0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2,
        ];
        let mut w = [0u32; 64];
        for (word, bytes) in w.iter_mut().zip(bytes.chunks_exact(4)) {
            *word = u32::from_be_bytes(bytes.try_into().unwrap());
        }
        for i in 16..64 {
            let s0 = w[i-15].rotate_right(7) ^ w[i-15].rotate_right(18) ^ (w[i-15] >> 3);
            let s1 = w[i-2].rotate_right(17) ^ w[i-2].rotate_right(19) ^ (w[i-2] >> 10);
            w[i] = w[i-16].wrapping_add(s0).wrapping_add(w[i-7]).wrapping_add(s1);
        }
        let [mut a,mut b,mut c,mut d,mut e,mut f,mut g,mut h] = *state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let t1 = h.wrapping_add(s1).wrapping_add((e & f) ^ (!e & g)).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let t2 = s0.wrapping_add((a & b) ^ (a & c) ^ (b & c));
            [a,b,c,d,e,f,g,h] = [t1.wrapping_add(t2),a,b,c,d.wrapping_add(t1),e,f,g];
        }
        for (word,v) in state.iter_mut().zip([a,b,c,d,e,f,g,h]) { *word = word.wrapping_add(v); }
    }

    pub(crate) fn update(&mut self, bytes: &[u8]) {
        let state = &mut self.1;
        self.0.update(bytes, |b| Self::step(state, b));
    }

    pub(crate) fn finish(mut self) -> [u8; 32] {
        let state = &mut self.1;
        self.0.finish(false, |b| Self::step(state, b));
        let mut result = [0; 32];
        for (out, word) in result.chunks_exact_mut(4).zip(self.1) { out.copy_from_slice(&word.to_be_bytes()); }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::{Md5, Sha256};

    #[test]
    fn md5_rfc1321_across_update_boundaries() {
        let input = b"12345678901234567890123456789012345678901234567890123456789012345678901234567890";
        let expected = 0x57edf4a22be3c955ac49da2e2107b67au128.to_be_bytes();
        for split in 0..=input.len() {
            let mut digest = Md5::new();
            digest.update(&input[..split]);
            digest.update(&input[split..]);
            assert_eq!(digest.finish(), expected, "split {split}");
        }
    }

    #[test]
    fn sha256_nist_two_padding_blocks() {
        let input = b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
        let expected = [
            0x24, 0x8d, 0x6a, 0x61, 0xd2, 0x06, 0x38, 0xb8, 0xe5, 0xc0, 0x26, 0x93, 0x0c, 0x3e, 0x60, 0x39,
            0xa3, 0x3c, 0xe4, 0x59, 0x64, 0xff, 0x21, 0x67, 0xf6, 0xec, 0xed, 0xd4, 0x19, 0xdb, 0x06, 0xc1,
        ];
        for split in 0..=input.len() {
            let mut digest = Sha256::new();
            digest.update(&input[..split]);
            digest.update(&input[split..]);
            assert_eq!(digest.finish(), expected, "split {split}");
        }
    }
}
