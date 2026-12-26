#![cfg(windows)]
use allplay_core::audio::Sound;
use std::{f64::consts::TAU, fs, path::Path, process::Command};

fn mpv(dir: &Path, args: &[&str]) {
    let out = Command::new(std::env::var("MPV").unwrap_or_else(|_| "mpv".into()))
        .current_dir(dir)
        .env_remove("PWD")
        .args([
            "--no-config",
            "--no-video",
            "--replaygain=no",
            "--gapless-audio=weak",
        ])
        .args(args)
        .output()
        .unwrap();
    assert!(
        out.status.success(),
        "{}",
        String::from_utf8_lossy(&out.stdout)
    );
}
fn render(dir: &Path, graph: &str, files: &[&str]) -> Vec<f64> {
    let af = format!("--af={}", graph.replace("REV", "1"));
    let mut args = vec![
        "--ao=pcm",
        "--ao-pcm-waveheader=no",
        "--ao-pcm-file=result.raw",
        "--audio-format=float",
        "--audio-channels=mono",
    ];
    if !graph.is_empty() {
        args.push(&af);
    }
    args.extend(files);
    mpv(dir, &args);
    fs::read(dir.join("result.raw"))
        .unwrap()
        .chunks_exact(4)
        .map(|b| f32::from_le_bytes(b.try_into().unwrap()) as f64)
        .collect()
}
fn write_wav(dir: &Path, rate: u32, raw: Vec<u8>) {
    let len = raw.len() as u32;
    let mut wav = b"RIFF".to_vec();
    wav.extend((36 + len).to_le_bytes());
    wav.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    wav.extend(rate.to_le_bytes());
    wav.extend((rate * 2).to_le_bytes());
    wav.extend(b"\x02\0\x10\0data");
    wav.extend(len.to_le_bytes());
    wav.extend(raw);
    fs::write(dir.join("input.wav"), wav).unwrap();
}
fn ratio(signal: &[f64], reference: &[f64]) -> f64 {
    assert_eq!(signal.len(), reference.len());
    let diff: f64 = signal
        .iter()
        .zip(reference)
        .map(|(x, y)| (x - y).powi(2))
        .sum();
    10. * (diff / signal.iter().map(|x| x * x).sum::<f64>()).log10()
}
#[test]
fn flac_headroom_and_gapless() {
    let dir = std::env::temp_dir().join(format!("allplay-dsp-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let mut p = Sound {
        gains: [12; 10],
        night: false,
        replay_db: 0.,
        rate: 48000,
    };
    let mut original = Vec::new();
    for name in ["tone.flac", "pink.flac"] {
        let mut seed = 37u32;
        let mut rows = [0.; 15];
        let mut samples: Vec<f64> = (1usize..=4608 * 30)
            .map(|i| {
                if name == "tone.flac" {
                    return (TAU * i as f64 / 12.).sin();
                }
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                rows[(i.trailing_zeros() as usize).min(14)] = seed as i32 as f64;
                rows.iter().sum()
            })
            .collect();
        let max = samples.iter().fold(0f64, |m, x| m.max(x.abs()));
        let mut raw = Vec::new();
        for x in &mut samples {
            let q = (*x / max * 32767.).round() as i16;
            raw.extend(q.to_le_bytes());
            *x = q as f64 / 32768.;
        }
        write_wav(&dir, 48000, raw);
        mpv(
            &dir,
            &[
                "--oac=flac",
                "--audio-format=s16",
                &format!("--o={name}"),
                "input.wav",
            ],
        );
        original.extend(samples.iter().copied());
        let g = p.graph();
        let y = render(&dir, &g, &[name]);
        let no_limit = render(
            &dir,
            &format!("{}]", g.split(",alimiter=").next().unwrap()),
            &[name],
        );
        let peak = y.iter().fold(0f64, |m, x| m.max(x.abs()));
        let clip = ratio(&y, &no_limit);
        eprintln!(
            "{name} n={} peak={peak} limiter residual {clip} dB",
            y.len()
        );
        assert!(peak < 0.89 && clip < -100.);
        let s = &y[24000..120000];
        let reference: Vec<_> = if name == "tone.flac" {
            let mut period = [0.; 12];
            for (i, v) in s.iter().enumerate() {
                period[i % 12] += v / 8000.;
            }
            let dot = |ph: f64| {
                period
                    .iter()
                    .enumerate()
                    .map(|(i, v)| v * (TAU * i as f64 / 12. + ph).sin())
                    .sum::<f64>()
                    / 6.
            };
            let a = dot(0.);
            let b = dot(TAU / 4.);
            (0..s.len())
                .map(|i| {
                    let x = TAU * i as f64 / 12.;
                    a * x.sin() + b * x.cos()
                })
                .collect()
        } else {
            // Noise has no single fundamental. Measure nonlinearity vs half-level input.
            let low = render(
                &dir,
                &g.replace("volume@pre", "volume=0.5,volume@pre"),
                &[name],
            );
            low[24000..120000].iter().map(|v| v * 2.).collect()
        };
        let residual = ratio(s, &reference);
        eprintln!("{name} residual {residual} dB");
        assert!(residual < -80.);
    }
    p.gains = [0; 10];
    let flat = render(&dir, &p.graph(), &["tone.flac", "pink.flac"]);
    eprintln!(
        "gapless n={} expected={} error={}",
        flat.len(),
        original.len(),
        ratio(&flat, &original)
    );
    assert!(flat == original);
    for f in ["input.wav", "tone.flac", "pink.flac", "result.raw"] {
        fs::remove_file(dir.join(f)).unwrap();
    }
    fs::remove_dir(dir).unwrap();
}

#[test]
fn temporary_vo_detach_keeps_video() {
    use allplay_core::{Engine, Event};
    use std::{sync::mpsc, time::Duration};
    let (tx, rx) = mpsc::channel();
    let p = Engine::new(
        &[
            ("config", "no"),
            ("vo", "null"),
            ("ao", "null"),
            ("pause", "yes"),
        ],
        Box::new(|_| None),
        move |e, s| {
            if matches!(e, Event::Loaded | Event::Reclassified) {
                let _ = tx.send((s.audio, s.attempt, s.entry));
            }
        },
    )
    .unwrap();
    p.command(&["loadfile", "tests/media/video.mp4"]).unwrap();
    let (audio, attempt, entry) = rx.recv_timeout(Duration::from_secs(2)).unwrap();
    assert!(!audio);
    assert_eq!(p.position_for(attempt, entry), 0);
    assert_eq!(p.position_for(attempt, entry + 1), -1);
    let vid = p.get("vid").unwrap();
    p.set("file-local-options/vid", "no").unwrap();
    assert!(rx.recv_timeout(Duration::from_millis(440)).is_err());
    p.set("file-local-options/vid", &vid).unwrap();
    assert_eq!(p.get("vid").unwrap(), vid);
}

#[test]
fn near_nyquist_silence_and_bypass() {
    let dir = std::env::temp_dir().join(format!("allplay-impulse-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    for (rate, band) in [(32001u32, 9), (8001, 7), (32020, 9)] {
        let mut raw = vec![0; rate as usize * 4];
        let i = (rate / 4) as usize;
        raw[2 * i + 1] = 4;
        write_wav(&dir, rate, raw);
        let mut fx = Sound {
            rate,
            gains: [0; 10],
            replay_db: 0.,
            night: false,
        };
        fx.gains[band] = 12;
        let out = render(&dir, &fx.graph(), &["input.wav"]);
        eprintln!(
            "{rate}Hz n={} first={} impulse={} last={}",
            out.len(),
            out[0],
            out[i],
            out.last().unwrap()
        );
        assert_eq!(out.len(), rate as usize * 2);
        assert_eq!(out[i], 1. / 32.);
        assert_eq!(out.iter().filter(|&&x| x != 0.).count(), 1);
        assert!(fx.bypass() && fx.graph().is_empty());
        let old = fx.clone();
        fx.gains[band] = 0;
        assert!(fx.tune(&old, |_| panic!("inactive filter received command")));
        for gains in [[0, 0, 0, 0, 0, 12, 0, 0, 0, 0], [12; 10]] {
            fx.gains = gains;
            assert!(!fx.graph().contains(&format!("equalizer@b{band}=")));
            assert!(fx.peak().is_finite() && fx.peak() >= 11.99);
            let y = render(&dir, &fx.graph(), &["input.wav"]);
            assert!(y.iter().all(|v| v.abs() < 0.1));
            assert!(y[i].abs() > 0.001 && y[..i].iter().all(|v| *v == 0.));
        }
    }
    for f in ["input.wav", "result.raw"] {
        fs::remove_file(dir.join(f)).unwrap();
    }
    fs::remove_dir(dir).unwrap();
}

#[test]
fn night_transition_pcm() {
    use std::{thread::sleep, time::Duration};
    let dir = std::env::temp_dir().join(format!("ap-night-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    write_wav(
        &dir,
        48000,
        (0..144000)
            .flat_map(|i| ((30000. * (TAU * 47. * i as f64 / 48000.).sin()) as i16).to_le_bytes())
            .collect(),
    );
    let file = dir.join("night.raw");
    let e = allplay_core::Engine::new(
        &[
            ("config", "no"),
            ("ao", "pcm"),
            ("ao-pcm-file", file.to_str().unwrap()),
            ("ao-pcm-waveheader", "no"),
            ("audio-format", "float"),
            ("audio-channels", "mono"),
            ("vo", "null"),
        ],
        Box::new(|_| None),
        |_, _| {},
    )
    .unwrap();
    let mut fx = Sound {
        rate: 48000,
        gains: [0, 0, 0, 0, 0, 0, 0, 0, 0, 1],
        night: false,
        replay_db: 0.,
    };
    let g = fx
        .graph()
        .replace("REV", "15")
        .replace("latency=1]", "latency=1,arealtime]");
    e.audio_filters(&g, false).unwrap();
    e.command(&["loadfile", dir.join("input.wav").to_str().unwrap()])
        .unwrap();
    sleep(Duration::from_millis(500));
    for _ in 0..6 {
        let old = fx.clone();
        fx.night = !fx.night;
        assert!(fx.tune(&old, |a| e.command(a).is_ok()));
        sleep(Duration::from_millis(320));
    }
    sleep(Duration::from_millis(850));
    drop(e);
    let samples: Vec<_> = fs::read(file)
        .unwrap()
        .chunks_exact(4)
        .map(|x| f32::from_le_bytes(x.try_into().unwrap()))
        .collect();
    let step = samples
        .windows(2)
        .map(|x| (x[0] - x[1]).abs())
        .fold(0f32, f32::max);
    let peaks: Vec<_> = samples
        .chunks(4800)
        .map(|x| x.iter().copied().fold(0f32, f32::max))
        .collect();
    eprintln!("night step={step} peaks={peaks:.2?}");
    assert_eq!(samples.len(), 144000);
    assert!(
        step < 0.02
            && peaks[0] > 0.65
            && peaks.iter().any(|p| *p < 0.4)
            && peaks.last().unwrap() > &0.6
    );
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn eq_from_first_sample() {
    use allplay_core::{Engine, Event};
    use std::{sync::mpsc, time::Duration};
    let dir = std::env::temp_dir().join(format!("ap-boundary-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    write_wav(
        &dir,
        48000,
        (0..46080)
            .flat_map(|i| ((16000. * (TAU * 1000. * i as f64 / 48000.).sin()) as i16).to_le_bytes())
            .collect(),
    );
    let path = dir.join("input.wav");
    mpv(
        &dir,
        &[
            "--oac=flac",
            "--audio-format=s16",
            "--oset-metadata=REPLAYGAIN_TRACK_GAIN=-6.00 dB",
            "--o=tagged.flac",
            "input.wav",
        ],
    );
    for (extract, mode) in [(false, 1), (false, 0), (true, 1), (true, 0)] {
        let file = dir.join("two.raw");
        let (tx, rx) = mpsc::channel();
        let e = Engine::new(
            &[
                ("config", "no"),
                ("ao", "pcm"),
                ("ao-pcm-file", file.to_str().unwrap()),
                ("ao-pcm-waveheader", "no"),
                ("audio-format", "float"),
                ("audio-channels", "mono"),
                ("vo", "null"),
                ("idle", "yes"),
                ("reset-on-next-file", "af"),
                ("gapless-audio", "weak"),
            ],
            Box::new(|_| None),
            move |event, _| {
                if matches!(event, Event::Loaded | Event::End { .. }) {
                    let _ = tx.send(event);
                }
            },
        )
        .unwrap();
        let fx = Sound {
            rate: 48000,
            gains: [0, 0, 0, 0, 0, -12, 0, 0, 0, 0],
            night: false,
            replay_db: 0.,
        };
        let graph = fx.graph().replace("REV", "1");
        let tagged = dir.join("tagged.flac");
        e.next_sound(fx.clone(), 1 - mode);
        if extract {
            e.audio_filters("", true).unwrap();
        }
        e.set("pause", "yes").unwrap();
        e.command(&["loadfile", path.to_str().unwrap()]).unwrap();
        e.command(&["loadfile", tagged.to_str().unwrap(), "append"])
            .unwrap();
        for i in 0..2 {
            assert_eq!(
                rx.recv_timeout(Duration::from_secs(2)).unwrap(),
                Event::Loaded
            );
            if i == 0 {
                // Switch mode on untagged A after the preloaded hook ran.
                assert!(e.get("metadata/by-key/REPLAYGAIN_TRACK_GAIN").is_none());
                e.next_sound(fx.clone(), mode);
                e.set("pause", "no").unwrap();
            }
            assert!(matches!(
                rx.recv_timeout(Duration::from_secs(2)).unwrap(),
                Event::End { reason: 0, .. }
            ));
        }
        drop(e);
        let samples: Vec<_> = fs::read(file)
            .unwrap()
            .chunks_exact(4)
            .map(|x| f32::from_le_bytes(x.try_into().unwrap()) as f64)
            .collect();
        let first = render(&dir, &graph, &["input.wav"]);
        let tagged_graph = Sound {
            replay_db: if mode == 1 { -6. } else { 0. },
            ..fx
        }
        .graph()
        .replace("REV", "1");
        let reference = render(&dir, &tagged_graph, &["tagged.flac"]);
        assert_eq!(samples.len(), 92160);
        let second = &samples[46080..50880];
        let peak = |s: &[f64]| s.iter().copied().fold(0., f64::max);
        eprintln!(
            "extract={extract} mode={mode} samples={} second 100ms peak={} reference={}",
            samples.len(),
            peak(second),
            peak(&reference[..4800])
        );
        assert_eq!(
            second
                .iter()
                .zip(&reference)
                .filter(|(x, y)| x != y)
                .count(),
            0
        );
        assert!(samples[..46080] == first && samples[46080..] == reference);
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn selected_rate_from_first_sample() {
    use allplay_core::{Engine, Event};
    use std::{sync::mpsc, time::Duration};
    // 100ms mono PCM tracks 48k (default), 32001 and 8k. One +1024 sample at index 16.
    let input = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/media/rates.mka");
    let (tx, rx) = mpsc::channel();
    let player = Engine::new(
        &[
            ("config", "no"),
            ("ao", "null"),
            ("vo", "null"),
            ("pause", "yes"),
            ("keep-open", "yes"),
        ],
        Box::new(|_| None),
        move |event, _| {
            if event == Event::Loaded {
                tx.send(()).unwrap();
            }
        },
    )
    .unwrap();
    let mut common = Sound {
        rate: 48000,
        gains: [0; 10],
        night: false,
        replay_db: 0.,
    };
    common.gains[5] = 1;
    common.gains[9] = 12;
    player.next_sound(common.clone(), 0);
    player.set("aid", "1").unwrap();
    player
        .command(&["loadfile", input.to_str().unwrap()])
        .unwrap();
    rx.recv_timeout(Duration::from_secs(2)).unwrap();
    common.rate = 8000;
    assert!(player.adopt_sound(&common.graph(), false));
    for id in ["1", "2", "3"] {
        player.set("aid", id).unwrap();
        assert_eq!(player.sound_rate(), 8000);
        assert_eq!(player.get("aid").as_deref(), Some(id));
    }
    drop(player);
    for (aid, rate) in [("2", 32001), ("3", 8000)] {
        let out =
            std::env::temp_dir().join(format!("ap-selected-{}-{aid}.raw", std::process::id()));
        let (tx, rx) = mpsc::channel();
        let p = Engine::new(
            &[
                ("config", "no"),
                ("ao", "pcm"),
                ("ao-pcm-file", out.to_str().unwrap()),
                ("ao-pcm-waveheader", "no"),
                ("audio-format", "float"),
                ("audio-channels", "mono"),
                ("vo", "null"),
                ("reset-on-next-file", "af"),
                ("gapless-audio", "weak"),
            ],
            Box::new(|_| None),
            move |event, _| {
                if matches!(event, Event::Loaded | Event::End { .. }) {
                    let _ = tx.send(event);
                }
            },
        )
        .unwrap();
        let mut fx = Sound {
            rate: 48000,
            gains: [0, 0, 0, 0, 0, 0, 0, 0, 0, 12],
            night: false,
            replay_db: 0.,
        };
        p.next_sound(fx.clone(), 0);
        p.set("aid", aid).unwrap();
        p.command(&["loadfile", input.to_str().unwrap()]).unwrap();
        assert_eq!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            Event::Loaded
        );
        std::thread::sleep(Duration::from_millis(50));
        fx.rate = 8000;
        let adopted = p.adopt_sound(&fx.graph(), false);
        assert!(matches!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap(),
            Event::End { reason: 0, .. }
        ));
        drop(p);
        let y: Vec<_> = fs::read(&out)
            .unwrap()
            .chunks_exact(4)
            .map(|x| f32::from_le_bytes(x.try_into().unwrap()))
            .collect();
        fs::remove_file(out).unwrap();
        eprintln!(
            "aid={aid} adopted={adopted} samples={} first={} clipped={}",
            y.len(),
            y[0],
            y.iter().filter(|x| **x == -0.89).count()
        );
        assert!(adopted);
        assert_eq!(y.len(), rate as usize / 10);
        assert!(y
            .iter()
            .enumerate()
            .all(|(i, &v)| v == if i == 16 { 0.03125 } else { 0. }));
    }
}
