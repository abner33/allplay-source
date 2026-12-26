package dev.abner.allplay;

import android.content.Context;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/**
 * 애니메이션 수치 단일 집중점 (트랙 C). Emil Kowalski 규범의 Android 번역.
 *
 * <p>화면 움직임에 쓰는 시간과 곡선
 * <ul>
 *   <li>진입/퇴장 = 강한 ease-out {@code cubic-bezier(0.23,1,0.32,1)}</li>
 *   <li>화면 내 이동 = ease-in-out {@code cubic-bezier(0.77,0,0.175,1)}</li>
 *   <li>show 150ms / hide 180ms (응답은 빠르게 — 적대검증 경고9)</li>
 *   <li>scale(0) 금지 → translationY 8dp 방식으로 진입</li>
 *   <li>transform·opacity(alpha/translationY/scale)만 애니메이트</li>
 *   <li>{@code ANIMATOR_DURATION_SCALE}=0이면 즉시(모션 없음) 존중</li>
 * </ul>
 */
final class Anim {

    /** 강한 ease-out — UI 진입/퇴장. */
    static final PathInterpolator EASE_OUT = new PathInterpolator(0.23f, 1f, 0.32f, 1f);
    /** 강한 ease-in-out — 화면 내 이동. */
    static final PathInterpolator EASE_IN_OUT = new PathInterpolator(0.77f, 0f, 0.175f, 1f);

    private static final long SHOW_MS = 150L;
    private static final long HIDE_MS = 180L;
    private static final long OSD_MS = 150L;
    private static final long PRESS_DOWN_MS = 120L;
    private static final long PRESS_UP_MS = 160L;
    private static final float ENTER_DP = 8f;

    private Anim() {}

    /** 시스템 애니메이션 스케일. 0이면 모션 없음(즉시). */
    static float scale(Context ctx) {
        try {
            return Settings.Global.getFloat(ctx.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        } catch (Exception e) {
            return 1f;
        }
    }

    private static long dur(Context ctx, long ms) {
        return (long) (ms * scale(ctx));
    }

    private static float dp(View v, float d) {
        return d * v.getResources().getDisplayMetrics().density;
    }

    /** 하단 정렬 뷰는 아래에서, 그 외는 위에서 진입한다. */
    private static boolean fromBottom(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof FrameLayout.LayoutParams) {
            int g = ((FrameLayout.LayoutParams) lp).gravity;
            return (g & Gravity.BOTTOM) == Gravity.BOTTOM;
        }
        return true;
    }

    /** 진입: alpha 0→1 + translationY(방향별 8dp)→0, 150ms, ease-out. */
    static void show(View v) {
        v.animate().cancel();
        float enter = fromBottom(v) ? dp(v, ENTER_DP) : -dp(v, ENTER_DP);
        v.setVisibility(View.VISIBLE);
        v.setAlpha(0f);
        v.setTranslationY(enter);
        v.animate().alpha(1f).translationY(0f)
                .setDuration(dur(v.getContext(), SHOW_MS))
                .setInterpolator(EASE_OUT)
                .withEndAction(null)
                .start();
    }

    /** 퇴장: 역방향 180ms, ease-out, 끝나면 GONE. */
    static void hide(final View v) {
        if (v.getVisibility() != View.VISIBLE) return;
        v.animate().cancel();
        float exit = fromBottom(v) ? dp(v, ENTER_DP) : -dp(v, ENTER_DP);
        v.animate().alpha(0f).translationY(exit)
                .setDuration(dur(v.getContext(), HIDE_MS))
                .setInterpolator(EASE_OUT)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        v.setVisibility(View.GONE);
                        v.setTranslationY(0f);
                    }
                })
                .start();
    }

    /** 버튼 프레스 피드백. 클릭 이벤트를 방해하지 않도록 false 반환. */
    static void pressFeedback(final View v) {
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        view.animate().scaleX(0.97f).scaleY(0.97f)
                                .setDuration(dur(view.getContext(), PRESS_DOWN_MS))
                                .setInterpolator(EASE_OUT).start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().scaleX(1f).scaleY(1f)
                                .setDuration(dur(view.getContext(), PRESS_UP_MS))
                                .setInterpolator(EASE_OUT).start();
                        break;
                    default:
                        break;
                }
                return false; // 클릭 리스너가 정상 동작하도록 소비하지 않음
            }
        });
    }

    /** OSD·인디케이터 페이드: 150ms alpha만 (빈도 규범 — 표시/숨김만). */
    static void fadeOsd(final View v, boolean showing) {
        v.animate().cancel();
        if (showing) {
            if (v.getVisibility() != View.VISIBLE) v.setAlpha(0f);
            v.setVisibility(View.VISIBLE);
            v.animate().alpha(1f)
                    .setDuration(dur(v.getContext(), OSD_MS))
                    .setInterpolator(EASE_OUT).start();
        } else {
            if (v.getVisibility() != View.VISIBLE) return;
            v.animate().alpha(0f)
                    .setDuration(dur(v.getContext(), OSD_MS))
                    .setInterpolator(EASE_OUT)
                    .withEndAction(new Runnable() {
                        @Override public void run() { v.setVisibility(View.GONE); }
                    }).start();
        }
    }

}
