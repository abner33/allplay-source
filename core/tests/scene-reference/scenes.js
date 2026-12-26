// 장면 상태(CPU)와 그리기. 상태 갱신은 GL을 부르지 않으므로 Rust로 그대로 옮길 수 있다.
import { N, clamp, ema } from "./signals.js";

// 구간마다 쓰는 색 이동. 우주와 물결이 탁한 초록으로 가지 않는 값만 둔다
const TINT = [0, 0.10, -0.12, 0.18, -0.06], tint = n => TINT[n % 5];
const TAU = Math.PI * 2, smooth = x => { x = clamp(x); return x * x * (3 - 2 * x); };
export function rng(seed) {
  let a = seed >>> 0;
  return () => { a = (a + 0x6d2b79f5) >>> 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}

// ---- GL 도우미
export class Gfx {
  constructor(gl, sources) {
    this.gl = gl; this.src = sources; this.progs = {}; this.bufs = {}; this.vaos = {};
    this.empty = gl.createVertexArray();
    this.noise = this.texture(512, 512, null, gl.RGBA8, gl.RGBA, gl.REPEAT);
    const fb = gl.createFramebuffer(); gl.bindFramebuffer(gl.FRAMEBUFFER, fb);
    gl.framebufferTexture2D(gl.FRAMEBUFFER, gl.COLOR_ATTACHMENT0, gl.TEXTURE_2D, this.noise, 0);
    gl.viewport(0, 0, 512, 512); this.quad("bake_noise", {}, 1, 0);
    gl.bindTexture(gl.TEXTURE_2D, this.noise); gl.generateMipmap(gl.TEXTURE_2D);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR);
    gl.bindFramebuffer(gl.FRAMEBUFFER, null); gl.deleteFramebuffer(fb);
  }
  texture(w, h, data, inner, fmt, wrap) {
    const gl = this.gl, t = gl.createTexture(); gl.bindTexture(gl.TEXTURE_2D, t);
    gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    gl.texImage2D(gl.TEXTURE_2D, 0, inner, w, h, 0, fmt, gl.UNSIGNED_BYTE, data);
    for (const [k, v] of [[gl.TEXTURE_WRAP_S, wrap], [gl.TEXTURE_WRAP_T, wrap], [gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR]]) gl.texParameteri(gl.TEXTURE_2D, k, v);
    return t;
  }
  resize(w, h) { this.w = w; this.h = h; const m = Math.min(w, h); this.half = [w / m, h / m]; this.px = 2 / m; this.gl.viewport(0, 0, w, h); }
  prog(name) {
    if (this.progs[name]) return this.progs[name];
    const gl = this.gl, p = gl.createProgram();
    for (const [type, def] of [[gl.VERTEX_SHADER, "VERT"], [gl.FRAGMENT_SHADER, "FRAG"]]) {
      const s = gl.createShader(type);
      gl.shaderSource(s, `#version 300 es\n#define ${def}\n${this.src.common}\n${this.src[name]}`);
      gl.compileShader(s);
      if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw Error(`${name} ${def}: ${gl.getShaderInfoLog(s)}`);
      gl.attachShader(p, s);
    }
    gl.linkProgram(p);
    if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw Error(`${name}: ${gl.getProgramInfoLog(p)}`);
    const u = {};
    for (let i = 0; i < gl.getProgramParameter(p, gl.ACTIVE_UNIFORMS); i++) {
      const a = gl.getActiveUniform(p, i); u[a.name.replace("[0]", "")] = [gl.getUniformLocation(p, a.name), a.type];
    }
    return this.progs[name] = { p, u };
  }
  // 띠 하나를 count번. blend: 0 덮기, 1 미리 곱한 알파, 2 더하기. data가 있으면 인스턴스 속성(vec4 묶음)
  quad(name, uniforms, count, blend, verts = 4, data = null, sizes = [4, 4]) {
    const gl = this.gl, { p, u } = this.prog(name);
    gl.useProgram(p);
    if (blend) { gl.enable(gl.BLEND); gl.blendFunc(gl.ONE, blend === 2 ? gl.ONE : gl.ONE_MINUS_SRC_ALPHA); } else gl.disable(gl.BLEND);
    let unit = 0;
    const set = (k, v) => {
      if (!u[k]) return;
      const [l, t] = u[k];
      if (t === gl.SAMPLER_2D) { gl.activeTexture(gl.TEXTURE0 + unit); gl.bindTexture(gl.TEXTURE_2D, v); gl.uniform1i(l, unit++); }
      else if (t === gl.INT_VEC2) gl.uniform2iv(l, v);
      else gl[{ [gl.FLOAT]: "uniform1fv", [gl.FLOAT_VEC2]: "uniform2fv", [gl.FLOAT_VEC4]: "uniform4fv" }[t]](l, typeof v === "number" ? [v] : v);
    };
    set("u_half", this.half || [1, 1]); set("u_px", this.px || 0);
    for (const k in uniforms) set(k, uniforms[k]);
    if (data) {
      if (!this.vaos[name]) {
        this.vaos[name] = gl.createVertexArray(); this.bufs[name] = gl.createBuffer();
        gl.bindVertexArray(this.vaos[name]); gl.bindBuffer(gl.ARRAY_BUFFER, this.bufs[name]);
        const stride = sizes.reduce((a, b) => a + b) * 4; let off = 0;
        sizes.forEach((n, i) => { gl.enableVertexAttribArray(i); gl.vertexAttribPointer(i, n, gl.FLOAT, false, stride, off); gl.vertexAttribDivisor(i, 1); off += n * 4; });
      }
      gl.bindVertexArray(this.vaos[name]); gl.bindBuffer(gl.ARRAY_BUFFER, this.bufs[name]);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array(data), gl.STREAM_DRAW);
    } else gl.bindVertexArray(this.empty);
    gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, verts, count);
  }
}

