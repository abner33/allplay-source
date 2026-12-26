mod decode;
mod input;
pub use decode::{convert, read_text, Track, MAX_TEXT};
pub(crate) use input::{Attachment, Pair, Resources};
pub use input::{Job, Prepared, CHANGED, REPLACED};

use std::collections::HashMap;

pub struct Candidate<'a> {
    pub id: i64,
    pub name: &'a str,
    /// Directory relative to the video, not including the filename.
    pub dir: &'a str,
    pub size: i64,
    pub mime: &'a str,
}

#[derive(Debug)]
pub struct Match {
    pub id: i64,
    pub pair: Option<i64>,
    pub lang: String,
    pub flags: String,
    pub format: &'static str,
    pub secondary: bool,
    pub title: String,
}

fn primary(token: &str) -> Option<&'static str> {
    // ISO 639-1, with both bibliographic and terminological 639-2 spellings.
    const CODES: &str = "aaaar ababk aeave afafr akaka amamh anarg arara asasm avava ayaym azaze
    babak bebel bgbul bhbih bibis bmbam bnben bobodtib brbre bsbos cacat ceche
    chcha cocos crcre cscescze cuchu cvchv cycymwel dadan dedeuger dvdiv dzdzo eeewe
    elellgre eneng eoepo esspa etest eueusbaq fafasper ffful fifin fjfij fofao frfrafre
    fyfry gagle gdgla glglg gngrn guguj gvglv hahau heheb hihin hohmo hrhrv hthat
    huhun hyhyearm hzher iaina idind ieile igibo iiiii ikipk ioido isislice itita
    iuiku jajpn jvjav kakatgeo kgkon kikik kjkua kkkaz klkal kmkhm knkan kokor krkau
    kskas kukur kvkom kwcor kykir lalat lbltz lglug lilim lnlin lolao ltlit
    lulub lvlav mgmlg mhmah mimrimao mkmkdmac mlmal mnmon mrmar msmsamay mtmlt mymyabur
    nanau nbnob ndnde nenep ngndo nlnlddut nnnno nonor nrnbl nvnav nynya ococi
    ojoji omorm orori ososs papan pipli plpol pspus ptpor quque rmroh rnrun
    roronrum rurus rwkin sasan scsrd sdsnd sesme sgsag sisin slslv skslkslo smsmo
    snsna sosom sqsqialb srsrp ssssw stsot susun svswe swswa tatam tetel tgtgk
    ththa titir tktuk tltgl tntsn toton trtur tstso tttat twtwi tytah uguig
    ukukr ururd uzuzb veven vivie vovol wawln wowol xhxho yiyid yoyor zazha
    zhzhochi zuzul";
    match token {
        "und" => Some("und"),
        "mo" | "mol" => Some("ro"),
        "iw" => Some("he"),
        "in" => Some("id"),
        "ji" => Some("yi"),
        "korean" | "한국어" | "한글" => Some("ko"),
        "english" | "영문" | "영어" => Some("en"),
        "japanese" | "일본어" => Some("ja"),
        "chinese" | "중국어" => Some("zh"),
        _ if token.len() == 2 || token.len() == 3 => CODES.split_ascii_whitespace().find_map(|s| {
            (token == &s[..2] || token == &s[2..5] || token == &s[5..]).then_some(&s[..2])
        }),
        _ => None,
    }
}

fn normalize(token: &str) -> Option<String> {
    let lower = token.to_ascii_lowercase();
    let mut parts = lower.split(['-', '_']);
    let mut tag = primary(parts.next()?)?.to_string();
    let mut region = false;
    for p in parts {
        if region {
            return None;
        }
        tag.push('-');
        if p.len() == 4
            && p.bytes().all(|b| b.is_ascii_alphabetic())
            && tag.matches('-').count() == 1
        {
            tag.push_str(&p[..1].to_ascii_uppercase());
            tag.push_str(&p[1..]);
        } else if (p.len() == 2 && p.bytes().all(|b| b.is_ascii_alphabetic()))
            || (p.len() == 3 && p.bytes().all(|b| b.is_ascii_digit()))
        {
            tag.push_str(&p.to_ascii_uppercase());
            region = true;
        } else {
            return None;
        }
    }
    Some(tag)
}

fn base(tag: &str) -> &str {
    tag.split('-').next().unwrap()
}

