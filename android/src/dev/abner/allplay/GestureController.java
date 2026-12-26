package dev.abner.allplay;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import android.view.WindowManager;

import java.util.Locale;

/**
 * MX식 제스처 엔진 (트랙 B). 순수 Java 8, 지원 라이브러리 미사용.
 *
 * <p>View의 onTouchEvent를 위임받아 다음을 번역한다:
 * <ul>
 *   <li>축 잠금(가로=시크 / 세로 좌=밝기 · 우=볼륨)</li>
 *   <li>더블탭 존(±10s / 재생토글, 누적)</li>
 *   <li>롱프레스 2.0x 부스트</li>
 *   <li>핀치=video-zoom, 2포인터 팬=video-pan</li>
 * </ul>
 *
 * <p>UI 반영은 전부 {@link Listener}로 위임한다 — 이 클래스는 뷰를 직접 조작하지 않는다.
 * 밝기/볼륨은 mpv가 아니라 각각 Window 속성 / AudioManager로 처리한다(적대검증 격추2).
 */
public class GestureController {

    /** UI 반영 위임 인터페이스. 구현체는 오버레이/OSD/인디케이터를 갱신한다. */
    public interface Listener {
        void onSingleTap();
        void onSceneSwipe(int direction);
        void onOsd(String text, int timeoutMs);
        void onIndicator(boolean brightness, int percent);
        void onIndicatorHide();
        void onLockedInteraction();
        /** 자막 조정 모드에서 (드래그 아닌) 탭 발생 → Activity가 모드를 종료한다. */
        void onSubtitleModeExit();
        /** 시크 제스처가 내부적으로 재생을 pause/복원하는 구간 통지 → UI가 아이콘 갱신을 홀드(I2). */
        void onSeekGestureActive(boolean active);
        /** Kids Lock 진입(true)/해제(false) 통지 → Activity가 오버레이를 숨기거나 복원한다. */
        void onKidsLockChanged(boolean engaged);
    }

    // --- 드래그 모드 ---
    private static final int MODE_NONE = 0;
    private static final int MODE_SEEK = 1;
    private static final int MODE_BRIGHTNESS = 2;
    private static final int MODE_VOLUME = 3;
    private static final int MODE_PINCH_PAN = 4;
    private static final int MODE_SCENE_SWIPE = 5;   // 음악 장면 전환

    // --- 자막 조정 모드(U4) 내부 드래그 서브모드 ---
    private static final int SUB_NONE = 0;
    private static final int SUB_SEEK = 1;   // 가로 = sub-seek (대사 단위)
    private static final int SUB_POS = 2;    // 세로 = sub-pos (위치)
    private static final int SUB_SCALE = 3;  // 핀치 = sub-scale (크기)
    private static final float SUB_SEEK_STEP_DP = 48f; // 이 dp만큼 가로 이동마다 대사 1개 점프

    // --- 수치 상수 (mx-ux-implementation-plan §1 G1~G5) ---
    private static final long LONG_PRESS_MS = 500L;
    private static final long DOUBLE_TAP_WINDOW_MS = 300L;
    private static final long ACCUM_RESET_MS = 750L;
    private static final long PINCH_ARM_WINDOW_MS = 100L; // 다운 후 100ms 내 2포인터 → 핀치
    private static final long INDICATOR_HIDE_MS = 1000L;
    // 시크 감도 50%: 동일 손가락 이동당 시크 스텝 누적을 절반으로 (8→16dp).
    private static final float SEEK_STEP_DP = 16f;
    // 트랙 스와이프 확정 임계(백로그 5): 이 dp 이상 순 가로 이동해야 1트랙 이동 — 짧은 오터치 무시.
    private static final float SCENE_SWIPE_MIN_DP = 64f;
    private static final float VERT_THRESHOLD_DP = 16f;
    private static final float EDGE_DP = 32f;
    private static final float DEAD_ZONE_FRACTION = 0.05f; // 상하 5%
    private static final double ZOOM_MIN = -1.0;
    private static final double ZOOM_MAX = 2.0;
    private static final double PAN_LIMIT = 0.5;
    private static final double BOOST_SPEED = 2.0;

    // --- 2지 세로 스와이프 = 즉석 배속 (MX 고유, mx-player-ux-research §1-5) ---
    // 미줌 상태에서만 발동: 2포인터 평행 세로 이동(스케일 미변화)이면 배속, 핀치면 줌.
    // 줌 상태에서는 기존대로 팬+줌(배속 비활성). 손 떼면 그 배속 유지(부스트와 달리 지속).
    private static final float SPEED_STEP_DP = 24f;   // 이 dp 세로 이동당 ±0.1x
    private static final float SPEED_ARM_DP = 12f;    // 배속 확정 최소 세로 이동
    private static final double SCALE_ARM = 0.05;     // |누적스케일-1| 이 값 미만이면 '핀치 아님'(정지)
    private static final double ZOOM_EPS = 0.01;      // 이 절대값 이하 = 미줌 상태
    private static final double SPEED_MIN = 0.25;
    private static final double SPEED_MAX = 4.0;

