use crate::{ffi::*, stream, subs, viz};
#[cfg(target_os = "android")]
#[path = "video.rs"]
mod decoder;
use std::{
    ffi::{CStr, CString},
    ptr,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::Relaxed},
        Arc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

#[derive(Debug, Clone, Default)]
pub struct Snapshot {
    pub tag: u64,
    pub attempt: u64,
    pub entry: i64,
    pub path: Option<String>,
    pub fingerprint: Option<String>,
    pub child: bool,
    pub inserted: i32,
    pub loaded: bool,
    pub cancelled: bool,
    pub seekable: bool,
    pub read_error: bool,
    pub time: f64,
    pub duration: f64,
    pub speed: f64,
    pub paused: bool,
    pub buffering: bool,
    pub eof: bool,
    pub title: Option<String>,
    pub hwdec: Option<String>,
    pub pos: i32,
    pub count: i32,
    pub audio: bool,
    pub cover: bool,
    pub artist: Option<String>,
    pub album: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Event {
    Started,
    Idle,
    Failed,
    Fatal,
    Reply { id: u64, error: i32 },
    Output,
    AudioFormat,
    Resync,
    State,
    Tick,
    Loaded,
    Reclassified,
    Seeked,
    End { reason: i32, error: i32 },
}

const PROPERTIES: &[(&CStr, i32)] = &[
    (c"time-pos", DOUBLE),
    (c"duration", DOUBLE),
    (c"speed", DOUBLE),
    (c"pause", FLAG),
    (c"paused-for-cache", FLAG),
    (c"eof-reached", FLAG),
    (c"media-title", STRING),
    (c"hwdec-current", STRING),
    (c"playlist-pos", INT64),
    (c"playlist-count", INT64),
    (c"video-params/pixelformat", STRING),
    (c"current-vo", STRING),
    (c"current-ao", STRING),
    (c"idle-active", FLAG),
];

fn get(h: Handle, name: &CStr) -> Option<String> {
    unsafe {
        let p = mpv_get_property_string(h, name.as_ptr());
        if p.is_null() {
            return None;
        }
        let value = CStr::from_ptr(p).to_string_lossy().into_owned();
        mpv_free(p.cast());
        Some(value)
    }
}

// A delayed snapshot callback must not block track selection. This client has
// its own queue on the same player, and never dispatches events to Java.
struct HookClient(Handle);
// Moved once to its sole waiter, which destroys it on shutdown or unwinding.
unsafe impl Send for HookClient {}
impl Drop for HookClient {
    fn drop(&mut self) {
        unsafe { mpv_destroy(self.0) };
    }
}
impl HookClient {
    fn run(self, commands: Arc<Commands>) {
        loop {
            let e = unsafe { &*mpv_wait_event(self.0, -1.) };
            match e.id {
                SHUTDOWN => return,
                HOOK => {
                    let _hook = Preloaded(self.0, unsafe { (*e.data.cast::<Hook>()).id });
                    #[cfg(test)]
                    if let Some(gate) = commands.hook_gate.lock().unwrap().take() {
                        gate();
                    }
                    let (cover, music) = prepare_tracks(self.0).unwrap_or_else(|e| {
                        eprintln!("on_preloaded: {e}");
                        (false, false)
                    });
                    commands.album_cover.store(cover, Relaxed);
                    #[cfg(target_os = "android")]
                    commands.prepare_video(self.0, music);
                    commands.preload_sound(self.0, music);
                    let key = get(self.0, c"path").and_then(|p| {
                        #[cfg(test)]
                        let gate = commands.fingerprint_gate.lock().unwrap().take();
                        path_fingerprint(
                            p,
                            #[cfg(test)]
                            gate,
                        )
                    });
                    *commands.direct_key.lock().unwrap() = key;
                }
                _ => {}
            }
        }
    }
}

// Direct paths bypass stream_cb. Only the path crosses the worker boundary.
fn path_fingerprint(
    path: String,
    #[cfg(test)] gate: Option<Box<dyn FnOnce() + Send>>,
) -> Option<String> {
    let path = path.strip_prefix("file://").unwrap_or(&path);
    if path.contains("://") || path.starts_with("//") || path.starts_with("\\\\") {
        return None;
    }
    let path = path.to_owned();
    stream::bounded_fingerprint(move || {
        #[cfg(test)]
        if let Some(gate) = gate {
            gate();
        }
        let path = &path;
        let meta = std::fs::metadata(path).ok()?;
        if !meta.is_file() {
            return None;
        }
        let file = std::fs::File::open(path).ok()?;
        stream::fingerprint(&file, file.metadata().ok()?.len())
    })
}

struct Preloaded(Handle, u64);
impl Drop for Preloaded {
    fn drop(&mut self) {
        if let Err(e) = check(unsafe { mpv_hook_continue(self.0, self.1) }) {
            eprintln!("mpv_hook_continue: {e}");
        }
    }
}

// Avoid opening a VO for cover art. Keep real video selection up to mpv.
fn prepare_tracks(h: Handle) -> Result<(bool, bool), String> {
    let (mut audio, mut cover) = (false, false);
    for i in 0..number(h, "track-list/count").ok_or("missing track count")? {
        let track = |key: &str| property(h, &format!("track-list/{i}/{key}"));
        match track("type").as_deref() {
            Some("audio") => audio = true,
            Some("video") => {
                if track("albumart").as_deref() == Some("yes")
                    || track("image").as_deref() == Some("yes")
                {
                    cover = true;
                } else {
                    audio = false;
                    break;
                }
            }
            None => return Err("missing track type".into()),
            _ => {}
        }
    }
    if audio && cover {
        check(unsafe {
            mpv_set_property_string(h, c"file-local-options/vid".as_ptr(), c"no".as_ptr())
        })?;
    }
    Ok((audio && cover, audio))
}

impl Snapshot {
    // FILE_LOADED can precede final vid/albumart selection.
    fn classify(&mut self, h: Handle, commands: &Commands) {
        let cover = get(h, c"current-tracks/video/albumart").as_deref() == Some("yes");
        let image = get(h, c"current-tracks/video/image").as_deref() == Some("yes");
        let frames = get(h, c"estimated-frame-count")
            .and_then(|s| s.parse::<f64>().ok())
            .unwrap_or(-1.);
        let off = get(h, c"vid").as_deref() == Some("no");
        if off && self.attempt != 0 && commands.suspended_video.load(Relaxed) == self.attempt {
            // A forced VO detach is not an audio-only file.
            self.audio = false;
            return;
        }
        self.audio = off || (cover || image) && (frames <= 1. || image);
        self.cover = self.audio && (cover || image || commands.album_cover.load(Relaxed));
        self.artist = if self.audio {
            get(h, c"metadata/by-key/artist")
        } else {
            None
        };
        self.album = if self.audio {
            get(h, c"metadata/by-key/album")
        } else {
            None
        };
    }

    // Missing time-pos is not a seek to zero. Overflow can change the playing entry.
    fn time_fallback(&self, seeking: bool) -> Option<(i64, f64)> {
        (self.loaded && !seeking && self.entry > 0).then_some((self.entry, self.time))
    }