fn script(tag: &str) -> Option<&str> {
    match tag {
        "zh-CN" | "zh-SG" => Some("Hans"),
        "zh-HK" | "zh-TW" | "zh-MO" => Some("Hant"),
        _ => tag.split('-').nth(1).filter(|p| p.len() == 4),
    }
}

fn rank(tag: &str, unified: bool, prefs: &[String]) -> (usize, u8) {
    let mut best = (prefs.len(), u8::from(tag == "und"));
    for (i, p) in prefs.iter().enumerate() {
        let quality = if unified && base(p) == "ko" {
            4
        } else if tag == p {
            0
        } else if base(p) != base(tag) {
            continue;
        } else if script(p).is_some() && script(p) == script(tag) {
            1
        } else if tag == base(p) || p == base(tag) {
            2
        } else if script(p).is_some() && script(tag).is_some() {
            3
        } else {
            continue;
        };
        best = best.min((i, quality));
    }
    best
}

pub fn title(lang: &str, flags: &str, format: &str) -> String {
    // Keep track metadata language-neutral. Android localizes it for each display.
    format!("allplay-sub:{lang}|{flags}|{format}")
}

#[derive(Default)]
struct Tags {
    lang: String,
    unified: bool,
    flags: Vec<&'static str>,
}
impl Tags {
    fn parse(s: &str) -> Option<Self> {
        let mut t = Self::default();
        let mut hi = 0;
        for raw in s
            .split(['.', ' ', '[', ']', '(', ')'])
            .filter(|v| !v.is_empty())
        {
            let lower = raw.to_ascii_lowercase();
            match lower.as_str() {
                "hi" => hi += 1,
                "forced" => t.flags.push("forced"),
                "sdh" | "cc" => t.flags.push("sdh"),
                "commentary" => t.flags.push("commentary"),
                "default" => t.flags.push("default"),
                "통합" => t.unified = true,
                "480p" | "720p" | "1080p" | "1080i" | "2160p" | "4k" | "web" | "web-dl"
                | "bluray" | "webrip" | "x264" | "x265" => (),
                _ if t.lang.is_empty() => t.lang = normalize(raw)?,
                _ => return None,
            }
        }
        if t.lang.is_empty() && hi > 0 {
            t.lang = "hi".into();
            hi -= 1;
        }
        if hi > 0 {
            t.flags.push("sdh");
        }
        if t.lang.is_empty() {
            t.lang = "und".into();
        }
        t.flags.sort_unstable();
        t.flags.dedup();
        Some(t)
    }
    fn priority(&self) -> u8 {
        self.flags
            .iter()
            .map(|&v| match v {
                "sdh" => 1,
                "forced" => 2,
                "commentary" => 3,
                _ => 0,
            })
            .max()
            .unwrap_or(0)
    }
}

const SEP: [char; 7] = ['.', ' ', '-', '_', '[', '(', ']'];
fn tail<'a>(s: &'a str, stem: &str) -> Option<&'a str> {
    if !s.get(..stem.len())?.eq_ignore_ascii_case(stem) {
        return None;
    }
    let rest = &s[stem.len()..];
    (rest.is_empty() || rest.starts_with(SEP)).then(|| rest.trim_start_matches(SEP))
}
fn number(s: &str) -> Option<u32> {
    s.bytes()
        .all(|c| c.is_ascii_digit())
        .then(|| s.parse().ok())
        .flatten()
}
type Episode = (String, Option<u32>, Vec<u32>);
fn episode(stem: &str) -> Option<(Episode, &str)> {
    for (i, c) in stem.char_indices() {
        if i == 0
            || !stem[..i].ends_with(SEP)
            || !(c.is_ascii_digit() || c.eq_ignore_ascii_case(&'s'))
        {
            continue;
        }
        let rest = &stem[i..];
        let end = rest.find(SEP).unwrap_or(rest.len());
        let token = rest[..end].to_ascii_lowercase();
        let title = stem[..i].trim_end_matches(SEP).to_ascii_lowercase();
        if title.is_empty() {
            continue;
        }
        let (season, eps) = if let Some((season, eps)) = token
            .strip_prefix('s')
            .and_then(|t| t.split_once('e'))
            .or_else(|| token.split_once('x'))
        {
            let Some(n) = number(season) else { continue };
            let Some(v) = eps.split('e').map(number).collect::<Option<Vec<_>>>() else {
                continue;
            };
            (Some(n), v)
        } else if let Some(ep) = token.strip_suffix('화').and_then(number) {
            (None, vec![ep])
        } else {
            continue;
        };
        return Some(((title, season, eps), rest[end..].trim_start_matches(SEP)));
    }
    None
}

