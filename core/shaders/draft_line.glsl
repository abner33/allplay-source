// 기하학 도면 2/2: 선분과 호를 같은 띠로 그린다. 획마다 48칸, 정점 98개
#ifdef VERT
layout(location = 0) in vec4 a_geo;    // 선분: x0 y0 x1 y1 / 호: 중심 x y, 반지름, 시작각
layout(location = 1) in vec4 a_pen;    // 호의 벌림각(0이면 선분), 진행 0~1, 굵기(px), 투명도
layout(location = 2) in vec2 a_ink;    // 색 번호, 펜 끝 빛
#endif
VARY float v_side, v_along, v_wpx;
VARY vec4 v_ink;
#ifdef VERT
const float SEG = 48.0;
void main() {
    float t = float(gl_VertexID >> 1) / SEG * a_pen.y, side = float(gl_VertexID & 1) * 2.0 - 1.0;
    vec2 p, n;
    if (a_pen.x == 0.0) {
        vec2 d = a_geo.zw - a_geo.xy; p = a_geo.xy + d * t; n = normalize(vec2(-d.y, d.x) + 1e-9);
    } else {
        float a = a_geo.w + a_pen.x * t; n = vec2(cos(a), sin(a)); p = a_geo.xy + n * a_geo.z;
    }
    float w = a_pen.z * 0.5 + 1.0;     // 1px은 가장자리를 부드럽게 하는 여유
    v_side = side * w; v_wpx = a_pen.z * 0.5;
    v_along = float(gl_VertexID >> 1) / SEG;
    v_ink = vec4(a_ink, a_pen.w, a_pen.y);
    gl_Position = vec4((p + n * side * w * u_px) / u_half, 0, 1);
}
#else
uniform float u_hue;
void main() {
    float a = clamp(v_wpx + 0.5 - abs(v_side), 0.0, 1.0) * v_ink.z;
    float tip = v_ink.y * smoothstep(0.90, 1.0, v_along);
    vec3 c = v_ink.x < 0.5 ? vec3(0.62, 0.80, 0.95) : v_ink.x < 1.5 ? vec3(0.96, 0.98, 1.0) : hue(u_hue + 0.06);
    o_col = vec4(mix(c, vec3(1.0, 0.93, 0.72), tip) * a * (1.0 + tip), a);
}
#endif