    fn update_time(&mut self, pos: Option<f64>, previous: Option<(i64, f64)>) {
        self.time = pos
            .filter(|v| v.is_finite())
            .unwrap_or_else(|| match previous {
                Some((entry, time)) if self.loaded && self.entry == entry => time,
                _ => 0.,
            });
    }

    // mpv owns data only until the next wait_event. STRING is char **.
    unsafe fn update(&mut self, id: usize, p: &Property, seeking: bool) {
        let Some(&(_, format)) = PROPERTIES.get(id) else {
            return;
        };
        let valid = p.format == format && !p.data.is_null();
        let number = |default| {
            if valid {
                *p.data.cast::<f64>()
            } else {
                default
            }
        };
        let flag = || valid && *p.data.cast::<i32>() != 0;
        let int = |default| {
            if valid {
                *p.data.cast::<i64>() as i32
            } else {
                default
            }
        };
        let string = || {
            if valid {
                let s = *p.data.cast::<*const std::ffi::c_char>();
                (!s.is_null()).then(|| CStr::from_ptr(s).to_string_lossy().into_owned())
            } else {
                None
            }
        };
        match id {
            0 => self.update_time(valid.then(|| number(0.)), self.time_fallback(seeking)),
            1 => self.duration = number(0.),
            2 => self.speed = number(1.),
            3 => self.paused = flag(),
            4 => self.buffering = flag(),
            5 => self.eof = flag(),
            6 => self.title = string(),
            7 => self.hwdec = string(),
            8 => self.pos = int(-1),
            9 => self.count = int(0),
            _ => {}
        }
    }
}

struct Entry {
    tag: u64,
    path: Option<String>,
    child: bool,
}
struct Pending {
    cache: Option<subs::Pair>,
    tracks: Vec<Subtitle>,
    remaining: usize,
    result: i32,
    attempt: Option<u64>,
}
struct Subtitle {
    entry: i64,
    url: String,
}
#[derive(Default)]
struct Commands {
    #[cfg(target_os = "android")]
    output: std::sync::Mutex<decoder::Output>,
    closing: AtomicBool,
    reader: std::sync::Mutex<Option<viz::Reader>>,
    prepared: std::sync::Mutex<Option<String>>,
    sound: std::sync::Mutex<Option<(crate::audio::Sound, i32)>>,
    album_cover: AtomicBool,
    suspended_video: AtomicU64,
    #[cfg(test)]
    hook_gate: std::sync::Mutex<Option<Box<dyn FnOnce() + Send>>>,
    #[cfg(test)]
    fingerprint_gate: std::sync::Mutex<Option<Box<dyn FnOnce() + Send>>>,
    entries: std::sync::Mutex<std::collections::HashMap<i64, Entry>>,
    requests: std::sync::Mutex<std::collections::HashMap<u64, Pending>>,
    direct_key: std::sync::Mutex<Option<String>>,
}
// An aid switch can deliver samples before the AudioFormat notification.
// Use the same safe intersection during preload and subsequent live updates.
fn sound_rate(h: Handle, loaded: bool) -> u32 {
    let decoded = loaded
        .then(|| number(h, "audio-params/samplerate"))
        .flatten()
        .and_then(|v| u32::try_from(v).ok())
        .filter(|&v| v > 0);
    let mut lowest = decoded;
    for i in 0..number(h, "track-list/count").unwrap_or_default() {
        let key = |name: &str| format!("track-list/{i}/{name}");
        if property(h, &key("type")).as_deref() != Some("audio") {
            continue;
        }
        let rate = number(h, &key("demux-samplerate"))
            .and_then(|v| u32::try_from(v).ok())
            .filter(|&v| v > 0)
            .or_else(|| decoded.filter(|_| property(h, &key("selected")).as_deref() == Some("yes")))
            .unwrap_or(16_000); // Unknown track: exclude 8 and 16 kHz.
        lowest = Some(lowest.unwrap_or(rate).min(rate));
    }
    lowest.unwrap_or_default()
}

impl Commands {
    fn filters(&self, h: Handle, eq: &str, extract: bool, local: bool) -> Result<(), String> {
        let mut slot = self.reader.lock().unwrap();
        if self.closing.load(Relaxed) {
            return Err("closing".into());
        }
        slot.take();
        let mut chain = String::new();
        let mut reader = None;
        if extract {
            let r = viz::Reader::new(h)?;
            chain = viz::graph(r.generation);
            if !eq.is_empty() {
                chain.push(',');
            }
            reader = Some(r);
        }
        chain.push_str(eq);
        let af = cstring(&chain)?;
        let key = if local {
            c"file-local-options/af"
        } else {
            c"af"
        };
        check(unsafe { mpv_set_property_string(h, key.as_ptr(), af.as_ptr()) })?;
        *slot = reader;
        Ok(())
    }

    fn preload_sound(&self, h: Handle, music: bool) {
        self.prepared.lock().unwrap().take();
        let Some((mut fx, mode)) = self.sound.lock().unwrap().clone() else {
            return;
        };
        fx.rate = sound_rate(h, false);
        if fx.rate == 0 {
            return;
        }
        fx.replay_db = match mode {
            1 => get(h, c"metadata/by-key/REPLAYGAIN_TRACK_GAIN")
                .or_else(|| get(h, c"metadata/by-key/replaygain_track_gain")),
            2 => get(h, c"metadata/by-key/REPLAYGAIN_ALBUM_GAIN")
                .or_else(|| get(h, c"metadata/by-key/replaygain_album_gain")),
            _ => None,
        }
        .as_deref()
        .map(crate::audio::tag_gain)
        .unwrap_or_default();
        let graph = fx.graph();
        let extract = music && self.reader.lock().unwrap().is_some();
        let eq = graph.replace("REV", "0");
        if self.filters(h, &eq, extract, true).is_ok()
            || extract && self.filters(h, &eq, false, true).is_ok()
        {
            *self.prepared.lock().unwrap() = Some(graph);
        }
    }
    fn loaded_key(&self, s: &Snapshot, status: Option<&stream::Status>) -> Option<String> {
        if s.path
            .as_deref()
            .is_some_and(|v| v.starts_with("allplay://"))
        {
            status.and_then(|v| v.fingerprint.get()).cloned()
        } else {
            self.direct_key.lock().unwrap().clone()
        }
    }
    fn identify(&self, s: &mut Snapshot) {
        let entries = self.entries.lock().unwrap();
        let entry = entries.get(&s.entry);
        s.tag = entry.map_or(0, |v| v.tag);
        s.path = entry.and_then(|v| v.path.clone());
        s.child = entry.is_some_and(|v| v.child);
    }

