// 모든 파일 앞에 붙는다. 앞줄은 실행기가 넣는다: #version 300 es, 그리고 #define VERT 또는 FRAG
#ifdef VERT
precision highp float;
#define VARY out
#else
precision mediump float;
#define VARY in
out vec4 o_col;
#endif
uniform highp vec2 u_half;   // 화면 반폭·반높이. 짧은 변이 1이다 (1080x2316이면 1, 2.14)
uniform highp float u_px;    // 한 픽셀의 크기 (같은 단위)
const float TAU = 6.2831853;

// b에서 0이 되는 내리막. smoothstep(큰 값, 작은 값)은 규격에서 결과가 정해져 있지 않아 쓰지 않는다
float fall(float a, float b, float x) { return 1.0 - smoothstep(a, b, x); }
vec3 hue(float h) {          // 색상환. 0 빨강, 0.33 초록, 0.67 파랑
    return 0.55 + 0.45 * cos(TAU * (h - vec3(0.0, 0.33, 0.67)));
}
#ifdef VERT
float hash(int n, int k) {   // 0~1. 정수 해시라 기기마다 같은 값이 나온다
    uint x = uint(n) * 1664525u + uint(k) * 1013904223u;
    x ^= x >> 16; x *= 0x7feb352du; x ^= x >> 15; x *= 0x846ca68bu; x ^= x >> 16;
    return float(x >> 8) / 16777216.0;
}
vec2 corner() { return vec2(gl_VertexID & 1, gl_VertexID >> 1); }  // 띠 4점, 0~1
#else
float dither() {             // 어두운 그러데이션의 띠를 없앤다
    return (fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5) / 255.0;
}
#endif
