use std::cmp::Ordering;

fn digits(bytes: &[u8]) -> (&[u8], &[u8]) {
    let len = bytes.iter().take_while(|b| b.is_ascii_digit()).count();
    let zeros = bytes[..len].iter().take_while(|&&b| b == b'0').count();
    (&bytes[zeros..len], &bytes[len..])
}

fn stem_cmp(a: &str, b: &str) -> Ordering {
    let (mut x, mut y) = (a.as_bytes(), b.as_bytes());
    while let (Some(&left), Some(&right)) = (x.first(), y.first()) {
        let order = if left.is_ascii_digit() && right.is_ascii_digit() {
            let (l, rx) = digits(x);
            let (r, ry) = digits(y);
            let width = (y.len() - ry.len()).cmp(&(x.len() - rx.len()));
            (x, y) = (rx, ry);
            l.len().cmp(&r.len()).then_with(|| l.cmp(r)).then(width)
        } else {
            (x, y) = (&x[1..], &y[1..]);
            left.to_ascii_lowercase().cmp(&right.to_ascii_lowercase())
        };
        if !order.is_eq() {
            return order;
        }
    }
    x.len().cmp(&y.len()).then_with(|| a.cmp(b))
}

fn compare(a: &str, b: &str) -> Ordering {
    let (mut left, mut right) = (a.split('/').peekable(), b.split('/').peekable());
    loop {
        match (left.next(), right.next()) {
            (Some(x), Some(y)) => {
                let split = |s: &str, folder: bool| if folder { None } else { s.rfind('.') };
                let i = split(x, left.peek().is_some()).unwrap_or(x.len());
                let j = split(y, right.peek().is_some()).unwrap_or(y.len());
                let order = stem_cmp(&x[..i], &y[..j])
                    .then_with(|| {
                        x[i..]
                            .bytes()
                            .map(|b| b.to_ascii_lowercase())
                            .cmp(y[j..].bytes().map(|b| b.to_ascii_lowercase()))
                    })
                    .then_with(|| x.cmp(y));
                if !order.is_eq() {
                    return order;
                }
            }
            (l, r) => return l.cmp(&r),
        }
    }
}

pub fn order(names: &[&str]) -> Vec<i32> {
    let mut indices: Vec<_> = (0..names.len() as i32).collect();
    indices.sort_by(|&a, &b| compare(names[a as usize], names[b as usize]));
    indices
}
