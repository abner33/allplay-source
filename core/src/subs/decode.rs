use encoding_rs::{Encoding, EUC_KR, UTF_16BE, UTF_16LE, UTF_8};
use std::{
    fmt::Write,
    io::{self, Read},
};

pub const MAX_TEXT: u64 = 16 << 20;

const SMALL: u64 = 4 << 20;
pub fn read_text(input: impl Read) -> io::Result<(String, bool)> {
    read_as(input, "ass", "")
}
pub(super) fn read_as(input: impl Read, ext: &str, encoding: &str) -> io::Result<(String, bool)> {
    let limit = if matches!(ext, "ass" | "ssa") {
        MAX_TEXT
    } else {
        SMALL
    };
    let mut bytes = Vec::new();
    input.take(limit + 1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > limit {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let (text, bad) = detect(bytes, encoding)?;
    if text.contains('\0') {
        return Ok((text.replace('\0', "�"), true));
    }
    Ok((text, bad))
}

fn detect(bytes: Vec<u8>, encoding: &str) -> io::Result<(String, bool)> {
    let decode = |enc: &'static Encoding, data: &[u8]| {
        let (text, bad) = enc.decode_without_bom_handling(data);
        (text.into_owned(), bad)
    };
    if !encoding.is_empty() {
        let enc = if encoding == "CP949" {
            EUC_KR
        } else {
            Encoding::for_label(encoding.as_bytes()).ok_or(io::ErrorKind::InvalidInput)?
        };
        let (text, bad) = enc.decode_with_bom_removal(&bytes);
        return Ok((text.into_owned(), bad));
    }
    if let Some((bom, n)) = Encoding::for_bom(&bytes) {
        return Ok(decode(bom, &bytes[n..]));
    }
    // ASCII-only UTF-16 can pass UTF-8 validation but contains embedded NULs.
    // An ASCII SRT/WebVTT timestamp with contiguous digits and an arrow
    // cannot come from a UTF-16 timing line, even if the cue is NUL-padded.
    let timeline = bytes.split(|b| *b == b'\n').any(|line| {
        line.windows(3).any(|w| w == b"-->")
            && line
                .windows(5)
                .any(|w| w[2] == b':' && w[..2].iter().chain(&w[3..]).all(u8::is_ascii_digit))
    });
    if (!bytes.contains(&0) || timeline) && std::str::from_utf8(&bytes).is_ok() {
        return Ok((String::from_utf8(bytes).unwrap(), false));
    }
    let mut zeros = [0usize; 2];
    for (i, &b) in bytes.iter().take(4096).enumerate() {
        if b == 0 {
            zeros[i % 2] += 1;
        }
    }
    if zeros[0].max(zeros[1]) >= 4 && zeros[0].max(zeros[1]) > zeros[0].min(zeros[1]) * 2 {
        return Ok(decode(
            if zeros[1] > zeros[0] {
                UTF_16LE
            } else {
                UTF_16BE
            },
            &bytes,
        ));
    }
    if std::str::from_utf8(&bytes).is_ok() {
        return Ok((String::from_utf8(bytes).unwrap(), false));
    }
    let (cp, bad) = decode(EUC_KR, &bytes);
    if bad {
        // For damaged input keep intact UTF-8 cues when CP949 mangles more characters.
        let (utf, damaged) = decode(UTF_8, &bytes);
        if utf.matches('�').count() <= cp.matches('�').count() {
            return Ok((utf, damaged));
        }
    }
    Ok((cp, bad))
}

#[derive(Debug)]
pub struct Track {
    pub lang: String,
    pub text: String,
    pub format: &'static str,
}

fn timestamp(frame: u64, fps: f64) -> String {
    let ms = (frame as f64 * 1000. / fps).round() as u64;
    format!(
        "{:02}:{:02}:{:02},{:03}",
        ms / 3600000,
        ms / 60000 % 60,
        ms / 1000 % 60,
        ms % 1000
    )
}

fn microdvd(text: &str, mut fps: f64, valid: &impl Fn() -> bool) -> Result<String, &'static str> {
    let mut out = String::new();
    let mut cue = 0;
    let mut header = false;
    for (i, line) in text.lines().map(str::trim).enumerate() {
        if i % 128 == 0 && !valid() {
            return Err("cancelled");
        }
        let Some((first, rest)) = line.strip_prefix('{').and_then(|l| l.split_once("}{")) else {
            continue;
        };
        let Some((last, body)) = rest.split_once('}') else {
            continue;
        };
        let (Ok(a), Ok(b)) = (first.parse::<u64>(), last.parse::<u64>()) else {
            continue;
        };
        if a == b && a <= 1 && cue == 0 && !header {
            if let Ok(rate) = body.trim().replace(',', ".").parse::<f64>() {
                if (1.0..=240.0).contains(&rate) {
                    fps = rate;
                    header = true;
                }
            }
        }
        if b <= a {
            continue;
        }
        if !(1.0..=240.0).contains(&fps) {
            return Err("missing video fps");
        }
        if b as f64 / fps >= 360000. {
            continue;
        }
        if cue == 50000 || out.len() + body.len() > SMALL as usize {
            return Err("too many MicroDVD cues");
        }
        cue += 1;
        writeln!(
            out,
            "{cue}\n{} --> {}\n{}\n",
            timestamp(a, fps),
            timestamp(b, fps),
            body.replace('|', "\n")
        )
        .unwrap();
        if out.len() > SMALL as usize {
            return Err("MicroDVD too large");
        }
    }
    if cue == 0 {
        return Err("not a MicroDVD text stream");
    }
    Ok(out)
}

