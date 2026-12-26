use crate::ffi::StreamInfo;
use std::{
    collections::HashMap,
    ffi::{c_char, c_void, CStr},
    fs::File,
    io,
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
    sync::{
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering::Relaxed},
        mpsc, Arc, Mutex,
    },
    time::{Duration, Instant},
};

// true only for trusted local storage. Other providers can stall even in stat/lseek.
pub type Opener = Box<dyn Fn(u64) -> Option<(File, bool)> + Send + Sync>;
#[derive(Default)]
pub struct Control {
    epoch: AtomicU64,
    pub active: AtomicU64,
    pub subtitles: Mutex<crate::subs::Resources>,
    attempts: Mutex<HashMap<u64, Arc<Status>>>,
}
#[derive(Default)]
pub struct Status {
    epoch: u64,
    subtitle_attempt: Option<u64>,
    pub fingerprint: std::sync::OnceLock<String>,
    pub failed: AtomicBool,
    pub cancelled: AtomicBool,
    pub pipe: AtomicBool,
}
impl Control {
    pub fn retire(&self) {
        self.active.store(0, Relaxed);
        let resources = std::mem::take(&mut *self.subtitles.lock().unwrap());
        drop(resources);
    }
    pub fn cancel(&self) -> u64 {
        self.active.store(0, Relaxed);
        self.epoch.fetch_add(1, Relaxed) + 1
    }
    pub fn status(&self, url: &str) -> Option<Arc<Status>> {
        let id = url.strip_prefix("allplay://")?.parse::<u64>().ok()?;
        self.attempts.lock().ok()?.get(&id).cloned()
    }
    pub fn interrupted(&self, status: &Status) -> bool {
        status.epoch != self.epoch.load(Relaxed)
    }
    pub fn forget(&self, url: &str) {
        if let Some(id) = url
            .strip_prefix("allplay://")
            .and_then(|id| id.parse::<u64>().ok())
        {
            self.attempts.lock().unwrap().remove(&id);
        }
    }
    pub fn clear(&self) {
        self.attempts.lock().unwrap().clear();
    }
}
type EpochOpener = dyn Fn(u64, u64) -> Option<(File, bool)> + Send + Sync;
#[derive(Clone)]
pub struct Registry {
    pub opener: Arc<EpochOpener>,
    pub control: Arc<Control>,
}
struct Token {
    control: Arc<Control>,
    status: Arc<Status>,
}
impl Token {
    fn cancelled(&self) -> bool {
        self.status.cancelled.load(Relaxed)
            || self.control.interrupted(&self.status)
            || self
                .status
                .subtitle_attempt
                .is_some_and(|id| self.control.active.load(Relaxed) != id)
    }
    fn wait<T>(&self, rx: &mpsc::Receiver<T>) -> io::Result<T> {
        let deadline = Instant::now() + Duration::from_secs(10);
        while !self.cancelled() {
            match rx.recv_timeout(Duration::from_millis(40)) {
                Ok(value) => return Ok(value),
                Err(mpsc::RecvTimeoutError::Timeout) if Instant::now() < deadline => continue,
                _ => return Err(io::ErrorKind::TimedOut.into()),
            }
        }
        Err(io::ErrorKind::Interrupted.into())
    }
}

struct Stream {
    input: Input,
    pos: AtomicU64,
    length: Option<u64>,
    token: Arc<Token>,
}

enum Input {
    Memory(Vec<u8>),
    Local(File),
    Provider(mpsc::Sender<Request>),
}
struct Request {
    pos: u64,
    len: usize,
    reply: mpsc::Sender<io::Result<Vec<u8>>>,
}
type Probe = (bool, Option<u64>);
fn probe(file: &File) -> io::Result<Probe> {
    #[cfg(windows)]
    let seekable = true;
    #[cfg(unix)]
    let seekable = {
        use std::os::fd::AsRawFd;
        let fd = file.as_raw_fd();
        unsafe {
            if libc::lseek(fd, 0, libc::SEEK_CUR) >= 0 {
                true
            } else {
                if io::Error::last_os_error().raw_os_error() != Some(libc::ESPIPE) {
                    return Err(io::Error::last_os_error());
                }
                let flags = libc::fcntl(fd, libc::F_GETFL);
                if flags < 0 || libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) < 0 {
                    return Err(io::Error::last_os_error());
                }
                false
            }
        }
    };
    Ok((
        seekable,
        if seekable {
            file.metadata().ok().map(|m| m.len())
        } else {
            None
        },
    ))
}

