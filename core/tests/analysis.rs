use allplay_core::{viz::signals::Row, Engine, Event};
use std::{
    f64::consts::TAU,
    fs,
    path::Path,
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

// FFmpeg logs are routed process-wide in the PC DLL.
static SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());
const EQ:&str="@eq:lavfi=[aformat=sample_fmts=fltp,equalizer=f=100:width_type=o:width=2:g=12,ametadata=mode=add:key=allplay:value=81]";

fn tone(hz: u32, ch: u16, float: bool) -> Vec<u8> {
    let size = if float { 4 } else { 2 };
    let block = ch * size;
    let len = hz * block as u32;
    let mut wav = b"RIFF".to_vec();
    wav.extend((len + 36).to_le_bytes());
    wav.extend(b"WAVEfmt \x10\0\0\0");
    wav.extend((if float { 3u16 } else { 1 }).to_le_bytes());
    wav.extend(ch.to_le_bytes());
    wav.extend(hz.to_le_bytes());
    wav.extend(len.to_le_bytes());
    wav.extend(block.to_le_bytes());
    wav.extend((8 * size).to_le_bytes());
    wav.extend(b"data");
    wav.extend(len.to_le_bytes());
    for i in 0..hz {
        for c in 0..ch {
            let x = (TAU * 100. * i as f64 / hz as f64).sin() * (0.08 + 0.01 * c as f64);
            if float {
                wav.extend((x as f32).to_le_bytes());
            } else {
                wav.extend(((x * 32767.).round() as i16).to_le_bytes());
            }
        }
    }
    wav
}
fn render(input: &Path, eq: &str, extract: bool) -> (Vec<u8>, Vec<Row>) {
    let out = input.with_extension("raw");
    let (tx, rx) = mpsc::channel();
    let p = Engine::new(
        &[
            ("config", "no"),
            ("vo", "null"),
            ("ao", "pcm"),
            ("ao-pcm-file", out.to_str().unwrap()),
            ("ao-pcm-waveheader", "no"),
            ("audio-channels", "auto"),
            ("untimed", "yes"),
        ],
        Box::new(|_| None),
        move |e, _| {
            if let Event::End { reason, .. } = e {
                let _ = tx.send(reason);
            }
        },
    )
    .unwrap();
    p.audio_filters(eq, extract).unwrap();
    p.command(&["loadfile", input.to_str().unwrap()]).unwrap();
    assert_eq!(rx.recv_timeout(Duration::from_secs(2)).unwrap(), 0);
    if extract {
        let deadline = Instant::now() + Duration::from_millis(500);
        while p.signal_count() < 50 && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(2));
        }
    }
    let rows = p.signal_rows();
    drop(p);
    let pcm = fs::read(&out).unwrap();
    fs::remove_file(out).unwrap();
    (pcm, rows)
}
#[test]
fn pcm_and_pre_eq() {
    let _lock = SERIAL.lock().unwrap();
    let input = std::env::temp_dir().join(format!("allplay-branches-{}.wav", std::process::id()));
    for (rate, channels, float) in [
        (16000, 1, false),
        (44100, 2, false),
        (48000, 2, true),
        (48000, 6, false),
    ] {
        let wav = tone(rate, channels, float);
        fs::write(&input, &wav).unwrap();
        let (base, _) = render(&input, "", false);
        let (pcm, rows) = render(&input, "", true);
        println!(
            "{rate} Hz channels={channels} float={float} bytes={} rows={}",
            pcm.len(),
            rows.len()
        );
        assert_eq!(base.len(), wav.len() - 44);
        assert!(base == wav[44..], "baseline not native PCM");
        assert!(pcm == base, "analysis changed PCM");
        assert_eq!(rows.len(), 50);
        for row in &rows[3..48] {
            assert!(
                row[2] > row[1] && row[2] > row[3] && row[2] > -40.,
                "{row:?}"
            );
        }
        if rate == 44100 {
            let (eq, _) = render(&input, EQ, false);
            let (both, pre) = render(&input, EQ, true);
            assert!(eq != base && eq == both, "analysis changed EQ");
            assert!(rows == pre, "EQ changed analysis");
        }
    }
    fs::remove_file(input).unwrap();
}

#[test]
fn presentation_clock() {
    let _lock = SERIAL.lock().unwrap();
    let p = Engine::new(
        &[("config", "no"), ("ao", "null"), ("vo", "null")],
        Box::new(|_| None),
        |_, _| {},
    )
    .unwrap();
    p.audio_filters("", true).unwrap();
    let input = p.signal_input().unwrap();
    p.command(&["loadfile", "tests/media/plain.mp3"]).unwrap();
    let wait = |low: f64, high: f64| {
        let start = Instant::now();
        let mut last = None;
        loop {
            thread::sleep(Duration::from_millis(15));
            let sample = input.sample(Instant::now(), 0.);
            for row in sample.rows {
                assert!(row[0] <= sample.aim.unwrap());
                last = Some(row[0]);
            }
            if let (Some(pts), Some(row)) = (sample.aim, last) {
                if pts >= low && pts < high && pts - row < 0.08 && !sample.paused {
                    println!("aim={pts:.4} row={row:.4} serial={}", sample.serial);
                    return sample.serial;
                }
            }
            assert!(
                start.elapsed() < Duration::from_secs(2),
                "aim={:?} row={:?} paused={} mpv={:?}",
                sample.aim,
                last,
                sample.paused,
                p.get("audio-pts")
            );
        }
    };
    let before = wait(0.3, 1.5);
    p.set("pause", "yes").unwrap();
    thread::sleep(Duration::from_millis(120));
    let now = Instant::now();
    let a = input.sample(now, 0.);
    assert!(a.paused);
    assert_eq!(a.aim, input.sample(now + Duration::from_secs(1), 0.).aim);
    p.set("speed", "1.5").unwrap();
    p.command(&["seek", "2", "absolute+exact"]).unwrap();
    p.set("pause", "no").unwrap();
    let after = wait(2.2, 3.5);
    assert!(after > before);
    let a = input.sample(Instant::now(), 0.);
    let b = input.sample(Instant::now(), 0.1);
    assert!((b.aim.unwrap() - a.aim.unwrap() - 0.15).abs() < 0.01);
    p.command(&["seek", "0", "absolute+exact"]).unwrap();
    assert!(wait(0.2, 1.0) > after);
}