    // --- Kids Lock (MX 방식, mx-player-ux-research §1-4) ---
    // btn_lock 롱프레스로 진입. 일반 잠금과 별개 상태(단순). 해제 버튼 없음, 모든 터치 무시,
    // 4모서리 시계방향(임의 시작) 터치로만 해제. 모서리 20% 사각, 연속 터치 간 5초 타임아웃.
    private static final float KIDS_CORNER_FRACTION = 0.20f;
    private static final long KIDS_CORNER_TIMEOUT_MS = 5000L;
    private static final int KIDS_HINT_MS = 3000;
    private static final int KIDS_CORNER_NONE = -1;
    private static final int KIDS_CORNER_TL = 0;
    private static final int KIDS_CORNER_TR = 1;
    private static final int KIDS_CORNER_BR = 2;
    private static final int KIDS_CORNER_BL = 3;

    private final Activity activity;
    private final MpvController mpv;
    private final Listener listener;
    private final AudioManager audioManager;
    private final Handler handler;
    private final ScaleGestureDetector scaleDetector;
    private final int touchSlopPx;

    private boolean locked;

    // 사용자 설정(Prefs) 반영 필드 — 생성자에서 1회 로드, 설정 변경 후 reloadPrefs()로 갱신(마감 트랙 S).
    private int seekJumpSec = Prefs.DEF_SEEK_JUMP_SEC;
    private double seekAccelDiv = Prefs.DEF_SEEK_ACCEL_DIV;
    private float volBrightSens = Prefs.DEF_VOL_BRIGHT_SENS;
    private boolean doubleTapZoneEnabled = Prefs.DEF_DOUBLE_TAP_ZONE;

    // 자막 조정 모드 (btn_subtitle 롱프레스로 진입 — 모든 드래그가 자막 조작으로 라우팅)
    private boolean subtitleMode;
    private int subDragMode = SUB_NONE;
    private boolean subGestureWasDrag;
    private double subSeekAccumDp;
    private double subPosStart;
    private double subScaleStart;

    // 화면 지표 (다운 시점 갱신)
    private float density = 2f;
    private int screenW;
    private int screenH;

    // 현재 제스처 상태
    private int mode = MODE_NONE;
    private boolean dragBlocked;   // 가장자리/데드존에서 시작 → 드래그 무시
    private boolean gestureWasDrag; // 드래그/핀치 발생 → 탭 아님
    private long downTime;
    private float downX, downY;
    private float prevX;
    private float maxMoveDist;

    // 시크
    private double seekAccumDp;
    private double seekTotalSec;
    private double seekStartPos;
    private PlayerState seekTrack;
    private boolean seekPausedByUs;

    // 밝기/볼륨
    private float startBrightness;
    private float startVolPercent;
    private int maxVolume;

    // 롱프레스 부스트
    private boolean boostActive;
    private double boostSavedSpeed = 1.0;
    private final Runnable longPressRunnable = new Runnable() {
        @Override public void run() { fireLongPress(); }
    };

    // 탭/더블탭
    private long lastTapUpTime;
    private float pendingTapX;
    private final Runnable singleTapRunnable = new Runnable() {
        @Override public void run() {
            if (listener != null) listener.onSingleTap();
        }
    };
    private boolean singleTapPending;

    // 더블탭 누적
    private int accumSide;   // -1 좌, +1 우
    private int accumSecs;
    private final Runnable accumResetRunnable = new Runnable() {
        @Override public void run() { accumSide = 0; accumSecs = 0; }
    };

    // 인디케이터 숨김
    private final Runnable indicatorHideRunnable = new Runnable() {
        @Override public void run() {
            if (listener != null) listener.onIndicatorHide();
        }
    };

    // 핀치/팬 (video-zoom/pan은 누적 유지)
    private double videoZoom = 0.0;
    private double videoPanX = 0.0;
    private double videoPanY = 0.0;
    private double pinchStartZoom;
    private double pinchCumulativeScale;
    private double panStartX, panStartY;
    private float panFocusStartX, panFocusStartY;

    // 2지 배속 (미줌 상태의 평행 세로 스와이프)
    private boolean speedMode;          // 이 2지 제스처가 배속으로 확정됨(모드 고정 — 줌 전환 금지)
    private boolean zoomedAtStart;      // 2지 착지 시 이미 줌 상태였나 → true면 배속 비활성(팬/줌만)
    private double speedStart = 1.0;    // 배속 확정 시점의 재생 속도(기준)
    private double lastSpeedApplied;    // 중복 setSpeedRaw 억제
    private float p0StartY, p1StartY;   // 두 포인터 착지 Y(동방향 판정용)

