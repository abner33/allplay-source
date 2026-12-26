// 시작할 때 한 번만 512x512 RGBA8로 굽는다. 이어 붙여도 경계가 없는 구름 네 장
VARY vec2 v;
#ifdef VERT
void main() { v = corner(); gl_Position = vec4(v * 2.0 - 1.0, 0, 1); }
#else
precision highp float;
float h(vec2 p, float s) { p = mod(p, s); return fract(sin(dot(p, vec2(127.1, 311.7)) + s) * 43758.5453); }
float n(vec2 p, float s) {
    vec2 i = floor(p), f = fract(p); f = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    return mix(mix(h(i, s), h(i + vec2(1, 0), s), f.x), mix(h(i + vec2(0, 1), s), h(i + 1.0, s), f.x), f.y);
}
float fbm(vec2 p, float s) { float a = 0.5, r = 0.0; for (int i = 0; i < 6; i++) { r += a * n(p * s, s); s *= 2.0; a *= 0.5; } return r / 0.984; }
void main() { o_col = vec4(fbm(v, 4.0), fbm(v + 0.37, 5.0), fbm(v + 0.71, 7.0), fbm(v + 0.13, 11.0)); }
#endif
