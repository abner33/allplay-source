// 공통 신호. 20ms 줄 하나씩 push하면 장면이 읽을 값이 갱신된다. Rust로 옮길 때의 기준 구현.
// 줄 = [pts, 대역 RMS×7, 대역 피크×7] (dBFS, 모노). 뒤에 L, R, S가 더 있으면 balance와 width도 계산하고, 없으면 둘은 0
export const N = 7, SILENCE = -60;
export const ema = (y, x, dt, tau) => y + (x - y) * (1 - Math.exp(-dt / tau));
export const clamp = (x, a = 0, b = 1) => Math.min(b, Math.max(a, x));
const amp = d => 10 ** (d / 20);

export class Signals {
  constructor() { this.reset(); }

  // 탐색, 곡 전환, 세대 변경 때 부른다
  reset() {
    this.t = 0; this.prev = null;
    this.level = new Float32Array(N);  // 0~1, 대역별 현재 크기
    this.hit = new Float32Array(N);    // 0~1, 타격 뒤 줄어드는 값
    this.onsets = [];                  // 이번 줄에서 난 타격 [{band, strength}]
    this.kick = 0;                     // 이번 줄에 킥이면 세기, 아니면 0
    this.loud = 0; this.slow = 0; this.energy = 0; this.bright = 0.4; this.low = 0;
    this.width = 0; this.balance = 0; this.quiet = 1; this.beat = 0; this.section = 0;
    this.peak = -70; this.ref = -42; this.refB = new Float32Array(N).fill(-68);
    this.rise = new Float32Array(N).fill(2); this.last = new Float32Array(N).fill(-9);
    this.hist = []; this.kicks = []; this.lastKick = -9; this.kickAvg = 0; this.silentFor = 9; this.lastSection = 0;
    this.short = new Float32Array(N); this.long = new Float32Array(N);
  }

  push(row) {
    const t = row[0], dt = this.prev === null ? 0.02 : clamp(t - this.prev, 0.001, 0.1);
    if (this.prev !== null && (t < this.prev || t > this.prev + 0.5)) this.reset();
    this.prev = this.t = t;
    const rms = row.slice(1, 8), peak = row.slice(8, 15);
    const stereo = row.length > 15, [L, R, S] = stereo ? row.slice(15, 18).map(amp) : [0, 0, 0];
    const total = 10 * Math.log10((stereo ? (L * L + R * R) / 2 : rms.reduce((a, d) => a + 10 ** (d / 10), 0)) + 1e-10);
    const silent = total < SILENCE;
    this.silentFor = silent ? this.silentFor + dt : 0;
    this.quiet = this.silentFor > 0.4 ? ema(this.quiet, 1, dt, 0.6) : ema(this.quiet, 0, dt, 0.08);

    // 기준 크기: 빠르게 올라가고 초당 0.7dB씩 내려간다. -42dBFS보다 작은 소리는 키우지 않는다
    this.peak = Math.max(-70, total > this.peak ? ema(this.peak, total, dt, 0.3) : this.peak - 0.7 * dt);
    this.ref = Math.max(-42, this.peak);
    const scale = clamp(1 + (this.peak - this.ref) / 24);
    this.onsets.length = 0; this.kick = 0;
    this.hist.push(rms.map((d, b) => Math.max(d, peak[b] - 9)));
    if (this.hist.length > 4) this.hist.shift();
    const now = this.hist[this.hist.length - 1];
    for (let b = 0; b < N; b++) {
      const d = now[b];
      const top = d > this.refB[b] ? ema(this.refB[b], d, dt, 0.3) : this.refB[b] - 0.7 * dt;
      this.refB[b] = Math.max(top, this.ref - 26);           // 거의 비어 있는 대역의 잡음을 키우지 않는다
      const target = silent ? 0 : scale * clamp(1 + (rms[b] - this.refB[b]) / 24);
      this.level[b] = ema(this.level[b], target, dt, target > this.level[b] ? 0.02 : 0.18);
      this.hit[b] *= Math.exp(-dt / 0.12);

      let floor = d;
      for (const h of this.hist) floor = Math.min(floor, h[b]);
      const rise = Math.min(d - floor, 24), gap = b < 2 ? 0.18 : 0.12;
      const on = !silent && rise > 5 + 1.2 * this.rise[b] && d > this.refB[b] - 18 && d > -70 && t - this.last[b] > gap;
      this.rise[b] = ema(this.rise[b], rise, dt, 1.5);
      if (on) {
        const strength = clamp(rise / 18) * clamp(1 + (d - this.refB[b]) / 24, 0.2, 1);
        this.last[b] = t; this.hit[b] = Math.max(this.hit[b], strength);
        this.onsets.push({ band: b, strength });
        // 킥 꼬리에서 저음끼리 간섭해 다시 커지는 것을 거르려고 최근 센 킥의 절반을 넘어야 센다
        if (b < 2 && t - this.lastKick > 0.18 && strength > this.kickAvg * 0.5) {
          this.kickAvg = Math.max(strength, this.kickAvg * 0.9);
          if (this.lastKick > 0) this.kicks.push(t - this.lastKick);
          if (this.kicks.length > 8) this.kicks.shift();
          this.lastKick = t; this.kick = strength;
          const m = [...this.kicks].sort((x, y) => x - y)[this.kicks.length >> 1] || 0;
          this.beat = m >= 0.25 && m <= 1.5 ? m : 0;         // 0 = 박자를 모름
        }
      }
    }
    const rel = silent ? 0 : clamp(1 + (total - this.ref) / 30);
    this.loud = ema(this.loud, rel, dt, rel > this.loud ? 0.05 : 0.25);
    this.slow = ema(this.slow, rel, dt, 3);
    this.low = ema(this.low, (this.level[0] + this.level[1]) / 2, dt, 2);
    if (this.onsets.length) this.energy += (1 - this.energy) * 0.02 * this.onsets.length;
    this.energy *= Math.exp(-dt / 6);
    if (!silent) {
      let a = 0, c = 0;
      for (let b = 0; b < N; b++) { const e = amp(rms[b] + 4 * b); a += e; c += e * b; }
      this.bright = ema(this.bright, c / a / (N - 1), dt, 0.8);
      this.width = ema(this.width, clamp(2 * S / (L + R + S + 1e-9)), dt, 1);
      this.balance = ema(this.balance, (R - L) / (R + L + 1e-9), dt, 0.15);
    } else this.balance = ema(this.balance, 0, dt, 0.5);
    let diff = 0;
    for (let b = 0; b < N; b++) {
      this.short[b] = ema(this.short[b], this.level[b], dt, 3);
      this.long[b] = ema(this.long[b], this.level[b], dt, 14);
      diff += Math.abs(this.short[b] - this.long[b]) / N;
    }
    // 음색 구성이 바뀌면 새 구간. 변화가 없는 곡도 40초를 넘기면 다음 킥에서 넘어간다
    const since = t - this.lastSection;
    if (!silent && ((diff > 0.1 && since > 12) || (since > 40 && this.kick))) {
      this.section++; this.lastSection = t; this.long.set(this.short);
    }
  }
}
