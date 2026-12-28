use allplay_core::{
    decode::{Action, Decoder, Device, Reason, Sample, Video},
    Engine,
};
use std::{
    thread,
    time::{Duration, Instant},
};

// watch.mp4 is a synthetic 180s navy AVC clip with silent AAC. Blur throttles
// decoding so select cannot drain the entire stream before the deadline.
fn stall(first: bool) {
    let filter = if first {
        "lavfi=[boxblur=5:3,select=0]"
    } else {
        "lavfi=[boxblur=5:3,select='lt(t,3)']"
    };
    let player = Engine::new(
        &[
            ("config", "no"),
            ("vo", "null"),
            ("ao", "null"),
            ("cache", "yes"),
            ("vf", filter),
        ],
        Box::new(|_| None),
        |_, _| {},
    )
    .unwrap();
    player
        .command(&["loadfile", "tests/media/watch.mp4"])
        .unwrap();
    let mut dev = Device::default();
    let mut decoder = Decoder::start(
        Video {
            codec: "h264".into(),
            fps: 30.,
            ..Default::default()
        },
        &dev,
    );
    let start = Instant::now();
    let mut blocked = false;
    loop {
        thread::sleep(Duration::from_millis(200));
        let fields = player.video_properties().unwrap();
        let s = Sample::read(start.elapsed().as_millis() as u64, |k| {
            fields.get(k).cloned()
        });
        assert!(
            s.now < 18000,
            "time={:?} audio={:?} seeking={} data={}",
            s.position,
            s.audio,
            s.seeking,
            s.data
        );
        blocked |= if first {
            s.seeking && s.data && s.audio.is_none()
        } else {
            matches!((s.position,s.audio),(Some(t),Some(a)) if t>2.8 && t<3. && a>t+1.)
        };
        if matches!(decoder.sample(&mut dev, s), Action::Switch(_)) {
            break;
        }
    }
    assert!(blocked);
    assert_eq!(decoder.reason, Reason::Picture);
    player.set("hwdec", "no").unwrap();
    player.set("vf", "").unwrap();
    player
        .command(&["seek", if first { "0" } else { "3" }, "absolute+exact"])
        .unwrap();
    let start = Instant::now();
    loop {
        let s = Sample::read(0, |k| player.get(k));
        if !s.seeking
            && s.position
                .is_some_and(|t| t > if first { 0.3 } else { 3.5 })
        {
            break;
        }
        assert!(start.elapsed() < Duration::from_secs(4));
        thread::sleep(Duration::from_millis(50));
    }
}
#[test]
fn no_first_picture() {
    stall(true);
}
#[test]
fn frozen_video_with_audio() {
    stall(false);
}
