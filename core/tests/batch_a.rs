use allplay_core::{Engine, Event, Snapshot};
use std::{
    fs::File,
    sync::mpsc::*,
    thread,
    time::{Duration, Instant},
};
static SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());
const LIMIT: Duration = Duration::from_secs(4);
type Feed = Receiver<(Event, Snapshot)>;
fn engine(
    f: impl Fn(u64) -> Option<(File, bool)> + Send + Sync + 'static,
    mut hook: impl FnMut(Event, &Snapshot) + Send + 'static,
) -> (Engine, Feed) {
    let (tx, rx) = channel();
    let p = Engine::new(
        &[
            ("vo", "null"),
            ("ao", "null"),
            ("pause", "yes"),
            ("config", "no"),
            ("cache", "yes"),
            ("demuxer-max-bytes", "64MiB"),
            ("demuxer-max-back-bytes", "32MiB"),
        ],
        Box::new(f),
        move |e, s| {
            hook(e, s);
            let _ = tx.send((e, s.clone()));
        },
    )
    .unwrap();
    (p, rx)
}
fn wait(rx: &Feed, pred: impl Fn(Event) -> bool) -> (Event, Snapshot) {
    let end = Instant::now() + LIMIT;
    loop {
        let (e, s) = rx
            .recv_timeout(end.saturating_duration_since(Instant::now()))
            .unwrap();
        if pred(e) {
            return (e, s);
        }
    }
}
fn until(f: impl Fn() -> bool) {
    let start = Instant::now();
    while !f() {
        assert!(start.elapsed() < LIMIT);
        thread::sleep(Duration::from_millis(5));
    }
}
fn wav() -> std::path::PathBuf {
    let path = std::env::temp_dir().join(format!(
        "a-{}-{:?}.wav",
        std::process::id(),
        thread::current().id()
    ));
    let mut b = b"RIFF".to_vec();
    b.extend(160036u32.to_le_bytes());
    b.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0\x40\x1f\0\0\x80\x3e\0\0\x02\0\x10\0data");
    b.extend(160000u32.to_le_bytes());
    b.resize(160044, 0);
    std::fs::write(&path, b).unwrap();
    path
}
#[test]
fn slow_events() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (begun, entered) = channel();
    let (release, gate) = channel();
    let (p, rx) = engine(
        move |_| Some((File::open(&file).unwrap(), true)),
        move |e, s| {
            if e == Event::Started && s.attempt == 1 {
                begun.send(()).unwrap();
                gate.recv_timeout(LIMIT).unwrap();
            }
        },
    );
    p.command(&["loadfile", "allplay://1"]).unwrap();
    entered.recv_timeout(LIMIT).unwrap();
    until(|| p.get("duration").is_some());
    p.tagged(42, &["loadfile", "allplay://2"]).unwrap();
    until(|| p.get("path").as_deref() == Some("allplay://2") && p.get("duration").is_some());
    release.send(()).unwrap();
    let mut seen = Vec::new();
    loop {
        let (_, s) = wait(&rx, |e| e == Event::Loaded);
        seen.push((s.attempt, s.entry, s.path.unwrap()));
        if s.entry == 2 {
            assert_eq!(s.tag, 42);
            break;
        }
    }
    drop(p);
    std::fs::remove_file(path).unwrap();
    println!("loaded={seen:?}");
    assert_eq!(seen, vec![(2, 2, "allplay://2".to_owned())]);
}
#[test]
fn pool_limit() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let mut players = vec![];
    for id in 1..=6 {
        let file = path.clone();
        let (p, rx) = engine(
            move |_| Some((File::open(&file).unwrap(), id == 6)),
            |_, _| {},
        );
        p.command(&[
            "loadfile",
            "allplay://1",
            "replace",
            "-1",
            "cache=no,demuxer-max-bytes=16MiB,demuxer-max-back-bytes=4MiB",
        ])
        .unwrap();
        let (e, _) = wait(&rx, |e| matches!(e, Event::Loaded | Event::End { .. }));
        println!(
            "slot {id}: {e:?}, cache {:?} {:?} {:?}",
            p.get("cache"),
            p.get("demuxer-max-bytes"),
            p.get("demuxer-max-back-bytes")
        );
        if id == 5 {
            assert!(matches!(e, Event::End { reason: 4, .. }))
        } else {
            assert_eq!(e, Event::Loaded)
        }
        players.push(p);
    }
    drop(players);
    std::fs::remove_file(path).unwrap();
}
#[test]
fn sub_add_blocks_queue() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let limit = Duration::from_secs(2);
    for abort in [true, false] {
        let (begin, entered) = channel();
        let (release, gate) = channel();
        let gate = std::sync::Mutex::new(gate);
        let (p, rx) = engine(
            move |_| {
                begin.send(()).ok()?;
                let _ = gate.lock().unwrap().recv_timeout(LIMIT);
                None
            },
            |_, _| {},
        );
        p.command(&["loadfile", path.to_str().unwrap()]).unwrap();
        let (_, s) = wait(&rx, |e| e == Event::Loaded);
        let (sent, submitted) = channel();
        let t = Instant::now();
        thread::spawn(move || {
            p.subtitle(77, s.entry, "allplay://7").unwrap();
            sent.send(p).unwrap();
        });
        let p = submitted.recv_timeout(Duration::from_millis(500)).unwrap();
        println!("sub-add submit {:?}", t.elapsed());
        entered.recv_timeout(limit).unwrap();
        let t = Instant::now();
        if abort {
            let (finished, reply) = channel();
            thread::spawn(move || {
                p.cancel_io();
                let (e, _) = wait(&rx, |e| matches!(e, Event::Reply { id: 77, .. }));
                finished.send(e).unwrap();
            });
            assert!(matches!(reply.recv_timeout(limit).unwrap(),Event::Reply{error,..} if error<0));
            println!("cancel to reply {:?}", t.elapsed());
        } else {
            assert!(!rx.try_iter().any(|(e, _)| matches!(e, Event::Reply { .. })));
            let (done, closed) = channel();
            thread::spawn(move || {
                drop(p);
                done.send(()).unwrap();
            });
            closed.recv_timeout(limit).unwrap();
            println!("drop before reply {:?}", t.elapsed());
        }
        release.send(()).unwrap();
    }
    std::fs::remove_file(path).unwrap();
}

