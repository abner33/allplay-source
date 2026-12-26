package dev.abner.allplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * 오디오 백그라운드 재생 서비스 (트랙 A).
 *
 * 전부 프레임워크 API — androidx/서포트 라이브러리 없음 (무Gradle 빌드 유지).
 * MediaSession(API21+)·Notification.MediaStyle(API21+)·NotificationChannel(API26+)·
 * AudioFocusRequest(API26+)·3인자 startForeground(API29+). minSdk26.
 *
 * 소유: MediaSession, MediaStyle 알림, 부분 WakeLock.
 * 적대 L2 O205/O5: AudioFocusHelper·NOISY 리시버 소유권은 MpvController(싱글턴)로 이관 —
 * 서비스는 오디오 전용이라 비디오 전 구간이 포커스 미보유였고, doRelease가 포커스를 반납한 채
 * mpv가 계속 소리를 내는 상태를 만들었다. 서비스는 알림·세션·WakeLock·이어보기 저장만 담당.
 * MpvController 싱글턴을 참조(구독)하되 새로 만들지 않음 — 파괴 소유권만 STOP 경로에서 행사.
 *
 * 상태전이(§5.5 격추2):
 *  - STOP(알림 스와이프/명시)     → 세션 release·controller.destroy()·stopSelf
 *  - EOF / 일시정지               → stopForeground(DETACH)+notify (알림 유지·스와이프 가능)
 *  - 포커스 LOSS                  → AudioFocusHelper(컨트롤러 소유)가 pause → onState에서 DETACH 처리
 *  - 재생                          → startForeground(3인자) 승격 + WakeLock
 */
public class PlaybackService extends Service {

    private static final String TAG = "allplay.svc";

    private static final String CHANNEL_ID = "allplay_playback";
    private static final int NOTIF_ID = 1;

    // 알림/미디어버튼 → 서비스로 보내는 명시 인텐트 액션
    public static final String ACTION_ALLPLAY_PREV = "PREV";
    public static final String ACTION_ALLPLAY_PLAYPAUSE = "PLAYPAUSE";
    public static final String ACTION_ALLPLAY_NEXT = "NEXT";
    public static final String ACTION_ALLPLAY_STOP = "STOP";
    /** FGS·세션만 종료하고 공유 mpv는 유지(비디오 모드 전환용). */
    public static final String ACTION_ALLPLAY_RELEASE = "RELEASE";

    private static PlaybackService active;
    private long target;
    private static long starting;
    private int lastStartId;

    static void retarget(MpvController owner) {
        if (active != null && active.controller == owner) {
            PlaybackService service = active;
            service.cleanup(false);
            service.initSession(owner);
        }
    }

    private boolean current(long id) {
        return active == this && !cleanedUp && target == id && controller != null
                && controller.isReady() && controller.serviceId == id;
    }

    private static Intent intent(Context ctx, long id, String action) {
        return new Intent(ctx, PlaybackService.class).setAction(action==null?null:ctx.getPackageName()+"."+action)
                .setData(android.net.Uri.parse("allplay-session://" + id))
                .putExtra("session", id);
    }

    private MpvController controller;
    private MpvController.StateListener stateListener;
    private MediaSession session;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;

    // 마지막으로 반영한 재생 상태 — 전이 시에만 foreground/wakelock 토글
    private boolean lastPlaying = false;
    private boolean cleanedUp = false;
    // 적대 L1 F5-09: 상태 틱(초당 ~4회)마다 알림 rebuild+notify·setMetadata를 발행하면 Binder IPC
    // 낭비 + 알림 rate-limit로 정작 필요한 갱신이 드롭될 수 있다. 표시 내용이 바뀔 때만 발행하는
    // 서명 캐시(알림: 제목|재생중|목록여부, 메타: 제목|길이|아티스트). 잠금화면 진행은 setPlaybackState 담당.
    private PlaybackState published;
    private long publishedAttempt;
    private double publishedSpeed;
    private String lastNotifSig;
    private String lastMetaSig;
    // === 트랙 B 호출용 헬퍼 ===
    static boolean ready(MpvController owner){
        return active!=null && active.current(owner.serviceId);
    }
    public static boolean isRunning() {
        return active != null || starting != 0;
    }

