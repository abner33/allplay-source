// 물결: 타격마다 떨어진 물방울의 파문이 서로 겹친다. 점 격자를 정점에서 흔든다
VARY vec2 v;
VARY vec3 v_col;
#ifdef VERT
uniform vec4 u_drop[10];               // x, y, 지난 시간(초), 세기
uniform float u_band[10];
uniform float u_hue, u_calm;
uniform ivec2 u_grid;
void main() {
    vec2 g = (vec2(gl_InstanceID % u_grid.x, gl_InstanceID / u_grid.x) + 0.5) / vec2(u_grid) * 2.0 - 1.0;
    vec2 p = g * u_half * 1.04;
    float h = 0.0, tint = 0.0, sum = 0.001;
    vec2 push = vec2(0);
    for (int i = 0; i < 10; i++) {
        vec4 q = u_drop[i];
        if (q.w <= 0.0) continue;
        vec2 d = p - q.xy; float r = length(d) + 1e-4;
        float front = q.z * 0.70 - r, freq = mix(13.0, 42.0, u_band[i] / 6.0);     // 저음은 넓은 물결, 고음은 촘촘한 물결
        float e = q.w * exp(-q.z * 0.75) * smoothstep(-0.03, 0.05, front) * exp(-max(front, 0.0) * 3.2);
        float w = sin(front * freq) * e;
        h += w; push += d / r * w; tint += u_band[i] / 6.0 * abs(w); sum += abs(w);
    }
    p += push * 0.035 * u_calm;
    float up = clamp(h, -1.0, 1.0), size = (0.0075 + 0.0135 * abs(up)) * mix(1.0, 1.15, u_calm);
    v = corner() * 2.0 - 1.0;
    v_col = mix(hue(u_hue + 0.60) * 0.30, hue(u_hue + 0.58 - 0.50 * tint / sum) * 1.1, smoothstep(0.01, 0.40, abs(up)));
    gl_Position = vec4((p + v * max(size, 1.2 * u_px)) / u_half, 0, 1);
}
#else
void main() { float a = fall(0.55, 1.0, length(v)); o_col = vec4(v_col * a, a); }
#endif