#[test]
fn overflow() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (begun, entered) = channel();
    let mut first = true;
    let (release, gate) = channel();
    let (p, rx) = engine(
        move |_| Some((File::open(&file).unwrap(), true)),
        move |e, _| {
            if e == Event::Loaded && first {
                first = false;
                begun.send(()).unwrap();
                gate.recv_timeout(LIMIT).unwrap();
            }
        },
    );
    p.command(&["loadfile", "allplay://1"]).unwrap();
    entered.recv_timeout(LIMIT).unwrap();
    for _ in 0..1400 {
        p.command(&["script-message", "lag"]).unwrap();
    }
    p.tagged(42, &["loadfile", "allplay://2"]).unwrap();
    until(|| p.get("path").as_deref() == Some("allplay://2") && p.get("duration").is_some());
    let expected = p.get("playlist/0/id").unwrap();
    release.send(()).unwrap();
    let (_, s) = wait(&rx, |e| e == Event::Resync);
    println!("live entry={expected}, resync={s:?}");
    drop(p);
    std::fs::remove_file(path).unwrap();
    assert_eq!(s.entry.to_string(), expected);
    assert_eq!(s.tag, 42);
    assert!(s.loaded && s.seekable && !s.read_error && s.attempt > 1);
}
#[cfg(windows)]
#[test]
fn held_reads() {
    let _guard = SERIAL.lock().unwrap();
    use std::os::windows::io::OwnedHandle;
    let path = wav();
    let mut writers = Vec::new();
    for i in 0..4 {
        let (r, w) = std::io::pipe().unwrap();
        writers.push(w);
        let pipe = std::sync::Mutex::new(Some(File::from(OwnedHandle::from(r))));
        let (start, started) = channel();
        let (p, rx) = engine(
            move |_| {
                start.send(()).unwrap();
                Some((pipe.lock().unwrap().take().unwrap(), false))
            },
            |_, _| {},
        );
        p.command(&["loadfile", "allplay://1"]).unwrap();
        started.recv_timeout(LIMIT).unwrap();
        thread::sleep(Duration::from_millis(120));
        let ended = rx
            .try_iter()
            .any(|(e, _)| matches!(e, Event::Failed | Event::End { .. }));
        let start = Instant::now();
        drop(p);
        println!("pipe {i}: ended={ended}, drop={:?}", start.elapsed());
        assert!(!ended && start.elapsed() < Duration::from_secs(2));
    }
    let file = path.clone();
    let (p, rx) = engine(
        move |id| Some((File::open(&file).unwrap(), id == 2)),
        |_, _| {},
    );
    p.command(&["loadfile", "allplay://1"]).unwrap();
    let (failed, _) = wait(&rx, |e| matches!(e, Event::End { .. } | Event::Loaded));
    p.tagged(42, &["loadfile", "allplay://2"]).unwrap();
    let (loaded, _) = wait(&rx, |e| {
        matches!(e, Event::End { reason: 4, .. } | Event::Loaded)
    });
    println!("held workers: provider={failed:?}, local={loaded:?}");
    drop(writers);
    drop(p);
    std::fs::remove_file(path).unwrap();
    assert!(matches!(failed, Event::End { reason: 4, .. }));
    assert_eq!(loaded, Event::Loaded);
}