// The C buffer is writable but may be uninitialized. Never borrow it as [u8].
unsafe fn read_file(
    file: &File,
    token: &Token,
    pos: u64,
    out: *mut u8,
    len: usize,
) -> io::Result<usize> {
    #[cfg(windows)]
    {
        use std::os::windows::fs::FileExt;
        if token.cancelled() {
            return Err(io::ErrorKind::Interrupted.into());
        }
        let mut buf = vec![0; len];
        let n = file.seek_read(&mut buf, pos)?;
        ptr::copy_nonoverlapping(buf.as_ptr(), out, n);
        Ok(n)
    }
    #[cfg(unix)]
    {
        use std::os::fd::AsRawFd;
        let fd = file.as_raw_fd();
        while !token.cancelled() {
            let n = if token.status.pipe.load(Relaxed) {
                let mut poll = libc::pollfd {
                    fd,
                    events: libc::POLLIN,
                    revents: 0,
                };
                match libc::poll(&mut poll, 1, 40) {
                    0 => continue,
                    -1 => -1,
                    _ => libc::read(fd, out.cast(), len),
                }
            } else {
                libc::pread64(fd, out.cast(), len, pos as i64)
            };
            if n >= 0 {
                return Ok(n as usize);
            }
            let err = io::Error::last_os_error();
            match err.kind() {
                io::ErrorKind::Interrupted => continue,
                io::ErrorKind::WouldBlock => std::thread::sleep(Duration::from_millis(10)),
                _ => return Err(err),
            }
        }
        Err(io::ErrorKind::Interrupted.into())
    }
}

static WORKERS: AtomicUsize = AtomicUsize::new(0);
struct Permit(&'static AtomicUsize);
impl Drop for Permit {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Relaxed);
    }
}
// A stuck storage read must not hold on_preloaded, mpv or a provider slot.
// A late result has no receiver and the worker closes its own file.
pub(crate) fn bounded_fingerprint(
    read: impl FnOnce() -> Option<String> + Send + 'static,
) -> Option<String> {
    static SLOTS: AtomicUsize = AtomicUsize::new(0);
    // Concurrent opens share the same short budget for admission and I/O.
    let deadline = Instant::now() + Duration::from_millis(40);
    while SLOTS
        .try_update(Relaxed, Relaxed, |n| (n < 4).then_some(n + 1))
        .is_err()
    {
        if Instant::now() >= deadline {
            return None;
        }
        std::thread::sleep(Duration::from_millis(1));
    }
    let permit = Permit(&SLOTS);
    let (send, receive) = mpsc::channel();
    std::thread::Builder::new()
        .name("allplay-key".into())
        .spawn(move || {
            let _permit = permit;
            let _ = send.send(read());
        })
        .ok()?;
    receive
        .recv_timeout(deadline.saturating_duration_since(Instant::now()))
        .ok()?
}
fn provider(file: File, token: Arc<Token>) -> io::Result<(Input, Probe)> {
    WORKERS
        .try_update(Relaxed, Relaxed, |n| (n < 4).then_some(n + 1))
        .map_err(|_| io::ErrorKind::WouldBlock)?;
    let permit = Permit(&WORKERS);
    let (ready, rx) = mpsc::channel();
    let (tx, requests) = mpsc::channel::<Request>();
    let worker = token.clone();
    std::thread::Builder::new()
        .name("allplay-read".into())
        .spawn(move || {
            let _permit = permit;
            if ready.send(probe(&file)).is_err() {
                return;
            }
            for req in requests {
                if worker.cancelled() {
                    break;
                }
                let mut buf = vec![0; req.len];
                let result =
                    unsafe { read_file(&file, &worker, req.pos, buf.as_mut_ptr(), req.len) }.map(
                        |n| {
                            buf.truncate(n);
                            buf
                        },
                    );
                if req.reply.send(result).is_err() {
                    break;
                }
            }
        })?;
    Ok((Input::Provider(tx), token.wait(&rx)??))
}

