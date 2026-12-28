//! One video path per try. All clocks are monotonic milliseconds, never audio time.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Path {
    Copy = 1,
    Direct = 2,
    Software = 4,
}
use Path::*;
impl Path {
    pub fn option(self) -> &'static str {
        match self {
            Copy => "mediacodec-copy",
            Direct => "mediacodec",
            Software => "no",
        }
    }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum Reason {
    Auto,
    NoHardware,
    Unsupported,
    Previous,
    Open,
    Picture,
    Drops,
    Unknown,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Action {
    Stay,
    Reduce,
    Switch(Path),
    Failed,
}

#[derive(Default, Clone)]
pub struct Video {
    pub codec: String,
    pub profile: String,
    pub depth: u8,
    pub w: u32,
    pub h: u32,
    pub fps: f64,
}
impl Video {
    pub fn identify(&mut self, profile: String, format: &str) {
        if !profile.is_empty() {
            self.profile = profile.to_ascii_lowercase();
        }
        let p = self.profile.as_str();
        if format.contains("p12") || p.contains("12") {
            self.depth = 12;
        } else if format.contains("p10")
            || format.contains("p010")
            || p.contains("10")
            || (self.codec == "vp9" && matches!(p, "profile 2" | "profile 3"))
        {
            self.depth = 10;
        } else if self.depth == 0
            && (matches!(format, "yuv420p" | "yuv422p" | "yuv444p")
                || self.codec == "hevc" && matches!(p, "main" | "main still picture")
                || self.codec == "vp9" && matches!(p, "profile 0" | "profile 1")
                || self.codec == "h264" && !p.is_empty())
        {
            self.depth = 8;
        }
    }
    fn key(&self, path: Path) -> String {
        let edge = self.w.max(self.h);
        let bucket = [1280, 1920, 2560, 3840]
            .iter()
            .filter(|&&n| edge > n)
            .count();
        format!(
            "{}:{}:{}:{bucket}:{}",
            self.codec, self.profile, self.depth, path as u8
        )
    }
}

// Each Android hardware decoder has its own limits. Unknown limits are not a rejection.
#[derive(Default)]
pub struct Device {
    pub table: Option<Vec<Cap>>,
    pub failures: Vec<String>,
    pub dirty: bool,
}
pub struct Cap {
    pub codec: String,
    pub w: u32,
    pub h: u32,
    pub ten: i32,
}
impl Device {
    pub fn supports(&self, codec: &str) -> bool {
        if !matches!(
            codec,
            "h264" | "hevc" | "vp9" | "av1" | "mpeg4" | "vp8" | "mpeg2video"
        ) {
            return false;
        }
        self.table.as_ref().map_or(codec != "av1", |rows| {
            rows.iter()
                .any(|c| c.codec == codec && (codec != "av1" || c.ten == 1))
        })
    }
    fn reason(&self, v: &Video) -> Reason {
        if !self.supports(&v.codec) {
            return if self.table.is_none()
                || self.table.iter().flatten().any(|c| c.codec == v.codec)
            {
                Reason::Unknown
            } else {
                Reason::NoHardware
            };
        }
        if let Some(rows) = &self.table {
            if !rows.iter().any(|c| {
                c.codec == v.codec
                    && (v.depth < 10 || c.ten != 0)
                    && (c.w == 0
                        || c.h == 0
                        || (v.w.max(v.h) <= c.w.max(c.h) && v.w.min(v.h) <= c.w.min(c.h)))
            }) {
                return Reason::Unsupported;
            }
        }
        Reason::Auto
    }
    fn remember(&mut self, key: String, hard: bool) {
        let pending = format!("?{key}");
        let twice = self.failures.contains(&pending);
        self.failures.retain(|s| s != &pending && s != &key);
        self.failures
            .push(if hard || twice { key } else { pending });
        if self.failures.len() > 64 {
            self.failures.remove(0);
        }
        self.dirty = true;
    }
}
#[derive(Default)]
pub struct Sample {
    pub now: u64,
    pub running: bool,
    pub data: bool,
    pub cache_end: Option<f64>,
    pub seeking: bool,
    pub position: Option<f64>,
    pub audio: Option<f64>,
    pub silent: bool,
    pub drops: u64,
    pub speed: f64,
    pub high: bool,
    pub software: bool,
    pub hard_failure: bool,
}
impl Sample {
    pub fn read(now: u64, get: impl Fn(&str) -> Option<String>) -> Self {
        let value = |k: &str| {
            get(k)
                .and_then(|v| v.parse::<f64>().ok())
                .filter(|v| v.is_finite())
        };
        let yes = |k: &str| get(k).as_deref() == Some("yes");
        let seeking = yes("seeking");
        let cache = value("demuxer-cache-duration").unwrap_or_default();
        let running = !yes("pause") && !yes("paused-for-cache") && !yes("eof-reached");
        if seeking {
            return Self {
                now,
                seeking,
                running,
                data: cache >= 2. || yes("demuxer-cache-idle"),
                cache_end: value("demuxer-cache-time"),
                ..Default::default()
            };
        }
        let audio = value("audio-pts");
        Self {
            now,
            seeking,
            audio,
            silent: audio.is_none() && get("aid").as_deref() == Some("no"),
            position: value("time-pos"),
            running,
            speed: value("speed").unwrap_or(1.),
            data: cache > 0.1,
            drops: (value("frame-drop-count").unwrap_or_default()
                + value("decoder-frame-drop-count").unwrap_or_default()) as u64,
            ..Default::default()
        }
    }
}

pub fn permanent_error(text: &str) -> bool {
    let text = text.to_ascii_lowercase();
    (text.contains("output color format") && text.contains("not supported"))
        || text.contains("failed to create media decoder for type")
        || text.contains("failed to create media decoder for mime")
        || text.contains("unsupported color format")
        || text.contains("unsupported color_format")
        || text.contains("no mediacodec decoder found")
}
pub struct Decoder {
    pub video: Video,
    pub path: Path,
    pub reason: Reason,
    tried: u8,
    grace: u64,
    pub sought: bool,
    pub shown: bool,
    cache_start: Option<f64>,
    ready: bool,
    last: Option<Sample>,
    stall: u64,
    loss: u64,
    #[cfg(feature = "regression")]
    pub sample_log: (u64, u64, bool, bool),
    failed: bool,
}
impl Decoder {
    pub fn start(video: Video, device: &Device) -> Self {
        let mut d = Self {
            video,
            path: Software,
            reason: Reason::Auto,
            tried: 0,
            grace: 0,
            sought: false,
            shown: false,
            cache_start: None,
            ready: false,
            last: None,
            stall: 0,
            loss: 0,
            #[cfg(feature = "regression")]
            sample_log: Default::default(),
            failed: false,
        };
        d.choose(device);
        d
    }
    fn choose(&mut self, device: &Device) {
        let reason = device.reason(&self.video);
        let mut path = Software;
        if reason != Reason::Auto {
            self.reason = reason;
        } else {
            let large_avc = self.video.codec == "h264"
                && u64::from(self.video.w) * u64::from(self.video.h) > 2_073_600;
            let direct = large_avc
                || matches!(self.video.codec.as_str(), "hevc" | "vp9" | "av1")
                || self.video.depth >= 10;
            for p in if direct {
                [Direct, Copy]
            } else {
                [Copy, Direct]
            } {
                if self.tried & p as u8 != 0 || p == Copy && direct && self.video.depth != 8 {
                    continue;
                }
                if device.failures.contains(&self.video.key(p)) {
                    if self.tried == 0 {
                        self.reason = Reason::Previous;
                    }
                    continue;
                }
                path = p;
                break;
            }
        }
        self.path = path;
        self.tried |= path as u8;
    }
    pub fn seek(&mut self) {
        self.sought = true;
        self.ready = false;
        self.cache_start = None;
        self.reset(0);
    }
    pub fn reset(&mut self, until: u64) {
        self.last = None;
        self.stall = 0;
        self.loss = 0;
        self.grace = self.grace.max(until);
    }
    pub fn fallback(&mut self, device: &mut Device, why: Reason, hard: bool, now: u64) -> Action {
        if self.failed {
            return Action::Stay;
        }
        if self.path == Software {
            if why == Reason::Drops {
                return Action::Stay;
            }
            self.failed = true;
            return Action::Failed;
        }
        if (why == Reason::Open && hard) || (why == Reason::Picture && !self.sought) {
            device.remember(self.video.key(self.path), hard);
        }
        self.reason = why;
        self.choose(device);
        self.reset(now + 2500);
        Action::Switch(self.path)
    }
    pub fn sample(&mut self, device: &mut Device, s: Sample) -> Action {
        if self.failed {
            return Action::Stay;
        }
        if self.path != Software && device.reason(&self.video) != Reason::Auto {
            return self.fallback(device, Reason::Unsupported, false, s.now);
        }
        if self.path != Software && device.failures.contains(&self.video.key(self.path)) {
            return self.fallback(device, Reason::Previous, false, s.now);
        }
        if !s.seeking && s.position.is_some() {
            self.shown = true;
            self.sought = false;
        }
        if s.seeking && self.shown {
            self.sought = true;
        }
        if !s.seeking {
            self.ready = false;
            self.cache_start = None;
        }
        if !s.running
            || (!s.seeking && !s.data)
            || (self.video.fps > 0. && self.video.fps <= 2.)
            || s.now < self.grace
        {
            self.reset(0);
            return Action::Stay;
        }
        let mut supplied = s.data;
        if s.seeking {
            if let Some(end) = s.cache_end {
                let initial = *self.cache_start.get_or_insert(end);
                self.ready |= end >= initial + 2.;
                supplied |= self.last.as_ref().is_some_and(|prev| {
                    prev.cache_end.is_some_and(|v| {
                        end > v && (end - v) * 1000. >= s.now.saturating_sub(prev.now) as f64
                    })
                });
            }
            self.ready |= s.data;
        }
        let Some(prev) = self.last.take() else {
            self.last = Some(s);
            return Action::Stay;
        };
        let dt = s.now.saturating_sub(prev.now);
        #[cfg(feature = "regression")]
        {
            self.sample_log = (dt, self.stall, self.ready, supplied);
        }
        if s.drops < prev.drops || s.seeking != prev.seeking {
            self.reset(0);
        } else if s.seeking && (!self.ready || !supplied) {
            // Keep elapsed video wait while storage is stalled.
        } else {
            if !s.seeking && self.path != Software && s.software && prev.software {
                return self.fallback(device, Reason::Open, s.hard_failure, s.now);
            }
            // mpv holds time-pos at the last submitted video PTS during playback.
            // Before playback restart even audio can be waiting for a first picture.
            let audio_moves = matches!((s.audio,prev.audio),(Some(a),Some(b)) if a>b);
            let frozen = s.seeking
                || (s.position.is_some()
                    && s.position == prev.position
                    && (s.silent || audio_moves));
            // A starving decoder can also delay synchronous property reads.
            // Bound unobserved time, but do not continually erase prior evidence.
            self.stall = if frozen { self.stall + dt.min(1500) } else { 0 };
            let limit = if s.seeking {
                if self.sought {
                    20000.
                } else {
                    8000.
                }
            } else if self.video.fps > 0. {
                (8000. / self.video.fps).max(3000.)
            } else {
                3000.
            };
            if self.stall as f64 >= limit {
                return self.fallback(device, Reason::Picture, false, s.now);
            }
            let expected = dt as f64 * self.video.fps * s.speed / 1000.;
            self.loss = if dt <= 1500
                && !s.seeking
                && s.speed > 0.
                && s.speed <= 1.25
                && expected > 0.
                && (s.drops - prev.drops) as f64 > expected * 0.25
            {
                self.loss + dt
            } else {
                0
            };
            if self.loss >= 3000 {
                self.reset(s.now + 3000);
                return if s.high {
                    Action::Reduce
                } else {
                    self.fallback(device, Reason::Drops, false, s.now)
                };
            }
        }
        self.last = Some(s);
        Action::Stay
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn video(codec: &str) -> Video {
        Video {
            codec: codec.into(),
            w: 1920,
            h: 1080,
            fps: 30.,
            ..Default::default()
        }
    }
    fn sample(now: u64) -> Sample {
        Sample {
            now,
            running: true,
            data: true,
            position: Some(now as f64),
            audio: Some(now as f64),
            speed: 1.,
            ..Default::default()
        }
    }
    fn device(codec: &str, ten: i32) -> Device {
        Device {
            table: Some(vec![Cap {
                codec: codec.into(),
                w: 3840,
                h: 2160,
                ten,
            }]),
            ..Default::default()
        }
    }
    #[test]
    fn errors_and_slow_read() {
        for msg in [
            "Output color format 0x1 (value=1) is not supported",
            "Output color format is not supported",
            "Failed to create media decoder for type video/avc and name test",
            "Failed to create media decoder for mime video/avc",
        ] {
            assert!(permanent_error(msg));
        }
        assert!(!permanent_error("insufficient resources"));
        let mut d = Decoder::start(video("h264"), &Device::default());
        let mut dev = Device::default();
        for i in 0..=50 {
            let s = Sample::read(i * 500, |k| match k {
                "seeking" => Some("yes".into()),
                "demuxer-cache-duration" => Some("1.8".into()),
                _ => None,
            });
            assert!(!s.data);
            assert_eq!(d.sample(&mut dev, s), Action::Stay);
        }
    }
    #[test]
    fn paths() {
        for (w, h, first) in [(0, 0, Copy), (1920, 1080, Copy), (3840, 2160, Direct)] {
            let v = Video {
                w,
                h,
                ..video("h264")
            };
            assert_eq!(Decoder::start(v, &Device::default()).path, first);
        }
        for (codec, first) in [
            ("h264", Copy),
            ("hevc", Direct),
            ("vp9", Direct),
            ("mpeg4", Copy),
            ("vp8", Copy),
            ("mpeg2video", Copy),
            ("av1", Software),
        ] {
            assert_eq!(Decoder::start(video(codec), &Device::default()).path, first);
        }
        let mut dev = device("av1", 0);
        assert_eq!(Decoder::start(video("av1"), &dev).path, Software);
        assert_eq!(Decoder::start(video("h264"), &dev).path, Software);
        dev = device("av1", 1);
        let mut d = Decoder::start(video("av1"), &dev);
        assert_eq!(d.path, Direct);
        assert_eq!(
            d.fallback(&mut dev, Reason::Open, false, 0),
            Action::Switch(Software)
        );
        assert!(dev.failures.is_empty());
        dev = device("h264", 0);
        let mut d = Decoder::start(video("h264"), &dev);
        d.video.identify("High 10".into(), "nv12");
        assert_eq!(d.sample(&mut dev, sample(1)), Action::Switch(Software));
        let mut v = video("h264");
        v.fps = 1000.;
        v.w = 2160;
        v.h = 3840;
        assert_eq!(Decoder::start(v.clone(), &dev).path, Direct);
        v.h += 1;
        assert_eq!(Decoder::start(v, &dev).path, Software);
    }
    #[test]
    fn depth_and_memory() {
        let mut dev = device("hevc", 1);
        let mut v = video("hevc");
        v.identify("Main 10".into(), "mediacodec");
        for _ in 0..2 {
            let mut d = Decoder::start(v.clone(), &dev);
            assert_eq!(d.path, Direct);
            assert_eq!(
                d.fallback(&mut dev, Reason::Picture, false, 3000),
                Action::Switch(Software)
            );
        }
        assert_eq!(Decoder::start(v, &dev).path, Software);
        let mut v = video("hevc");
        v.identify("Main".into(), "mediacodec");
        let mut d = Decoder::start(v.clone(), &dev);
        assert_eq!(d.path, Direct);
        assert_eq!(
            d.fallback(&mut dev, Reason::Open, true, 0),
            Action::Switch(Copy)
        );
        assert_eq!(Decoder::start(v, &dev).path, Copy);
        assert_eq!(
            d.fallback(&mut dev, Reason::Open, false, 0),
            Action::Switch(Software)
        );
        assert_eq!(
            d.fallback(&mut dev, Reason::Picture, false, 0),
            Action::Failed
        );
        assert_eq!(
            d.fallback(&mut dev, Reason::Picture, false, 0),
            Action::Stay
        );
    }
    #[test]
    fn picture_and_exclusions() {
        for mode in 0..7 {
            let mut dev = Device::default();
            let mut d = Decoder::start(video("h264"), &dev);
            for i in 0..=7 {
                let mut s = sample(i * 500);
                match mode {
                    0 => s.running = false,
                    1 => s.data = false,
                    2 => d.video.fps = 1.,
                    3 => {
                        s.position = Some(1.);
                        s.audio = Some(1.);
                    }
                    6 => {
                        s.position = Some(1.);
                        s.audio = None;
                    }
                    4 => {
                        s.position = Some(1.);
                        d.video.fps = 0.;
                    }
                    _ => {
                        s.position = Some(1.);
                        s.silent = true;
                        s.audio = None;
                    }
                }
                let a = d.sample(&mut dev, s);
                assert_eq!(
                    a,
                    if (4..6).contains(&mode) && i == 6 {
                        Action::Switch(Direct)
                    } else {
                        Action::Stay
                    }
                );
            }
        }
    }
    #[test]
    fn one_fifth_speed() {
        let mut dev = Device::default();
        let mut d = Decoder::start(video("h264"), &dev);
        d.seek();
        for i in 0..=120 {
            let mut s = sample(i * 500);
            s.seeking = true;
            s.data = false;
            s.cache_end = Some(i as f64 / 10.);
            assert_eq!(d.sample(&mut dev, s), Action::Stay);
        }
        assert!(d.ready);
        assert_eq!(d.stall, 0);
    }
    #[test]
    fn short_buffer_progress() {
        let mut d = Decoder::start(video("h264"), &Device::default());
        let mut dev = Device::default();
        for i in 0..=48 {
            let mut s = sample(i * 500);
            s.seeking = true;
            s.data = false;
            s.cache_end = Some(if i < 30 {
                i.min(8) as f64
            } else {
                (i - 21) as f64
            });
            let a = d.sample(&mut dev, s);
            assert_eq!(
                a,
                if i == 38 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
        let idle = Sample::read(0, |k| match k {
            "seeking" | "demuxer-cache-idle" => Some("yes".into()),
            _ => None,
        });
        assert!(idle.data);
        let mut d = Decoder::start(video("h264"), &dev);
        for i in 0..=16 {
            let s = Sample::read(i * 500, |k| match k {
                "seeking" | "demuxer-cache-idle" => Some("yes".into()),
                _ => None,
            });
            assert_eq!(
                d.sample(&mut dev, s),
                if i == 16 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
    }
    #[test]
    fn delayed_sampling() {
        let mut dev = Device::default();
        let mut d = Decoder::start(video("h264"), &dev);
        for i in 0..=2 {
            let mut s = sample(i * 2200);
            s.position = Some(2.);
            assert_eq!(
                d.sample(&mut dev, s),
                if i == 2 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
    }
    #[test]
    fn seek_deadline() {
        let mut dev = Device::default();
        let mut d = Decoder::start(video("h264"), &dev);
        for i in 0..=100 {
            if i % 20 == 0 && i <= 60 {
                d.seek();
            }
            let mut s = sample(i * 500);
            s.seeking = true;
            s.audio = None;
            let a = d.sample(&mut dev, s);
            assert_eq!(
                a,
                if i == 100 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
        assert!(dev.failures.is_empty());
    }
    #[test]
    fn restart_deadline() {
        let mut dev = Device::default();
        let mut d = Decoder::start(video("h264"), &dev);
        for i in 0..=40 {
            if i == 10 {
                d.reset(0);
            }
            let mut s = sample(i * 500);
            s.seeking = true;
            s.audio = None;
            s.position = None;
            s.data = i != 20;
            let a = d.sample(&mut dev, s);
            assert_eq!(
                a,
                if i == 27 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
    }
    #[test]
    fn drop_ratio() {
        let mut dev = Device::default();
        let mut d = Decoder::start(video("h264"), &dev);
        for i in 0..=20 {
            let mut s = sample(500 * i);
            s.speed = if i <= 7 { 1.5 } else { 1. };
            s.drops = 10 * i;
            s.high = true;
            assert_eq!(
                d.sample(&mut dev, s),
                if i == 13 {
                    Action::Reduce
                } else {
                    Action::Stay
                }
            );
        }
        for i in 21..=25 {
            let mut s = sample(500 * i);
            s.drops = 10 * i;
            assert_eq!(
                d.sample(&mut dev, s),
                if i == 25 {
                    Action::Switch(Direct)
                } else {
                    Action::Stay
                }
            );
        }
        assert!(dev.failures.is_empty());
    }
}
