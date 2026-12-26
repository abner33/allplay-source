package dev.abner.allplay;

public class PlayerState {
    public double timePos;
    public double duration;
    public double speed = 1.0;
    public boolean paused;
    public boolean pausedForCache;
    public boolean eofReached;
    public String mediaTitle;

    // hwdec 실제 상태 (D1) — observeProperty("hwdec-current", STRING)로 갱신.
    // hwdecCurrent: mpv가 실제 선택한 디코더("mediacodec"/"mediacodec-copy"/"no"/null).
    // hwdecActive: 빈값·null·"no"가 아니면 HW 가속 활성.
    public String hwdecCurrent;
    public boolean hwdecActive;

    // 오디오 모드 (트랙 B) — FILE_LOADED 시 트랙 실측으로 판별 (파일명 아님)
    public boolean audioOnly;   // 순수 오디오 OR 커버 내장 오디오
    public boolean hasCover;    // albumart 비디오 트랙 존재 (placeholder 분기용)
    public String artist;
    public String album;

    // 이어보기(백로그 1): FILE_LOADED 이벤트로 배달되는 단발 신호. 이 스냅샷 1개에서만 true —
    // MainActivity가 "새 파일이 방금 로드됐다"를 결정적으로 감지해 저장 위치로 seek할 시점 신호.
    // property-change 틱(time-pos 등)에서는 항상 false.
    public boolean fileLoaded;
    boolean restoredLoad;
    boolean idle;
    int inserted;
    public boolean reclassified;
    public Integer playbackError; // String resource ID, resolved when the banner is shown.
    long engine, attempt, entry, sequence, batch;
    int event, endReason = -1;
    boolean seekable, readError;
    String resumeKey;
    String fingerprint;
    MediaItem item;
    NativeCore.Source source;
    double resumedAt;

    // 플레이리스트(백로그 5) — observeProperty(INT64)로 갱신.
    // playlistPos: 현재 트랙 0-based 인덱스(미선택 시 mpv가 -1). playlistCount: 총 트랙 수.
    // count>=2 여부가 "플레이리스트 모드" 게이트 — 스와이프/알림 next·prev/제목표기의 분기 기준.
    public int playlistPos = -1;
    public int playlistCount;
}
