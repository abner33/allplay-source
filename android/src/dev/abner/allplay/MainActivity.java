package dev.abner.allplay;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

import dev.abner.allplay.R;

public class MainActivity extends Activity {

    private static final int REQUEST_CODE_OPEN = 1001;
    private static final int REQUEST_CODE_SUB = 1002;
    private static final int REQUEST_APPEND=1003, REQUEST_FOLDER=1004;
    private static final long UNLOCK_FLASH_MS = 1500L;

    // 사용자 설정(Prefs) 반영 필드 — onCreate/onResume에서 로드(마감 트랙 S). 자동숨김 시간·배속 상한.
    private long overlayTimeoutMs = Prefs.DEF_OVERLAY_TIMEOUT_MS;
    private double speedMax = Prefs.DEF_SPEED_MAX;

    private MpvController controller;
    private GestureController gesture;
    private MpvController.StateListener uiStateListener;
    private SurfaceView surfaceView;
    MusicScenes music;
    private PipControls pip;
    private final Folds folds=new Folds();
    private boolean manualSplit;
    WindowLayout.Panes panes=new WindowLayout.Panes(0,0,0,0);
    private boolean small(){return pip!=null && isInPictureInPictureMode();}

    // 오버레이
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private ImageButton btnLock;
    private ImageButton btnUnlock;
    private ImageButton btnPlayPause;
    private ImageButton btnHwdec;
    private View btnAspect;
    private View btnSubtitle;
    private SeekBar seekBar;
    private TextView timeText;
    private TextView durationText;
    private TextView titleText;
    private TextView speedBadge;
    private TextView osdText;
    private View brightnessIndicator;
    private View volumeIndicator;
    private ProgressBar brightnessProgress;
    private ProgressBar volumeProgress;

    // 오디오 모드 패널 (트랙 B)
    private LinearLayout audioPanel;
    private TextView audioArtist;
    private TextView audioAlbum;

    private final Handler handler = new Handler(Looper.getMainLooper());

    // Surface가 붙기 전 재생 요청은 보류 — vo=gpu가 렌더 표면 없이 기동하는 것을 방지.
    private Playable pendingFirst;
    private java.util.List<Playable> pendingRest;   // surface 대기 중 append 보류분(백로그 5)
    private boolean surfaceReady;

    private long surfaceId;
    private long lastPlaylistAttempt;
    private boolean binding;
    private PlayerState pickerTarget;
    private PlayerState bannerTarget;
    // 트랙 이동 방향 판정 + 초기 로드(0) 무OSD 게이트용 이전 pos 캐시.
    private int lastPlaylistPos = -1;

    private double currentSpeed = 1.0;
    private double cachedDuration;
    private boolean userSeeking;

    // 이어보기(백로그 1 · R8 통일): 현재 재생 대상의 이어보기 키 = 원본 URL/URI 문자열.
    // 전 스킴(file·http·content)이 대상 — mpv watch-later 이원 체계를 폐지하고 앱 레벨로 통일했다(R8).
    private String currentResumeKey;
    // 요구2: 현재 트랙의 실제 파일명 캐시(하단 표시용). currentResumeKey 갱신 시 함께 산출 —
    // 매 상태 틱마다 재산출(content 쿼리)하지 않도록 트랙 전환 시점에만 계산한다.
    private String currentFileName = "";
    private boolean overlayVisible = true;
    private boolean paused;
    private boolean eofReached;   // 완주(EOF) 상태 — autoHide 게이트(관찰3): EOF엔 컨트롤을 유지
    // hwdec 상태(D1): 실값 변화 감지용 이전 값 + 버튼 클릭 시 OSD 발행 대기 플래그.
    private String lastHwdecCurrent;
    private boolean hwdecOsdPending;
    // 시크 제스처 중 재생/일시정지 아이콘 깜빡임 억제(I2) — 제스처가 내부 pause/복원 중엔 아이콘 홀드.
    private boolean seekGestureActive;
    private boolean subtitleAdjustMode;   // 자막 조정 모드 (U4)
    private static final int SUB_MODE_OSD_MS = 60000; // 모드 안내 OSD는 종료 전까지 상시
    private boolean audioOnly;          // 현재 오디오 모드 여부 (전환 감지용)
    private boolean activityStarted;
    // 재생 모드(4단): 다음없음·현재반복·순차·랜덤. Prefs 저장·복원. 기본=순차(기존 동작과 동일).
    private ImageButton btnPlaymode;
    private int playbackMode = MpvController.MODE_SEQUENTIAL;

    private final Runnable autoHide = new Runnable() {
        @Override public void run() {
            // EOF(완주)엔 pause와 무관하게 컨트롤을 유지한다(관찰3) — keep-open 상태에서 paused가
            // false로 남아 오버레이가 사라져 재조작이 어려워지던 문제.
            if (!getSystemService(android.view.accessibility.AccessibilityManager.class).isTouchExplorationEnabled()
                    && !empty && errorBox.getVisibility()!=View.VISIBLE && overlayVisible && !paused && !eofReached
                    && (gesture == null || !gesture.isLocked())) {
                hideOverlay();
            }
        }
    };
    private final Runnable osdHide = new Runnable() {
        @Override public void run() { Anim.fadeOsd(osdText, false); }
    };
    private boolean touchExploring() {
        return getSystemService(android.view.accessibility.AccessibilityManager.class).isTouchExplorationEnabled();
    }

    private final android.view.accessibility.AccessibilityManager.TouchExplorationStateChangeListener exploration =
            enabled -> {
                if (gesture != null && gesture.isLocked()) flashUnlock();
            };

    private void stopExploration() {
        getSystemService(android.view.accessibility.AccessibilityManager.class)
                .removeTouchExplorationStateChangeListener(exploration);
        handler.removeCallbacks(unlockFlashHide);
    }

