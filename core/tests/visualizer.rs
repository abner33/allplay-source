use allplay_core::{Engine, Event, Snapshot};
use std::{
    fs::File,
    sync::mpsc::{channel, Receiver},
    thread,
    time::{Duration, Instant},
};

const LIMIT: Duration = Duration::from_secs(2);
type Feed = Receiver<(Event, Snapshot)>;

fn player(target: &'static str) -> (Engine, Feed) {
    let (tx, rx) = channel();
    let p = Engine::new(
        &[
            ("config", "no"),
            ("msg-level", "all=warn"),
            ("force-window", "no"),
            ("vo", "null"),
            ("ao", "null"),
            ("keep-open", "yes"),
            ("reset-on-next-file", "af"),
        ],
        Box::new(move |id| {
            let name = if id == 2 { target } else { "plain.mp3" };
            Some((File::open(format!("tests/media/{name}")).ok()?, true))
        }),
        move |e, s| {
            let _ = tx.send((e, s.clone()));
        },
    )
    .unwrap();
    (p, rx)
}

fn load(p: &Engine, tag: u64, mode: &str) {
    p.tagged(
        tag,
        &[
            "loadfile",
            &format!("allplay://{tag}"),
            mode,
            "-1",
            "cache=no,demuxer-max-bytes=16MiB,demuxer-max-back-bytes=4MiB",
        ],
    )
    .unwrap();
}

fn loaded(rx: &Feed, tag: u64) -> Snapshot {
    let end = Instant::now() + LIMIT;
    loop {
        let (e, s) = rx
            .recv_timeout(end.saturating_duration_since(Instant::now()))
            .unwrap();
        if s.tag == tag {
            assert!(!matches!(e, Event::End { .. } | Event::Idle), "{e:?} {s:?}");
            if e == Event::Loaded {
                return s;
            }
        }
    }
}

fn until(mut ok: impl FnMut() -> bool) {
    let end = Instant::now() + LIMIT;
    while !ok() {
        assert!(Instant::now() < end, "mpv did not reach expected state");
        thread::sleep(Duration::from_millis(5));
    }
}

fn output(p: &Engine, width: &str) -> (String, String) {
    until(|| {
        (if width.is_empty() {
            p.get("current-vo").is_none()
        } else {
            p.get("width").as_deref() == Some(width)
        }) && p
            .get("time-pos")
            .and_then(|v| v.parse::<f64>().ok())
            .is_some_and(|t| t > 0.)
    });
    (p.get("vid").unwrap(), p.get("aid").unwrap())
}

#[test]
fn visualizer_transitions() {
    for extract in [true, false] {
        for (name, video, aid, width) in [
            ("silent.mp4", "1", "no", "160"),
            ("multi.mp4", "2", "1", "320"),
            ("video.mp4", "1", "1", "320"),
            ("art.mp3", "no", "1", ""),
            ("plain.mp3", "no", "1", ""),
        ] {
            let (direct, feed) = player(name);
            load(&direct, 2, "replace");
            let base = loaded(&feed, 2);
            assert_eq!(
                (base.audio, base.cover),
                (name.ends_with(".mp3"), name == "art.mp3")
            );
            let expected = output(&direct, width);
            assert_eq!(
                (expected.0.as_str(), expected.1.as_str()),
                (video, aid),
                "{name}"
            );
            drop(direct);

            for mode in ["replace", "append"] {
                let (p, rx) = player(name);
                load(&p, 1, "replace");
                assert!(loaded(&rx, 1).audio);
                p.audio_filters("", extract).unwrap();
                output(&p, "");
                if extract {
                    until(|| p.signal_count() > 0);
                }
                load(&p, 2, mode);
                if mode == "append" {
                    p.cancel_io();
                    p.command(&["playlist-play-index", "1"]).unwrap();
                }
                let s = loaded(&rx, 2);
                assert_eq!(
                    (s.audio, s.cover),
                    (base.audio, base.cover),
                    "{name} {mode}"
                );
                assert_eq!(s.pos, i32::from(mode == "append"));
                p.audio_filters("", extract && s.audio).unwrap();
                assert_eq!(output(&p, width), expected, "{name} {mode}");
                if !base.audio {
                    load(&p, 3, "replace");
                    assert!(loaded(&rx, 3).audio);
                    p.audio_filters("", extract).unwrap();
                    output(&p, "");
                    if extract {
                        until(|| p.signal_count() > 0);
                    }
                }
            }
        }
    }
}
