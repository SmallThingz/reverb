use std::f64::consts::TAU;

pub(super) struct Fft<T> {
    pub(super) reverse: Vec<usize>,
    twiddle: Vec<(T, T)>,
}

macro_rules! fft {
    ($t:ty) => {
        impl Fft<$t> {
            pub(super) fn new(size: usize) -> Self {
                debug_assert!(size >= 2 && size.is_power_of_two());
                let shift = usize::BITS - size.trailing_zeros();
                Self {
                    reverse: (0..size).map(|i| i.reverse_bits() >> shift).collect(),
                    twiddle: (0..size/2).map(|i| {
                        let angle = -TAU * i as f64 / size as f64;
                        (angle.cos() as $t, angle.sin() as $t)
                    }).collect(),
                }
            }

            // Forward, unnormalized DFT. Only skip permutation when the caller
            // already wrote each time sample into its bit-reversed position.
            pub(super) fn run(&self, real: &mut [$t], imaginary: &mut [$t], preordered: bool) {
                let size = self.reverse.len();
                debug_assert_eq!(real.len(), size);
                debug_assert_eq!(imaginary.len(), size);
                if !preordered {
                    for (i, &j) in self.reverse.iter().enumerate() {
                        if j > i { real.swap(i,j); imaginary.swap(i,j); }
                    }
                }
                let mut len = 2;
                while len <= size {
                    let half = len / 2;
                    let step = size / len;
                    for base in (0..size).step_by(len) {
                        for j in 0..half {
                            let (wr, wi) = self.twiddle[j * step];
                            let a = base + j;
                            let b = a + half;
                            let (even_re, even_im) = (real[a], imaginary[a]);
                            let (odd_re, odd_im) = (real[b], imaginary[b]);
                            let r = wr * odd_re - wi * odd_im;
                            let i = wr * odd_im + wi * odd_re;
                            real[a] = even_re + r;
                            imaginary[a] = even_im + i;
                            real[b] = even_re - r;
                            imaginary[b] = even_im - i;
                        }
                    }
                    len *= 2;
                }
            }
        }
    };
}
fft!(f32);
fft!(f64);
