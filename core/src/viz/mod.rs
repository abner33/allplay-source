#[cfg(target_os = "android")]
pub(crate) mod display;
#[cfg(target_os = "android")]
pub(crate) mod gl;
pub mod signals;
use std::time::Instant;
pub mod scenes;
use crate::ffi::*;
use signals::{Row, N};
use std::{
    collections::VecDeque,
    ffi::CStr,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::Relaxed},
        Arc, Mutex,
    },
    thread::{self, JoinHandle},
};

const LIMIT: usize = 256;
static GENERATION: AtomicU64 = AtomicU64::new(1);

#[cfg(all(target_os = "android", feature = "regression"))]
pub(crate) static FULL: AtomicBool = AtomicBool::new(false);

fn fast() -> bool {
    #[cfg(all(target_os = "android", feature = "regression"))]
    if FULL.load(Relaxed) {
        return false;
    }
    cfg!(target_os = "android")
}

// Resampling and format conversion belong exclusively to the analysis branch.
pub fn graph(generation: u64) -> String {
    let base=format!(concat!(
        "@viz:lavfi=[asplit=2[main][t];[t]aresample=24000,aformat=sample_fmts=fltp:channel_layouts=stereo,",
        "asetnsamples=480,pan=mono|c0=.5*c0+.5*c1,acrossover=split=60 150 400 1000 2500 6000",
        "[b0][b1][b2][b3][b4][b5][b6];[b0][b1][b2][b3][b4][b5][b6]amerge=inputs=7,",
        "astats=metadata=1:reset=1:measure_perchannel=RMS_level+Peak_level:measure_overall=none,",
        "ametadata@ap{}=print,anullsink;[main]anull]"),generation);
    if !fast() {
        return base;
    }
    base.replace("astats=metadata", "astats=apfast=2:metadata")
        .replace("=print,", "=print:key=allplay,")
        + ":o=[threads=1]"
}

#[derive(Default)]
struct Frame {
    row: Row,
    seen: u16,
    packed: bool,
}
impl Frame {
    fn accepts(&mut self, prefix: &[u8]) -> bool {
        if prefix == b"overflow" {
            self.seen = 0;
        }
        prefix == b"ffmpeg"
    }
    fn line(&mut self, text: &str) -> Option<Row> {
        if text.starts_with("frame:") {
            self.seen = 0;
            let time = text.split_once("pts_time:")?.1.trim();
            if time.ends_with('.') {
                return None;
            }
            let t = time.parse::<f64>().ok()?;
            if t.is_finite() {
                self.row[0] = t;
                self.seen = 1;
            }
            return None;
        }
        if self.seen == 0 {
            return None;
        }
        if self.packed {
            self.seen = 0;
            let text = text.strip_prefix("allplay=")?;
            let mut fields = text.split_ascii_whitespace();
            for sample in &mut self.row[1..] {
                let word = fields.next()?;
                if word == "-inf" {
                    *sample = -100.;
                    continue;
                }
                // apfast uses %.6f. Reject a log cut within the last number too.
                let fraction = word.split_once('.')?.1;
                if fraction.len() != 6 || !fraction.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                let db = word.parse::<f64>().ok()?;
                if !db.is_finite() {
                    return None;
                }
                *sample = db.max(-100.);
            }
            return fields.next().is_none().then_some(self.row);
        }
        let (channel, field) = text.strip_prefix("lavfi.astats.")?.split_once('.')?;
        let band = channel.parse::<usize>().ok()?;
        if !(1..=N).contains(&band) {
            return None;
        }
        let (name, value) = field.split_once('=')?;
        let i = match name {
            "RMS_level" => band,
            "Peak_level" => band + N,
            _ => return None,
        };
        if self.seen & (1 << i) != 0 {
            self.seen = 0;
            return None;
        }
        let db = value.trim().parse::<f64>().ok()?;
        self.row[i] = if db.is_finite() { db.max(-100.) } else { -100. };
        self.seen |= 1 << i;
        if self.seen == (1 << self.row.len()) - 1 {
            self.seen = 0;
            return Some(self.row);
        }
        None
    }
}

#[derive(Default)]
struct Clock {
    anchor: Option<(Instant, f64)>,
    speed: f64,
    duration: f64,
    pause: bool,
    cache: bool,
    eof: bool,
    seek: bool,
    serial: u64,
}
impl Clock {
    fn position(&self, at: Instant) -> Option<f64> {
        let (start, pos) = self.anchor?;
        Some(if self.frozen() {
            pos
        } else {
            pos + at.saturating_duration_since(start).as_secs_f64() * self.speed
        })
    }
    fn frozen(&self) -> bool {
        self.pause || self.cache || self.eof || self.seek
    }
    fn property(&mut self, id: u64, p: &Property) {
        let now = Instant::now();
        if let Some(pos) = self.position(now) {
            self.anchor = Some((now, pos));
        }
        match (id, p.format) {
            (1, DOUBLE) => {
                let pts = unsafe { *p.data.cast::<f64>() };
                self.anchor = Some((now, pts));
                #[cfg(all(target_os = "android", feature = "regression"))]
                display::audio(pts, self.speed);
            }
            (1, _) => self.anchor = None,
            (2, DOUBLE) => self.speed = unsafe { *p.data.cast::<f64>() },
            (3, DOUBLE) => self.duration = unsafe { *p.data.cast::<f64>() },
            (4..=6, _) => {
                let on = p.format == FLAG && unsafe { *p.data.cast::<i32>() != 0 };

                match id {
                    4 => self.pause = on,
                    5 => self.cache = on,
                    _ => self.eof = on,
                }
            }
            _ => {}
        }
    }
}

