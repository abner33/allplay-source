//! Shader inputs, independent of EGL. The fixed step is one analysis row.
use super::signals::{ema, Signals, N};
use std::f64::consts::{PI, TAU};
const DT: f64 = 0.02;
// Math.hypot scales by its largest argument before summing squares.
// A one-ulp difference can reverse the orientation of a merging pair.
fn distance(x: f64, y: f64) -> f64 {
    let m = x.abs().max(y.abs());
    if m == 0. {
        0.
    } else {
        ((x / m).powi(2) + (y / m).powi(2)).sqrt() * m
    }
}
fn smooth(x: f64) -> f64 {
    let x = x.clamp(0., 1.);
    x * x * (3. - 2. * x)
}
fn follow(y: &mut f64, x: f64, t: f64) {
    *y = ema(*y, x, DT, t)
}
struct Rng(u32);
impl Rng {
    fn next(&mut self) -> f64 {
        self.0 = self.0.wrapping_add(0x6d2b79f5);
        let a = self.0;
        let t = (a ^ (a >> 15)).wrapping_mul(1 | a);
        let t = t.wrapping_add((t ^ (t >> 7)).wrapping_mul(61 | t)) ^ t;
        (t ^ (t >> 14)) as f64 / 4294967296.
    }
}
pub struct Pass {
    pub name: &'static str,
    pub count: i32,
    pub blend: i32,
    pub vertices: i32,
    pub uniforms: Vec<(&'static str, Vec<f32>)>,
    pub data: Vec<f32>,
}
impl Pass {
    pub fn new(name: &'static str, count: i32, blend: i32) -> Self {
        Self {
            name,
            count,
            blend,
            vertices: 4,
            uniforms: vec![],
            data: vec![],
        }
    }
    fn set<const K: usize>(&mut self, name: &'static str, v: [f64; K]) {
        self.uniforms.push((name, v.map(|x| x as f32).to_vec()));
    }
}
#[derive(Default)]
struct Space {
    speed: f64,
    travel: f64,
    glow: f64,
    van: [f64; 2],
    drift: [f64; 2],
    hue: f64,
    spin: f64,
    gal: f64,
    high: [f64; 3],
    bright: f64,
}
impl Space {
    fn update(&mut self, s: &Signals, progress: f64, calm: bool, tint: f64) {
        let v = (0.012 + 0.16 * s.slow.powi(2) * (0.5 + s.energy))
            * (1. - 0.9 * s.quiet)
            * if calm { 0.25 } else { 1. };
        follow(&mut self.speed, v, 1.5);
        self.travel = (self.travel + self.speed * DT) % 1.;
        follow(&mut self.glow, s.low * (1. - s.quiet), 1.5);
        let a = s.section as f64 * 2.4 + self.spin * 0.1;
        let k = if calm { 0. } else { 0.30 };
        follow(&mut self.van[0], a.cos() * k, 4.);
        follow(&mut self.van[1], a.sin() * k, 4.);
        self.drift[0] = (self.drift[0] + (0.02 + self.speed * 0.25) * DT * 0.5) % 20.;
        self.drift[1] = (self.drift[1] + self.speed * 0.12 * DT) % 20.;
        follow(&mut self.hue, tint, 4.);
        self.spin += (0.03 + self.speed * 0.8) * DT;
        follow(&mut self.gal, progress, 3.);
        for (i, x) in self.high.iter_mut().enumerate() {
            follow(x, if calm { 0. } else { s.hit[4 + i] as f64 }, 0.04);
        }
        self.bright = s.bright;
    }
}
#[derive(Default, Clone, Copy)]
struct Cell {
    x: f64,
    y: f64,
    vx: f64,
    vy: f64,
    r: f64,
    a: f64,
    gen: u32,
    tint: f64,
    d: f64,
    rate: f64,
    age: f64,
    dying: f64,
    phase: f64,
}
impl Cell {
    fn new(rng: &mut Rng, x: f64, y: f64, r: f64, gen: u32) -> Self {
        Self {
            x,
            y,
            r,
            gen,
            a: rng.next() * TAU,
            tint: rng.next() * 0.1 - 0.05,
            phase: rng.next() * TAU,
            ..Self::default()
        }
    }
    fn radius(&self) -> f64 {
        self.r * (1. + 0.42 * smooth(self.d))
    }
}
struct Cells {
    rng: Rng,
    list: Vec<Cell>,
    wob: f64,
    hue: f64,
    drift: f64,
    flash: f64,
    merge: f64,
    wait: f64,
}
impl Cells {
    fn new() -> Self {
        let mut rng = Rng(11);
        let list = vec![Cell::new(&mut rng, 0., 0., 0.42, 0)];
        Self {
            rng,
            list,
            wob: 0.,
            hue: 0.,
            drift: 0.,
            flash: 0.,
            merge: 0.,
            wait: 0.,
        }
    }
    #[allow(clippy::approx_constant)] // Preserve prototype radii, including its rounding.
    fn update(&mut self, s: &Signals, progress: f64, [w, h]: [f64; 2], calm: bool, tint: f64) {
        let live: Vec<_> = (0..self.list.len())
            .filter(|&i| self.list[i].dying == 0.)
            .collect();
        let cap = ((5. + 9. * progress + 5. * s.energy) * (w * h).sqrt())
            .clamp(5., 28.)
            .round() as usize;
        let active = live.iter().filter(|&&i| self.list[i].rate > 0.).count();
        let goal = 0.70 * (w * h / ((live.len() + active) as f64).max(2.2)).sqrt();
        self.wait -= DT;
        if s.kick > 0.25 && self.wait <= 0. {
            let mut best = 0.;
            let mut idx = None;
            for &i in &live {
                let c = &self.list[i];
                let k = c.r * (1. + 0.2 * self.rng.next());
                if c.rate == 0. && k > best {
                    idx = Some(i);
                    best = k;
                }
            }
            if let Some(i) = idx {
                let c = &mut self.list[i];
                let beat = if s.beat == 0. { 0.7 } else { s.beat };
                c.rate = 1.
                    / if calm {
                        2.5
                    } else {
                        (beat * 1.6).clamp(0.6, 1.2)
                    };
                c.a = self.rng.next() * TAU;
                self.wait = if calm { 2. } else { 0. };
            }
            if live.len() >= cap {
                if let Some(&i) = live
                    .iter()
                    .filter(|&&i| self.list[i].rate == 0.)
                    .min_by(|&&i, &&j| self.list[j].age.total_cmp(&self.list[i].age))
                {
                    self.list[i].dying = 0.001;
                }
            }
        }
        self.merge -= DT;
        if s.quiet > 0.8 && live.len() > 1 && self.merge <= 0. {
            let mut pair = None;
            let mut best = 9.;
            for &i in &live {
                for &j in &live {
                    let (p, q) = (self.list[i], self.list[j]);
                    if i == j || p.rate != 0. || q.rate != 0. {
                        continue;
                    }
                    let d = distance(p.x - q.x, p.y - q.y) - p.r - q.r;
                    if d < best {
                        best = d;
                        pair = Some((i, j));
                    }
                }
            }
            if let Some((i, j)) = pair {
                let (p, q) = (self.list[i], self.list[j]);
                let mut m = Cell::new(
                    &mut self.rng,
                    (p.x + q.x) / 2.,
                    (p.y + q.y) / 2.,
                    distance(p.r, q.r),
                    p.gen.min(q.gen),
                );
                m.a = (q.y - p.y).atan2(q.x - p.x);
                m.d = 1.;
                m.rate = -1. / 1.4;
                m.tint = p.tint;
                self.list.remove(i.max(j));
                self.list.remove(i.min(j));
                self.list.push(m);
                self.merge = 0.5;
            }
        }
        let mut next = Vec::with_capacity(self.list.len() + 2);
        for mut c in self.list.drain(..) {
            c.age += DT;
            c.phase += DT * 1.3;
            if c.dying != 0. {
                c.dying += DT / 0.9;
                if c.dying >= 1. {
                    continue;
                }
            }
            if c.rate != 0. {
                c.d += c.rate * DT;
                if c.d >= 1. {
                    for k in [-1., 1.] {
                        let mut n = Cell::new(
                            &mut self.rng,
                            c.x + c.a.cos() * 0.7071 * c.r * k,
                            c.y + c.a.sin() * 0.7071 * c.r * k,
                            c.r * 0.7071,
                            c.gen + 1,
                        );
                        n.vx = c.vx + c.a.cos() * k * 0.12;
                        n.vy = c.vy + c.a.sin() * k * 0.12;
                        n.tint = (c.tint + (self.rng.next() - 0.5) * 0.06).clamp(-0.12, 0.12);
                        n.a = c.a + if k < 0. { PI } else { 0. };
                        n.dying = c.dying;
                        next.push(n);
                    }
                    continue;
                }
                if c.d <= 0. {
                    c.d = 0.;
                    c.rate = 0.;
                }
            } else {
                follow(&mut c.r, goal.min(0.46), 1.6);
            }
            next.push(c);
        }
        let (mut gx, mut gy, mut mass) = (0., 0., 1e-9);
        for i in 0..next.len() {
            let (left, right) = next.split_at_mut(i + 1);
            let p = &mut left[i];
            gx += p.x * p.r * p.r;
            gy += p.y * p.r * p.r;
            mass += p.r * p.r;
            for q in right {
                let (dx, dy) = (q.x - p.x, q.y - p.y);
                let d = distance(dx, dy) + 1e-5;
                let over = (p.radius() + q.radius()) * 0.97 - d;
                if over > 0. {
                    let f = over * 5. * DT / d;
                    p.vx -= dx * f;
                    p.vy -= dy * f;
                    q.vx += dx * f;
                    q.vy += dy * f;
                }
            }
        }
        for c in &mut next {
            for (x, v, g, size) in [(&mut c.x, &mut c.vx, gx, w), (&mut c.y, &mut c.vy, gy, h)] {
                *v -= g / mass * 0.5 * DT;
                *v -= *x / size.powi(2) * 0.16 * DT;
                let m = size - c.r * 1.05;
                if x.abs() > m {
                    *v -= (*x - x.signum() * m) * 9. * DT;
                }
                *v *= (-DT * 2.2).exp();
                *x += *v * DT * 3.;
            }
        }
        self.list = next;
        follow(
            &mut self.wob,
            if calm {
                0.
            } else {
                (s.level[2] as f64 + s.level[3] as f64) / 2.
            },
            0.12,
        );
        follow(
            &mut self.flash,
            if calm {
                0.
            } else {
                s.hit[5].max(s.hit[6]) as f64
            },
            0.05,
        );
        follow(&mut self.hue, tint * 1.6, 3.);
        self.drift = (self.drift + DT * 0.006) % 20.;
    }
}

struct Stroke {
    band: usize,
    p: [f64; 2],
    q: [f64; 2],
    sweep: f64,
    width: f64,
    ink: usize,
    progress: f32,
    lit: f32,
}
struct Figure {
    k: usize,
    scale: f64,
    from: f64,
    rot: f64,
    inner: f64,
    strokes: Vec<Stroke>,
    per: [f64; N],
}
impl Figure {
    fn new(k: usize, scale: f64, rot: f64) -> Self {
        let n = k as f64;
        let skip = if k < 4 {
            1
        } else if k < 8 {
            2
        } else {
            3
        };
        let inner = if k == 4 {
            std::f64::consts::FRAC_1_SQRT_2
        } else {
            (PI * skip as f64 / n).cos()
        };
        let side = 2. * (PI / n).sin();
        let mut strokes = vec![];
        let mut per = [0.; N];
        let mut add = |band: usize, p, q, sweep, width, ink| {
            per[band] += 1.;
            strokes.push(Stroke {
                band,
                p,
                q,
                sweep,
                width,
                ink,
                progress: 0.,
                lit: 0.,
            });
        };
        let point = |i: f64| {
            let a = rot + i * TAU / n;
            [a.cos(), a.sin()]
        };
        let origin = [0.; 2];
        add(0, origin, [1., rot], TAU, 2.6, 1);
        add(1, [-3., 0.], [3., 0.], 0., 1., 0);
        add(1, [0., -3.], [0., 3.], 0., 1., 0);
        for i in 0..k {
            let p = point(i as f64);
            let q = point((i + 1) as f64);
            let a = (q[1] - p[1]).atan2(q[0] - p[0]);
            add(2, p, [side, a - 0.32], 0.64, 1.1, 0);
            add(3, p, q, 0., 2.4, 1);
            if k > 4 || k == 4 && i < 2 {
                add(4, p, point((i + skip) as f64), 0., 1.7, 2);
            }
            if k == 3 {
                add(4, p, p.map(|x| -x / 2.), 0., 1.7, 2);
            }
            add(5, p.map(|x| x * 1.03), p.map(|x| x * 1.42), 0., 1.1, 0);
            add(
                5,
                origin,
                [1.26, rot + i as f64 * TAU / n + 0.03 * TAU / n],
                TAU / n * 0.94,
                1.1,
                2,
            );
            for j in 0..4 {
                let a = point(i as f64 + j as f64 / 4.);
                add(
                    6,
                    a,
                    a.map(|x| x * if j == 0 { 1.12 } else { 1.06 }),
                    0.,
                    1.3,
                    0,
                );
            }
        }
        add(0, origin, [inner, rot + PI / n], TAU, 2.6, 1);
        Self {
            k,
            scale,
            from: scale,
            rot,
            inner,
            strokes,
            per,
        }
    }
}
struct Draft {
    figs: Vec<Figure>,
    zoom: f64,
    zoom_now: f64,
    motion: f64,
    hold: f64,
    credit: [f32; N],
    act: [f32; N],
    spin: f64,
    alpha: f64,
}
impl Draft {
    fn new() -> Self {
        Self {
            figs: vec![Figure::new(5, 1., -PI / 2.)],
            zoom: 0.,
            zoom_now: 0.,
            motion: 0.,
            hold: 0.,
            credit: [0.; N],
            act: [0.; N],
            spin: 0.,
            alpha: 1.,
        }
    }
    fn update(&mut self, s: &Signals, flow: f64, calm: bool) {
        let f = self.figs.last_mut().unwrap();
        for a in &mut self.act {
            *a = (*a as f64 * (-DT / 2.).exp()) as f32;
        }
        for o in &s.onsets {
            let b = o.band;
            self.act[b] = 1.;
            self.credit[b] =
                (self.credit[b] as f64 + (f.per[b] / 7.).max(1.) * (0.6 + 0.6 * o.strength)) as f32;
        }
        let act = self.act.into_iter().fold(0., f32::max) as f64;
        for (b, c) in self.credit.iter_mut().enumerate() {
            *c = (*c as f64 + DT * f.per[b] / 11. * flow * (1. - 0.8 * self.act[b] as f64)).min(6.)
                as f32;
        }
        let mut left = 0.;
        let mut busy = [0.; N];
        for st in &mut f.strokes {
            if st.progress >= 1. {
                st.lit = (st.lit as f64 - DT / 0.5).max(0.) as f32;
                continue;
            }
            left += 1.;
            let b = st.band;
            if busy[b] < 3. && self.credit[b] > busy[b] {
                busy[b] += 1.;
                let len = if st.sweep != 0. {
                    st.sweep
                } else {
                    (st.q[0] - st.p[0]).hypot(st.q[1] - st.p[1])
                };
                st.progress =
                    (st.progress as f64 + DT / (0.16 + 0.13 * len).clamp(0.2, 0.9)).min(1.) as f32;
                st.lit = 1.;
                if st.progress >= 1. {
                    self.credit[b] -= 1.;
                }
            }
        }
        self.hold = if left < (f.strokes.len() as f64) * 0.08 {
            self.hold + DT
        } else {
            0.
        };
        if self.motion == 0. && self.hold > 0.35 {
            let mut k = (3. + s.bright * 9. + (s.section % 3) as f64 - 1.)
                .clamp(3., 9.)
                .round() as usize;
            if k == f.k {
                k = if k >= 9 { 8 } else { k + 1 };
            }
            let next = Figure::new(k, f.scale * f.inner, f.rot + PI / f.k as f64);
            self.figs.push(next);
            self.motion = 1e-6;
            for f in &mut self.figs {
                f.from = f.scale;
            }
            self.credit.fill(0.);
            self.hold = 0.;
        }
        if self.motion != 0. {
            self.motion = (self.motion + DT / 1.6 * flow * (0.4 + 0.6 * act)).min(1.);
            let z = (1. / self.figs.last().unwrap().from).powf(smooth(self.motion));
            for f in &mut self.figs {
                f.scale = f.from * z;
            }
            self.zoom_now = z.log2();
            if self.motion >= 1. {
                self.zoom = (self.zoom + self.zoom_now) % 64.;
                self.zoom_now = 0.;
                self.motion = 0.;
                self.figs.retain(|x| x.scale < 7.);
            }
        }
        if !calm {
            self.spin = (self.spin + 0.10 * flow * (0.25 + 0.75 * act) * DT) % TAU;
        }
        follow(&mut self.alpha, 1. - 0.55 * s.quiet, 1.);
    }
    fn lines(&self, calm: bool, reduced: bool, short: f64) -> Vec<f32> {
        let (sin, cos) = self.spin.sin_cos();
        let mut data = vec![];
        for (i, f) in self.figs.iter().enumerate() {
            let depth = self.figs.len() - i - 1;
            if reduced && depth >= 3 {
                continue;
            }
            let mut scale = f.scale * 0.70;
            let mut a = self.alpha * (1.5 - 0.42 * (f.scale - 1.).max(0.)).clamp(0., 1.);
            if calm && self.motion != 0. {
                scale = if depth > 1 && f.scale > 1.01 {
                    9. * 0.70
                } else {
                    0.70
                };
                a *= if depth == 0 {
                    self.motion
                } else {
                    1. - self.motion
                };
            } else if calm && depth > 0 {
                continue;
            }
            let rotate =
                |[x, y]: [f64; 2]| [(x * cos - y * sin) * scale, (x * sin + y * cos) * scale];
            for st in &f.strokes {
                if st.progress == 0. || a <= 0. {
                    continue;
                }
                let [x, y] = rotate(st.p);
                let [u, v] = if st.sweep != 0. {
                    [st.q[0] * scale, st.q[1] + self.spin]
                } else {
                    rotate(st.q)
                };
                let fine = [0.55, 0.95, 0.85][st.ink];
                data.extend(
                    [
                        x,
                        y,
                        u,
                        v,
                        st.sweep,
                        if calm { 1. } else { st.progress as f64 },
                        (st.width * (short / 720.)).max(1.),
                        a * fine * if calm { st.progress as f64 } else { 1. },
                        st.ink as f64,
                        if calm { 0. } else { st.lit as f64 },
                    ]
                    .map(|x| x as f32),
                );
            }
        }
        data
    }
}
struct Pond {
    rng: Rng,
    drops: [[f64; 4]; 10],
    bands: [f64; 10],
    last_b: [f32; N],
    last: f64,
    idle: f64,
}
impl Pond {
    fn update(&mut self, s: &Signals, progress: f64, [w, h]: [f64; 2], calm: bool) {
        for d in &mut self.drops {
            d[2] += DT;
            if d[2] > 4. {
                d[3] = 0.;
            }
        }
        self.last += DT;
        for t in &mut self.last_b {
            *t = (*t as f64 + DT) as f32;
        }
        self.idle = if !s.onsets.is_empty() || s.silent_for > 0. {
            0.
        } else {
            self.idle + DT
        };
        let mut drop = |band: usize, strength: f64| {
            let rank = |d: &[f64; 4]| d[3] * (-d[2]).exp();
            let i = (0..10)
                .min_by(|&i, &j| rank(&self.drops[i]).total_cmp(&rank(&self.drops[j])))
                .unwrap();
            let a = self.rng.next() * TAU;
            let r = (0.55 + 0.35 * progress) * self.rng.next().sqrt();
            self.drops[i] = [
                (a.cos() * r * 0.85).clamp(-0.9, 0.9) * w,
                a.sin() * r * h,
                0.,
                strength,
            ];
            self.bands[i] = band as f64;
        };
        if self.idle > 2. {
            self.idle -= if calm { 3. } else { 1.2 };
            let loudest = (0..N)
                .min_by(|&i, &j| s.level[j].total_cmp(&s.level[i]))
                .unwrap();
            drop(loudest, 0.45);
        }
        for o in &s.onsets {
            if self.last < (if calm { 1.2 } else { 0.24 })
                || (self.last_b[o.band] as f64) < (if calm { 3. } else { 0.7 })
            {
                continue;
            }
            self.last = 0.;
            self.last_b[o.band] = 0.;
            drop(o.band, 0.45 + 0.55 * o.strength);
        }
    }
}

pub struct Scenes {
    space: Space,
    cells: Cells,
    draft: Draft,
    pond: Pond,
    pub history: [u8; 44 * N],
    head: usize,
    step: f64,
    peak: [f32; N],
    level: [f32; N],
    gather: f64,
    time: f64,
    flow: f64,
    hue: f64,
    slow: f64,
}
impl Default for Scenes {
    fn default() -> Self {
        Self {
            space: Space::default(),
            cells: Cells::new(),
            draft: Draft::new(),
            pond: Pond {
                rng: Rng(5),
                drops: [[0., 0., 9., 0.]; 10],
                bands: [0.; 10],
                last_b: [9.; N],
                last: 9.,
                idle: 0.,
            },
            history: [0; 44 * N],
            head: 0,
            step: 0.,
            peak: [0.; N],
            level: [0.; N],
            gather: 0.,
            time: 0.,
            flow: 0.,
            hue: 0.,
            slow: 0.,
        }
    }
}
impl Scenes {
    // Keep only the sky moving when there is no audio analysis.
    pub fn idle_space(&mut self, calm: bool) {
        self.space.update(&Signals::default(), 0., calm, 0.);
    }
    pub fn update(&mut self, s: &Signals, progress: f64, half: [f64; 2], calm: bool) {
        let tint = [0., 0.10, -0.12, 0.18, -0.06][s.section as usize % 5];
        follow(&mut self.hue, tint, 3.);
        self.slow = s.slow;
        follow(
            &mut self.flow,
            s.level.into_iter().fold(0., f32::max) as f64,
            0.5,
        );
        let flow = (self.flow / 0.5).min(1.);
        self.space.update(s, progress, calm, tint);
        self.cells.update(s, progress, half, calm, tint);
        self.draft.update(s, flow, calm);
        self.pond.update(s, progress, half, calm);
        for b in 0..N {
            self.peak[b] = self.peak[b].max(s.level[b] * if calm { 0.5 } else { 1. });
            self.level[b] = ema(
                self.level[b] as f64,
                s.level[b] as f64,
                DT,
                if calm { 0.8 } else { 0.05 },
            ) as f32;
        }
        self.step += DT / 0.25 * flow * if calm { 0.25 } else { 1. };
        if self.step >= 1. {
            self.step -= 1.;
            self.head = (self.head + 1) % 44;
            for b in 0..N {
                self.history[self.head * N + b] = (self.peak[b] as f64 * 255.) as u8;
            }
            self.peak.fill(0.);
        }
        follow(
            &mut self.gather,
            if calm {
                1.
            } else {
                (0.35 + progress * 1.3).clamp(0., 1.) * (1. - 0.35 * s.quiet)
            },
            1.2,
        );
        self.time += DT;
    }
    pub fn passes(
        &self,
        index: usize,
        half: [f64; 2],
        short: f64,
        calm: bool,
        reduced: bool,
    ) -> Vec<Pass> {
        match index {
            0 => {
                let s = &self.space;
                let mut sky = Pass::new("space_sky", 1, 0);
                sky.set("u_drift", s.drift);
                sky.set("u_glow", [s.glow]);
                sky.set("u_hue", [s.hue]);
                sky.set("u_galaxy", [s.gal]);
                sky.set("u_van", s.van);
                sky.set("u_spin", [s.spin]);
                let mut stars = Pass::new("space_stars", if reduced { 700 } else { 1400 }, 2);
                stars.set("u_travel", [s.travel]);
                stars.set("u_streak", [if calm { 0. } else { s.speed * 0.045 }]);
                stars.set("u_warm", [s.bright]);
                stars.set("u_van", s.van);
                stars.set("u_high", s.high);
                vec![sky, stars]
            }
            1 => {
                let s = &self.cells;
                let mut field = Pass::new("cells_field", 1, 0);
                field.set("u_drift", [s.drift, 0.]);
                field.set("u_hue", [s.hue]);
                let mut cell = Pass::new("cells_cell", s.list.len() as i32, 1);
                cell.set("u_wobble", [s.wob]);
                cell.set("u_flash", [s.flash]);
                for c in &s.list {
                    cell.data.extend(
                        [
                            c.x,
                            c.y,
                            c.r,
                            c.a,
                            smooth(c.d),
                            s.hue + 0.42 + c.tint + 0.035 * (c.gen % 5) as f64,
                            1. - smooth(c.dying),
                            c.phase,
                        ]
                        .map(|x| x as f32),
                    );
                }
                vec![field, cell]
            }
            2 => {
                let s = &self.draft;
                let mut paper = Pass::new("draft_paper", 1, 0);
                paper.set("u_zoom", [if calm { 0. } else { s.zoom + s.zoom_now }]);
                paper.set("u_hue", [self.hue]);
                paper.set("u_slow", [self.slow]);
                let data = s.lines(calm, reduced, short);
                if data.is_empty() {
                    return vec![paper];
                }
                let mut lines = Pass::new("draft_line", (data.len() / 10) as i32, 1);
                lines.vertices = 98;
                lines.data = data;
                lines.set("u_hue", [self.hue]);
                vec![paper, lines]
            }
            3 => {
                let mut ridge = Pass::new("ridge", 44, 0);
                ridge.vertices = 194;
                ridge.set("u_head", [self.head as f64]);
                ridge.set("u_step", [self.step]);
                ridge.set("u_hue", [self.hue]);
                vec![ridge]
            }
            4 => {
                let c = ((if reduced { 2300. } else { 4600. }) / (half[0] * half[1])).sqrt();
                let grid = half.map(|x| (x * c).round());
                let mut pond = Pass::new("pond", (grid[0] * grid[1]) as i32, 1);
                pond.set::<40>("u_drop", self.pond.drops.as_flattened().try_into().unwrap());
                pond.set("u_band", self.pond.bands);
                pond.set("u_hue", [self.hue]);
                pond.set("u_calm", [if calm { 0.2 } else { 1. }]);
                pond.set("u_grid", grid);
                vec![pond]
            }
            _ => {
                let mut cover = Pass::new("cover", 400, 0);
                cover.set("u_level", self.level.map(f64::from));
                cover.set("u_gather", [self.gather]);
                cover.set("u_calm", [if calm { 0.3 } else { 1. }]);
                cover.set("u_time", [self.time]);
                vec![cover]
            }
        }
    }
}

/// One decision per track, independent of time skipped by seeking.
#[derive(Default)]
pub struct Listening {
    audible: usize,
    kicks: usize,
}
impl Listening {
    pub fn hear(&mut self, s: &Signals) -> Option<bool> {
        if self.audible >= 1000 || s.silent_for > 0. {
            return None;
        }
        self.audible += 1;
        self.kicks += usize::from(s.kick > 0.);
        (self.audible == 1000).then_some(self.kicks < 10)
    }
}