// 모든 장면: update(s, dt, ctx) / draw(g). s = Signals, ctx = {progress 0~1, half, calm}
// s.onsets와 s.kick은 20ms 줄마다 바뀌므로 update도 줄마다 부른다.

// level에 비례하는 흐름 0~1. 가장 큰 대역으로 재므로 독주도 흐르고, 음악이 이어지면 1에 머문다. 소리가 없으면 0
const flowOf = (y, s, dt) => ema(y, Math.max(...s.level), dt, 0.5), sat = x => Math.min(1, x / 0.5);

// ---- 1. 우주: 느린 음량을 적분한 이동. 비트에는 반응하지 않는다
export class Space {
  constructor() { this.travel = 0; this.speed = 0; this.drift = [0, 0]; this.van = [0, 0]; this.hue = 0; this.spin = 0; this.high = [0, 0, 0]; this.gal = 0; this.glow = 0; }
  update(s, dt, { progress, calm }) {
    const v = (0.012 + 0.16 * s.slow ** 2 * (0.5 + s.energy)) * (1 - 0.9 * s.quiet) * (calm ? 0.25 : 1);
    this.speed = ema(this.speed, v, dt, 1.5);
    this.travel = (this.travel + this.speed * dt) % 1;
    this.glow = ema(this.glow, s.low * (1 - s.quiet), dt, 1.5);
    const a = s.section * 2.4 + this.spin * 0.1, k = calm ? 0 : 0.30;
    this.van = [ema(this.van[0], Math.cos(a) * k + s.balance * 0.4, dt, 4), ema(this.van[1], Math.sin(a) * k, dt, 4)];
    this.drift = [(this.drift[0] + (0.02 + this.speed * 0.25) * dt * 0.5) % 20, (this.drift[1] + this.speed * 0.12 * dt) % 20];
    this.hue = ema(this.hue, tint(s.section), dt, 4);
    this.spin += (0.03 + this.speed * 0.8) * dt;
    this.gal = ema(this.gal, progress, dt, 3);
    for (let i = 0; i < 3; i++) this.high[i] = ema(this.high[i], calm ? 0 : s.hit[4 + i], dt, 0.04);
    this.streak = calm ? 0 : this.speed * 0.045; this.bright = s.bright;
  }
  draw(g) {
    g.quad("space_sky", { u_noise: g.noise, u_drift: this.drift, u_glow: this.glow, u_hue: this.hue, u_galaxy: this.gal, u_van: this.van, u_spin: this.spin }, 1, 0);
    g.quad("space_stars", { u_travel: this.travel, u_streak: this.streak, u_warm: this.bright, u_van: this.van, u_high: this.high }, 1400, 2);
  }
}