#[test]
fn traverse_500() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let mut tiny = std::fs::read(&path).unwrap();
    tiny.truncate(204);
    tiny[4..8].copy_from_slice(&196u32.to_le_bytes());
    tiny[40..44].copy_from_slice(&160u32.to_le_bytes());
    std::fs::write(&path, tiny).unwrap();
    let file = path.clone();
    let (tx, opened) = channel();
    let (p, rx) = engine(
        move |id| {
            tx.send(id).unwrap();
            Some((File::open(&file).unwrap(), false))
        },
        |_, _| {},
    );
    p.set("ao-null-untimed", "yes").unwrap();
    p.command(&["loadfile", "allplay://1"]).unwrap();
    wait(&rx, |e| e == Event::Loaded);
    for id in 2..=500 {
        p.command(&["loadfile", &format!("allplay://{id}"), "append"])
            .unwrap();
    }
    p.set("pause", "no").unwrap();
    let start = Instant::now();
    let mut count = 0;
    let mut mixed = 0;
    let mut failed = 0;
    while count < 500 && start.elapsed() < Duration::from_secs(25) {
        let (e, s) = wait(&rx, |e| matches!(e, Event::End { .. }));
        count += 1;
        if !matches!(e, Event::End { reason: 0, .. }) {
            failed += 1;
        }
        if s.path != Some(format!("allplay://{}", s.entry)) {
            mixed += 1;
        }
    }
    drop(p);
    std::fs::remove_file(path).unwrap();
    println!(
        "ends={count}, opens={}, wrong path={mixed}, other reason={failed}, time={:?}",
        opened.try_iter().count(),
        start.elapsed()
    );
    assert_eq!((count, failed, mixed), (500, 0, 0));
}
#[test]
fn failed_filter() {
    let path = wav();
    let (p, rx) = engine(|_| None, |_, _| {});
    p.command(&["loadfile", path.to_str().unwrap()]).unwrap();
    wait(&rx, |e| e == Event::Loaded);
    p.set("pause", "no").unwrap();
    wait(&rx, |e| e == Event::Tick);
    let bad="@eq:lavfi=[aformat=sample_fmts=fltp,no_such_allplay_filter,ametadata=mode=add:key=allplay:value=8]";
    let accepted = p.set("af", bad);
    thread::sleep(Duration::from_millis(1100));
    println!(
        "bad graph rc={accepted:?} echo={:?}, marker={:?}, pos={:?}",
        p.get("af"),
        p.get("af-metadata/eq/allplay"),
        p.get("time-pos")
    );
    assert_ne!(p.get("af-metadata/eq/allplay").as_deref(), Some("8"));
    p.set("af", "").unwrap();
    drop(p);
    std::fs::remove_file(path).unwrap();
}