    fn redirect(&self, h: Handle, end: &EndFile) {
        let mut entries = self.entries.lock().unwrap();
        let Some(parent) = entries.remove(&end.entry_id) else {
            return;
        };
        // A nested list may already have expanded and disappeared by the time we
        // consume this END. Bind every child before looking up optional paths.
        for offset in 0..end.num_entries {
            entries.insert(
                end.insert_id + i64::from(offset),
                Entry {
                    tag: parent.tag,
                    path: None,
                    child: true,
                },
            );
        }
        if let Some(list) = Playlist::read(h) {
            for item in list.entries() {
                let Some(id) = item.integer(c"id") else {
                    continue;
                };
                if let Some(entry) = entries.get_mut(&id).filter(|v| v.child && v.path.is_none()) {
                    if let Some(path) = item.field(c"filename").filter(|v| v.format == STRING) {
                        entry.path = Some(
                            unsafe { CStr::from_ptr(path.value.string) }
                                .to_string_lossy()
                                .into_owned(),
                        );
                    }
                }
            }
        }
    }
}

fn property(h: Handle, name: &str) -> Option<String> {
    get(h, &CString::new(name).ok()?)
}
fn number(h: Handle, name: &str) -> Option<i64> {
    property(h, name)?.parse().ok()
}

impl Subtitle {
    fn finish(&self, h: Handle, error: i32) -> i32 {
        if error < 0 || current(h) == Some(self.entry) {
            return error;
        }
        // sub-add has no result ID. Android gives each request its own allplay:// URL.
        let now = current(h);
        for i in 0..number(h, "track-list/count").unwrap_or(0) {
            let key = |field: &str| property(h, &format!("track-list/{i}/{field}"));
            if key("type").as_deref() != Some("sub")
                || key("external").as_deref() != Some("yes")
                || key("external-filename").as_deref() != Some(self.url.as_str())
            {
                continue;
            }
            if let Some(id) = key("id").and_then(|v| CString::new(v).ok()) {
                if now.is_some()
                    && current(h) == now
                    && key("external-filename").as_deref() == Some(self.url.as_str())
                {
                    let args = [c"sub-remove".as_ptr(), id.as_ptr(), ptr::null()];
                    if let Err(e) = check(unsafe { mpv_command(h, args.as_ptr()) }) {
                        eprintln!("stale sub-remove: {e}");
                    }
                }
            }
            break;
        }
        -1
    }
}

pub struct Engine {
    commands: Arc<Commands>,
    handle: Handle,
    // Stable address for the callback's (fat) closure pointer.
    opener: Box<stream::Registry>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
    hook_thread: Option<JoinHandle<()>>,
}

// libmpv client calls are thread safe. Only the dedicated worker waits for events.
// Drop has exclusive ownership and joins it before freeing the handle.
unsafe impl Send for Engine {}
unsafe impl Sync for Engine {}

pub fn error_text(code: i32) -> String {
    unsafe {
        CStr::from_ptr(mpv_error_string(code))
            .to_string_lossy()
            .into_owned()
    }
}

fn check(code: i32) -> Result<(), String> {
    if code < 0 {
        Err(error_text(code))
    } else {
        Ok(())
    }
}

impl Engine {
    /// notify runs on the waiter and must not drop the last Engine reference.
    pub fn new(
        options: &[(&str, &str)],
        opener: stream::Opener,
        notify: impl FnMut(Event, &Snapshot) + Send + 'static,
    ) -> Result<Self, String> {
        Self::with_epoch(options, move |id, _| opener(id), notify)
    }

