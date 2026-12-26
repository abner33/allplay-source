use allplay_core::{
    playlist::order,
    subs::{self, Candidate},
};
use std::{fs, time::Instant};

const DIR: &str = "tests/data";

#[test]
fn natural_sort() {
    let table = fs::read_to_string(format!("{DIR}/natural_sort.tsv")).unwrap();
    assert_eq!(table.lines().skip(1).count(), 26);
    for row in table.lines().skip(1) {
        let f: Vec<_> = row.split('\t').collect();
        let names: Vec<_> = f[2].split(';').collect();
        let actual = order(&names)
            .iter()
            .map(|&i| names[i as usize])
            .collect::<Vec<_>>()
            .join(";");
        assert_eq!(actual, f[3], "{}", f[0]);
    }
}

#[test]
fn sort_10000() {
    let files = (0..10000)
        .map(|i| format!("Season 1/에피소드 {}.mp4", i * 7919 % 10000))
        .collect::<Vec<_>>();
    let names = files.iter().map(String::as_str).collect::<Vec<_>>();
    let t = Instant::now();
    let sorted = order(&names);
    println!("10000 names {:?}", t.elapsed());
    for (i, &index) in sorted.iter().enumerate() {
        assert_eq!(index as usize * 7919 % 10000, i);
    }
}

#[test]
fn subtitle_matching() {
    let table = fs::read_to_string(format!("{DIR}/subtitle_matching.tsv")).unwrap();
    assert_eq!(table.lines().skip(1).count(), 51);
    let mut failures = Vec::new();
    for row in table.lines().skip(1) {
        let f: Vec<_> = row.split('\t').collect();
        let mut paths = Vec::new();
        let items = f[5]
            .split(';')
            .enumerate()
            .map(|(i, item)| {
                let (path, hint) = item.split_once('|').unwrap_or((item, ""));
                paths.push(path);
                let (dir, name) = path.rsplit_once('/').unwrap_or(("", path));
                let mime = match hint {
                    "vobsub_bin" => "application/vobsub",
                    "microdvd" => "text/x-microdvd",
                    _ => "application/octet-stream",
                };
                Candidate {
                    id: i as i64,
                    dir,
                    name,
                    mime,
                    size: 100,
                }
            })
            .collect::<Vec<_>>();
        let tracks = subs::matches(
            f[3],
            f[4].parse().unwrap(),
            &items,
            &f[2].split(',').collect::<Vec<_>>(),
        );
        let mut result: [Vec<String>; 4] = Default::default();
        for m in tracks {
            let mut path = paths[m.id as usize].to_owned();
            if let Some(id) = m.pair {
                path.push('+');
                path.push_str(paths[id as usize]);
            }
            assert!(m.title.contains(m.format) && !m.title.contains("allplay://"));
            result[0].push(path);
            result[1].push(m.lang);
            result[2].push(m.flags);
            result[3].push(m.secondary.to_string());
        }
        let actual = result.map(|v| {
            if v.is_empty() {
                "NONE".to_string()
            } else {
                v.join(";")
            }
        });
        if actual != f[6..10] {
            failures.push(format!("{} {actual:?}", f[0]));
        }
    }
    assert!(failures.is_empty(), "{failures:?}");
}

#[test]
fn decoding() {
    let expected = fs::read_to_string(format!("{DIR}/encoding/sample_utf8_nobom.srt")).unwrap();
    let mut count = 0;
    for item in fs::read_dir(format!("{DIR}/encoding")).unwrap() {
        let path = item.unwrap().path();
        let (text, bad) = subs::read_text(fs::File::open(&path).unwrap()).unwrap();
        if path.ends_with("sample_corrupt.srt") {
            assert!(
                bad && text.contains("정상 줄입니다.") && text.contains("복구 확인 줄."),
                "{text}"
            );
        } else {
            assert!(!bad && text.contains("똠방각하 뷁햏"));
            if path.extension().unwrap() == "srt" {
                assert_eq!(text, expected);
            }
        }
        count += 1;
    }
    assert_eq!(count, 7);
    for be in [true, false] {
        let bytes: Vec<_> = expected
            .encode_utf16()
            .flat_map(|v| if be { v.to_be_bytes() } else { v.to_le_bytes() })
            .collect();
        assert_eq!(
            subs::read_text(bytes.as_slice()).unwrap(),
            (expected.clone(), false)
        );
    }
    use std::io::Read;
    assert!(subs::read_text(std::io::repeat(b'a').take(subs::MAX_TEXT)).is_ok());
    assert!(subs::read_text(std::io::repeat(b'a')).is_err());
}

#[test]
fn numbered_requires_language() {
    let files = ["2_.srt", "1_1080p.srt", "2_forced.srt", "3_English.srt"];
    let items: Vec<_> = files
        .iter()
        .enumerate()
        .map(|(i, name)| Candidate {
            id: i as i64,
            dir: "Subs",
            name,
            mime: "",
            size: 100,
        })
        .collect();
    let result = subs::matches("Movie.mkv", 1, &items, &["en"]);
    assert_eq!(result.len(), 1);
    assert_eq!(result[0].id, 3);
}

#[test]
fn utf8_multiple_zeros() {
    let sample="1\n00:00:00,000 --> 00:00:02,000\nA\0A\0A\0A\0\n\n2\n00:00:03,000 --> 00:00:04,000\nNORMAL\n";
    assert_eq!(
        subs::read_text(sample.as_bytes()).unwrap(),
        (sample.replace('\0', "�"), true)
    );
}