#[derive(Default)]
struct Queue {
    stop: AtomicBool,
    clock: Mutex<Clock>,
    rows: Mutex<VecDeque<Row>>,
    received: AtomicU64,
    #[cfg(test)]
    stalled: AtomicBool,
}

#[derive(Clone)]
pub struct Input(Arc<Queue>);
#[derive(Default)]
pub struct Sample {
    pub serial: u64,
    pub paused: bool,
    pub aim: Option<f64>,
    pub duration: f64,
    pub rows: Vec<Row>,
}
impl Input {
    pub fn sample(&self, at: Instant, offset: f64) -> Sample {
        let clock = self.0.clock.lock().unwrap();
        let aim = clock
            .position(at)
            .filter(|_| !clock.seek)
            .map(|p| p + offset * clock.speed);
        let mut out = Sample {
            serial: clock.serial,
            paused: clock.frozen(),
            aim,
            duration: clock.duration,
            rows: vec![],
        };
        if let Some(until) = aim {
            let mut q = self.0.rows.lock().unwrap();
            let count = q.iter().take_while(|r| r[0] <= until).count();
            out.rows.extend(q.drain(..count));
        }
        out
    }
}
pub(crate) struct Reader {
    pub generation: u64,
    queue: Arc<Queue>,
    client: Handle,
    worker: Option<JoinHandle<()>>,
}
// Only the worker waits. The owner may wake it, then joins before destroy.
unsafe impl Send for Reader {}
impl Drop for Reader {
    fn drop(&mut self) {
        self.queue.stop.store(true, Relaxed);
        if let Some(t) = self.worker.take() {
            unsafe { mpv_wakeup(self.client) };
            let _ = t.join();
        }
        unsafe { mpv_destroy(self.client) };
    }
}

