package dev.abner.allplay;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;

/**
 * 오디오 포커스 관리 (VLC VLCAudioFocusHelper 이식 — 팟캐스트/Amazon 분기 제거).
 * 전부 프레임워크 API (AudioFocusRequest는 API26+, minSdk26이라 compat 불필요).
 * 적대 L2 O205/O5: 소유자를 PlaybackService(오디오 전용)에서 MpvController 싱글턴(공통)으로 이관.
 *
 * 계약(§1.5):
 *  - LOSS           → focusBlocked + pause + 포커스 반납 (재획득은 사용자 재개 경로가 담당)
 *  - LOSS_TRANSIENT → focusBlocked + pause + wasPlaying 기록 (GAIN 시 재개)
 *  - CAN_DUCK       → mpv 앱 볼륨 1/3 (원값 저장) — F5-07/F06: 시스템 STREAM_MUSIC 조작은
 *                     사용자 볼륨을 되돌리고 저볼륨(2/3=0)에서 완전 mute를 냈다. 제스처 볼륨은
 *                     STREAM_MUSIC, duck은 mpv volume(0~100)으로 직교 분리 — 간섭 없음.
 *  - GAIN           → focusBlocked 해제 + 덕 복원 + (TRANSIENT였고 wasPlaying이면) 재개
 */
public class AudioFocusHelper {

    private final AudioManager audioManager;
    private final MpvController controller;
    private long requestId;

    private AudioFocusRequest focusRequest;
    private boolean hasFocus = false;

    // TRANSIENT 손실 직전에 재생 중이었는지 — GAIN 시 재개 판단용
    private boolean wasPlayingBeforeLoss = false;

    // 덕 상태 및 복원용 원래 mpv 앱 볼륨(0~100)
    private boolean ducked = false;
    private int volumeBeforeDuck = -1;

    public AudioFocusHelper(Context ctx, MpvController controller) {
        this.audioManager = (AudioManager) ctx.getApplicationContext()
                .getSystemService(Context.AUDIO_SERVICE);
        this.controller = controller;
    }

    void cancelResume() { wasPlayingBeforeLoss = false; }

    public boolean requestFocus() {
        if (audioManager == null) {
            return false;
        }
        if (hasFocus) return true;
        if (focusRequest != null) abandonFocus();
        long id = ++requestId;
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(change -> {
                    if (requestId == id && controller.isReady()) handleFocusChange(change);
                })
                .setWillPauseWhenDucked(false)
                .build();
        int result = audioManager.requestAudioFocus(focusRequest);
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!hasFocus) abandonFocus();
        return hasFocus;
    }

    /** 종료 시 호출 — 포커스 반납 + 덕 복원. */
    public void abandonFocus() {
        requestId++;
        cancelResume();
        if (audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
        focusRequest = null;
        restoreDuck();
        hasFocus = false;
    }

    private void handleFocusChange(int focusChange) {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_LOSS:
                // 영구 손실 — 내부 재개 차단 + pause + 반납. 재획득·차단 해제는 사용자
                // 재개(resumeByUser)가 담당 — GAIN 콜백은 반납 후 오지 않는다.
                controller.setFocusBlocked(true);
                controller.setPaused(true);
                wasPlayingBeforeLoss = false;
                abandonFocus();
                break;

            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                // 일시 손실 — 재개 대비 wasPlaying 기록 후 pause. 차단 해제는 GAIN.
                controller.setFocusBlocked(true);
                if (hasFocus) wasPlayingBeforeLoss = controller.wantsPlayback();
                hasFocus = false;
                controller.pauseTemporarily();
                break;

            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                duck();
                break;

            case AudioManager.AUDIOFOCUS_GAIN:
                controller.setFocusBlocked(false);
                restoreDuck();
                hasFocus = true;
                if (wasPlayingBeforeLoss) controller.resumeInternal();
                cancelResume();
                break;

            default:
                break;
        }
    }

    private void duck() {
        if (ducked) {
            return;
        }
        // F5-07/F06: mpv 앱 볼륨만 낮춘다 — 시스템 볼륨 불변(사용자 변경 미간섭),
        // 0~100 스케일이라 저볼륨 정수 절단 mute도 실질 소멸.
        volumeBeforeDuck = controller.getVolume();
        // GA-307(P2 편승): 저볼륨 정수 절단으로 0 mute 되지 않게 하한 1.
        controller.setVolume(Math.max(1, volumeBeforeDuck / 3));
        ducked = true;
    }

    private void restoreDuck() {
        if (!ducked) {
            return;
        }
        if (volumeBeforeDuck >= 0) {
            controller.setVolume(volumeBeforeDuck);
        }
        ducked = false;
        volumeBeforeDuck = -1;
    }
}
