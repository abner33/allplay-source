// 능선: 최근 11초의 대역 크기가 뒤로 멀어지는 산줄기가 된다. 줄마다 띠 하나, 먼 줄부터 그린다
VARY float v_line, v_age, v_h;
#ifdef VERT
uniform sampler2D u_hist;              // 가로 7대역, 세로 44줄, R8. 세로는 돌려 쓰는 고리
uniform float u_head;                  // 가장 새 줄의 번호
uniform float u_step;                  // 다음 줄까지 0~1
const float ROWS = 44.0, COLS = 96.0;
float band(int b, int row) { return texelFetch(u_hist, ivec2(clamp(b, 0, 6), row), 0).r; }
void main() {
    float age = ROWS - 1.0 - float(gl_InstanceID) + u_step;    // 큰 값 = 먼 줄부터
    int row = int(mod(u_head - (ROWS - 1.0 - float(gl_InstanceID)) + 2.0 * ROWS, ROWS));
    float x = float(gl_VertexID >> 1) / COLS * 2.0 - 1.0;
    float f = abs(x) * 7.0 - 0.5, i = floor(f), k = fract(f); k = k * k * (3.0 - 2.0 * k);  // 가운데 저음, 바깥 고음
    float h = mix(band(int(i), row), band(int(i) + 1, row), k);
    h *= 0.55 + 0.45 * sin(x * 37.0 + float(row) * 2.3) * sin(x * 11.0 - float(row) * 1.7);  // 줄마다 다른 잔봉우리
    float far = age / ROWS, persp = 1.0 / (1.0 + 2.4 * far);
    float tall = sqrt(u_half.y);                               // 세로로 긴 창에서는 산도 높아져 줄 사이가 비지 않는다
    float base = mix(-0.94 * u_half.y, 0.70 * u_half.y, 1.0 - pow(1.0 - far, 1.5));
    float bottom = float(gl_VertexID & 1);
    float y = base + h * 0.62 * tall * persp * smoothstep(-0.03, 0.05, far);
    float skirt = bottom * (far < 0.07 ? y + 1.1 * u_half.y : 0.34 * tall);   // 맨 앞 세 줄은 화면 아래 끝까지 채운다
    y -= skirt;
    gl_Position = vec4(x * mix(1.25, 0.72, far), y / u_half.y, 0, 1);
    v_line = skirt; v_age = far; v_h = h;
}
#else
uniform float u_hue;
void main() {
    float d = v_line / u_px;                                   // 능선에서 아래로 몇 픽셀인가
    float line = fall(1.6, 3.6, d);
    vec3 c = hue(u_hue + 0.55 + 0.35 * v_age) * (0.75 + 0.60 * v_h);
    vec3 fill = hue(u_hue + 0.60) * 0.09 * (1.0 - v_age) + c * 0.30 * exp(-d * 0.025);
    o_col = vec4(mix(fill, c, line) * (1.0 - 0.55 * v_age) + dither(), 1);
}
#endif