    public static void start(Context ctx) {
        MpvController owner = MpvController.peek();
        if(owner==null || ready(owner) || starting!=0 && starting==owner.serviceId)return;
        owner.serviceId = android.os.SystemClock.elapsedRealtimeNanos();
        starting = owner.serviceId;
        long id=starting;
        Intent i = intent(ctx,id,null);
        try {
            ctx.startForegroundService(i);
        } catch (IllegalStateException | SecurityException e) {
            if(starting==id)starting=0;
            // 적대 L2 O201 최후 방어: API31+ 백그라운드 FGS 기동 제한 —
            // 크래시 대신 로그. GA-302: 기동 실패 시 알림 없는 고아 재생을 거부하고 pause.
            Log.w(TAG, "Background foreground service start rejected: "+e.getClass().getSimpleName());
            MpvController c = MpvController.peek();
            if (c != null && c.serviceId==id) c.setPaused(true);
        }
    }

    public static void stopService(Context ctx) {
        MpvController c = MpvController.peek();
        if (c == null) return;
        if (active != null && active.current(c.serviceId)) active.doStop();
        else c.destroy();
    }

    /** 알림/세션만 내리고 mpv는 유지 — 오디오→비디오 전환·비디오 백그라운드 차단용. */
    public static void releaseService(Context ctx) {
        MpvController c = MpvController.peek();
        if (c != null && active != null && active.current(c.serviceId)) active.doRelease();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        createChannel();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "allplay:playback");
            wakeLock.setReferenceCounted(false);
        }

    }

    /**
     * 세션·컨트롤러 구독·포커스·NOISY 리시버 초기화. onCreate와, cleanup 후 살아남은 인스턴스의
     * 재기동(적대 L1 O3) 공용 — doRelease()의 stopSelf()는 새 start 요청이 오면 취소되고 같은
     * 인스턴스에 onStartCommand만 배달되므로(onCreate 미호출), cleanedUp 인스턴스를 여기서 되살린다.
     */
    private void initSession(MpvController owner) {
        controller = owner;
        target = owner.serviceId;
        active = this;
        cleanedUp = false;
        if(NativeCore.DIAGNOSTICS)Log.i(TAG, "session=" + target + " engine=" + owner.generation);

        // MediaSession — 활성 세션이 미디어 버튼을 자동 수신(setActive). 별도 리시버 생략(개인용).
        session = new MediaSession(this, "allplay");
        session.setCallback(new SessionCallback());
        session.setActive(true);

        long id = target;
        stateListener = s -> { if (current(id)) onPlayerState(s); };
        controller.addStateListener(stateListener);
        controller.resumePrepared();
        onPlayerState(controller.getState());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId=startId;
        long id = intent == null ? 0 : intent.getLongExtra("session", 0);
        String action=intent==null?null:intent.getAction();
        boolean start=intent!=null && action==null;
        if(start){
            if(starting==id)starting=0;
            // Meet the foreground deadline before validating even a stale start.
            if(!promote(id,startId,buildMinimalNotification()))return START_NOT_STICKY;
        }
        MpvController owner = MpvController.peek();
        if(owner==null || owner.serviceId!=id || intent==null){
            if(active!=this){
                if(start)stopForeground(STOP_FOREGROUND_REMOVE);
                notificationManager.cancel(NOTIF_ID);
                stopSelfResult(startId);
            }else if(start){
                lastNotifSig=null;
                onPlayerState(controller.getState());
            }
            return START_NOT_STICKY;
        }
        if(action!=null){
            String prefix=getPackageName()+".";
            if(!action.startsWith(prefix))return START_NOT_STICKY;
            action=action.substring(prefix.length());
        }
        if (action == null) {
            if (!owner.preparingAudio && !owner.getState().audioOnly) {
                if(active==this)doRelease();
                else {stopForeground(STOP_FOREGROUND_REMOVE); stopSelfResult(startId);}
                return START_NOT_STICKY;
            }
            if (!current(id)) {
                if (session != null) cleanup(false);
                initSession(owner);
            }else{
                lastNotifSig=null;
                onPlayerState(owner.getState());
            }
        } else if (!current(id)) {
            // A STOP queued before RELEASE may retire that exact target, once.
            if (ACTION_ALLPLAY_STOP.equals(action)) owner.destroy();
            if(active!=this){notificationManager.cancel(NOTIF_ID);stopSelfResult(startId);}
        } else {
            switch (action) {
                // 재생 조작 3종은 controller null 가드(F5-203: peek 기반이라 엔진 부재 창 존재).
                case ACTION_ALLPLAY_PREV:
                    if (controller == null) break;
                    if (controller.playlistCount() >= 2) controller.playlistPrev();
                    else controller.seekRelative(-10);
                    break;
                case ACTION_ALLPLAY_NEXT:
                    if (controller == null) break;
                    if (controller.playlistCount() >= 2) controller.playlistNext();
                    else controller.seekRelative(+10);
                    break;
                case ACTION_ALLPLAY_PLAYPAUSE:
                    if (controller != null) controller.togglePause();
                    break;
                case ACTION_ALLPLAY_STOP:
                    doStop();
                    break;
                case ACTION_ALLPLAY_RELEASE:
                    doRelease();
                    break;
                default:
                    break;
            }
        }
        return START_NOT_STICKY;
    }

    // === 상태 반영 ===

    private void onPlayerState(PlayerState s) {
        if (session == null) {
            return; // 정리 중
        }
        // F07/F01: 비디오 확정 시 뮤직 FGS·세션 자가 종료.
        // 적대 L1 O4: 파괴적 액션은 FILE_LOADED 스냅샷으로만 게이트 — 종전엔 모든 상태 틱(초당 ~4회)이
        // 검사해, 과도기 stale audioOnly=false 한 틱만으로 서비스가 즉사(FGS·세션·포커스 상실)했다.
        if(controller.preparingAudio)return;
        if ((s.fileLoaded || s.restoredLoad || s.reclassified) && !s.audioOnly) {
            doRelease();
            return;
        }
        boolean playing = !s.idle && !s.paused && !s.eofReached;

        // PlaybackState 발행 (모든 스크러버/잠금화면의 정본)
        long positionMs = (long) (s.timePos * 1000);
        // 버퍼링 중에도 알림과 WakeLock은 재생 상태를 유지하고 세션의 시계만 멈춘다.
        int pbState = !playing ? PlaybackState.STATE_PAUSED
                : s.pausedForCache ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PLAYING;
        float playbackSpeed = pbState == PlaybackState.STATE_PLAYING ? (float) s.speed : 0f;
        long actions = PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | (s.seekable ? PlaybackState.ACTION_SEEK_TO : 0)
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_STOP;
        long now = android.os.SystemClock.elapsedRealtime();
        long expected = published == null ? 0 : published.getPosition()
                + Math.round((now - published.getLastPositionUpdateTime()) * (double) published.getPlaybackSpeed());
        if (published == null || published.getState() != pbState || published.getActions() != actions
                || publishedSpeed != s.speed || publishedAttempt != s.attempt || s.event == 21
                || Math.abs(positionMs - expected) > 1000) {
            published = new PlaybackState.Builder()
                    .setActions(actions)
                    .addCustomAction(ACTION_ALLPLAY_STOP, getString(R.string.notif_stop), R.drawable.ic_stop)
                    .setState(pbState, positionMs, playbackSpeed, now)
                    .build();
            publishedAttempt = s.attempt;
            publishedSpeed = s.speed;
            session.setPlaybackState(published);
        }

        // MediaMetadata 발행 (잠금화면 정본) — F5-09: 제목/길이/아티스트 변화 시에만.
        String artSig=s.attempt+"|"+(controller.cover(s)!=null);
        String metaSig = s.mediaTitle + "|" + (long) s.duration + "|" + s.artist+"|"+s.album+"|"+artSig;
        if (!metaSig.equals(lastMetaSig)) {
            session.setMetadata(buildMetadata(s));
            lastMetaSig = metaSig;
        }

        // 알림 표시 내용 서명(F5-09) — 제목·재생중·목록 여부만 알림 외관을 바꾼다.
        String notifSig = artSig+"|"+s.mediaTitle + "|" + playing + "|" + (s.playlistCount >= 2);

        // foreground / WakeLock 전이 (재생↔일시정지 전환 시에만)
        if (lastNotifSig == null || playing != lastPlaying) {
            if (playing) {
                if(!promote(target,lastStartId,buildNotification()))return;
                acquireWakeLock();
            } else {
                releaseWakeLock();
                stopForeground(STOP_FOREGROUND_DETACH);
                notificationManager.notify(NOTIF_ID, buildNotification());
                // A queued startForeground during retarget can overwrite the idle card.
                // REMOVE fires its STOP delete intent on Samsung. Repair only a stale card.
                if (s.idle) {
                    long id = target;
                    controller.mainHandler.postDelayed(() -> {
                        if (!current(id) || !controller.getState().idle) return;
                        for (android.service.notification.StatusBarNotification n : notificationManager.getActiveNotifications()) {
                            if (n.getId() == NOTIF_ID && (n.getNotification().flags & Notification.FLAG_ONGOING_EVENT) != 0) {
                                notificationManager.notify(NOTIF_ID, buildNotification());
                            }
                        }
                    }, 300);
                }
            }
            lastPlaying = playing;
            lastNotifSig = notifSig;
        } else if (!notifSig.equals(lastNotifSig)) {
            // 같은 상태 내 표시 내용 변경(제목/목록) — 이때만 알림 리프레시(F5-09: 매 틱 notify 제거)
            notificationManager.notify(NOTIF_ID, buildNotification());
            lastNotifSig = notifSig;
        }
    }

    // === MediaSession 콜백 ===

    private final class SessionCallback extends MediaSession.Callback {
        private final long id = target;
        // 상태가 역전된다(paused인데 PAUSE 재수신 → 재생 시작). 명령 의미대로 멱등 처리하고,
        // play는 resumeByUser로 포커스 재요청까지 탄다. 알림 PLAYPAUSE 버튼만 진짜 토글 유지.
        @Override
        public void onPlay() {
            if (current(id)) controller.resumeByUser();
        }

        @Override
        public void onPause() {
            if (current(id)) controller.setPaused(true);
        }

        @Override
        public void onSkipToNext() {
            if (!current(id)) return;
            if (controller.playlistCount() >= 2) controller.playlistNext();
            else controller.seekRelative(+10);
        }

        @Override
        public void onSkipToPrevious() {
            if (!current(id)) return;
            if (controller.playlistCount() >= 2) controller.playlistPrev();
            else controller.seekRelative(-10);
        }

        @Override
        public void onSeekTo(long pos) {
            if (current(id)) controller.seekAbsolute(pos / 1000.0);
        }

        @Override
        public void onCustomAction(String action, android.os.Bundle extras) {
            if (ACTION_ALLPLAY_STOP.equals(action)) onStop();
        }

        @Override
        public void onStop() {
            if (current(id)) doStop();
        }
    }

    // === STOP 경로 (격추2 상태전이) — 이중 호출 안전 ===

    private void doStop() {
        cleanup(true);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelfResult(lastStartId);
    }

    /** mpv 유지한 채 FGS만 종료(비디오는 백그라운드 재생·알림 없음). */
    private void doRelease() {
        // Retire audio notification intents on video handoff. A racing STOP still owns
        // the same audio session when RELEASE arrives before it.
        if (current(target) && !controller.getState().audioOnly)
            controller.serviceId = android.os.SystemClock.elapsedRealtimeNanos();
        cleanup(false);
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (notificationManager != null) {
            notificationManager.cancel(NOTIF_ID);
        }
        stopSelfResult(lastStartId);
    }

    /**
     * @param destroyController STOP 경로에서만 true — mpv 파괴 소유권 행사.
     *                          onDestroy(시스템 강제 종료)에서도 안전 정리를 위해 호출됨.
     */
    private void cleanup(boolean destroyController) {
        if (cleanedUp) return;
        cleanedUp = true;

        if (controller != null && stateListener != null) {
            controller.removeStateListener(stateListener);
        }
        releaseWakeLock();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        // 적대 L2 O202/F5-202/S204: 정리했으면 전이 캐시도 무효 — 같은 인스턴스 재기동(initSession)
        // 후 첫 상태 틱이 반드시 전이로 판정돼 FGS 재승격 + WakeLock 재획득을 밟는다.
        // (미리셋 시 lastPlaying=true 잔류 → 재기동 후 WakeLock 영구 미획득 → Doze에서 재생 끊김)
        lastPlaying = false;
        published = null;
        lastNotifSig = null;
        lastMetaSig = null;
        if (active == this) active = null;
        if (destroyController && controller != null) {
            controller.destroy();
        }
    }

    @Override
    public void onDestroy() {
        // FAIL1: idle-stop 등에서 mpv 싱글턴은 파괴하지 않는다(고아 Activity 크래시 방지).
        // GA-302: FGS 소멸 후 음악만 남는 고아 재생 거부. 비디오 RELEASE(audioOnly=false)는
        if (current(target) && controller.getState().audioOnly
                && !controller.getState().paused) {
            controller.setPaused(true);
        }
        cleanup(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null; // 시작형 서비스 — 바인딩 없음
    }

    // === 알림 / 채널 / 메타데이터 ===

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        channel.setShowBadge(false);
        notificationManager.createNotificationChannel(channel);
    }

    /**
     * 세션 불필요 최소 알림(FAIL2) — onCreate 최상단 startForeground 승격 전용. MediaStyle·액션 없이
     * 채널+아이콘+제목만. 첫 상태 콜백이 buildNotification()의 완전한 MediaStyle 알림으로 교체한다.
     */
    private Notification buildMinimalNotification() {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle(getString(R.string.app_name))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build();
    }

    private Notification buildNotification() {
        PlayerState s = controller.getState();
        boolean playing = !s.idle && !s.paused && !s.eofReached;
        // 플레이리스트(백로그 5): 2개 이상이면 액션 라벨을 트랙 이동으로 표기(아이콘은 기존 재사용 — 신규 리소스 없이 최소).
        boolean isList = s.playlistCount >= 2;

        Notification.Action prev = new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_seek_back_10),
                isList ? getString(R.string.notif_prev_track) : "-10s",
                servicePendingIntent(ACTION_ALLPLAY_PREV)).build();
        Notification.Action playPause = new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this,
                        playing ? R.drawable.ic_pause : R.drawable.ic_play),
                playing ? getString(R.string.notif_pause) : getString(R.string.notif_play),
                servicePendingIntent(ACTION_ALLPLAY_PLAYPAUSE)).build();
        Notification.Action next = new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_seek_fwd_10),
                isList ? getString(R.string.notif_next_track) : "+10s",
                servicePendingIntent(ACTION_ALLPLAY_NEXT)).build();

        Notification.Action stop = new Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                getString(R.string.notif_stop), servicePendingIntent(ACTION_ALLPLAY_STOP)).build();

        Notification.MediaStyle style = new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2);

        String title = s.mediaTitle != null ? s.mediaTitle : "allplay";

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setStyle(style)
                .setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle(title)
                .setContentIntent(activityPendingIntent())
                .setDeleteIntent(servicePendingIntent(ACTION_ALLPLAY_STOP))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .addAction(prev)
                .addAction(playPause)
                .addAction(next)
                .addAction(stop);
        android.graphics.Bitmap art=controller.cover(s);
        if(art!=null)b.setLargeIcon(art);

        return b.build();
    }

    private MediaMetadata buildMetadata(PlayerState s) {
        MediaMetadata.Builder b = new MediaMetadata.Builder();
        android.graphics.Bitmap art=controller.cover(s);
        if(art!=null)b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART,art);
        b.putString(MediaMetadata.METADATA_KEY_TITLE, s.mediaTitle);
        // artist/album 필드는 트랙 B가 PlayerState에 추가 중 — 없으면 null 허용(방어).
        // 트랙 B 완료 전까지 이 두 줄이 컴파일을 깨뜨릴 수 있음(선언된 트랙B 의존).
        b.putString(MediaMetadata.METADATA_KEY_ARTIST, s.artist);
        b.putString(MediaMetadata.METADATA_KEY_ALBUM, s.album);
        long durationMs = s.duration > 0 ? (long) (s.duration * 1000) : -1;
        b.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs);
        return b.build();
    }

    private PendingIntent servicePendingIntent(String action) {
        Intent i = intent(this, target, action);
        return PendingIntent.getService(this, action.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent activityPendingIntent() {
        Intent i = new Intent(this, LibraryActivity.class)
                .setAction(getPackageName()+LibraryActivity.PLAYER)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    // === foreground / WakeLock ===

    private boolean promote(long id,int startId,Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(NOTIF_ID,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIF_ID,n);
            return true;
        } catch(IllegalStateException | SecurityException denied) {
            Log.w(TAG,"Playback promotion refused: "+denied.getClass().getSimpleName());
            if(starting==id)starting=0;
            MpvController owner=MpvController.peek();
            if(active!=null && active.current(active.target) && active.target!=id)return false;
            if(owner!=null && owner.serviceId!=id){
                if(active==null && starting==0)stopSelfResult(startId);
                return false;
            }
            cleanup(false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            notificationManager.cancel(NOTIF_ID);
            stopSelfResult(startId);
            if(owner!=null && owner.getState().audioOnly)owner.destroy();
            return false;
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }
}