#[test]
fn navigation() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (begin, started) = channel();
    let (p, rx) = engine(
        move |id| {
            if id == 1 {
                begin.send(()).ok()?;
                thread::sleep(Duration::from_millis(75));
                return None;
            }
            Some((File::open(&file).ok()?, true))
        },
        |_, _| {},
    );
    let mut misses = [0, 0];
    for (index, steps) in [1, 3].into_iter().enumerate() {
        for _ in 0..50 {
            p.command(&["loadfile", "allplay://1"]).unwrap();
            for id in 2..=6 {
                p.command(&["loadfile", &format!("allplay://{id}"), "append"])
                    .unwrap();
            }
            started.recv_timeout(LIMIT).unwrap();
            for target in 1..=steps {
                p.cancel_io();
                p.command(&["playlist-play-index", &target.to_string()])
                    .unwrap();
            }
            until(|| p.get("duration").is_some());
            thread::sleep(Duration::from_millis(10));
            let at = p.get("playlist-pos").unwrap().parse::<i32>().unwrap();
            if at != steps {
                misses[index] += 1;
            }
            for (e, s) in rx.try_iter() {
                if matches!(e, Event::End { reason: 4, .. }) {
                    assert!(s.cancelled, "unexpected user-visible error: {s:?}");
                }
            }
        }
    }
    drop(p);
    std::fs::remove_file(path).unwrap();
    println!("NEXT x1, x3 misses per 50: {misses:?}");
    assert_eq!(misses, [0, 0]);
}

#[test]
fn file_tags_and_rejected_command() {
    let path = wav();
    let (p, rx) = engine(|_| None, |_, _| {});
    for tag in [11, 37] {
        p.tagged(tag, &["loadfile", path.to_str().unwrap()])
            .unwrap();
        let (_, s) = wait(&rx, |e| e == Event::Loaded);
        assert_eq!(s.tag, tag);
        assert_eq!(s.path.as_deref(), path.to_str());
        assert!(p.command(&["loadfile", "bad\0name"]).is_err());
        assert!(p
            .command(&["loadfile", "other", "replace", "invalid"])
            .is_err());
        assert!(p.command(&["stop", "invalid"]).is_err());
        assert_eq!(p.get("path").as_deref(), path.to_str());
    }
    drop(p);
    std::fs::remove_file(path).unwrap();
}

#[test]
fn fatal_waiter() {
    for panic in [true, false] {
        let (p, rx) = engine(
            |_| None,
            move |e, _| {
                if panic && e == Event::State {
                    panic!("injected waiter failure");
                }
            },
        );
        if !panic {
            p.command(&["quit"]).unwrap();
        }
        wait(&rx, |e| e == Event::Fatal);
        drop(p);
        assert!(!rx.try_iter().any(|(e, _)| e == Event::Fatal));
    }
}