// ---- 2. 세포분열: 킥이 세포 하나의 분열을 시작시킨다. 무음이면 둘씩 합쳐진다
export class Cells {
  constructor(seed = 11) { this.rand = rng(seed); this.cells = [this.cell(0, 0, 0.42, 0)]; this.wob = 0; this.hue = 0; this.drift = [0, 0]; this.flash = 0; this.mergeWait = 0; this.wait = 0; }
  cell(x, y, r, gen) { return { x, y, vx: 0, vy: 0, r, a: this.rand() * TAU, gen, tint: this.rand() * 0.10 - 0.05, d: 0, rate: 0, age: 0, dying: 0, ph: this.rand() * TAU }; }
  update(s, dt, { progress, half, calm }) {
    const area = half[0] * half[1], live = this.cells.filter(c => !c.dying);
    // 곡이 진행되고 타격이 잦을수록 많아진다. 창이 넓을수록 상한도 크다
    const cap = Math.round(clamp((5 + 9 * progress + 5 * s.energy) * Math.sqrt(area), 5, 28));
    const goal = 0.70 * Math.sqrt(area / Math.max(live.length + live.filter(c => c.rate > 0).length, 2.2));
    this.wait -= dt;
    if (s.kick > 0.25 && this.wait <= 0) {
      // 큰 세포부터. 크기가 거의 같으면 무작위로 고른다(아주 작은 치우침이 늘 한쪽을 고르면 무리가 그쪽으로 몰린다)
      const side = Math.abs(s.balance) > 0.05 ? s.balance : 0, key = new Map(live.map(c => [c, c.r * (1 + 0.2 * this.rand()) + c.x * side]));
      const free = live.filter(c => !c.rate).sort((p, q) => key.get(q) - key.get(p));
      if (free[0]) {
        free[0].rate = 1 / (calm ? 2.5 : clamp((s.beat || 0.7) * 1.6, 0.6, 1.2));
        free[0].a = this.rand() * TAU;
        this.wait = calm ? 2 : 0;
      }
      if (live.length >= cap) { const old = live.filter(c => !c.rate).sort((p, q) => q.age - p.age)[0]; if (old) old.dying = 1e-3; }
    }
    // 무음: 가까운 둘을 분열의 역순으로 합친다
    this.mergeWait -= dt;
    if (s.quiet > 0.8 && live.length > 1 && this.mergeWait <= 0) {
      let best = null, bd = 9;
      for (const p of live) for (const q of live) if (p !== q && !p.rate && !q.rate) { const d = Math.hypot(p.x - q.x, p.y - q.y) - p.r - q.r; if (d < bd) { bd = d; best = [p, q]; } }
      if (best) {
        const [p, q] = best, m = this.cell((p.x + q.x) / 2, (p.y + q.y) / 2, Math.hypot(p.r, q.r), Math.min(p.gen, q.gen));
        m.a = Math.atan2(q.y - p.y, q.x - p.x); m.d = 1; m.rate = -1 / 1.4; m.tint = p.tint;
        m.gap = Math.max(0, Math.hypot(p.x - q.x, p.y - q.y) - 1.414 * m.r);
        this.cells = this.cells.filter(c => c !== p && c !== q); this.cells.push(m);
        this.mergeWait = 0.5;
      }
    }
    const next = [];
    for (const c of this.cells) {
      c.age += dt; c.ph += dt * 1.3;
      if (c.dying) { c.dying += dt / 0.9; if (c.dying >= 1) continue; }
      if (c.rate) {
        c.d += c.rate * dt;
        if (c.d >= 1) {
          for (const k of [-1, 1]) {
            const n = this.cell(c.x + Math.cos(c.a) * 0.7071 * c.r * k, c.y + Math.sin(c.a) * 0.7071 * c.r * k, c.r * 0.7071, c.gen + 1);
            n.vx = c.vx + Math.cos(c.a) * k * 0.12; n.vy = c.vy + Math.sin(c.a) * k * 0.12; n.tint = clamp(c.tint + (this.rand() - 0.5) * 0.06, -0.12, 0.12); n.a = c.a + (k < 0 ? Math.PI : 0); n.dying = c.dying;
            next.push(n);
          }
          continue;
        }
        if (c.d <= 0) { c.d = 0; c.rate = 0; }
      } else c.r = ema(c.r, Math.min(goal, 0.46), dt, 1.6);
      next.push(c);
    }
    this.cells = next;
    // 밀어내기와 약한 중심 끌림. 28개면 쌍 378개라 CPU 부담이 작다
    for (let i = 0; i < next.length; i++) for (let j = i + 1; j < next.length; j++) {
      const p = next[i], q = next[j], dx = q.x - p.x, dy = q.y - p.y, d = Math.hypot(dx, dy) + 1e-5;
      const rest = (p.r * (1 + 0.42 * smooth(p.d)) + q.r * (1 + 0.42 * smooth(q.d))) * 0.97, over = rest - d;
      if (over > 0) { const f = over * 5 * dt / d; p.vx -= dx * f; p.vy -= dy * f; q.vx += dx * f; q.vy += dy * f; }
    }
    // 무리의 무게중심을 창 가운데로. 모두에게 같은 힘이라 모양은 눌리지 않는다
    let gx = 0, gy = 0, gm = 1e-9; for (const c of next) { gx += c.x * c.r * c.r; gy += c.y * c.r * c.r; gm += c.r * c.r; }
    for (const c of next) {
      c.vx -= gx / gm * 0.5 * dt; c.vy -= gy / gm * 0.5 * dt;
      c.vx -= c.x / half[0] ** 2 * 0.16 * dt; c.vy -= c.y / half[1] ** 2 * 0.16 * dt;
      const mx = half[0] - c.r * 1.05, my = half[1] - c.r * 1.05;
      if (Math.abs(c.x) > mx) c.vx -= (c.x - Math.sign(c.x) * mx) * 9 * dt;
      if (Math.abs(c.y) > my) c.vy -= (c.y - Math.sign(c.y) * my) * 9 * dt;
      const k = Math.exp(-dt * 2.2); c.vx *= k; c.vy *= k; c.x += c.vx * dt * 3; c.y += c.vy * dt * 3;
    }
    this.wob = ema(this.wob, calm ? 0 : (s.level[2] + s.level[3]) / 2, dt, 0.12);
    this.flash = ema(this.flash, calm ? 0 : Math.max(s.hit[5], s.hit[6]), dt, 0.05);
    this.hue = ema(this.hue, tint(s.section) * 1.6, dt, 3);
    this.drift[0] = (this.drift[0] + dt * 0.006) % 20;
  }
  draw(g) {
    g.quad("cells_field", { u_noise: g.noise, u_drift: this.drift, u_hue: this.hue }, 1, 0);
    const d = [];
    for (const c of this.cells) d.push(c.x, c.y, c.r, c.a, smooth(c.d), this.hue + 0.42 + c.tint + 0.035 * (c.gen % 5), 1 - smooth(c.dying), c.ph);
    g.quad("cells_cell", { u_wobble: this.wob, u_flash: this.flash }, this.cells.length, 1, 4, d);
  }
}

