use allplay_core::{subs, Engine, Event, Snapshot};
use std::{
    fs::{self, File},
    path::{Path, PathBuf},
    sync::mpsc::*,
    thread,
    time::{Duration, Instant},
};
const LIMIT: Duration = Duration::from_secs(3);
type Feed = Receiver<(Event, Snapshot)>;
fn player(opener: impl Fn(u64) -> Option<(File, bool)> + Send + Sync + 'static) -> (Engine, Feed) {
    let (tx, rx) = channel();
    let p = Engine::new(
        &[
            ("config", "no"),
            ("vo", "null"),
            ("ao", "null"),
            ("pause", "yes"),
            ("sub-auto", "no"),
        ],
        Box::new(opener),
        move |e, s| {
            let _ = tx.send((e, s.clone()));
        },
    )
    .unwrap();
    (p, rx)
}
fn wait(rx: &Feed, filter: impl Fn(Event) -> bool) -> (Event, Snapshot) {
    let t = Instant::now();
    loop {
        let (e, s) = rx.recv_timeout(LIMIT.saturating_sub(t.elapsed())).unwrap();
        if filter(e) {
            return (e, s);
        }
    }
}
fn video(p: &Engine, rx: &Feed) -> Snapshot {
    p.command(&["loadfile", "tests/media/video.mp4"]).unwrap();
    wait(rx, |e| e == Event::Loaded).1
}
fn reply(rx: &Feed) -> i32 {
    let (Event::Reply { id, error }, _) = wait(rx, |e| matches!(e, Event::Reply { .. })) else {
        unreachable!()
    };
    assert_eq!(id, 91);
    error
}
fn seek(p: &Engine, rx: &Feed, time: &str) -> String {
    p.command(&["seek", time, "absolute+exact"]).unwrap();
    wait(rx, |e| e == Event::Seeked);
    p.get("sub-text").unwrap_or_default()
}
fn temp(name: &str) -> PathBuf {
    std::env::temp_dir().join(format!("allplay-{}-{name}", std::process::id()))
}

#[test]
fn samples_mpv() {
    let dir = Path::new("tests/data/encoding");
    let mut n = 0;
    for f in fs::read_dir(dir).unwrap() {
        let path = f.unwrap().path();
        let name = path.file_name().unwrap().to_str().unwrap().to_owned();
        let (p, rx) = player(move |_| Some((File::open(&path).ok()?, true)));
        let s = video(&p, &rx);
        let prepared = p
            .subtitle_job(s.attempt, s.entry)
            .prepare(1, None, &name, "ko", "", dir)
            .unwrap();
        p.attach(91, prepared).unwrap();
        let corrupt = name.contains("corrupt");
        assert_eq!(reply(&rx), i32::from(corrupt), "{name}");
        for (t, expected) in [
            (
                "1.5",
                if corrupt {
                    "정상 줄"
                } else {
                    "안녕하세요"
                },
            ),
            (
                "7.2",
                if corrupt {
                    "복구 확인"
                } else {
                    "똠방각하 뷁햏"
                },
            ),
        ] {
            let text = seek(&p, &rx, t);
            println!("{name} {t}: {text:?}");
            assert!(text.contains(expected), "{name}: {text:?}");
        }
        n += 1;
    }
    assert_eq!(n, 7);
}

#[test]
fn dual_sami() {
    let path = temp("bilingual.smi");
    fs::write(&path,"<SAMI>\n<BODY>\n<SYNC Start=100><P Class=KRCC>한국어\n<P Class=ENCC>English\n<SYNC Start=5000><P Class=KRCC>&nbsp;<P Class=ENCC>&nbsp;\n</BODY></SAMI>").unwrap();
    let file = path.clone();
    let (p, rx) = player(move |_| Some((File::open(&file).ok()?, false)));
    let s = video(&p, &rx);
    let ready = p
        .subtitle_job(s.attempt, s.entry)
        .prepare(1, None, "pair.smi", "ko", "", Path::new("."))
        .unwrap();
    p.attach(91, ready).unwrap();
    assert_eq!(reply(&rx), 0);
    assert_eq!(p.get("track-list/count").as_deref(), Some("4"));
    for (lang, value) in [("ko", "한국어"), ("en", "English")] {
        let index = (2..=3)
            .find(|i| p.get(&format!("track-list/{i}/lang")).as_deref() == Some(lang))
            .unwrap();
        let id = p.get(&format!("track-list/{index}/id")).unwrap();
        p.set("sid", &id).unwrap();
        let text = seek(&p, &rx, if lang == "ko" { "1" } else { "2" });
        assert_eq!(text.trim(), value);
    }
    drop(p);
    fs::remove_file(path).unwrap();
}