    pub(crate) fn with_epoch(
        options: &[(&str, &str)],
        opener: impl Fn(u64, u64) -> Option<(std::fs::File, bool)> + Send + Sync + 'static,
        notify: impl FnMut(Event, &Snapshot) + Send + 'static,
    ) -> Result<Self, String> {
        let h = unsafe { mpv_create() };
        if h.is_null() {
            return Err("mpv_create".into());
        }
        let mut engine = Self {
            commands: Arc::default(),
            handle: h,
            opener: Box::new(stream::Registry {
                opener: Arc::new(opener),
                control: Arc::new(stream::Control::default()),
            }),
            stop: Arc::new(AtomicBool::new(false)),
            thread: None,
            hook_thread: None,
        };
        for &(k, v) in options {
            if let Err(e) = engine.option(k, v) {
                if matches!(k, "vo" | "force-window" | "gpu-context" | "config") {
                    return Err(format!("{k}: {e}"));
                }
                // Optional playback settings vary across libmpv builds.
                eprintln!("mpv option {k}: {e}");
            }
        }
        unsafe {
            check(mpv_initialize(h))?;
            check(mpv_stream_cb_add_ro(
                h,
                c"allplay".as_ptr(),
                ptr::from_mut(&mut *engine.opener).cast(),
                stream::open,
            ))?;
            for (id, &(name, format)) in PROPERTIES.iter().enumerate() {
                check(mpv_observe_property(h, id as u64, name.as_ptr(), format))?;
            }
        }
        let hook = unsafe { mpv_create_client(h, c"allplay_hooks".as_ptr()) };
        if hook.is_null() {
            return Err("mpv_create_client".into());
        }
        let client = HookClient(hook);
        #[cfg(target_os = "android")]
        check(unsafe { mpv_request_log_messages(h, c"error".as_ptr()) })?;
        check(unsafe { mpv_hook_add(hook, 0, c"on_preloaded".as_ptr(), 0) })?;
        let commands = engine.commands.clone();
        engine.hook_thread = Some(
            thread::Builder::new()
                .name("allplay-hooks".into())
                .spawn(move || client.run(commands))
                .map_err(|e| e.to_string())?,
        );
        let stop = engine.stop.clone();
        let address = h as usize;
        let control = engine.opener.control.clone();
        let commands = engine.commands.clone();
        let mut notify = notify;
        engine.thread = Some(
            thread::Builder::new()
                .name("allplay-events".into())
                .spawn(move || {
                    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                        events(address as Handle, stop, &control, &commands, &mut notify)
                    }));
                    if result.is_err() {
                        notify(Event::Fatal, &Snapshot::default());
                    }
                })
                .map_err(|e| e.to_string())?,
        );
        Ok(engine)
    }
    pub fn next_sound(&self, sound: crate::audio::Sound, mode: i32) {
        *self.commands.sound.lock().unwrap() = Some((sound, mode));
    }
    pub fn sound_rate(&self) -> u32 {
        sound_rate(self.handle, true)
    }
    pub fn audio_filters(&self, eq: &str, extract: bool) -> Result<(), String> {
        self.commands.filters(self.handle, eq, extract, false)
    }
    pub fn adopt_sound(&self, graph: &str, extract: bool) -> bool {
        self.commands.prepared.lock().unwrap().take().as_deref() == Some(graph)
            && self.commands.reader.lock().unwrap().is_some() == extract
    }
    pub fn signal_input(&self) -> Option<viz::Input> {
        self.commands
            .reader
            .lock()
            .unwrap()
            .as_ref()
            .map(viz::Reader::input)
    }
    pub fn signal_count(&self) -> u64 {
        self.commands
            .reader
            .lock()
            .unwrap()
            .as_ref()
            .map_or(0, viz::Reader::count)
    }
    pub fn signal_rows(&self) -> Vec<viz::signals::Row> {
        self.commands
            .reader
            .lock()
            .unwrap()
            .as_ref()
            .map(viz::Reader::drain)
            .unwrap_or_default()
    }

    pub fn option(&self, name: &str, value: &str) -> Result<(), String> {
        let (k, v) = (cstring(name)?, cstring(value)?);
        check(unsafe { mpv_set_option_string(self.handle, k.as_ptr(), v.as_ptr()) })
    }
    pub fn set(&self, name: &str, value: &str) -> Result<(), String> {
        let (k, v) = (cstring(name)?, cstring(value)?);
        let suspension = name == "file-local-options/vid" && value == "no";
        if suspension {
            self.commands
                .suspended_video
                .store(self.opener.control.active.load(Relaxed), Relaxed);
        }
        let result = check(unsafe { mpv_set_property_string(self.handle, k.as_ptr(), v.as_ptr()) });
        if suspension && result.is_err() {
            self.commands.suspended_video.store(0, Relaxed);
        }
        result
    }
    /// Single mpv NODE read for the playlist dialog. Child paths belong to
    /// the expanded playlist, not the URI that opened the parent.
    pub fn playlist_snapshot(&self) -> Vec<(i64, u64, String)> {
        let entries = self.commands.entries.lock().unwrap();
        let Some(list) = Playlist::read(self.handle) else {
            return Vec::new();
        };
        list.entries()
            .iter()
            .filter_map(|row| {
                let id = row.integer(c"id")?;
                let tag = entries.get(&id).filter(|e| !e.child).map_or(0, |e| e.tag);
                let path = row
                    .field(c"filename")
                    .filter(|n| n.format == STRING)
                    .map(|n| {
                        unsafe { CStr::from_ptr(n.value.string) }
                            .to_string_lossy()
                            .into_owned()
                    })
                    .unwrap_or_default();
                Some((id, tag, path))
            })
            .collect()
    }

    pub fn get(&self, name: &str) -> Option<String> {
        get(self.handle, &CString::new(name).ok()?)
    }
    /// Read related clocks in one player-core dispatch. Separate synchronous
    /// property calls each contend with the same busy decoder.
    pub fn video_properties(&self) -> Option<std::collections::HashMap<&'static str, String>> {
        const KEYS: &[&str] = &[
            "pause",
            "paused-for-cache",
            "eof-reached",
            "seeking",
            "time-pos",
            "audio-pts",
            "aid",
            "demuxer-cache-duration",
            "demuxer-cache-time",
            "demuxer-cache-idle",
            "speed",
            "frame-drop-count",
            "decoder-frame-drop-count",
            "current-vo",
            "vid",
            "hwdec-current",
            "container-fps",
            "current-tracks/video/codec-profile",
            "video-dec-params/pixelformat",
            "sid",
            "secondary-sid",
            "seekable",
        ];
        static FORMAT: std::sync::OnceLock<CString> = std::sync::OnceLock::new();
        let format = FORMAT.get_or_init(|| {
            CString::new(
                KEYS.iter()
                    .map(|k| format!("${{={k}:}}"))
                    .collect::<Vec<_>>()
                    .join("|"),
            )
            .unwrap()
        });
        let args = [c"expand-text".as_ptr(), format.as_ptr(), ptr::null()];
        let mut raw = std::mem::MaybeUninit::<Node>::uninit();
        unsafe {
            if mpv_command_ret(self.handle, args.as_ptr(), raw.as_mut_ptr()) < 0 {
                return None;
            }
            let mut node = raw.assume_init();
            let text = if node.format == STRING && !node.value.string.is_null() {
                Some(
                    CStr::from_ptr(node.value.string)
                        .to_string_lossy()
                        .into_owned(),
                )
            } else {
                None
            };
            mpv_free_node_contents(&mut node);
            let text = text?;
            if text.split('|').count() != KEYS.len() {
                return None;
            }
            Some(
                KEYS.iter()
                    .copied()
                    .zip(text.split('|'))
                    .filter(|(_, v)| !v.is_empty())
                    .map(|(k, v)| (k, v.to_owned()))
                    .collect(),
            )
        }
    }

    pub fn cancel_io(&self) -> u64 {
        let epoch = self.opener.control.cancel();
        for &id in self.commands.requests.lock().unwrap().keys() {
            unsafe { mpv_abort_async_command(self.handle, id) };
        }
        epoch
    }

    pub fn command(&self, args: &[&str]) -> Result<(), String> {
        self.tagged(0, args)
    }

    pub fn position_for(&self, attempt: u64, entry: i64) -> i32 {
        playing(self.handle)
            .filter(|(_, id)| *id == entry && self.opener.control.active.load(Relaxed) == attempt)
            .map_or(-1, |(pos, _)| pos)
    }
    pub fn is_current(&self, attempt: u64, entry: i64) -> bool {
        self.opener.control.active.load(Relaxed) == attempt && current(self.handle) == Some(entry)
    }
    pub fn select_sub(&self, attempt: u64, entry: i64, secondary: bool, id: &str) -> bool {
        let valid = || self.is_current(attempt, entry);
        if !valid() {
            return false;
        }
        if id != "no" {
            let found = (0..number(self.handle, "track-list/count").unwrap_or(0)).any(|i| {
                let field = |key: &str| property(self.handle, &format!("track-list/{i}/{key}"));
                field("type").as_deref() == Some("sub")
                    && field("id").as_deref() == Some(id)
                    && (!secondary
                        || matches!(
                            field("codec").as_deref(),
                            Some(
                                "subrip"
                                    | "srt"
                                    | "ass"
                                    | "ssa"
                                    | "webvtt"
                                    | "mov_text"
                                    | "text"
                                    | "microdvd"
                                    | "sami"
                                    | "ttml"
                            )
                        ))
            });
            if !found {
                return false;
            }
        }
        let key = if secondary { "secondary-sid" } else { "sid" };
        valid() && self.set(key, id).is_ok() && self.get(key).as_deref() == Some(id)
    }

    pub fn subtitle_job(&self, attempt: u64, entry: i64) -> subs::Job {
        subs::Job {
            registry: self.opener.as_ref().clone(),
            attempt,
            entry,
            encoding: String::new(),
            fps: self
                .get("container-fps")
                .and_then(|v| v.parse().ok())
                .unwrap_or_default(),
        }
    }

    pub fn attach(&self, tag: u64, mut ready: subs::Prepared) -> Result<(), i32> {
        let job = &ready.job;
        if !Arc::ptr_eq(&job.registry.control, &self.opener.control) || !job.valid() {
            return Err(subs::CHANGED);
        }
        let mut pending = Pending {
            cache: ready.cache.take(),
            tracks: vec![],
            remaining: 0,
            result: if ready.replaced { subs::REPLACED } else { 0 },
            attempt: Some(job.attempt),
        };
        let mut requests = self.commands.requests.lock().unwrap();
        if requests.contains_key(&tag) {
            return Err(-1);
        }
        for file in ready.files {
            let result =
                self.submit_track(tag, job.entry, file, job.encoding.is_empty(), &mut pending);
            if let Err(e) = result {
                if pending.remaining == 0 {
                    return Err(e);
                }
                pending.result = e;
                break;
            }
        }
        requests.insert(tag, pending);
        Ok(())
    }

    fn submit_track(
        &self,
        tag: u64,
        entry: i64,
        file: subs::Attachment,
        select: bool,
        request: &mut Pending,
    ) -> Result<(), i32> {
        let filename = cstring(&file.url).map_err(|_| -1)?;
        let title = cstring(&file.title).map_err(|_| -1)?;
        let lang = cstring(&file.lang).map_err(|_| -1)?;
        let mode = if select && request.remaining == 0 {
            c"select"
        } else {
            c"auto"
        };
        let args = [
            c"sub-add".as_ptr(),
            filename.as_ptr(),
            mode.as_ptr(),
            title.as_ptr(),
            lang.as_ptr(),
            ptr::null(),
        ];
        let control = &self.opener.control;
        if current(self.handle) != Some(entry) {
            return Err(subs::CHANGED);
        }
        {
            let mut resources = control.subtitles.lock().unwrap();
            if request
                .attempt
                .is_some_and(|id| control.active.load(Relaxed) != id)
            {
                return Err(subs::CHANGED);
            }
            if let Some(data) = file.data {
                resources.memory.insert(file.url.clone(), data);
            }
        }
        if let Err(e) = check(unsafe { mpv_command_async(self.handle, tag, args.as_ptr()) }) {
            control.subtitles.lock().unwrap().memory.remove(&file.url);
            eprintln!("sub-add: {e}");
            return Err(-1);
        }
        request.tracks.push(Subtitle {
            entry,
            url: file.url,
        });
        request.remaining += 1;
        Ok(())
    }
    pub fn subtitle(&self, tag: u64, entry: i64, url: &str) -> Result<(), String> {
        let filename = cstring(url)?;
        let args = [
            c"sub-add".as_ptr(),
            filename.as_ptr(),
            c"select".as_ptr(),
            ptr::null(),
        ];
        let mut requests = self.commands.requests.lock().unwrap();
        if requests.contains_key(&tag) {
            return Err("duplicate request".into());
        }
        if current(self.handle) != Some(entry) {
            return Err("subtitle target changed".into());
        }
        check(unsafe { mpv_command_async(self.handle, tag, args.as_ptr()) })?;
        requests.insert(
            tag,
            Pending {
                cache: None,
                tracks: vec![Subtitle {
                    entry,
                    url: url.to_owned(),
                }],
                remaining: 1,
                result: 0,
                attempt: None,
            },
        );
        Ok(())
    }

    pub fn tagged(&self, tag: u64, args: &[&str]) -> Result<(), String> {
        let Some(&name) = args.first() else {
            return Err("empty command".into());
        };
        let strings = args
            .iter()
            .map(|s| cstring(s))
            .collect::<Result<Vec<_>, _>>()?;
        let mut argv: Vec<_> = strings.iter().map(|s| s.as_ptr()).collect();
        argv.push(ptr::null());
        if name == "sub-add" {
            return Err("subtitle requires a target entry".into());
        }
        if name != "loadfile" {
            if name == "stop" {
                if args.len() != 1 {
                    return Err("unexpected stop argument".into());
                }
                self.cancel_io();
            }
            return check(unsafe { mpv_command(self.handle, argv.as_ptr()) });
        }
        let url = args.get(1).filter(|v| !v.is_empty()).ok_or("missing URL")?;
        if args.len() > 5
            || args
                .get(3)
                .is_some_and(|index| index.parse::<i32>().is_err())
        {
            return Err("invalid loadfile arguments".into());
        }
        let replace = args.get(2).is_none_or(|v| *v == "replace");
        // The waiter cannot consume START until the returned id has been bound.
        let mut entries = self.commands.entries.lock().unwrap();
        if replace {
            self.cancel_io();
            self.opener.control.clear();
        }
        let mut result = std::mem::MaybeUninit::<Node>::uninit();
        unsafe {
            check(mpv_command_ret(
                self.handle,
                argv.as_ptr(),
                result.as_mut_ptr(),
            ))?;
            let mut node = result.assume_init();
            let id = node.integer(c"playlist_entry_id");
            mpv_free_node_contents(&mut node);
            let id = id.ok_or("loadfile missing playlist_entry_id")?;
            if replace {
                entries.clear();
            }
            entries.insert(
                id,
                Entry {
                    tag,
                    path: Some((*url).to_owned()),
                    child: false,
                },
            );
        }
        Ok(())
    }
    #[cfg(target_os = "android")]
    pub(crate) fn window(&self, mut wid: i64) -> Result<(), String> {
        check(unsafe {
            mpv_set_option(
                self.handle,
                c"wid".as_ptr(),
                INT64,
                ptr::from_mut(&mut wid).cast(),
            )
        })
    }
}

