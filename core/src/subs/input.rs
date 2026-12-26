use super::{decode, title};
use crate::stream::Registry;
use std::{
    collections::HashMap,
    fs::{self, File},
    io::{self, BufRead, BufReader, Read},
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering::Relaxed},
};

pub const CHANGED: i32 = -1000;
pub const REPLACED: i32 = 1;

#[derive(Default)]
pub(crate) struct Resources {
    pub memory: HashMap<String, Vec<u8>>,
    pub cache: Vec<Pair>,
}

pub(crate) struct Pair(PathBuf);
impl Drop for Pair {
    fn drop(&mut self) {
        for ext in ["idx", "sub"] {
            if let Err(e) = fs::remove_file(self.0.with_extension(ext)) {
                if e.kind() != io::ErrorKind::NotFound {
                    eprintln!("subtitle cache cleanup: {e}");
                }
            }
        }
        let _ = fs::remove_dir(self.0.parent().unwrap());
    }
}

pub struct Job {
    pub(crate) registry: Registry,
    pub(crate) attempt: u64,
    pub(crate) entry: i64,
    pub encoding: String,
    pub(crate) fps: f64,
}

pub(crate) struct Attachment {
    pub url: String,
    pub title: String,
    pub lang: String,
    pub data: Option<Vec<u8>>,
}

pub struct Prepared {
    pub(crate) job: Job,
    pub(crate) files: Vec<Attachment>,
    pub(crate) cache: Option<Pair>,
    pub replaced: bool,
}

static NEXT: AtomicU64 = AtomicU64::new(1);
impl Job {
    pub(crate) fn valid(&self) -> bool {
        self.attempt != 0 && self.registry.control.active.load(Relaxed) == self.attempt
    }

    /// Run on an I/O worker. This job holds no Engine or libmpv handle.
    pub fn prepare(
        self,
        id: u64,
        pair: Option<u64>,
        name: &str,
        language: &str,
        label: &str,
        cache: &Path,
    ) -> Result<Prepared, i32> {
        let result = self.read(id, pair, name, language, label, cache);
        if !self.valid() {
            return Err(CHANGED);
        }
        let (files, cache, replaced) = result.map_err(|_| -13)?;
        Ok(Prepared {
            job: self,
            files,
            cache,
            replaced,
        })
    }

    fn read(
        &self,
        id: u64,
        pair: Option<u64>,
        name: &str,
        language: &str,
        label: &str,
        cache: &Path,
    ) -> io::Result<(Vec<Attachment>, Option<Pair>, bool)> {
        let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
        let open = |id| self.registry.reader(id, self.attempt);
        let bitmap = |url, format| Attachment {
            url,
            lang: language.to_owned(),
            title: if label.is_empty() {
                title(language, "normal", format)
            } else {
                label.to_owned()
            },
            data: None,
        };
        if let Some(bin) = pair {
            let dir = cache.join(format!(
                "allplay-{}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Relaxed)
            ));
            fs::create_dir(&dir)?;
            let paths = Pair(dir.join(format!("track-{id}.idx")));
            for (file, ext, limit) in [(id, "idx", 4 << 20), (bin, "sub", 128 << 20)] {
                let mut src = open(file)?;
                let mut dest = File::create_new(paths.0.with_extension(ext))?;
                io::copy(&mut src.by_ref().take(limit), &mut dest)?;
                if src.read(&mut [0u8])? != 0 {
                    return Err(io::ErrorKind::InvalidData.into());
                }
            }
            let track = bitmap(paths.0.to_string_lossy().into_owned(), "VobSub");
            return Ok((vec![track], Some(paths), false));
        }
        if ext == "sup" {
            return Ok((vec![bitmap(format!("allplay://{id}"), "PGS")], None, false));
        }
        if ext == "idx" {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut input = BufReader::with_capacity(65536, open(id)?);
        if ext == "sub" && input.fill_buf()?.starts_with(&[0, 0, 1, 0xba]) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let (text, replaced) = decode::read_as(input, &ext, &self.encoding)?;
        let mut tracks = decode::convert_while(name, text, self.fps, || self.valid())
            .map_err(io::Error::other)?;
        let multiple = tracks.len() > 1;
        if multiple {
            tracks.sort_by_key(|t| super::base(&t.lang) != super::base(language));
        }
        let files = tracks
            .into_iter()
            .map(|t| {
                let lang = if t.lang == "und" && !language.is_empty() {
                    language.to_owned()
                } else {
                    t.lang
                };
                let title = if !multiple && !label.is_empty() {
                    label.to_owned()
                } else {
                    title(&lang, "normal", t.format)
                };
                let suffix = match t.format {
                    "MicroDVD" => "srt",
                    "WebVTT" => "vtt",
                    other => other,
                };
                Attachment {
                    url: format!(
                        "allplay://sub/{id}-{}.{}",
                        NEXT.fetch_add(1, Relaxed),
                        suffix.to_ascii_lowercase()
                    ),
                    title,
                    lang,
                    data: Some(t.text.into_bytes()),
                }
            })
            .collect();
        Ok((files, None, replaced))
    }
}
