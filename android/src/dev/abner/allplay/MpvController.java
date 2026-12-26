package dev.abner.allplay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class MpvController {
    private volatile NativeCore mpv;
    boolean usesGrant(String grant){
        NativeCore session=mpv;
        return session!=null && session.usesGrant(grant);
    }
    // Last delivered UI snapshot. Only Rust updates playback properties.
    private PlayerState state;
    private int aspectMode = 0;
    // Keep the requested preset across a per-file filter failure.
    private boolean wantsAnalysis,extracting,analysisPending;
    private MusicScenes scenes;
    void showScenes(MusicScenes view){
        if(scenes!=null && scenes!=view)scenes.hide();
        scenes=view;
    }
    private final Runnable stopAnalysis=()->{
        if(!wantsAnalysis && extracting && isReady()){
            extracting=false;
            applyEq();
        }
    };
    void analysis(boolean visible){
        if(wantsAnalysis==visible)return;
        wantsAnalysis=visible;
        mainHandler.removeCallbacks(stopAnalysis);
        if(!visible){
            if(state.paused || state.idle)stopAnalysis.run();
            else mainHandler.postDelayed(stopAnalysis,30000);
        }else if(!extracting && isReady() && loadedAttempt>=0 && state.audioOnly){
            extracting=true;
            applyEq();
        }
    }
    boolean loadedVideo(){
        return isReady() && stillPlaying(state) && !state.audioOnly;
    }
    private String currentAf = "";
    private long eqRevision;
    private boolean eqPending;
    private boolean eqFailed;
    private double eqPosition, eqPlayback;
    private static final String[] ASPECT_LABELS = {null, "16:9", "4:3", null};
    // UI(Activity)와 PlaybackService가 동시에 구독한다 — 단일 필드였을 때 서로를 덮어썼음(적대검증 격추5)
    private final java.util.concurrent.CopyOnWriteArrayList<StateListener> listeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    final Handler mainHandler;
    private static long nextGeneration;
    final long generation = ++nextGeneration;
    private static boolean closing;
    private static boolean terminationFailed;
    private volatile int targetIndex = -1;
    void prepended(){ if(targetIndex>=0)targetIndex++; }
    void clearTarget(){targetIndex=-1;}
    private String lastOutput;
    private static final java.util.ArrayList<Runnable> waiting = new java.util.ArrayList<>();
    private long surfaceId;
    private boolean attached;
    private VideoOutput video;
    private final AlbumArt artwork=new AlbumArt();
    android.graphics.Bitmap cover(PlayerState s){return artwork.forTrack(s.attempt);}
    String videoInfo(){return loadedVideo()?video.info():"";}
    void highVideo(boolean high){
        video.choose(high);
        video.update(state,loadedVideo());
    }
    private double lastSaved;
    private long loadedAttempt = -1;
    private volatile int queued;
    private int failures;
    private long lastFailure;
    private int failureHintRes;
    private final java.util.Set<Long> failedEntries = new java.util.HashSet<>();
    final java.util.Set<Long> badges=new java.util.HashSet<>();
    final java.util.Set<Long> inaccessible=new java.util.HashSet<>();
    private PlayerState failure;
    private boolean stoppedFailures;
    private boolean singleFailure;
    boolean reportingPlayback;
    private final Runnable reportFailures = this::reportFailures;
    private void reportFailures() {
        if (failures == 0 || !canRetry(failure)) return;
        String failureHint=context.getString(failureHintRes);
        String text = singleFailure ? failureHint : stoppedFailures ?
                context.getString(R.string.pl_all_failed,failedEntries.size(),failureHint)
                : context.getString(R.string.pl_summary,failures,failureHint);
        failures = 0;
        reportingPlayback=true;
        try{showMessage(text);}finally{reportingPlayback=false;}
    }

    private void showMessage(String text) {
        boolean displayed = false;
        for (StateListener listener : listeners) displayed |= listener.onFailure(text);
        if (!displayed) android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show();
    }

    static void whenOpen(Runnable action) {
        if (closing) waiting.add(action); else action.run();
    }

    private final Context context;
    private boolean destroyed = false;

    // 적대 L2 O205/O5: 포커스·NOISY 소유권을 "소리를 내는 주체"(프로세스 싱글턴)로 이관.
    // 종전엔 PlaybackService(오디오 전용)만 보유해 비디오 전 구간이 포커스 미보유였고,
    // doRelease가 포커스를 반납한 채 mpv는 계속 소리를 냈다. 포커스는 FGS가 아니라
    // 오디오 출력의 속성 — Activity는 죽고 Service는 비디오에 없지만 싱글턴은 항상 살아 있다.
    private AudioFocusHelper focus;
    private BroadcastReceiver noisyReceiver;
    // LOSS/LOSS_TRANSIENT/NOISY 동안 true — 내부 복원 경로(시크 종료 등)의 무단 재개 차단.
    private boolean focusBlocked;
    private boolean playIntent;
    private Object visibleOwner;
    boolean preparingAudio;
    private NativeCore.Source preparingSource;
    private long prepareEpoch;
    private boolean resumeOnReturn;

    void prepareAudio(){
        if(!(visibleOwner instanceof MainActivity) || !isReady() || loadedAttempt>=0 || preparingAudio
                || preparingSource==null || prepareEpoch!=mpv.minEpoch)return;
        preparingAudio=true;
        PlaybackService.start(context);
    }
    private void finishPreparation(boolean keep){
        preparingSource=null;
        if(!preparingAudio)return;
        preparingAudio=false;
        if(!keep)PlaybackService.releaseService(context);
    }
    private void hiddenPlayback(){
        if(visibleOwner!=null)return;
        if(loadedAttempt>=0 && !state.audioOnly){setPaused(true);return;}
        if(!PlaybackService.ready(this) && playIntent){
            resumeOnReturn=true;
            pauseTemporarily();
        }
    }
    void resumePrepared(){
        if(resumeOnReturn && (visibleOwner!=null || (loadedAttempt>=0 && state.audioOnly && PlaybackService.ready(this)))){
            resumeOnReturn=false;
            resumeInternal();
        }
    }
    long serviceId = android.os.SystemClock.elapsedRealtimeNanos();

    boolean owns(Object owner){return owner==visibleOwner && isReady();}
    boolean hasVisibleOwner() { return visibleOwner!=null; }

    void visibility(Object owner, boolean visible) {
        if(visibleOwner==owner && !visible && scenes!=null){scenes.hide();scenes=null;}
        if (visible) visibleOwner = owner;
        else if (visibleOwner == owner) {subFloor=0;subtitleLimit(150);visibleOwner = null;}
        else return;
        if(visibleOwner==null)hiddenPlayback();else resumePrepared();
    }


    public interface StateListener {
        void onState(PlayerState s);
        default void onClosed() {}
        default void onTracksChanged() {}
        default boolean onFailure(String text) { return false; }
    }

    // 프로세스 싱글턴 — Activity는 구성 변경(uiMode 등)으로
    // 수시로 재생성되므로 mpv 수명을 Activity에 묶으면 안 된다 (mpv-android와 동일한 구조)
    private static MpvController sInstance;

    public static synchronized MpvController get(Context ctx) {
        if (terminationFailed) throw new IllegalStateException(ctx.getString(R.string.restart_required));
        if (closing) return null;
        if (sInstance == null) {
            MpvController c = new MpvController(ctx.getApplicationContext());
            c.create();
            sInstance = c;
        }
        return sInstance;
    }

    /**
     * 생성 없이 현재 싱글턴을 반환(없으면 null) — 적대 L1 F5-03. 설정 화면 등 "살아있는 엔진에만
     * 반영" 용도. get()은 sInstance==null이면 새 네이티브 mpv를 만들어, 파괴 후 설정 진입 시
     * 리스너·surface 없는 유령 인스턴스가 생성·잔존(네이티브 leak)하던 경로를 차단한다.
     */
    public static synchronized MpvController peek() {
        return sInstance;
    }

    public MpvController(Context ctx) {
        this.context = ctx;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.state = new PlayerState();
    }

    public void addStateListener(StateListener l) {
        listeners.addIfAbsent(l);
    }

    public void removeStateListener(StateListener l) {
        listeners.remove(l);
    }

    public void create() {
        this.mpv = new NativeCore(context, this);

        // mpv-android 표준 배선: Surface가 붙기 전에는 vo=null·force-window=no로 초기화하고
        // attachSurface 시점에 vo=gpu로 전환한다 (그냥 vo=gpu로 켜면 "Missing surface pointer" fatal)
        mpv.setOptionString("vo", "null");
        mpv.setOptionString("force-window", "no");
        mpv.setOptionString("gpu-context", "android");
        mpv.setOptionString("opengl-es", "yes");
        // 재생 정책(화질 최우선): mediacodec-copy → mediacodec → SW(lavc).
        // copy는 RGB 강제·10→8 절단 없음(mpv 매뉴얼). direct는 실패 시 폴백.
        // 적대 L1 O6: copy-first는 이 기기 실측 근거가 아직 없다(화질 주장=매뉴얼 해석, CPU 우려 지적).
        // 되돌리지 않고 유지 — 루프2 실기기 로그(CPU·hwdec-current·픽셀포맷)로 판정 예정.
        // auto-safe는 Android에서 mediacodec이 화이트리스트 밖이라 HW가 빠지므로 쓰지 않는다.
        // profile=fast·과도한 skiploopfilter 금지. hwdec-codecs는 FFmpeg *_mediacodec 실존만.
        mpv.setOptionString("hwdec", "mediacodec-copy,mediacodec");
        mpv.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1");
        mpv.setOptionString("gpu-hwdec-interop", "auto");
        mpv.setOptionString("ao", "audiotrack,opensles");
        mpv.setOptionString("keepaspect", "yes");
        mpv.setOptionString("volume", "100");
        mpv.setOptionString("volume-max", "100");
        mpv.setOptionString("osd-level", "0");
        mpv.setOptionString("keep-open", "yes");
        // 이어보기 이원 체계 폐지(R8, 2026-07-19): mpv watch-later는 "정상 quit"에만 위치를 저장하므로
        // 모바일 강제종료(am force-stop 등)에서는 동작하지 않는다. 이어보기 전부를 앱 레벨 ResumeStore로
        // 통일하고(전 스킴 file·http·content), mpv 자체 저장/복원은 끈다. resume-playback=no는 과거
        // watch_later 잔재 파일이 남아 있어도 이중 복원되는 경로를 차단한다.
        mpv.setOptionString("save-position-on-quit", "no");
        mpv.setOptionString("resume-playback", "no");

        mpv.setOptionString("vd-lavc-threads", "0");
        mpv.setOptionString("ad-lavc-threads", "0");
        // SW 디코드 시 루프필터 유지(화질). 오디오는 lavc 전체 코덱 허용(기본).
        mpv.setOptionString("vd-lavc-skiploopfilter", "default");
        mpv.setOptionString("audio-channels", "auto-safe");
        mpv.setOptionString("replaygain", "no");
        mpv.setOptionString("gapless-audio", "weak");
        mpv.setOptionString("sub-auto", "fuzzy");
        mpv.setOptionString("sub-codepage", "auto");
        mpv.setOptionString("sub-ass-override", "no");
        mpv.setOptionString("secondary-sub-ass-override", "no");
        mpv.setOptionString("sub-font-size", "55");
        mpv.setOptionString("sub-border-size", "3");
        // 하단 컨트롤 바와의 겹침 완화(관찰1) — 기본 100(맨아래)에서 5%만 올린 상시 베이스라인.
        // 자막 조정 모드의 사용자 sub-pos 설정은 그대로 우선한다(런타임 setSubPos).
        mpv.setOptionString("sub-pos",Integer.toString(Prefs.subPosition(context)));
        mpv.setOptionString("sub-scale",Float.toString(Prefs.subScale(context)));
        // 모바일 보수값 통일 — IINA 데스크톱 값(150MB·36000초)의 무비판 계승 제거.
        // 로컬/네트워크 공통으로 64MiB·30초 선읽기면 충분하며 demuxer 스레드의 과도한 IO/CPU를 줄인다.
        mpv.setOptionString("cache", "yes");
        mpv.setOptionString("demuxer-max-bytes", "64MiB");
        mpv.setOptionString("demuxer-max-back-bytes", "32MiB");
        mpv.setOptionString("cache-secs", "30");
        mpv.setOptionString("rtsp-transport", "tcp");
        mpv.setOptionString("reset-on-next-file", "ab-loop-a,ab-loop-b,af,sub-delay");
        mpv.setOptionString("screenshot-format", "png");
        mpv.setOptionString("ytdl", "no");
        mpv.setOptionString("config-dir", context.getFilesDir().getAbsolutePath());
        // IINA 교훈: 로그를 warn으로 캡 — 이벤트 큐 오버플로 방지 (MPVController.swift L30-36)
        mpv.setOptionString("msg-level", "all=warn");

        mpv.setOptionString("target-trc","bt.1886");
        mpv.setOptionString("target-prim","bt.709");
        mpv.setOptionString("tone-mapping","mobius");
        mpv.setOptionString("hdr-compute-peak","no");
        mpv.init();
        video=new VideoOutput(mpv,context,this::showMessage);

        // 저장된 EQ 복원(§2 지속성) — mpv 재생성(프로세스 재시작) 후에도 유지. init() 이후여야 반영.
        try {
            setEqualizer(Prefs.eqGains(context));
        } catch (Exception e) {
            Log.w("allplay", "EQ restore failed: "+e.getClass().getSimpleName());
        }

        // 적대 L2 O205/O5: 포커스·NOISY를 싱글턴 수명에 배선 — 오디오·비디오 공통.
        // ACTION_AUDIO_BECOMING_NOISY는 protected broadcast라 RECEIVER_* 플래그 면제
        // (PlaybackService의 종전 등록 형태와 동일 — 실기기 동작 실증 있음).
        focus = new AudioFocusHelper(context, this);
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    return;
                }
                AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null && am.getMode() == AudioManager.MODE_IN_CALL) {
                    return; // 통화 중 라우팅 변경 — 무시
                }
                // GA-301: NOISY pause도 focusBlocked로 표시 — 시크 CANCEL의 resumeInternal이
                // 덮어 스피커로 유출하지 못하게 한다. 재개는 resumeByUser(알림/버튼)만.
                setFocusBlocked(true);
                setPaused(true);
                if (focus != null) focus.abandonFocus();
            }
        };
        context.registerReceiver(noisyReceiver,
                new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    private int[] equalizer=new int[10], sound;
    private String installedAf="";
    private boolean warned,bypassPending,deferredLive;
    private int sampleRate=48000;
    private int trackGain,albumGain;

    static int tagGain(String tag){
        if(tag==null)return 0;
        String value=tag.trim().replaceFirst("(?i)\\s*db$","");
        if(!value.matches("[+-]?[0-9]+(?:[.][0-9]+)?"))return 0;
        double db=Double.parseDouble(value);
        return Math.abs(db)<=24 ? (int)Math.round(db*100):0;
    }
    private int gain(String key){
        String tag=mpv.getPropertyString("metadata/by-key/"+key);
        if(tag==null)tag=mpv.getPropertyString("metadata/by-key/"+key.toLowerCase(java.util.Locale.ROOT));
        return tagGain(tag);
    }
    private void audioFormat(){
        sampleRate=mpv.soundRate();
        trackGain=gain("REPLAYGAIN_TRACK_GAIN");
        albumGain=gain("REPLAYGAIN_ALBUM_GAIN");
    }
    private int[] values(int[] bands,boolean night,int mode){
        int[] a=java.util.Arrays.copyOf(bands,13);
        a[10]=night?1:0;
        a[11]=mode==1?trackGain:mode==2?albumGain:0;
        a[12]=sampleRate;
        return a;
    }
    public void setEqualizer(int[] gains){
        if(mpv==null || gains==null)return;
        pendingSound=Prefs.soundRequest(context);
        adjust(Prefs.expand(gains),nightMode(),gainMode(),false);
    }
    boolean adjust(int[] bands,boolean night,int mode,boolean dragging){
        int[] next=values(bands,night,mode);
        if(loadedAttempt<0){equalizer=bands.clone();mpv.nextSound(next,mode);return true;}
        boolean live=!eqFailed && sound!=null && !installedAf.isEmpty() && sound[12]==sampleRate;
        if(!eqFailed && java.util.Arrays.equals(next,sound) && (dragging || !bypassPending)){
            // Different ReplayGain modes can have identical dB on this track.
            mpv.nextSound(next,mode);
            return true;
        }
        String graph=sampleRate==0?"":mpv.sound(live?sound:null,next);
        if(graph==null){
            // Reinstall the known graph even if the reverse command also failed.
            applyEq();
            warnEq();
            return false;
        }
        boolean defer=live && graph.isEmpty() && dragging;
        if(!defer && (!live || graph.isEmpty()) && (eqFailed || !graph.equals(installedAf))){
            String previous=currentAf;
            boolean failed=eqFailed;
            currentAf=graph;
            eqFailed=false;
            if(!applyEq()){
                currentAf=previous;
                eqFailed=failed;
                applyEq();
                warnEq();
                return false;
            }
        }
        currentAf=graph;
        bypassPending=defer;
        sound=next;
        equalizer=bands.clone();
        mpv.nextSound(next,mode);
        return true;
    }
    // mpv recreates filters from the installed graph, losing live af-command changes.
    private void syncGraph(){
        if(!eqFailed && !currentAf.equals(installedAf) && !applyEq())rollbackSound();
    }
    private void warnEq(){
        if(!warned)showMessage(context.getString(R.string.eq_restore));
        warned=true;
    }
    private long pendingSound;
    int preset(){return Prefs.eqPreset(context);}
    int[] bands(){return equalizer.clone();}
    boolean bandEnabled(int i){return 31.25*(1<<i)<=sampleRate*.45;}
    boolean nightMode(){return Prefs.night(context);}
    int gainMode(){return Prefs.replay(context);}
    long soundFailures;
    boolean chooseSound(int preset,int[] bands,boolean night,int mode,boolean dragging){
        if(!adjust(bands,night,mode,dragging))return false;
        // A live command cannot change the revision on already buffered frames.
        deferredLive=(deferredLive || state.paused || state.pausedForCache)
                && !currentAf.equals(installedAf);
        pendingSound=Prefs.saveSound(context,preset,bands,night,mode,eqPending || bypassPending || deferredLive);
        return true;
    }
    void resetSound(){
        Prefs.resetSound(context);
        pendingSound=0;
        deferredLive=bypassPending=eqPending=eqFailed=false;
        equalizer=new int[10];
        sound=values(equalizer,false,0);
        mpv.nextSound(sound,0);
        currentAf="";
        if(loadedAttempt>=0 && !applyEq()){
            eqFailed=true;
            warnEq();
        }
    }
    private void commitSound(){
        Prefs.resolveSound(context,pendingSound,true);
        pendingSound=0;
    }
    private void rollbackSound(){
        if(pendingSound!=0 && !Prefs.resolveSound(context,pendingSound,false))return;
        pendingSound=0;
        soundFailures++;
        equalizer=Prefs.eqGains(context);
        sound=values(equalizer,nightMode(),gainMode());
        mpv.nextSound(sound,gainMode());
        currentAf=sampleRate==0?"":mpv.sound(null,sound);
        eqFailed=false;
        if(!applyEq()){eqFailed=true;applyEq();}
        warnEq();
    }
    String audioProperty(String key){return mpv.getPropertyString(key);}
    boolean audioOption(PlayerState target,String key,String value){
        return accepts(target) && stillPlaying(target) && mpv.set(key,value,false);
    }

    // Install only on a live audio chain. Verify a marker on the output frame,
    // since mpv can accept and echo an invalid graph.
    private void loadSound(){
        sound=values(equalizer,nightMode(),gainMode());
        bypassPending=false;
        currentAf=sampleRate==0?"":mpv.sound(null,sound);
        eqFailed=eqPending=false;
        installedAf="";
        if(mpv.adoptSound(currentAf,extracting)){
            installedAf=currentAf;
            eqRevision=0;
            monitorEq();
        }else if(!applyEq()){
            if(pendingSound!=0)rollbackSound();
            else{eqFailed=true;applyEq();warnEq();}
        }
    }
    private void monitorEq(){
        deferredLive=false;
        eqPending=!installedAf.isEmpty();
        eqPosition=Double.NaN;
        eqPlayback=0;
        analysisPending=extracting;
        bypassPending=false;
    }
    private boolean applyEq() {
        String target=eqFailed?"":currentAf;
        String eq=target.replace("REV",Long.toString(++eqRevision));
        if(!mpv.audioFilters(eq,extracting)){
            if(!extracting)return false;
            extracting=false;
            if(!mpv.audioFilters(eq,false))return false;
        }
        installedAf=target;
        monitorEq();
        return true;
    }

    private void verifyEq(PlayerState s) {
        if(s.attempt!=loadedAttempt || s.attempt!=mpv.latestAttempt)return;
        if(analysisPending && mpv.signalCount()>0)analysisPending=false;
        if (!deferredLive && !eqPending && !analysisPending) return;
        if (s.paused || s.pausedForCache || s.eofReached || s.idle || s.event == 7
                || s.event == 21 || (!s.audioOnly && !attached)) {
            eqPosition = Double.NaN;
            return;
        }
        if(deferredLive){
            syncGraph();
            return;
        }
        if (eqPending && Long.toString(eqRevision).equals(mpv.getPropertyString("af-metadata/eq/allplay"))) {
            eqPending = false;
            if(!bypassPending)commitSound();
            if(NativeCore.DIAGNOSTICS)Log.i("allplay", "EQ frame confirmed revision=" + eqRevision);
            if(!analysisPending)return;
        }
        // Only count advancing playback. Loading, paused video, seeks and
        // surface reconfiguration can all outlast the verification window.
        double elapsed = (s.timePos - eqPosition) / s.speed;
        eqPosition = s.timePos;
        if (elapsed > 0) eqPlayback += Math.min(elapsed, 0.5);
        if (eqPlayback < 1 || s.attempt != mpv.latestAttempt) return;
        if(extracting){
            Log.w("allplay","Missing filter output, retrying without analysis");
            extracting=false;
            applyEq();
            return;
        }
        eqPending = false;
        Integer tracks = mpv.getPropertyInt("track-list/count");
        for (int i = 0; tracks != null && i < tracks; i++) {
            if (!"audio".equals(mpv.getPropertyString("track-list/" + i + "/type"))) continue;
            extracting=wantsAnalysis && s.audioOnly;
            if(pendingSound!=0){rollbackSound();break;}
            eqFailed=true;
            applyEq();
            Log.w("allplay", "No EQ output, restored unfiltered playback");
            warnEq();
            break;
        }
    }

    private void logOutput(long attempt) {
        if (!isReady() || loadedAttempt != attempt) return;
        String output = "hwdec=" + mpv.getPropertyString("hwdec-current")
                + " pixfmt=" + mpv.getPropertyString("video-params/pixelformat")
                + " vo=" + mpv.getPropertyString("current-vo")
                + " ao=" + mpv.getPropertyString("current-ao");
        if (output.equals(lastOutput)) return;
        lastOutput = output;
        Log.i("allplay-measure", output + " drop=" + mpv.getPropertyString("frame-drop-count")
                + " dropdec=" + mpv.getPropertyString("decoder-frame-drop-count"));
    }

    void fatal() {
        if (!isReady()) return;
        Log.e("allplay", "Engine event thread stopped unexpectedly");
        if (PlaybackService.isRunning()) PlaybackService.releaseService(context);
        destroy();
        android.widget.Toast.makeText(context, context.getString(R.string.engine_interrupted),
                android.widget.Toast.LENGTH_LONG).show();
    }

    void onSnapshot(PlayerState s) {
        mainHandler.post(() -> {
            if (!isReady() || s.engine != generation || s.sequence <= state.sequence) return;
            if (s.batch != mpv.batch) return;
            if (s.inserted > 0) queued += s.inserted - 1;
            if (!s.idle && mpv.cancelled(s.attempt)) return;
            // Retire the metadata token immediately. An already promoted
            // service belongs to the queue until a load or final idle.
            if(s.idle || s.playbackError!=null || s.event==7 || (s.event==6 && s.source!=preparingSource))
                preparingSource=null;

            // Count all failed entries in this batch, even if the waiter is ahead of the UI.
            if (s.playbackError != null && s.attempt != lastFailure) {
                lastFailure = s.attempt;
                singleFailure=queued<=1;
                failure=s;
                badges.add(s.entry);
                if(s.endReason==4 && s.playbackError==R.string.err_file) inaccessible.add(s.entry);
                if (failedEntries.add(s.entry)) showFailure(s.playbackError);
            }
            if (s.attempt != mpv.latestAttempt || s.attempt < state.attempt) {
                if(s.event==7 && s.attempt==loadedAttempt && !s.readError && state.resumeKey!=null) {
                    if(s.endReason==0 && waitDuration!=s.attempt) ResumeStore.clear(context,state);
                    else savePosition();
                    loadedAttempt=-1;
                }
                return;
            }
            if (s.event == 6 && s.playlistPos == targetIndex) targetIndex = -1;
            // In a loop the last failed END can already be stale. Stop on the
            // latest retry of a known failed entry, never on an unrelated START.
            if (!stoppedFailures && queued > 0 && failedEntries.size() >= queued && failedEntries.contains(s.entry)
                    && (s.playbackError != null || s.event == 6 || s.idle)) {
                stoppedFailures=true;
                finishPreparation(false);
                failure=s;
                mpv.interrupt();
                // Stop the loop without discarding other rows needed for retry.
                Integer count=mpv.getPropertyInt("playlist-count");
                if(count==null || count<=1 || mpv.command(new String[]{"playlist-play-index","none"})!=null){
                    mpv.command(new String[]{"stop"});
                    queued=0;
                }
                targetIndex = -1;
                if (!s.idle) return;
            }
            if(s.idle && stoppedFailures && badges.contains(s.entry)){
                failure=s;
                if(failures>0)mainHandler.post(reportFailures);
            }
            if(s.idle && extracting){
                extracting=analysisPending=false;
                mpv.audioFilters("",false);
            }
            if (s.idle) {
                playIntent = false;
                targetIndex = -1;
                loadedAttempt = -1;
                if (queued == 0) {
                    s.playlistCount = 0;
                    s.playlistPos = -1;
                }
                if (focus != null) focus.abandonFocus();
            }
            if (s.event == 6 || s.event == 24) loadedAttempt = -1;
            if (s.fileLoaded || s.restoredLoad) {
                targetIndex = -1;
                clearFailure();
                failedEntries.clear();
                lastOutput = null;
                badges.remove(s.entry);
                inaccessible.remove(s.entry);
                loadedAttempt = s.attempt;
                seekAtLoad=manualSeek;
                mpv.external.values().removeIf(file->file.attempt!=s.attempt);
                if(s.source!=null && s.item==null && s.source.metadata==null) describe(s.source,"");
                // A file-local preview can restore an older value at unload.
                mpv.setPropertyString("sub-pos",Integer.toString(Prefs.subPosition(context)));
                applySubScale();
                extracting=s.audioOnly && wantsAnalysis;
                warned=false;
                audioFormat();
                loadSound();
                logOutput(s.attempt);
                lastSaved=0;
                userTarget=null;
                // Enqueue restart before a manual checkpoint can race delayed metadata.
                if(s.seekable && s.resumeKey!=null && !s.restoredLoad && s.source!=null && s.source.restart){
                    s.source.restart=false;
                    ResumeStore.beginRestart(context,s);
                }
                waitDuration=s.audioOnly && !(s.duration>0) ? s.attempt : -1;
                if(waitDuration<0)restore(s);
                findNeighbors(s);
            }
            if (s.event == 25) logOutput(s.attempt);
            if (loadedAttempt==s.attempt && s.event==18){
                audioFormat();
                if(!eqFailed)adjust(equalizer,nightMode(),gainMode(),false);
            }
            if(loadedAttempt==s.attempt && (s.event==18 || s.event==21))syncGraph();
            if(!wantsAnalysis && extracting && s.paused)stopAnalysis.run();
            if (loadedAttempt == s.attempt) verifyEq(s);
            if(waitDuration==s.attempt && s.duration>0 && loadedAttempt==s.attempt){
                waitDuration=-1;
                if(userTarget==null)restore(s);
                else {
                    userTarget.duration=s.duration;
                    if(!userTarget.readError && LibraryRules.remember(true,s.duration,userTarget.timePos)){
                        checkpoint(userTarget);
                    }
                    userTarget=null;
                }
            }
            if(s.event==21){
                restored=0;
                if(waitDuration!=s.attempt)userTarget=null;
            }
            state = s;
            if (s.attempt == loadedAttempt && s.resumeKey != null && !s.readError && waitDuration!=s.attempt) {
                if (s.eofReached || s.endReason == 0) {
                    if (completed!=s.attempt) ResumeStore.clear(context,s);
                    completed=s.attempt;
                    lastSaved = 0;
                } else if (!s.fileLoaded && (Math.abs(s.timePos - lastSaved) >= 5 || s.paused || s.event==7)) {
                    savePosition();
                }
            }
            if (s.event == 7) loadedAttempt = -1;
            video.update(s,loadedAttempt==s.attempt);
            artwork.update(context,s,loadedAttempt==s.attempt,()->{
                if(!isReady() || state.attempt!=mpv.latestAttempt)return;
                PlayerState update=getState();
                for(StateListener l:listeners)l.onState(update);
            });
            if(s.idle || s.playbackError!=null && queued<=1){
                finishPreparation(false);
                resumeOnReturn=false;
            }else if(s.fileLoaded || s.restoredLoad || s.reclassified){
                finishPreparation(s.audioOnly);
                hiddenPlayback();
                resumePrepared();
            }
            for (StateListener listener : listeners) listener.onState(s);
        });
    }

    private long waitDuration=-1;
    private PlayerState userTarget;
    private void seekAccepted(double seconds){
        manualSeek++;
        lookingUp=restored=-1;
        // Snapshot the accepted position before pause, replacement or destroy
        // can overtake the first post-seek mpv event.
        userTarget=getState();
        userTarget.timePos=Math.max(0,seconds);
        userTarget.eofReached=false;
    }

    void savePosition() {
        PlayerState s=userTarget!=null && userTarget.attempt==state.attempt?userTarget:state;
        if (s.attempt == loadedAttempt && s.resumeKey != null && s.seekable && !s.readError
                && !s.eofReached && LibraryRules.remember(s.audioOnly,s.duration,s.timePos) && s.timePos!=lastSaved) {
            if (restored==s.attempt || lookingUp==s.attempt) return;
            restored=completed=0;
            checkpoint(s);
        }
    }

    private void checkpoint(PlayerState s){
        long seek=manualSeek;
        ResumeStore.save(context,s,seek!=seekAtLoad,()->mainHandler.post(()->{
            if(isReady() && loadedAttempt==s.attempt && manualSeek==seek)lastSaved=s.timePos;
        }));
    }

    private void clearFailure(){
        mainHandler.removeCallbacks(reportFailures);
        failures=0;
        failure=null;
        stoppedFailures=false;
    }

    private void showFailure(int error) {
        failureHintRes = error;
        failures++;
        mainHandler.removeCallbacks(reportFailures);
        mainHandler.postDelayed(reportFailures, 350);
    }

    private android.os.CancellationSignal metadata, neighbors;
    android.os.CancellationSignal folderQuery(){
        NativeCore.cancel(neighbors);
        return neighbors=new android.os.CancellationSignal();
    }
    private long manualSeek, seekAtLoad, manualSub, restored, completed, lookingUp=-1;
    MediaCatalog.Folder folder;
    NativeCore.SubtitleMatch[] candidates = new NativeCore.SubtitleMatch[0];

    private void describe(NativeCore.Source source, String parent) {
        if (!"content".equals(source.uri.getScheme())) return;
        android.os.CancellationSignal signal = new android.os.CancellationSignal();
        metadata = signal;
        java.util.concurrent.CompletableFuture<MediaItem> future=new java.util.concurrent.CompletableFuture<>();
        source.metadata=future;
        future.thenAccept(info->{
            if(info!=null && info.kind==LibraryRules.AUDIO)mainHandler.post(()->{
                if(isReady() && metadata==signal && !signal.isCanceled() && source==preparingSource && source.batch==mpv.batch)prepareAudio();
            });
        });
        try {
            (NativeCore.isLocal(source.uri) ? NativeCore.LOCAL_METADATA : NativeCore.METADATA).execute(() -> {
                MediaItem item = null;
                try { item = new MediaCatalog(context,signal).describe(source.uri,parent); }
                catch (RuntimeException ignored) {}
                MediaItem result=item;
                if(!future.complete(result) && result!=null)mainHandler.post(()->{
                    source.item=result;
                    if(state.source==source && stillPlaying(state) && waitDuration!=state.attempt){
                        state.item=result;
                        state.resumeKey=result.legacy();
                        lookup(getState(),seekAtLoad);
                    }
                });
            });
            mainHandler.postDelayed(() -> {
                if (future.complete(null)) NativeCore.cancel(signal);
            },2000);
        } catch (java.util.concurrent.RejectedExecutionException busy) { source.metadata.complete(null); }
    }

    boolean stillPlaying(PlayerState s) {
        return isReady() && loadedAttempt==s.attempt && mpv.latestAttempt==s.attempt
                && mpv.batch==s.batch && !mpv.cancelled(s.attempt);
    }

    private void restore(PlayerState s) {
        if (s.seekable && s.resumeKey!=null && !s.restoredLoad) lookingUp=s.attempt;
        long seek = seekAtLoad;
        NativeCore.Source source=s.source;
        if (source!=null && source.metadata!=null) {
            source.metadata.thenAccept(item -> mainHandler.post(() -> {
                if (!stillPlaying(s)) return;
                if(item!=null)source.item=item;
                if(source.item!=null){
                    state.item=source.item;
                    state.resumeKey=source.item.legacy();
                }
                lookup(getState(),seek);
            }));
        } else lookup(s,seek);
    }

    private void lookup(PlayerState s,long seek) {
        if (!s.seekable || s.resumeKey==null || s.restoredLoad) return;
        ResumeStore.lookup(context,s,false,pos -> mainHandler.post(() -> {
            if (lookingUp==s.attempt) lookingUp=-1;
            if (!stillPlaying(s) || manualSeek!=seek || state.timePos>10 || state.eofReached || pos<=0
                    || !LibraryRules.remember(s.audioOnly,s.duration,pos)) return;
            if (mpv.command(new String[]{"seek",Double.toString(pos),"absolute+exact"})==null) {
                restored=s.attempt;
                lastSaved=pos;
                PlayerState update=getState();
                update.resumedAt=pos;
                for (StateListener l:listeners) l.onState(update);
            }
        }));
    }

    String preferred() {
        return context.getSharedPreferences(Prefs.FILE,0).getString("subtitleLanguage",
                java.util.Locale.getDefault().getLanguage());
    }

    private final java.util.Map<String,String> candidateUrls=new java.util.HashMap<>();
    void publishFolder(MediaCatalog.Folder next,NativeCore.SubtitleMatch[] matches){
        folder=next;
        candidates=matches;
        for(StateListener listener:listeners)listener.onTracksChanged();
    }

    private void findNeighbors(PlayerState s) {
        candidateUrls.clear();
        NativeCore.cancel(neighbors);
        folder=null;
        candidates=new NativeCore.SubtitleMatch[0];
        NativeCore.Source src=s.source;
        if (src==null || (!src.expand && s.audioOnly))return;
        boolean fill=src.expand;
        src.expand=false;
        android.os.CancellationSignal signal = new android.os.CancellationSignal();
        neighbors=signal;
        String lang=preferred();
        long user=manualSub;
        MediaCatalog.NEIGHBORS.execute(() -> {
            try {
                MediaCatalog catalog=new MediaCatalog(context,signal);
                MediaItem chosen=src.item;
                java.util.concurrent.CompletableFuture<MediaItem> future=src.metadata;
                if (future!=null) chosen=future.get(2200,java.util.concurrent.TimeUnit.MILLISECONDS);
                if (chosen==null || !chosen.folder.startsWith("content://")) chosen=catalog.resolve(src.uri);
                if (chosen==null) return;
                MediaCatalog.Folder result=catalog.siblings(chosen);
                java.util.List<MediaItem> sorted=MediaCatalog.sort(result.peers,0,false);
                int pos=result.selected<0?-1:sorted.indexOf(result.peers.get(result.selected));
                NativeCore.SubtitleMatch[] matches=s.audioOnly ? new NativeCore.SubtitleMatch[0]
                        : result.matches(chosen.name,lang);
                mainHandler.post(() -> {
                    if (!stillPlaying(s) || signal.isCanceled()) return;
                    if (fill && pos>=0 && queued==1 && sorted.size()>1) {
                        queued=sorted.size();
                        mpv.fill(sorted,pos,() -> queued--);
                    }
                    publishFolder(result,matches);
                    if (user!=manualSub || matches.length==0) return;
                    String sid=mpv.getPropertyString("sid");
                    if (sid!=null && !"no".equals(sid) && !"auto".equals(sid)) {
                        String current=mpv.getPropertyString("current-tracks/sub/lang");
                        java.util.Locale preferred=java.util.Locale.forLanguageTag(lang);
                        String iso=preferred.getLanguage(),iso3=iso;
                        try {iso3=preferred.getISO3Language();} catch(java.util.MissingResourceException ignored){}
                        if (!matches[0].lang.split("-")[0].equals(iso)
                                || iso.equalsIgnoreCase(current) || iso3.equalsIgnoreCase(current)
                                || current!=null && current.startsWith(iso+"-")) return;
                    }
                    attachCandidate(matches[0], rc -> {
                        if(stillPlaying(s))for(StateListener listener:listeners)listener.onTracksChanged();
                        if (rc==NativeCore.SUB_REPLACED) showMessage(context.getString(R.string.sub_replaced));
                    });
                });
            } catch (Exception e) {
                if (NativeCore.DIAGNOSTICS && !signal.isCanceled()) Log.i("allplay","Single item: " + e.getClass().getSimpleName());
            } finally {
                mainHandler.post(()->{if(neighbors==signal)neighbors=null;});
            }
        });
    }

    void attachCandidate(NativeCore.SubtitleMatch match, java.util.function.IntConsumer done) {
        MediaItem file=folder.subs.get((int)match.id);
        String pair=match.pair<0?null:folder.subs.get((int)match.pair).url;
        addSubtitle(file.url,pair,file.name,match,MediaCatalog.subtitleKey(file),done);
    }

    void open(String url, String parent, boolean expand, boolean restart) {
        load(url,url,false,parent,expand,restart);
    }

    void load(String url, String key, boolean append) {
        load(url,key,append,null,false,false);
    }

    private void load(String url,String key,boolean append,String parent,boolean expand,boolean restart) {
        if (!isReady()) return;
        if (!append) {
            savePosition();
            finishPreparation(false);
            resumeOnReturn=false;
            loadedAttempt = -1;
            targetIndex = -1;
            NativeCore.cancel(metadata);
            NativeCore.cancel(neighbors);
            mpv.replace();
            clearFailure();
            queued=0;
            badges.clear();
            inaccessible.clear();
            failedEntries.clear();
            serviceId = android.os.SystemClock.elapsedRealtimeNanos();
            PlaybackService.retarget(this);
            if (focus != null) focus.abandonFocus();
            playIntent = focus != null && focus.requestFocus();
            focusBlocked = !playIntent;
            if (focusBlocked) pauseTemporarily();
        }
        queued++;
        NativeCore.Source item = mpv.source(url, key);
        if(!append){preparingSource=item;prepareEpoch=mpv.minEpoch;}
        item.expand=expand;
        item.restart=restart;
        mpv.load(item,append,() -> {
            queued=Math.max(0,queued-1);
            if(preparingSource==item)finishPreparation(false);
            // A rejected load command has no playlist entry to retry.
            showMessage(context.getString(R.string.msg_cannot_open_file));
        });
        if (parent!=null) describe(item,parent);
        if (!append) resumeInternal();
    }

    public void play(String url) { load(url, url, false); }
    public void enqueue(String url) { load(url, url, true); }

    void rows(java.util.function.Consumer<java.util.ArrayList<NativeCore.Row>> done){mpv.rows(done);}
    // A UI command belongs to the snapshot which created the control. The
    // native batch advances before START, and the waiter may be ahead of Java.
    boolean accepts(PlayerState target){
        return target!=null && isReady() && target.engine==generation && target.batch==mpv.batch
                && target.batch==state.batch && target.attempt==mpv.latestAttempt
                && target.attempt==state.attempt && target.entry==state.entry;
    }
    boolean subtitleAction(PlayerState target,Runnable action){
        if(!accepts(target) || !stillPlaying(target))return false;
        action.run();
        return true;
    }
    boolean clearQueue(PlayerState target, java.util.List<NativeCore.Row> rows){
        if(!accepts(target) || queued!=rows.size() || !mpv.sameRows(rows))return false;
        savePosition();
        NativeCore.cancel(neighbors);
        finishPreparation(false);
        mpv.clearQueue();
        targetIndex=-1;
        queued=failures=0;
        loadedAttempt=-1;
        playIntent=false;
        failedEntries.clear();
        badges.clear();
        inaccessible.clear();
        clearFailure();
        if(focus!=null)focus.abandonFocus();
        return true;
    }
    void unshuffle(){
        targetIndex=-1;
        mpv.reorder(false);
    }
    void changeRow(PlayerState target,int index,long entry,boolean remove,java.util.function.Consumer<Boolean> done){
        if(!accepts(target)){done.accept(false);return;}
        if(!remove && target.entry==entry && !state.idle && !badges.contains(entry)){
            resumeByUser();done.accept(true);return;
        }
        savePosition();
        if(!remove && !requestPlayback()){done.accept(false);return;}
        NativeCore session=mpv;
        session.ordered(()->{
            boolean found=Long.toString(entry).equals(session.getPropertyString("playlist/"+index+"/id"))
                    && target.batch==session.batch && target.attempt==session.latestAttempt;
            if(found && (!remove || Integer.valueOf(index).equals(session.getPropertyInt("playlist-playing-pos")))){
                session.interrupt();
                targetIndex=remove?-1:index;
            }
            boolean ok=found && session.command(new String[]{remove?"playlist-remove":"playlist-play-index",
                    String.valueOf(index)})==null;
            mainHandler.post(()->{
                if(!isReady() || target.batch!=session.batch){done.accept(false);return;}
                if(ok && remove){
                    queued=Math.max(0,queued-1);
                    failedEntries.remove(entry);badges.remove(entry);inaccessible.remove(entry);
                    if(failure!=null && failure.entry==entry)clearFailure();
                    if(queued==0){
                        targetIndex=-1;
                        loadedAttempt=-1;
                        playIntent=false;
                        if(focus!=null)focus.abandonFocus();
                    }
                } else if(!remove){
                    if(ok)resumeInternal();
                    else if(state.idle && accepts(target)){
                        playIntent=false;
                        if(focus!=null)focus.abandonFocus();
                    }
                }
                done.accept(ok);
            });
        });
    }
    boolean canRetry(PlayerState target){
        return accepts(target) && failure!=null && failure.entry==target.entry
                && failure.attempt==target.attempt && badges.contains(target.entry);
    }
    void retryFailed(PlayerState target){
        if(!canRetry(target))return;
        if(queued==0){
            NativeCore.Source src=target.source;
            if(src!=null)open(src.uri.toString(),src.item==null?"":src.item.folder,false,false);
            else if(target.resumeKey!=null)play(target.resumeKey);
            return;
        }
        rows(items->{
            if(!canRetry(target))return;
            for(int i=0;i<items.size();i++)if(items.get(i).entry==target.entry){
                changeRow(target,i,target.entry,false,ok->{});
                break;
            }
        });
    }
    NativeCore subtitleCore(){return mpv;}
    boolean selectSub(PlayerState target,String key,String id){
        if(!accepts(target) || !stillPlaying(target) || !mpv.selectTrack(target.attempt,target.entry,"secondary-sid".equals(key),id))return false;
        manualSub++;
        if(!id.equals("no"))setSubVisible(true);
        return true;
    }
    void reread(NativeCore.External f,String encoding,java.util.function.IntConsumer done){
        if(f.attempt!=state.attempt || !isReady() || mpv.external.get(f.url)!=f || mpv.changingEncoding){done.accept(NativeCore.SUB_CHANGED);return;}
        manualSub++;
        mpv.subtitle(f.url,f.pair,f.name,f.match,f.attempt,state.entry,encoding,rc->{
            done.accept(rc);
            for(StateListener listener:listeners)listener.onTracksChanged();
        });
    }

    public void playlistNext() { move(1); }
    public void playlistPrev() { move(-1); }

    private void move(int direction) {
        if (!isReady()) return;
        if(state.idle && state.batch==mpv.batch){playIdle(direction);return;}
        savePosition();
        mpv.move(direction);
    }
    boolean canMove(int direction){
        return isReady() && WindowLayout.canMove(state.playlistPos,state.playlistCount,mpv.shuffle,direction);
    }
    void pipMove(PlayerState item,int direction){
        if(!accepts(item))return;
        savePosition();
        NativeCore session=mpv;
        session.ordered(()->{
            int pos=session.positionFor(item.attempt,item.entry);
            Integer count=session.getPropertyInt("playlist-count");
            if(pos<0 || count==null || !WindowLayout.canMove(pos,count,session.shuffle,direction))return;
            int next=Math.floorMod(pos+direction,count);
            // PiP only navigates loaded entries. Never pre-cancel a different
            // stream if mpv advances after this check.
            if(session.latestAttempt==item.attempt && session.batch==item.batch
                    && session.isCurrent(item.attempt,item.entry))
                session.command(new String[]{"playlist-play-index",Integer.toString(next)});
        });
    }
    void moveNow(NativeCore mpv,int direction){
        Integer playing = targetIndex < 0 ? mpv.getPropertyInt("playlist-playing-pos") : Integer.valueOf(targetIndex);
        int origin = playing == null || playing < 0 ? 0 : playing;
        int next = origin + direction;
        // queued includes pending appends. Never interrupt the current stream for a missing index.
        Integer count = mpv.getPropertyInt("playlist-count");
        if (count == null || count <= 0) return;
        if (next < 0 || next >= count) {
            if (count < queued || !"inf".equals(mpv.getPropertyString("loop-playlist"))) return;
            next = Math.floorMod(next, count);
        }
        targetIndex = next;
        mpv.interrupt();
        if (mpv.command(new String[]{"playlist-play-index", Integer.toString(next)}) != null)
            targetIndex = -1;
    }

    public int playlistCount() {
        return state.playlistCount;
    }

    /** 현재 트랙 0-based 인덱스 (미선택 -1, 캐시 스냅샷). */
    public int playlistPos() {
        return state.playlistPos;
    }

    // --- 재생 모드(4단) — 전부 추가만, 기존 API 불변 ---
    // 값은 Prefs.K_PLAYBACK_MODE 저장값과 1:1.
    public static final int MODE_NONE = 0;        // 다음 재생 없음: 현재 파일 끝나면 정지
    public static final int MODE_REPEAT_ONE = 1;  // 현재 곡 무한 반복
    public static final int MODE_SEQUENTIAL = 2;  // 순차 1회(마지막이면 정지) — create() 기본과 동일
    public static final int MODE_SHUFFLE = 3;     // 무작위 순서 계속

    /**
     * 재생 모드에 따른 mpv 옵션 세트 적용(§재생모드). loadfile 간 유지되는 코어 옵션이며
     * reset-on-next-file 대상이 아니라 트랙 전환에도 모드가 유지된다.
     *
     * <p>keep-open 상호작용(S25 실측 결론):
     * <ul>
     *   <li>기본 create()는 keep-open=yes — 재생목록 <b>중간</b> 파일은 EOF에서 자동 다음곡,
     *       <b>마지막</b> 파일만 EOF에서 정지(일시정지 홀드). = 순차 1회.</li>
     *   <li>다음없음(MODE_NONE)은 keep-open=<b>always</b>로 올려 <b>모든</b> 파일 EOF에서
     *       정지(자동 진행 억제) — 단일/재생목록 공통으로 "현재 끝나면 멈춤".</li>
     *   <li>랜덤/순차/반복은 keep-open=yes로 자동 진행을 허용하고 loop-file/loop-playlist로
     *       다음 대상을 결정한다. 셔플의 무작위 다음곡은 playlist-shuffle + loop-playlist=inf.</li>
     * </ul>
     * 셔플 순서 뒤섞기(playlist-shuffle)는 앱이 이어보기 키를 재정렬해야 하므로 여기서 실행하지 않고
     * {@link #shufflePlaylist()}로 분리한다.
     */
    public void applyPlaybackMode(int mode) {
        if (mpv == null) return;
        mpv.shuffle=mode==MODE_SHUFFLE;
        switch (mode) {
            case MODE_NONE:
                mpv.setPropertyString("keep-open", "always");
                mpv.setPropertyString("loop-file", "no");
                mpv.setPropertyString("loop-playlist", "no");
                break;
            case MODE_REPEAT_ONE:
                mpv.setPropertyString("keep-open", "yes");
                mpv.setPropertyString("loop-file", "inf");
                mpv.setPropertyString("loop-playlist", "no");
                break;
            case MODE_SHUFFLE:
                mpv.setPropertyString("keep-open", "yes");
                mpv.setPropertyString("loop-file", "no");
                mpv.setPropertyString("loop-playlist", "inf");
                break;
            case MODE_SEQUENTIAL:
            default:
                mpv.setPropertyString("keep-open", "yes");
                mpv.setPropertyString("loop-file", "no");
                mpv.setPropertyString("loop-playlist", "no");
                break;
        }
    }

    /** 재생목록을 무작위로 뒤섞는다(현재 재생 트랙은 계속 재생, 인덱스만 이동). 셔플 모드 진입 시 호출. */
    public void shufflePlaylist() {
        if (mpv != null) {
            targetIndex = -1;
            mpv.reorder(true);
        }
    }

    /**
     * 재생목록 각 위치의 mpv 로드 문자열(playlist/N/filename) 배열. 셔플 전후로 읽어
     * 앱의 이어보기 키(playlistKeys)를 새 순서에 맞게 재정렬하는 데 쓴다(파일명은 셔플에도 불변).
     */
    public String[] playlistFilenames() {
        if (mpv == null) return new String[0];
        int n = state.playlistCount;
        if (n <= 0) return new String[0];
        String[] out = new String[n];
        for (int i = 0; i < n; i++) {
            out[i] = mpv.getPropertyString("playlist/" + i + "/filename");
        }
        return out;
    }

    // --- 재생 재개 진입점 단일화(적대 L2 O205 = F5-04/F5-05/F03/F04) ---

    boolean wantsPlayback() { return playIntent && !state.eofReached; }

    void pauseTemporarily() {
        if (mpv != null) mpv.setPropertyBoolean("pause", true);
    }

    private boolean requestPlayback(){
        focusBlocked=focus==null || !focus.requestFocus();
        playIntent=!focusBlocked;
        if(focusBlocked){pauseTemporarily();return false;}
        clearFailure();
        failedEntries.clear();
        return true;
    }

    // mpv forgets playlist-playing-pos on stop. Resolve the saved entry after
    // any preceding shuffle or insertion on the playlist worker.
    private void playIdle(int direction){
        PlayerState target=state;
        rows(items->{
            if(!accepts(target) || !state.idle)return;
            int count=items.size();
            if(count==0){showMessage(context.getString(R.string.reopen_file));return;}
            int origin=-1;
            for(int i=0;i<count;i++)if(items.get(i).entry==target.entry){origin=i;break;}
            if(origin<0)origin=Math.max(0,Math.min(count-1,target.playlistPos));
            int next=origin+direction;
            if(next<0 || next>=count){
                if(!"inf".equals(mpv.getPropertyString("loop-playlist")))return;
                next=Math.floorMod(next,count);
            }
            changeRow(target,next,items.get(next).entry,false,ok->{});
        });
    }

    public void resumeByUser() {
        if (!isReady()) return;
        if (state.idle && state.batch==mpv.batch){playIdle(0);return;}
        if(!requestPlayback())return;
        if (state.eofReached && state.seekable && state.batch == mpv.batch) seekAbsolute(0);
        resumeInternal();
    }

    public void resumeInternal() {
        if (!isReady() || !playIntent || focusBlocked) return;
        if (visibleOwner==null && ((loadedAttempt>=0 && !state.audioOnly) || !PlaybackService.ready(this)))return;
        mpv.setPropertyBoolean("pause", false);
    }

    void setFocusBlocked(boolean blocked) { focusBlocked = blocked; }

    public void togglePause() {
        if (mpv == null) return;
        // 재개 방향은 사용자 의도 재생으로 — 영구 LOSS 후에도 포커스를 재요청한다(F5-05).
        if (state.idle || queued == 0 || state.paused || state.eofReached) resumeByUser();
        else setPaused(true);
    }

    /** mpv 앱 볼륨(0~100) — duck용(F5-07/F06: 시스템 STREAM_MUSIC 대신 앱 볼륨만 조절). */
    public int getVolume() {
        if (mpv == null) return 100;
        String v = mpv.getPropertyString("volume");
        if (v == null) return 100;
        try {
            return (int) Math.round(Double.parseDouble(v));
        } catch (NumberFormatException e) {
            return 100;
        }
    }

    public void setVolume(int vol) {
        if (mpv != null) {
            int v = vol < 0 ? 0 : (vol > 100 ? 100 : vol);
            mpv.setPropertyString("volume", String.valueOf(v));
        }
    }

    private PlayerState pendingSeek;
    private long seekDeadline;
    double seekOrigin(){
        if(accepts(pendingSeek))return pendingSeek.timePos;
        return accepts(userTarget)?userTarget.timePos:state.timePos;
    }
    private final Runnable commitSeek=()->{
        PlayerState aim=pendingSeek;
        pendingSeek=null;
        if(accepts(aim) && stillPlaying(aim))seekAbsolute(aim.timePos);
    };
    void flushSeek(){
        if(pendingSeek==null)return;
        mainHandler.removeCallbacks(commitSeek);
        commitSeek.run();
    }
    public void seekRelative(int sec) {
        if(!state.seekable || !accepts(state))return;
        long now=android.os.SystemClock.uptimeMillis();
        if(!accepts(pendingSeek))seekDeadline=now+300;
        double aim=seekOrigin()+sec;
        pendingSeek=getState();
        pendingSeek.timePos=Math.max(0,state.duration>0?Math.min(state.duration,aim):aim);
        mainHandler.removeCallbacks(commitSeek);
        mainHandler.postDelayed(commitSeek,Math.max(0,Math.min(75,seekDeadline-now)));
    }

    public void setSpeed(double s) {
        if (mpv != null) {
            mpv.setPropertyDouble("speed", s);
        }
    }

    /**
     * 자막 글자 크기 런타임 반영(마감 트랙 S). create()는 싱글턴 1회라 옵션은 초기값일 뿐이므로,
     * 설정 변경 시 sub-font-size 속성을 런타임으로 덮어쓴다. 같은 값 재적용은 무해(idempotent).
     */
    public void setSubFontSize(int size) {
        if (mpv != null) {
            mpv.setPropertyString("sub-font-size", String.valueOf(size));
        }
    }

    // --- 제스처 엔진(GestureController)용 확장 ---

    /** 캐시된 상태 스냅샷 반환 (네이티브 호출 없음). */
    public PlayerState getState() {
        PlayerState snapshot = new PlayerState();
        snapshot.timePos = state.timePos;
        snapshot.duration = state.duration;
        snapshot.speed = state.speed;
        snapshot.paused = state.paused;
        snapshot.pausedForCache = state.pausedForCache;
        snapshot.eofReached = state.eofReached;
        snapshot.mediaTitle = state.mediaTitle;
        snapshot.hwdecCurrent = state.hwdecCurrent;
        snapshot.hwdecActive = state.hwdecActive;
        snapshot.audioOnly = state.audioOnly;
        snapshot.hasCover = state.hasCover;
        snapshot.artist = state.artist;
        snapshot.album = state.album;
        snapshot.playlistPos = state.playlistPos;
        snapshot.playlistCount = state.playlistCount;
        snapshot.seekable = state.seekable;
        snapshot.readError=state.readError;
        snapshot.item=state.item;
        snapshot.source=state.source;
        snapshot.batch=state.batch;
        snapshot.resumeKey = state.resumeKey;
        snapshot.fingerprint = state.fingerprint;
        snapshot.engine = generation;
        snapshot.idle = state.idle;
        snapshot.attempt = state.attempt;
        snapshot.entry = state.entry;
        return snapshot;
    }

    public double getTimePos() {
        return state.timePos;
    }

    public double getDuration() {
        return state.duration;
    }

    public double getSpeed() {
        return state.speed;
    }

    public void seekAbsolute(double posSec) {
        if (mpv == null || !state.seekable) return;
        pendingSeek=null;
        // Duration can lie beyond the last decodable frame. Leave a short
        // tail for the decoder and let keep-open hold the natural last frame.
        if (state.duration > 0) {
            double tail = Math.min(0.25, state.duration / 2);
            posSec = Math.min(posSec, state.duration - tail);
        }
        if(mpv.command(new String[]{"seek", Double.toString(Math.max(0,posSec)), "absolute+exact"})==null)
            seekAccepted(posSec);
    }

    public void setSpeedRaw(double s) {
        if (mpv != null) {
            mpv.setPropertyDouble("speed", s);
        }
    }

    public void cycleHwdec() {
        if (mpv != null) {
            // 화질 우선 목록(copy→direct)과 SW(no)의 2값 토글(D2). auto-safe 금지.
            video.manualDecoder();
            mpv.setPropertyString("file-local-options/hwdec",state.hwdecActive?"no":"mediacodec-copy,mediacodec");
        }
    }

    /**
     * 화면비 4단계 순환: 원본 → 16:9 → 4:3 → 화면 채움(panscan=1, 비율 유지 크롭).
     * video-aspect-override와 panscan은 별개 속성이라 단일 cycle-values로 묶을 수 없어 상태머신으로 처리.
     */
    public void cycleAspect() {
        if (mpv == null) return;
        aspectMode = (aspectMode + 1) % 4;
        switch (aspectMode) {
            case 1: // 16:9
                mpv.setPropertyString("video-aspect-override", "16:9");
                mpv.setPropertyDouble("panscan", 0.0);
                break;
            case 2: // 4:3
                mpv.setPropertyString("video-aspect-override", "4:3");
                mpv.setPropertyDouble("panscan", 0.0);
                break;
            case 3: // 화면 채움 — 비율 유지하며 여백 제거(크롭)
                mpv.setPropertyString("video-aspect-override", "-1");
                mpv.setPropertyDouble("panscan", 1.0);
                break;
            default: // 0 원본
                mpv.setPropertyString("video-aspect-override", "-1");
                mpv.setPropertyDouble("panscan", 0.0);
                break;
        }
    }

    /** 현재 화면비 단계 라벨 (OSD 표시용). */
    public String getAspectLabel() {
        return aspectMode==0 ? context.getString(R.string.aspect_original) : aspectMode==3
                ? context.getString(R.string.aspect_fill) : ASPECT_LABELS[aspectMode];
    }

    /**
     * 표면 크기를 libmpv에 통지 (mpv-android BaseMPVView.surfaceChanged 정본).
     * 회전 시 Activity가 재생성되지 않고(configChanges) surfaceChanged만 호출되므로,
     * 이걸 통지하지 않으면 mpv가 옛 표면 크기로 렌더해 화면이 늘어진다(찌그러짐).
     */
    public void setSurfaceSize(int width, int height) { setSurfaceSize(surfaceId, width, height); }

    void setSurfaceSize(long id, int width, int height) {
        if (!attached || id != surfaceId) return;
        if (mpv != null && width > 0 && height > 0) {
            mpv.setPropertyString("android-surface-size", width + "x" + height);
        }
    }

    public void setVideoZoom(double zoom) {
        if (mpv != null) {
            mpv.setPropertyDouble("video-zoom", zoom);
        }
    }

    public void setVideoPan(double x, double y) {
        if (mpv != null) {
            mpv.setPropertyDouble("video-pan-x", x);
            mpv.setPropertyDouble("video-pan-y", y);
        }
    }

    public void subSeek(int dir) {
        if (mpv != null) {
            mpv.command(new String[]{"sub-seek", dir >= 0 ? "1" : "-1"});
        }
    }

    // --- 자막 제스처(U4)용 확장 — 전부 추가만, 기존 API 불변 ---

    /** 이 파일에 자막 트랙이 하나라도 존재하는지 (선택 여부 무관). track-list 스캔은 버튼 누름 시 1회. */
    public boolean hasSubTrack() {
        return subTrackCount() > 0;
    }

    /** 현재 자막 트랙 수 — 외부 자막 sub-add 성공/실패 판별용(전후 비교). */
    public int subTrackCount() {
        if (mpv == null) return 0;
        Integer count = mpv.getPropertyInt("track-list/count");
        if (count == null) return 0;
        int subs = 0;
        for (int i = 0; i < count; i++) {
            if ("sub".equals(mpv.getPropertyString("track-list/" + i + "/type"))) subs++;
        }
        return subs;
    }

    /** 미디어가 로드돼 있는지 (idle → track-list/count 0). 외부 자막 열기 가능 여부 게이트. */
    public boolean hasMediaLoaded() {
        if (mpv == null) return false;
        Integer count = mpv.getPropertyInt("track-list/count");
        return count != null && count > 0;
    }

    public void addSubtitle(String url) {
        addSubtitle(url, null, android.net.Uri.parse(url).getLastPathSegment(), null, rc -> {});
    }

    void addSubtitle(String url, String pair, String name, NativeCore.SubtitleMatch match,
                     java.util.function.IntConsumer done) {
        String key=MediaCatalog.subtitleKey(new MediaItem(url,name,"","",LibraryRules.SUBTITLE,-1,0,0));
        if(folder!=null)for(MediaItem item:folder.subs){
            if(item.url.equals(url)){key=MediaCatalog.subtitleKey(item);break;}
        }
        addSubtitle(url,pair,name,match,key,done);
    }

    void addSubtitle(String url,String pair,String name,NativeCore.SubtitleMatch match,
                     String key,java.util.function.IntConsumer done){
        if (!isReady()) {
            done.accept(NativeCore.SUB_CHANGED);
            return;
        }
        manualSub++;
        String existing=candidateUrls.get(key);
        if(existing!=null && mpv.external.containsKey(existing))url=existing;
        else candidateUrls.put(key,url);
        mpv.subtitle(url, pair, name == null ? "" : name, match, state.attempt, state.entry, "",done);
    }

    /** 현재 선택된 자막 라벨 (OSD용) — title→lang→"자막 N"→context.getString(R.string.subtitle_off_short) 순 폴백. */
    public String getSubLabel() {
        if (mpv == null) return context.getString(R.string.subtitle_off_short);
        String sid = mpv.getPropertyString("sid");
        if (sid == null || "no".equals(sid) || "false".equals(sid)) return context.getString(R.string.subtitle_off_short);
        String title = mpv.getPropertyString("current-tracks/sub/title");
        if (title != null && !title.isEmpty()) return Ui.subtitleTitle(context,title);
        String lang = mpv.getPropertyString("current-tracks/sub/lang");
        if (lang != null && !lang.isEmpty()) return lang;
        return context.getString(R.string.subtitle_number,sid);
    }

    public boolean getSubVisible() {
        if (mpv == null) return false;
        return mpv.getPropertyBoolean("sub-visibility") && mpv.getPropertyBoolean("secondary-sub-visibility");
    }

    public void setSubVisible(boolean visible) {
        if (mpv != null) {
            mpv.setPropertyBoolean("sub-visibility", visible);
            mpv.setPropertyBoolean("secondary-sub-visibility", visible);
        }
    }

    /** 자막 트랙 순환 (자막들 + 끔). */
    public void cycleSub() {
        if (mpv != null) {
            mpv.command(new String[]{"cycle", "sub"});
        }
    }

    /** sub-pos 0~150 (100=하단 기본). int/float 어느 mpv 버전이든 안전하게 문자열로 읽고 쓴다. */
    public double getSubPos() {
        if (mpv == null) return 100;
        String s = mpv.getPropertyString("sub-pos");
        if (s == null) return 100;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 100;
        }
    }

    private boolean smallVideo;
    void smallVideo(boolean value){
        if(value==smallVideo)return;
        smallVideo=value;
        applySubScale();
    }
    private int subWidth,subHeight,autoPosition=95;
    void subtitleWindow(int w,int h){
        subWidth=w;subHeight=h;
        Double ratio=mpv.getPropertyDouble("video-params/aspect");
        autoPosition=WindowLayout.subtitlePos(w,h,aspectMode==3 || ratio==null?0:ratio);
        applySubScale();
    }
    double subFactor(){return WindowLayout.subtitleFactor(subWidth,subHeight,smallVideo);}
    void applySubScale(){
        if(isReady())mpv.setPropertyDouble("sub-scale",Prefs.subScale(context)*subFactor());
    }
    private int subLimit=150,subFloor;
    void safeSubtitles(int top,int side,int height,int limit){
        if(!isReady() || height<=0)return;
        subFloor=Math.min(limit,Math.round(100f*top/height));
        if(loadedAttempt>=0 && !state.audioOnly){
            mpv.setPropertyString("file-local-options/sub-margin-x",Integer.toString(Math.max(25,Math.round(720f*side/height))));
            mpv.setPropertyString("file-local-options/sub-margin-y","34");
            mpv.setPropertyString("file-local-options/secondary-sub-pos",Integer.toString(subFloor));
        }
        subtitleLimit(limit);
    }
    void subtitleLimit(int limit){
        subLimit=limit;
        if(isReady() && loadedAttempt>=0 && !state.audioOnly)
            mpv.setPropertyString("file-local-options/sub-pos",Integer.toString(Math.max(subFloor,Math.min(limit,context.getSharedPreferences(Prefs.FILE,0).getInt(Prefs.K_SUB_POSITION,autoPosition)))));
    }
    public void setSubPos(double pos) {
        if (mpv == null) return;
        double p = pos < 0 ? 0 : (pos > 150 ? 150 : pos);
        Prefs.apply(context,Prefs.K_SUB_POSITION,(int)Math.round(p));
        subtitleLimit(subLimit);
    }

    public double getSubScale() {
        if (mpv == null) return 1.0;
        Double v = mpv.getPropertyDouble("sub-scale");
        if (v != null) return v;
        String s = mpv.getPropertyString("sub-scale");
        if (s == null) return 1.0;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 1.0;
        }
    }

    public void setSubScale(double scale) {
        if (mpv == null) return;
        double v = scale < 0.2 ? 0.2 : (scale > 8.0 ? 8.0 : scale);
        Prefs.apply(context,Prefs.K_SUB_SCALE,(float)v);
        applySubScale();
    }

    public void setPaused(boolean paused) {
        if (!paused) { resumeByUser(); return; }
        savePosition();
        resumeOnReturn=false;
        playIntent = false;
        if (focus != null) focus.cancelResume();
        pauseTemporarily();
    }

    public long attachSurface(Surface surface) {
        if (!isReady() || surface == null || !surface.isValid()) return 0;
        if (attached) detachSurface();
        if (!isReady()) return 0;
        try {
            eqPosition = Double.NaN;
            mpv.attachSurface(surface);
            video.surface(surface);
            video.update(state,loadedAttempt==state.attempt);
            attached = true;
            surfaceId++;
            if(NativeCore.DIAGNOSTICS)Log.i("allplay", "attach engine=" + generation + " surface=" + surfaceId);
            return surfaceId;
        } catch (Exception e) {
            Log.e("allplay", "Surface attach failed, retaining audio: "+e.getClass().getSimpleName());
            attached = true;
            detachSurface();
            return 0;
        }
    }

    public void detachSurface() { detachSurface(surfaceId); }

    void detachSurface(long id) {
        if (!attached || id != surfaceId) return;
        attached = false;
        video.surface(null);
        eqPosition = Double.NaN;
        try { mpv.detachSurface(); }
        catch (Exception e) {
            Log.e("allplay", "VO did not stop, terminating as last resort: "+e.getClass().getSimpleName());
            awaitTermination = true;
            destroy();
        }
    }

    /**
     * mpv 네이티브가 유효한지(생성됨·미파괴). 파괴 후 setSubFontSize 등 속성 접근이
     * MPVLib "not initialized"로 크래시하던 것(클린설치 FAIL1)의 공통 게이트.
     * destroy()가 mpv 필드를 null로 만들므로 모든 `if (mpv != null)` 가드가 이와 정합한다.
     */
    public boolean isReady() {
        return mpv != null && !destroyed;
    }

    private boolean awaitTermination;

    public void destroy() {
        if (destroyed) return;
        flushSeek();
        savePosition();
        if(scenes!=null){scenes.hide();scenes=null;}
        mainHandler.removeCallbacks(stopAnalysis);
        preparingSource=null;
        artwork.clear();
        if(video!=null)video.surface(null);
        destroyed = true;
        NativeCore.cancel(metadata);
        NativeCore.cancel(neighbors);
        closing = true;
        if (sInstance == this) sInstance = null;
        ResumeStore.prune(context);
        mpv.interrupt();
        detachSurface();
        visibleOwner = null;
        for (StateListener listener : listeners) listener.onClosed();
        listeners.clear();
        mainHandler.removeCallbacksAndMessages(null);
        // 적대 L2 O205/O5: 포커스·NOISY도 싱글턴 수명과 함께 정리.
        if (noisyReceiver != null) {
            try {
                context.unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignore) {
                // 이미 해제됨 — 무시
            }
            noisyReceiver = null;
        }
        if (focus != null) {
            focus.abandonFocus();
            focus = null;
        }
        java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
        mpv.close(success -> ResumeStore.afterWrites(() -> {
            stopped.countDown();
            mainHandler.post(() -> {
                if(NativeCore.DIAGNOSTICS)Log.i("allplay", "destroyed engine=" + generation + " success=" + success);
                terminationFailed = !success;
                closing = false;
                java.util.ArrayList<Runnable> callbacks = new java.util.ArrayList<>(waiting);
                waiting.clear();
                // Waiters also clear Activity.binding. get() still refuses a failed generation.
                if (!success && callbacks.isEmpty())
                    android.widget.Toast.makeText(context, R.string.restart_required, android.widget.Toast.LENGTH_LONG).show();
                for (Runnable callback : callbacks) callback.run();
            });
        }));
        mpv = null;
        if (awaitTermination) {
            try {
                if (!stopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
                    Log.e("allplay", "Termination pending, Surface retained by native owner");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    public static void copyFontsConf(Context ctx) {
        File dest = new File(ctx.getFilesDir(), "fonts.conf");
        if (dest.exists()) {
            return;
        }
        try (InputStream in = ctx.getAssets().open("fonts.conf")) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) {
                buf.write(buffer, 0, read);
            }
            // 샌드박스에는 ~ 개념이 없으므로 캐시 경로를 앱 캐시 디렉토리로 치환
            String conf = buf.toString("UTF-8").replace("@CACHEDIR@",
                    new File(ctx.getCacheDir(), "fontconfig").getAbsolutePath());
            try (OutputStream out = new FileOutputStream(dest)) {
                out.write(conf.getBytes("UTF-8"));
            }
        } catch (IOException e) {
            Log.e("allplay", "Failed to copy fonts.conf: "+e.getClass().getSimpleName());
        }
    }
}