impl Node {
    // mpv owns each key and value for the lifetime of the enclosing node.
    fn field(&self, key: &CStr) -> Option<&Node> {
        if self.format != NODE_MAP {
            return None;
        }
        unsafe {
            let map = self.value.list.as_ref()?;
            for i in 0..map.num as usize {
                if CStr::from_ptr(*map.keys.add(i)) == key {
                    return Some(&*map.values.add(i));
                }
            }
        }
        None
    }

    fn integer(&self, key: &CStr) -> Option<i64> {
        let v = self.field(key)?;
        if v.format != INT64 {
            return None;
        }
        Some(unsafe { v.value.integer })
    }
}

struct Playlist(Node);
impl Drop for Playlist {
    fn drop(&mut self) {
        unsafe { mpv_free_node_contents(&mut self.0) }
    }
}

impl Playlist {
    fn read(h: Handle) -> Option<Self> {
        let mut node = std::mem::MaybeUninit::<Node>::uninit();
        unsafe {
            if mpv_get_property(h, c"playlist".as_ptr(), NODE, node.as_mut_ptr().cast()) < 0 {
                return None;
            }
            Some(Self(node.assume_init()))
        }
    }

    fn entries(&self) -> &[Node] {
        if self.0.format != NODE_ARRAY {
            return &[];
        }
        unsafe {
            let Some(list) = self.0.value.list.as_ref().filter(|l| l.num > 0) else {
                return &[];
            };
            std::slice::from_raw_parts(list.values, list.num as usize)
        }
    }
}

fn cstring(s: &str) -> Result<CString, String> {
    CString::new(s).map_err(|e| e.to_string())
}

impl Drop for Engine {
    fn drop(&mut self) {
        self.cancel_io();
        self.stop.store(true, Relaxed);
        if let Some(t) = self.thread.take() {
            unsafe { mpv_wakeup(self.handle) };
            let _ = t.join();
        }
        self.commands.closing.store(true, Relaxed);
        self.commands
            .reader
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        // Keep the hook waiter running until mpv sends it SHUTDOWN.
        unsafe { mpv_terminate_destroy(self.handle) };
        // A cancelled provider may still own a Registry clone.
        self.opener.control.retire();
        if let Some(t) = self.hook_thread.take() {
            let _ = t.join();
        }
    }
}

fn playing(h: Handle) -> Option<(i32, i64)> {
    let list = Playlist::read(h)?;
    let mut found = None;
    for (i, entry) in list.entries().iter().enumerate() {
        if entry
            .field(c"playing")
            .is_some_and(|v| v.format == FLAG && unsafe { v.value.flag != 0 })
        {
            if found.is_some() {
                return None;
            }
            found = Some((i as i32, entry.integer(c"id")?));
        }
    }
    found
}

// A missing snapshot cannot disprove FILE_LOADED. Only a positively
// identified different playing entry can invalidate the event.
fn matches_loaded(h: Handle, s: &mut Snapshot) -> bool {
    for retry in 0..3 {
        if retry != 0 {
            thread::sleep(Duration::from_millis(1));
        }
        if let Some((pos, id)) = playing(h) {
            if id != s.entry {
                return false;
            }
            s.pos = pos;
            break;
        }
    }
    true
}