fn class_lang(header: &str, name: &str) -> String {
    for rule in header.split('}') {
        let Some((selector, attrs)) = rule.split_once('{') else {
            continue;
        };
        if !selector.trim().ends_with(&format!(".{name}")) {
            continue;
        }
        for attr in attrs.split(';') {
            if let Some(("lang", value)) = attr.split_once(':').map(|(k, v)| (k.trim(), v.trim())) {
                if let Some(lang) = super::normalize(value) {
                    return lang;
                }
            }
        }
    }
    let short = match name {
        "krcc" | "kr" => "ko",
        "encc" => "en",
        "jpcc" => "ja",
        _ => name.trim_end_matches("cc"),
    };
    super::normalize(short).unwrap_or_else(|| "und".into())
}

fn class_attr(mut attrs: &str) -> &str {
    while !attrs.trim_start().is_empty() {
        attrs = attrs.trim_start();
        let n = attrs
            .find(|c: char| c.is_whitespace() || c == '=')
            .unwrap_or(attrs.len());
        let key = &attrs[..n];
        attrs = attrs[n..].trim_start();
        let Some(value) = attrs.strip_prefix('=') else {
            continue;
        };
        let value = value.trim_start();
        let (v, next) = if value.starts_with(['\'', '"']) {
            value[1..]
                .split_once(value.as_bytes()[0] as char)
                .unwrap_or((&value[1..], ""))
        } else {
            value.split_once(char::is_whitespace).unwrap_or((value, ""))
        };
        if key == "class" {
            return v;
        }
        attrs = next;
    }
    ""
}

