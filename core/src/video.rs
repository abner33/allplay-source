use super::*;
use crate::decode::{Action, Cap, Decoder, Device, Reason, Sample, Video};

#[derive(Default)]
pub(super) struct Output {
    device: Device,
    seeks: u64,
    playing: Option<(i64, Decoder)>,
    hard_error: Option<(u64, i64)>,
    #[cfg(feature = "regression")]
    force: i32,
    #[cfg(feature = "regression")]
    switched: i64,
}
fn track(h: Handle) -> Option<Video> {
    let wanted = number(h, "vid");
    let mut best = None;
    let mut priority = 0;
    for i in 0..number(h, "track-list/count")? {
        let field = |k: &str| property(h, &format!("track-list/{i}/{k}"));
        if field("type").as_deref() != Some("video")
            || field("albumart").as_deref() == Some("yes")
            || field("image").as_deref() == Some("yes")
        {
            continue;
        }
        let score = if wanted.is_some() && field("id").and_then(|x| x.parse().ok()) == wanted {
            3
        } else if field("default").as_deref() == Some("yes") {
            2
        } else {
            1
        };
        if score <= priority {
            continue;
        }
        priority = score;
        let mut v = Video {
            codec: field("codec")?,
            w: field("demux-w").and_then(|x| x.parse().ok()).unwrap_or(0),
            h: field("demux-h").and_then(|x| x.parse().ok()).unwrap_or(0),
            fps: field("demux-fps")
                .and_then(|x| x.parse().ok())
                .unwrap_or(0.),
            ..Default::default()
        };
        v.identify(field("codec-profile").unwrap_or_default(), "");
        best = Some(v);
    }
    best
}
fn local(h: Handle, key: &CStr, value: &str) -> Result<(), String> {
    check(unsafe { mpv_set_property_string(h, key.as_ptr(), cstring(value)?.as_ptr()) })
}
impl Commands {
    pub(super) fn prepare_video(&self, h: Handle, music: bool) {
        let video = if music { None } else { track(h) };
        let entry = current(h).unwrap_or(0);
        let mut out = self.output.lock().unwrap();
        out.playing = None;
        #[cfg(feature = "regression")]
        {
            out.switched = 0;
        }
        out.hard_error = None;
        let Some(v) = video else { return };
        let allowed = out.device.supports(&v.codec);
        let codec = v.codec.clone();
        let decoder = Decoder::start(v, &out.device);
        #[cfg(feature = "regression")]
        let decoder = {
            let mut d = decoder;
            d.path = match out.force {
                1 => crate::decode::Path::Copy,
                2 => crate::decode::Path::Direct,
                _ => d.path,
            };
            d
        };
        let path = decoder.path;
        out.playing = Some((entry, decoder));
        drop(out);
        // Constrain even mpv's implicit fallback to the one hardware codec.
        if local(
            h,
            c"file-local-options/hwdec-codecs",
            if allowed { &codec } else { "no" },
        )
        .is_err()
            || local(h, c"file-local-options/hwdec", path.option()).is_err()
        {
            if let Err(e) = local(h, c"file-local-options/hwdec", "no") {
                eprintln!("decoder option: {e}");
            }
        }
    }
    pub(super) fn video_seek(&self, entry: i64) {
        let mut out = self.output.lock().unwrap();
        out.seeks = out.seeks.wrapping_add(1);
        if let Some((id, d)) = &mut out.playing {
            if *id == entry || *id == 0 {
                d.seek();
            }
        }
    }
    pub(super) fn decoder_error(&self, s: &Snapshot, log: &LogMessage) {
        let text = unsafe { CStr::from_ptr(log.text) }.to_string_lossy();
        if crate::decode::permanent_error(&text) {
            let mut out = self.output.lock().unwrap();
            if matches!(out.playing,Some((id,_)) if id==s.entry) {
                out.hard_error = Some((s.attempt, s.entry));
            }
        }
    }
}
impl Engine {
    pub(crate) fn capabilities(&self, rows: &str, failures: &str) {
        let mut out = self.commands.output.lock().unwrap();
        if rows != "?" {
            out.device.table = Some(
                rows.lines()
                    .filter_map(|line| {
                        let mut parts = line.split_whitespace();
                        Some(Cap {
                            codec: parts.next()?.into(),
                            w: parts.next()?.parse().ok()?,
                            h: parts.next()?.parse().ok()?,
                            ten: parts.next()?.parse().ok()?,
                        })
                    })
                    .collect(),
            );
        }
        out.device.failures = failures.lines().take(64).map(str::to_owned).collect();
    }
    #[cfg(feature = "regression")]
    pub(crate) fn switched(&self) -> i64 {
        self.commands.output.lock().unwrap().switched
    }
    #[cfg(feature = "regression")]
    pub(crate) fn force_decoder(&self, mode: i32) {
        self.commands.output.lock().unwrap().force = mode;
    }
    pub(crate) fn decoder_reason(&self) -> i32 {
        self.commands
            .output
            .lock()
            .unwrap()
            .playing
            .as_ref()
            .map_or(0, |(_, d)| d.reason as i32)
    }
    pub(crate) fn decoder_cache(&self) -> String {
        self.commands
            .output
            .lock()
            .unwrap()
            .device
            .failures
            .join("\n")
    }
    // Called by the ordered command worker, never from a Java callback under a lock.
    pub(crate) fn check_video(
        &self,
        attempt: u64,
        entry: i64,
        now: u64,
        high: bool,
        reset: bool,
    ) -> i32 {
        let active = || self.opener.control.active.load(Relaxed) == attempt;
        if !active() {
            return 0;
        }
        let generation = self.commands.output.lock().unwrap().seeks;
        #[cfg(feature = "regression")]
        let begin = Instant::now();
        let Some(values) = self.video_properties() else {
            return 0;
        };
        let get = |k: &str| values.get(k).cloned();
        let mut sample = Sample::read(now, get);
        sample.high = high;
        sample.running &=
            get("current-vo").as_deref() != Some("null") && get("vid").as_deref() != Some("no");
        sample.software = get("hwdec-current").as_deref() == Some("no");
        let fps = get("container-fps")
            .and_then(|v| v.parse::<f64>().ok())
            .unwrap_or_default();
        let profile = get("current-tracks/video/codec-profile").unwrap_or_default();
        let format = get("video-dec-params/pixelformat").unwrap_or_default();
        let mut out = self.commands.output.lock().unwrap();
        if generation != out.seeks {
            return 0;
        }
        #[cfg(feature = "regression")]
        match out.force {
            1 | 2 => return 0,
            3 => sample.software = true,
            5 => sample.drops = now / 10,
            _ => {}
        }
        let Output {
            playing,
            device,
            hard_error,
            ..
        } = &mut *out;
        let Some((id, d)) = playing else { return 0 };
        if !active() || (*id != 0 && *id != entry) {
            return 0;
        }
        *id = entry;
        d.video.identify(profile, &format);
        if fps > 0. {
            d.video.fps = fps;
        }
        if reset {
            d.reset(if sample.seeking { 0 } else { now + 2000 });
        }
        sample.hard_failure = *hard_error == Some((attempt, entry));
        let restore = sample.seeking || !d.shown;
        let mut action = d.sample(device, sample);
        #[cfg(feature = "regression")]
        {
            extern "C" {
                fn __android_log_write(
                    priority: i32,
                    tag: *const std::ffi::c_char,
                    text: *const std::ffi::c_char,
                ) -> i32;
            }
            let (dt, stall, ready, supplied) = d.sample_log;
            if let Ok(line)=CString::new(format!("decoder dt={dt} read={} stall_before={stall} ready={ready} supplied={supplied} action={action:?}",begin.elapsed().as_millis())){
                unsafe{__android_log_write(4,c"allplay".as_ptr(),line.as_ptr());}
            }
        }
        if matches!(action, Action::Switch(_)) {
            *hard_error = None;
        }
        let mut result = if std::mem::take(&mut device.dirty) {
            4
        } else {
            0
        };
        drop(out);
        if let Action::Switch(_) = action {
            if !self.is_current(attempt, entry) {
                return 0;
            }
            let saved = ["pause", "aid", "sid", "secondary-sid"].map(|k| (k, get(k)));
            let pos = restore.then(|| get("time-pos")).flatten();
            // Retire the test fault before mpv reinitializes the decoder. Otherwise
            // the new decoder also loses frames until the test's next poll.
            #[cfg(feature = "regression")]
            if self.get("vf").is_some_and(|v| v.contains("@stall:")) {
                if let Err(e) = self.set("vf", "") {
                    eprintln!("stall filter: {e}");
                }
            }
            while let Action::Switch(path) = action {
                if !active() {
                    return 0;
                }
                #[cfg(feature = "regression")]
                {
                    let mut t = libc::timespec {
                        tv_sec: 0,
                        tv_nsec: 0,
                    };
                    unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut t) };
                    self.commands.output.lock().unwrap().switched =
                        t.tv_sec * 1000 + t.tv_nsec / 1_000_000;
                }
                if self.set("file-local-options/hwdec", path.option()).is_ok() {
                    // Reopen just the video decoder. mpv's automatic seek lacks a
                    // target before the first picture. Keep the playlist and external tracks.
                    if let Some(ref t) = pos {
                        if get("seekable").as_deref() == Some("yes")
                            && self.is_current(attempt, entry)
                        {
                            if let Err(e) = self.command(&["seek", t, "absolute+exact"]) {
                                eprintln!("video resume: {e}");
                            }
                        }
                    }
                    for (key, v) in saved {
                        if let Some(v) = v {
                            if active()
                                && self.get(key).as_ref() != Some(&v)
                                && self.is_current(attempt, entry)
                            {
                                if let Err(e) = self.set(key, &v) {
                                    eprintln!("restore {key}: {e}");
                                }
                            }
                        }
                    }
                    break;
                }
                let mut out = self.commands.output.lock().unwrap();
                let Output {
                    playing, device, ..
                } = &mut *out;
                let Some((id, d)) = playing else { return 0 };
                if *id != entry {
                    return 0;
                }
                action = d.fallback(device, Reason::Open, false, now);
            }
        }
        result |= match action {
            Action::Reduce => 1,
            Action::Failed => 2,
            _ => 0,
        };
        result
    }
}
