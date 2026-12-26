// astats의 apfast 경로를 실제 필터 그래프로 시험한다. 입력 프레임을 직접 만들어 넣는다.
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include "libavfilter/avfilter.h"
#include "libavfilter/buffersrc.h"
#include "libavfilter/buffersink.h"
#include "libavutil/channel_layout.h"
#include "libavutil/opt.h"
#include "libavutil/mem.h"
#include <windows.h>
#include <psapi.h>
static double mb(void) { PROCESS_MEMORY_COUNTERS_EX m; m.cb = sizeof m; K32GetProcessMemoryInfo(GetCurrentProcess(), (PROCESS_MEMORY_COUNTERS *)&m, sizeof m); return m.PrivateUsage / 1048576.0; }
static int fails;
#define CHECK(c, ...) do { int ok_ = !!(c); if (!ok_) fails++; printf("%s ", ok_ ? "통과" : "실패"); printf(__VA_ARGS__); printf("\n"); } while (0)
typedef struct { AVFilterGraph *g; AVFilterContext *in, *out; int ch; enum AVSampleFormat fmt; } G;
static int open_(G *x, const char *stats, int ch, enum AVSampleFormat fmt) {
    char a[256], desc[64]; AVFilterContext *f; AVChannelLayout l;
    memset(x, 0, sizeof *x); x->ch = ch; x->fmt = fmt; x->g = avfilter_graph_alloc(); x->g->nb_threads = 1;
    av_channel_layout_default(&l, ch); av_channel_layout_describe(&l, desc, sizeof desc);
    snprintf(a, sizeof a, "sample_rate=24000:sample_fmt=%s:channel_layout=%s", av_get_sample_fmt_name(fmt), desc);
    int r = avfilter_graph_create_filter(&x->in, avfilter_get_by_name("abuffer"), "in", a, NULL, x->g); if (r < 0) return r;
    r = avfilter_graph_create_filter(&f, avfilter_get_by_name("astats"), "s", stats, NULL, x->g); if (r < 0) return r;
    r = avfilter_graph_create_filter(&x->out, avfilter_get_by_name("abuffersink"), "out", NULL, NULL, x->g); if (r < 0) return r;
    if ((r = avfilter_link(x->in, 0, f, 0)) < 0 || (r = avfilter_link(f, 0, x->out, 0)) < 0) return r;
    return avfilter_graph_config(x->g, NULL);
}
static AVFrame *frame(G *x, int n) {
    AVFrame *f = av_frame_alloc(); f->format = x->fmt; f->sample_rate = 24000; f->nb_samples = n; av_channel_layout_default(&f->ch_layout, x->ch);
    if (n) av_frame_get_buffer(f, 0); return f;
}
static AVFrame *pass(G *x, AVFrame *f, int *r) {
    AVFrame *o = av_frame_alloc(); *r = av_buffersrc_add_frame(x->in, f); av_frame_free(&f);
    if (*r >= 0) *r = av_buffersink_get_frame(x->out, o); if (*r < 0) av_frame_free(&o); return o;
}
static const char *meta(AVFrame *f, const char *k) { AVDictionaryEntry *e = av_dict_get(f->metadata, k, NULL, 0); return e ? e->value : NULL; }
static void row(AVFrame *f, double v[14]) { for (int c = 0; c < 7; c++) { char k[64]; const char *s;
    snprintf(k, 64, "lavfi.astats.%d.RMS_level", c + 1); v[c] = (s = meta(f, k)) ? strtod(s, NULL) : 777;
    snprintf(k, 64, "lavfi.astats.%d.Peak_level", c + 1); v[c + 7] = (s = meta(f, k)) ? strtod(s, NULL) : 777; } }
