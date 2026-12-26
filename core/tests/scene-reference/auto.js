// 자동 전환의 규칙. 장면을 언제 바꿀지(곡마다, 구간마다)는 부르는 쪽이 정하고, 여기서는 무엇을 골라도 되는지만 정한다.
// 킥이 거의 없는 곡에서는 세포분열과 물결이 거의 멈추므로 고르지 않는다. 30은 실제 곡으로 다시 확인할 임시값
export const LISTEN = 20, FEW = 30, NEEDS_KICK = ["cells", "pond"];

export class Auto {
  // manual = 사용자가 직접 골랐다. 그러면 이 규칙은 아무것도 바꾸지 않는다
  constructor(scene, manual = false) { this.scene = scene; this.manual = manual; this.start(); }
  // 곡이 바뀔 때 부른다. 탐색과 일시정지에서는 부르지 않는다
  start() { this.heard = 0; this.kicks = 0; this.few = null; }
  choose(scene) { this.scene = scene; this.manual = true; }
  // 신호 한 줄마다 s.push 뒤에. 지금 장면을 바꿔야 하면 true (곡마다 많아야 한 번)
  hear(s, dt) {
    if (this.few !== null || s.silentFor > 0) return false;   // 무음은 세지 않는다
    this.heard += dt; if (s.kick) this.kicks++;
    if (this.heard < LISTEN) return false;
    this.few = this.kicks * 60 / this.heard < FEW;
    return this.few && !this.manual && NEEDS_KICK.includes(this.scene);
  }
  // 지금 장면을 뺀 후보. 아직 모를 때는(null) 어느 장면이든 고를 수 있다
  allowed(all) { return all.filter(n => n !== this.scene && !(this.few && NEEDS_KICK.includes(n))); }
  next(all, rand) { const c = this.allowed(all); this.scene = c[Math.floor(rand() * c.length)]; return this.scene; }
}