#[test]
fn io_failure_not_eof() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (p, rx) = engine(
        move |_| Some((File::options().write(true).open(&file).unwrap(), false)),
        |_, _| {},
    );
    p.tagged(101, &["loadfile", "allplay://101"]).unwrap();
    let (e, s) = wait(&rx, |e| matches!(e, Event::Failed | Event::End { .. }));
    assert_eq!(e, Event::Failed);
    assert!(s.read_error && !s.eof && s.tag == 101);
    let (_, end) = wait(&rx, |e| matches!(e, Event::End { .. }));
    assert!(end.read_error && !end.eof);
    drop(p);
    std::fs::remove_file(path).unwrap();
}
#[test]
fn v2b_failure() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (p, rx) = engine(
        move |id| {
            if id == 13 {
                Some((File::open(&file).ok()?, true))
            } else {
                None
            }
        },
        |_, _| {},
    );
    p.set("keep-open", "yes").unwrap();
    p.set("pause", "no").unwrap();
    p.tagged(11, &["loadfile", path.to_str().unwrap()]).unwrap();
    wait(&rx, |e| e == Event::Loaded);
    p.tagged(12, &["loadfile", "allplay://2"]).unwrap();

    let (_, s) = wait(&rx, |e| {
        matches!(
            e,
            Event::End {
                reason: 4,
                error: -13
            }
        )
    });
    assert_eq!(s.tag, 12);
    p.cancel_io();
    p.command(&["stop"]).unwrap();
    let (_, idle) = wait(&rx, |e| e == Event::Idle);
    assert_eq!(idle.tag, 12);
    assert!(idle.paused && !idle.eof && !idle.seekable && !idle.loaded);
    until(|| p.get("playlist-count").as_deref() == Some("0"));
    assert_eq!(p.get("idle-active").as_deref(), Some("yes"));
    p.tagged(13, &["loadfile", "allplay://13"]).unwrap();
    let (_, s) = wait(&rx, |e| e == Event::Loaded);
    assert_eq!(s.tag, 13);
    assert!(!s.paused);
    p.command(&["stop"]).unwrap();
    let (_, s) = wait(&rx, |e| e == Event::Idle);
    assert!(s.cancelled && s.paused && !s.eof && s.tag == 13);
    drop(p);
    std::fs::remove_file(path).unwrap();
}
#[test]
fn v2b_m3u() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let m = path.with_extension("m3u");
    let other = path.with_extension("second.wav");
    std::fs::copy(&path, &other).unwrap();
    std::fs::write(
        &m,
        format!("#EXTM3U\n{}\n{}\n", path.display(), other.display()),
    )
    .unwrap();
    for stream in [false, true] {
        let playlist = m.clone();
        let (p, rx) = engine(
            move |_| Some((File::open(&playlist).ok()?, true)),
            |_, _| {},
        );
        p.tagged(
            22,
            &[
                "loadfile",
                if stream {
                    "allplay://22"
                } else {
                    m.to_str().unwrap()
                },
            ],
        )
        .unwrap();
        let (_, parent) = wait(&rx, |e| matches!(e, Event::End { reason: 5, .. }));
        assert_eq!((parent.inserted, parent.count), (2, 2));
        for (i, path) in [&path, &other].iter().enumerate() {
            if i == 1 {
                p.command(&["playlist-play-index", "1"]).unwrap();
            }
            for expected in [Event::Started, Event::Loaded] {
                let (_, s) = wait(&rx, |e| e == expected);
                assert!(s.child && s.entry != parent.entry);
                assert_eq!(s.tag, 22);
                assert_eq!(s.pos, i as i32);
                assert_eq!(s.path.as_deref(), path.to_str());
            }
        }
        drop(p);
    }
    for f in [path, other, m] {
        std::fs::remove_file(f).unwrap();
    }
}
#[test]
fn v2_sub() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let sub = path.with_extension("srt");
    std::fs::write(&sub, "1\n00:00:00,010 --> 00:00:09,900\nold track\n").unwrap();
    let (tx, entered) = channel();
    let (release, gate) = channel();
    let (p, rx) = engine(
        move |_| Some((File::open(&file).unwrap(), true)),
        move |e, s| {
            if e == Event::State && s.attempt == 1 && s.loaded && s.speed > 1.1 {
                tx.send(()).unwrap();
                gate.recv_timeout(LIMIT).unwrap();
            }
        },
    );
    p.tagged(11, &["loadfile", "allplay://1"]).unwrap();
    let (_, first) = wait(&rx, |e| e == Event::Loaded);
    p.tagged(12, &["loadfile", "allplay://2", "append"])
        .unwrap();
    p.set("speed", "1.25").unwrap();
    entered.recv_timeout(LIMIT).unwrap();
    p.cancel_io();
    p.command(&["playlist-play-index", "1"]).unwrap();
    until(|| p.get("path").as_deref() == Some("allplay://2") && p.get("duration").is_some());

    let before = p.get("track-list/count");
    assert!(p.subtitle(77, first.entry, sub.to_str().unwrap()).is_err());
    release.send(()).unwrap();
    let (_, second) = wait(&rx, |e| e == Event::Loaded);
    assert_eq!(second.tag, 12);
    assert_eq!(p.get("track-list/count"), before);
    assert_eq!(p.get("sid").as_deref(), Some("no"));
    p.subtitle(78, second.entry, sub.to_str().unwrap()).unwrap();
    wait(&rx, |e| matches!(e, Event::Reply { id: 78, error: 0 }));
    assert_eq!(
        p.get("track-list/1/external-filename").as_deref(),
        sub.to_str()
    );
    drop(p);
    std::fs::remove_file(sub).unwrap();
    std::fs::remove_file(path).unwrap();
}
#[test]
fn v2b_stale_start() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let file = path.clone();
    let (tx, entered) = channel();
    let (release, gate) = channel();
    let (p, rx) = engine(
        move |_| Some((File::open(&file).unwrap(), true)),
        move |e, s| {
            if e == Event::Loaded && s.attempt == 1 {
                tx.send(()).unwrap();
                gate.recv_timeout(LIMIT).unwrap();
            }
        },
    );
    p.tagged(1, &["loadfile", "allplay://1"]).unwrap();
    entered.recv_timeout(LIMIT).unwrap();
    for id in 2..=3 {
        p.tagged(id, &["loadfile", &format!("allplay://{id}"), "append"])
            .unwrap();
    }
    for pos in ["1", "2"] {
        p.cancel_io();
        p.command(&["playlist-play-index", pos]).unwrap();
        until(|| {
            p.get("playlist-playing-pos").as_deref() == Some(pos) && p.get("duration").is_some()
        });
    }
    release.send(()).unwrap();
    assert_eq!(wait(&rx, |e| e == Event::Loaded).1.tag, 1);
    let (_, b) = wait(&rx, |e| e == Event::Started);
    assert_eq!((b.tag, b.entry, b.pos), (2, 2, -1));
    let (_, c) = wait(&rx, |e| e == Event::Started);
    assert_eq!((c.tag, c.entry, c.pos), (3, 3, 2));
    assert_eq!(wait(&rx, |e| e == Event::Loaded).1.tag, 3);
    drop(p);
    std::fs::remove_file(path).unwrap();
}

