// 우주 1/2: 성운과 은하. 전체 화면 1장, 텍스처 읽기 3번
VARY highp vec2 v;
#ifdef VERT
void main() { v = (corner() * 2.0 - 1.0) * u_half; gl_Position = vec4(corner() * 2.0 - 1.0, 0, 1); }
#else
uniform sampler2D u_noise;
uniform highp vec2 u_drift;  // 누적 이동
uniform float u_glow;        // 저역의 느린 크기
uniform float u_hue;         // 구간마다 천천히 옮겨 가는 색
uniform float u_galaxy;      // 곡 진행 0~1
uniform vec2 u_van;          // 소실점
uniform float u_spin;
void main() {
    highp vec2 p = v - u_van * 0.3;
    vec4 a = texture(u_noise, p * 0.11 + u_drift * 0.15);
    vec4 b = texture(u_noise, p * 0.23 + u_drift * 0.4 + a.rg * 0.18);
    vec4 c = texture(u_noise, p * 0.61 + u_drift + b.ba * 0.10);
    float gas = smoothstep(0.36, 0.68, a.r * 0.55 + b.g * 0.45);
    float fine = smoothstep(0.30, 0.85, c.r);
    float dust = smoothstep(0.50, 0.72, b.b * 0.6 + c.g * 0.4);
    vec3 cold = hue(u_hue + 0.62), warm = hue(u_hue + 0.92);
    vec3 col = vec3(0.010, 0.012, 0.030);
    col += (mix(cold, warm, smoothstep(0.35, 0.7, b.a)) * gas * (0.35 + 0.65 * fine)) * (0.22 + 0.42 * u_glow);
    col += warm * pow(gas * fine, 3.0) * (0.15 + 0.35 * u_glow);
    col *= 1.0 - 0.75 * dust;
    // 은하: 멀리 있는 점에서 시작해 곡 끝에 가장 크다
    vec2 g = v - vec2(0.18, 0.42) * min(u_half, vec2(1.0, 1.6));
    g = mat2(0.86, 0.51, -0.51, 0.86) * g; g.y *= 2.1;
    float size = mix(0.05, 0.62, u_galaxy), r = length(g) / size;
    if (r < 3.0) {
        float arm = 0.5 + 0.5 * cos(2.0 * (atan(g.y, g.x) - 2.6 * log(r + 0.05) + u_spin));
        float disk = exp(-r * 1.9) * mix(1.0, arm * (0.6 + 0.8 * c.b), smoothstep(0.1, 0.5, r));
        col += (mix(vec3(1.0, 0.86, 0.66), cold * 1.2, smoothstep(0.0, 1.0, r)) * disk + exp(-r * r * 26.0) * vec3(1.0, 0.9, 0.75)) * 0.75;
    }
    o_col = vec4(col * (1.0 - 0.25 * dot(v / u_half, v / u_half)) + dither(), 1);
}
#endif