#[test]
fn microdvd() {
    for (mode, text) in [
        ("header", "{1}{1}25.0\n{25}{50}첫 줄|second"),
        ("video", "{10}{20}첫 줄|second"),
    ] {
        let path = temp(&format!("{mode}.sub"));
        let file = path.clone();
        let (p, rx) = player(move |_| Some((File::open(&file).ok()?, true)));
        let s = video(&p, &rx);
        let fps: f64 = p.get("container-fps").unwrap().parse().unwrap();
        fs::write(&path, text).unwrap();
        let ready = p
            .subtitle_job(s.attempt, s.entry)
            .prepare(1, None, "test.sub", "en", "", Path::new("."))
            .unwrap();
        p.attach(91, ready).unwrap();
        assert_eq!(reply(&rx), 0);
        let span = if mode == "video" { 10. / fps } else { 1. };
        assert_eq!(seek(&p, &rx, &(span * 0.5).to_string()), "");
        let actual = seek(&p, &rx, &(span * 1.5).to_string());
        assert!(
            actual.contains("첫 줄") && actual.contains("second"),
            "{mode} {actual}"
        );
        assert_eq!(seek(&p, &rx, &(span * 2.5).to_string()), "");
        drop(p);
        fs::remove_file(path).unwrap();
    }
}

#[test]
fn prepared_for_old_file_and_oversize() {
    let path = temp("large.srt");
    let file = File::create_new(&path).unwrap();
    file.set_len(subs::MAX_TEXT + 1).unwrap();
    drop(file);
    let large = path.clone();
    let (p, rx) = player(move |id| {
        let f = if id == 1 {
            File::open("tests/data/encoding/sample_cp949.srt")
        } else {
            File::open(&large)
        };
        Some((f.ok()?, true))
    });
    let s = video(&p, &rx);
    let prepare = |id| {
        p.subtitle_job(s.attempt, s.entry)
            .prepare(id, None, "track.srt", "ko", "", Path::new("."))
    };
    assert_eq!(prepare(2).err(), Some(-13));
    let prepared = prepare(1).unwrap();
    video(&p, &rx);
    assert_eq!(p.attach(91, prepared), Err(subs::CHANGED));
    assert_eq!(p.get("track-list/count").as_deref(), Some("2"));
    fs::remove_file(path).unwrap();
}

#[test]
fn fingerprints() {
    let (p, rx) = player(|id| Some((File::open("tests/media/video.mp4").ok()?, id == 1)));
    let direct = video(&p, &rx).fingerprint.unwrap();
    for (url, expected) in [("allplay://1", Some(direct)), ("allplay://2", None)] {
        p.command(&["loadfile", url]).unwrap();
        let s = wait(&rx, |e| e == Event::Loaded).1;
        assert_eq!(s.fingerprint, expected);
    }
}

#[test]
fn pgs_stream() {
    let path = temp("probe.sup");
    let mut data = Vec::new();
    // PGS composition and end segments. No bitmap rendering assertion on null VO.
    for pts in [9000u32, 90000, 180000, 270000] {
        for (kind, payload) in [
            (0x16, &b"\x02\xd0\x01\xe0\x10\0\0\x80\0\0\0"[..]),
            (0x80, &b""[..]),
        ] {
            data.extend(b"PG");
            data.extend(pts.to_be_bytes());
            data.extend([0, 0, 0, 0, kind]);
            data.extend((payload.len() as u16).to_be_bytes());
            data.extend(payload);
        }
    }
    fs::write(&path, data).unwrap();
    let file = path.clone();
    let (p, rx) = player(move |_| Some((File::open(&file).ok()?, true)));
    let s = video(&p, &rx);
    let ready = p
        .subtitle_job(s.attempt, s.entry)
        .prepare(1, None, "track.sup", "ko", "", Path::new("."))
        .unwrap();
    p.attach(91, ready).unwrap();
    assert_eq!(reply(&rx), 0);
    assert_eq!(
        p.get("current-tracks/sub/codec").as_deref(),
        Some("hdmv_pgs_subtitle")
    );
    p.set("sid", "no").unwrap();
    assert!(!p.select_sub(s.attempt, s.entry, true, "1"));
    drop(p);
    fs::remove_file(path).unwrap();
}