// ---- 3. 기하학 도면: 대역마다 맡은 획이 있고 타격이 그 획을 긋는다. 다 그리면 안쪽 원으로 들어간다
export class Draft {
  constructor() { this.sides = 5; this.figs = [this.figure(5, 1, -Math.PI / 2)]; this.zoom = 0; this.move = 0; this.hold = 0; this.credit = new Float32Array(N); this.act = new Float32Array(N); this.flow = 0; this.done = []; this.slow = 0; this.hue = 0; this.alpha = 1; }
  // 바깥 원 반지름을 1로 둔 도형. 획 = [대역, 종류(0 선분, 1 호), 좌표 4, 벌림각, 굵기, 색]
  figure(k, scale, rot) {
    const st = [], V = i => [Math.cos(rot + i * TAU / k), Math.sin(rot + i * TAU / k)], line = (b, p, q, w, c) => st.push([b, 0, p[0], p[1], q[0], q[1], 0, w, c]);
    const arc = (b, x, y, r, a, sweep, w, c) => st.push([b, 1, x, y, r, a, sweep, w, c]);
    const skip = k < 4 ? 1 : k < 8 ? 2 : 3, inner = k === 4 ? Math.SQRT1_2 : Math.cos(Math.PI * skip / k), side = 2 * Math.sin(Math.PI / k);
    arc(0, 0, 0, 1, rot, TAU, 2.6, 1);
    line(1, [-3, 0], [3, 0], 1, 0); line(1, [0, -3], [0, 3], 1, 0);
    for (let i = 0; i < k; i++) {
      const p = V(i), q = V(i + 1), a = Math.atan2(q[1] - p[1], q[0] - p[0]);
      arc(2, p[0], p[1], side, a - 0.32, 0.64, 1.1, 0);                          // 컴퍼스로 다음 꼭짓점을 찾는 호
      line(3, p, q, 2.4, 1);                                                     // 변
      if (k > 4 || (k === 4 && i < 2)) line(4, p, V(i + (k === 4 ? 2 : skip)), 1.7, 2); // 대각선
      if (k === 3) line(4, p, [-p[0] / 2, -p[1] / 2], 1.7, 2);
      line(5, [p[0] * 1.03, p[1] * 1.03], [p[0] * 1.42, p[1] * 1.42], 1.1, 0);     // 치수 보조선
      const h = TAU / k * 0.94; arc(5, 0, 0, 1.26, rot + i * TAU / k + 0.03 * TAU / k, h, 1.1, 2);
      for (let j = 0; j < 4; j++) { const t = rot + (i + j / 4) * TAU / k, l = j ? 1.06 : 1.12; line(6, [Math.cos(t), Math.sin(t)], [Math.cos(t) * l, Math.sin(t) * l], 1.3, 0); }
    }
    arc(0, 0, 0, inner, rot + Math.PI / k, TAU, 2.6, 1);
    return { k, scale, rot, inner, st, prog: new Float32Array(st.length), lit: new Float32Array(st.length), per: Array.from({ length: N }, (_, b) => st.filter(x => x[0] === b).length) };
  }
  update(s, dt, { calm }) {
    const f = this.figs[this.figs.length - 1];
    this.flow = flowOf(this.flow, s, dt); const flow = sat(this.flow);
    for (let b = 0; b < N; b++) this.act[b] *= Math.exp(-dt / 2);                   // 최근에 타격이 있었나, 대역별
    for (const o of s.onsets) this.act[o.band] = 1;
    const act = Math.max(...this.act);
    for (const o of s.onsets) this.credit[o.band] += Math.max(1, f.per[o.band] / 7) * (0.6 + 0.6 * o.strength);
    for (let b = 0; b < N; b++) this.credit[b] = Math.min(this.credit[b] + dt * f.per[b] / 11 * flow * (1 - 0.8 * this.act[b]), 6); // 타격이 없는 대역의 획은 11초에 걸쳐 그어진다
    let left = 0;
    const busy = new Float32Array(N);
    f.st.forEach((st, i) => {
      if (f.prog[i] >= 1) { f.lit[i] = Math.max(0, f.lit[i] - dt / 0.5); return; }
      left++;
      const b = st[0];
      if (busy[b] < 3 && this.credit[b] > busy[b]) {
        busy[b]++;
        const len = st[1] ? st[6] : Math.hypot(st[4] - st[2], st[5] - st[3]);
        f.prog[i] = Math.min(1, f.prog[i] + dt / clamp(0.16 + 0.13 * len, 0.2, 0.9)); f.lit[i] = 1;
        if (f.prog[i] >= 1) this.credit[b] -= 1;                             // 모자라면 빚으로 남아 다음 획이 늦어진다
      }
    });
    this.hold = left < f.st.length * 0.08 ? this.hold + dt : 0;
    if (!this.move && this.hold > 0.35) {                                         // 다음 도형: 밝은 음색일수록 변이 많다
      let k = Math.round(clamp(3 + s.bright * 9 + (s.section % 3) - 1, 3, 9));
      if (k === f.k) k = k >= 9 ? 8 : k + 1;
      this.done.push(s.t);
      this.figs.push(this.figure(k, f.scale * f.inner, f.rot + Math.PI / f.k)); this.move = 1e-6; this.from = this.figs.map(x => x.scale); this.credit.fill(0); this.hold = 0;
    }
    if (this.move) {                                                              // 안쪽 원이 새 도면의 바깥 원이 되도록 들어간다
      this.move = Math.min(1, this.move + dt / 1.6 * flow * (0.4 + 0.6 * act));
      const z = Math.pow(1 / this.from[this.from.length - 1], smooth(this.move));
      this.figs.forEach((x, i) => { x.scale = this.from[i] * z; });
      this.zoomNow = Math.log2(z);
      if (this.move >= 1) { this.zoom = (this.zoom + this.zoomNow) % 64; this.zoomNow = 0; this.move = 0; this.figs = this.figs.filter(x => x.scale < 7); }
    }
    const turn = calm ? 0 : 0.10 * flow * (0.25 + 0.75 * act);                      // 전체가 느리게 돈다. 타격이 없으면 4분의 1
    this.spin = ((this.spin || 0) + turn * dt) % TAU;
    this.slow = s.slow; this.hue = ema(this.hue, tint(s.section), dt, 3); this.alpha = ema(this.alpha, 1 - 0.55 * s.quiet, dt, 1); this.calm = calm;
  }
  draw(g) {
    g.quad("draft_paper", { u_zoom: this.calm ? 0 : this.zoom + (this.zoomNow || 0), u_hue: this.hue, u_slow: this.slow }, 1, 0);
    const d = [], S = 0.70, c0 = Math.cos(this.spin || 0), s0 = Math.sin(this.spin || 0), wpx = Math.min(g.w, g.h) / 720;
    this.figs.forEach((f, fi) => {
      let k = f.scale * S, a = this.alpha * clamp(1.5 - 0.42 * Math.max(0, f.scale - 1), 0, 1);
      if (this.calm && this.move) { const cur = fi === this.figs.length - 1; k = (cur ? 1 : f.scale > 1.01 && fi < this.figs.length - 2 ? 9 : 1) * S; a *= cur ? this.move : 1 - this.move; } // 움직임 줄이기: 확대 대신 겹쳐 바꾸기
      else if (this.calm && fi < this.figs.length - 1) return;
      f.st.forEach((st, i) => {
        if (!f.prog[i] || a <= 0) return;
        const R = (x, y) => [(x * c0 - y * s0) * k, (x * s0 + y * c0) * k], p = R(st[2], st[3]);
        if (st[1]) d.push(p[0], p[1], st[4] * k, st[5] + (this.spin || 0)); else d.push(...p, ...R(st[4], st[5]));
        const fine = st[8] === 0 ? 0.55 : st[8] === 1 ? 0.95 : 0.85;
        d.push(st[6], this.calm ? 1 : f.prog[i], Math.max(1, st[7] * wpx), a * fine * (this.calm ? f.prog[i] : 1), st[8], this.calm ? 0 : f.lit[i]);
      });
    });
    this.strokes = d.length / 10;
    if (d.length) g.quad("draft_line", { u_hue: this.hue }, d.length / 10, 1, 98, d, [4, 4, 2]);
  }
}