    private final Runnable unlockFlashHide = new Runnable() {
        @Override public void run() {
            if (gesture != null && gesture.isLocked() && !touchExploring()) Anim.hide(btnUnlock);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState!=null && MpvController.peek()==null) {
            startActivity(new Intent(this, LibraryActivity.class));
            finish();
            return;
        }
        if(savedInstanceState!=null){
            external=savedInstanceState.getBoolean("external");
            pickerTarget=new PlayerState();
            pickerTarget.batch=savedInstanceState.getLong("pickerBatch");
            pickerTarget.attempt=savedInstanceState.getLong("pickerAttempt");
            pickerTarget.entry=savedInstanceState.getLong("pickerEntry");
            pickerTarget.engine=savedInstanceState.getLong("pickerEngine");
        }
        AppMaintenance.start(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);
        density=getResources().getDisplayMetrics().density;
        Ui.back(this,this::onBackPressed);
        Ui.immersive(getWindow());

        topBar = findViewById(R.id.top_bar);
        bottomBar = findViewById(R.id.bottom_bar);
        btnLock = findViewById(R.id.btn_lock);
        btnUnlock = findViewById(R.id.btn_unlock);
        btnPlayPause = findViewById(R.id.btn_play_pause);
        btnHwdec = findViewById(R.id.btn_hwdec);
        btnAspect = findViewById(R.id.btn_aspect);
        btnSubtitle = findViewById(R.id.btn_subtitle);
        btnPlaymode = findViewById(R.id.btn_playmode);
        seekBar = findViewById(R.id.seek_bar);
        timeText = findViewById(R.id.time_text);
        durationText = findViewById(R.id.duration_text);
        titleText = findViewById(R.id.title_text);
        speedBadge = findViewById(R.id.speed_badge);
        osdText = findViewById(R.id.osd_text);
        brightnessIndicator = findViewById(R.id.brightness_indicator);
        volumeIndicator = findViewById(R.id.volume_indicator);
        brightnessProgress = findViewById(R.id.brightness_progress);
        volumeProgress = findViewById(R.id.volume_progress);

        audioPanel = findViewById(R.id.audio_panel);
        audioArtist = findViewById(R.id.audio_artist);
        audioAlbum = findViewById(R.id.audio_album);

        // 레거시 status_text는 새 UI에서 미사용
        View statusText = findViewById(R.id.status_text);
        if (statusText != null) statusText.setVisibility(View.GONE);

        MpvController.copyFontsConf(this);
        uiStateListener = new MpvController.StateListener() {
            @Override public void onState(PlayerState state) { if(ownsPlayer())applyState(state); }
            @Override public boolean onFailure(String text) {
                if (!ownsPlayer()) return false;
                if(controller!=null && controller.reportingPlayback)errorBanner(text,false);
                else showOsd(text,4500);
                return true;
            }
            @Override public void onClosed() {

                pendingFirst = null;
                pendingRest = null;
                if (gesture != null) gesture.dispose();
                gesture = null;
                controller = null;
                surfaceId = 0;
                seekGestureActive = userSeeking = false;
                currentResumeKey = null;
                currentFileName = "";
                lastPlaylistPos = -1;
                if (!isFinishing() && !isDestroyed()) {
                    PlayerState idle = new PlayerState();
                    idle.paused = true;
                    applyState(idle);
                }
            }
        };
        playbackMode = Prefs.playbackMode(this);
        updatePlaymodeIcon();

        surfaceView = findViewById(R.id.surface_view);
        music=new MusicScenes(this);
        if(PipControls.supported(this))pip=new PipControls(this,surfaceView);
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                surfaceRetries=0;
                surfaceReady = true;
                if (ownsPlayer()) bindSurface();
                else if(activityStarted)ensureController();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
                // 회전(configChanges로 Activity 재생성 없이 처리) 시 새 표면 크기를 mpv에 통지 —
                // 미통지 시 옛 크기로 렌더돼 화면이 늘어진다.
                if(ownsPlayer() && surfaceId==0 && surfaceRetries==0 && holder.getSurface().isValid())bindSurface();
                if (ownsPlayer()) controller.setSurfaceSize(surfaceId, w, h);
                if(pip!=null && ownsPlayer())pip.update(controller,false);
                updateSubtitlePlacement();
            }
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                handler.removeCallbacks(retrySurface);
                surfaceReady = false;
                if (controller != null) controller.detachSurface(surfaceId);
                surfaceId=0;
            }
        });
        surfaceView.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                return gesture != null && gesture.onTouchEvent(v,ev);
            }
        });

        View controls=findViewById(R.id.controls);
        Ui.insets(this,controls,()->{layoutPlayer();updateSubtitlePlacement();});
        findViewById(android.R.id.content).addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(r-l==or-ol && b-t==ob-ot)return;
            if(or>ol && ob>ot)closeSheets();
            layoutPlayer();
            updateSubtitlePlacement();
        });
        queueControls();
        wireButtons();
        wireSeekBar();


        // 시작 시 컨트롤 노출 → 재생 중이면 3500ms 후 자동 숨김
        scheduleAutoHide();

        ensureController();
        if (savedInstanceState==null) handleIntent(getIntent());
    }

    // --- 버튼 배선 ---

    private LinearLayout errorBox;
    TextView failureText;
    private android.app.Dialog sheet;
    private android.widget.PopupMenu more;
    private boolean external;
    private float density;

    private void closeSheets(){
        if(sheet!=null)sheet.dismiss();
        if(more!=null)more.dismiss();
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration config){
        super.onConfigurationChanged(config);
        density=Ui.rescale(findViewById(R.id.controls),density);
        closeSheets();
        findViewById(R.id.controls).requestApplyInsets();
    }
    @Override public void onBackPressed(){
        switch(WindowLayout.back(sheet!=null && sheet.isShowing(),subtitleAdjustMode,
                gesture!=null && gesture.isKidsLocked(),gesture!=null && gesture.isLocked(),external)){
            case SHEET:closeSheets();break;
            case SUBTITLE:exitSubtitleMode();break;
            case KIDS:showOsd(getString(R.string.osd_kids_lock_hint),2000);break;
            case LOCK:flashUnlock();break;
            case LIBRARY:
                startActivity(new Intent(this,LibraryActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
                finish();
                break;
            case FINISH:finish();break;
        }
    }
    private boolean empty=true;

    void showPlaylist(){
        if(lockGate()||controller==null||!controller.isReady())return;
        sheet=new PlaylistSheet(this,controller);
        sheet.show();
    }
    void showSubtitles(){
        if(lockGate()||audioOnly||mediaGate())return;
        sheet=new SubtitleSheet(this,controller);
        sheet.show();
    }
    boolean shuffled(){return playbackMode==MpvController.MODE_SHUFFLE;}
    void toggleShuffle(){
        playbackMode=shuffled()?MpvController.MODE_SEQUENTIAL:MpvController.MODE_SHUFFLE;
        Prefs.apply(this,Prefs.K_PLAYBACK_MODE,playbackMode);
        controller.applyPlaybackMode(playbackMode);
        if(shuffled())controller.shufflePlaylist();else controller.unshuffle();
        updatePlaymodeIcon();
    }
    void queueCleared(){
        empty=true;
        dismissError();
        showOverlay();
    }
    private void bannerAction(PlayerState target,boolean subtitle,Runnable action){
        if(!ownsPlayer() || target!=bannerTarget)return;
        if(subtitle)controller.subtitleAction(target,action);
        else if(controller.canRetry(target))action.run();
    }
    private void restoreOpen(){
        View open=findViewById(R.id.btn_open);
        LinearLayout panel=findViewById(R.id.empty_panel);
        if(open.getParent()==panel)return;
        ((android.view.ViewGroup)open.getParent()).removeView(open);
        panel.addView(open,1);
        open.setOnClickListener(v->{if(!lockGate())openDocument();});
    }
    private void dismissError(){
        if(errorBox.getVisibility()!=View.VISIBLE)return;
        restoreOpen();
        errorBox.setVisibility(View.GONE);
        arrangeButtons();
        placeLock();
    }
    private void errorBanner(String text,boolean subtitle){
        if(!ownsPlayer())return;
        PlayerState target=controller.getState();
        if(!subtitle && !controller.canRetry(target))return;
        bannerTarget=target;
        restoreOpen();
        errorBox.removeAllViews();
        failureText=Ui.text(this,15,0xffffdfdb);
        failureText.setText(text);
        failureText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE);
        errorBox.addView(failureText);
        LinearLayout actions=Ui.row(this);
        if(subtitle)actions.addView(Ui.button(this,R.string.sub_retry,()->bannerAction(target,true,this::openSubtitle)));
        else{
            actions.addView(Ui.button(this,R.string.action_retry,()->bannerAction(target,false,()->{
                dismissError();
                controller.retryFailed(target);
            })));
            View open=findViewById(R.id.btn_open);
            ((android.view.ViewGroup)open.getParent()).removeView(open);
            open.setOnClickListener(v->bannerAction(target,false,this::openDocument));
            actions.addView(open);
            actions.addView(Ui.button(this,R.string.ui_library,()->bannerAction(target,false,()->{
                startActivity(new Intent(this,LibraryActivity.class));
                finish();
            })));
            if(target.playlistCount>1)
                actions.addView(Ui.button(this,R.string.action_next_file,()->bannerAction(target,false,()->{
                    dismissError();
                    controller.playlistNext();
                })));
        }
        actions.addView(Ui.button(this,R.string.cd_close,()->{dismissError();scheduleAutoHide();}));
        errorBox.addView(Ui.scroll(this,actions));
        errorBox.setVisibility(View.VISIBLE);
        arrangeButtons();
        showOverlay();
    }
    private void queueControls(){
        findViewById(R.id.btn_previous).setOnClickListener(v->{if(!lockGate() && controller!=null){touchReset();controller.playlistPrev();}});
        findViewById(R.id.btn_next).setOnClickListener(v->{if(!lockGate() && controller!=null){touchReset();controller.playlistNext();}});
        findViewById(R.id.btn_queue).setOnClickListener(v->showPlaylist());
        findViewById(R.id.btn_scenes).setOnClickListener(v->{
            if(!lockGate() && music!=null && audioOnly)sheet=music.settings();
        });
        findViewById(R.id.controls).addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->placeLock());
        topBar.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->placeLock());
        bottomBar.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            placeLock();
            updateSubtitlePlacement();
        });
        errorBox=Ui.column(this);
        int pad=Ui.dp(this,8);
        errorBox.setPadding(pad,pad,pad,0);
        errorBox.setBackground(Ui.round(this,0xf549262a,12));
        errorBox.setVisibility(View.GONE);
        bottomBar.addView(errorBox,0);
    }

    void appendFiles(PlayerState target){
        pickerTarget=target;
        try{
            startActivityForResult(MediaIntents.picker(),REQUEST_APPEND);
        }catch(RuntimeException e){showOsd(getString(R.string.msg_cannot_open_picker),1800);}
    }

    void requestFolder(){
        MediaCatalog.Folder folder=controller.folder;
        if(folder!=null && folder.blocked){openSubtitle();return;}
        pickerTarget=controller.getState();
        Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if(folder!=null && folder.initial!=null)
            i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,folder.initial);
        try{startActivityForResult(i,REQUEST_FOLDER);}
        catch(RuntimeException e){showOsd(getString(R.string.msg_cannot_open_picker),1800);}
    }
    private void allowFolder(Uri tree){
        if(!subtitleTarget()){subtitleResult(NativeCore.SUB_CHANGED,null);return;}
        MpvController owner=controller;
        PlayerState active=owner.getState();
        String filename=currentFileName;
        String language=owner.preferred();
        android.os.CancellationSignal signal=owner.folderQuery();
        ResumeStore.folderTask(tree,()->{
            if(signal.isCanceled())return;
            try{MediaCatalog.register(getApplicationContext(),tree,null);}
            catch(RuntimeException e){handler.post(()->showOsd(getString(R.string.lib_folder_error),2500));return;}
            MediaCatalog.NEIGHBORS.execute(()->{
                try{
                    if(signal.isCanceled())return;
                    MediaCatalog cat=new MediaCatalog(this,signal);
                    MediaItem selected=active.source==null?null:cat.resolve(active.source.uri);
                    MediaCatalog.Folder linked=selected==null?null:cat.siblings(selected);
                    MediaCatalog.Folder folder;
                    if(linked!=null && linked.granted)folder=linked;
                    else{
                        folder=new MediaCatalog.Folder();
                        folder.granted=true;
                        folder.initial=MediaCatalog.document(tree);
                        folder.collect(cat.children(tree),"",new MediaItem("",filename,"","",LibraryRules.MOVIE,0,0,0));
                    }
                    NativeCore.SubtitleMatch[] matches=folder.matches(filename,language);
                    handler.post(()->{
                        if(isDestroyed()||isFinishing())return;
                        if(signal.isCanceled()||controller!=owner||!owner.accepts(active)){subtitleResult(NativeCore.SUB_CHANGED,null);return;}
                        owner.publishFolder(folder,matches);
                        if(matches.length==0)showOsd(getString(R.string.sub_no_match),2200);
                        else if(ownsPlayer())showSubtitles();
                    });
                }catch(RuntimeException e){if(!signal.isCanceled())handler.post(()->{if(!signal.isCanceled())showOsd(getString(R.string.lib_folder_error),2500);});}
            });
        });
    }
    private boolean subtitleTarget(){
        return controller!=null && controller.accepts(pickerTarget) && pickerTarget.entry>0;
    }
    void subtitleResult(int code,String name){
        if(isDestroyed()||isFinishing())return;
        if(code==NativeCore.SUB_CHANGED){showOsd(getString(R.string.sub_changed),2500);return;}
        if(code<0){errorBanner(getString(R.string.sub_load_failed),true);return;}
        dismissError();
        showOsd(code==NativeCore.SUB_REPLACED?getString(R.string.sub_replaced)
                :getString(R.string.osd_subtitle_loaded,name),2200);
    }

    private void wireButtons() {
        View btnOpen = findViewById(R.id.btn_open);
        btnOpen.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                openDocument();
            }
        });
        // 롱프레스 = 외부 자막 파일 열기 (Just Player의 '롱프레스=수정자' 관례). 재생 중일 때만 유효.
        btnOpen.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (lockGate()) return true;
                touchReset();
                openSubtitle();
                return true;
            }
        });

        btnPlayPause.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                if (controller != null) controller.togglePause();
            }
        });

        ImageButton btnSeekBack = findViewById(R.id.btn_seek_back);
        btnSeekBack.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                if (controller != null) controller.seekRelative(-10);
            }
        });

        ImageButton btnSeekFwd = findViewById(R.id.btn_seek_fwd);
        btnSeekFwd.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                if (controller != null) controller.seekRelative(10);
            }
        });

        findViewById(R.id.btn_speed).setOnClickListener(v->playerSheet(false));
        findViewById(R.id.quick_sub).setOnClickListener(v->showSubtitles());
        findViewById(R.id.quick_sound).setOnClickListener(v->playerSheet(true));
        findViewById(R.id.quick_list).setOnClickListener(v->showPlaylist());
        speedBadge.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->shortcuts());
        findViewById(R.id.btn_sound).setOnClickListener(v->playerSheet(true));
        findViewById(R.id.btn_playlist).setOnClickListener(v->showPlaylist());
        findViewById(R.id.btn_library).setOnClickListener(v->{startActivity(new Intent(this,LibraryActivity.class));finish();});
        btnHwdec.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                if (mediaGate()) return;   // idle 가짜 피드백 방지(I5)
                controller.cycleHwdec();
                // OSD는 hwdec-current 실값 변화가 도착했을 때 발행(D1) — 즉시 표기는 옛값 위험.
                hwdecOsdPending = true;
            }
        });

        findViewById(R.id.btn_exit).setOnClickListener(v->onBackPressed());

        // 재생 모드 4단 순환: 다음없음 → 현재반복 → 순차 → 랜덤 (탭마다 다음, OSD로 현재 모드 표시).
        btnPlaymode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                cyclePlaybackMode();
            }
        });

        btnAspect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (lockGate()) return;
                touchReset();
                if (mediaGate()) return;   // idle 가짜 피드백 방지(I5)
                controller.cycleAspect();
                updateSubtitlePlacement();
                showOsd(controller.getAspectLabel(), 700);
            }
        });

        findViewById(R.id.btn_settings).setOnClickListener(v->{
            if(lockGate())return;
            touchReset();
            android.widget.PopupMenu menu=new android.widget.PopupMenu(this,v);
            more=menu;
            menu.setOnDismissListener(m->{if(more==m)more=null;});
            android.view.Menu options=menu.getMenu();
            PlayerState target=controller==null?null:controller.getState();
            options.add(R.string.cd_open).setOnMenuItemClickListener(i->{openDocument();return true;});
            if(pip!=null && !audioOnly){
                android.view.MenuItem small=options.add(R.string.ui_pip);
                small.setEnabled(ownsPlayer() && controller.loadedVideo());
                small.setOnMenuItemClickListener(i->{
                    if(ownsPlayer() && controller.accepts(target))openPip();
                    return true;
                });
            }
            if(ownsPlayer() && !empty){
                selectionLabels();
                options.add(getString(R.string.ui_speed)+" "+currentSpeed+"×"+(audioOnly?"":" · "+btnHwdec.getContentDescription()
                        +" · "+btnSubtitle.getContentDescription())).setEnabled(false);
                option(options,manualSplit?R.string.ui_unsplit:R.string.ui_split,target,()->{
                    if(!manualSplit && !splitFits()){
                        showOsd(getString(R.string.split_small),2000);return;
                    }
                    manualSplit=!manualSplit;
                    layoutPlayer();
                    showOverlay();
                });
                if(low || audioOnly){
                    option(options,R.string.ui_sound,target,()->playerSheet(true));
                    option(options,R.string.cd_speed,target,()->playerSheet(false));
                }
                option(options,R.string.ui_cycle_speed,target,()->controller.setSpeed(nextSpeedStep(currentSpeed)));
                if(!audioOnly){
                    option(options,R.string.cd_playmode,target,this::cyclePlaybackMode);
                    if(low){
                        option(options,R.string.pl_list,target,this::showPlaylist);
                        option(options,R.string.cd_subtitle,target,this::showSubtitles);
                        option(options,R.string.cd_aspect,target,()->btnAspect.performClick());
                    }
                    if(controller.loadedVideo())option(options,R.string.ui_quality,target,()->{
                        sheet=new android.app.AlertDialog.Builder(this).setTitle(R.string.ui_quality)
                                .setSingleChoiceItems(new String[]{getString(R.string.quality_default),getString(R.string.quality_high_hint)},Prefs.highVideo(this)?1:0,(dialog,which)->{
                                    if(ownsPlayer() && controller.accepts(target) && controller.loadedVideo())controller.highVideo(which==1);
                                    dialog.dismiss();
                                }).show();
                    });
                    option(options,R.string.ui_sub_adjust,target,this::enterSubtitleMode);
                }
                option(options,R.string.ui_info,target,()->sheet=new android.app.AlertDialog.Builder(this)
                    .setTitle(R.string.ui_info)
                    .setMessage(getString(R.string.ui_detail,titleText.getText(),target.item==null?"":target.item.name,formatTime(target.duration))+controller.videoInfo())
                    .setPositiveButton(R.string.cd_close,null).show());
                option(options,R.string.cd_exit,target,this::exitApp);
            }
            if(lockInMenu || errorBox.getVisibility()==View.VISIBLE)
                options.add(R.string.cd_lock).setOnMenuItemClickListener(item->{lock();return true;});
            options.add(R.string.pl_kids).setOnMenuItemClickListener(item->{
                if(gesture!=null){exitSubtitleMode();gesture.enterKidsLock();}
                return true;
            });
            options.add(R.string.cd_settings).setOnMenuItemClickListener(item->{
                startActivity(new Intent(this,SettingsActivity.class));return true;
            });
            menu.show();
        });

        btnSubtitle.setOnClickListener(v->showSubtitles());
        btnSubtitle.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (lockGate()) return true;
                touchReset();
                if (controller == null || audioOnly) return true;
                if (!controller.hasSubTrack()) {
                    showOsd(getString(R.string.osd_no_subtitle), 900);
                    return true;
                }
                enterSubtitleMode();
                return true;
            }
        });

        btnLock.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { lock(); }
        });
        btnUnlock.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { unlock(); }
        });

        // 프레스 피드백 (클릭 비방해)
        for (int id : new int[]{R.id.btn_open, R.id.btn_seek_back, R.id.btn_play_pause,
                R.id.btn_seek_fwd, R.id.btn_speed, R.id.btn_hwdec, R.id.btn_subtitle,
                R.id.btn_aspect, R.id.btn_settings, R.id.btn_playmode,
                R.id.btn_exit, R.id.btn_lock, R.id.btn_unlock}) {
            Anim.pressFeedback(findViewById(id));
        }
    }

    private boolean scrubCancelled;
    private void resetScrub(){
        userSeeking=false;
        if(!ownsPlayer())return;
        PlayerState s=controller.getState();
        timeText.setText(formatTime(s.timePos));
        seekBar.setProgress(s.duration<=0?0:(int)(s.timePos*1000/s.duration));
    }
    private void wireSeekBar() {
        seekBar.setOnTouchListener((v,e)->{
            if(e.getActionMasked()==android.view.MotionEvent.ACTION_CANCEL)scrubCancelled=true;
            return false;
        });
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            MpvController owner;
            PlayerState origin;
            boolean valid(){
                return !scrubCancelled && ownsPlayer() && owner==controller && owner.accepts(origin)
                        && owner.stillPlaying(origin) && origin.duration>0;
            }
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if(fromUser && userSeeking && valid()){
                    timeText.setText(formatTime(progress / 1000.0 * origin.duration));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                scrubCancelled=false;
                owner=controller;
                origin=ownsPlayer()?owner.getState():null;
                userSeeking=valid();
                cancelAutoHide();
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                if(valid())owner.seekAbsolute(sb.getProgress()/1000.0*origin.duration);
                else resetScrub();
                origin=null;
                scheduleAutoHide();
            }
        });
    }

    // --- 상태 반영 (StateListener) ---

    private void applyState(PlayerState s) {
        if (s == null) return;
        if(userSeeking && (s.event==6 || s.idle)){
            scrubCancelled=true;
            userSeeking=false;
        }
        empty=s.playlistCount==0;
        if(s.idle && !empty && !overlayVisible)showOverlay();
        if(surfaceRetries>3 && (s.fileLoaded || s.restoredLoad || s.reclassified))surfaceUnavailable();
        if(s.fileLoaded || s.restoredLoad || controller==null || !controller.accepts(bannerTarget)){
            bannerTarget=null;
            dismissError();
        }
        if(empty&&!overlayVisible&&!subtitleAdjustMode)showOverlay();
        updateNavigation();
        seekBar.setEnabled(s.seekable);
        if (s.resumeKey != null && !s.resumeKey.equals(currentResumeKey)) {
            currentResumeKey = s.resumeKey;
            currentFileName = fileNameFromKey(currentResumeKey);
        }
        currentSpeed = s.speed;
        boolean wasPaused = paused;
        paused = s.paused;
        eofReached = s.eofReached;
        cachedDuration = s.duration;

        // 시크 제스처가 내부적으로 pause/복원하는 동안엔 아이콘 갱신을 홀드(I2) — 깜빡임 방지.
        if (!seekGestureActive) {
            btnPlayPause.setContentDescription(getString(s.paused || s.eofReached || s.idle?R.string.ui_play:R.string.ui_pause));
            btnPlayPause.setImageResource(s.paused || s.eofReached ? R.drawable.ic_play : R.drawable.ic_pause);
        }

        // hwdec 실값 변화 반영(D1): 아이콘은 항상 실제 상태로, OSD는 사용자 클릭 대기분만 발행.
        if (!java.util.Objects.equals(s.hwdecCurrent, lastHwdecCurrent)) {
            lastHwdecCurrent = s.hwdecCurrent;
            btnHwdec.setImageResource(
                    s.hwdecActive ? R.drawable.ic_hwdec_hw : R.drawable.ic_hwdec_sw);
            if (hwdecOsdPending) {
                hwdecOsdPending = false;
                showOsd(s.hwdecActive
                        ? getString(R.string.osd_decoder_hw, s.hwdecCurrent)
                        : getString(R.string.osd_decoder_sw), 900);
            }
        }

        // 배속 미니 배지(I4): 배속≠1.0일 때만 우측 상단에 소형 표시.
        if(s.fileLoaded || s.event==25 || s.restoredLoad)selectionLabels();
        findViewById(R.id.btn_speed).setContentDescription(getString(R.string.speed_description,s.speed));
        if (s.speed != 1.0 && getResources().getConfiguration().fontScale<=1.4f) {
            speedBadge.setText(String.format(java.util.Locale.US, "%.1fx", s.speed));
            speedBadge.setVisibility(View.VISIBLE);
        } else {
            speedBadge.setVisibility(View.GONE);
        }

        // media-title이 의미 있으면 사용, 숫자뿐("112" 등)·빈값이면 파일명/URI로 폴백(관찰2).
        String title = isMeaningfulTitle(s.mediaTitle) && !(s.source!=null
                && "content".equals(s.source.uri.getScheme()) && Long.toString(s.source.tag).equals(s.mediaTitle)
                && s.item!=null && !s.item.name.startsWith(s.mediaTitle+"."))
                ? s.mediaTitle : titleFromSource();
        titleText.setText(title);

        timeText.setText(formatTime(s.timePos));       // 무애니메이션 (빈도 규범)
        durationText.setText(formatTime(s.duration));
        seekBar.setContentDescription(getString(R.string.ui_time,formatTime(s.timePos)));
        if (!userSeeking) {
            int progress = s.duration > 0 ? (int) (s.timePos / s.duration * 1000) : 0;
            seekBar.setProgress(progress);             // 진행 갱신 무애니메이션
        }

        // 일시정지→재생 "전환 시에만" 자동숨김 타이머 재무장.
        // time-pos 틱(초당 ~4회)마다 재무장하면 타이머가 영원히 발화하지 못한다 (검증 r2 FAIL #2 원인).
        if (overlayVisible && wasPaused && !paused) scheduleAutoHide();

        shortcuts();
        applyPlaylist(s, title);
        if (s.resumedAt > 0) showOsd(getString(R.string.osd_resume, formatTime(s.resumedAt)), 1500);
        applyAudioMode(s, title);
        if(music!=null && ownsPlayer() && !small())music.update(controller,s,title);
        if(pip!=null && ownsPlayer()){
            pip.update(controller,s.fileLoaded || s.reclassified);
            if(small() && s.audioOnly && (s.fileLoaded || s.reclassified)){
                // The music service now owns playback. No empty video window.
                finish();
            }
        }
    }

    private void applyPlaylist(PlayerState s, String baseTitle) {
        boolean isList = s.playlistCount >= 2;
        if (isList && s.playlistPos >= 0) {
            titleText.setText(baseTitle + "  (" + (s.playlistPos + 1) + "/" + s.playlistCount + ")");
        }
        if (s.playlistPos != lastPlaylistPos) {
            int prev = lastPlaylistPos;
            lastPlaylistPos = s.playlistPos;
            // 전환 OSD: 초기 -1→0 로드 진입(prev<0) 및 재생목록 완주 후 pos=-1 진입(EOF에서 mpv가
            // playlist-pos를 -1로 세팅)은 생략 — 양쪽 유효 인덱스 사이 이동일 때만 "(n/m)" 표기.
            boolean changed = lastPlaylistAttempt!=s.attempt;
            lastPlaylistAttempt=s.attempt;
            if (changed && isList && prev >= 0 && s.playlistPos >= 0) {
                if (!audioOnly && gesture!=null)gesture.resetVideoTransform();
                String dir = getString(s.playlistPos > prev
                        ? R.string.osd_track_next : R.string.osd_track_prev);
                showOsd(getString(R.string.osd_track_indicator,
                        dir, s.playlistPos + 1, s.playlistCount), 1200);
            }
        }
    }

    /**
     * 오디오 모드 전환/유지. 메타 패널은 상단 조작부와 함께 표시하고
     * PlaybackService 최초 1회 시작. 비디오 전용 크롬(HW/자막/화면비)은 오디오에서 GONE.
     */
    private void applyAudioMode(PlayerState s, String title) {
        boolean wasAudioOnly = audioOnly;
        audioOnly = s.audioOnly;
        if(wasAudioOnly!=audioOnly){
            osdText.setTextSize(audioOnly?15:22);
        }
        // F02: 비디오 전용 크롬 — 오디오면 GONE, 비디오면 VISIBLE (매 틱 동기화).
        if(wasAudioOnly!=audioOnly)layoutPlayer();
        if(s.event==6 && sheet!=null && !(sheet instanceof PlaylistSheet))sheet.dismiss();
        arrangeButtons();
        if(s.fileLoaded || s.restoredLoad || wasAudioOnly!=audioOnly)updateSubtitlePlacement();

        if (audioOnly) {
            if (s.fileLoaded || s.reclassified) {
                if (controller != null) controller.setSubVisible(false);
            }
            // 메타 바인딩 (매 상태 — 제목/메타 지연 도착 대비, 텍스트 set만이라 저비용)
            ((TextView)findViewById(R.id.audio_title)).setText(title);
            audioArtist.setText(s.artist != null ? s.artist : "");
            audioArtist.setVisibility(
                    s.artist != null && !s.artist.isEmpty() ? View.VISIBLE : View.GONE);
            audioAlbum.setText(s.album != null ? s.album : "");
            audioAlbum.setVisibility(
                    s.album != null && !s.album.isEmpty() ? View.VISIBLE : View.GONE);

            if (!wasAudioOnly) {
                showOverlay();
                // 요구1 견고화: 오디오 모드 진입 시에도 자막 렌더를 끈다(fileLoaded 스냅샷 타이밍과
                // 무관하게 재적용) — 비디오→오디오 전환 등에서 sub-visibility 잔류 방지. 비디오는 아래
                // else 분기에서 복원하므로 회귀 없음.
                if (controller != null) controller.setSubVisible(false);
            }
            // 재생 시작 시 백그라운드 재생용 서비스 기동. 게이트 정본은 서비스 실제 상태 단일화 —
            // 적대 L1 O3/F5-06: Activity 로컬 serviceStarted 이중화 폐지(desync 차단).
            // 적대 L2 O201: 단 신규 기동은 포그라운드(activityStarted)에서만 — 이 경로는 백그라운드
            // 상태 틱(초당 ~4회)에서도 돌아, idle-stop·am stopservice 후 백그라운드
            // startForegroundService 시도가 API31+에서 ForegroundServiceStartNotAllowedException
            // 크래시를 냈다. 백그라운드에서 놓친 재기동은 전면 복귀 onStart가 자가 치유.
            if (!s.idle && activityStarted && !PlaybackService.isRunning()) {
                PlaybackService.start(this);
            }
        } else if (wasAudioOnly) {
            Anim.hide(audioPanel);   // 비디오로 전환 — 패널 숨김, 기존 비디오 UX 복귀
            // 요구1: 오디오→비디오 전환 시 자막 렌더 복원(비디오는 자막 정상 표시 — 회귀 금지).
            if (controller != null) controller.setSubVisible(true);
            // 비디오는 FGS 백그라운드 재생 금지 — 오디오용 서비스만 내리고 mpv는 유지.
            if (PlaybackService.isRunning()) {
                PlaybackService.releaseService(this);
            }
        }
    }


    private void option(android.view.Menu menu,int label,PlayerState target,Runnable action){
        menu.add(label).setOnMenuItemClickListener(i->{
            if(ownsPlayer() && controller.accepts(target))action.run();
            return true;
        });
    }
    private void playerSheet(boolean sound){
        if(lockGate() || mediaGate())return;
        sheet=new PlayerSheet(this,controller,sound);
        sheet.show();
    }
    boolean openPip(){
        if(pip==null || !ownsPlayer() || !controller.loadedVideo())return false;
        closeSheets();
        pip.update(controller,true);
        if(pip.enter())return true;
        showOsd(getString(R.string.ui_no_pip),2400);
        return false;
    }
    @Override protected void onUserLeaveHint(){
        super.onUserLeaveHint();
        if(pip!=null && !small())pip.leave();
    }
    volatile boolean pipCallbackActive;
    @Override public void onPictureInPictureModeChanged(boolean inPip,android.content.res.Configuration config){
        super.onPictureInPictureModeChanged(inPip,config);
        pipCallbackActive=inPip;
        if(surfaceView==null)return;
        closeSheets();
        if(inPip){
            external=false;
            cancelAutoHide();
            exitSubtitleMode();
        }
        findViewById(R.id.controls).setVisibility(inPip?View.GONE:View.VISIBLE);
        if(ownsPlayer())controller.smallVideo(inPip);
        layoutPlayer();
        if(!inPip && activityStarted){
            showOverlay();
            findViewById(R.id.controls).requestApplyInsets();
        }
        updateSubtitlePlacement();
    }
    private boolean low,side;
    private void foldChanged(){
        closeSheets();
        layoutPlayer();
        updateSubtitlePlacement();
        if(!small())showOverlay();
    }
    private boolean splitFits(){
        View root=findViewById(android.R.id.content),c=findViewById(R.id.controls);
        float d=getResources().getDisplayMetrics().density;
        int w=(int)((root.getWidth()-c.getPaddingLeft()-c.getPaddingRight())/d);
        int h=(int)((root.getHeight()/2-c.getPaddingTop()-c.getPaddingBottom())*2/d);
        return WindowLayout.canSplit(w,h);
    }
    private void selectionLabels(){
        if(!ownsPlayer())return;
        String decoder=controller.getState().hwdecActive?getString(R.string.decoder_hw):getString(R.string.decoder_sw);
        btnHwdec.setContentDescription(getString(R.string.decoder_description,decoder));
        String sub=getString(R.string.subtitle_description,controller.getSubVisible()?controller.getSubLabel():getString(R.string.subtitle_hidden));
        btnSubtitle.setContentDescription(sub);
        findViewById(R.id.quick_sub).setContentDescription(sub);
    }
    private int shortcutWidth,shortcutHeight;
    private void shortcuts(){
        float d=getResources().getDisplayMetrics().density;
        int badge=speedBadge.getVisibility()==View.VISIBLE?Math.round(speedBadge.getWidth()/d)+12:0;
        int n=audioOnly || empty?0:WindowLayout.shortcuts(shortcutWidth,shortcutHeight,badge);
        findViewById(R.id.quick_sub).setVisibility(n>=1?View.VISIBLE:View.GONE);
        findViewById(R.id.quick_sound).setVisibility(n>=2?View.VISIBLE:View.GONE);
        findViewById(R.id.quick_list).setVisibility(n>=3?View.VISIBLE:View.GONE);
    }
    private void layoutPlayer(){
        View root=findViewById(android.R.id.content);
        int fullW=root.getWidth(),fullH=root.getHeight();
        if(fullW<=0 || fullH<=0)return;
        android.graphics.Rect rect=folds.hinge;
        boolean folded=rect!=null && !small();
        if(rect==null)rect=new android.graphics.Rect();
        if(manualSplit && !splitFits())manualSplit=false;
        panes=WindowLayout.panes(fullW,fullH,rect.left,rect.top,rect.right,rect.bottom,
                folded,manualSplit && !small());
        View controls=findViewById(R.id.controls);
        android.widget.FrameLayout.LayoutParams frame=(android.widget.FrameLayout.LayoutParams)controls.getLayoutParams();
        if(frame.leftMargin!=panes.left || frame.topMargin!=panes.top){
            frame.leftMargin=panes.left;
            frame.topMargin=panes.top;
            controls.setLayoutParams(frame);
        }
        android.widget.FrameLayout.LayoutParams video=(android.widget.FrameLayout.LayoutParams)surfaceView.getLayoutParams();
        int vw=panes.divided()?panes.mediaWidth:-1,vh=panes.divided()?panes.mediaHeight:-1;
        if(video.width!=vw || video.height!=vh){
            video.width=vw;video.height=vh;
            video.gravity=android.view.Gravity.LEFT|android.view.Gravity.TOP;
            surfaceView.setLayoutParams(video);
        }
        int w=fullW-panes.left-controls.getPaddingLeft()-controls.getPaddingRight();
        int h=fullH-panes.top-controls.getPaddingTop()-controls.getPaddingBottom();
        if(w<=0 || h<=0)return;
        WindowLayout.Size size=Ui.size(root);
        low=h<Ui.dp(this,320) || (!panes.divided() && size==WindowLayout.Size.LOW);
        side=!panes.divided() && audioOnly && size!=WindowLayout.Size.COMPACT && w>=Ui.dp(this,488);
        int split=side?Math.min(w-Ui.dp(this,280),Math.round(w*(size==WindowLayout.Size.EXPANDED?.55f:.5f))):0;
        for(int id:new int[]{R.id.music_surface,R.id.audio_placeholder}){
            View image=findViewById(id);
            android.widget.FrameLayout.LayoutParams p=(android.widget.FrameLayout.LayoutParams)image.getLayoutParams();
            if(p.width==vw && p.height==vh)continue;
            p.width=vw;
            p.height=vh;
            p.gravity=android.view.Gravity.LEFT|android.view.Gravity.TOP;
            image.setLayoutParams(p);
        }
        android.widget.FrameLayout.LayoutParams osd=(android.widget.FrameLayout.LayoutParams)osdText.getLayoutParams();
        osd.gravity=side || panes.divided()?android.view.Gravity.LEFT|android.view.Gravity.TOP:
                audioOnly?android.view.Gravity.TOP|android.view.Gravity.CENTER_HORIZONTAL:android.view.Gravity.CENTER;
        osd.leftMargin=side?controls.getPaddingLeft()+Ui.dp(this,12):0;
        osd.topMargin=side?controls.getPaddingTop()+Ui.dp(this,12):panes.divided()?0:audioOnly?Ui.dp(this,108):0;
        osdText.setMaxWidth(side?split-Ui.dp(this,24):panes.divided()?vw:Math.min(w,Ui.dp(this,420)));
        osdText.setLayoutParams(osd);
        for(View v:new View[]{topBar,bottomBar,audioPanel}){
            android.widget.FrameLayout.LayoutParams p=(android.widget.FrameLayout.LayoutParams)v.getLayoutParams();
            p.leftMargin=split;
            p.width=side?w-split:Math.min(w,Ui.dp(this,720));
            p.gravity=(v==bottomBar?android.view.Gravity.BOTTOM:android.view.Gravity.TOP)
                    |(side?android.view.Gravity.LEFT:android.view.Gravity.CENTER_HORIZONTAL);
            v.setLayoutParams(p);
        }
        float density=getResources().getDisplayMetrics().density;
        shortcutWidth=Math.round(Math.min(w-split,Ui.dp(this,720))/density);
        shortcutHeight=Math.round(h/density);
        shortcuts();
        LinearLayout playback=findViewById(R.id.playback);
        int heightDp=Math.round(h/density);
        boolean inline=WindowLayout.inline(low,side,shortcutWidth,heightDp);
        boolean middle=side && heightDp>=222;
        titleText.setVisibility(middle?View.INVISIBLE:View.VISIBLE);
        TextView large=findViewById(R.id.audio_title);
        large.setVisibility(middle?View.VISIBLE:View.GONE);
        large.setMaxLines(heightDp>=310?2:1);
        large.setTextSize(heightDp>=310?24:19);
        audioPanel.setPaddingRelative(Ui.dp(this,middle?20:64),0,Ui.dp(this,18),0);
        android.widget.FrameLayout.LayoutParams meta=(android.widget.FrameLayout.LayoutParams)audioPanel.getLayoutParams();
        meta.topMargin=Ui.dp(this,middle?56:54);
        meta.bottomMargin=middle?Ui.dp(this,inline?72:120):0;
        meta.height=middle?-1:-2;
        audioPanel.setGravity(middle?android.view.Gravity.CENTER_VERTICAL:android.view.Gravity.TOP);
        audioPanel.setLayoutParams(meta);
        playback.setOrientation(inline?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        findViewById(R.id.timeline).setLayoutParams(new LinearLayout.LayoutParams(inline?0:-1,-2,inline?1:0));
        findViewById(R.id.transport).setLayoutParams(new LinearLayout.LayoutParams(inline?-2:-1,-2));
        boolean times=!inline || w-split>=Ui.dp(this,610);
        timeText.setVisibility(times?View.VISIBLE:View.GONE);
        durationText.setVisibility(times?View.VISIBLE:View.GONE);
        arrangeButtons();
        placeLock();
    }

    private void shade(int id,int height,int top){
        View v=findViewById(id);
        android.widget.FrameLayout.LayoutParams p=(android.widget.FrameLayout.LayoutParams)v.getLayoutParams();
        if(p.height!=height || p.leftMargin!=panes.left || p.topMargin!=top){
            p.height=height;p.leftMargin=panes.left;p.topMargin=top;v.setLayoutParams(p);
        }
        v.setVisibility(overlayVisible && !small()?View.VISIBLE:View.GONE);
    }
    private void shades(){
        findViewById(R.id.shade_side).setVisibility(side && overlayVisible && !small()?View.VISIBLE:View.GONE);
        View c=findViewById(R.id.controls);
        shade(R.id.shade_top,topBar.getHeight()+c.getPaddingTop(),panes.top);
        shade(R.id.shade_bottom,bottomBar.getHeight()+c.getPaddingBottom(),0);
    }
    private boolean lockInMenu;
    private void placeLock(){
        shades();
        View controls=findViewById(R.id.controls);
        int room=controls.getHeight()-controls.getPaddingTop()-controls.getPaddingBottom();
        int margin=bottomBar.getHeight()+Ui.dp(this,4);
        lockInMenu=room<margin+topBar.getHeight()+Ui.dp(this,48);
        android.widget.FrameLayout.LayoutParams p=(android.widget.FrameLayout.LayoutParams)btnLock.getLayoutParams();
        if(p.bottomMargin!=margin){p.bottomMargin=margin;btnLock.setLayoutParams(p);}
        if(!overlayVisible || small() || gesture!=null && (gesture.isLocked() || gesture.isKidsLocked()))return;
        if(lockInMenu || errorBox.getVisibility()==View.VISIBLE){
            btnLock.animate().cancel();
            btnLock.setVisibility(View.GONE);
        }else if(btnLock.getVisibility()!=View.VISIBLE)Anim.show(btnLock);
    }

    private void arrangeButtons(){
        boolean error=errorBox.getVisibility()==View.VISIBLE;
        boolean vacant=empty && !error && !subtitleAdjustMode && (gesture==null || !gesture.isLocked() && !gesture.isKidsLocked());
        findViewById(R.id.empty_panel).setVisibility(vacant?View.VISIBLE:View.GONE);
        findViewById(R.id.playback).setVisibility(vacant || error?View.GONE:View.VISIBLE);
        findViewById(R.id.tools_scroll).setVisibility(audioOnly || low || empty || error?View.GONE:View.VISIBLE);
        for(int id:new int[]{R.id.btn_seek_back,R.id.btn_seek_fwd})findViewById(id).setVisibility(audioOnly?View.GONE:View.VISIBLE);
        btnPlaymode.setVisibility(audioOnly?View.VISIBLE:View.GONE);
        findViewById(R.id.btn_queue).setVisibility(audioOnly?View.VISIBLE:View.GONE);
        btnHwdec.setVisibility(audioOnly?View.GONE:View.VISIBLE);
        findViewById(R.id.btn_scenes).setVisibility(audioOnly?View.VISIBLE:View.GONE);
    }

    private SubtitleSheet preview;
    void subtitlePreview(SubtitleSheet view,boolean visible){
        if(!visible)selectionLabels();
        if(visible)preview=view;
        else if(preview==view)preview=null;
        updateSubtitlePlacement();
    }
    void updateSubtitlePlacement(){
        shades();
        if(!ownsPlayer() || audioOnly)return;
        int height=surfaceView.getHeight();
        controller.subtitleWindow(surfaceView.getWidth(),height);
        View controls=findViewById(R.id.controls);
        if(small()){controller.safeSubtitles(0,0,height,100);return;}
        int inset=panes.top>0?0:controls.getPaddingBottom();
        int limit=preview==null || panes.divided()?150:51;
        if(height>0){
            int above=inset;
            if(!panes.divided() && overlayVisible)above+=bottomBar.getHeight()+Ui.dp(this,8);
            if(above>0)limit=Math.min(limit,Math.max(0,100*(height-above)/height));
        }
        int sideMargin=Math.max(controls.getPaddingLeft(),panes.left>0?0:controls.getPaddingRight());
        controller.safeSubtitles(controls.getPaddingTop(),sideMargin,height,limit);
    }

    // --- 종료(기능1) ---

    /**
     * 앱 완전 종료. 백그라운드에 아무것도 남기지 않는다:
     *  - PlaybackService 실행 중이면 STOP(→ doStop: 세션 release·포커스 abandon·리시버 해제·
     *    controller.destroy·알림 제거·stopSelf)로 서비스·알림·mpv를 한 번에 정리한다.
     *  - 서비스 미실행(비디오 등)이면 여기서 직접 controller.destroy()로 mpv를 정리한다.
     *  - finishAndRemoveTask로 Activity 종료 + 최근앱 목록에서도 제거.
     * onDestroy의 `isFinishing() && !isRunning()` 게이트가 중복 파괴를 막고, destroy()도 멱등이라 안전.
     */
    private void exitApp() {
        if (PlaybackService.isRunning()) {
            PlaybackService.stopService(this);   // 서비스가 controller 파괴 소유권 행사(알림 제거 포함)
        } else if (controller != null) {
            controller.removeStateListener(uiStateListener);
            controller.destroy();
        }
        if (isTaskRoot()) finishAndRemoveTask(); else finish();
    }

    // --- 재생 모드 4단 순환(기능2) ---

    /** 다음 모드로 순환 → mpv 배선 적용 → Prefs 저장 → 아이콘·OSD 갱신. 셔플 진입 시 재생목록 뒤섞기. */
    private void cyclePlaybackMode() {
        if(shuffled()&&controller!=null)controller.unshuffle();
        playbackMode = (playbackMode + 1) % 4;
        Prefs.apply(this, Prefs.K_PLAYBACK_MODE, playbackMode);
        if (controller != null) {
            controller.applyPlaybackMode(playbackMode);
            // 셔플 진입: 재생목록(2개 이상)을 무작위로 뒤섞고 이어보기 키를 새 순서에 맞게 재정렬.
            // ponytail: 재생목록 없이 셔플 모드로 재시작하면 다음 재생목록은 이미 셔플되지 않는다 —
            //           모드 버튼 재탭 시 뒤섞이므로 개인용 앱에선 허용(옵션은 복원되어 loop-playlist=inf 유지).
            if (playbackMode == MpvController.MODE_SHUFFLE && controller.playlistCount() >= 2) {
                lastPlaylistPos = -1;
                controller.shufflePlaylist();
            }
        }
        updatePlaymodeIcon();
        if(pip!=null && ownsPlayer())pip.update(controller,true);
        showOsd(getString(playmodeOsdRes(playbackMode)), 900);
    }

    private void updateNavigation(){
        for(int dir:new int[]{-1,1}){
            View button=findViewById(dir<0?R.id.btn_previous:R.id.btn_next);
            boolean enable=controller!=null && controller.canMove(dir);
            button.setEnabled(enable);
            button.setAlpha(enable?1f:.4f);
        }
    }
    private void updatePlaymodeIcon() {
        updateNavigation();
        if (btnPlaymode == null) return;
        int res;
        switch (playbackMode) {
            case MpvController.MODE_NONE:        res = R.drawable.ic_mode_none; break;
            case MpvController.MODE_REPEAT_ONE:  res = R.drawable.ic_mode_repeat_one; break;
            case MpvController.MODE_SHUFFLE:     res = R.drawable.ic_mode_shuffle; break;
            default:                             res = R.drawable.ic_mode_sequential; break;
        }
        btnPlaymode.setImageResource(res);
        btnPlaymode.setContentDescription(getString(playmodeOsdRes(playbackMode)));
    }

    private int playmodeOsdRes(int mode) {
        switch (mode) {
            case MpvController.MODE_NONE:        return R.string.osd_mode_none;
            case MpvController.MODE_REPEAT_ONE:  return R.string.osd_mode_repeat_one;
            case MpvController.MODE_SHUFFLE:     return R.string.osd_mode_shuffle;
            default:                             return R.string.osd_mode_sequential;
        }
    }

    // --- 오버레이 상태머신 ---

    private void showOverlay() {
        // 잠금 중에는 오버레이를 재표시하지 않는다(FAIL2/관찰3) — 오디오 전환 등 다른 경로의
        // showOverlay 호출이 잠금 중 버튼을 노출시켜 오작동하던 것을 차단.
        if (small() || gesture != null && (gesture.isLocked() || gesture.isKidsLocked())) return;
        overlayVisible = true;
        selectionLabels();
        updateSubtitlePlacement();
        Anim.show(topBar);
        if(audioOnly)Anim.show(audioPanel);
        Anim.show(bottomBar);
        if(lockInMenu || errorBox.getVisibility()==View.VISIBLE){
            btnLock.animate().cancel();
            btnLock.setVisibility(View.GONE);
        }else Anim.show(btnLock);
        // 컨테이너 단일 진입만 유지(I1) — staggerIn과 이중 알파 겹침 제거("one clean entrance").
        scheduleAutoHide();
    }

    private void hideOverlay() {
        overlayVisible = false;
        cancelAutoHide();
        Anim.hide(topBar);
        if(audioOnly)Anim.hide(audioPanel);
        Anim.hide(bottomBar);
        updateSubtitlePlacement();
        Anim.hide(btnLock);
    }

    private void toggleOverlay() {
        if (panes.divided())return;
        if (overlayVisible && !empty && errorBox.getVisibility()!=View.VISIBLE) hideOverlay(); else showOverlay();
    }

    private void scheduleAutoHide() {
        handler.removeCallbacks(autoHide);
        if(!panes.divided() && !small())handler.postDelayed(autoHide, overlayTimeoutMs);
    }

    private void cancelAutoHide() {
        handler.removeCallbacks(autoHide);
    }

    /** 탭/버튼 조작 시 자동숨김 타이머 리셋. */
    private void touchReset() {
        if (overlayVisible) scheduleAutoHide();
    }

    /**
     * 미디어 미로드 상태에서 배속/디코더/화면비 버튼의 가짜 피드백 차단(I5).
     * @return true면 미디어 없음 → 안내 OSD 표시하고 호출측은 즉시 return.
     */
    private boolean mediaGate() {
        if (controller != null && controller.hasMediaLoaded()) return false;
        showOsd(getString(R.string.osd_open_file_first), 900);
        return true;
    }

    /**
     * 배속 버튼 순환 다음 값 — 계단 {1.0,1.5,2.0,3.0,4.0} 중 speedMax 이하만 사용하고 말미에서 1.0으로 복귀.
     * speedMax=2.0(기본)이면 1.0→1.5→2.0→1.0으로 기존 동작과 동일. 상한이 높으면 3.0·4.0까지 확장.
     */
    private double nextSpeedStep(double cur) {
        double[] ladder = {1.0, 1.5, 2.0, 3.0, 4.0};
        for (double s : ladder) {
            if (s > cur + 1e-6 && s <= speedMax + 1e-6) return s;
        }
        return 1.0;
    }

    /**
     * 사용자 설정을 (재)로드해 소비 지점에 반영(마감 트랙 S). onResume(설정 화면 복귀 포함)에서 호출.
     *  - overlayTimeoutMs: 다음 scheduleAutoHide부터 적용.
     *  - speedMax: 다음 배속 버튼 클릭부터 적용.
     *  - GestureController: 점프초·가속제수·볼륨밝기감도·더블탭존.
     *  - sub-font-size: 런타임 속성으로 즉시 반영(같은 값 재적용 무해).
     */
    MusicScenes scenes(){return music;}
    private void reloadPrefs() {
        overlayTimeoutMs = Prefs.overlayTimeoutMs(this);
        speedMax = Prefs.speedMax(this);
        if(music!=null)music.reload();
        if (gesture != null) gesture.reloadPrefs();
        // FAIL1: 백그라운드에서 서비스가 mpv 싱글턴을 파괴(idle-stop)한 뒤 이 Activity가 다시 전면으로
        // 오면 controller는 non-null이지만 mpv 네이티브는 파괴된 상태다. isReady() 게이트로 파괴된
        // controller에 setSubFontSize를 호출해 "MPVLib not initialized"로 크래시하던 것을 차단한다.
        // (설정값 반영은 다음 재생/즉시적용으로 충분 — mpv create()의 초기 sub-font-size가 기본선.)
        if (controller != null && controller.isReady()) {
            controller.setSubFontSize(Prefs.subFontSize(this));
            controller.applySubScale();
            updateSubtitlePlacement();
        }
    }

    // --- 자막 조정 모드 (U4) ---

    void enterSubtitleMode() {
        // F02: 오디오에선 자막 조정 진입 금지 — setSubVisible(true)가 오디오 자막 숨김을 깨지 않게.
        if (gesture == null || controller == null || audioOnly) return;
        subtitleAdjustMode = true;
        controller.setSubVisible(true);   // 조정 대상이 보이도록 강제
        gesture.setSubtitleMode(true);
        hideOverlay();                    // 자막이 가리지 않게 컨트롤 숨김
        showOsd(getString(R.string.osd_subtitle_mode), SUB_MODE_OSD_MS);
    }

    private void exitSubtitleMode() {
        if (!subtitleAdjustMode) return;
        subtitleAdjustMode = false;
        if (gesture != null) gesture.setSubtitleMode(false);
        showOsd(getString(R.string.osd_subtitle_mode_exit), 700);
        showOverlay();
    }

    // --- 잠금 ---

    private void lock() {
        exitSubtitleMode();   // 자막 모드 중 잠금 시 상태 정리
        if (gesture != null) gesture.setLocked(true);
        // 즉시 GONE — Anim.hide의 180ms 퇴장 창 동안 오버레이 버튼이 눌리던 문제 차단(FAIL2).
        overlayVisible = false;
        cancelAutoHide();
        topBar.setVisibility(View.GONE);
        audioPanel.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
        btnLock.setVisibility(View.GONE);
        updateSubtitlePlacement();
        flashUnlock();
    }

    private void unlock() {
        if (gesture != null) gesture.setLocked(false);
        handler.removeCallbacks(unlockFlashHide);
        Anim.hide(btnUnlock);
        showOverlay();
    }

    /** 잠금 안내 자물쇠 잠깐 표시 후 자동 숨김. */
    private void flashUnlock() {
        Anim.show(btnUnlock);
        handler.removeCallbacks(unlockFlashHide);
        if (!touchExploring()) handler.postDelayed(unlockFlashHide, UNLOCK_FLASH_MS);
        else btnUnlock.post(() -> {
            if (btnUnlock.isShown() && gesture != null && gesture.isLocked() && touchExploring())
                btnUnlock.performAccessibilityAction(
                        android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
        });
    }

    /**
     * 오버레이 버튼 공통 잠금 게이트(FAIL2 이중 방어). 잠금 중이면 조작을 무시하고 자물쇠를 깜빡인다.
     * @return true면 잠금 상태 → 호출측은 즉시 return.
     */
    private boolean lockGate() {
        if (gesture != null && gesture.isLocked()) { flashUnlock(); return true; }
        return false;
    }

    // --- OSD ---

    void showOsd(String text, int timeoutMs) {
        osdText.setText(text);
        Anim.fadeOsd(osdText, true);
        handler.removeCallbacks(osdHide);
        if(!subtitleAdjustMode)handler.postDelayed(osdHide, timeoutMs);
    }

    // --- GestureController.Listener ---

    private final class GestureListener implements GestureController.Listener {
        @Override public void onSceneSwipe(int direction){
            if(audioOnly && music!=null)music.swipe(direction);
        }
        @Override public void onSingleTap() { toggleOverlay(); }

        @Override public void onOsd(String text, int timeoutMs) {
            // 자막 조정 모드 중에는 제스처 OSD가 모드 안내를 덮으므로 "탭=종료" 접미사를 붙여
            // 종료 방법을 상시 노출한다(I3) — 별도 상시 배지 없이 최소 해법.
            showOsd(subtitleAdjustMode
                    ? getString(R.string.osd_subtitle_exit_suffix, text) : text, timeoutMs);
        }

        @Override public void onSeekGestureActive(boolean active) {
            // 시크 제스처가 내부 pause/복원 중엔 아이콘 홀드(I2). 종료 시 다음 상태 틱이 실값 반영.
            seekGestureActive = active;
        }

        @Override public void onIndicator(boolean brightness, int percent) {
            if (brightness) {
                brightnessProgress.setProgress(percent);
                Anim.fadeOsd(brightnessIndicator, true);
                Anim.fadeOsd(volumeIndicator, false);
            } else {
                volumeProgress.setProgress(percent);
                Anim.fadeOsd(volumeIndicator, true);
                Anim.fadeOsd(brightnessIndicator, false);
            }
        }

        @Override public void onIndicatorHide() {
            Anim.fadeOsd(brightnessIndicator, false);
            Anim.fadeOsd(volumeIndicator, false);
        }

        @Override public void onLockedInteraction() {
            flashUnlock();
        }

        @Override public void onSubtitleModeExit() { exitSubtitleMode(); }

        @Override public void onKidsLockChanged(boolean engaged) {
            if (engaged) {
                // 모든 컨트롤(일반 잠금의 자물쇠·해제 버튼 포함)을 즉시 숨김 — Kids Lock엔 해제 UI가 없다.
                overlayVisible = false;
                cancelAutoHide();
                handler.removeCallbacks(unlockFlashHide);
                topBar.setVisibility(View.GONE);
                audioPanel.setVisibility(View.GONE);
                bottomBar.setVisibility(View.GONE);
                btnLock.setVisibility(View.GONE);
                btnUnlock.setVisibility(View.GONE);
                updateSubtitlePlacement();
            } else {
                // 4모서리 시계방향 해제 성공 → 오버레이 복귀.
                showOverlay();
            }
        }
    }



    void openDocument() {
        try {
            Intent intent = MediaIntents.picker();
            startActivityForResult(intent, REQUEST_CODE_OPEN);
        } catch (Exception e) {
            Log.e("allplay", "Failed to open document chooser: "+e.getClass().getSimpleName());
            Toast.makeText(this, getString(R.string.msg_cannot_open_picker),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** 외부 자막 열기 (btn_open 롱프레스). 재생 중이 아니면 안내만. */
    void openSubtitle() {
        if (controller == null || !controller.hasMediaLoaded()) {
            showOsd(getString(R.string.osd_not_playing), 900);
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);   // 자막 mime은 파편화돼 있어 전체 허용
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            pickerTarget=controller.getState();
            startActivityForResult(intent, REQUEST_CODE_SUB);
        } catch (Exception e) {
            Log.e("allplay", "Failed to open subtitle chooser: "+e.getClass().getSimpleName());
            Toast.makeText(this, getString(R.string.msg_cannot_open_picker),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 선택된 자막을 mpv에 로드. 이어보기(ResumeStore)와 무관 — currentResumeKey를 건드리지 않는다.
     * 성공 판별: sub-add 전후 자막 트랙 수 비교(sub-add는 실패해도 조용할 수 있음).
     */
    private void addSubtitle(Uri uri){addSubtitle(uri,null);}
    private void addSubtitle(Uri uri,Uri second) {
        if(!subtitleTarget()){subtitleResult(NativeCore.SUB_CHANGED,null);return;}
        PlayerState target=pickerTarget;
        pickerTarget=null;
        MpvController owner=controller;
        try {
            (NativeCore.isLocal(uri)?NativeCore.LOCAL_METADATA:NativeCore.METADATA).execute(()->{
                String first=displayName(uri),other=second==null?"":displayName(second);
                boolean swap=other.toLowerCase(java.util.Locale.ROOT).endsWith(".idx");
                String name=swap?other:first;
                String mate=swap?first:other;
                String key=new MediaCatalog(this,new android.os.CancellationSignal()).pickedSubtitleKey(swap?second:uri,name);
                handler.post(()->{
                    if(isDestroyed()||isFinishing())return;
                    if(owner!=controller||!owner.accepts(target)){
                        subtitleResult(NativeCore.SUB_CHANGED,null);return;
                    }
                    boolean idx=name.toLowerCase(java.util.Locale.ROOT).endsWith(".idx");
                    if((idx || second!=null) && (!idx || !mate.equalsIgnoreCase(name.substring(0,name.length()-4)+".sub"))){
                        errorBanner(getString(R.string.sub_missing_pair),true);return;
                    }
                    owner.addSubtitle((swap?second:uri).toString(),second==null?null:(swap?uri:second).toString(),
                            name,null,key,rc->subtitleResult(rc,name));
                });
            });
        }catch(java.util.concurrent.RejectedExecutionException busy){subtitleResult(-1,null);}
    }

    private String displayName(Uri uri) {
        if ("content".equals(uri.getScheme())) {
            try (android.database.Cursor c = getContentResolver().query(
                    uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.isEmpty()) return n;
                }
            } catch (Exception ignore) { /* 폴백 사용 */ }
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : getString(R.string.label_subtitle_default);
    }

    // Numeric titles are valid. The caller filters synthetic stream IDs.
    private boolean isMeaningfulTitle(String t) {
        if (t == null || t.isEmpty() || t.startsWith("allplay://")) return false;
        return true;
    }

    /**
     * 요구2: 이어보기 키에서 실제 파일명을 산출(재사용). 트랙 전환 시점에만 호출 → 캐시(currentFileName).
     *  - content 키: stableContentKey가 만든 "name:파일명|size:바이트" 형태 → 파일명만 추출(쿼리 없음).
     *  - file/http 키: URI 문자열 → 마지막 경로 세그먼트(자동 디코드). content 폴백 URI면 DISPLAY_NAME 조회.
     */
    private String fileNameFromKey(String key) {
        if (key == null || key.isEmpty()) return "";
        if (key.startsWith("name:")) {
            int bar = key.indexOf("|size:");
            return bar > 5 ? key.substring(5, bar) : key.substring(5);
        }
        try {
            Uri u = Uri.parse(key);
            String last = u.getLastPathSegment();
            if (last != null && !last.isEmpty()) return last;
        } catch (Exception ignore) { /* 폴백: 키 원문 */ }
        return key;
    }

    /**
     * 제목 폴백(관찰2): media-title이 무의미(fd 번호 등 숫자뿐·빈값)일 때 실제 파일명으로 폴백한다.
     * 하단 audio_filename과 동일한 {@link #fileNameFromKey}로 산출 — 이어보기 키가 앱 내부
     * 형식("name:파일명|size:바이트")·content·file/http 어느 것이든 실제 파일명으로 해석한다.
     * (근본수정, S25 실증) 과거엔 이 내부 키를 displayName(Uri.parse(...))에 직접 넘겼는데,
     * "name:..." 키는 scheme="name"의 불투명 URI라 content 분기·경로 세그먼트 어디에도 걸리지 않아
     * displayName의 최종 폴백 문자열 label_subtitle_default("자막")이 곡 제목으로 새어 나왔다
     * (mp3 제목이 fd://102 → media-title="102" → 숫자뿐 → 이 폴백 → "자막"). 키가 없거나
     * 해석 불가하면 앱 이름.
     */
    private String titleFromSource() {
        String fn = fileNameFromKey(currentResumeKey);
        return fn != null && !fn.isEmpty() ? fn : getString(R.string.app_name);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    // Only a one-use, process-local handoff can carry a destructive restart.
    // An exported VIEW/SEND never supplies private playback options.
    private static Playable libraryRequest;
    private static String libraryAction;
    static Intent fromLibrary(android.content.Context context,MediaItem item,boolean restart){
        libraryRequest=new Playable(Uri.parse(item.url),item.folder,true,restart);
        libraryRequest.mime=item.mime==null?"":item.mime;
        libraryAction=context.getPackageName()+".play."+java.util.UUID.randomUUID();
        return new Intent(context,MainActivity.class).setAction(libraryAction);
    }

    private void handleIntent(Intent intent) {
        if (intent==null) return;
        String a=intent.getAction();
        external=Intent.ACTION_VIEW.equals(a) || Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a);
        if(libraryRequest!=null && libraryAction.equals(a)){
            pendingFirst=libraryRequest;
            libraryRequest=null;
            libraryAction=null;
            pendingRest=java.util.Collections.emptyList();
            lastPlaylistPos=-1;
            ensureController();
            drainSelection();
            return;
        }
        if (Intent.ACTION_VIEW.equals(a) || Intent.ACTION_SEND.equals(a) || Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            prepare(intent);
        }
    }

    private void ensureController() {
        if (binding || (controller != null && controller.isReady())) return;
        binding = true;
        MpvController.whenOpen(() -> {
            binding = false;
            if (isDestroyed() || isFinishing()) return;
            try {
                controller = MpvController.get(this);
                if(gesture!=null)gesture.dispose();
                gesture = new GestureController(this, controller, new GestureListener());
                if(activityStarted)claimPlayer();
            } catch (Exception e) {
                Log.e("allplay", "Failed to initialize player: "+e.getClass().getSimpleName());
                Toast.makeText(this, R.string.msg_player_init_failed,
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private boolean ownsPlayer(){
        return activityStarted && controller!=null && controller.owns(this);
    }
    private void claimPlayer(){
        if(!activityStarted || controller==null || !controller.isReady() || ownsPlayer())return;
        controller.visibility(this,true);
        controller.smallVideo(small());
        controller.showScenes(music);
        controller.addStateListener(uiStateListener);
        playbackMode=Prefs.playbackMode(this);
        controller.applyPlaybackMode(playbackMode);
        reloadPrefs();
        applyState(controller.getState());
        updateSubtitlePlacement();
        surfaceRetries=0;
        if(surfaceReady)bindSurface();
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(focus){Ui.immersive(getWindow());claimPlayer();}
    }

    private int surfaceRetries;
    private final Runnable retrySurface=()->{
        if(ownsPlayer() && surfaceReady && surfaceId==0)bindSurface();
    };
    private void surfaceUnavailable(){
        if(!ownsPlayer() || !controller.loadedVideo())return;
        controller.setPaused(true);
        showOsd(getString(R.string.surface_failure),4500);
    }
    private void bindSurface() {
        if(!ownsPlayer() || !surfaceReady)return;
        handler.removeCallbacks(retrySurface);
        android.view.Surface surface=surfaceView.getHolder().getSurface();
        surfaceId=surface.isValid()?controller.attachSurface(surface):0;
        if(surfaceId==0){
            if(++surfaceRetries<=3)handler.postDelayed(retrySurface,100L*surfaceRetries);
            else {surfaceUnavailable();drainSelection();}
            return;
        }
        surfaceRetries=0;
        controller.setSurfaceSize(surfaceId, surfaceView.getWidth(), surfaceView.getHeight());
        drainSelection();
    }

    private void drainSelection() {
        if (!surfaceReady || pendingFirst == null || !ownsPlayer()) return;
        startPlayable(pendingFirst);
        pendingFirst = null;
        if (pendingRest != null) for (Playable p : pendingRest) appendPlayable(p);
        pendingRest = null;
    }


    private void startPlayable(Playable p) {
        if (controller == null || p == null) return;
        if (!audioOnly && gesture!=null)gesture.resetVideoTransform();
        controller.open(p.url,p.parent,p.expand,p.restart);
        String name=Uri.parse(p.url).getLastPathSegment();
        if(LibraryRules.kind(name==null?"":name,p.mime)==LibraryRules.AUDIO)controller.prepareAudio();
    }

    private void appendPlayable(Playable p) {
        if (controller != null && p != null) controller.enqueue(p.url);
    }

    private static final class Playable {
        final String url, parent;
        String mime="";
        final boolean expand, restart;
        Playable(Uri uri, String parent, boolean expand, boolean restart) {
            this.url=uri.toString();
            this.parent=parent==null?"":parent;
            this.expand=expand;
            this.restart=restart;
        }
    }

    // 이미지/사진 확장자(대소문자 무시). MIME image/* 또는 이 목록이면 플레이리스트·재생에서 배제.
    private static final java.util.Set<String> IMAGE_EXTS = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "jpg", "jpeg", "jpe", "jfif", "png", "gif", "webp", "bmp", "dib",
                    "heic", "heif", "avif", "tif", "tiff", "ico", "svg", "apng",
                    "raw", "dng", "cr2", "cr3", "nef", "arw", "orf", "rw2", "pef",
                    "psd", "xcf", "pbm", "pgm", "ppm", "tga", "pcx"));

    /**
     * 이미지 배제 판별. content면 ContentResolver.getType()이 image/*인지 먼저 보고,
     * MIME이 없거나 애매하면 파일명 확장자로 폴백한다. MIME·확장자 중 하나라도 이미지면 true.
     */
    private boolean imageName(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        return dot >= 0 && IMAGE_EXTS.contains(name.substring(dot + 1).toLowerCase(java.util.Locale.US));
    }

    private void prepare(Intent intent) {
        ensureController();
        ArrayList<Playable> items=new ArrayList<>();
        boolean images=false;
        for (Uri uri:MediaIntents.items(intent)) {
            if (imageName(uri.getLastPathSegment())) {images=true; continue;}
            items.add(new Playable(uri,"",false,false));
        }
        if (items.isEmpty()) {
            Toast.makeText(this,images?R.string.osd_image_unsupported:R.string.msg_cannot_open_file,Toast.LENGTH_LONG).show();
            return;
        }
        lastPlaylistPos=-1;
        Playable first=items.get(0);
        pendingFirst=new Playable(Uri.parse(first.url),first.parent,items.size()==1,first.restart);
        if(intent.getType()!=null)pendingFirst.mime=intent.getType();
        pendingRest=items.subList(1,items.size());
        drainSelection();
        if (items.size()>1) showOsd(getString(R.string.osd_playlist_count,items.size()),1500);
    }

    private String formatTime(double seconds) {return LibraryRules.time(seconds);}

    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        out.putBoolean("external",external);
        if(pickerTarget!=null){
            out.putLong("pickerEngine",pickerTarget.engine);
            out.putLong("pickerBatch",pickerTarget.batch);
            out.putLong("pickerAttempt",pickerTarget.attempt);
            out.putLong("pickerEntry",pickerTarget.entry);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_OPEN && resultCode == RESULT_OK && data != null) {
            prepare(data);
        } else if (requestCode == REQUEST_CODE_SUB && resultCode == RESULT_OK && data != null) {
            java.util.List<Uri> items=MediaIntents.items(data);
            if(items.size()==1)addSubtitle(items.get(0));
            else if(items.size()==2)addSubtitle(items.get(0),items.get(1));
            else errorBanner(getString(R.string.sub_pick_pair),true);
        } else if(requestCode==REQUEST_FOLDER && resultCode==RESULT_OK && data!=null && data.getData()!=null) {
            allowFolder(data.getData());
        } else if(requestCode==REQUEST_APPEND && resultCode==RESULT_OK && data!=null){
            if(controller==null || !controller.accepts(pickerTarget)){
                showOsd(getString(R.string.pl_changed),2200);return;
            }
            if(controller.playlistCount()==0)prepare(data);
            else for(Uri item:MediaIntents.items(data))controller.enqueue(item.toString());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        getSystemService(android.view.accessibility.AccessibilityManager.class)
                .addTouchExplorationStateChangeListener(exploration);
        if (gesture != null && gesture.isLocked()) flashUnlock();
        activityStarted = true;
        folds.start(this,this::foldChanged);
        layoutPlayer();
        ensureController();
        claimPlayer();
        // 적대 L2 O201: 백그라운드 기동 게이트로 놓친 서비스 재기동을 전면 복귀 시 회수 —
        // 일시정지 중엔 상태 틱이 없어 틱 의존만으로는 복구되지 않는다(am stopservice·idle-stop 후).
        if (audioOnly && controller != null && controller.isReady()
                && !PlaybackService.isRunning()) {
            PlaybackService.start(this);
        }
    }

    @Override
    protected void onStop() {
        stopExploration();
        closeSheets();
        folds.stop();
        handler.removeCallbacks(retrySurface);
        scrubCancelled=true;
        userSeeking=false;
        if(pip!=null)pip.update(null,false);
        if(ownsPlayer()){
            controller.smallVideo(false);
            controller.flushSeek();
            controller.savePosition();
            if(controller.loadedVideo() && PlaybackService.isRunning())PlaybackService.releaseService(this);
        }
        activityStarted=false;
        if(controller!=null){
            controller.removeStateListener(uiStateListener);
            controller.visibility(this,false);
            controller.detachSurface(surfaceId);
            surfaceId=0;
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensureController();
        claimPlayer();
        // 설정 화면(SettingsActivity)에서 돌아온 경우를 포함해 매 전면 복귀 시 설정을 재적용(마감 트랙 S).
        reloadPrefs();
        // 설정에서 EQ를 바꿨을 수 있으므로 복귀 시 저장값 재적용(오디오·비디오 공통).
        if (controller != null && controller.isReady()) {
            controller.setEqualizer(Prefs.eqGains(this));
        }
    }

    @Override
    protected void onDestroy() {

        if(pip!=null)pip.close();
        if(sheet!=null)sheet.dismiss();
        if (gesture != null) gesture.dispose();
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        if (controller != null) {
            controller.removeStateListener(uiStateListener);
            // 구성 변경 재생성 시에는 mpv를 살려두고(싱글턴), 진짜 종료일 때만 파괴.
            // 격추2 ④: isFinishing이어도 서비스가 재생 중이면 파괴 생략 — 백그라운드 재생 지속.
            if (isFinishing() && !PlaybackService.isRunning() && !controller.hasMediaLoaded()
                    && !controller.hasVisibleOwner()) controller.destroy();
        }
    }
}