#[test]
fn reread_secondary() {
    let (p, rx) = player(|_| {
        Some((
            File::open("tests/data/encoding/sample_utf8_nobom.srt").ok()?,
            true,
        ))
    });
    let s = video(&p, &rx);
    for id in 1..=3 {
        let mut job = p.subtitle_job(s.attempt, s.entry);
        if id == 3 {
            job.encoding = "UTF-8".into();
        }
        p.attach(
            91,
            job.prepare(id, None, "sample.srt", "ko", "", Path::new("."))
                .unwrap(),
        )
        .unwrap();
        assert_eq!(reply(&rx), 0);
        if id == 2 {
            assert!(p.select_sub(s.attempt, s.entry, false, "1"));
            assert!(p.select_sub(s.attempt, s.entry, true, "2"));
        }
    }
    assert_eq!(p.get("sid").as_deref(), Some("1"));
    assert_eq!(p.get("secondary-sid").as_deref(), Some("2"));
    assert!(!p.select_sub(s.attempt + 1, s.entry, true, "3"));
    assert!(!p.select_sub(s.attempt, s.entry + 1, true, "3"));
    assert!(p.select_sub(s.attempt, s.entry, true, "3"));
    p.command(&["sub-remove", "2"]).unwrap();
    assert_eq!(p.get("sid").as_deref(), Some("1"));
    assert_eq!(p.get("secondary-sid").as_deref(), Some("3"));
}

#[test]
fn vobsub_pair_cache() {
    let dir = temp("vob");
    fs::create_dir(&dir).unwrap();
    let idx = dir.join("disc.idx");
    let sub = idx.with_extension("sub");
    fs::write(&idx,"# VobSub index file, v7 (do not modify this line!)\nsize: 720x480\nid: en, index: 0\ntimestamp: 00:00:00:100, filepos: 000000000\n").unwrap();
    // One private_stream_1 packet with a tiny DVD subpicture.
    let mut packet=b"\0\0\x01\xba\x44\0\x04\0\x04\x01\x01\x89\xc3\xf8\0\0\x01\xbd\0\x2d\x80\x80\x05\x21\0\x01\0\x01\x20\x00\x24\x00\x06\x99\x99\x00\x00\x00\x1e\x01\x03\x00\x10\x04\x00\xf0\x05\x06\x40\x65\x06\x40\x65\x06\x00\x04\x00\x05\xff\x01\x00\x00\x1e\x02\xff".to_vec();
    packet.resize(2048, 255);
    fs::write(&sub, packet).unwrap();
    let folder = dir.clone();
    let (p, rx) = player(move |id| {
        Some((
            File::open(folder.join(if id == 1 { "disc.idx" } else { "disc.sub" })).ok()?,
            true,
        ))
    });
    let mut s = video(&p, &rx);
    // An abandoned worker keeps a Registry clone, but must not extend the cache lifetime.
    let _old_job = p.subtitle_job(s.attempt, s.entry);
    p.subtitle(91, s.entry, "allplay://1").unwrap();
    let rc = reply(&rx);
    println!("idx without sibling: {rc}");
    assert!(rc < 0);
    for round in 0..2 {
        let prepared = p
            .subtitle_job(s.attempt, s.entry)
            .prepare(1, Some(2), "disc.idx", "en", "", &dir)
            .unwrap();
        p.attach(91, prepared).unwrap();
        assert_eq!(reply(&rx), 0);
        assert_eq!(
            p.get("current-tracks/sub/codec").as_deref(),
            Some("dvd_subtitle")
        );
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 3);
        if round == 0 {
            s = video(&p, &rx);
            assert_eq!(fs::read_dir(&dir).unwrap().count(), 2);
        }
    }
    drop(p);
    fs::remove_file(idx).unwrap();
    fs::remove_file(sub).unwrap();
    fs::remove_dir(dir).unwrap();
}