#[test]
fn nested_m3u_tags() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let list = path.with_extension("m3u");
    let child = path.with_extension("child.m3u");
    std::fs::write(&list, format!("#EXTM3U\n{}\n", child.display())).unwrap();
    for bad in [false, true] {
        let item = if bad {
            path.with_extension("missing")
        } else {
            path.clone()
        };
        std::fs::write(&child, format!("#EXTM3U\n{0}\n{0}\n", item.display())).unwrap();
        for delay in [0, 15, 35, 120] {
            let (p, rx) = engine(
                |_| None,
                move |e, s| {
                    if e == Event::Started && s.attempt == 1 {
                        thread::sleep(Duration::from_millis(delay));
                    }
                },
            );
            p.tagged(22, &["loadfile", list.to_str().unwrap()]).unwrap();
            let mut count = 1;
            let mut errors = std::collections::HashSet::new();
            let end = Instant::now() + LIMIT;
            loop {
                let (e, s) = rx
                    .recv_timeout(end.saturating_duration_since(Instant::now()))
                    .unwrap();
                if s.attempt == 0 {
                    continue;
                }
                assert_eq!(s.tag, 22, "delay={delay} bad={bad} {e:?} {s:?}");
                match e {
                    Event::End { reason: 5, .. } => {
                        assert!(s.inserted > 0);
                        count += s.inserted - 1;
                    }
                    Event::End { reason: 4, .. } => {
                        assert!(bad && errors.insert(s.entry));
                    }
                    Event::Idle => {
                        assert!(bad);
                        assert_eq!(errors.len(), 2);
                        break;
                    }
                    Event::Loaded => {
                        assert!(!bad && s.child);
                        assert_eq!(s.path.as_deref(), path.to_str());
                        break;
                    }
                    _ => {}
                }
            }
            assert_eq!(count, 2);
            assert_eq!(p.get("playlist-count").as_deref(), Some("2"));
        }
    }
    for file in [list, child, path] {
        std::fs::remove_file(file).unwrap();
    }
}

