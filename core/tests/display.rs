//! Real display worker with a deterministic window/driver substitute.
#![cfg(not(target_os = "android"))]
use allplay_core::viz::{scenes, signals, Input};
#[path = "../src/viz/display.rs"]
mod display;
use display::{Config, Display};
use std::{
    sync::atomic::{AtomicUsize, Ordering::SeqCst},
    thread,
    time::{Duration, Instant},
};
static LIVE: AtomicUsize = AtomicUsize::new(0);
static BLOCKED: AtomicUsize = AtomicUsize::new(0);
mod gl {
    use super::*;
    pub struct Window(pub u8);
    impl Window {
        pub fn new(mode: u8) -> Self {
            LIVE.fetch_add(1, SeqCst);
            Self(mode)
        }
    }
    impl Drop for Window {
        fn drop(&mut self) {
            LIVE.fetch_sub(1, SeqCst);
        }
    }
    pub struct Gl {
        window: Window,
        pub half: [f64; 2],
        #[cfg(feature = "regression")]
        pub w: i32,
        #[cfg(feature = "regression")]
        pub h: i32,
    }
    impl Gl {
        pub fn new(window: Window, _w: i32, _h: i32) -> Result<Self, String> {
            if window.0 == 1 {
                return Err("egl".into());
            }
            Ok(Self {
                window,
                half: [1., 2.],
                #[cfg(feature = "regression")]
                w: _w,
                #[cfg(feature = "regression")]
                h: _h,
            })
        }
        pub fn art(&mut self, _: &[u32]) {}
        pub fn clear_art(&mut self) {}
        pub fn frame(
            &mut self,
            _: &scenes::Scenes,
            _: usize,
            _: Option<(usize, f32)>,
            _: bool,
            _: bool,
        ) -> Result<(), String> {
            match self.window.0 {
                2 => Err("shader".into()),
                3 => panic!("injected driver panic"),
                _ => Ok(()),
            }
        }
        pub fn swap(&self, _: i64) -> Result<(), String> {
            if self.window.0 == 4 {
                BLOCKED.store(1, SeqCst);
                thread::sleep(Duration::from_millis(380));
                return Err("retired swap".into());
            }
            Ok(())
        }
    }
}
fn wait(f: impl Fn() -> bool) {
    let start = Instant::now();
    while !f() {
        assert!(start.elapsed() < Duration::from_secs(2));
        thread::sleep(Duration::from_millis(2));
    }
}
#[test]
fn window_recovery() {
    let d = Display::default();
    let attach = |n| d.window(gl::Window::new(n), 720, 1440) as i64;
    d.input(None);
    d.configure(
        Config {
            track: 1,
            ..Config::default()
        },
        false,
    );
    d.art(1, vec![0]);
    attach(4);
    wait(|| BLOCKED.load(SeqCst) == 1);
    let start = Instant::now();
    d.detach();
    println!("detach {:?}", start.elapsed());
    assert!(start.elapsed() < Duration::from_millis(230));
    d.configure(
        Config {
            track: 2,
            ..Config::default()
        },
        false,
    );
    for _ in 0..50 {
        attach(1);
        assert!(LIVE.load(SeqCst) <= 2);
    }
    let id = attach(0);
    assert_eq!(d.status()[5], 0);
    wait(|| d.status()[1] >= 3);
    assert_eq!((d.status()[0], d.status()[5], d.status()[6]), (0, 1, id));
    for mode in 1..=3 {
        d.detach();
        attach(mode);
        wait(|| d.status()[0] == 1);
        assert_eq!(d.status()[5], 0);
        let count = d.status()[1];
        let id = attach(0);
        wait(|| d.status()[1] >= count + 3);
        assert_eq!((d.status()[0], d.status()[5], d.status()[6]), (0, 1, id));
    }
    d.configure(
        Config {
            track: 2,
            paused: true,
            ..Config::default()
        },
        false,
    );
    thread::sleep(Duration::from_millis(100));
    let paused = d.status()[1];
    thread::sleep(Duration::from_millis(140));
    assert_eq!(paused, d.status()[1]);
    d.configure(
        Config {
            track: 3,
            scene: 5,
            paused: true,
            ..Config::default()
        },
        false,
    );
    d.art(2, vec![1]);
    thread::sleep(Duration::from_millis(140));
    assert_eq!(paused, d.status()[1], "previous artwork used on new track");
    d.art(3, vec![2]);
    wait(|| d.status()[1] > paused);
    assert_eq!(d.status()[2], 5);
    drop(d);
    wait(|| LIVE.load(SeqCst) == 0);
}