    // Kids Lock 상태 (일반 locked와 별개)
    private boolean kidsLocked;
    private int kidsExpectedNext = KIDS_CORNER_NONE; // 다음에 눌러야 할 모서리(시계방향)
    private int kidsCount;                            // 지금까지 연속으로 맞춘 모서리 수
    private long kidsLastTouchTime;

    public GestureController(Activity activity, MpvController mpv, Listener listener) {
        this.activity = activity;
        this.mpv = mpv;
        this.listener = listener;
        this.audioManager = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        this.handler = new Handler(Looper.getMainLooper());
        this.touchSlopPx = ViewConfiguration.get(activity).getScaledTouchSlop();
        this.scaleDetector = new ScaleGestureDetector(activity, new ScaleListener());
        reloadPrefs();
    }

    /**
     * 사용자 설정을 (재)로드한다 — 생성자 및 SettingsActivity 복귀 후 onResume에서 호출(마감 트랙 S).
     * 진행 중 제스처와 무관한 파라미터만 갱신하므로 언제 불려도 안전하다.
     */
    /** F04: 미디어 전환 시 줌/팬 잔류 제거(다음 비디오에 이전 transform이 붙지 않게). */
    public void resetVideoTransform() {
        videoZoom = 0.0;
        videoPanX = 0.0;
        videoPanY = 0.0;
        if (mpv != null && mpv.isReady()) {
            mpv.setVideoZoom(0.0);
            mpv.setVideoPan(0.0, 0.0);
        }
    }

    public void reloadPrefs() {
        seekJumpSec = Prefs.seekJumpSec(activity);
        seekAccelDiv = Prefs.seekAccelDiv(activity);
        volBrightSens = Prefs.volBrightSensitivity(activity);
        doubleTapZoneEnabled = Prefs.doubleTapZoneEnabled(activity);
    }

    public void setLocked(boolean locked) {
        this.locked = locked;
        if (locked) {
            cancelLongPress();
        }
    }

    public boolean isLocked() {
        return locked;
    }

    /** 자막 조정 모드 진입/이탈. Activity가 상태 정본을 쥐고 이 컨트롤러에 통지한다. */
    public void setSubtitleMode(boolean on) {
        this.subtitleMode = on;
        this.subDragMode = SUB_NONE;
        if (on) {
            cancelLongPress();
        }
    }

    public boolean isSubtitleMode() {
        return subtitleMode;
    }

    /**
     * Kids Lock 진입 (btn_lock 롱프레스). 일반 잠금·자막 모드·진행 중 제스처를 정리하고
     * 4모서리 시계방향 해제를 대기한다. 진입 안내 OSD를 표시하고 Activity에 오버레이 숨김을 통지한다.
     * FLAG_KEEP_SCREEN_ON은 Activity가 전역으로 유지하므로 여기선 손대지 않는다(재생 중 화면 유지).
     */
    public void enterKidsLock() {
        cancelLongPress();
        locked = false;
        subtitleMode = false;
        subDragMode = SUB_NONE;
        mode = MODE_NONE;
        speedMode = false;
        kidsLocked = true;
        kidsExpectedNext = KIDS_CORNER_NONE;
        kidsCount = 0;
        kidsLastTouchTime = 0;
        if (listener != null) {
            listener.onKidsLockChanged(true);
            listener.onOsd(activity.getString(R.string.osd_kids_lock_hint), KIDS_HINT_MS);
        }
    }

    public boolean isKidsLocked() {
        return kidsLocked;
    }

