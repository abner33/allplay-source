// 우주 2/2: 별. 정점 데이터 없이 번호로 위치를 만든다. 별마다 사각형 1개, 더하기 혼합
VARY vec2 v;
VARY vec3 v_col;
VARY float v_len;
#ifdef VERT
uniform float u_travel, u_streak, u_warm;
uniform vec2 u_van;
uniform float u_high[3];     // 5~7대역의 타격
void main() {
    int i = gl_InstanceID;
    float z = fract(hash(i, 3) - u_travel);          // u_travel이 늘면 다가온다
    float depth = mix(0.05, 1.0, z);
    vec2 dir = (vec2(hash(i, 1), hash(i, 2)) * 2.0 - 1.0) * u_half * 1.1;
    vec2 c = dir / depth + u_van * (1.0 - z);
    vec2 out_dir = normalize(dir + 1e-4);
    float size = mix(0.0035, 0.011, pow(hash(i, 4), 6.0)) * (0.7 + 0.3 / depth);
    size = clamp(size, 1.6 * u_px, 0.05);
    float len = clamp(u_streak * length(dir) / (depth * depth), 0.0, 0.35);
    vec2 q = corner() * 2.0 - 1.0;
    vec2 pos = c + out_dir * (q.x * (size + len)) + vec2(-out_dir.y, out_dir.x) * q.y * size;
    int cls = i % 6;                                  // 절반만 고역에 반짝이고 나머지는 늘 고요하다
    float tw = cls < 3 ? u_high[cls] : 0.0;
    float fade = fall(0.75, 1.0, z) * smoothstep(0.0, 0.08, z);
    v_col = mix(vec3(0.62, 0.76, 1.0), vec3(1.0, 0.80, 0.58), smoothstep(0.35, 0.9, hash(i, 5) + u_warm * 0.4 - 0.2))
          * fade * (0.35 + 0.65 * hash(i, 6)) * (0.75 + 1.6 * tw) / (1.0 + 9.0 * len);
    v = q; v_len = len / (size + len);
    gl_Position = vec4(pos / u_half, 0, 1);
}
#else
void main() {
    float x = max(0.0, abs(v.x) - v_len) / max(0.05, 1.0 - v_len);
    float d = x * x + v.y * v.y;
    o_col = vec4(v_col * max(0.0, exp(-d * 5.0) - 0.0067) * 1.6, 0);
}
#endif
