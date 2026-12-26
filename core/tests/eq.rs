use allplay_core::{Engine, Event};
use std::{f64::consts::TAU, fs, sync::mpsc, time::Duration};

// -12 dB after the EQ exposes clipping inside the graph independently of the DAC.
fn measure(float: bool) -> (f64, f64) {
    let stem = std::env::temp_dir().join(format!("allplay-eq-{}-{float}", std::process::id()));
    let input = stem.with_extension("wav");
    let output = stem.with_extension("pcm");
    let mut wav = b"RIFF".to_vec();
    wav.extend(32036u32.to_le_bytes());
    wav.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    wav.extend(8000u32.to_le_bytes());
    wav.extend(16000u32.to_le_bytes());
    wav.extend(b"\x02\0\x10\0data");
    wav.extend(32000u32.to_le_bytes());
    for i in 0..16000 {
        let sample = (0.9 * 32767. * (TAU * i as f64 / 80.).sin()).round() as i16;
        wav.extend(sample.to_le_bytes());
    }
    fs::write(&input, wav).unwrap();
    let start = if float {
        "aformat=sample_fmts=fltp,"
    } else {
        ""
    };
    let graph =
        format!("lavfi=[{start}equalizer=f=100:width_type=o:width=2:g=12],lavfi=[volume=-12dB]");
    let (tx, rx) = mpsc::channel();
    let engine = Engine::new(
        &[
            ("vo", "null"),
            ("ao", "pcm"),
            ("ao-pcm-file", output.to_str().unwrap()),
            ("ao-pcm-waveheader", "no"),
            ("audio-channels", "mono"),
            ("audio-format", "s16"),
            ("audio-samplerate", "8000"),
            ("af", &graph),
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
    engine
        .command(&["loadfile", input.to_str().unwrap()])
        .unwrap();
    assert_eq!(rx.recv_timeout(Duration::from_secs(5)).unwrap(), 0);
    drop(engine);
    let data = fs::read(&output).unwrap();
    fs::remove_file(input).unwrap();
    fs::remove_file(output).unwrap();
    let samples = &data[8000..24000];
    let (mut sin, mut cos, mut power, mut peak) = (0., 0., 0., 0.0f64);
    for (i, b) in samples.as_chunks::<2>().0.iter().enumerate() {
        let x = i16::from_le_bytes([b[0], b[1]]) as f64 / 32768.;
        let theta = TAU * i as f64 / 80.;
        sin += x * theta.sin();
        cos += x * theta.cos();
        power += x * x;
        peak = peak.max(x.abs());
    }
    let fundamental = 2. * (sin * sin + cos * cos) / 8000.;
    (peak, 10. * ((power - fundamental) / fundamental).log10())
}

#[test]
fn eq_headroom() {
    let old = measure(false);
    let new = measure(true);
    println!("peak and THD+N dB: s16={old:?}, fltp={new:?}");
    assert!(old.1 > -30. && new.1 < -75. && (new.0 - 0.9).abs() < 0.01);
}