// ---- 4. 능선: 지나간 11초가 산줄기로 남는다
export class Ridge {
  constructor() { this.hist = new Uint8Array(N * 44); this.head = 0; this.step = 0; this.flow = 0; this.max = new Float32Array(N); this.hue = 0; }
  update(s, dt, { calm }) {
    for (let b = 0; b < N; b++) this.max[b] = Math.max(this.max[b], s.level[b] * (calm ? 0.5 : 1));
    this.flow = flowOf(this.flow, s, dt);
    this.step += dt / 0.25 * sat(this.flow) * (calm ? 0.25 : 1);
    if (this.step >= 1) { this.step -= 1; this.head = (this.head + 1) % 44; for (let b = 0; b < N; b++) this.hist[this.head * N + b] = this.max[b] * 255; this.max.fill(0); }
    this.hue = ema(this.hue, tint(s.section), dt, 3);
  }
  draw(g) {
    const gl = g.gl; gl.clearColor(0.01, 0.012, 0.03, 1); gl.clear(gl.COLOR_BUFFER_BIT);
    this.tex ??= g.texture(N, 44, this.hist, gl.R8, gl.RED, gl.CLAMP_TO_EDGE);
    gl.bindTexture(gl.TEXTURE_2D, this.tex); gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.NEAREST); gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
    gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, N, 44, gl.RED, gl.UNSIGNED_BYTE, this.hist);
    g.quad("ridge", { u_hist: this.tex, u_head: this.head, u_step: this.step, u_hue: this.hue }, 44, 0, 194);
  }
}

