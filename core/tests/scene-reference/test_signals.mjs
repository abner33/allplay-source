// 정답을 아는 음원으로 공통 신호를 확인한다. node test_signals.mjs
import { readFileSync } from "node:fs";
import assert from "node:assert";
import { Signals, N } from "./signals.js";
import { SCENES } from "./scenes.js";
import { Auto, NEEDS_KICK } from "./auto.js";
// 인자 없이: 첫 구현과 같은 모노 7대역(15칸). `10`을 주면 L, R, S까지 18칸
const cols = process.argv[2] === "10" ? 18 : 15;
const rows = n => JSON.parse(readFileSync(new URL(`out/${n}.json`, import.meta.url))).map(r => r.slice(0, cols));
const run = (r, f) => { const s = new Signals(); for (const x of r) { s.push(x); f(s, x[0]); } return s; };

{ // 클릭: 0.5초마다 120개. 20ms 안에서 찾고 헛것이 없어야 한다
  const hits = []; run(rows("click_0p5s"), (s, t) => { if (s.onsets.length) hits.push(t); });
  const ok = Array.from({ length: 120 }, (_, i) => hits.some(h => Math.abs(h - i / 2) <= 0.021)).filter(Boolean).length;
  const extra = hits.filter(h => Math.abs(h - Math.round(h * 2) / 2) > 0.061).length;
  console.log(`클릭 ${ok}/120, 헛것 ${extra}, 타격 줄 ${hits.length}`); assert(ok >= 119 && extra === 0);
}
{ // 단음: 켜진 대역이 가장 크다
  const best = []; run(rows("tones_bands7"), (s, t) => { for (let k = 0; k < N; k++) if (Math.abs(t - (3 * k + 1.2)) < 0.011) best.push(s.level.indexOf(Math.max(...s.level))); });
  console.log("단음 대역", best.join()); assert.deepEqual([...new Set(best)], [0, 1, 2, 3, 4, 5, 6]);
}
{ // 무음/음악
  let q = [], k = 0, silentHits = 0;
  run(rows("silence_music_30s"), (s, t) => { if (s.kick) k++; if (t % 10 < 4.98 && s.onsets.length) silentHits++; if (Math.abs(t % 5 - 3) < 0.005) q.push(+s.quiet.toFixed(2)); });
  console.log("quiet", q.join(), "킥", k, "/ 30, 무음 속 타격", silentHits); assert(silentHits === 0 && k >= 28 && k <= 32);
}
{ // 4분 곡
  let k = 0; const sec = [], lv = Array(N).fill(0); let n = 0;
  const s = run(rows("music"), (s, t) => { if (s.kick) k++; if (sec.at(-1)?.[1] !== s.section) sec.push([t, s.section]); s.level.forEach((x, b) => lv[b] += x); n++; });
  console.log(`곡 킥 ${k}/480, 박 ${s.beat.toFixed(2)}초, 구간 ${s.section}번 @${sec.slice(1, 8).map(x => x[0])}, 평균 크기 ${lv.map(x => (x / n).toFixed(2))}, energy ${s.energy.toFixed(2)} bright ${s.bright.toFixed(2)} slow ${s.slow.toFixed(2)}`);
  assert(Math.abs(s.beat - 0.5) < 0.03);
}
{ // 아주 작은 소리(-30dB)와 잡음 바닥은 크게 반응하지 않는다. 탐색하면 처음 상태로
  const q = rows("silence_music_30s").map(r => r.map((x, i) => i ? Math.max(-100, x - 34) : x)); let m = 0;
  run(q, s => { m = Math.max(m, ...s.level); }); console.log("34dB 줄인 곡의 최대 level", m.toFixed(2)); assert(m < 0.85);
  const s = run(rows("music").slice(0, 900), () => {}); s.push([3, ...Array(cols - 1).fill(-100)]); assert(s.kicks.length === 0 && s.section === 0);
}
{ // 도면 하나는 타격이 약하거나 없는 음악에서도 20초 안에 완성된다. 능선은 음악이 이어지는 동안 원래 속도(초당 4줄)로 흐른다
  const db = v => Array.from({ length: 3000 }, (_, i) => [i / 50, ...v, ...v.map(x => x + 4)]), music = rows("music").slice(0, 6000);
  const cases = { "곡": [music, 1], "곡에서 타격 제거": [music, 0], "곡, 대역마다 약한 타격만 2초에 한 번": [music, 2],
    "34dB 줄인 곡, 타격 제거": [music.map(r => r.map((x, i) => i ? Math.max(-100, x - 34) : x)), 0],
    "변화 없는 지속음": [db([-30, -26, -28, -34, -42, -50, -60]), 1], "한 대역 독주": [db([-80, -80, -80, -25, -80, -80, -80]), 1] };
  for (const [name, [r, hits]] of Object.entries(cases)) {
    const s = new Signals(), d = new SCENES.draft(), g = new SCENES.ridge(); let rows4 = 0, n = 0;
    for (const x of r) { s.push(x); if (hits !== 1) s.onsets.length = 0; if (hits === 2) for (let b = 0; b < N; b++) if (Math.round(x[0] * 50) % 100 === b * 14) s.onsets.push({ band: b, strength: 0.1 }); const c = { progress: 0, half: [1, 2.14], calm: false }; d.update(s, 0.02, c); g.update(s, 0.02, c); if (x[0] > 3) { rows4 += Math.min(1, g.flow / 0.5); n++; } }
    const gap = [0, ...d.done].slice(1).map((t, i) => t - [0, ...d.done][i]), worst = Math.max(...gap);
    console.log(`${name}: 도형 ${gap.length}개, 간격 평균 ${(gap.reduce((a, b) => a + b, 0) / gap.length).toFixed(1)}초 최대 ${worst.toFixed(1)}초, 능선 속도 ${(rows4 / n * 100).toFixed(0)}%`);
    assert(worst < 20 && gap.length > 1 && (rows4 / n > 0.95 || name.startsWith("34dB")));
  }
}
{ // 물결: 소리가 들리는데 타격이 없으면 2초 뒤부터 약한 물방울. 타격이 있거나 무음이면 없다
  const pad = [-30, -26, -28, -34, -42, -50, -60], line = (i, on) => [i / 50, ...(on ? pad : pad.map(() => -100)), ...(on ? pad.map(x => x + 4) : pad.map(() => -100))];
  const play = (r, calm = false) => { const s = new Signals(), p = new SCENES.pond(), at = []; for (const x of r) { s.push(x); const n = p.weak; p.update(s, 0.02, { half: [1, 2.14], calm, progress: 0 }); if (p.weak > n) at.push(x[0]); } return at; };
  const steady = play(Array.from({ length: 600 }, (_, i) => line(i, true))), calm = play(Array.from({ length: 600 }, (_, i) => line(i, true)), true);
  const silent = play(Array.from({ length: 1000 }, (_, i) => line(i, i < 50)));          // 1초 들리고 무음
  const gaps = play(Array.from({ length: 1000 }, (_, i) => line(i, i % 90 < 80)));       // 1.6초마다 끊기는 소리
  const busy = play(rows("music").slice(0, 3000));
  console.log(`약한 물방울: 지속음 ${steady.slice(0, 3).map(t => t.toFixed(1))}초..., 줄이기 ${calm.length}개, 무음 ${silent.length}, 끊기는 소리 ${gaps.length}, 타격 있는 곡 ${busy.length}`);
  assert(steady[0] + 0.02 > 1.999 && steady[0] < 2.5 && steady.length >= 7 && calm.length <= steady.length / 2 && !silent.length && !gaps.length && !busy.length);
}
{ // 자동 전환: 들리는 소리 20초 뒤 한 번만 판단한다
  const all = Object.keys(SCENES), tick = (a, n, every, silent = 0) => { let swaps = 0; for (let i = 0; i < n; i++) if (a.hear({ silentFor: silent, kick: every && i % every === 0 ? 0.5 : 0 }, 0.02)) { swaps++; a.next(all, () => 0.99); } return swaps; };
  const a = new Auto("pond"); assert(a.allowed(all).includes("cells") && a.few === null);   // 처음에는 어느 장면이든
  assert(tick(a, 5000, 0, 1) === 0 && a.few === null);                                      // 무음은 세지 않는다
  assert(tick(a, 990, 0) === 0 && tick(a, 20, 0) === 1 && a.few && !NEEDS_KICK.includes(a.scene));
  assert(tick(a, 5000, 10) === 0 && !a.allowed(all).some(n => NEEDS_KICK.includes(n)));     // 그 곡에서는 끝까지
  a.start(); assert(a.few === null && a.allowed(all).includes("cells"));                    // 다음 곡에서는 다시 센다
  const b = new Auto("cells"); assert(tick(b, 1100, 60) === 0 && b.few === false);          // 분당 50회
  const c = new Auto("space"); c.choose("pond"); assert(tick(c, 1100, 0) === 0 && c.scene === "pond" && c.few);  // 직접 고른 장면
  const d = new Auto("space"); assert(tick(d, 1100, 0) === 0 && d.scene === "space");       // 다른 장면은 그대로
  console.log("자동 전환 규칙 통과");
}
