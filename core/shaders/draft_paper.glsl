// 기하학 도면 1/2: 도면 종이. 전체 화면 1장, 텍스처 없음. 격자는 카메라와 함께 커지며 이어진다
VARY vec2 v;
#ifdef VERT
void main() { v = (corner() * 2.0 - 1.0) * u_half; gl_Position = vec4(corner() * 2.0 - 1.0, 0, 1); }
#else
precision highp float;
uniform float u_zoom;                  // log2 배율의 누적
uniform float u_hue;
uniform float u_slow;
float grid(vec2 p, float w) { vec2 g = abs(fract(p - 0.5) - 0.5) / w; return 1.0 - min(min(g.x, g.y), 1.0); }
void main() {
    float f = fract(u_zoom), s = exp2(f) * 0.125; // 격자가 두 배가 되면 한 단계 촘촘한 것으로 바뀐다
    float g = grid(v / s, 1.3 * u_px / s) * 0.10 + grid(v / s * 2.0, 2.6 * u_px / s) * 0.07 * f;
    vec3 c = mix(hue(u_hue + 0.60) * vec3(0.12, 0.17, 0.26), vec3(0.014, 0.022, 0.050), 0.35 + 0.4 * length(v / u_half));
    o_col = vec4(c * (0.8 + 0.35 * u_slow) + g * hue(u_hue + 0.55) * 0.7 + dither(), 1);
}
#endif