static int unpack(const char *s, double v[14]) { int n = 0; char *e; if (!s) return 0; while (n < 14) { v[n] = strtod(s, &e); if (e == s) break; n++; s = e; } return *s ? -1 : n; }
#define OLD "metadata=1:reset=1:measure_perchannel=RMS_level+Peak_level:measure_overall=none"
static double app(double x) { return isfinite(x) ? fmax(x, -100) : -100; }        // 앱의 Rust가 값을 다루는 방식
static float noise(void) { return (float)(rand() / (double)RAND_MAX * 2 - 1); }
int main(void) {
    G old, fast, mid; AVFrame *a, *b, *c; int r; double x[14], y[14], z[14], worst = 0, w15 = 0; long n = 0, bad = 0, same = 1;
    av_log_set_level(AV_LOG_QUIET);
    CHECK(open_(&old, OLD, 7, AV_SAMPLE_FMT_FLT) >= 0, "기존 방식 그래프");
    CHECK(open_(&fast, "apfast=2:" OLD, 7, AV_SAMPLE_FMT_FLT) >= 0 && open_(&mid, "apfast=1:" OLD, 7, AV_SAMPLE_FMT_FLT) >= 0, "apfast=1, 2 그래프");
    int sizes[] = { 480, 1, 7, 479, 481, 4096 };
    for (int i = 0; i < 20000; i++) {                        // 크기, 길이, 무음, NaN, Inf, 아주 작은 값과 큰 값
        int len = i < 17000 ? 480 : sizes[i % 6]; AVFrame *f = frame(&old, len); float *p = (float *)f->data[0], amp = powf(10, -(i % 13) * 0.5f);
        for (int k = 0; k < len * 7; k++) p[k] = noise() * amp * (k % 7 == i % 7 ? 0 : 1);
        if (i % 50 == 1) memset(p, 0, len * 28); if (i % 50 == 2) for (int k = 0; k < len * 7; k++) p[k] = -0.0f;
        if (i % 50 == 3) p[rand() % (len * 7)] = NAN; if (i % 50 == 4) for (int k = 0; k < len * 7; k++) p[k] = NAN;
        if (i % 50 == 5) p[rand() % (len * 7)] = INFINITY; if (i % 50 == 6) p[rand() % (len * 7)] = -INFINITY;
        if (i % 50 == 7) for (int k = 0; k < len * 7; k++) p[k] *= 1e37f; if (i % 50 == 8) for (int k = 0; k < len * 7; k++) p[k] *= 1e-39f;
        uint8_t *copy = av_memdup(p, len * 28);
        a = pass(&old, av_frame_clone(f), &r); b = pass(&fast, av_frame_clone(f), &r); c = pass(&mid, f, &r);
        if (!a || !b || !c) { bad++; continue; }
        row(a, x); row(c, z); if (unpack(meta(b, "allplay"), y) != 14) { bad++; continue; }
        same &= !memcmp(b->data[0], copy, len * 28) && b->nb_samples == len;
        for (int k = 0; k < 14; k++) { n++; worst = fmax(worst, fabs(app(x[k]) - app(y[k]))); w15 = fmax(w15, fabs(app(x[k]) - app(z[k]))); }
        av_free(copy); av_frame_free(&a); av_frame_free(&b); av_frame_free(&c);
    }
    CHECK(!bad && worst < 2e-6 && w15 < 2e-6, "값 %ld개 비교, 앱이 읽는 값의 최대 차이 apfast=2 %.7f dB, apfast=1 %.7f dB, 빠진 행 %ld", n, worst, w15, bad);
    CHECK(same, "음성 표본이 그대로 나감");
    { AVFrame *f = frame(&fast, 480); float *p = (float *)f->data[0]; for (int k = 0; k < 3360; k++) p[k] = k % 7 == 0 ? NAN : k % 7 == 1 ? INFINITY : 0;
      b = pass(&fast, f, &r); printf("     NaN, Inf, 0 대역의 글자: %.150s\n", meta(b, "allplay")); av_frame_free(&b); }
    { AVFrame *f = frame(&fast, 480); float *p = (float *)f->data[0]; for (int k = 0; k < 3360; k++) p[k] = 3.4e38f; b = pass(&fast, f, &r);
      const char *s = meta(b, "allplay"); CHECK(s && unpack(s, y) == 14, "가장 큰 float: 글자 %d개(버퍼 384)", s ? (int)strlen(s) : -1); av_frame_free(&b); }
    { AVFrame *f = frame(&fast, 480); float *p = (float *)f->data[0]; for (int k = 0; k < 3360; k++) p[k] = 1e-45f; b = pass(&fast, f, &r);
      const char *s = meta(b, "allplay"); CHECK(s && unpack(s, y) == 14 && isfinite(y[0]), "가장 작은 float: 글자 %d개", s ? (int)strlen(s) : -1); av_frame_free(&b); }
    { AVFrame *f = frame(&fast, 480); f->nb_samples = 0; r = av_buffersrc_add_frame(fast.in, f); av_frame_free(&f); AVFrame *o = av_frame_alloc(); int q = av_buffersink_get_frame(fast.out, o);
      CHECK(r >= 0 && !meta(o, "allplay"), "0표본 프레임: 넣기 %d, 꺼내기 %d, 값 없음, 죽지 않음", r, q); av_frame_free(&o); }
    struct { int ch; enum AVSampleFormat f; } bads[] = { {6, AV_SAMPLE_FMT_FLT}, {8, AV_SAMPLE_FMT_FLT}, {1, AV_SAMPLE_FMT_FLT}, {7, AV_SAMPLE_FMT_FLTP}, {7, AV_SAMPLE_FMT_S16}, {7, AV_SAMPLE_FMT_DBL}, {7, AV_SAMPLE_FMT_S32P} };
    for (int i = 0; i < 7; i++) { G g; int ok = open_(&g, "apfast=2:" OLD, bads[i].ch, bads[i].f) >= 0, m = 1;
      for (int k = 0; ok && k < 50; k++) { AVFrame *f = frame(&g, 480); for (int q = 0; f->extended_data[q] && q < (av_sample_fmt_is_planar(g.fmt) ? g.ch : 1); q++) memset(f->extended_data[q], k, f->linesize[0]);
        b = pass(&g, f, &r); ok = b && b->nb_samples == 480; if (b) m &= !b->metadata; av_frame_free(&b); }
      CHECK(ok && m, "맞지 않는 입력 %d채널 %s: 소리는 지나가고 값은 없음", bads[i].ch, av_get_sample_fmt_name(bads[i].f)); avfilter_graph_free(&g.g); }
    { G g[40]; int ok = 1; for (int i = 0; i < 40; i++) ok &= open_(&g[i], i % 2 ? "apfast=2:" OLD : OLD, 7, AV_SAMPLE_FMT_FLT) >= 0;   // 섞어 쓰는 여러 개
      for (int t = 0; t < 20; t++) for (int i = 0; i < 40; i++) { AVFrame *f = frame(&g[i], 480); float *p = (float *)f->data[0], v = (i + 1) / 50.0f; for (int k = 0; k < 3360; k++) p[k] = v; b = pass(&g[i], f, &r);
        if (i % 2) ok &= unpack(meta(b, "allplay"), y) == 14; else row(b, y); ok &= fabs(y[3] - 20 * log10(v)) < 1e-5 && fabs(y[10] - 20 * log10(v)) < 1e-5; av_frame_free(&b); }
      for (int i = 0; i < 40; i++) avfilter_graph_free(&g[i].g); CHECK(ok, "여러 개 40개를 번갈아 써도 값이 섞이지 않음"); }
    { int ok = 1; for (int i = 0; i < 300; i++) { G g; ok &= open_(&g, "apfast=2:" OLD, 7, AV_SAMPLE_FMT_FLT) >= 0; if (i % 2) { b = pass(&g, frame(&g, 480), &r); av_frame_free(&b); } avfilter_graph_free(&g.g); } CHECK(ok, "300번 만들고 지움"); }
    { double m[3]; G g; for (int k = 0; k < 3; k++) { for (int i = 0; i < 2000; i++) { open_(&g, "apfast=2:" OLD, 7, AV_SAMPLE_FMT_FLT); for (int q = 0; q < 3; q++) { b = pass(&g, frame(&g, 480), &r); av_frame_free(&b); } avfilter_graph_free(&g.g); } m[k] = mb(); }
      CHECK(m[2] - m[1] < 1, "2,000번씩 세 번 만들고 지운 뒤 메모리 %.2f, %.2f, %.2f MB", m[0], m[1], m[2]); }
    { G g; open_(&g, "apfast=2:" OLD, 7, AV_SAMPLE_FMT_FLT); double m0 = mb(); for (int i = 0; i < 200000; i++) { b = pass(&g, frame(&g, 480), &r); av_frame_free(&b); } double m1 = mb();
      CHECK(m1 - m0 < 1, "프레임 200,000개 뒤 메모리 %.2f에서 %.2f MB", m0, m1); avfilter_graph_free(&g.g); }
    { G g; int e[3]; const char *o[] = { "apfast=4", "apfast=-1", "apfast=x" }; for (int i = 0; i < 3; i++) { e[i] = open_(&g, o[i], 7, AV_SAMPLE_FMT_FLT); avfilter_graph_free(&g.g); } CHECK(e[0] < 0 && e[1] < 0 && e[2] < 0, "잘못된 apfast 값은 거절: %d %d %d", e[0], e[1], e[2]); }
    { G g; open_(&g, "apfast=2:" OLD, 7, AV_SAMPLE_FMT_FLT); AVFrame *f = frame(&g, 480), *keep = av_frame_clone(f); memset(f->data[0], 0, 480 * 28); b = pass(&g, f, &r);
      CHECK(b && b->data[0] == keep->data[0] && !keep->metadata && meta(b, "allplay"), "다른 곳에서도 쓰는 프레임: 표본 버퍼를 복사하지 않고 그쪽 값도 바뀌지 않음"); av_frame_free(&b); av_frame_free(&keep); avfilter_graph_free(&g.g); }
    { G g; int p1 = open_(&g, "0.1:1", 2, AV_SAMPLE_FMT_FLT); double l = -1; int64_t md = -1; AVFilterContext *f = avfilter_graph_get_filter(g.g, "s"); if (p1 >= 0) { av_opt_get_double(f->priv, "length", 0, &l); av_opt_get_int(f->priv, "metadata", 0, &md); }
      CHECK(p1 >= 0 && fabs(l - 0.1) < 1e-9 && md == 1, "이름 없는 옵션 astats=0.1:1의 뜻이 원래와 같음: 결과 %d, length %.3f, metadata %d", p1, l, (int)md); avfilter_graph_free(&g.g); }
    avfilter_graph_free(&old.g); avfilter_graph_free(&fast.g); avfilter_graph_free(&mid.g);
    printf("실패 %d\n", fails); return fails != 0;
}