// ---- 5. 물결: 타격 하나가 물방울 하나. 대역이 물결의 간격을, 좌우 차이가 자리를 정한다
// 소리가 들리는데 타격이 2초 넘게 없으면 지금 가장 큰 대역의 약한 물방울을 1.2초마다 떨어뜨려 빈 화면을 막는다
const WEAK = 0.45;
export class Pond {
  constructor(seed = 5) { this.rand = rng(seed); this.drops = Array.from({ length: 10 }, () => ({ x: 0, y: 0, t: 9, k: 0, b: 0 })); this.hue = 0; this.lastB = new Float32Array(N).fill(9); this.last = 9; this.idle = 0; this.weak = 0; }
  update(s, dt, { half, calm, progress }) {
    for (const d of this.drops) { d.t += dt; if (d.t > 4) d.k = 0; }
    this.last += dt; for (let b = 0; b < N; b++) this.lastB[b] += dt;
    this.idle = s.onsets.length || s.silentFor > 0 ? 0 : this.idle + dt;               // 무음에서는 세지 않고, 일시정지에서는 update가 불리지 않는다
    const drop = (band, k) => {
      const d = this.drops.reduce((p, q) => (q.k * Math.exp(-q.t) < p.k * Math.exp(-p.t) ? q : p)), a = this.rand() * TAU, r = (0.55 + 0.35 * progress) * Math.sqrt(this.rand());
      d.x = clamp(Math.cos(a) * r * (0.85 + 0.5 * s.width) + s.balance * 1.5, -0.9, 0.9) * half[0]; d.y = Math.sin(a) * r * half[1]; d.t = 0; d.k = k; d.b = band;
    };
    if (this.idle > 2) { this.idle -= calm ? 3 : 1.2; this.weak++; drop(s.level.indexOf(Math.max(...s.level)), WEAK); }
    for (const o of s.onsets) {
      if (this.last < (calm ? 1.2 : 0.24) || this.lastB[o.band] < (calm ? 3 : 0.7)) continue;   // 자리 10개가 2.4초씩 살아 파문이 화면 끝까지 퍼진다
      this.last = this.lastB[o.band] = 0;
      drop(o.band, 0.45 + 0.55 * o.strength);
    }
    this.hue = ema(this.hue, tint(s.section), dt, 3); this.calm = calm;
  }
  draw(g) {
    const gl = g.gl; gl.clearColor(0.008, 0.016, 0.035, 1); gl.clear(gl.COLOR_BUFFER_BIT);
    const c = Math.sqrt(4600 / (g.half[0] * g.half[1])), grid = [Math.round(g.half[0] * c), Math.round(g.half[1] * c)];
    g.quad("pond", { u_drop: this.drops.flatMap(d => [d.x, d.y, d.t, d.k]), u_band: this.drops.map(d => d.b), u_hue: this.hue, u_calm: this.calm ? 0.2 : 1, u_grid: grid }, grid[0] * grid[1], 1);
  }
}