#[test]
fn empty_m3u_in_loop() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let empty = path.with_extension("empty.m3u");
    let parent = path.with_extension("m3u");
    std::fs::write(&empty, "#EXTM3U\n").unwrap();
    for tail in [
        None,
        Some(path.with_extension("missing")),
        Some(path.clone()),
    ] {
        let list = if let Some(item) = &tail {
            std::fs::write(
                &parent,
                format!("#EXTM3U\n{}\n{}\n", empty.display(), item.display()),
            )
            .unwrap();
            parent.clone()
        } else {
            empty.clone()
        };
        let (p, rx) = engine(move |_| Some((File::open(&list).ok()?, true)), |_, _| {});
        p.set("keep-open", "yes").unwrap();
        p.set("loop-playlist", "inf").unwrap();
        p.tagged(
            9,
            &[
                "loadfile",
                "allplay://9",
                "replace",
                "-1",
                "cache=no,demuxer-max-bytes=16MiB,demuxer-max-back-bytes=4MiB",
            ],
        )
        .unwrap();
        let (_, s) = wait(&rx, |e| {
            matches!(
                e,
                Event::End {
                    reason: 4,
                    error: -16
                }
            )
        });
        assert_eq!(s.tag, 9);
        if tail.as_ref() == Some(&path) {
            let (_, s) = wait(&rx, |e| e == Event::Loaded);
            assert_eq!((s.tag, s.pos), (9, 1));
            assert_eq!(s.path.as_deref(), path.to_str());
        } else {
            if tail.is_some() {
                let (_, missing) = wait(&rx, |e| {
                    matches!(
                        e,
                        Event::End {
                            reason: 4,
                            error: -13
                        }
                    )
                });
                assert_ne!(s.entry, missing.entry);
                assert_eq!(missing.tag, 9);
            }
            // The Android controller issues stop after consuming these failures.
            p.command(&["stop"]).unwrap();
            assert_eq!(wait(&rx, |e| e == Event::Idle).1.tag, 9);
            thread::sleep(Duration::from_millis(80));
            assert!(!rx.try_iter().any(|(e, _)| e == Event::Started));
            assert_eq!(p.get("idle-active").as_deref(), Some("yes"));
        }
    }
    for file in [path, empty, parent] {
        std::fs::remove_file(file).unwrap();
    }
}

#[test]
fn idle_keeps_last_index() {
    let _guard = SERIAL.lock().unwrap();
    let path = wav();
    let (p, rx) = engine(|_| None, |_, _| {});
    p.tagged(1, &["loadfile", path.to_str().unwrap()]).unwrap();
    wait(&rx, |e| e == Event::Loaded);
    p.tagged(2, &["loadfile", path.to_str().unwrap(), "append"])
        .unwrap();
    p.command(&["playlist-play-index", "1"]).unwrap();
    assert_eq!(wait(&rx, |e| e == Event::Loaded).1.tag, 2);
    p.command(&["playlist-play-index", "none"]).unwrap();
    let (_, s) = wait(&rx, |e| e == Event::Idle);
    assert_eq!((s.count, s.pos, s.tag), (2, 1, 2));
    p.command(&["playlist-play-index", &s.pos.to_string()])
        .unwrap();
    assert_eq!(wait(&rx, |e| e == Event::Loaded).1.tag, 2);
    drop(p);
    std::fs::remove_file(path).unwrap();
}