fn sami(text: String, valid: &impl Fn() -> bool) -> Result<Vec<Track>, &'static str> {
    let lower = text.to_ascii_lowercase();
    let header = lower.split("<sync").next().unwrap();
    let mut tracks: Vec<(&str, Track, usize, bool)> = Vec::new();
    let mut sync = "";
    let mut at = 0;
    let mut budget = MAX_TEXT as usize;
    let mut tags = lower
        .match_indices('<')
        .map(|(i, _)| i)
        .filter(|&i| {
            let rest = &lower[i + 1..];
            ["sync", "p", "/body", "/sami"].iter().any(|name| {
                rest.strip_prefix(name)
                    .is_some_and(|v| v.starts_with('>') || v.starts_with(char::is_whitespace))
            })
        })
        .peekable();
    let mut count = 0;
    while let Some(i) = tags.next() {
        count += 1;
        if count % 128 == 0 && !valid() {
            return Err("cancelled");
        }
        let next = tags.peek().copied().unwrap_or(text.len());
        let rest = &lower[i..next];
        let Some(end) = rest.find('>') else { continue };
        if end > 1024 {
            return Err("invalid SAMI tag");
        }
        if rest.starts_with("<sync") {
            sync = &text[i..=i + end];
            at = i;
            continue;
        }
        if !rest.starts_with("<p") || sync.is_empty() {
            continue;
        }
        let name = class_attr(&rest[2..end]);
        let body = text[i + end + 1..next].trim();
        let body = body
            .strip_suffix("</p>")
            .or_else(|| body.strip_suffix("</P>"))
            .unwrap_or(body)
            .trim();
        let blank = body.trim_matches('\u{a0}').is_empty()
            || body.eq_ignore_ascii_case("&nbsp;")
            || body == "&#160;";
        if blank {
            for (class, track, last, active) in &mut tracks {
                if *active && *last != at && (name.is_empty() || *class == name) {
                    budget = budget
                        .checked_sub(sync.len() + 10)
                        .ok_or("too many syncs")?;
                    track.text.push_str(sync);
                    track.text.push_str("<P>&nbsp;\n");
                    *active = false;
                }
            }
            continue;
        }
        let idx = match tracks.iter().position(|t| t.0 == name) {
            Some(n) => n,
            None => {
                if tracks.len() >= 32 {
                    return Err("too many SAMI classes");
                }
                tracks.push((
                    name,
                    Track {
                        lang: class_lang(header, name),
                        format: "SMI",
                        text: "<SAMI>\n<BODY>\n".into(),
                    },
                    usize::MAX,
                    false,
                ));
                tracks.len() - 1
            }
        };
        let (_, track, last, active) = &mut tracks[idx];
        if *last == at {
            track.text.push_str("<br>");
        } else {
            budget = budget.checked_sub(sync.len() + 4).ok_or("too many syncs")?;
            track.text.push_str(sync);
            track.text.push_str("<P>");
            *last = at;
        }
        track.text.push_str(body);
        *active = true;
    }
    if tracks.is_empty() {
        return Err("empty SAMI");
    }
    Ok(tracks
        .into_iter()
        .map(|(_, mut t, _, _)| {
            t.text.push_str("\n</BODY>\n</SAMI>");
            t
        })
        .collect())
}
pub fn convert(name: &str, text: String, fps: f64) -> Result<Vec<Track>, &'static str> {
    convert_while(name, text, fps, || true)
}
pub(super) fn convert_while(
    name: &str,
    text: String,
    fps: f64,
    valid: impl Fn() -> bool,
) -> Result<Vec<Track>, &'static str> {
    let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    let trimmed = text.trim_start();
    if matches!(ext.as_str(), "smi" | "sami")
        || trimmed
            .get(..6)
            .is_some_and(|s| s.eq_ignore_ascii_case("<sami>"))
    {
        return sami(text, &valid);
    }
    let (format, text) =
        if ext == "sub" || trimmed.starts_with("{0}{") || trimmed.starts_with("{1}{") {
            ("MicroDVD", microdvd(&text, fps, &valid)?)
        } else {
            (
                match ext.as_str() {
                    "ass" => "ASS",
                    "ssa" => "SSA",
                    "vtt" => "WebVTT",
                    _ => "SRT",
                },
                text,
            )
        };
    Ok(vec![Track {
        lang: "und".into(),
        text,
        format,
    }])
}

#[cfg(test)]
#[test]
fn conversion_checks_target_and_forced_encoding() {
    let checks = std::cell::Cell::new(0);
    let result = convert_while("x.sub", "{1}{2}hi\n".repeat(16000), 25., || {
        checks.set(checks.get() + 1);
        checks.get() < 4
    });
    assert_eq!(result.unwrap_err(), "cancelled");
    assert_eq!(checks.get(), 4);
    for (label, enc, s) in [
        ("Shift_JIS", encoding_rs::SHIFT_JIS, "日本"),
        ("Windows-1252", encoding_rs::WINDOWS_1252, "été"),
        ("CP949", EUC_KR, "한글"),
        ("UTF-8", UTF_8, "여름"),
    ] {
        assert_eq!(
            read_as(enc.encode(s).0.as_ref(), "srt", label).unwrap(),
            (s.into(), false)
        );
    }
}