fn location(dir: &str, stem: &str) -> Option<u8> {
    let mut parts = dir.trim_matches('/').split('/');
    if dir.is_empty() {
        return Some(0);
    }
    let root = parts.next()?.to_ascii_lowercase();
    if !matches!(root.as_str(), "subs" | "subtitles") {
        return None;
    }
    match parts.next() {
        None => Some(1),
        Some(name) if name.eq_ignore_ascii_case(stem) && parts.next().is_none() => Some(2),
        _ => None,
    }
}

pub fn matches(video: &str, count: i32, items: &[Candidate], preferred: &[&str]) -> Vec<Match> {
    let stem = video.rsplit_once('.').map_or(video, |v| v.0);
    let fallback = episode(stem);
    let prefs = preferred
        .iter()
        .filter_map(|v| normalize(v))
        .collect::<Vec<_>>();
    let mut exact = Vec::new();
    let mut other = Vec::new();
    let mut index = HashMap::new();
    for c in items {
        if let Some((file, ext)) = c.name.rsplit_once('.') {
            index.insert(
                (c.dir, file.to_ascii_lowercase(), ext.to_ascii_lowercase()),
                c,
            );
        }
    }
    for c in items {
        let Some((file, ext)) = c.name.rsplit_once('.') else {
            continue;
        };
        let Some(loc) = location(c.dir, stem) else {
            continue;
        };
        let mut pair = None;
        let (format, priority) = match ext.to_ascii_lowercase().as_str() {
            "ass" => ("ASS", 0),
            "ssa" => ("SSA", 0),
            "srt" => ("SRT", 1),
            "vtt" => ("WebVTT", 2),
            "smi" => ("SMI", 3),
            "sami" => ("SAMI", 4),
            "sup" => ("PGS", 6),
            "idx" => {
                let Some(sub) = index.get(&(c.dir, file.to_ascii_lowercase(), "sub".into())) else {
                    continue;
                };
                if sub.mime.eq_ignore_ascii_case("text/x-microdvd") {
                    continue;
                }
                pair = Some(sub.id);
                ("VobSub", 6)
            }
            "sub" => {
                // Confirm the actual payload at read time. No fd per directory entry.
                if c.mime.eq_ignore_ascii_case("application/vobsub")
                    || (!c.mime.eq_ignore_ascii_case("text/x-microdvd")
                        && index.contains_key(&(c.dir, file.to_ascii_lowercase(), "idx".into())))
                {
                    continue;
                }
                ("MicroDVD", 5)
            }
            _ => continue,
        };
        let numbered = file
            .split_once('_')
            .filter(|(n, _)| number(n).is_some() && (loc == 2 || loc == 1 && count == 1));
        let (list, suffix) = if let Some(s) = tail(file, stem) {
            (&mut exact, s)
        } else if let Some((_, lang)) = numbered {
            (&mut exact, lang)
        } else if let (Some((target, _)), Some((id, s))) = (&fallback, episode(file)) {
            if *target != id {
                continue;
            }
            (&mut other, s)
        } else {
            continue;
        };
        let Some(tags) = Tags::parse(suffix) else {
            continue;
        };
        if numbered.is_some() && tail(file, stem).is_none() && tags.lang == "und" {
            continue;
        }
        let key = (
            rank(&tags.lang, tags.unified, &prefs),
            loc,
            tags.priority(),
            priority,
            if c.dir.is_empty() {
                c.name.to_owned()
            } else {
                format!("{}/{}", c.dir.trim_end_matches('/'), c.name)
            },
            c.id,
        );
        let flags = if tags.flags.is_empty() {
            "normal".into()
        } else {
            tags.flags.join("+")
        };
        let title = title(&tags.lang, &flags, format);
        list.push((
            key,
            Match {
                id: c.id,
                pair,
                lang: tags.lang,
                flags,
                format,
                secondary: priority < 6,
                title,
            },
        ));
    }
    let mut result = if exact.is_empty() { other } else { exact };
    result.sort_by(|a, b| a.0.cmp(&b.0));
    result.into_iter().map(|(_, m)| m).collect()
}