fn current(h: Handle) -> Option<i64> {
    playing(h).map(|(_, id)| id)
}

fn events(
    h: Handle,
    stop: Arc<AtomicBool>,
    control: &stream::Control,
    commands: &Commands,
    notify: &mut impl FnMut(Event, &Snapshot),
) {
    let mut status: Option<Arc<stream::Status>> = None;
    let mut idle = false;
    let mut reported = false;
    let mut seeking = false;
    let mut s = Snapshot {
        speed: 1.,
        pos: -1,
        ..Default::default()
    };
    let mut recheck = None;
    let mut tick = None;
    let mut next_tick = Instant::now();
    while !stop.load(Relaxed) {
        let now = Instant::now();
        if !reported
            && status
                .as_ref()
                .is_some_and(|v| !control.interrupted(v) && v.failed.load(Relaxed))
        {
            s.eof = false;
            s.read_error = true;
            reported = true;
            notify(Event::Failed, &s);
        }
        if recheck.is_some_and(|t| now >= t) {
            recheck = None;
            if current(h) != Some(s.entry) {
                continue;
            }
            let previous = s.audio;
            s.classify(h, commands);
            if previous != s.audio {
                notify(Event::Reclassified, &s);
            }
        }
        if tick.is_some_and(|t| now >= t) {
            tick = None;
            next_tick = now + Duration::from_millis(250);
            notify(Event::Tick, &s);
        }
        let timeout = tick
            .into_iter()
            .chain(recheck)
            .min()
            .map_or(-1., |t: Instant| {
                t.saturating_duration_since(Instant::now()).as_secs_f64()
            });
        let e = unsafe { &*mpv_wait_event(h, timeout) };
        match e.id {
            SHUTDOWN => {
                if !stop.load(Relaxed) {
                    notify(Event::Fatal, &s);
                }
                break;
            }
            5 => {
                let request = {
                    let mut pending = commands.requests.lock().unwrap();
                    if let Some(group) = pending.get_mut(&e.userdata) {
                        if e.error < 0 {
                            group.result = e.error;
                        }
                        group.remaining -= 1;
                        if group.remaining != 0 {
                            continue;
                        }
                    }
                    pending.remove(&e.userdata)
                };
                let mut error = e.error;
                if let Some(group) = request {
                    error = group.result;
                    for track in group.tracks {
                        control.subtitles.lock().unwrap().memory.remove(&track.url);
                        if group.attempt.is_some() {
                            control.forget(&track.url);
                        }
                        if track.finish(h, 0) < 0 {
                            error = subs::CHANGED;
                        }
                    }
                    let mut resources = control.subtitles.lock().unwrap();
                    if group
                        .attempt
                        .is_some_and(|a| control.active.load(Relaxed) != a)
                    {
                        error = subs::CHANGED;
                    } else if error >= 0 {
                        if let Some(pair) = group.cache {
                            resources.cache.push(pair);
                        }
                    }
                }
                notify(
                    Event::Reply {
                        id: e.userdata,
                        error,
                    },
                    &s,
                );
            }
            6 => {
                control.retire();
                s.fingerprint = None;
                s.attempt += 1;
                s.cancelled = false;
                s.cover = false;
                s.entry = unsafe { *e.data.cast::<i64>() };
                commands.identify(&mut s);
                s.pos = playing(h)
                    .filter(|(_, id)| *id == s.entry)
                    .map_or(-1, |(pos, _)| pos);
                idle = false;
                s.paused = get(h, c"pause").as_deref() == Some("yes");
                s.count = number(h, "playlist-count").unwrap_or(0) as i32;
                s.loaded = false;
                s.seekable = false;
                s.read_error = false;
                s.eof = false;
                s.time = 0.;
                s.duration = 0.;
                tick = None;
                recheck = None;
                reported = false;
                status = None;
                notify(Event::Started, &s);
            }
            24 => {
                // Overflow loses one-shot events. Refresh live properties without inferring EOF.
                let previous = s.time_fallback(seeking);
                seeking = false;
                tick = None;
                recheck = None;
                s.attempt += 1;
                s.cancelled = false;
                idle = false;
                (s.pos, s.entry) = playing(h).unwrap_or((-1, 0));
                commands.identify(&mut s);
                status = s.path.as_deref().and_then(|url| control.status(url));
                s.read_error = status.as_ref().is_some_and(|v| v.failed.load(Relaxed));
                reported = false;
                s.seekable = get(h, c"seekable").as_deref() == Some("yes")
                    && !status.as_ref().is_some_and(|v| v.pipe.load(Relaxed));
                s.loaded = get(h, c"file-format").is_some();
                s.update_time(get(h, c"time-pos").and_then(|x| x.parse().ok()), previous);
                s.paused = get(h, c"pause").as_deref() == Some("yes");
                s.buffering = get(h, c"paused-for-cache").as_deref() == Some("yes");
                s.eof = false;
                s.duration = get(h, c"duration")
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0.);
                s.speed = get(h, c"speed").and_then(|v| v.parse().ok()).unwrap_or(1.);
                s.count = get(h, c"playlist-count")
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0);
                s.title = get(h, c"media-title");
                s.hwdec = get(h, c"hwdec-current");
                s.classify(h, commands);
                s.fingerprint = commands.loaded_key(&s, status.as_deref());
                if current(h).unwrap_or_default() == s.entry {
                    control
                        .active
                        .store(if s.loaded { s.attempt } else { 0 }, Relaxed);
                    notify(Event::Resync, &s);
                }
            }
            PROPERTY_CHANGE => {
                let prop = unsafe { &*e.data.cast::<Property>() };
                if e.userdata == 13 {
                    if !idle
                        && s.attempt > 0
                        && prop.format == FLAG
                        && !prop.data.is_null()
                        && unsafe { *prop.data.cast::<i32>() } != 0
                        && get(h, c"idle-active").as_deref() == Some("yes")
                    {
                        idle = true;
                        tick = None;
                        recheck = None;
                        status = None;
                        s.paused = true;
                        s.loaded = false;
                        s.seekable = false;
                        s.buffering = false;
                        s.eof = false;
                        s.time = 0.;
                        s.duration = 0.;
                        let list = Playlist::read(h);
                        let items = list.as_ref().map_or(&[][..], Playlist::entries);
                        s.count = items.len() as i32;
                        s.pos = items
                            .iter()
                            .position(|v| v.integer(c"id") == Some(s.entry))
                            .map_or(-1, |i| i as i32);
                        notify(Event::Idle, &s);
                    }
                    continue;
                }
                if idle {
                    continue;
                }
                unsafe { s.update(e.userdata as usize, prop, seeking) }
                if s.eof
                    && (s.read_error || status.as_ref().is_some_and(|v| v.failed.load(Relaxed)))
                {
                    s.eof = false;
                }
                if e.userdata >= 10 || e.userdata == 7 {
                    notify(Event::Output, &s);
                } else if e.userdata == 0 {
                    tick = Some(next_tick);
                } else {
                    notify(Event::State, &s);
                }
            }
            18 if s.loaded => notify(Event::AudioFormat, &s),
            #[cfg(target_os = "android")]
            LOG_MESSAGE if s.attempt > 0 => {
                commands.decoder_error(&s, unsafe { &*e.data.cast::<LogMessage>() })
            }
            20 => {
                seeking = s.loaded;
                #[cfg(target_os = "android")]
                if seeking {
                    commands.video_seek(s.entry);
                }
            }
            21 if seeking => {
                // MPV_EVENT_PLAYBACK_RESTART
                seeking = false;
                if s.loaded && current(h) == Some(s.entry) {
                    if let Some(pos) = get(h, c"time-pos").and_then(|v| v.parse().ok()) {
                        s.time = pos;
                        tick = None;
                        notify(Event::Seeked, &s);
                    }
                }
            }
            FILE_LOADED => {
                if !matches_loaded(h, &mut s) {
                    continue;
                }
                status = s.path.as_deref().and_then(|url| control.status(url));
                s.seekable = get(h, c"seekable").as_deref() == Some("yes")
                    && !status.as_ref().is_some_and(|v| v.pipe.load(Relaxed));
                s.classify(h, commands);
                s.duration = get(h, c"duration")
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0.);
                s.eof = false;
                if !matches_loaded(h, &mut s) {
                    continue;
                }
                s.loaded = true;
                s.fingerprint = commands.loaded_key(&s, status.as_deref());
                control.active.store(s.attempt, Relaxed);
                notify(Event::Loaded, &s);
                recheck = Some(Instant::now() + Duration::from_millis(300));
            }
            END_FILE => {
                control.retire();
                seeking = false;
                recheck = None;
                tick = None;
                let end = unsafe { &*e.data.cast::<EndFile>() };
                s.loaded = false;
                s.entry = end.entry_id;
                if end.reason == 5 && end.num_entries > 0 {
                    commands.redirect(h, end);
                    s.inserted = end.num_entries;
                    s.count = number(h, "playlist-count").unwrap_or(0) as i32;
                }
                if status.is_none() {
                    status = s.path.as_deref().and_then(|url| control.status(url));
                }
                // An open can be interrupted before its START reaches the UI.
                s.cancelled = status.as_ref().is_some_and(|v| control.interrupted(v));
                if status.take().is_some_and(|v| v.failed.load(Relaxed)) && !s.cancelled {
                    s.eof = false;
                    s.read_error = true;
                    if !reported && matches!(end.reason, 0 | 4) {
                        notify(Event::Failed, &s);
                    }
                }
                // mpv reports header-only playlists as successful redirects, even in a loop.
                let event = if end.reason == 5 && end.num_entries == 0 {
                    Event::End {
                        reason: 4,
                        error: -16,
                    } // MPV_ERROR_NOTHING_TO_PLAY
                } else {
                    Event::End {
                        reason: end.reason,
                        error: end.error,
                    }
                };
                notify(event, &s);
                s.inserted = 0;
                s.time = 0.;
                s.duration = 0.;
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_time_during_pause_and_resume() {
        let mut s = Snapshot {
            loaded: true,
            attempt: 3,
            entry: 7,
            time: 15.352,
            ..Default::default()
        };
        let mut prop = Property {
            name: c"time-pos".as_ptr(),
            format: 0,
            data: ptr::null_mut(),
        };
        for paused in [true, false] {
            s.paused = paused;
            unsafe { s.update(0, &prop, false) };
            assert_eq!(s.time, 15.352);
        }
        // A missing property during a seek must not restore the old position.
        unsafe { s.update(0, &prop, true) };
        assert_eq!(s.time, 0.);
        let mut zero = 0.0_f64;
        prop.format = DOUBLE;
        prop.data = ptr::from_mut(&mut zero).cast();
        for eof in [false, true] {
            s.time = 50.;
            s.eof = eof;
            unsafe { s.update(0, &prop, false) };
            assert_eq!(s.time, 0.);
        }
    }

    #[test]
    fn resync_only_keeps_time_for_same_loaded_entry() {
        for (entry, loaded, seeking, expected) in [
            (7, true, false, 15.352),
            (8, true, false, 0.),
            (0, true, false, 0.),
            (7, false, false, 0.),
            (7, true, true, 0.),
        ] {
            let mut s = Snapshot {
                entry: 7,
                loaded: true,
                time: 15.352,
                ..Default::default()
            };
            let old = s.time_fallback(seeking);
            s.attempt += 1;
            s.entry = entry;
            s.loaded = loaded;
            s.update_time(None, old);
            assert_eq!(s.time, expected);
            s.update_time(Some(0.), old);
            assert_eq!(s.time, 0.);
        }
        // START, Idle and END clear loaded before another sample can arrive.
        let s = Snapshot {
            entry: 7,
            time: 15.352,
            ..Default::default()
        };
        assert!(s.time_fallback(false).is_none());
    }

    #[test]
    fn shuffle_during_load() {
        use std::sync::mpsc::channel;
        let (tx, rx) = channel();
        let p = Engine::new(
            &[
                ("config", "no"),
                ("vo", "null"),
                ("ao", "null"),
                ("pause", "yes"),
            ],
            Box::new(|_| None),
            move |e, s| {
                if matches!(e, Event::Started | Event::Loaded) {
                    let _ = tx.send((e, s.attempt, s.entry, s.tag));
                }
            },
        )
        .unwrap();
        let next = || rx.recv_timeout(Duration::from_secs(2)).unwrap();
        for tag in 1..=500 {
            p.tagged(
                tag,
                &[
                    "loadfile",
                    "tests/media/plain.mp3",
                    if tag == 1 { "replace" } else { "append" },
                ],
            )
            .unwrap();
            if tag == 1 {
                assert_eq!(next(), (Event::Started, 1, 1, 1));
                assert_eq!(next(), (Event::Loaded, 1, 1, 1));
            }
        }
        assert_eq!(Playlist::read(p.handle).unwrap().entries().len(), 500);
        let mut samples = Vec::new();
        for _ in 0..100 {
            let t = Instant::now();
            assert_eq!(playing(p.handle), Some((0, 1)));
            samples.push(t.elapsed());
        }
        samples.sort();
        println!(
            "500 entries, 100 snapshots including lookup and free: median={:?} p95={:?} mean={:?}",
            samples[49],
            samples[94],
            samples.iter().sum::<Duration>() / 100
        );

        for attempt in 2..=101 {
            let pos = if playing(p.handle).unwrap().0 == 0 {
                "1"
            } else {
                "0"
            };
            p.command(&["playlist-play-index", pos]).unwrap();
            let (event, n, entry, tag) = next();
            assert_eq!((event, n, tag), (Event::Started, attempt, entry as u64));
            p.command(&["playlist-shuffle"]).unwrap();
            assert_eq!(next(), (Event::Loaded, attempt, entry, tag));
            assert_eq!(current(p.handle), Some(entry));
        }
        assert!(rx.recv_timeout(Duration::from_millis(100)).is_err());
    }

    #[test]
    fn preloaded_replace_and_drop() {
        check_hook(false);
    }
    #[test]
    fn blocked_fingerprint_replace_and_drop() {
        check_hook(true);
    }
    fn check_hook(block_io: bool) {
        use std::sync::mpsc::channel;
        const LIMIT: Duration = Duration::from_secs(2);
        for replace in [true, false] {
            let (loaded, events) = channel();
            let p = Engine::new(
                &[("config", "no"), ("vo", "null"), ("ao", "null")],
                Box::new(|_| None),
                move |e, s| {
                    if e == Event::Loaded {
                        let _ = loaded.send(s.tag);
                    }
                },
            )
            .unwrap();
            p.tagged(1, &["loadfile", "tests/media/plain.mp3"]).unwrap();
            assert_eq!(events.recv_timeout(LIMIT).unwrap(), 1);
            p.audio_filters("", true).unwrap();
            let (entered, ready) = channel();
            let (release, gate) = channel();
            let injection = if block_io {
                p.next_sound(
                    crate::audio::Sound {
                        rate: 48000,
                        gains: [1; 10],
                        night: true,
                        replay_db: 0.,
                    },
                    1,
                );
                &p.commands.fingerprint_gate
            } else {
                &p.commands.hook_gate
            };
            *injection.lock().unwrap() = Some(Box::new(move || {
                entered.send(()).unwrap();
                gate.recv_timeout(LIMIT).unwrap();
            }));
            p.tagged(
                2,
                &[
                    "loadfile",
                    if block_io {
                        "tests/media/art.mp3"
                    } else {
                        "tests/media/silent.mp4"
                    },
                ],
            )
            .unwrap();
            ready.recv_timeout(LIMIT).unwrap();
            let (done, finished) = channel();
            let start = Instant::now();
            let worker = thread::spawn(move || {
                if replace {
                    p.tagged(3, &["loadfile", "tests/media/plain.mp3"]).unwrap();
                    let next = events.recv_timeout(LIMIT).unwrap();
                    if block_io && next == 2 {
                        assert_eq!(events.recv_timeout(LIMIT).unwrap(), 3);
                    } else {
                        assert_eq!(next, 3);
                    }
                }
                drop(p);
                done.send(()).unwrap();
            });
            if block_io {
                let complete = finished.recv_timeout(Duration::from_millis(1500));
                release.send(()).unwrap();
                complete.unwrap();
            } else {
                thread::sleep(Duration::from_millis(40));
                release.send(()).unwrap();
                finished
                    .recv_timeout(LIMIT.saturating_sub(start.elapsed()))
                    .unwrap();
            }
            worker.join().unwrap();
            println!("pending hook replace={replace} {:?}", start.elapsed());
        }
    }

    #[test]
    fn stale_reply_removes_only_its_external_subtitle() {
        use std::sync::mpsc::channel;

        let sub = std::env::temp_dir().join(format!("allplay-stale-{}.srt", std::process::id()));
        std::fs::write(&sub, "1\n00:00:00,000 --> 00:00:02,000\nprobe\n").unwrap();
        let file = sub.clone();
        let (send, events) = channel();
        let p = Engine::new(
            &[
                ("vo", "null"),
                ("ao", "null"),
                ("pause", "yes"),
                ("sub-auto", "no"),
                ("config", "no"),
            ],
            Box::new(move |_| Some((std::fs::File::open(&file).ok()?, true))),
            move |e, s| {
                if matches!(e, Event::Loaded | Event::Reply { .. }) {
                    let _ = send.send((e, s.entry));
                }
            },
        )
        .unwrap();
        let path = sub.with_extension("wav");
        let mut b = b"RIFF".to_vec();
        b.extend(160036u32.to_le_bytes());
        b.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0\x40\x1f\0\0\x80\x3e\0\0\x02\0\x10\0data");
        b.extend(160000u32.to_le_bytes());
        b.resize(160044, 0);
        std::fs::write(&path, b).unwrap();
        p.command(&["loadfile", path.to_str().unwrap()]).unwrap();
        let next = || events.recv_timeout(Duration::from_secs(2)).unwrap();
        let (loaded, entry) = next();
        assert_eq!(loaded, Event::Loaded);
        for id in [71, 72] {
            p.subtitle(id, entry, &format!("allplay://{id}")).unwrap();
            assert_eq!(next().0, Event::Reply { id, error: 0 });
        }
        // Reproduce the post-submit race with two real external tracks on the new file.
        let stale = Subtitle {
            entry: entry + 1,
            url: "allplay://72".into(),
        };
        assert_eq!(p.get("track-list/count").as_deref(), Some("3"));
        assert!(stale.finish(p.handle, 0) < 0);
        assert_eq!(p.get("track-list/count").as_deref(), Some("2"));
        assert_eq!(
            p.get("track-list/1/external-filename").as_deref(),
            Some("allplay://71")
        );
        drop(p);
        std::fs::remove_file(sub).unwrap();
        std::fs::remove_file(path).unwrap();
    }
    #[test]
    fn teardown() {
        let options = [("vo", "null"), ("ao", "null")];
        for _ in 0..100 {
            assert!(Engine::new(&[("vo", "bad\0option")], Box::new(|_| None), |_, _| {}).is_err());
            let idle = Engine::new(&options, Box::new(|_| None), |_, _| {}).unwrap();
            let rc = unsafe {
                mpv_stream_cb_add_ro(
                    idle.handle,
                    c"allplay".as_ptr(),
                    std::ptr::null_mut(),
                    stream::open,
                )
            };
            assert!(rc < 0);
            drop(idle);
            let busy = Engine::new(&options, Box::new(|_| None), |_, _| {}).unwrap();
            for n in 0..50 {
                busy.set("pause", if n % 2 == 0 { "yes" } else { "no" })
                    .unwrap();
            }
        }
    }
}

