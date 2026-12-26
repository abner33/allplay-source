//! Windows: add the folder with libmpv-2.dll to PATH before cargo test.
use allplay_core::{Engine, Event, Snapshot};
use std::{
    fs::{self, File},
    sync::{
        atomic::{AtomicUsize, Ordering::Relaxed},
        mpsc, Arc,
    },
    time::{Duration, Instant},
};

fn wav() -> Vec<u8> {
    // 10 s, mono 8 kHz PCM. No fixtures or installed codecs required.
    let mut data = b"RIFF".to_vec();
    data.extend(160036u32.to_le_bytes());
    data.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    data.extend(8000u32.to_le_bytes());
    data.extend(16000u32.to_le_bytes());
    data.extend(b"\x02\0\x10\0data");
    data.extend(160000u32.to_le_bytes());
    data.resize(160044, 0);
    data
}

#[test]
fn playback() {
    let (done, watchdog) = mpsc::channel();
    std::thread::spawn(move || {
        if matches!(
            watchdog.recv_timeout(Duration::from_secs(45)),
            Err(mpsc::RecvTimeoutError::Timeout)
        ) {
            eprintln!("mpv timed out");
            std::process::exit(1);
        }
    });
    let path = std::env::temp_dir().join(format!("allplay-{}.wav", std::process::id()));
    fs::write(&path, wav()).unwrap();
    let opts = [
        ("vo", "null"),
        ("ao", "null"),
        ("config", "no"),
        ("terminal", "no"),
    ];
    let opens = Arc::new(AtomicUsize::new(0));
    let file = path.clone();
    let count = opens.clone();
    let (tx, rx) = mpsc::channel();
    let player = Engine::new(
        &opts,
        Box::new(move |id| {
            if id != 42 {
                return None;
            }
            count.fetch_add(1, Relaxed);
            File::open(&file).ok().map(|f| (f, false))
        }),
        move |event, s| {
            let _ = tx.send((event, s.clone()));
        },
    )
    .unwrap();
    let wait = |condition: fn(Event, &Snapshot) -> bool| {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let (e, s) = rx
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                .unwrap();
            if condition(e, &s) {
                return (e, s);
            }
        }
    };
    for url in [path.to_str().unwrap(), "allplay://42"] {
        player.command(&["loadfile", url]).unwrap();
        let (_, s) = wait(|e, _| e == Event::Loaded);
        assert!((s.duration - 10.).abs() < 0.1);
        wait(|e, s| e == Event::Tick && s.time > 0. && s.time < 2.);
        player.command(&["seek", "6", "absolute+exact"]).unwrap();
        wait(|e, s| e == Event::Seeked && (6.0..8.0).contains(&s.time));
        wait(|e, s| e == Event::Tick && (6.0..8.0).contains(&s.time));
        println!("play and seek OK: {url}");
    }
    player.set("af","@eq:lavfi=[aformat=sample_fmts=fltp,equalizer=f=100:width_type=q:width=2:g=12,ametadata=mode=add:key=allplay:value=123]").unwrap();
    std::thread::sleep(Duration::from_millis(250));
    assert_eq!(player.get("af-metadata/eq/allplay").as_deref(), Some("123"));
    for _ in 1..500 {
        player
            .command(&["loadfile", "allplay://42", "append"])
            .unwrap();
    }
    assert_eq!(player.get("playlist-count").as_deref(), Some("500"));
    assert_eq!(opens.load(Relaxed), 1);
    println!("500 playlist entries, 1 stream opened");
    for url in [
        path.with_extension("missing").to_str().unwrap(),
        "allplay://99",
    ] {
        player.command(&["loadfile", url]).unwrap();
        let (end, _) = wait(|e, _| matches!(e,Event::End{reason:4,error} if error<0));
        println!("{url}: {end:?}");
    }
    drop(player);
    for _ in 0..10 {
        let p = Engine::new(&opts, Box::new(|_| None), |_, _| {}).unwrap();
        p.command(&["loadfile", path.to_str().unwrap()]).unwrap();
    }
    fs::remove_file(path).unwrap();
    println!("10 create/load/destroy cycles OK");
    done.send(()).unwrap();
}
