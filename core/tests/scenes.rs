use allplay_core::viz::{scenes::Scenes, signals::Signals};
use std::process::Command;
#[test]
fn shader_inputs() {
    let js = Command::new("node")
        .arg("tests/scenes.mjs")
        .output()
        .unwrap();
    assert!(
        js.status.success(),
        "{}",
        String::from_utf8_lossy(&js.stderr)
    );
    let mut s = Signals::default();
    let mut scenes = Scenes::default();
    let mut calm = false;
    let mut expected = Vec::new();
    let mut frames = 0;
    let mut count = 0;
    let mut max = 0f64;
    for line in std::str::from_utf8(&js.stdout).unwrap().lines() {
        let mut fields = line.split_whitespace();
        let name = fields.next().unwrap();
        let v: Vec<f64> = fields.map(|x| x.parse().unwrap()).collect();
        match name {
            "begin" => {
                calm = v[0] != 0.;
                s = Signals::default();
                scenes = Scenes::default();
            }
            "row" => {
                s.push(v[1..].try_into().unwrap());
                scenes.update(&s, v[0], [1., 2.], calm);
            }
            "history" => {
                assert!(expected.is_empty());
                assert_eq!(scenes.history.map(f64::from).as_slice(), v);
                frames += 1;
            }
            _ => {
                if expected.is_empty() {
                    expected = (0..6)
                        .flat_map(|i| scenes.passes(i, [1., 2.], 720., calm, false))
                        .collect();
                    expected.reverse();
                }
                let p = expected.pop().unwrap();
                assert_eq!(name, p.name);
                assert_eq!(
                    &v[..3],
                    &[p.count as f64, p.blend as f64, p.vertices as f64]
                );
                let values: Vec<_> = p
                    .uniforms
                    .into_iter()
                    .flat_map(|(_, x)| x)
                    .chain(p.data)
                    .collect();
                assert_eq!(v.len(), values.len() + 3);
                for (i, (&a, &b)) in v[3..].iter().zip(&values).enumerate() {
                    let diff = (a - b as f64).abs();
                    max = max.max(diff);
                    count += 1;
                    assert!(diff <= 1e-5, "{name} frame {frames} index {i} {a} vs {b}");
                }
            }
        }
    }
    assert!(frames >= 240);
    println!("{frames} frames, {count} values max {max}");
}

#[test]
fn audible_kick_rate() {
    use allplay_core::viz::scenes::Listening;
    let mut s = Signals::default();
    for (interval, few) in [(0, true), (60, false), (100, false), (120, true)] {
        let mut a = Listening::default();
        s.silent_for = 1.;
        for _ in 0..5000 {
            assert_eq!(a.hear(&s), None);
        }
        s.silent_for = 0.;
        for i in 0..1010 {
            s.kick = if interval != 0 && i % interval == 0 {
                0.5
            } else {
                0.
            };
            assert_eq!(a.hear(&s), (i == 999).then_some(few));
        }
        s.kick = 1.;
        for _ in 0..5000 {
            assert_eq!(a.hear(&s), None);
        }
    }
}