#[cfg(test)]
mod analysis_tests {
    use super::*;
    // Run separately to keep the regular suite below one minute on Windows.
    #[test]
    #[ignore = "30 seconds of real-time playback"]
    fn stalled_log_reader() {
        let p = Engine::new(
            &[
                ("config", "no"),
                ("ao", "null"),
                ("vo", "null"),
                ("loop-file", "inf"),
            ],
            Box::new(|_| None),
            |_, _| {},
        )
        .unwrap();
        p.audio_filters("", true).unwrap();
        p.command(&["loadfile", "av://lavfi:sine=frequency=500:duration=40"])
            .unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        while p.signal_count() < 5 {
            assert!(Instant::now() < deadline, "no logs before stall");
            thread::sleep(Duration::from_millis(5));
        }
        p.commands.reader.lock().unwrap().as_ref().unwrap().stall();
        thread::sleep(Duration::from_millis(50));
        let before = p.signal_count();
        thread::sleep(Duration::from_secs(30));
        assert_eq!(before, p.signal_count());
        let pos = p.get("time-pos").unwrap().parse::<f64>().unwrap();
        assert!(pos >= 29., "stalled playback at {pos}");
        let start = Instant::now();
        p.set("pause", "yes").unwrap();
        assert_eq!(p.get("pause").as_deref(), Some("yes"));
        let pause = start.elapsed();
        drop(p);
        println!(
            "pos={pos} count={before} pause={pause:?} pause+drop={:?}",
            start.elapsed()
        );
        assert!(start.elapsed() < Duration::from_secs(1));
    }
}
