use allplay_core::viz::signals::Signals;
use std::{
    io::Write,
    process::{Command, Stdio},
};

#[test]
fn prototype() {
    let samples = Command::new("node")
        .args(["tests/signals.mjs", "inputs"])
        .output()
        .unwrap();
    assert!(
        samples.status.success(),
        "{}",
        String::from_utf8_lossy(&samples.stderr)
    );
    assert!(!samples.stdout.is_empty() && samples.stdout.len().is_multiple_of(16 * 8));
    let mut s = Signals::default();
    let mut bytes = Vec::new();
    let mut write = |v: f64| bytes.extend_from_slice(&v.to_le_bytes());
    for row in samples.stdout.as_chunks::<128>().0 {
        let mut values = row
            .as_chunks::<8>()
            .0
            .iter()
            .copied()
            .map(f64::from_le_bytes);
        if values.next().unwrap() == 1. {
            s.reset();
        }
        s.push(&std::array::from_fn(|_| values.next().unwrap()));
        for x in s.level.into_iter().chain(s.hit) {
            write(x as f64);
        }
        for x in [
            s.t,
            s.kick,
            s.loud,
            s.slow,
            s.energy,
            s.bright,
            s.low,
            s.quiet,
            s.beat,
            s.silent_for,
            s.section as f64,
            s.kick_intervals() as f64,
            s.onsets.len() as f64,
        ] {
            write(x);
        }
        for hit in &s.onsets {
            write(hit.band as f64);
            write(hit.strength);
        }
    }
    let mut check = Command::new("node")
        .arg("tests/signals.mjs")
        .stdin(Stdio::piped())
        .spawn()
        .unwrap();
    check.stdin.take().unwrap().write_all(&bytes).unwrap();
    assert!(check.wait().unwrap().success());
}
