// 세포분열 1/2: 현미경 시야. 전체 화면 1장, 텍스처 읽기 1번
VARY vec2 v;
#ifdef VERT
void main() { v = (corner() * 2.0 - 1.0) * u_half; gl_Position = vec4(corner() * 2.0 - 1.0, 0, 1); }
#else
uniform sampler2D u_noise;
uniform highp vec2 u_drift;
uniform float u_hue;
void main() {
    float n = texture(u_noise, v * 0.35 + u_drift).g;
    float r = length(v / u_half);
    vec3 c = mix(hue(u_hue + 0.50) * 0.16, hue(u_hue + 0.62) * 0.035, smoothstep(0.0, 1.25, r));
    o_col = vec4(c * (0.75 + 0.5 * n) + dither(), 1);
}
#endif
