//! The peak of cascaded octave peaking filters is not the largest slider value.
use std::f64::consts::{LN_2, TAU};
use std::fmt::Write;

pub const BANDS: [f64; 10] = [
    31.25, 62.5, 125., 250., 500., 1000., 2000., 4000., 8000., 16000.,
];

#[derive(Clone, Debug, PartialEq)]
pub struct Sound {
    pub gains: [i32; 10],
    pub night: bool,
    pub replay_db: f64,
    pub rate: u32,
}

pub fn tag_gain(value: &str) -> f64 {
    let s = value.trim();
    let s = if s.to_ascii_lowercase().ends_with("db") {
        s[..s.len() - 2].trim_end()
    } else {
        s
    };
    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
    if digits.is_empty()
        || digits.starts_with('.')
        || digits.ends_with('.')
        || !digits.bytes().all(|b| b == b'.' || b.is_ascii_digit())
    {
        return 0.;
    }
    s.parse::<f64>()
        .ok()
        .filter(|v| v.abs() <= 24.)
        .map_or(0., |v| (v * 100. + 0.5).floor() / 100.)
}

impl Sound {
    fn active(&self, i: usize) -> bool {
        // Bound the octave correction w/sin(w) for both libavfilter
        // and the analytical response. A zero gain filter can overflow too.
        BANDS[i] <= 0.45 * self.rate as f64
    }

    // RBJ peaking EQ as used by FFmpeg width_type=o. Evaluate magnitude
    // squared in the log domain at 1/96 octave steps, including all centres.
    pub fn peak(&self) -> f64 {
        let step = TAU / self.rate as f64;
        let mut filters = Vec::new();
        for (i, &gain) in self.gains.iter().enumerate() {
            if gain == 0 || !self.active(i) {
                continue;
            }
            let w = step * BANDS[i];
            let alpha = w.sin() * (LN_2 * 0.5 * w / w.sin()).sinh();
            let a2 = 10f64.powf(gain as f64 / 20.);
            filters.push((w.cos(), alpha * alpha, a2));
        }
        if filters.is_empty() {
            return 0.;
        }
        let mut max = 0f64;
        for n in -192..=1152 {
            let w = step * BANDS[0] * 2f64.powf(n as f64 / 96.);
            if w >= std::f64::consts::PI {
                break;
            }
            let (s, c) = w.sin_cos();
            let mut gain = 1.;
            for &(centre, alpha2, a2) in &filters {
                let d = (c - centre).powi(2);
                let b = alpha2 * s * s;
                gain *= (d + b * a2) / (d + b / a2);
            }
            max = max.max(gain);
        }
        10. * max.max(1.).log10()
    }
    pub fn bypass(&self) -> bool {
        !self.night
            && self.replay_db == 0.
            && self
                .gains
                .iter()
                .enumerate()
                .all(|(i, g)| *g == 0 || !self.active(i))
    }
    pub fn preamp(&self) -> f64 {
        if self.bypass() {
            0.
        } else {
            self.replay_db - self.peak() - 1.1
        }
    }
    pub fn graph(&self) -> String {
        if self.bypass() {
            return String::new();
        }
        let mut g = format!(
            "@eq:lavfi=[aformat=sample_fmts=fltp,volume@pre=volume={:.5}dB",
            self.preamp()
        );
        for (i, hz) in BANDS.iter().enumerate() {
            if self.active(i) {
                write!(
                    g,
                    ",equalizer@b{i}=f={hz}:t=o:w=1:g={}:r=f64",
                    self.gains[i]
                )
                .unwrap();
            }
        }
        write!(g,",asplit[dry][key];[key]volume@night=volume={}[det];[dry][det]sidechaincompress=threshold=0.16:ratio=4:attack=50:release=100,ametadata=mode=add:key=allplay:value=REV,alimiter=limit=0.89:level=0:latency=1]",self.night as u8).unwrap();
        g
    }

    // Lower the level first, raise it last. Reverse only accepted commands
    // if a running filter refuses a change.
    pub fn tune(&self, old: &Self, mut send: impl FnMut(&[&str]) -> bool) -> bool {
        let prior = old.preamp();
        let next = self.preamp();
        let mut ops = Vec::new();
        let level = (
            "volume",
            "volume@pre".to_owned(),
            format!("{prior:.5}dB"),
            format!("{next:.5}dB"),
        );
        if next < prior {
            ops.push(level.clone());
        }
        for i in 0..10 {
            if self.active(i) && old.gains[i] != self.gains[i] {
                ops.push((
                    "g",
                    format!("equalizer@b{i}"),
                    old.gains[i].to_string(),
                    self.gains[i].to_string(),
                ));
            }
        }
        if self.night != old.night {
            ops.push((
                "volume",
                "volume@night".into(),
                (old.night as u8).to_string(),
                (self.night as u8).to_string(),
            ));
        }
        if next > prior {
            ops.push(level);
        }
        for (i, (k, target, _, v)) in ops.iter().enumerate() {
            if !send(&["af-command", "eq", k, v, target]) {
                for (k, target, v, _) in ops[..i].iter().rev() {
                    send(&["af-command", "eq", k, v, target]);
                }
                return false;
            }
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn replay_tags() {
        assert_eq!(tag_gain("-6.00 dB"), -6.);
        assert_eq!(tag_gain("+24 DB"), 24.);
        for invalid in ["+100 dB", "0x1.8p6", "1e1", "-24.01", "1.2.3", "NaN"] {
            assert_eq!(tag_gain(invalid), 0.);
        }
    }
    #[test]
    fn headroom_and_rollback() {
        let mut p = Sound {
            gains: [0; 10],
            night: false,
            replay_db: 0.,
            rate: 48000,
        };
        assert!(p.graph().is_empty());
        p.gains = [12; 10];
        eprintln!("peak {} pre {}", p.peak(), p.preamp());
        assert!((p.peak() - 19.2).abs() < 0.25);
        let mut old = p.clone();
        old.gains = [1; 10];
        let mut log = Vec::new();
        assert!(!p.tune(&old, |a| {
            log.push(a[2..].join(" "));
            a[4] != "equalizer@b1"
        }));
        assert_eq!(log.len(), 5);
        assert_eq!(log[3], "g 1 equalizer@b0");
        assert_eq!(log[4], format!("volume {:.5}dB volume@pre", old.preamp()));
        p.replay_db = -6.;
        assert!((p.preamp() + p.peak() + 7.1).abs() < 1e-6);
        p.rate = 22050;
        assert!(!p.graph().contains("@b9"));
    }
}