#[test]
fn failed_eq_recovers_extraction() {
    let _guard = SERIAL.lock().unwrap();
    let (tx, rx) = mpsc::channel();
    let p = Engine::new(
        &[
            ("config", "no"),
            ("vo", "null"),
            ("ao", "null"),
            ("loop-file", "inf"),
        ],
        Box::new(|_| None),
        move |e, _| {
            if e == Event::Loaded {
                let _ = tx.send(());
            }
        },
    )
    .unwrap();
    p.command(&["loadfile", "tests/media/plain.mp3"]).unwrap();
    rx.recv_timeout(Duration::from_secs(2)).unwrap();
    let mut fx = allplay_core::audio::Sound {
        gains: [3; 10],
        rate: 48000,
        night: false,
        replay_db: 0.,
    };
    let graph = fx.graph().replace("REV", "66");
    p.audio_filters(&graph, true).unwrap();
    let wait = |f: &dyn Fn() -> bool| {
        let start = Instant::now();
        while !f() {
            assert!(start.elapsed() < Duration::from_secs(2));
            thread::sleep(Duration::from_millis(15));
        }
    };
    wait(&|| p.get("af-metadata/eq/allplay").as_deref() == Some("66"));
    let old = fx.clone();
    fx.gains[2] = 5;
    fx.night = true;
    assert!(fx.tune(&old, |a| p.command(a).is_ok()));
    let bad = graph
        .replace("value=66", "value=67")
        .replace("alimiter=", "no_such_filter=");
    for extract in [true, false] {
        let _ = p.audio_filters(&bad, extract);
        thread::sleep(Duration::from_millis(100));
        assert_ne!(p.get("af-metadata/eq/allplay").as_deref(), Some("67"));
    }
    p.audio_filters("", true).unwrap();
    let n = p.signal_count();
    wait(&|| p.signal_count() > n + 1);
    eprintln!("restored @viz rows {n} -> {}", p.signal_count());
}

#[test]
fn live_levels_after_seek_and_reselect() {
    let _guard = SERIAL.lock().unwrap();
    for extract in [false, true] {
        let (tx, rx) = mpsc::channel();
        let p = Engine::new(
            &[("config", "no"), ("vo", "null"), ("ao", "null")],
            Box::new(|_| None),
            move |e, _| {
                if matches!(e, Event::Loaded | Event::Seeked | Event::AudioFormat) {
                    let _ = tx.send(e);
                }
            },
        )
        .unwrap();
        p.command(&[
            "loadfile",
            "av://lavfi:sine=frequency=1000:sample_rate=48000:duration=20",
        ])
        .unwrap();
        assert_eq!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            Event::Loaded
        );
        let mut fx = allplay_core::audio::Sound {
            rate: 48000,
            gains: [1, 0, 0, 0, 0, 0, 0, 0, 0, 0],
            night: false,
            replay_db: 0.,
        };
        let install = |f: &allplay_core::audio::Sound| {
            let graph = f
                .graph()
                .replace("REV", "15")
                .replace("latency=1]", "latency=1,astats=metadata=1:reset=1]");
            p.audio_filters(&graph, extract).unwrap();
        };
        let level = || {
            thread::sleep(Duration::from_millis(320));
            p.get("af-metadata/eq/lavfi.astats.Overall.Peak_level")
                .unwrap()
                .parse::<f64>()
                .unwrap()
        };
        install(&fx);
        let before = level();
        let old = fx.clone();
        fx.gains[5] = -12;
        assert!(fx.tune(&old, |args| p.command(args).is_ok()));
        let tuned = level();
        assert!(tuned < before - 11.5);
        for seek in [true, false] {
            while rx.try_recv().is_ok() {}
            if seek {
                p.command(&["seek", "1", "absolute+exact"]).unwrap();
            } else {
                p.set("aid", "no").unwrap();
                thread::sleep(Duration::from_millis(90));
                while rx.try_recv().is_ok() {}
                p.set("aid", "1").unwrap();
            }
            let event = rx.recv_timeout(Duration::from_secs(2)).unwrap();
            assert!(matches!(event, Event::Seeked | Event::AudioFormat));
            install(&fx);
            let after = level();
            eprintln!("viz={extract} {event:?} base={before} tuned={tuned} after={after}");
            assert!((after - tuned).abs() < 0.05);
        }
    }
}
