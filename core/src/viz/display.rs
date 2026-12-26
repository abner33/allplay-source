use super::{
    gl::{Gl, Window},
    scenes::Scenes,
    signals::Signals,
    Input,
};
#[cfg(target_os = "android")]
use std::ffi::{c_char, CString};
use std::{
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::SeqCst},
        mpsc::{self, Receiver, RecvTimeoutError, Sender},
        Arc, Mutex,
    },
    time::{Duration, Instant},
};
#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(priority: i32, tag: *const c_char, text: *const c_char) -> i32;
}
const NAMES: [&str; 6] = ["space", "cells", "draft", "ridge", "pond", "cover"];
#[cfg(not(target_os = "android"))]
fn nanos() -> i64 {
    static START: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_nanos() as i64
}
#[cfg(not(target_os = "android"))]
fn log(_: i32, _: &std::ffi::CStr, text: String) {
    eprintln!("{text}");
}
#[cfg(target_os = "android")]
fn nanos() -> i64 {
    let mut t = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    unsafe {
        libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t);
    }
    t.tv_sec * 1_000_000_000 + t.tv_nsec
}
#[cfg(target_os = "android")]
fn log(priority: i32, tag: &std::ffi::CStr, message: String) {
    if !cfg!(feature = "regression") {
        return;
    }
    if let Ok(text) = CString::new(message) {
        unsafe {
            __android_log_write(priority, tag.as_ptr(), text.as_ptr());
        }
    }
}
#[cfg(target_os = "android")]
pub(super) fn fade_error(msg: String) {
    log(5, c"allplay", format!("fade {msg}"));
    #[cfg(feature = "regression")]
    measure::line(format!(
        "error scene=fade at=transition msg={}",
        msg.replace(' ', "_")
    ));
}
#[cfg(feature = "regression")]
mod measure {
    use super::*;
    pub static TRACE: AtomicBool = AtomicBool::new(false);
    pub fn line(s: String) {
        log(4, c"allplay-viz", s);
    }
    pub fn audio(pts: f64, speed: f64) {
        if TRACE.load(SeqCst) {
            line(format!("a t={} pts={pts:.4} speed={speed:.2}", nanos()));
        }
    }
    #[derive(Default)]
    pub struct Stats {
        pub start: i64,
        pub costs: Vec<f64>,
        pub rows: usize,
        pub skip: i64,
    }
    impl Stats {
        pub fn record(&mut self, cost: f64, scene: &str, step: usize) {
            self.costs.push(cost);
            let now = nanos();
            let sec = (now - self.start) as f64 / 1e9;
            if sec < 5. {
                return;
            }
            self.costs.sort_by(f64::total_cmp);
            let n = self.costs.len();
            line(format!("stat sec={sec:.3} scene={scene} frames={n} skip={} cost={:.3} p95={:.3} max={:.3} rows={} step={step}",self.skip,self.costs.iter().sum::<f64>()/n as f64,self.costs[(n*95).div_ceil(100)-1],self.costs[n-1],self.rows));
            *self = Self {
                start: now,
                ..Self::default()
            };
        }
    }
}
#[cfg(feature = "regression")]
pub use measure::audio;

