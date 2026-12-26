// 앨범 커버: 커버를 조각으로 나누고, 조각의 밝기에 맞는 대역이 그 조각을 들어 올린다
VARY vec2 v, v_uv;
VARY float v_lift;
#ifdef VERT
uniform sampler2D u_cover;             // 512x512
uniform float u_level[7];
uniform float u_gather;                // 0 흩어짐 ~ 1 모임. 곡 진행과 무음이 정한다
uniform float u_calm, u_time;
const int K = 20;
void main() {
    ivec2 id = ivec2(gl_InstanceID % K, gl_InstanceID / K);
    vec2 cell = (vec2(id) + 0.5) / float(K);
    vec3 c = textureLod(u_cover, cell, 4.0).rgb;
    float lum = dot(c, vec3(0.3, 0.59, 0.11)), f = clamp(lum, 0.0, 0.999) * 6.0;
    int b = int(f);
    float lift = mix(u_level[b], u_level[b + 1], fract(f)) * u_calm;
    vec2 home = (cell * 2.0 - 1.0) * vec2(0.86, -0.86);
    float a = hash(gl_InstanceID, 1) * TAU + u_time * 0.05, far = 1.05 + 0.5 * hash(gl_InstanceID, 2);
    vec2 away = vec2(cos(a), sin(a)) * far * u_half * 0.72;
    float g = smoothstep(0.0, 1.0, clamp(u_gather * 1.6 - 0.6 * hash(gl_InstanceID, 3), 0.0, 1.0));
    vec2 q = corner(), p = mix(away, home, g) * (1.0 + 0.10 * lift);
    v = q; v_uv = (vec2(id) + vec2(q.x, 1.0 - q.y)) / float(K); v_lift = lift;
    gl_Position = vec4((p + (q * 2.0 - 1.0) * 0.86 / float(K) * (0.94 + 0.22 * lift) * mix(0.7, 1.0, g)) / u_half, 0, 1);
}
#else
uniform sampler2D u_cover;
void main() {
    vec3 c = texture(u_cover, v_uv).rgb;
    float bevel = smoothstep(0.0, 0.10, min(min(v.x, v.y), min(1.0 - v.x, 1.0 - v.y)));
    o_col = vec4(c * (0.62 + 0.38 * bevel) * (0.80 + 0.35 * v_lift), 1);
}
#endif