// Stable v1 key, independent of the URI or filename. FNV-1a on size and both samples.
pub(crate) fn fingerprint(file: &File, len: u64) -> Option<String> {
    #[cfg(windows)]
    use std::io::Seek;
    #[cfg(windows)]
    let original = (&mut &*file).stream_position().ok()?;
    let mut hash = 0xcbf29ce484222325u64;
    let mut feed = |bytes: &[u8]| {
        for &b in bytes {
            hash = (hash ^ b as u64).wrapping_mul(0x100000001b3)
        }
    };
    feed(&len.to_le_bytes());
    let mut buf = vec![0u8; len.min(65536) as usize];
    let mut read = || -> io::Result<()> {
        for offset in [0, len - buf.len() as u64] {
            let mut done = 0;
            while done < buf.len() {
                #[cfg(windows)]
                let n = std::os::windows::fs::FileExt::seek_read(
                    file,
                    &mut buf[done..],
                    offset + done as u64,
                )?;
                #[cfg(unix)]
                let n = std::os::unix::fs::FileExt::read_at(
                    file,
                    &mut buf[done..],
                    offset + done as u64,
                )?;
                if n == 0 {
                    return Err(io::ErrorKind::UnexpectedEof.into());
                }
                done += n;
            }
            feed(&buf);
        }
        Ok(())
    };
    let result = read();
    #[cfg(windows)]
    (&mut &*file).seek(io::SeekFrom::Start(original)).ok()?;
    result.ok()?;
    Some(format!("v1-{len}-{hash:016x}"))
}

impl Registry {
    pub fn reader(&self, id: u64, attempt: u64) -> io::Result<impl io::Read> {
        let epoch = self.control.epoch.load(Relaxed);
        let token = Arc::new(Token {
            control: self.control.clone(),
            status: Arc::new(Status {
                epoch,
                subtitle_attempt: Some(attempt),
                ..Status::default()
            }),
        });
        if token.cancelled() {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        let (file, local) = (self.opener)(id, epoch).ok_or(io::ErrorKind::NotFound)?;
        let (input, (seekable, length)) = if local {
            let info = probe(&file)?;
            (Input::Local(file), info)
        } else {
            provider(file, token.clone())?
        };
        token.status.pipe.store(!seekable, Relaxed);
        Ok(Stream {
            input,
            pos: AtomicU64::new(0),
            length,
            token,
        })
    }
}

impl io::Read for Stream {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if self.token.cancelled() {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        let result = unsafe { Stream::read(self, out.as_mut_ptr(), out.len().min(65536)) };
        // read_to_end retries Interrupted; a retired target must stop permanently.
        if self.token.cancelled() {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        let n = result?;
        self.pos.fetch_add(n as u64, Relaxed);
        Ok(n)
    }
}
impl Stream {
    unsafe fn read(&self, out: *mut u8, len: usize) -> io::Result<usize> {
        let pos = self.pos.load(Relaxed);
        match &self.input {
            Input::Memory(bytes) => {
                let src = bytes.get(pos as usize..).unwrap_or_default();
                let n = src.len().min(len);
                ptr::copy_nonoverlapping(src.as_ptr(), out, n);
                Ok(n)
            }
            Input::Local(file) => read_file(file, &self.token, pos, out, len),
            Input::Provider(tx) => {
                let (reply, rx) = mpsc::channel();
                tx.send(Request { pos, len, reply })
                    .map_err(|_| io::ErrorKind::BrokenPipe)?;
                let bytes = self.token.wait(&rx)??;
                ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len());
                Ok(bytes.len())
            }
        }
    }
}

// Registry lives through terminate_destroy. On success mpv owns exactly one Box
// until close, and only cancel may race with a read or seek.
pub unsafe extern "C" fn open(data: *mut c_void, uri: *mut c_char, out: *mut StreamInfo) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let url = CStr::from_ptr(uri).to_str().ok()?;
        let path = url.strip_prefix("allplay://")?;
        let registry = &*data.cast::<Registry>();
        let control = registry.control.clone();
        let epoch = control.epoch.load(Relaxed);
        let status = Arc::new(Status {
            epoch,
            ..Status::default()
        });
        let token = Arc::new(Token { control, status });
        let (input, (seekable, length)) = if path.starts_with("sub/") {
            let bytes = token.control.subtitles.lock().ok()?.memory.remove(url)?;
            let len = bytes.len() as u64;
            (Input::Memory(bytes), (true, Some(len)))
        } else {
            let id = path.parse().ok()?;
            token
                .control
                .attempts
                .lock()
                .ok()?
                .insert(id, token.status.clone());
            // Android already waits on a bounded, cancellable Java request. Desktop
            // providers are arbitrary closures and may ignore cancellation entirely.
            #[cfg(target_os = "android")]
            let (file, local) = (registry.opener)(id, epoch)?;
            #[cfg(windows)]
            let (file, local) = {
                static OPEN: AtomicUsize = AtomicUsize::new(0);
                OPEN.try_update(Relaxed, Relaxed, |n| (n < 4).then_some(n + 1))
                    .ok()?;
                let permit = Permit(&OPEN);
                let (tx, rx) = mpsc::channel();
                let opener = registry.opener.clone();
                std::thread::Builder::new()
                    .spawn(move || {
                        let _permit = permit;
                        let _ = tx.send(opener(id, epoch));
                    })
                    .ok()?;
                token.wait(&rx).ok()??
            };
            if token.cancelled() {
                return None;
            }
            if local {
                let info = probe(&file).ok()?;
                if let Some(fp) = info.1.and_then(|len| fingerprint(&file, len)) {
                    let _ = token.status.fingerprint.set(fp);
                }
                (Input::Local(file), info)
            } else {
                provider(file, token.clone()).ok()?
            }
        };
        if token.cancelled() {
            return None;
        }
        token.status.pipe.store(!seekable, Relaxed);
        let stream = Stream {
            input,
            pos: AtomicU64::new(0),
            length,
            token,
        };
        out.write(StreamInfo {
            cookie: Box::into_raw(Box::new(stream)).cast(),
            read,
            seek: if seekable { Some(seek) } else { None },
            size: if length.is_some() { Some(size) } else { None },
            close,
            cancel,
        });
        Some(0)
    }))
    .ok()
    .flatten()
    .unwrap_or(-13)
}