#[test]
fn changed_during_open() {
    let (begun, started) = channel();
    let (go, gate) = channel();
    let gate = std::sync::Mutex::new(gate);
    let (p, rx) = player(move |_| {
        begun.send(()).unwrap();
        gate.lock().unwrap().recv_timeout(LIMIT).unwrap();
        Some((
            File::open("tests/data/encoding/sample_cp949.srt").ok()?,
            true,
        ))
    });
    let s = video(&p, &rx);
    let job = p.subtitle_job(s.attempt, s.entry);
    let worker = thread::spawn(move || job.prepare(1, None, "file.srt", "ko", "", Path::new(".")));
    started.recv_timeout(LIMIT).unwrap();
    let now = video(&p, &rx);
    assert_ne!(s.entry, now.entry);
    go.send(()).unwrap();
    assert_eq!(worker.join().unwrap().err(), Some(subs::CHANGED));
    assert_eq!(p.get("track-list/count").as_deref(), Some("2"));
}

#[test]
fn review_nul_keeps_later_cue() {
    let path = temp("nul.srt");
    fs::write(
        &path,
        "1\n00:00:00,000 --> 00:00:01,000\n가\0나\n\n2\n00:00:02,000 --> 00:00:04,000\n뒤\n",
    )
    .unwrap();
    let source = path.clone();
    let (p, rx) = player(move |_| Some((File::open(&source).ok()?, false)));
    let s = video(&p, &rx);
    p.attach(
        91,
        p.subtitle_job(s.attempt, s.entry)
            .prepare(1, None, "nul.srt", "", "", Path::new("."))
            .unwrap(),
    )
    .unwrap();
    assert_eq!(reply(&rx), subs::REPLACED);
    assert_eq!(seek(&p, &rx, "2.5").trim(), "뒤");
    fs::remove_file(path).unwrap();
}

#[test]
fn review_sami_boundaries() {
    let text="<SAMI><HEAD><STYLE>.krcc2 {lang:ja;} .krcc {lang:ko;}</STYLE></HEAD><BODY>\n<SYNC Start=100><P data-class=encc Class=KRCC>첫<P\r\nClass=KRCC>둘<P\tClass=ENCC>English\n<SYNC Start=2000><P>&nbsp;\n<SYNC Start=4000><P Class=KRCC>셋<P Class=ENCC>Again\n<SYNC Start=5000><P>&nbsp;</BODY></SAMI>";
    let path = temp("boundary.smi");
    fs::write(&path, text).unwrap();
    let source = path.clone();
    let (p, rx) = player(move |_| Some((File::open(&source).ok()?, false)));
    let s = video(&p, &rx);
    p.attach(
        91,
        p.subtitle_job(s.attempt, s.entry)
            .prepare(1, None, "boundary.smi", "ko", "", Path::new("."))
            .unwrap(),
    )
    .unwrap();
    assert_eq!(reply(&rx), 0);
    assert_eq!(p.get("track-list/count").as_deref(), Some("4"));
    let selected = p.get("sid").unwrap();
    let mut urls = std::collections::HashSet::new();
    for (lang, value) in [("ko", "첫\n둘"), ("en", "English")] {
        let i = (2..=3)
            .find(|i| p.get(&format!("track-list/{i}/lang")).as_deref() == Some(lang))
            .unwrap();
        let url = p.get(&format!("track-list/{i}/external-filename")).unwrap();
        assert!(url.starts_with("allplay://sub/1-") && urls.insert(url));
        let id = p.get(&format!("track-list/{i}/id")).unwrap();
        assert_eq!(selected == id, lang == "ko");
        p.set("sid", &id).unwrap();
        assert_eq!(seek(&p, &rx, "1").trim(), value);
        assert_eq!(seek(&p, &rx, "2.5").trim(), "");
    }
    p.set("sid", &selected).unwrap();
    assert_eq!(seek(&p, &rx, "1").trim(), "첫\n둘");
    assert_eq!(p.get("track-list/count").as_deref(), Some("4"));
    fs::remove_file(path).unwrap();
}

