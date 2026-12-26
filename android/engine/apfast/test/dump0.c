// apfast를 쓰지 않을 때 원본과 같은지 볼 전체 항목 출력. 원본 빌드와 패치 빌드의 글자를 그대로 비교한다
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include "libavfilter/avfilter.h"
#include "libavfilter/buffersrc.h"
#include "libavfilter/buffersink.h"
#include "libavutil/channel_layout.h"
static void lg(void *p, int l, const char *f, va_list v) { if (l <= AV_LOG_INFO) vprintf(f, v); }
int main(void) {
    const char *opt[] = { "metadata=1", "metadata=1:reset=1", "metadata=1:reset=3:length=0.02", "metadata=1:reset=1:measure_perchannel=RMS_level+Peak_level:measure_overall=none", "metadata=1:measure_perchannel=Peak_level+Min_level:measure_overall=Max_level" };
    const char *fmt[] = { "flt", "fltp", "s16", "s32p", "dbl", "s64" };
    av_log_set_callback(lg); srand(7);
    for (int i = 0; i < 5; i++) for (int j = 0; j < 6; j++) {
        AVFilterGraph *g = avfilter_graph_alloc(); AVFilterContext *in, *f, *out; char a[200]; g->nb_threads = 1;
        snprintf(a, sizeof a, "sample_rate=48000:sample_fmt=%s:channel_layout=%s", fmt[j], i % 2 ? "stereo" : "6.1");
        if (avfilter_graph_create_filter(&in, avfilter_get_by_name("abuffer"), "in", a, 0, g) < 0 || avfilter_graph_create_filter(&f, avfilter_get_by_name("astats"), "s", opt[i], 0, g) < 0 ||
            avfilter_graph_create_filter(&out, avfilter_get_by_name("abuffersink"), "out", 0, 0, g) < 0 || avfilter_link(in, 0, f, 0) < 0 || avfilter_link(f, 0, out, 0) < 0 || avfilter_graph_config(g, 0) < 0) return 2;
        for (int k = 0; k < 40; k++) {
            AVFrame *x = av_frame_alloc(), *y = av_frame_alloc(); enum AVSampleFormat sf = av_get_sample_fmt(fmt[j]); x->format = sf; x->sample_rate = 48000; x->nb_samples = 480; av_channel_layout_from_string(&x->ch_layout, i % 2 ? "stereo" : "6.1"); av_frame_get_buffer(x, 0);
            int pl = av_sample_fmt_is_planar(sf), ch = x->ch_layout.nb_channels;
            for (int c = 0; c < (pl ? ch : 1); c++) for (int s = 0; s < 480 * (pl ? 1 : ch); s++) { double v = (rand() / (double)RAND_MAX - .5) * (k % 9 == 4 ? 0 : 1.5);
                switch (av_get_packed_sample_fmt(sf)) { case AV_SAMPLE_FMT_FLT: ((float *)x->extended_data[c])[s] = (float)v; break; case AV_SAMPLE_FMT_DBL: ((double *)x->extended_data[c])[s] = v; break;
                case AV_SAMPLE_FMT_S16: ((int16_t *)x->extended_data[c])[s] = (int16_t)(v * 32767); break; case AV_SAMPLE_FMT_S32: ((int32_t *)x->extended_data[c])[s] = (int32_t)(v * 2e9); break; default: ((int64_t *)x->extended_data[c])[s] = (int64_t)(v * 9e18); } }
            if (av_buffersrc_add_frame(in, x) < 0 || av_buffersink_get_frame(out, y) < 0) return 3;
            const AVDictionaryEntry *e = 0; while ((e = av_dict_iterate(y->metadata, e))) printf("%s=%s\n", e->key, e->value);
            av_frame_free(&x); av_frame_free(&y);
        }
        avfilter_graph_free(&g);
    }
    return 0;
}
