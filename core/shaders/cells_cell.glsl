// 세포분열 2/2: 세포 하나가 사각형 하나. 분열 중에는 두 원을 부드럽게 이은 모양이 된다
#ifdef VERT
layout(location = 0) in vec4 a_pos;    // x, y, 반지름, 각도
layout(location = 1) in vec4 a_look;   // 분열 0~1, 색상, 투명도, 흔들림 위상
#endif
VARY vec2 v;
VARY vec4 v_look;
VARY float v_aa;
#ifdef VERT
void main() {
    float open = smoothstep(0.30, 1.0, a_look.x);
    vec2 q = (corner() * 2.0 - 1.0) * vec2(1.16 + 0.42 * open, 1.16);
    v = q; v_look = a_look; v_aa = 1.5 * u_px / a_pos.z;
    float c = cos(a_pos.w), s = sin(a_pos.w);
    gl_Position = vec4((a_pos.xy + mat2(c, s, -s, c) * q * a_pos.z) / u_half, 0, 1);
}
#else
uniform float u_wobble;                // 중역 크기
uniform float u_flash;                 // 고역 타격: 핵 안의 작은 점
float smin(float a, float b, float k) { float h = max(k - abs(a - b), 0.0) / k; return min(a, b) - h * h * k * 0.25; }
void main() {
    float d = v_look.x, open = smoothstep(0.30, 1.0, d), split = smoothstep(0.02, 0.62, d);
    float th = atan(v.y, v.x);
    float wob = u_wobble * 0.035 * (sin(3.0 * th + v_look.w) + 0.7 * sin(5.0 * th - 1.7 * v_look.w)) * (1.0 - open);
    vec2 p = vec2(abs(v.x), v.y);      // 좌우가 같으므로 한쪽만 계산
    float r = mix(1.0, 0.7071, open), sep = 0.7071 * open;
    float body = length(p - vec2(sep, 0)) - r;
    float other = length(p + vec2(sep, 0)) - r;
    body = smin(body, other, mix(0.60, 0.03, open)) - wob;
    float inside = fall(-v_aa, v_aa, body);
    if (inside <= 0.0) discard;
    float rim = smoothstep(-0.20, 0.0, body), edge = smoothstep(-0.055, -0.015, body);
    // 핵: 세포보다 먼저 갈라진다. 가운데서 세로로 늘어섰다가 양쪽으로 끌려간다
    float nsep = mix(0.0, 0.72, split), line = split * (1.0 - split) * 4.0;
    vec2 k = (p - vec2(nsep, 0)) / vec2(mix(0.34, 0.25, split) * (1.0 - 0.45 * line), mix(0.34, 0.25, split) * (1.0 + 0.35 * line));
    float nucleus = fall(0.80, 1.0, length(k)), core = fall(0.25, 0.42, length(k - vec2(0.15, 0.2)));
    float spindle = line * 0.5 * fall(0.0, 0.55, abs(v.y)) * (0.5 + 0.5 * cos(v.y * 42.0)) * step(p.x, nsep);
    vec3 base = hue(v_look.y), nuc = hue(v_look.y + 0.38);
    vec3 c = base * (0.20 + 0.42 * rim) + mix(base, vec3(1), 0.55) * edge * 0.75;
    c += base * spindle * 0.35;
    c = mix(c, nuc * (0.62 + 0.25 * u_flash), nucleus * 0.92) + vec3(1.0, 0.95, 0.9) * core * (0.25 + 0.45 * u_flash);
    c += vec3(0.22) * fall(0.0, 0.35, length(v - vec2(-0.42, 0.50) * r)) * (1.0 - open);
    float alpha = (0.50 + 0.30 * rim + 0.20 * edge) * inside;
    alpha = max(alpha, nucleus * 0.9 * inside) * v_look.z;
    o_col = vec4(c * alpha, alpha);
}
#endif