#[test]
fn review_failed_pair_cleanup() {
    let dir = temp("badpair");
    fs::create_dir(&dir).unwrap();
    let src = dir.join("data");
    fs::write(&src, b"garbage").unwrap();
    let copy = src.clone();
    let (p, rx) = player(move |_| Some((File::open(&copy).ok()?, false)));
    let s = video(&p, &rx);
    let pair = || {
        p.subtitle_job(s.attempt, s.entry)
            .prepare(1, Some(2), "bad.idx", "", "", &dir)
    };
    p.attach(91, pair().unwrap()).unwrap();
    assert!(reply(&rx) < 0);
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
    File::create(&src).unwrap().set_len((4 << 20) + 1).unwrap();
    assert!(pair().is_err());
    assert_eq!(fs::read_dir(&dir).unwrap().count(), 1);
    fs::remove_file(src).unwrap();
    fs::remove_dir(dir).unwrap();
}

#[test]
fn review_dense_and_size() {
    let path = temp("huge.srt");
    File::create(&path).unwrap().set_len((4 << 20) + 1).unwrap();
    let src = path.clone();
    let (p, rx) = player(move |_| Some((File::open(&src).ok()?, false)));
    let s = video(&p, &rx);
    for ext in ["srt", "vtt", "smi", "sub", "ass", "ssa"] {
        assert_eq!(
            p.subtitle_job(s.attempt, s.entry)
                .prepare(1, None, &format!("x.{ext}"), "", "", Path::new("."))
                .is_ok(),
            matches!(ext, "ass" | "ssa"),
            "{ext}"
        );
    }
    fs::remove_file(path).unwrap();
    assert!(subs::convert("x.sub", "{1}{2}a\n".repeat(50001), 25.).is_err());
    assert!(subs::convert("x.sub", format!("{{1}}{{2}}{}", "x".repeat(4 << 20)), 25.).is_err());
    let v = subs::convert(
        "x.sub",
        "{1}{1}25,0\n{0}{0}10\n{25}{50}a\n{5}{5}b".into(),
        15.,
    )
    .unwrap();
    assert!(v[0].text.contains("00:00:01,000 --> 00:00:02,000"));
}

#[test]
fn fill_keeps_current_without_opening_peers() {
    let (p, rx) = player(|_| panic!("unexpected open"));
    let s = video(&p, &rx);
    for (i, mode) in [
        (3, "append"),
        (4, "append"),
        (1, "insert-at"),
        (0, "insert-at"),
    ] {
        p.tagged(
            100 + i,
            &[
                "loadfile",
                &format!("allplay://{i}"),
                mode,
                if i < 2 { "0" } else { "-1" },
            ],
        )
        .unwrap();
    }
    assert_eq!(p.get("playlist-count").unwrap(), "5");
    let rows = p.playlist_snapshot();
    assert_eq!(
        rows.iter().map(|r| r.1).collect::<Vec<_>>(),
        vec![100, 101, 0, 103, 104]
    );
    assert_eq!(rows[2].0, s.entry);
    assert_eq!(rows[3].2, "allplay://3");
    assert_eq!(p.get("playlist-playing-pos").unwrap(), "2");
    assert_eq!(p.get("playlist/2/id").unwrap(), s.entry.to_string());
    for i in [0, 1, 3, 4] {
        assert_eq!(
            p.get(&format!("playlist/{i}/filename")).unwrap(),
            format!("allplay://{i}")
        );
    }
    p.command(&["playlist-shuffle"]).unwrap();
    let pos = p
        .get("playlist-playing-pos")
        .unwrap()
        .parse::<usize>()
        .unwrap();
    assert_eq!(p.playlist_snapshot()[pos].0, s.entry);
    assert_eq!(p.get("playlist-count").unwrap(), "5");
    assert!(!rx.try_iter().any(|(e, _)| matches!(e, Event::Loaded)));
}
