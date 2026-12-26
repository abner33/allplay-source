//! Mono 20 ms analysis, matching design/scenes/signals.js. Keep the same
//! Float32Array rounding points. All other calculations use JS Number precision.
pub const N: usize = 7;
pub type Row = [f64; 1 + N * 2];

pub(super) fn ema(y: f64, x: f64, dt: f64, tau: f64) -> f64 {
    y + (x - y) * (1. - (-dt / tau).exp())
}

#[derive(Debug, Clone, Copy)]
pub struct Onset {
    pub band: usize,
    pub strength: f64,
}

pub struct Signals {
    pub t: f64,
    pub level: [f32; N],
    pub hit: [f32; N],
    pub onsets: Vec<Onset>,
    pub kick: f64,
    pub loud: f64,
    pub slow: f64,
    pub energy: f64,
    pub bright: f64,
    pub low: f64,
    pub quiet: f64,
    pub beat: f64,
    pub section: u32,
    peak: f64,
    reference: [f32; N],
    rise: [f32; N],
    last: [f32; N],
    history: [[f64; N]; 4],
    frames: usize,
    kicks: [f64; 8],
    intervals: usize,
    last_kick: f64,
    kick_avg: f64,
    pub silent_for: f64,
    last_section: f64,
    short: [f32; N],
    long: [f32; N],
}

impl Default for Signals {
    fn default() -> Self {
        Self {
            t: 0.,
            level: [0.; N],
            hit: [0.; N],
            onsets: Vec::with_capacity(N),
            kick: 0.,
            loud: 0.,
            slow: 0.,
            energy: 0.,
            bright: 0.4,
            low: 0.,
            quiet: 1.,
            beat: 0.,
            section: 0,
            peak: -70.,
            reference: [-68.; N],
            rise: [2.; N],
            last: [-9.; N],
            history: [[f64::INFINITY; N]; 4],
            frames: 0,
            kicks: [0.; 8],
            intervals: 0,
            last_kick: -9.,
            kick_avg: 0.,
            silent_for: 9.,
            last_section: 0.,
            short: [0.; N],
            long: [0.; N],
        }
    }
}

impl Signals {
    pub fn reset(&mut self) {
        *self = Self::default();
    }

    pub fn kick_intervals(&self) -> usize {
        self.intervals.min(8)
    }

    fn kick(&mut self, strength: f64) {
        self.kick_avg = strength.max(self.kick_avg * 0.9);
        if self.last_kick > 0. {
            self.kicks[self.intervals % 8] = self.t - self.last_kick;
            self.intervals += 1;
            let mut sorted = self.kicks;
            let recent = &mut sorted[..self.kick_intervals()];
            recent.sort_unstable_by(f64::total_cmp);
            let median = recent[recent.len() / 2];
            self.beat = if (0.25..=1.5).contains(&median) {
                median
            } else {
                0.
            };
        }
        self.last_kick = self.t;
        self.kick = strength;
    }

    pub fn push(&mut self, row: &Row) {
        let t = row[0];
        let dt = if self.frames == 0 {
            0.02
        } else {
            (t - self.t).clamp(0.001, 0.1)
        };
        if self.frames > 0 && (t < self.t || t > self.t + 0.5) {
            self.reset();
        }
        self.t = t;
        let rms = &row[1..=N];
        let total = 10. * (rms.iter().map(|d| 10f64.powf(d / 10.)).sum::<f64>() + 1e-10).log10();
        let silent = total < -60.;
        self.silent_for = if silent { self.silent_for + dt } else { 0. };
        self.quiet = if self.silent_for > 0.4 {
            ema(self.quiet, 1., dt, 0.6)
        } else {
            ema(self.quiet, 0., dt, 0.08)
        };
        self.peak = if total > self.peak {
            ema(self.peak, total, dt, 0.3)
        } else {
            (self.peak - 0.7 * dt).max(-70.)
        };
        let reference = self.peak.max(-42.);
        let scale = (1. + (self.peak - reference) / 24.).clamp(0., 1.);
        self.onsets.clear();
        self.kick = 0.;
        for (b, &db) in rms.iter().enumerate() {
            let d = db.max(row[1 + N + b] - 9.);
            self.history[self.frames % 4][b] = d;
            let top = self.reference[b] as f64;
            let top = if d > top {
                ema(top, d, dt, 0.3)
            } else {
                top - 0.7 * dt
            };
            self.reference[b] = top.max(reference - 26.) as f32;
            let base = self.reference[b] as f64;
            let target = if silent {
                0.
            } else {
                scale * (1. + (db - base) / 24.).clamp(0., 1.)
            };
            let level = self.level[b] as f64;
            self.level[b] = ema(level, target, dt, if target > level { 0.02 } else { 0.18 }) as f32;
            self.hit[b] = (self.hit[b] as f64 * (-dt / 0.12).exp()) as f32;
            let floor = self.history.iter().fold(d, |f, h| f.min(h[b]));
            let rise = (d - floor).min(24.);
            let gap = if b < 2 { 0.18 } else { 0.12 };
            let avg = self.rise[b] as f64;
            self.rise[b] = ema(avg, rise, dt, 1.5) as f32;
            if !silent
                && rise > 5. + 1.2 * avg
                && d > base - 18.
                && d > -70.
                && t - self.last[b] as f64 > gap
            {
                let strength = (rise / 18.).clamp(0., 1.) * (1. + (d - base) / 24.).clamp(0.2, 1.);
                self.last[b] = t as f32;
                self.hit[b] = self.hit[b].max(strength as f32);
                self.onsets.push(Onset { band: b, strength });
                if b < 2 && t - self.last_kick > 0.18 && strength > self.kick_avg * 0.5 {
                    self.kick(strength);
                }
            }
        }
        self.frames += 1;
        let rel = if silent {
            0.
        } else {
            (1. + (total - reference) / 30.).clamp(0., 1.)
        };
        self.loud = ema(
            self.loud,
            rel,
            dt,
            if rel > self.loud { 0.05 } else { 0.25 },
        );
        self.slow = ema(self.slow, rel, dt, 3.);
        self.low = ema(
            self.low,
            (self.level[0] as f64 + self.level[1] as f64) / 2.,
            dt,
            2.,
        );
        self.energy += (1. - self.energy) * 0.02 * self.onsets.len() as f64;
        self.energy *= (-dt / 6.).exp();
        if !silent {
            let (mut a, mut c) = (0., 0.);
            for (b, &db) in rms.iter().enumerate() {
                let e = 10f64.powf((db + 4. * b as f64) / 20.);
                a += e;
                c += e * b as f64;
            }
            self.bright = ema(self.bright, c / a / (N - 1) as f64, dt, 0.8);
        }
        let mut diff = 0.;
        for b in 0..N {
            self.short[b] = ema(self.short[b] as f64, self.level[b] as f64, dt, 3.) as f32;
            self.long[b] = ema(self.long[b] as f64, self.level[b] as f64, dt, 14.) as f32;
            diff += (self.short[b] as f64 - self.long[b] as f64).abs() / N as f64;
        }
        let since = t - self.last_section;
        if !silent && ((diff > 0.1 && since > 12.) || (since > 40. && self.kick != 0.)) {
            self.section += 1;
            self.last_section = t;
            self.long = self.short;
        }
    }
}
