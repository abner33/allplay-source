// Android release builds retain only the Java output measurement.
#[cfg(all(target_os = "android", not(feature = "regression")))]
macro_rules! eprintln {
    ($($arg:tt)*) => {{ let _ = format_args!($($arg)*); }};
}
#[cfg(target_os = "android")]
mod android;
pub mod audio;
pub mod decode;
pub mod duplicates;
mod engine;
mod ffi;
pub mod playlist;
mod stream;
pub mod subs;
pub mod viz;
pub use engine::{Engine, Event, Snapshot};