// ---- 6. 앨범 커버: 밝기별 조각을 대역이 들어 올린다. 흩어진 조각이 곡과 함께 모인다
export class Cover {
  constructor() { this.level = new Float32Array(N); this.gather = 0; this.time = 0; }
  update(s, dt, { progress, calm }) {
    for (let b = 0; b < N; b++) this.level[b] = ema(this.level[b], s.level[b], dt, calm ? 0.8 : 0.05);
    this.gather = ema(this.gather, calm ? 1 : clamp(0.35 + progress * 1.3) * (1 - 0.35 * s.quiet), dt, 1.2); this.time += dt; this.calm = calm;
  }
  draw(g) {
    const gl = g.gl; gl.clearColor(0.03, 0.03, 0.04, 1); gl.clear(gl.COLOR_BUFFER_BIT);
    this.tex ??= this.fallback(g);
    g.quad("cover", { u_cover: this.tex, u_level: this.level, u_gather: this.gather, u_calm: this.calm ? 0.3 : 1, u_time: this.time }, 400, 0);
  }
  // 커버가 없는 곡: 단순한 무늬. 앱에서는 제목 해시로 색을 정한다
  fallback(g) {
    const d = new Uint8Array(512 * 512 * 4), gl = g.gl;
    for (let y = 0; y < 512; y++) for (let x = 0; x < 512; x++) {
      const i = (y * 512 + x) * 4, r = Math.hypot(x - 330, y - 200) / 512, w = Math.sin(r * 26) * 0.5 + 0.5, q = y / 512;
      d[i] = 255 * clamp(0.15 + 0.8 * w * (1 - r)); d[i + 1] = 255 * clamp(0.10 + 0.5 * w * q); d[i + 2] = 255 * clamp(0.35 + 0.5 * q - 0.25 * w); d[i + 3] = 255;
    }
    const t = g.texture(512, 512, d, gl.RGBA8, gl.RGBA, gl.CLAMP_TO_EDGE); gl.generateMipmap(gl.TEXTURE_2D);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR_MIPMAP_LINEAR); return t;
  }
}

// 대조군: 같은 장면을 난수만 바꾼 것. 움직임 비교에서 '같다'가 어느 정도인지 보여 준다
export const CONTROL = { cells2: class extends Cells { constructor() { super(12); } }, pond2: class extends Pond { constructor() { super(6); } } };
export const SCENES = { space: Space, cells: Cells, draft: Draft, ridge: Ridge, pond: Pond, cover: Cover };
