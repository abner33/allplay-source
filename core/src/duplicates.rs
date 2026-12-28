//! Size and edge hashes only remove candidates. Equality always reads both files in full.
use std::fs::File;
use std::hash::{DefaultHasher, Hasher};
use std::io;

const EDGE: usize = 64 * 1024;
pub fn candidates(sizes: &[i64]) -> Vec<i32> {
    let mut order: Vec<_> = (0..sizes.len()).filter(|&i| sizes[i] > 0).collect();
    order.sort_unstable_by_key(|&i| sizes[i]);
    order
        .chunk_by(|a, b| sizes[*a] == sizes[*b])
        .filter(|g| g.len() > 1)
        .flatten()
        .map(|&i| i as i32)
        .collect()
}

fn block(f: &File, offset: u64, buf: &mut [u8]) -> io::Result<()> {
    #[cfg(unix)]
    let n = std::os::unix::fs::FileExt::read_at(f, buf, offset)?;
    #[cfg(windows)]
    let n = std::os::windows::fs::FileExt::seek_read(f, buf, offset)?;
    if n != buf.len() {
        return Err(io::ErrorKind::UnexpectedEof.into());
    }
    Ok(())
}

pub fn edges(f: &File, size: u64) -> io::Result<u64> {
    if size == 0 || f.metadata()?.len() != size {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let n = size.min(EDGE as u64) as usize;
    let mut buf = vec![0; n];
    let mut hash = DefaultHasher::new();
    block(f, 0, &mut buf)?;
    hash.write(&buf);
    if size > n as u64 {
        block(f, size - n as u64, &mut buf)?;
        hash.write(&buf);
    }
    Ok(hash.finish())
}

pub fn equal(a: &File, b: &File, size: u64, mut cancelled: impl FnMut() -> bool) -> bool {
    // metadata() uses the open file handle. A writer can modify an already
    // compared block before MediaStore updates its generation.
    let stamp = |file: &File| {
        let m = file.metadata().ok()?;
        (m.is_file() && m.len() == size).then_some(m.modified().ok()?)
    };
    let (Some(first), Some(second)) = (stamp(a), stamp(b)) else {
        return false;
    };
    if size == 0 {
        return false;
    }
    let mut left = vec![0; 4 * EDGE];
    let mut right = vec![0; left.len()];
    let mut at = 0;
    while at < size {
        let n = (size - at).min(left.len() as u64) as usize;
        if cancelled()
            || block(a, at, &mut left[..n]).is_err()
            || block(b, at, &mut right[..n]).is_err()
            || left[..n] != right[..n]
        {
            return false;
        }
        at += n as u64;
    }
    !cancelled() && stamp(a) == Some(first) && stamp(b) == Some(second)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Seek, SeekFrom, Write};
    #[test]
    fn compare_again_before_trash() {
        assert_eq!(candidates(&[0, 2, 2, 5, 0, 3, 3]), [1, 2, 5, 6]);
        let dir = std::env::temp_dir().join(format!("allplay-dup-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let size = EDGE * 9;
        let make = |name| {
            let mut f = File::options()
                .create_new(true)
                .write(true)
                .read(true)
                .open(dir.join(name))
                .unwrap();
            f.write_all(&vec![1; size]).unwrap();
            f
        };
        let a = make("a");
        let mut b = make("b");
        let len = size as u64;
        assert!(equal(&a, &b, len, || false));
        let mut n = 0;
        assert!(!equal(&a, &b, len, || {
            n += 1;
            n == 2
        }));
        let mut calls = 0;
        assert!(!equal(&a, &b, len, || {
            calls += 1;
            if calls == 2 {
                let mut writer = b.try_clone().unwrap();
                writer.seek(SeekFrom::Start(99001)).unwrap();
                writer.write_all(&[2]).unwrap();
                // Windows may defer mtime until all write handles are closed.
                writer.set_modified(std::time::UNIX_EPOCH).unwrap();
            }
            false
        }));
        b.seek(SeekFrom::Start(99001)).unwrap();
        b.write_all(&[1]).unwrap();
        b.seek(SeekFrom::Start(len / 2)).unwrap();
        b.write_all(&[2]).unwrap();
        assert_eq!(edges(&a, len).unwrap(), edges(&b, len).unwrap());
        assert!(!equal(&a, &b, len, || false));
        a.set_len(5).unwrap();
        b.set_len(5).unwrap();
        assert!(!equal(&a, &b, len, || false));
        assert!(block(&a, 0, &mut [0; 6]).is_err());
        assert!(!equal(&a, &b, 0, || false));
        drop((a, b));
        for name in ["a", "b"] {
            std::fs::remove_file(dir.join(name)).unwrap();
        }
        std::fs::remove_dir(dir).unwrap();
    }
}