    /** View에서 위임받는 진입점. */
    public boolean onTouchEvent(android.view.View view, MotionEvent ev) {
        screenW=Math.max(1,view.getWidth());
        screenH=Math.max(1,view.getHeight());
        density=view.getResources().getDisplayMetrics().density;
        if(!kidsLocked && !locked && ev.getActionMasked()==MotionEvent.ACTION_DOWN
                && (ev.getX()<EDGE_DP*density || ev.getX()>screenW-EDGE_DP*density))return false;
        if (kidsLocked) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                handleKidsLockTouch(ev.getX(), ev.getY());
            }
            return true;   // 그 외 모든 이벤트 흡수 — 재생/제스처 완전 차단
        }

        if (locked) {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && listener != null) {
                listener.onLockedInteraction();
            }
            return true;
        }

        if (subtitleMode) {
            return handleSubtitle(ev);
        }

        if (mode == MODE_PINCH_PAN) {
            scaleDetector.onTouchEvent(ev);
        }

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                onDown(ev);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                onPointerDown(ev);
                return true;
            case MotionEvent.ACTION_MOVE:
                onMove(ev);
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            case MotionEvent.ACTION_UP:
                onUp(ev);
                return true;
            case MotionEvent.ACTION_CANCEL:
                onCancel();
                return true;
            default:
                return true;
        }
    }

    private void onDown(MotionEvent ev) {
        downTime = ev.getEventTime();
        downX = prevX = ev.getX();
        downY = ev.getY();
        maxMoveDist = 0f;
        mode = MODE_NONE;
        gestureWasDrag = false;
        speedMode = false;
        seekAccumDp = 0;
        seekTotalSec = 0;
        seekPausedByUs = false;

        float edgePx = EDGE_DP*density;
        float deadTop = screenH * DEAD_ZONE_FRACTION;
        float deadBottom = screenH * (1f - DEAD_ZONE_FRACTION);
        dragBlocked = downX < edgePx || downX > screenW - edgePx
                || downY < edgePx || downY > screenH - edgePx
                || downY < deadTop || downY > deadBottom;

        // 롱프레스 타이머 (발동 시점에 재생중·단일포인터·미암 조건 재확인)
        handler.postDelayed(longPressRunnable, LONG_PRESS_MS);
    }

    private void onPointerDown(MotionEvent ev) {
        // F04: 오디오에선 핀치줌/팬/2지 배속 비활성(줌이 다음 비디오에 잔류하는 경로 차단).
        if (mpv.getState().audioOnly) return;
        // 다운 후 100ms 내 2번째 포인터 착지 → 축잠금 취소 후 핀치/팬 모드. 이후엔 무시.
        if (ev.getPointerCount() == 2
                && (ev.getEventTime() - downTime) <= PINCH_ARM_WINDOW_MS
                && mode != MODE_SEEK && mode != MODE_BRIGHTNESS && mode != MODE_VOLUME) {
            cancelLongPress();
            enterPinchPan(ev);
        }
    }

    private void enterPinchPan(MotionEvent ev) {
        mode = MODE_PINCH_PAN;
        gestureWasDrag = true;
        pinchStartZoom = videoZoom;
        pinchCumulativeScale = 1.0;
        panStartX = videoPanX;
        panStartY = videoPanY;
        panFocusStartX = (ev.getX(0) + ev.getX(1)) / 2f;
        panFocusStartY = (ev.getY(0) + ev.getY(1)) / 2f;
        // 2지 배속 준비: 착지 시 미줌이면 배속 후보, 줌 상태면 팬/줌만.
        zoomedAtStart = Math.abs(videoZoom) > ZOOM_EPS;
        speedMode = false;
        speedStart = mpv.getSpeed();
        lastSpeedApplied = speedStart;
        p0StartY = ev.getY(0);
        p1StartY = ev.getY(1);
        // 이 POINTER_DOWN부터 ScaleGestureDetector에 이벤트 공급 시작
        scaleDetector.onTouchEvent(ev);
    }

    private void onMove(MotionEvent ev) {
        if (mode == MODE_PINCH_PAN) {
            if (ev.getPointerCount() >= 2) {
                float fx = (ev.getX(0) + ev.getX(1)) / 2f;
                float fy = (ev.getY(0) + ev.getY(1)) / 2f;

                if (speedMode) { applySpeed(fy); return; }

                // 미줌 상태에서 스케일 정지 + 충분한 세로 이동 + 두 포인터 동방향이면 배속 확정.
                if (!zoomedAtStart) {
                    float focalDyDp = (panFocusStartY - fy) / density;
                    boolean scaleQuiet = Math.abs(pinchCumulativeScale - 1.0) < SCALE_ARM;
                    if (scaleQuiet && Math.abs(focalDyDp) > SPEED_ARM_DP && sameVertDir(ev)) {
                        speedMode = true;
                        speedStart = mpv.getSpeed();
                        applySpeed(fy);
                        return;
                    }
                }

                // 팬은 줌 상태에서만 의미(미줌 평행 이동은 배속에 양보). 핀치 줌은 onScale 담당.
                if (Math.abs(videoZoom) > ZOOM_EPS) {
                    double px = clamp(panStartX + (fx - panFocusStartX) / screenW, -PAN_LIMIT, PAN_LIMIT);
                    double py = clamp(panStartY + (fy - panFocusStartY) / screenH, -PAN_LIMIT, PAN_LIMIT);
                    videoPanX = px;
                    videoPanY = py;
                    mpv.setVideoPan(px, py);
                }
            }
            return;
        }

        float x = ev.getX();
        float y = ev.getY();
        float dx = x - downX;
        float dy = y - downY;
        maxMoveDist = Math.max(maxMoveDist, Math.max(Math.abs(dx), Math.abs(dy)));

        if (mode == MODE_NONE && !dragBlocked) {
            if (Math.abs(dx) > touchSlopPx && Math.abs(dx) >= Math.abs(dy)) {
                if (mpv.getState().audioOnly) armSceneSwipe(); else armSeek();
            } else if (Math.abs(dy) > VERT_THRESHOLD_DP * density && Math.abs(dy) > Math.abs(dx)) {
                if (downX < screenW / 2f) {
                    // F04: 밝기는 비디오 전용 — 오디오에선 좌측 세로 스와이프 no-op.
                    if (!mpv.getState().audioOnly) armBrightness();
                } else {
                    armVolume();
                }
            }
        }

        switch (mode) {
            case MODE_SEEK:
                handleSeek(x);
                break;
            case MODE_BRIGHTNESS:
                handleBrightness(y);
                break;
            case MODE_VOLUME:
                handleVolume(y);
                break;
            default:
                break;
        }
        prevX = x;
    }

    private void armSceneSwipe() {
        mode = MODE_SCENE_SWIPE;
        gestureWasDrag = true;   // 탭 아님 — onUp에서 순 이동거리로 장면 이동 판정
        cancelLongPress();
    }

    void dispose() { handler.removeCallbacksAndMessages(null); }

    private void armSeek() {
        if (!mpv.getState().seekable) return;
        mode = MODE_SEEK;
        gestureWasDrag = true;
        cancelLongPress();
        seekTrack=mpv.getState();
        seekStartPos=mpv.seekOrigin();
        seekAccumDp = 0;
        seekTotalSec = 0;
        if (!mpv.getState().paused) {
            seekPausedByUs = true;
            mpv.pauseTemporarily();
        }
        // 아이콘 홀드 시작(I2) — 이 구간의 pause/복원이 play/pause 아이콘으로 새어나가지 않게.
        if (listener != null) listener.onSeekGestureActive(true);
        prevX = downX;
    }

    private void handleSeek(float x) {
        double moveDp = (x - prevX) / density;
        seekAccumDp += moveDp;
        double velMagDp = Math.abs(moveDp);
        while (Math.abs(seekAccumDp) >= SEEK_STEP_DP) {
            int dir = seekAccumDp >= 0 ? 1 : -1;
            double amt = dir * clamp(velMagDp / seekAccelDiv, 0.5, 10.0);
            seekTotalSec += amt;
            seekAccumDp -= dir * SEEK_STEP_DP;
        }
        double dur = mpv.getDuration();
        double projected = clamp(seekStartPos + seekTotalSec, 0, dur > 0 ? dur : Double.MAX_VALUE);
        String sign = seekTotalSec >= 0 ? "+" : "-";
        String text = sign + formatTime(Math.abs(seekTotalSec))
                + "\n" + formatTime(projected) + " / " + formatTime(dur);
        if (listener != null) listener.onOsd(text, 600);
    }

    private void armBrightness() {
        mode = MODE_BRIGHTNESS;
        gestureWasDrag = true;
        cancelLongPress();
        WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
        float sb = lp.screenBrightness;
        if (sb < 0) { // BRIGHTNESS_OVERRIDE_NONE → 현재 시스템 밝기로 초기화
            try {
                sb = Settings.System.getInt(activity.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS) / 255f;
            } catch (Settings.SettingNotFoundException e) {
                sb = 0.5f;
            }
        }
        startBrightness = sb;
    }

    private void handleBrightness(float y) {
        // 볼륨과 감도 계수를 공유(공통 계수) — 기본값(DEF)에서 factor=1.0이라 기존 동작과 동일,
        // 설정을 올리면 화면 대비 이동량이 그만큼 더 크게 밝기에 반영된다.
        float delta = (downY - y) / screenH * (volBrightSens / Prefs.DEF_VOL_BRIGHT_SENS);
        float b = (float) clamp(startBrightness + delta, 0.0, 1.0);
        WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
        lp.screenBrightness = b;
        activity.getWindow().setAttributes(lp);
        if (listener != null) listener.onIndicator(true, Math.round(b * 100));
    }

    private void armVolume() {
        mode = MODE_VOLUME;
        gestureWasDrag = true;
        cancelLongPress();
        maxVolume = audioManager != null ? audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
        int cur = audioManager != null ? audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
        startVolPercent = maxVolume > 0 ? (cur * 100f / maxVolume) : 0f;
    }

    private void handleVolume(float y) {
        // NextPlayer식: (startY − y) px × 감도 / 20 → 퍼센트 증분.
        // 분모 10→20 = 볼륨 감도 50%(밝기는 별도 경로·DEF 비율이라 불변).
        float deltaPercent = (downY - y) * volBrightSens / 20f;
        float pct = (float) clamp(startVolPercent + deltaPercent, 0.0, 100.0);
        if (audioManager != null && maxVolume > 0) {
            int index = Math.round(pct / 100f * maxVolume);
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
        }
        if (listener != null) listener.onIndicator(false, Math.round(pct));
    }

    private void onUp(MotionEvent ev) {
        cancelLongPress();

        boolean wasBrightnessOrVolume = mode == MODE_BRIGHTNESS || mode == MODE_VOLUME;
        boolean wasSeek = mode == MODE_SEEK;

        if (boostActive) {
            mpv.setSpeedRaw(boostSavedSpeed);
            boostActive = false;
            if (listener != null) {
                listener.onOsd(String.format(Locale.US, "%.2fx", boostSavedSpeed), 600);
            }
        }

        if(wasSeek && seekTotalSec!=0 && mpv.accepts(seekTrack))mpv.seekAbsolute(seekStartPos+seekTotalSec);
        if (seekPausedByUs && mpv.accepts(seekTrack)) {
            // 적대 L2 O205(F5-04/F03): 포커스 상실 중(착신 등)이면 복원하지 않는다 —
            // 시크 중 착신 → 통화 중 무단 재생 재개 차단. 게이트는 MpvController가 단일 소유.
            mpv.resumeInternal();
            seekPausedByUs = false;
        }
        // 아이콘 홀드 해제(I2) — 이후 상태 틱이 실제 재생 상태로 아이콘을 복원.
        if (wasSeek && listener != null) listener.onSeekGestureActive(false);

        if (mode == MODE_SCENE_SWIPE && listener!=null) {
            double netDp = (ev.getX() - downX) / density;
            if (Math.abs(netDp) >= SCENE_SWIPE_MIN_DP) {
                listener.onSceneSwipe(netDp<0?1:-1);
            }
        }

        if (wasBrightnessOrVolume) {
            handler.removeCallbacks(indicatorHideRunnable);
            handler.postDelayed(indicatorHideRunnable, INDICATOR_HIDE_MS);
        }

        // 탭 판정: 드래그/핀치 없이 짧고 이동 적은 경우
        boolean isTap = !gestureWasDrag
                && maxMoveDist <= touchSlopPx
                && (ev.getEventTime() - downTime) < LONG_PRESS_MS;

        mode = MODE_NONE;
        speedMode = false;   // 배속은 확정값이 그대로 유지됨(부스트와 달리 복원 안 함)

        if (isTap) {
            handleTap(ev.getX());
        }
    }

    private PlayerState tapTarget;
    private void handleTap(float x) {
        long now = System.currentTimeMillis();
        if (singleTapPending && mpv.accepts(tapTarget) && (now - lastTapUpTime) <= DOUBLE_TAP_WINDOW_MS) {
            // 더블탭 확정
            handler.removeCallbacks(singleTapRunnable);
            singleTapPending = false;
            handleDoubleTap(pendingTapX);
        } else {
            singleTapPending = true;
            tapTarget=mpv.getState();
            lastTapUpTime = now;
            pendingTapX = x;
            handler.removeCallbacks(singleTapRunnable);
            handler.postDelayed(singleTapRunnable, DOUBLE_TAP_WINDOW_MS);
            // onSingleTapConfirmed 방식: 300ms 뒤 두 번째 탭 없으면 단일탭 확정
            handler.postDelayed(new Runnable() {
                @Override public void run() { singleTapPending = false; }
            }, DOUBLE_TAP_WINDOW_MS);
        }
    }

    private void handleDoubleTap(float x) {
        float frac = x / screenW;
        // 좌/우 존이 꺼져 있으면(설정) 위치와 무관하게 중앙 동작(재생 토글)만 — ±시크 존 비활성.
        if (doubleTapZoneEnabled && frac < 0.35f) {
            accumulateSeekTap(-1);
        } else if (doubleTapZoneEnabled && frac > 0.65f) {
            accumulateSeekTap(1);
        } else {
            // 중앙 = 재생 토글, 누적 리셋
            handler.removeCallbacks(accumResetRunnable);
            accumSide = 0;
            accumSecs = 0;
            mpv.togglePause();
            if (listener != null) {
                boolean nowPaused = !mpv.getState().paused; // togglePause 직후 목표 상태 근사
                listener.onOsd(nowPaused ? "❚❚" : "▶", 600);
            }
        }
    }

    private void accumulateSeekTap(int dir) {
        if (accumSide == dir) {
            accumSecs += seekJumpSec;
        } else {
            accumSide = dir;
            accumSecs = seekJumpSec;
        }
        mpv.seekRelative(dir * seekJumpSec);
        String sign = dir > 0 ? "+" : "-";
        if (listener != null) listener.onOsd(sign + accumSecs + "s", 750);
        handler.removeCallbacks(accumResetRunnable);
        handler.postDelayed(accumResetRunnable, ACCUM_RESET_MS);
    }

    private void fireLongPress() {
        // 재생 중일 때만, 단일 포인터, 아직 드래그 미암, 잠금 아님
        if (locked || gestureWasDrag || mode != MODE_NONE) return;
        if (mpv.getState().paused) return;
        boostSavedSpeed = mpv.getSpeed();
        boostActive = true;
        mpv.setSpeedRaw(BOOST_SPEED);
        if (listener != null) listener.onOsd("2.0x ▶▶", 60000);
    }

    private void onCancel() {
        cancelLongPress();
        boolean wasSeek = mode == MODE_SEEK;
        if (boostActive) {
            mpv.setSpeedRaw(boostSavedSpeed);
            boostActive = false;
        }
        if (seekPausedByUs && mpv.accepts(seekTrack)) {
            // 적대 L2 O205(F5-04/F03): 착신이 곧 시스템 CANCEL 트리거 — 포커스 게이트 통과 필수.
            mpv.resumeInternal();
            seekPausedByUs = false;
        }
        if (wasSeek && listener != null) listener.onSeekGestureActive(false);
        mode = MODE_NONE;
        speedMode = false;
    }

    private void cancelLongPress() {
        handler.removeCallbacks(longPressRunnable);
    }

    // --- 자막 조정 모드 처리 (U4) ---
    // 모드 진입 상태에서는 기존 시크/볼륨/밝기/줌 로직을 전부 우회한다 → 오인식 제로, 정상 재생 무회귀.
    //  가로 축잠금 = sub-seek(대사 단위) · 세로 = sub-pos(직접조작) · 핀치 = sub-scale · 탭 = 모드 종료.
    private boolean handleSubtitle(MotionEvent ev) {
        if (subDragMode == SUB_SCALE) {
            scaleDetector.onTouchEvent(ev);
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downTime = ev.getEventTime();
                downX = prevX = ev.getX();
                downY = ev.getY();
                maxMoveDist = 0f;
                subDragMode = SUB_NONE;
                subGestureWasDrag = false;
                subSeekAccumDp = 0;
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (ev.getPointerCount() == 2 && subDragMode != SUB_SEEK && subDragMode != SUB_POS) {
                    subDragMode = SUB_SCALE;
                    subGestureWasDrag = true;
                    subScaleStart = mpv.getSubScale()/mpv.subFactor();
                    pinchCumulativeScale = 1.0;
                    scaleDetector.onTouchEvent(ev);
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (subDragMode == SUB_SCALE) return true; // scaleDetector가 처리
                float x = ev.getX();
                float y = ev.getY();
                float dx = x - downX;
                float dy = y - downY;
                maxMoveDist = Math.max(maxMoveDist, Math.max(Math.abs(dx), Math.abs(dy)));
                if (subDragMode == SUB_NONE) {
                    if (Math.abs(dx) > touchSlopPx && Math.abs(dx) >= Math.abs(dy)) {
                        subDragMode = SUB_SEEK;
                        subGestureWasDrag = true;
                        prevX = downX;
                    } else if (Math.abs(dy) > VERT_THRESHOLD_DP * density && Math.abs(dy) > Math.abs(dx)) {
                        subDragMode = SUB_POS;
                        subGestureWasDrag = true;
                        subPosStart = Prefs.subPosition(activity);
                    }
                }
                if (subDragMode == SUB_SEEK) {
                    handleSubSeek(x);
                } else if (subDragMode == SUB_POS) {
                    double delta = (y - downY) / screenH * 150.0; // 손가락 방향 = 자막 이동 방향(직접조작)
                    double pos = clamp(subPosStart + delta, 0, 150);
                    mpv.setSubPos(pos);
                    if (listener != null) {
                        listener.onOsd(activity.getString(
                                R.string.osd_subtitle_pos, Math.round(pos)), 600);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            case MotionEvent.ACTION_UP: {
                boolean isTap = !subGestureWasDrag
                        && maxMoveDist <= touchSlopPx
                        && (ev.getEventTime() - downTime) < LONG_PRESS_MS;
                subDragMode = SUB_NONE;
                if (isTap && listener != null) {
                    listener.onSubtitleModeExit();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                subDragMode = SUB_NONE;
                return true;
            default:
                return true;
        }
    }

    private void handleSubSeek(float x) {
        double moveDp = (x - prevX) / density;
        subSeekAccumDp += moveDp;
        while (Math.abs(subSeekAccumDp) >= SUB_SEEK_STEP_DP) {
            int dir = subSeekAccumDp >= 0 ? 1 : -1;
            mpv.subSeek(dir);
            if (listener != null) {
                listener.onOsd(activity.getString(
                        dir > 0 ? R.string.osd_subtitle_next : R.string.osd_subtitle_prev), 700);
            }
            subSeekAccumDp -= dir * SUB_SEEK_STEP_DP;
        }
        prevX = x;
    }

    // --- 2지 배속 헬퍼 ---

    /** 두 포인터가 같은 세로 방향으로 움직였는가(핀치=반대방향 배제). */
    private boolean sameVertDir(MotionEvent ev) {
        if (ev.getPointerCount() < 2) return false;
        float dy0 = ev.getY(0) - p0StartY;
        float dy1 = ev.getY(1) - p1StartY;
        float min = 4f * density;
        return (dy0 > min && dy1 > min) || (dy0 < -min && dy1 < -min);
    }

    /** 초점 세로 이동 → 배속 환산·적용(위로 = 빠르게). 24dp당 ±0.1x, 0.05 단위 스냅, 0.25~4.0. */
    private void applySpeed(float fy) {
        double dyDp = (panFocusStartY - fy) / density;      // 위로 이동 = 양수 = 가속
        double delta = (dyDp / SPEED_STEP_DP) * 0.1;
        double raw = speedStart + delta;
        double snapped = clamp(Math.round(raw * 20.0) / 20.0, SPEED_MIN, SPEED_MAX);
        if (snapped != lastSpeedApplied) {
            mpv.setSpeedRaw(snapped);
            lastSpeedApplied = snapped;
        }
        if (listener != null) listener.onOsd(fmtSpeed(snapped), 600);
    }

    /** 1.70→"1.7x", 1.75→"1.75x", 2.00→"2x" — 불필요한 0 제거. */
    private static String fmtSpeed(double v) {
        String s = String.format(Locale.US, "%.2f", v);
        if (s.indexOf('.') >= 0) {
            int end = s.length();
            while (end > 0 && s.charAt(end - 1) == '0') end--;
            if (end > 0 && s.charAt(end - 1) == '.') end--;
            s = s.substring(0, end);
        }
        return s + "x";
    }

    // --- Kids Lock 해제 시퀀스 ---

    /** 다운 좌표가 어느 모서리(20% 사각)인지 — 없으면 KIDS_CORNER_NONE. */
    private int kidsCornerAt(float x, float y) {
        boolean left = x < screenW * KIDS_CORNER_FRACTION;
        boolean right = x > screenW * (1f - KIDS_CORNER_FRACTION);
        boolean top = y < screenH * KIDS_CORNER_FRACTION;
        boolean bottom = y > screenH * (1f - KIDS_CORNER_FRACTION);
        if (left && top) return KIDS_CORNER_TL;
        if (right && top) return KIDS_CORNER_TR;
        if (right && bottom) return KIDS_CORNER_BR;
        if (left && bottom) return KIDS_CORNER_BL;
        return KIDS_CORNER_NONE;
    }

    /**
     * Kids Lock 중 터치 처리. 4모서리를 시계방향(TL→TR→BR→BL, 임의 시작) 순서로 연속 터치 시 해제.
     * 모서리가 아니거나 순서가 틀리면 시퀀스를 리셋하고 힌트 OSD를 재표시(실수 진입 구제).
     * 연속 터치 간 5초 초과 시에도 리셋 후 이 터치를 새 시작으로 삼는다.
     */
    private void handleKidsLockTouch(float x, float y) {
        int corner = kidsCornerAt(x, y);
        long now = System.currentTimeMillis();
        boolean timedOut = kidsCount > 0 && (now - kidsLastTouchTime) > KIDS_CORNER_TIMEOUT_MS;
        kidsLastTouchTime = now;

        if (corner == KIDS_CORNER_NONE) {
            // 모서리 밖 터치 → 리셋 + 힌트 재표시(1회)
            kidsCount = 0;
            kidsExpectedNext = KIDS_CORNER_NONE;
            if (listener != null) {
                listener.onOsd(activity.getString(R.string.osd_kids_lock_hint), KIDS_HINT_MS);
            }
            return;
        }

        if (kidsCount == 0 || timedOut || corner != kidsExpectedNext) {
            // 새 시작(또는 틀린 순서 → 이 모서리를 새 시작으로 재해석)
            kidsCount = 1;
            kidsExpectedNext = (corner + 1) % 4;   // 시계방향 다음
        } else {
            kidsCount++;
            kidsExpectedNext = (kidsExpectedNext + 1) % 4;
        }

        if (kidsCount >= 4) {
            kidsLocked = false;
            kidsCount = 0;
            kidsExpectedNext = KIDS_CORNER_NONE;
            if (listener != null) {
                listener.onKidsLockChanged(false);
                listener.onOsd(activity.getString(R.string.osd_kids_lock_released), 900);
            }
        } else if (listener != null) {
            listener.onOsd(activity.getString(
                    R.string.osd_kids_lock_progress, kidsCount), 900);
        }
    }

    private final class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            if (subtitleMode) {
                pinchCumulativeScale *= detector.getScaleFactor();
                if (pinchCumulativeScale <= 0) return true;
                double sc = clamp(subScaleStart * pinchCumulativeScale, 0.2, 8.0);
                mpv.setSubScale(sc);
                if (listener != null) {
                    listener.onOsd(activity.getString(R.string.osd_subtitle_scale, sc), 600);
                }
                return true;
            }
            if (speedMode) return true;   // 배속 확정 시 줌 억제(모드 고정)
            pinchCumulativeScale *= detector.getScaleFactor();
            if (pinchCumulativeScale <= 0) return true;
            // 미줌 상태에서 미세 스케일 흔들림은 무시 — 순수 세로 스와이프가 줌을 드리프트시키지 않게.
            if (!zoomedAtStart && Math.abs(pinchCumulativeScale - 1.0) < SCALE_ARM) return true;
            double zoom = clamp(pinchStartZoom + log2(pinchCumulativeScale), ZOOM_MIN, ZOOM_MAX);
            videoZoom = zoom;
            mpv.setVideoZoom(zoom);
            if (listener != null) {
                listener.onOsd(activity.getString(R.string.osd_zoom, zoom), 600);
            }
            return true;
        }
    }

    private static double log2(double v) {
        return Math.log(v) / Math.log(2.0);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static String formatTime(double seconds) {
        return LibraryRules.time(seconds);
    }
}