#[derive(Clone, Copy, Default, PartialEq)]
pub struct Config {
    pub track: i64,
    pub scene: usize,
    pub step: usize,
    pub calm: bool,
    pub offset: i32,
    pub auto: i32,
    pub paused: bool,
}
enum Command {
    Window(u64),
    Detach(Sender<()>),
    Change,
    Stop,
}
// Large payloads and native window references never queue behind a stalled swap.
#[derive(Default, Clone)]
struct State {
    config: Config,
    input: Option<Input>,
    revision: u64,
    art: Option<Arc<Vec<u32>>>,
}
#[derive(Default)]
struct Shared {
    epoch: AtomicU64,
    working: AtomicU64,
    failed: AtomicU64,
    presented: AtomicU64,
    frames: AtomicU64,
    scene: AtomicU64,
    section: AtomicU64,
    sparse: AtomicBool,
    window: Mutex<Option<(Window, i32, i32)>>,
    state: Mutex<State>,
}
#[derive(Default)]
pub struct Display {
    shared: Arc<Shared>,
    tx: Mutex<Option<Sender<Command>>>,
}
fn spawn(shared: Arc<Shared>, rx: Receiver<Command>) -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("allplay-render".into())
        .spawn(move || {
            let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                Renderer::new(&shared).run(&rx)
            }));
            if result.is_err() {
                let id = shared.working.swap(0, SeqCst);
                shared.failed.store(id, SeqCst);
                log(6, c"allplay", format!("render panic window={id}"));
                // Keep the receiver, including a newer window submitted during unwinding.
                // The failed window was consumed and is never replayed.
                if spawn(shared.clone(), rx).is_err() {
                    shared.failed.store(shared.epoch.load(SeqCst), SeqCst);
                }
            }
        })?;
    Ok(())
}
impl Display {
    fn send(&self, cmd: Command) {
        let mut slot = self.tx.lock().unwrap();
        if let Some(tx) = slot.as_ref() {
            if tx.send(cmd).is_err() {
                *slot = None;
                self.shared
                    .failed
                    .store(self.shared.epoch.load(SeqCst), SeqCst);
            }
        }
    }
    pub fn input(&self, input: Option<Input>) {
        {
            let mut state = self.shared.state.lock().unwrap();
            state.input = input;
            state.revision += 1;
        }
        self.send(Command::Change);
    }
    pub fn configure(&self, config: Config, _trace: bool) {
        #[cfg(feature = "regression")]
        measure::TRACE.store(_trace, SeqCst);
        {
            let mut state = self.shared.state.lock().unwrap();
            if config.track != state.config.track {
                state.art = None;
            }
            state.config = config;
        }
        self.send(Command::Change);
    }
    pub fn art(&self, track: i64, data: Vec<u32>) {
        {
            let mut state = self.shared.state.lock().unwrap();
            if track != state.config.track {
                return;
            }
            state.art = Some(Arc::new(data));
        }
        self.send(Command::Change);
    }
    pub fn window(&self, w: Window, width: i32, height: i32) -> u64 {
        let id = self.shared.epoch.fetch_add(1, SeqCst) + 1;
        *self.shared.window.lock().unwrap() = Some((w, width, height));
        let mut slot = self.tx.lock().unwrap();
        if slot.is_none() {
            let (tx, rx) = mpsc::channel();
            if spawn(self.shared.clone(), rx).is_err() {
                self.shared.failed.store(id, SeqCst);
                return id;
            }
            *slot = Some(tx);
        }
        drop(slot);
        self.send(Command::Window(id));
        id
    }
    pub fn detach(&self) {
        self.shared.epoch.fetch_add(1, SeqCst);
        self.shared.window.lock().unwrap().take();
        let (tx, rx) = mpsc::channel();
        self.send(Command::Detach(tx));
        let _ = rx.recv_timeout(Duration::from_millis(120));
    }
    pub fn status(&self) -> [i64; 7] {
        let s = &self.shared;
        let id = s.epoch.load(SeqCst);
        let failed = id != 0 && s.failed.load(SeqCst) == id;
        let shown = id != 0 && !failed && s.presented.load(SeqCst) == id;
        [
            failed as i64,
            s.frames.load(SeqCst) as i64,
            s.scene.load(SeqCst) as i64,
            s.section.load(SeqCst) as i64,
            s.sparse.load(SeqCst) as i64,
            shown as i64,
            id as i64,
        ]
    }
}
impl Drop for Display {
    fn drop(&mut self) {
        self.shared.epoch.fetch_add(1, SeqCst);
        self.send(Command::Stop);
        #[cfg(feature = "regression")]
        measure::TRACE.store(false, SeqCst);
    }
}
struct Renderer<'a> {
    shared: &'a Shared,
    config: Config,
    input: Option<Input>,
    gl: Option<Gl>,
    epoch: u64,
    scenes: Scenes,
    signals: Signals,
    serial: u64,
    art: Option<Arc<Vec<u32>>>,
    revision: u64,
    transition: Option<(usize, Instant)>,
    listening: super::scenes::Listening,
    dirty: bool,
    last_row: Instant,
    deadline: Instant,
    #[cfg(feature = "regression")]
    stats: measure::Stats,
}
impl<'a> Renderer<'a> {
    fn new(shared: &'a Shared) -> Self {
        Self {
            shared,
            config: Config::default(),
            input: None,
            gl: None,
            epoch: 0,
            scenes: Scenes::default(),
            signals: Signals::default(),
            serial: 0,
            art: None,
            revision: 0,
            transition: None,
            listening: Default::default(),
            dirty: false,
            last_row: Instant::now(),
            deadline: Instant::now(),
            #[cfg(feature = "regression")]
            stats: measure::Stats::default(),
        }
    }
    fn fail(&mut self, at: &str, msg: String) {
        if self.shared.epoch.load(SeqCst) != self.epoch {
            self.gl = None;
            return;
        }
        let name = NAMES[self.config.scene];
        log(6, c"allplay", format!("scene={name} {at}: {msg}"));
        #[cfg(feature = "regression")]
        measure::line(format!(
            "error scene={name} at={at} msg={}",
            msg.split_whitespace().collect::<Vec<_>>().join("_")
        ));
        self.gl = None;
        self.shared.failed.store(self.epoch, SeqCst);
    }
    fn sync(&mut self) {
        let state = self.shared.state.lock().unwrap().clone();
        let c = state.config;
        let changed = self.config.track != c.track;
        if changed {
            self.scenes = Scenes::default();
            self.transition = None;
            self.listening = Default::default();
            self.shared.sparse.store(false, SeqCst);
            self.shared.section.store(0, SeqCst);
            if let Some(g) = &mut self.gl {
                g.clear_art();
            }
        } else if self.config.scene != c.scene && self.gl.is_some() {
            self.transition = Some((self.config.scene, Instant::now()));
        }
        if changed || self.revision != state.revision {
            self.revision = state.revision;
            self.input = state.input;
            self.signals.reset();
            self.serial = 0;
            self.last_row = Instant::now();
        }
        if let Some(image) = &state.art {
            if !self.art.as_ref().is_some_and(|a| Arc::ptr_eq(a, image)) {
                if let Some(g) = &mut self.gl {
                    g.art(image);
                }
            }
        }
        self.art = state.art;
        #[cfg(feature = "regression")]
        let restart = self.config != c;
        self.config = c;
        #[cfg(feature = "regression")]
        if restart {
            if let Some(g) = &self.gl {
                self.start(g.w, g.h);
            }
        }
    }
    fn command(&mut self, cmd: Command) {
        self.dirty = true;
        match cmd {
            Command::Stop => unreachable!(),
            Command::Detach(done) => {
                self.gl = None;
                self.transition = None;
                self.shared.working.store(0, SeqCst);
                let _ = done.send(());
            }
            Command::Change => self.sync(),
            Command::Window(id) => {
                let (win, w, h) = {
                    let mut pending = self.shared.window.lock().unwrap();
                    if self.shared.epoch.load(SeqCst) != id {
                        return;
                    }
                    let Some(win) = pending.take() else {
                        return;
                    };
                    win
                };
                self.epoch = id;
                self.gl = None;
                self.shared.working.store(id, SeqCst);
                self.sync();
                match Gl::new(win, w, h) {
                    Ok(mut gl) => {
                        if let Some(image) = &self.art {
                            gl.art(image);
                        }
                        self.gl = Some(gl);
                        #[cfg(feature = "regression")]
                        self.start(w, h);
                    }
                    Err(e) => self.fail("egl", e),
                }
            }
        }
    }
    fn fps(&self) -> i64 {
        [30, 30, 20, 15][self.config.step.min(3)]
    }
    #[cfg(feature = "regression")]
    fn start(&mut self, w: i32, h: i32) {
        let c = self.config;
        self.stats = measure::Stats {
            start: nanos(),
            ..Default::default()
        };
        measure::line(format!(
            "start v=1 scene={} ch=7 size={w}x{h} fps={} reduced={} auto={} trace={} step={}",
            NAMES[c.scene],
            self.fps(),
            (c.calm || c.step >= 3) as u8,
            c.auto,
            measure::TRACE.load(SeqCst) as u8,
            c.step
        ));
    }
    fn active(&self) -> bool {
        self.gl.is_some() && self.shared.epoch.load(SeqCst) == self.epoch && self.config.step < 4
    }
    fn run(mut self, rx: &Receiver<Command>) {
        loop {
            let command = if self.active()
                && (!self.config.paused || self.dirty || self.transition.is_some())
            {
                rx.recv_timeout(self.deadline.saturating_duration_since(Instant::now()))
            } else {
                rx.recv().map_err(|_| RecvTimeoutError::Disconnected)
            };
            match command {
                Ok(Command::Stop) | Err(RecvTimeoutError::Disconnected) => break,
                Ok(cmd) => {
                    self.command(cmd);
                    if self.dirty {
                        self.deadline = Instant::now();
                    }
                }
                Err(RecvTimeoutError::Timeout) => {
                    if !self.active() {
                        continue;
                    }
                    let period = Duration::from_nanos(1_000_000_000 / self.fps() as u64);
                    self.frame();
                    self.deadline += period;
                    if self.deadline < Instant::now() {
                        let missed =
                            (Instant::now() - self.deadline).as_nanos() / period.as_nanos() + 1;
                        self.deadline += period * missed as u32;
                        #[cfg(feature = "regression")]
                        {
                            self.stats.skip += missed as i64;
                        }
                    }
                }
            }
        }
    }
    fn frame(&mut self) {
        let now = Instant::now();
        let c = self.config;
        let want = nanos() + 16_666_667;
        let sample = self
            .input
            .as_ref()
            .map(|i| {
                i.sample(
                    now + Duration::from_nanos(16_666_667),
                    c.offset as f64 / 1000.,
                )
            })
            .unwrap_or_default();
        let paused = sample.paused || c.paused;
        if paused && !self.dirty && self.transition.is_none() {
            return;
        }
        self.dirty = false;
        if sample.serial != self.serial {
            self.serial = sample.serial;
            self.signals.reset();
        }
        let half = self.gl.as_ref().unwrap().half;
        let calm = c.calm || c.step >= 3;
        #[cfg(feature = "regression")]
        let (mut hit, mut kick) = (0, 0);
        for row in &sample.rows {
            self.last_row = now;
            self.signals.push(row);
            if let Some(few) = self.listening.hear(&self.signals) {
                self.shared.sparse.store(few, SeqCst);
            }
            #[cfg(feature = "regression")]
            {
                hit += self.signals.onsets.len();
                kick += usize::from(self.signals.kick > 0.);
            }
            let progress = if sample.duration > 0. {
                (row[0] / sample.duration).clamp(0., 1.)
            } else {
                0.
            };
            self.scenes.update(&self.signals, progress, half, calm);
        }
        self.shared
            .section
            .store(self.signals.section as u64, SeqCst);
        let fallback = !paused && now.duration_since(self.last_row) > Duration::from_secs(1);
        if fallback {
            self.scenes.idle_space(calm);
        }
        let index = if fallback { 0 } else { c.scene };
        // The first texture may be the title pattern. Embedded artwork can
        // replace it later without delaying the first frame.
        if self.art.is_none() && (index == 5 || matches!(self.transition, Some((5, _)))) {
            self.transition = None;
            return;
        }
        let transition = self.transition.and_then(|(old, start)| {
            let t = now.duration_since(start).as_secs_f32() / 0.65;
            (t < 1.).then_some((old, 1. - t * t * (3. - 2. * t)))
        });
        if transition.is_none() {
            self.transition = None;
        }
        if !self.active() {
            return;
        }
        let g = self.gl.as_mut().unwrap();
        if let Err(e) = g.frame(&self.scenes, index, transition, calm, c.step >= 2) {
            self.fail("compile", e);
            return;
        }
        if self.epoch != self.shared.epoch.load(SeqCst) {
            return;
        }
        #[cfg(feature = "regression")]
        let cost = now.elapsed().as_secs_f64() * 1000.;
        if let Err(e) = g.swap(want) {
            self.fail("swap", e);
            return;
        }
        if !self.active() {
            return;
        }
        self.shared.presented.store(self.epoch, SeqCst);
        let _n = self.shared.frames.fetch_add(1, SeqCst) + 1;
        self.shared.scene.store(index as u64, SeqCst);
        #[cfg(feature = "regression")]
        {
            self.stats.rows += sample.rows.len();
            let scene = NAMES[index];
            self.stats.record(cost, scene, c.step);
            if measure::TRACE.load(SeqCst) {
                measure::line(format!("f n={_n} want={want} pts={:.4} aim={:.4} cost={cost:.3} hit={hit} kick={kick} scene={scene}",self.signals.t,sample.aim.unwrap_or_default()));
            }
        }
    }
}