impl Reader {
    pub fn input(&self) -> Input {
        Input(self.queue.clone())
    }
    pub fn new(h: Handle) -> Result<Self, String> {
        let client = unsafe { mpv_create_client(h, c"allplay_analysis".as_ptr()) };
        if client.is_null() {
            return Err("mpv_create_client".into());
        }
        let generation = GENERATION.fetch_add(1, Relaxed);
        let mut reader = Self {
            generation,
            queue: Arc::default(),
            client,
            worker: None,
        };
        // FFmpeg's AV_LOG_INFO is mapped to verbose by mpv.
        if unsafe { mpv_request_log_messages(client, c"v".as_ptr()) } < 0 {
            return Err("mpv_request_log_messages".into());
        }
        for (id, name, fmt) in [
            (1, c"audio-pts", DOUBLE),
            (2, c"speed", DOUBLE),
            (3, c"duration", DOUBLE),
            (4, c"pause", FLAG),
            (5, c"paused-for-cache", FLAG),
            (6, c"eof-reached", FLAG),
        ] {
            if unsafe { mpv_observe_property(client, id, name.as_ptr(), fmt) } < 0 {
                return Err("observe audio clock".into());
            }
        }
        let queue = reader.queue.clone();
        let address = client as usize;
        reader.worker = Some(
            thread::Builder::new()
                .name("allplay-analysis".into())
                .spawn(move || {
                    let marker = format!("ametadata@ap{generation}: ");
                    let mut frame = Frame {
                        packed: fast(),
                        ..Frame::default()
                    };
                    while !queue.stop.load(Relaxed) {
                        #[cfg(test)]
                        if queue.stalled.load(Relaxed) {
                            thread::sleep(std::time::Duration::from_millis(5));
                            continue;
                        }
                        let e = unsafe { &*mpv_wait_event(address as Handle, -1.) };
                        match e.id {
                            SHUTDOWN => break,
                            PROPERTY_CHANGE => queue
                                .clock
                                .lock()
                                .unwrap()
                                .property(e.userdata, unsafe { &*e.data.cast::<Property>() }),
                            6 | 20 | 24 => {
                                frame.seen = 0;
                                let mut clock = queue.clock.lock().unwrap();
                                clock.serial += 1;
                                clock.seek = e.id == 20;
                                if e.id != 24 {
                                    clock.anchor = None;
                                }
                                queue.rows.lock().unwrap().clear();
                            }
                            21 => queue.clock.lock().unwrap().seek = false,
                            LOG_MESSAGE => {
                                let msg = unsafe { &*e.data.cast::<LogMessage>() };
                                if !frame.accepts(unsafe { CStr::from_ptr(msg.prefix) }.to_bytes())
                                {
                                    continue;
                                }
                                let Ok(text) = unsafe { CStr::from_ptr(msg.text) }.to_str() else {
                                    continue;
                                };
                                for line in text.lines() {
                                    let Some(line) = line.strip_prefix(&marker) else {
                                        continue;
                                    };
                                    if let Some(row) = frame.line(line) {
                                        if let Ok(mut q) = queue.rows.try_lock() {
                                            if q.len() == LIMIT {
                                                q.pop_front();
                                            }
                                            q.push_back(row);
                                            queue.received.fetch_add(1, Relaxed);
                                        }
                                    }
                                }
                            }
                            _ => {}
                        }
                    }
                })
                .map_err(|e| e.to_string())?,
        );
        Ok(reader)
    }
    pub fn count(&self) -> u64 {
        self.queue.received.load(Relaxed)
    }
    pub fn drain(&self) -> Vec<Row> {
        self.queue.rows.lock().unwrap().drain(..).collect()
    }
    #[cfg(test)]
    pub fn stall(&self) {
        self.queue.stalled.store(true, Relaxed);
        unsafe { mpv_wakeup(self.client) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn recorded_apfast_matches_full() {
        let mut packed = Frame {
            packed: true,
            ..Default::default()
        };
        let mut full = Frame::default();
        let mut a = signals::Signals::default();
        let mut b = signals::Signals::default();
        let samples=[
            "-20.628253 -17.614370 -28.611855 -30.925693 -30.568684 -29.981926 -29.735314 -14.473405 -11.239853 -20.955710 -24.829880 -24.823883 -24.696249 -25.284212",
            "-26.650986 -15.796705 -28.979918 -30.517127 -30.401648 -29.879800 -29.668855 -20.872491 -11.137014 -22.885997 -24.739363 -24.995739 -24.510270 -25.177613",
        ];
        for (n, s) in samples.iter().enumerate() {
            let header = format!("frame:{n} pts_time:{}", 0.02 * n as f64);
            packed.line(&header);
            full.line(&header);
            let x = packed.line(&format!("allplay={s}")).unwrap();
            let mut y = None;
            for (i, word) in s.split_whitespace().enumerate() {
                let name = if i < N { "RMS_level" } else { "Peak_level" };
                y = full.line(&format!("lavfi.astats.{}.{name}={word}", i % N + 1));
            }
            let y = y.unwrap();
            assert_eq!(x, y);
            a.push(&x);
            b.push(&y);
            assert_eq!((a.level, a.hit, a.energy), (b.level, b.hit, b.energy));
        }
        let s = samples[0];
        packed.line("frame:0 pts_time:12.");
        assert!(packed.line(&format!("allplay={s}")).is_none());
        for n in 0.."allplay=".len() {
            packed.line("frame:0 pts_time:12.4");
            packed.line(&"allplay="[..n]);
            assert!(packed.line(&format!("allplay={s}")).is_none());
        }
        for bad in [
            s[..s.len() - 1].to_string(),
            s.split_once(' ').unwrap().1.into(),
            format!("{s} 0.000000"),
            s.replace("-14.473405", "NaN"),
        ] {
            packed.line("frame:0 pts_time:0");
            assert!(packed.line(&format!("allplay={bad}")).is_none());
            assert!(packed.line(&format!("allplay={s}")).is_none());
        }
    }
    #[test]
    fn overflow_discards_partial_row() {
        let mut frame = Frame::default();
        for t in 0..2 {
            frame.line(&format!("frame:{t} pts_time:{t}"));
            for i in 0..14 {
                if t == 0 && i == 9 {
                    assert!(!frame.accepts(b"overflow"));
                }
                assert!(frame.accepts(b"ffmpeg"));
                let field = if i < 7 { "RMS_level" } else { "Peak_level" };
                let row = frame.line(&format!("lavfi.astats.{}.{field}=-{t}", i % 7 + 1));
                assert_eq!(row.is_some(), t == 1 && i == 13);
                if let Some(row) = row {
                    assert_eq!(&row[1..], &[-1.; 14]);
                }
            }
        }
    }
    #[test]
    fn missing_line_does_not_mix_frames() {
        let mut frame = Frame::default();
        for t in 0..3 {
            assert!(frame.line(&format!("frame:{t} pts_time:{t}")).is_none());
            for band in 1..=7 {
                if t == 0 && band == 4 {
                    continue;
                }
                let peak = frame.line(&format!("lavfi.astats.{band}.Peak_level=-inf"));
                assert!(peak.is_none());
                let row = frame.line(&format!("lavfi.astats.{band}.RMS_level=-{t}"));
                if t > 0 && band == 7 {
                    let row = row.unwrap();
                    assert_eq!(row[0], t as f64);
                    assert_eq!(&row[1..8], &[-(t as f64); 7]);
                    assert_eq!(&row[8..], &[-100.; 7]);
                } else {
                    assert!(row.is_none());
                }
            }
        }
    }
}