unsafe extern "C" fn read(cookie: *mut c_void, buf: *mut c_char, n: u64) -> i64 {
    catch_unwind(|| {
        if n == 0 {
            return 0;
        }
        if buf.is_null() || n > isize::MAX as u64 {
            return -1;
        }
        let s = &*cookie.cast::<Stream>();
        if s.token.cancelled() {
            return -1;
        }
        let result = s.read(buf.cast(), (n as usize).min(1024 * 1024));
        if s.token.cancelled() {
            return -1;
        }
        match result {
            Ok(n) => {
                s.pos.fetch_add(n as u64, Relaxed);
                n as i64
            }
            Err(_) => {
                s.token.status.failed.store(true, Relaxed);
                -1
            }
        }
    })
    .unwrap_or(-1)
}
unsafe extern "C" fn seek(cookie: *mut c_void, offset: i64) -> i64 {
    catch_unwind(|| {
        let s = &*cookie.cast::<Stream>();
        if offset < 0 || s.token.cancelled() {
            return -20;
        }
        s.pos.store(offset as u64, Relaxed);
        offset
    })
    .unwrap_or(-20)
}
unsafe extern "C" fn size(cookie: *mut c_void) -> i64 {
    catch_unwind(|| (*cookie.cast::<Stream>()).length.map_or(-18, |n| n as i64)).unwrap_or(-18)
}
unsafe extern "C" fn cancel(cookie: *mut c_void) {
    let _ = catch_unwind(|| {
        (&*cookie.cast::<Stream>())
            .token
            .status
            .cancelled
            .store(true, Relaxed)
    });
}
unsafe extern "C" fn close(cookie: *mut c_void) {
    let _ = catch_unwind(|| drop(Box::from_raw(cookie.cast::<Stream>())));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::MaybeUninit;
    #[test]
    fn samples_and_cursor() {
        use std::io::{Seek, SeekFrom};
        let path = std::env::temp_dir().join(format!("allplay-fp-{}", std::process::id()));
        let mut data = vec![0; 200_000];
        let key = |v: &[u8]| {
            std::fs::write(&path, v).unwrap();
            let mut f = File::open(&path).unwrap();
            f.seek(SeekFrom::Start(37)).unwrap();
            let fp = fingerprint(&f, v.len() as u64).unwrap();
            assert_eq!(f.stream_position().unwrap(), 37);
            fp
        };
        let original = key(&data);
        for i in [0, 65535, data.len() - 65536, data.len() - 1] {
            data[i] = 1;
            assert_ne!(key(&data), original);
            data[i] = 0;
        }
        data[100_000] = 1;
        assert_eq!(key(&data), original);
        assert_ne!(key(&data[1..]), original);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn changed_during_read() {
        use std::io::Read;
        let registry = Registry {
            control: Arc::default(),
            opener: Arc::new(|_, _| Some((File::open("tests/media/plain.mp3").ok()?, false))),
        };
        registry.control.active.store(3, Relaxed);
        let mut reader = registry.reader(1, 3).unwrap();
        let mut buf = [0; 1024];
        reader.read_exact(&mut buf).unwrap();
        registry.control.retire();
        registry.control.active.store(4, Relaxed);
        assert_eq!(
            reader.read(&mut buf).unwrap_err().kind(),
            io::ErrorKind::ConnectionAborted
        );
    }

    #[test]
    fn short_read_cancel_and_fault() {
        let path = std::env::temp_dir().join(format!("allplay-short-{}", std::process::id()));
        std::fs::write(&path, b"abc").unwrap();
        for local in [true, false] {
            let file = path.clone();
            let mut r = Registry {
                control: Arc::default(),
                opener: Arc::new(move |id, _| {
                    let f = match id {
                        1 => File::open(&file),
                        2 => std::fs::OpenOptions::new().write(true).open(&file),
                        _ => panic!("injected"),
                    };
                    Some((f.unwrap(), local))
                }),
            };
            let mut info = MaybeUninit::uninit();
            let data = ptr::from_mut(&mut r).cast();
            unsafe {
                assert_eq!(
                    open(data, c"allplay://3".as_ptr().cast_mut(), info.as_mut_ptr()),
                    -13
                );
                assert_eq!(
                    open(data, c"allplay://1".as_ptr().cast_mut(), info.as_mut_ptr()),
                    0
                );
                let s = info.assume_init_read();
                let mut output = [MaybeUninit::<u8>::uninit(); 64];
                let buf = output.as_mut_ptr().cast();
                assert_eq!(read(s.cookie, buf, 64), 3);
                assert_eq!(output[2].assume_init(), b'c');
                assert_eq!(read(s.cookie, buf, 64), 0);
                assert_eq!(seek(s.cookie, 1 << 33), 1 << 33);
                assert!(seek(s.cookie, -1) < 0);
                cancel(s.cookie);
                assert_eq!(read(s.cookie, buf, 64), -1);
                assert!(seek(s.cookie, 0) < 0);
                close(s.cookie);
                assert_eq!(
                    open(data, c"allplay://2".as_ptr().cast_mut(), info.as_mut_ptr()),
                    0
                );
                let bad = info.assume_init();
                assert_eq!(read(bad.cookie, buf, 64), -1);
                assert!(r
                    .control
                    .status("allplay://2")
                    .unwrap()
                    .failed
                    .load(Relaxed));
                close(bad.cookie);
            }
        }
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn cancel_blocked_response() {
        let control = Arc::new(Control::default());
        let token = Token {
            control: control.clone(),
            status: Arc::default(),
        };
        let (tx, rx) = mpsc::channel::<u8>();
        let waiting = std::thread::spawn(move || token.wait(&rx));
        std::thread::sleep(Duration::from_millis(20));
        let start = Instant::now();
        control.cancel();
        assert!(waiting.join().unwrap().is_err());
        assert!(start.elapsed() < Duration::from_secs(2));
        assert!(tx.send(1).is_err());
    }
}
