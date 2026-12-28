package dev.abner.allplay;

import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.os.storage.StorageManager;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// Included only by build_apk.ps1 -Regression. No external test APK or sample writes.
public class Regression extends Instrumentation {
    private static final String TAG = "allplay.test";
    private static volatile CountDownLatch blocked;
    private static volatile CountDownLatch drain = new CountDownLatch(1);
    private static final java.util.concurrent.atomic.AtomicInteger emptyOpens = new java.util.concurrent.atomic.AtomicInteger();
    private Uri proxyUri;
    private int proxyPid;
    private static String media;
    private static volatile boolean recoverFiles;
    private String scenario;
    private Bundle fixture;
    private boolean analysis;
    private int seconds;
    private MpvController core;

    private native long switchTime(NativeCore mpv);
    private static volatile long loadedMs,frozenMs,firstMs,resumedMs;
    static void tracePosition(PlayerState state) {
        long stamp=SystemClock.elapsedRealtime();
        if(state.event==8)loadedMs=stamp;
        if(state.event==0){
            if(state.timePos>0 && firstMs==0)firstMs=stamp;
            if(state.timePos>=2.5 && state.timePos<3 && frozenMs==0)
                frozenMs=stamp+Math.round((3-state.timePos)*1000);
            if(state.timePos>=3 && resumedMs==0)resumedMs=stamp;
        }
        Log.i("allplay.resume","event="+state.event+" attempt="+state.attempt+" entry="+state.entry
                +" time="+state.timePos+" paused="+state.paused+" eof="+state.eofReached+" idle="+state.idle);
    }

    static void traceSession(MpvController player, android.media.session.PlaybackState published) {
        long elapsed=SystemClock.elapsedRealtime()-published.getLastPositionUpdateTime();
        long position=published.getPosition()+Math.round(elapsed*(double)published.getPlaybackSpeed());
        Log.i("allplay.resume","sessionMs="+position+" mpvSec="+player.audioProperty("time-pos"));
    }

    public static class Slow extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri u) { return "audio/mpeg"; }
        @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) {
            if ("metadata".equals(u.getLastPathSegment())) stall();
            return null;
        }
        @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri u, String s, String[] a) { return 0; }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }

        private static void stall() {
            blocked.countDown();
            try { drain.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
            String test = u.getLastPathSegment();
            try {
                if ("metadata".equals(test))
                    return getContext().getContentResolver().openFileDescriptor(Uri.parse(media), "r");
                if ("nav".equals(test)) {
                    CountDownLatch gate = release;
                    blocked.countDown();
                    gate.await(4,TimeUnit.SECONDS);
                    return getContext().getContentResolver().openFileDescriptor(Uri.parse(media), "r");
                }
                if ("open".equals(test) || "stop".equals(test)) {
                    stall(); // Ignore cancel, then return a valid, late descriptor.
                    return getContext().getContentResolver().openFileDescriptor(Uri.parse(media), "r");
                }
                if(recoverFiles && ("empty.m3u".equals(test) || "missing.mp3".equals(test)))
                    return getContext().getContentResolver().openFileDescriptor(Uri.parse(media),"r");
                if("missing.mp3".equals(test))throw new FileNotFoundException(test);
                if ("empty.m3u".equals(test)) {
                    emptyOpens.incrementAndGet();
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    try (java.io.OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        writer.write("#EXTM3U\n".getBytes("UTF-8"));
                    }
                    return pipe[0];
                }
                if (test.endsWith(".srt")) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    try (java.io.OutputStream writer = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        writer.write("1\n00:00:00,000 --> 00:00:10,000\nallplay\n\n".getBytes("UTF-8"));
                    }
                    return pipe[0];
                }
                if ("pipe".equals(test)) {
                    ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                    new Thread(() -> {
                        try { drain.await(30, TimeUnit.SECONDS); pipe[1].close(); }
                        catch (Exception ignored) {}
                    }).start();
                    blocked.countDown();
                    return pipe[0];
                }
                throw new FileNotFoundException(test);
            } catch (Exception e) { throw new FileNotFoundException(e.toString()); }
        }
    }

    // Only proxy descriptors live in :slow. Binder calls never wait on the FUSE handler.
    public static class Proxy extends Slow {
        private final java.util.concurrent.atomic.AtomicInteger proxies=new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger waiting=new java.util.concurrent.atomic.AtomicInteger();
        private volatile CountDownLatch gate=new CountDownLatch(0);

        @Override public Bundle call(String method,String arg,Bundle extras) {
            if("arm".equals(method)){
                if(proxies.get()!=0)throw new IllegalStateException("previous proxy still open");
                gate=new CountDownLatch(1);
            }else if("drain".equals(method))gate.countDown();
            Bundle b=new Bundle();
            b.putInt("pid",android.os.Process.myPid());
            b.putInt("blocked",waiting.get());
            b.putInt("proxies",proxies.get());
            return b;
        }

        @Override public ParcelFileDescriptor openFile(Uri u,String mode) throws FileNotFoundException {
            String test=u.getLastPathSegment();
            boolean kill="killRead".equals(test);
            if(!kill && !"read".equals(test) && !"size".equals(test))throw new FileNotFoundException(test);
            CountDownLatch latch=gate;
            HandlerThread thread=new HandlerThread("provider-"+test);
            thread.start();
            proxies.incrementAndGet();
            ProxyFileDescriptorCallback callback=new ProxyFileDescriptorCallback(){
                private void hold(){
                    waiting.incrementAndGet();
                    try{
                        if(kill)Log.i(TAG,"killRead onRead blocked pid="+android.os.Process.myPid());
                        latch.await(kill?10:30,TimeUnit.SECONDS);
                    }catch(InterruptedException e){Thread.currentThread().interrupt();}
                    finally{waiting.decrementAndGet();}
                }
                @Override public long onGetSize(){
                    if("size".equals(test))hold();
                    return 65536;
                }
                @Override public int onRead(long offset,int size,byte[] data){
                    if(kill || "read".equals(test))hold();
                    if(kill)Log.i(TAG,"killRead onRead returning EOF pid="+android.os.Process.myPid());
                    return 0;
                }
                @Override public void onRelease(){
                    thread.quitSafely();
                    proxies.decrementAndGet();
                    if(kill)Log.i(TAG,"killRead proxy released");
                }
            };
            try{
                return getContext().getSystemService(StorageManager.class).openProxyFileDescriptor(
                        ParcelFileDescriptor.MODE_READ_ONLY,callback,new Handler(thread.getLooper()));
            }catch(Exception e){
                callback.onRelease();
                throw new FileNotFoundException(e.toString());
            }
        }
    }

    private Bundle proxy(String action){
        Bundle b=getTargetContext().getContentResolver().call(proxyUri,action,null,null);
        check(b!=null,"proxy unavailable");
        int pid=b.getInt("pid");
        check(pid>0 && pid!=android.os.Process.myPid() && (proxyPid==0 || pid==proxyPid),"invalid or restarted proxy process");
        proxyPid=pid;
        return b;
    }

    private void awaitProxy(int count){
        long end=SystemClock.elapsedRealtime()+3000;
        do{
            if(proxy("status").getInt("blocked")==count)return;
            SystemClock.sleep(20);
        }while(SystemClock.elapsedRealtime()<end);
        throw new AssertionError("proxy not blocked count="+count);
    }

    private static int readers() throws java.io.IOException{
        int n=0;
        File[] tasks=new File("/proc/self/task").listFiles();
        check(tasks!=null,"cannot list native threads");
        for(File task:tasks){
            try(java.io.BufferedReader r=new java.io.BufferedReader(new java.io.FileReader(new File(task,"comm")))){
                if("allplay-read".equals(r.readLine()))n++;
            }catch(FileNotFoundException gone){if(task.exists())throw gone;}
        }
        return n;
    }

    private void drainProxy() throws Exception{
        if(proxyPid==0)return;
        long end=SystemClock.elapsedRealtime()+5000;
        Bundle status=proxy("drain");
        int active;
        while(true){
            active=readers();
            if(status.getInt("proxies")==0 && active==0)break;
            check(SystemClock.elapsedRealtime()<end,"pending proxies="+status.getInt("proxies")+" allplay-read="+active);
            SystemClock.sleep(25);
            status=proxy("status");
        }
        Log.i(TAG,"proxies remaining=0 allplay-read=0 pid="+proxyPid);
        proxyPid=0;
    }

    private void killRead() throws Exception{
        create();
        proxy("arm");
        runOnMainSync(()->core.play(proxyUri+"killRead"));
        awaitProxy(1);
        check(readers()>0,"no allplay-read thread");
        int pid=android.os.Process.myPid();
        Log.i(TAG,"killRead killing client pid="+pid+" provider="+proxyPid);
        android.os.Process.killProcess(pid);
        throw new AssertionError("client survived SIGKILL");
    }

    private String graph,video,hevc,hwdec;
    private native void forceDecoder(NativeCore mpv,int mode);
    private native void useFull(boolean full);
    private native double[] signalRows(NativeCore mpv);
    private int scene;
    private boolean trace;
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        SLOW="content://"+getTargetContext().getPackageName()+".slow/";
        proxyUri=Uri.parse("content://"+getTargetContext().getPackageName()+".proxy/");
        media = args.getString("media");
        FILE="file:///sdcard/Movies/"+("yes".equals(args.getString("fixture203"))?
            "allplay_test_203/solo/":"allplay_test/")+"track1.mp3";
        graph=args.getString("graph","fast");
        video=args.getString("video","file:///sdcard/Movies/allplay_test/media/video.mp4");
        hevc=args.getString("hevc");
        hwdec=args.getString("hwdec","mediacodec-copy");
        scenario = args.getString("scenario", "all");
        if("trash".equals(scenario))fixture=args;
        analysis=args.getString("extraction","on").equals("on");
        scene=java.util.Arrays.asList(MusicScenes.NAMES).indexOf(args.getString("scene","space"));
        trace="1".equals(args.getString("trace","0"));
        seconds=Integer.parseInt(args.getString("seconds","30"));
        start();
    }

    private static int mediaFds() {
        int count = 0;
        for (File f : new File("/proc/self/fd").listFiles()) {
            try { if (Os.readlink(f.getAbsolutePath()).contains("/allplay_test")) count++; }
            catch (Exception ignored) {}
        }
        return count;
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private void create() {
        runOnMainSync(() -> {
            core = MpvController.get(getTargetContext());
            core.visibility(this, true);
        });
    }

    private long timed(String label, Runnable task) {
        long[] ms = new long[1];
        runOnMainSync(() -> {
            long t = SystemClock.elapsedRealtime();
            task.run();
            ms[0] = SystemClock.elapsedRealtime() - t;
        });
        Log.i(TAG, label + " main_ms=" + ms[0]);
        return ms[0];
    }

    private void close() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        long start = SystemClock.elapsedRealtime();
        timed("stop", () -> {
            core.destroy();
            MpvController.whenOpen(closed::countDown);
        });
        check(closed.await(2, TimeUnit.SECONDS), "destroy timed out");
        Log.i(TAG, "destroy_ms=" + (SystemClock.elapsedRealtime() - start));
    }

    private void stall(String mode) throws Exception {
        create();
        boolean remoteRead=mode.equals("read") || mode.equals("size");
        if(remoteRead)proxy("arm");
        blocked = new CountDownLatch(1);
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch queued = new CountDownLatch(1);
        runOnMainSync(() -> {
            core.addStateListener(s -> {
                if (s.playlistCount == 2) queued.countDown();
                if (s.fileLoaded && s.playlistPos == 1) loaded.countDown();
            });
            core.play(remoteRead ? proxyUri+mode : SLOW+mode);
            core.enqueue(media);
        });
        check(queued.await(2, TimeUnit.SECONDS), "not queued " + mode);
        if(remoteRead)awaitProxy(1);
        else check(blocked.await(3, TimeUnit.SECONDS), "provider not called " + mode);
        SystemClock.sleep(120);
        timed(mode + " subtitle gate", () -> core.hasMediaLoaded());
        if (!mode.equals("stop")) {
            timed(mode + " next", core::playlistNext);
            check(loaded.await(2, TimeUnit.SECONDS), "next timed out " + mode);
        }
        close();
        if(remoteRead)drainProxy();
        // Keep the provider blocked through destroy, then free the slot before the next case.
        if (mode.equals("open") || mode.equals("stop")) {
            drain.countDown();
            java.util.concurrent.ThreadPoolExecutor remote = (java.util.concurrent.ThreadPoolExecutor)
                    field(NativeCore.class,"REMOTE_OPEN").get(null);
            until("late open still pending", () -> remote.getActiveCount() == 0);
            drain = new CountDownLatch(1);
        }
    }

    private void playlist() throws Exception {
        create();
        int baseline = mediaFds();
        CountDownLatch complete = new CountDownLatch(1);
        int[] stats = new int[5];
        stats[1] = -1;
        runOnMainSync(() -> {
            core.addStateListener(s -> {
                if (s.playlistCount >= 2 && stats[0] == 0) {
                    stats[0] = s.playlistCount;
                    core.playlistNext();
                }
                if (s.playlistCount == 500 && stats[1] < 0) {
                    stats[1] = mediaFds();
                    Log.i(TAG, "count=500 nextAt=" + stats[0] + " mediaFds=" + stats[1]);
                }
                if (s.fileLoaded && s.playlistPos >= 1) {
                    stats[2] = s.playlistPos;
                    stats[3] = Math.max(stats[3], mediaFds());
                }
                if (s.playlistCount == 500 && stats[2] > stats[4]) {
                    stats[4] = stats[2];
                    if (stats[2] == 499) complete.countDown();
                    else core.playlistNext();
                }
            });
            core.play(media);
            for (int i = 1; i < 500; i++) core.enqueue(media);
        });
        boolean done = complete.await(55, TimeUnit.SECONDS);
        Log.i(TAG, "loads after next=" + stats[2] + " peakMediaFds=" + stats[3]);
        close();
        Log.i(TAG, "mediaFds baseline=" + baseline + " final=" + mediaFds());
        check(done && stats[0] < 500 && stats[1] < 5 && stats[3] < 5 && baseline == mediaFds(), "playlist");
    }

    // Only the instrumentation variant intercepts this read, after the real vo=null command.
    static int staleVo;
    static String observeVo(String actual) {
        if (staleVo == 0) return actual;
        staleVo--;
        return "gpu";
    }

    private static java.lang.reflect.Field field(Class<?> owner, String name) throws Exception {
        java.lang.reflect.Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private MainActivity activity;
    private static String FILE;
    private static String SLOW;

    private void launch() {
        activity = (MainActivity) startActivitySync(new android.content.Intent(getTargetContext(),
                MainActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        waitForIdleSync();
        core = MpvController.peek();
        check(core != null, "no controller");
    }

    private void select(String url) throws Exception {
        CountDownLatch loaded = new CountDownLatch(1);
        MpvController.StateListener listener = s -> { if (s.fileLoaded) loaded.countDown(); };
        long start = SystemClock.elapsedRealtime();
        runOnMainSync(() -> {
            core.addStateListener(listener);
            activity.onNewIntent(new android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)));
        });
        check(loaded.await(2, TimeUnit.SECONDS), "not loaded " + url);
        long ms = SystemClock.elapsedRealtime() - start;
        core.removeStateListener(listener);
        Log.i(TAG, "loaded " + url + " ms=" + ms);
        check(ms < 2000, "local deadline");
    }

    private void metadata() throws Exception {
        launch();
        String url = SLOW+"metadata";
        CountDownLatch loaded = new CountDownLatch(1);
        blocked = new CountDownLatch(1);
        core.addStateListener(s -> { if (s.fileLoaded && url.equals(s.resumeKey)) loaded.countDown(); });
        long start = SystemClock.elapsedRealtime();
        runOnMainSync(() -> activity.onNewIntent(new android.content.Intent(
                android.content.Intent.ACTION_VIEW, Uri.parse(url))));
        check(blocked.await(1, TimeUnit.SECONDS) && loaded.await(3, TimeUnit.SECONDS), "metadata fallback");
        Log.i(TAG, "timeout URI key, loaded ms=" + (SystemClock.elapsedRealtime()-start));
        close();
    }

    private void saturation() throws Exception {
        check(!NativeCore.isLocal(Uri.parse("content://media/picker/0/foo/media/1"))
                && !NativeCore.isLocal(Uri.parse("content://media/unknown/file/1"))
                && NativeCore.isLocal(Uri.parse("content://media/external_primary/video/media/12"))
                && NativeCore.isLocal(Uri.parse(media)) && NativeCore.isLocal(Uri.parse(FILE)), "authority");
        launch();
        proxy("arm");
        for (int i=0; i<4; i++) {
            runOnMainSync(() -> core.play(proxyUri+"read"));
            awaitProxy(i+1);
        }
        for (int i=0; i<2; i++) {
            blocked = new CountDownLatch(1);
            runOnMainSync(() -> core.play(SLOW+"open"));
            check(blocked.await(2, TimeUnit.SECONDS), "open " + i);
        }
        for (int i=0; i<2; i++) {
            blocked = new CountDownLatch(1);
            runOnMainSync(() -> activity.onNewIntent(new android.content.Intent(
                    android.content.Intent.ACTION_VIEW, Uri.parse(SLOW+"metadata"))));
            check(blocked.await(1, TimeUnit.SECONDS), "metadata " + i);
        }
        Log.i(TAG, "held read=4 open=2 metadata=2");
        select(FILE);
        select(media);
        close();
    }

    private void shutdown() throws Exception {
        int[] done = {0};
        NativeCore.terminate(() -> { throw new IllegalStateException("injected"); },
                success -> { check(!success, "false success"); done[0]++; });
        check(done[0] == 1, "callback count");
        Log.i(TAG, "destroy exception done=1 success=false");
        launch();
        select(media);
        blocked = new CountDownLatch(1);
        check(timed("sub-add", () -> core.addSubtitle(SLOW+"open")) < 100, "sub-add blocked");
        check(blocked.await(2, TimeUnit.SECONDS), "subtitle did not open");
        close();
    }

    private void osd(String expected) {
        String[] text = {""};
        for (int i=0; i<40; i++) {
            SystemClock.sleep(60);
            runOnMainSync(() -> {
                android.widget.TextView view = activity.findViewById(R.id.osd_text);
                if (view.isShown() && view.getAlpha() > 0) text[0] = view.getText().toString();
                if(activity.failureText!=null && activity.failureText.isShown()) text[0]+=" "+activity.failureText.getText();
            });
            if (text[0].contains(expected)) {
                Log.i(TAG, "OSD " + text[0]);
                return;
            }
        }
        throw new AssertionError("missing " + expected + " actual=" + text[0]);
    }

    private void screen() throws Exception {
        launch();
        select(video);
        java.lang.reflect.Method add = MainActivity.class.getDeclaredMethod("addSubtitle", Uri.class);
        add.setAccessible(true);
        field(MainActivity.class,"pickerTarget").set(activity, core.getState());
        runOnMainSync(() -> {
            try { add.invoke(activity, Uri.parse(SLOW+"Clip.S01E01.ko.srt")); }
            catch (Exception e) { throw new AssertionError(e); }
        });
        osd("Clip.S01E01.ko.srt");
        int savedMode = Prefs.playbackMode(getTargetContext());
        runOnMainSync(() -> {
            core.applyPlaybackMode(MpvController.MODE_SHUFFLE);
            for (int i=0; i<3; i++) {
                String name = FILE + ".missing" + i;
                if (i == 0) core.play(name); else core.enqueue(name);
            }
        });
        osd(activity.getString(R.string.pl_all_failed,3,activity.getString(R.string.err_file)));
        NativeCore mpv = (NativeCore) field(MpvController.class, "mpv").get(core);
        check("inf".equals(mpv.getPropertyString("loop-playlist")) &&
                savedMode == Prefs.playbackMode(getTargetContext()), "mode changed on failure");
        check(field(MpvController.class,"targetIndex").getInt(core) == -1, "failed list target");
        close();
    }

    private void controls() throws Exception {
        launch();
        select(media);
        android.app.PendingIntent old = notificationAction(PlaybackService.ACTION_ALLPLAY_STOP);
        long id = core.serviceId;
        select(FILE);
        old.send();
        SystemClock.sleep(600);
        check(core.isReady() && core.serviceId != id && core.hasMediaLoaded(), "old stop");
        Log.i(TAG, "stale PendingIntent STOP ignored");
        java.lang.reflect.Field focus = field(MpvController.class,"focus");
        AudioFocusHelper original = (AudioFocusHelper) focus.get(core);
        AudioFocusHelper denied = new AudioFocusHelper(getTargetContext(),core) {
            @Override public boolean requestFocus() { return false; }
        };
        NativeCore mpv = (NativeCore) field(MpvController.class,"mpv").get(core);
        original.abandonFocus();
        focus.set(core, denied);
        select(media);
        check(mpv.getPropertyBoolean("pause") && !core.wantsPlayback(), "focus denied on new load");
        runOnMainSync(() -> { core.resumeByUser(); core.resumeInternal(); });
        check(mpv.getPropertyBoolean("pause") && !core.wantsPlayback(), "focus not blocked");
        focus.set(core, original);
        runOnMainSync(core::resumeByUser);
        check(!mpv.getPropertyBoolean("pause"), "focus resume");
        Log.i(TAG, "denied focus paused, explicit resume OK");

        int[] gains = {4,0,0,0,0};
        java.lang.reflect.Field graph = field(MpvController.class,"currentAf");
        java.lang.reflect.Method apply = MpvController.class.getDeclaredMethod("applyEq");
        apply.setAccessible(true);
        runOnMainSync(() -> core.setEqualizer(gains));
        String preset = (String) graph.get(core);
        graph.set(core, preset.replace("alimiter=","no_such_allplay_filter="));
        runOnMainSync(() -> {
            try { apply.invoke(core); } catch (Exception e) { throw new AssertionError(e); }
        });
        awaitRollback(mpv);
        graph.set(core,preset); // Undo only the deliberately malformed graph.
        runOnMainSync(() -> core.setEqualizer(gains));
        SystemClock.sleep(1400);
        String marker = mpv.getPropertyString("af-metadata/eq/allplay");
        check(preset.equals(graph.get(core)) && Long.toString(field(MpvController.class,
                "eqRevision").getLong(core)).equals(marker), "EQ reselect " + marker);
        Log.i(TAG, "EQ retry marker=" + marker);
        android.graphics.SurfaceTexture texture = new android.graphics.SurfaceTexture(false);
        android.view.Surface invalid = new android.view.Surface(texture);
        invalid.release();
        texture.release();
        check(core.attachSurface(invalid) == 0 && core.isReady(), "invalid surface");
        staleVo = 1;
        runOnMainSync(core::detachSurface);
        check(staleVo == 0 && core.isReady() && !mpv.getPropertyBoolean("pause"), "detach retry");
        Log.i(TAG, "stale VO retried, audio playing");
        close();
    }

    private static volatile CountDownLatch release;

    private void navigation() throws Exception {
        create();
        java.lang.reflect.Field failures = field(MpvController.class, "failures");
        NativeCore mpv = (NativeCore) field(MpvController.class, "mpv").get(core);
        int[] warnings = {0};
        core.addStateListener(new MpvController.StateListener() {
            public void onState(PlayerState s) {}
            public boolean onFailure(String text) { warnings[0]++; return true; }
        });
        for (int steps : new int[]{1,3}) {
            for (int trial=0; trial<50; trial++) {
                blocked = new CountDownLatch(1);
                release = new CountDownLatch(1);
                CountDownLatch loaded = new CountDownLatch(1);
                MpvController.StateListener listener = s -> {
                    if (s.fileLoaded && s.playlistPos == steps) loaded.countDown();
                };
                runOnMainSync(() -> {
                    core.addStateListener(listener);
                    core.play(SLOW+"nav");
                    for (int i=1; i<6; i++) core.enqueue(media);
                });
                check(blocked.await(2,TimeUnit.SECONDS), "missing blocked open");
                long deadline = SystemClock.elapsedRealtime()+1500;
                while (SystemClock.elapsedRealtime()<deadline
                        && (core.playlistCount()!=6 || !"6".equals(mpv.getPropertyString("playlist-count"))))
                    SystemClock.sleep(10);
                runOnMainSync(() -> {
                    for (int i=0; i<steps; i++) core.playlistNext();
                    release.countDown();
                });
                check(loaded.await(2,TimeUnit.SECONDS), "steps="+steps+" trial="+trial+" pos="+core.playlistPos());
                core.removeStateListener(listener);
                check(core.playlistPos()==steps && warnings[0]==0 && failures.getInt(core)==0, "steps="+steps+" trial="+trial+" pos="+core.playlistPos()+" warnings="+warnings[0]+" failures="+failures.getInt(core));
            }
            Log.i(TAG, "NEXT x"+steps+" 50/50 warnings="+warnings[0]);
        }
        close();
        SystemClock.sleep(300);
        check(mediaFds()==0,"late media fd");
    }

    private void awaitRollback(NativeCore mpv) throws Exception {
        java.lang.reflect.Field failed=field(MpvController.class,"eqFailed");
        until("EQ rollback",6000,()->{
            try{return failed.getBoolean(core) && core.hasMediaLoaded()
                    && !String.valueOf(mpv.getPropertyString("af")).contains("@eq:");}
            catch(Exception e){throw new AssertionError(e);}
        });
        if(core.getState().audioOnly && field(MpvController.class,"wantsAnalysis").getBoolean(core)){
            long rows=mpv.signalCount();
            until("no analysis after EQ rollback",()->mpv.signalCount()>rows);
        }
    }
    private void until(String label, java.util.function.BooleanSupplier ready) {
        until(label,3000,ready);
    }
    private void until(String label,long timeout,java.util.function.BooleanSupplier ready) {
        boolean[] ok = {false};
        long deadline = SystemClock.elapsedRealtime()+timeout;
        while (SystemClock.elapsedRealtime()<deadline) {
            runOnMainSync(() -> ok[0] = ready.getAsBoolean());
            if (ok[0]) return;
            SystemClock.sleep(25);
        }
        throw new AssertionError(label);
    }

    private void loadedAt(int position, Runnable action) throws Exception {
        CountDownLatch loaded = new CountDownLatch(1);
        MpvController.StateListener listener = s -> {
            if (s.fileLoaded && (position<0 || s.playlistPos == position)) loaded.countDown();
        };
        core.addStateListener(listener);
        try {
            runOnMainSync(action);
            check(loaded.await(3, TimeUnit.SECONDS), "expected Loaded at " + position);
        } finally {
            core.removeStateListener(listener);
        }
    }

    private void emptyShuffle() throws Exception {
        launch();
        select(media);
        notificationAction(PlaybackService.ACTION_ALLPLAY_STOP);
        PlaybackService service = (PlaybackService) field(PlaybackService.class,"active").get(null);
        PowerManager.WakeLock lock = (PowerManager.WakeLock) field(PlaybackService.class,"wakeLock").get(service);
        int[] reports = {0};
        core.addStateListener(new MpvController.StateListener() {
            public void onState(PlayerState s) {}
            public boolean onFailure(String text) { reports[0]++; return false; }
        });
        for (int count : new int[]{1,2}) {
            runOnMainSync(() -> {
                core.applyPlaybackMode(MpvController.MODE_SHUFFLE);
                core.play(SLOW+"empty.m3u");
                if (count == 2) core.enqueue(SLOW+"missing.mp3");
            });
            osd(count==1?activity.getString(R.string.err_empty):activity.getString(R.string.pl_all_failed,2,"").trim());
            if(count==1)runOnMainSync(()->check(!activity.failureText.getText().toString().contains(activity.getString(R.string.pl_all_failed,1,"").trim()),"plural error"));
            until("empty loop still playing", () -> core.getState().idle && core.playlistCount()==(count==1?0:2)
                    && !core.wantsPlayback() && !lock.isHeld());
            int opens = emptyOpens.get();
            SystemClock.sleep(500);
            waitForIdleSync();
            check(opens > 0 && emptyOpens.get()==opens && reports[0]==count, "reopened or duplicate warning");
            Log.i(TAG, "empty shuffle count="+count+" idle, stable opens="+opens+" reports="+reports[0]);
        }
        NativeCore session=core.subtitleCore();
        try{
            recoverFiles=true;
            for(boolean next:new boolean[]{false,true}){
                PlayerState idle=core.getState();
                check(idle.idle,"not idle");
                int index=-1;
                for(int i=0;i<2;i++)if(Long.toString(idle.entry).equals(session.getPropertyString("playlist/"+i+"/id")))index=i;
                check(index>=0,"lost idle entry");
                java.lang.reflect.Method dismiss=MainActivity.class.getDeclaredMethod("dismissError");
                dismiss.setAccessible(true);
                runOnMainSync(()->{
                    try{dismiss.invoke(activity);}catch(Exception e){throw new AssertionError(e);}
                });
                loadedAt(next?1-index:index,()->{
                    android.view.View control=activity.findViewById(next?R.id.btn_next:R.id.btn_play_pause);
                    check(control.isShown() && control.isEnabled(),"missing idle queue control");
                    control.performClick();
                });
                until("recovered playback intent",()->core.wantsPlayback() && core.getTimePos()>0 && !core.getState().paused);
                runOnMainSync(()->check(session.command(new String[]{"playlist-play-index","none"})==null,"idle"));
                until("retained queue",()->core.getState().idle && core.playlistCount()==2);
            }
        }finally{recoverFiles=false;}
        loadedAt(-1, () -> {
            core.play(SLOW+"empty.m3u");
            core.enqueue(media);
        });
        until("valid sibling stopped", () -> core.wantsPlayback() && core.getTimePos()>0
                && core.getState().source!=null && media.equals(core.getState().source.uri.toString()));
        runOnMainSync(() -> PlaybackService.releaseService(getTargetContext()));
        close();
    }

    private void replay() throws Exception {
        launch();
        select(media);
        notificationAction(PlaybackService.ACTION_ALLPLAY_STOP);
        NativeCore mpv = (NativeCore) field(MpvController.class,"mpv").get(core);
        runOnMainSync(() -> core.play(FILE+".missing"));
        osd(activity.getString(R.string.err_file));
        runOnMainSync(()->check(activity.findViewById(R.id.btn_open).isShown(),"no open button"));
        until("not idle", () -> core.getState().idle && core.playlistCount()==0);
        AudioFocusHelper focus = (AudioFocusHelper) field(MpvController.class,"focus").get(core);
        java.lang.reflect.Field requests = field(AudioFocusHelper.class,"requestId");
        long before = requests.getLong(focus);
        runOnMainSync(() -> activity.findViewById(R.id.btn_play_pause).performClick());
        osd(activity.getString(R.string.reopen_file));
        notificationAction(PlaybackService.ACTION_ALLPLAY_PLAYPAUSE).send();
        PlaybackService service = (PlaybackService) field(PlaybackService.class,"active").get(null);
        android.media.session.MediaSession session = (android.media.session.MediaSession)
                field(PlaybackService.class,"session").get(service);
        session.getController().getTransportControls().play();
        SystemClock.sleep(400);
        waitForIdleSync();
        check(requests.getLong(focus)==before && !core.wantsPlayback() && core.getState().idle,
                "empty play requested focus");
        select(media);
        runOnMainSync(() -> core.enqueue(media));
        until("not queued", () -> core.playlistCount()==2);
        loadedAt(1,core::playlistNext);
        runOnMainSync(() -> check(mpv.command(new String[]{"playlist-play-index","none"})==null,"stop"));
        until("no retained list", () -> core.getState().idle && core.playlistCount()==2);
        loadedAt(1,core::togglePause);
        until("did not restart", () -> core.wantsPlayback() && !core.getState().paused && core.getTimePos()>0);
        Log.i(TAG, "idle empty focus unchanged, retained list resumed index=1");
        runOnMainSync(() -> PlaybackService.releaseService(getTargetContext()));
        close();
    }

    private void idle() throws Exception {
        launch();
        select(media);
        notificationAction(PlaybackService.ACTION_ALLPLAY_STOP);
        PlaybackService service = (PlaybackService) field(PlaybackService.class,"active").get(null);
        PowerManager.WakeLock lock = (PowerManager.WakeLock)
                field(PlaybackService.class,"wakeLock").get(service);
        android.app.NotificationManager manager =
                getTargetContext().getSystemService(android.app.NotificationManager.class);
        until("no ongoing playback", () -> lock.isHeld() && ongoing(manager));
        runOnMainSync(() -> core.play(FILE + ".missing"));
        until("idle not delivered", () -> core.getState().idle && core.getState().paused
                && !core.getState().eofReached && !core.getState().seekable
                && !core.wantsPlayback() && core.playlistCount()==0);
        until("idle still holds wake lock", () -> !lock.isHeld());
        until("idle notification still ongoing", () -> !ongoing(manager));
        SystemClock.sleep(300);
        check(!lock.isHeld() && !ongoing(manager), "idle foreground returned");
        android.media.session.MediaSession session = (android.media.session.MediaSession)
                field(PlaybackService.class,"session").get(service);
        check(session.getController().getPlaybackState().getState()
                == android.media.session.PlaybackState.STATE_PAUSED, "idle media session");
        Log.i(TAG, "idle PAUSED, wakeLock=false ongoing=false");
        runOnMainSync(() -> PlaybackService.releaseService(getTargetContext()));
        close();
    }

    private static boolean ongoing(android.app.NotificationManager manager) {
        for (android.service.notification.StatusBarNotification notification : manager.getActiveNotifications()) {
            if (notification.getId()==1 && (notification.getNotification().flags
                    & (android.app.Notification.FLAG_ONGOING_EVENT | android.app.Notification.FLAG_FOREGROUND_SERVICE)) != 0)
                return true;
        }
        return false;
    }

    private void partialThird() throws Exception {
        create();
        loadedAt(0, () -> {
            core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL);
            core.load(media, null, false);
            core.load(media, null, true);
        });
        until("two entries not ready", () -> core.playlistCount()==2);
        CountDownLatch gate = holdAppends();
        try {
            loadedAt(1, () -> {
                core.load(media, null, true);
                core.playlistNext();
                core.playlistNext();
            });
            until("second item stalled", () -> core.playlistPos()==1 && core.getTimePos()>0.5
                    && !core.getState().idle && !core.getState().paused);
            check(core.playlistCount()==2, "third entry not blocked");
        } finally {
            gate.countDown();
        }
        until("third append lost", () -> core.playlistCount()==3 && core.playlistPos()==1);
        Log.i(TAG, "partial 2/3 NEXT x2 stayed at 1");
        close();
    }

    private CountDownLatch holdAppends() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        java.util.concurrent.ExecutorService queue = (java.util.concurrent.ExecutorService)
                field(NativeCore.class, "COMMANDS").get(null);
        queue.execute(() -> {
            try { gate.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        return gate;
    }

    private void partial() throws Exception {
        create();
        NativeCore mpv = (NativeCore) field(MpvController.class, "mpv").get(core);
        // Leave unread packets even on a short song so stream-pos can prove continued I/O.
        mpv.setPropertyString("demuxer-readahead-secs","1");
        loadedAt(0, () -> {
            core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL);
            core.load(media, null, false);
        });
        until("no initial progress", () -> core.getTimePos() > 0 && core.getState().seekable);
        CountDownLatch gate = holdAppends();
        try {
            long epoch = field(NativeCore.class, "minEpoch").getLong(mpv);
            long attempt = core.getState().attempt;
            String before = mpv.getPropertyString("stream-pos");
            runOnMainSync(() -> {
                for (int i=1; i<50; i++) core.enqueue(media);
                for (int i=0; i<3; i++) core.playlistNext();
                core.applyPlaybackMode(MpvController.MODE_SHUFFLE);
                core.playlistNext(); // The partial tail is not the loop boundary.
                core.setPaused(true);
            });
            check(mpv.getPropertyInt("playlist-count") == 1 &&
                    field(MpvController.class,"queued").getInt(core) == 50, "append gate");
            check(epoch == field(NativeCore.class,"minEpoch").getLong(mpv), "out-of-range cancelIo");
            until("pause event dropped", () -> core.getState().paused);
            double duration=core.getState().duration;
            check(duration>=15,"partial needs at least 15 seconds of seekable audio");
            double target=Math.min(90,duration*0.6);
            runOnMainSync(() -> { core.seekAbsolute(target); core.resumeByUser(); });
            until("seek or tick lost at "+target, () -> !core.getState().paused
                    && core.getTimePos()>target+0.5 && core.getTimePos()<target+5);
            String after = mpv.getPropertyString("stream-pos");
            check(core.getState().attempt == attempt && before != null && after != null
                    && !after.equals(before), "stream read stalled");
            Log.i(TAG, "partial 1/50 NEXT x3 same attempt, stream-pos " + before + " -> " + after);
        } finally {
            gate.countDown();
        }
        until("append lost", () -> core.playlistCount() == 50);
        close();
    }

    private void boundaries() throws Exception {
        create();
        NativeCore mpv = (NativeCore) field(MpvController.class, "mpv").get(core);
        loadedAt(0, () -> {
            core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL);
            core.load(media, null, false);
            core.enqueue(FILE+".missing");
            core.enqueue(media);
            core.enqueue(media);
        });
        until("missing list", () -> core.playlistCount() == 4);
        loadedAt(2, core::playlistNext);
        loadedAt(3, core::playlistNext);
        loadedAt(2, core::playlistPrev);
        Log.i(TAG, "skip 0 -> 2 -> 3 -> 2");
        for(boolean shuffled:new boolean[]{false,true}){
            loadedAt(shuffled?-1:0, () -> {
                core.applyPlaybackMode(shuffled?MpvController.MODE_SHUFFLE:MpvController.MODE_SEQUENTIAL);
                mpv.setPropertyString("loop-playlist","inf");
                core.load(media, null, false);
                for (int i=1; i<4; i++) core.enqueue(media);
            });
            // load(append) crosses COMMANDS then ORDER. Count alone precedes finishOrder().
            CountDownLatch ready=new CountDownLatch(1);
            java.util.concurrent.ExecutorService commands=(java.util.concurrent.ExecutorService)
                    field(NativeCore.class,"COMMANDS").get(null);
            commands.execute(()->mpv.ordered(ready::countDown));
            check(ready.await(3,TimeUnit.SECONDS),"append/shuffle barrier");
            check(mpv.getPropertyInt("playlist-count")==4,"repeat list");
            int p=mpv.getPropertyInt("playlist-playing-pos");
            check(p>=0 && p<4 && (shuffled || p==0),"initial index "+p);
            loadedAt((p+3)%4,core::playlistPrev);
            loadedAt(p,core::playlistNext);
            Log.i(TAG,"shuffle="+shuffled+" wrap "+p+" -> "+((p+3)%4)+" -> "+p);
        }
        runOnMainSync(core::shufflePlaylist);
        CountDownLatch shuffledAgain=new CountDownLatch(1);
        mpv.ordered(shuffledAgain::countDown);
        check(shuffledAgain.await(3,TimeUnit.SECONDS),"shuffle timeout");
        check(field(MpvController.class,"targetIndex").getInt(core) == -1, "shuffle target");
        until("no active shuffled item", () -> mpv.getPropertyInt("playlist-playing-pos") >= 0);
        int position = mpv.getPropertyInt("playlist-playing-pos");
        loadedAt((position + 1) % 4, core::playlistNext);
        Log.i(TAG, "wrap 0 -> 3 -> 0, shuffled NEXT from " + position);
        close();
    }

    private android.app.PendingIntent notificationAction(String action) throws Exception {
        java.lang.reflect.Field active = field(PlaybackService.class, "active");
        java.lang.reflect.Method intent = PlaybackService.class.getDeclaredMethod("servicePendingIntent", String.class);
        intent.setAccessible(true);
        long end = SystemClock.elapsedRealtime()+2000;
        do {
            waitForIdleSync();
            Object service = active.get(null);
            if(service!=null){
                android.app.PendingIntent pending=(android.app.PendingIntent)intent.invoke(service,action);
                check(getTargetContext().getPackageName().equals(pending.getCreatorPackage()),"foreign pending intent");
                return pending;
            }
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime()<end);
        throw new AssertionError("no notification session");
    }

    // Copy core/tests/media to /sdcard/Movies/allplay_test/media and run
    private static void resources(String when){
        Debug.MemoryInfo memory=new Debug.MemoryInfo();
        Debug.getMemoryInfo(memory);
        int renderers=0;
        File[] tasks=new File("/proc/self/task").listFiles();
        for(File dir:tasks)try{
            String thread=new String(java.nio.file.Files.readAllBytes(new File(dir,"comm").toPath()),"UTF-8");
            if(thread.startsWith("allplay-render"))renderers++;
        }catch(Exception ignored){}
        Log.i(TAG,"resources "+when+" threads="+tasks.length+" renderers="+renderers+
                " fds="+new File("/proc/self/fd").list().length+
                " mediaFds="+mediaFds()+" graphicsKb="+memory.getMemoryStat("summary.graphics"));
    }
    // Pass a long local video as media. Split focus is driven by the operator.
    private void pipWindows() throws Exception {
        launch();
        check(PipControls.supported(activity),"PiP unavailable");
        select(media);
        until("video pending",()->core.loadedVideo() && !core.getState().paused);
        long engine=core.generation,attempt=core.getState().attempt;
        int pos=Prefs.subPosition(activity);
        float scale=Prefs.subScale(activity);
        try{
            runOnMainSync(()->core.seekAbsolute(2));
            until("seek not ready",()->core.getTimePos()>1 && core.getTimePos()<6);
            for(int i=0;i<6;i++){
                double time=core.getTimePos();
                runOnMainSync(()->{
                    activity.showSubtitles();
                    check(activity.openPip(),"PiP denied");
                });
                until("PiP entry",()->activity.pipCallbackActive && activity.isInPictureInPictureMode() &&
                        !activity.findViewById(R.id.controls).isShown() &&
                        Math.abs(core.getSubScale()-scale*.6)<.02);
                until("PiP paused",()->!core.getState().paused && core.getTimePos()>time+.25);
                check(Prefs.subPosition(activity)==pos && Prefs.subScale(activity)==scale,"PiP wrote prefs");
                boolean close=i==5;
                Log.i(TAG,"PiP "+(i+1)+(close?" tap X":" expand now"));
                long end=SystemClock.elapsedRealtime()+30000;
                while(SystemClock.elapsedRealtime()<end &&
                        (close?core.owns(activity):activity.isInPictureInPictureMode()))SystemClock.sleep(100);
                if(close){
                    until("X left video playing",()->!core.owns(activity) && !core.wantsPlayback() && core.getState().paused);
                    double t=core.getTimePos();
                    SystemClock.sleep(700);
                    check(Math.abs(t-core.getTimePos())<.15,"X did not stop clock");
                }else{
                    double t=core.getTimePos();
                    until("PiP expansion",()->!activity.pipCallbackActive && activity.hasWindowFocus()
                            && !activity.isInPictureInPictureMode() && core.owns(activity)
                            && core.getTimePos()>t+.2 && Math.abs(core.getSubScale()-scale*core.subFactor())<.02);
                }
                check(core.generation==engine && MpvController.peek()==core && core.getState().attempt==attempt,
                        "PiP engine changed");
                check(Prefs.subPosition(activity)==pos && Prefs.subScale(activity)==scale,"PiP restore");
                Log.i(TAG,"PiP step="+i+" engine="+engine+" before="+time+" after="+core.getTimePos());
            }
        }finally{
            if(!activity.isDestroyed())runOnMainSync(activity::finish);
            if(core.isReady())close();
        }
    }

    private void windows() throws Exception {
        launch();
        select(media);
        until("video",()->core.loadedVideo() && !core.getState().paused);
        long engine=core.generation,attempt=core.getState().attempt;
        int pos=Prefs.subPosition(activity);
        float scale=Prefs.subScale(activity);
        android.view.SurfaceView surface=activity.findViewById(R.id.surface_view);
        int orientation=activity.getRequestedOrientation();
        try{
            runOnMainSync(()->core.seekAbsolute(1));
            until("seek",()->core.getTimePos()>0 && core.getTimePos()<4);
            boolean split=scenario.equals("splitFocus"),rotation=scenario.equals("rotation");
            int n=split?1:rotation?10:20;
            for(int i=0;i<n;i++){
                double t=core.getTimePos();
                if(split){
                    Log.i(TAG,"enter split screen and focus the other pane");
                    long end=SystemClock.elapsedRealtime()+60000;
                    while(SystemClock.elapsedRealtime()<end &&
                            !(activity.isInMultiWindowMode() && !activity.hasWindowFocus()))SystemClock.sleep(100);
                    check(activity.isInMultiWindowMode() && !activity.hasWindowFocus(),"no split focus change");
                    t=core.getTimePos();
                }else if(rotation){
                    boolean wide=surface.getWidth()>surface.getHeight();
                    runOnMainSync(()->{
                        activity.showPlaylist();
                        activity.setRequestedOrientation(wide?android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
                                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
                    });
                    until("rotation",()->surface.getWidth()>0 && surface.getHeight()>0 &&
                            (surface.getWidth()>surface.getHeight())!=wide && activity.hasWindowFocus());
                }else{
                    int width=surface.getWidth()-((i&1)==0?32:0);
                    runOnMainSync(()->surface.getHolder().setFixedSize(width,surface.getHeight()));
                    until("surface size",()->surface.getHolder().getSurfaceFrame().width()==width);
                }
                double start=t;
                until("position stalled",()->core.getTimePos()>start+.2);
                check(!activity.isDestroyed() && MpvController.peek()==core && core.generation==engine &&
                        core.getState().attempt==attempt && !core.getState().paused,"engine replaced or paused");
                check(Prefs.subPosition(activity)==pos && Prefs.subScale(activity)==scale,"subtitle prefs");
                Log.i(TAG,scenario+" step="+i+" engine="+engine+" before="+t+" after="+core.getTimePos());
            }
        }finally{
            runOnMainSync(()->{
                surface.getHolder().setSizeFromLayout();
                activity.setRequestedOrientation(orientation);
                activity.finish();
            });
            waitForIdleSync();
            close();
        }
    }

    private void sceneStress(boolean screen) throws Exception {
        launch();
        MusicScenes music=activity.music;
        NativeCore engine=core.subtitleCore();
        long[] status=new long[7];
        int saved=music.scene;
        resources("before");
        try{
            runOnMainSync(()->{music.auto=0;music.calm=false;music.scene=0;});
            loadedAt(0,()->core.play(media));
            until("no scene",()->{
                engine.sceneStatus(status);
                return status[5]==1 && engine.signalCount()>0;
            });
            if(screen){
                PowerManager pm=getTargetContext().getSystemService(PowerManager.class);
                Log.i(TAG,"turn screen off, wait 3 seconds, then turn on and unlock");
                long deadline=SystemClock.elapsedRealtime()+60000;
                while(pm.isInteractive() && SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(100);
                check(!pm.isInteractive(),"no screen off");
                until("window retained",()->{engine.sceneStatus(status);return status[5]==0;});
                long before=status[1];
                SystemClock.sleep(1000);
                engine.sceneStatus(status);
                check(status[1]==before,"still drawing");
                while(!pm.isInteractive() && SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(100);
                until("resume failed",()->{engine.sceneStatus(status);return status[5]==1 && status[1]>before;});
            }else{
                for(int i=0;i<50;i++){
                    int index=(i+1)%6;
                    long before=status[1];
                    runOnMainSync(()->music.swipe(1));
                    until("shader "+MusicScenes.NAMES[index],()->{
                        engine.sceneStatus(status);
                        return status[0]==0 && status[1]>before && status[2]==index && status[5]==1;
                    });
                    if(i<6)Log.i(TAG,"first "+MusicScenes.NAMES[index]+" frame="+status[1]);
                    SystemClock.sleep(700);
                }
                resources("switch50");
                for(int i=0;i<50;i++){
                    long epoch=status[6];
                    runOnMainSync(()->music.surface.setVisibility(android.view.View.GONE));
                    until("not detached "+i,()->{engine.sceneStatus(status);return status[5]==0 && status[6]>epoch;});
                    runOnMainSync(()->music.surface.setVisibility(android.view.View.VISIBLE));
                    until("not restored "+i,()->{engine.sceneStatus(status);return status[5]==1 && status[0]==0;});
                }
                resources("restore50");
                select(video);
                until("video handoff",()->{
                    engine.sceneStatus(status);
                    return !core.getState().audioOnly && status[5]==0
                            && activity.findViewById(R.id.audio_placeholder).getVisibility()==android.view.View.GONE
                            && activity.findViewById(R.id.music_surface).getVisibility()==android.view.View.GONE;
                });
                select(media);
                until("music handoff",()->{engine.sceneStatus(status);return core.getState().audioOnly && status[5]==1;});
            }
        }finally{
            Prefs.apply(activity,"scene",saved);
            runOnMainSync(activity::finish);
            waitForIdleSync();
            if(core.isReady())close();
            SystemClock.sleep(1000);
            resources("after");
        }
    }

    private void sceneOnly() throws Exception {
        launch();
        check(scene>=0,"unknown scene");
        check(MusicScenes.coreOffset(150)==-150 && MusicScenes.coreOffset(-80)==80,"wrong AV delay sign");
        MusicScenes music=activity.music;
        Prefs.apply(activity,"sceneHint",true);
        runOnMainSync(()->{
            music.auto=0;music.calm=false;music.scene=scene;music.trace=trace;music.offset=0;
        });
        NativeCore nativeCore=core.subtitleCore();
        loadedAt(0,()->core.play(media));
        long[] status=new long[7];
        until("missing first frame",()->{
            nativeCore.sceneStatus(status);
            return status[0]==0 && status[1]>0 && status[2]==scene && nativeCore.signalCount()>0;
        });
        long start=status[1],attempt=core.getState().attempt;
        SystemClock.sleep(seconds*1000L);
        nativeCore.sceneStatus(status);
        check(attempt==core.getState().attempt && status[0]==0 && status[1]>start && status[2]==scene
                && !core.getState().paused && !core.getState().eofReached,"scene interrupted");
        close();
    }

    // Cut just the video stream after measuring the active output. Audio must keep moving.
    private void pictureTest() throws Exception {
        launch();
        NativeCore mpv=core.subtitleCore();
        boolean first=scenario.equals("decoderFirst");
        String filter=first?"lavfi=[select=0]":"lavfi=[select='lt(t,3)']";
        check(mpv.set("vf","@stall:"+filter,false),"set select");
        runOnMainSync(()->activity.onNewIntent(new android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse(media))));
        until("no Loaded during injected decoder failure",8000,()->core.getState().duration>=60);
        check("mediacodec-copy".equals(mpv.getPropertyString("hwdec-current")),"not initially copy");
        long attempt=core.getState().attempt;
        String aid=mpv.getPropertyString("aid"),sid=mpv.getPropertyString("sid");
        boolean blocked=false;
        // A known-bad direct path makes SW the next real route. No property inputs are mocked.
        String profile=mpv.getPropertyString("current-tracks/video/codec-profile");
        check(profile!=null,"missing test AVC profile");
        mpv.configureDecoders("?","h264:"+profile.toLowerCase(java.util.Locale.ROOT)+":8:1:2");
        while(SystemClock.elapsedRealtime()-loadedMs<24000 && switchTime(mpv)==0){
            if(!blocked){
                if(first)blocked=mpv.getPropertyBoolean("seeking");
                else if(frozenMs>0){
                    String audio=mpv.getPropertyString("audio-pts"),pos=mpv.getPropertyString("time-pos");
                    blocked=audio!=null&&pos!=null&&Double.parseDouble(audio)>Double.parseDouble(pos)+1;
                }
            }
            SystemClock.sleep(100);
        }
        long sent=switchTime(mpv);
        until("no software restart",()->"no".equals(mpv.getPropertyString("hwdec-current")));
        check(blocked && mpv.decoderReason()==5 && "no".equals(mpv.getPropertyString("hwdec-current")),"stall not recovered");
        check(!mpv.getPropertyString("vf").contains("stall"),"filter still active");
        until("no restart",()->core.getTimePos()>(first?.5:3.5)&&!core.getState().paused);
        long from=first?loadedMs:frozenMs,draw=first?firstMs:resumedMs;
        Log.i(TAG,scenario+" switchMs="+(sent-from)+" resumeMs="+(draw-from)+" from="+from);
        check(from>0 && sent>from && sent-from<=(first?12000:6000) && draw>=sent,"slow or missing picture");
        check(core.getState().attempt==attempt && java.util.Objects.equals(aid,mpv.getPropertyString("aid"))
            && java.util.Objects.equals(sid,mpv.getPropertyString("sid")),"track or file changed");
        close();
    }

    private void longSeek() throws Exception {
        launch();
        NativeCore mpv=core.subtitleCore();
        select(media);
        until("not moving",()->core.getTimePos()>.25 && core.getState().hwdecActive);
        long attempt=core.getState().attempt;
        for(double target:new double[]{24,46,11,34,22,60,35,1}){
            runOnMainSync(()->core.seekAbsolute(target));
            SystemClock.sleep(110);
        }
        until("rapid seeks",()->!mpv.getPropertyBoolean("seeking")&&Math.abs(core.getTimePos()-1)<1.5);
        for(double target:new double[]{11,35,59,23,47}){
            long start=SystemClock.elapsedRealtime();
            runOnMainSync(()->core.seekAbsolute(target));
            until("GOP seek",22000,()->!mpv.getPropertyBoolean("seeking")&&Math.abs(core.getTimePos()-target)<.8);
            Log.i(TAG,"GOP seek "+target+" elapsed="+(SystemClock.elapsedRealtime()-start));
            check(mpv.decoderReason()==0 && core.getState().attempt==attempt && core.getState().hwdecActive,"fallback on seek");
        }
        close();
    }

    private void decoderTest() throws Exception {
        launch();
        NativeCore mpv=core.subtitleCore();
        select(media);
        until("hardware not active",()->core.getState().hwdecActive && core.getTimePos()>.3);
        long attempt=core.getState().attempt;
        String aid=mpv.getPropertyString("aid"),sid=mpv.getPropertyString("sid");
        double before=core.getTimePos();
        if(scenario.equals("decoderTen")){
            until("10-bit profile missing",()->"Main 10".equals(mpv.getPropertyString("current-tracks/video/codec-profile")));
            SystemClock.sleep(3500);
            check("mediacodec".equals(mpv.getPropertyString("hwdec-current")),"10-bit not direct");
        }else{
            int mode=scenario.equals("decoderDrops")?5:3;
            forceDecoder(mpv,mode);
            until("no software fallback",17000,()->"no".equals(mpv.getPropertyString("hwdec-current")));
            forceDecoder(mpv,0);
            until("not moving after fallback",()->core.getTimePos()>before+.5&&!core.getState().paused);
            check(mpv.decoderReason()==mode+1,"wrong reason "+mpv.decoderReason());
            check(java.util.Objects.equals(aid,mpv.getPropertyString("aid")) &&
                java.util.Objects.equals(sid,mpv.getPropertyString("sid")),"tracks changed");
        }
        check(core.getState().attempt==attempt,"file replaced");
        close();
    }

    private void videoOnly() throws Exception {
        launch();
        check(hwdec.equals("auto") || hwdec.equals("mediacodec") || hwdec.equals("mediacodec-copy"),"invalid hwdec");
        NativeCore mpv=core.subtitleCore();
        forceDecoder(mpv,hwdec.equals("mediacodec")?2:hwdec.equals("mediacodec-copy")?1:0);
        select(media);
        until("video not playing",()->core.getTimePos()>0 && !core.getState().audioOnly);
        long attempt=core.getState().attempt;
        for(String phase:new String[]{"start","end"}){
            if(phase.equals("end"))SystemClock.sleep(seconds*1000L);
            Log.i(TAG,"videoOnly "+phase+" requested="+hwdec+" hwdec="+mpv.getPropertyString("hwdec-current")
                    +" pixfmt="+mpv.getPropertyString("video-params/pixelformat")+" pos="+core.getTimePos()
                    +" drop="+mpv.getPropertyString("frame-drop-count")+" dropdec="+mpv.getPropertyString("decoder-frame-drop-count"));
        }
        check(core.getState().attempt==attempt && !core.getState().eofReached && !core.getState().paused,"video trial interrupted");
        close();
    }

    private void extractOnly() throws Exception {
        launch();
        check(graph.equals("full") || graph.equals("fast"),"invalid graph");
        useFull(graph.equals("full"));
        runOnMainSync(()->{activity.music=null;core.analysis(analysis);});
        NativeCore mpv=core.subtitleCore();
        loadedAt(0,()->core.play(media));
        until("audio not playing",()->core.getState().audioOnly && core.getTimePos()>0 &&
                (!analysis || mpv.signalCount()>0));
        long start=mpv.signalCount();
        long attempt=core.getState().attempt;
        Log.i(TAG,"extractOnly start channels=7 graph="+graph+" enabled="+analysis+" seconds="+seconds+" rows="+start);
        signalRows(mpv);
        double[] mean=new double[14], max=new double[14];
        java.util.Arrays.fill(max,-100);
        int count=0;
        for(int sec=0;sec<seconds;sec++){
            SystemClock.sleep(1000);
            double[] data=signalRows(mpv);
            for(int i=0;i<data.length;i+=15){
                for(int k=0;k<14;k++){
                    mean[k]+=data[i+1+k];
                    max[k]=Math.max(max[k],data[i+1+k]);
                }
                count++;
            }
        }
        long rows=mpv.signalCount()-start;
        if(count>0)for(int k=0;k<14;k++)mean[k]/=count;
        if(analysis)check(count>0,"no analysis statistics");
        Log.i(TAG,"extractOnly end graph="+graph+" channels=7 rows="+rows+" pos="+core.getTimePos()
                +" samples="+count+" meanDb="+java.util.Arrays.toString(mean)+" maxDb="+java.util.Arrays.toString(max));
        useFull(false);
        check(attempt==core.getState().attempt && !core.getState().paused && !core.getState().eofReached
                && (analysis ? rows>0 : rows==0) && mpv.getPropertyString("current-vo")==null,"invalid extraction trial");
        close();
    }

    // -e scenario visualizer with the usual -e media content://media/... argument.
    private void visualizer() throws Exception {
        launch();
        runOnMainSync(()->activity.music=null);
        String root = "file:///sdcard/Movies/allplay_test/media/";
        NativeCore mpv = (NativeCore) field(MpvController.class, "mpv").get(core);
        for (boolean extract : new boolean[]{true,false}) {
            field(MpvController.class,"wantsAnalysis").setBoolean(core,extract);
            runOnMainSync(() -> core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL));
            for (String name : new String[]{"silent.mp4","multi.mp4","video.mp4","art.mp3","plain.mp3"}) {
                boolean audio = name.endsWith(".mp3");
                String vid = audio ? "no" : name.equals("multi.mp4") ? "2" : "1";
                String aid = name.equals("silent.mp4") ? "no" : "1";
                String width = audio ? null : name.equals("silent.mp4") ? "160" : "320";
                for (boolean next : new boolean[]{false,true}) {
                    loadedAt(0, () -> core.play(root+"plain.mp3"));
                    until("analysis not playing", () -> core.getTimePos()>0
                            && mpv.getPropertyString("current-vo")==null && (extract?mpv.signalCount()>0:mpv.signalCount()==0));
                    long attempt = core.getState().attempt;
                    if (next) {
                        runOnMainSync(() -> core.enqueue(root+name));
                        until("not queued", () -> core.playlistCount()==2);
                        loadedAt(1,core::playlistNext);
                    } else {
                        loadedAt(0, () -> core.play(root+name));
                    }
                    String label = "extract="+extract+" next="+next+" "+name;
                    until(label, () -> core.getTimePos()>0 && (audio ? mpv.getPropertyString("current-vo")==null
                            : width.equals(mpv.getPropertyString("width")))
                            && (audio && extract ? mpv.signalCount()>0 : mpv.signalCount()==0)
                            && vid.equals(mpv.getPropertyString("vid")) && aid.equals(mpv.getPropertyString("aid"))
                            && core.getState().audioOnly==audio && core.getState().hasCover==name.equals("art.mp3"));
                    check(core.getState().attempt==attempt+1, "unexpected retry "+label);
                    Log.i(TAG,label+" vid="+vid+" aid="+aid+" width="+width+" OK");
                }
            }
        }
        runOnMainSync(() -> PlaybackService.releaseService(getTargetContext()));
        close();
    }

    private void notification(String mode) throws Exception {
        launch();
        select(media);
        android.app.PendingIntent stop = notificationAction(PlaybackService.ACTION_ALLPLAY_STOP);
        long id = core.serviceId;
        if (mode.equals("handoff")) {
            runOnMainSync(() -> core.enqueue(video));
            until("video not queued", () -> core.playlistCount()==2);
            loadedAt(1, core::playlistNext);
            until("audio session not retired", () -> !PlaybackService.isRunning() && core.serviceId != id);
            double before = core.getTimePos();
            stop.send();
            SystemClock.sleep(600);
            NativeCore mpv = (NativeCore) field(MpvController.class,"mpv").get(core);
            if (core.isReady()) Log.i(TAG, "handoff audio="+core.getState().audioOnly+" vid="+mpv.getPropertyString("vid")
                    +" pixfmt="+mpv.getPropertyString("video-params/pixelformat")+" paused="+core.getState().paused
                    +" pos="+core.playlistPos()+" time="+before+" -> "+core.getTimePos());
            until("stale STOP killed video", () -> core.isReady() && !core.getState().audioOnly
                    && !core.getState().paused && core.playlistPos()==1 && core.hasMediaLoaded()
                    && core.getTimePos() > before);
            until("no active video", () -> String.valueOf(mpv.getPropertyString("vid")).matches("[1-9][0-9]*")
                    && mpv.getPropertyString("video-params/pixelformat") != null);
            close();
        } else {
            android.app.PendingIntent releaseAudio = notificationAction(PlaybackService.ACTION_ALLPLAY_RELEASE);
            boolean stopFirst = mode.equals("stopFirst");
            (stopFirst ? stop : releaseAudio).send();
            (stopFirst ? releaseAudio : stop).send();
            until("audio survived " + mode, () -> !core.isReady() && !PlaybackService.isRunning());
            CountDownLatch closed = new CountDownLatch(1);
            runOnMainSync(() -> MpvController.whenOpen(closed::countDown));
            check(closed.await(2, TimeUnit.SECONDS), "audio not destroyed");
        }
        Log.i(TAG, mode + " OK");
    }

    private android.media.session.MediaController sessionController() throws Exception {
        notificationAction(PlaybackService.ACTION_ALLPLAY_PLAYPAUSE);
        PlaybackService service = (PlaybackService) field(PlaybackService.class,"active").get(null);
        return ((android.media.session.MediaSession) field(PlaybackService.class,"session").get(service)).getController();
    }

    private void endReplay() throws Exception {
        launch();
        runOnMainSync(() -> core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL));
        for (String url : hevc==null ? new String[]{video,media} : new String[]{hevc,video,media}) {
            loadedAt(0, () -> core.load(url,null,false));
            boolean audio = url.equals(media);
            check(audio==core.getState().audioOnly && core.getState().duration>16, "endReplay sample type or duration");
            android.media.session.MediaController ctl = audio ? sessionController() : null;
            runOnMainSync(() -> core.seekAbsolute(13));
            until("initial seek", () -> core.getTimePos()>=12.9 && core.getTimePos()<16);
            long attempt = core.getState().attempt;
            for(int i=0;i<(audio ? 3 : 1);i++) {
                runOnMainSync(() -> core.seekAbsolute(core.getState().duration));
                until("no EOF "+url, () -> core.getState().eofReached && core.getState().paused);
                double end = core.getTimePos();
                check(end > core.getState().duration-1.1, "stale end position "+end);
                if(i==0) runOnMainSync(() -> activity.findViewById(R.id.btn_play_pause).performClick());
                else if(i==1) notificationAction(PlaybackService.ACTION_ALLPLAY_PLAYPAUSE).send();
                else ctl.getTransportControls().play();
                until("replay failed "+url, () -> core.getTimePos()>0 && core.getTimePos()<3
                        && !core.getState().eofReached && !core.getState().paused);
                check(core.getState().attempt==attempt, "wrong replay item");
                Log.i(TAG,"EOF "+url+" button="+i+" end="+end+" restart="+core.getTimePos());
            }
        }
        runOnMainSync(() -> PlaybackService.releaseService(getTargetContext()));
        close();
    }

    private void eqSwitch() throws Exception {
        launch();
        select(media);
        NativeCore mpv = (NativeCore) field(MpvController.class,"mpv").get(core);
        java.lang.reflect.Field rev = field(MpvController.class,"eqRevision");
        java.lang.reflect.Field failed = field(MpvController.class,"eqFailed");
        runOnMainSync(() -> {
            core.setPaused(true);
            core.setEqualizer(new int[]{7,5,3,2,1});
        });
        until("not paused", () -> core.getState().paused);
        SystemClock.sleep(1400);
        check(!failed.getBoolean(core),"failed while paused");
        runOnMainSync(core::resumeByUser);
        String revision = Long.toString(rev.getLong(core));
        until("no applied EQ", () -> revision.equals(mpv.getPropertyString("af-metadata/eq/allplay")));
        // Inject the error before the marker is created. Installing a good filter first
        // can leave a matching frame in the output queue even after changing af.
        java.lang.reflect.Field graph = field(MpvController.class,"currentAf");
        String requested = (String) graph.get(core);
        java.lang.reflect.Method apply = MpvController.class.getDeclaredMethod("applyEq");
        apply.setAccessible(true);
        runOnMainSync(() -> {
            try {
                graph.set(core, requested.replace("alimiter=","no_such_allplay_filter="));
                apply.invoke(core);
            } catch (Exception e) { throw new AssertionError(e); }
        });
        awaitRollback(mpv);
        osd(activity.getString(R.string.eq_restore));
        graph.set(core, requested);
        check(failed.getBoolean(core) && core.hasMediaLoaded(), "bad filter not bypassed");
        for(String url:new String[]{video,media,video}) {
            loadedAt(0, () -> core.load(url,null,false));
            String marker = Long.toString(rev.getLong(core));
            until("EQ lost "+url, () -> marker.equals(mpv.getPropertyString("af-metadata/eq/allplay")));
            check(!failed.getBoolean(core),"false EQ failure");
            Log.i(TAG,"confirmed EQ "+marker+" "+url);
        }
        close();
    }

    private void sessionUpdates() throws Exception {
        launch();
        loadedAt(0, () -> core.load(media,null,false));
        android.media.session.MediaController ctl = sessionController();
        until("not playing", () -> core.getTimePos()>0.5);
        runOnMainSync(() -> core.setPaused(true));
        until("pause not published", () -> ctl.getPlaybackState().getState()==2);
        long updated = ctl.getPlaybackState().getLastPositionUpdateTime();
        ctl.getTransportControls().seekTo(12500);
        until("seek not published", () -> Math.abs(ctl.getPlaybackState().getPosition()-12500)<400
                && ctl.getPlaybackState().getLastPositionUpdateTime()>updated);
        ctl.getTransportControls().play();
        runOnMainSync(() -> core.setSpeed(1.25));
        until("speed not published", () -> ctl.getPlaybackState().getPlaybackSpeed()==1.25f);
        SystemClock.sleep(700);
        // getPlaybackState() extrapolates position and timestamp on this device.
        // Count notifications actually delivered by the session instead.
        java.util.concurrent.atomic.AtomicInteger changes = new java.util.concurrent.atomic.AtomicInteger();
        android.media.session.MediaController.Callback observer = new android.media.session.MediaController.Callback() {
            @Override public void onPlaybackStateChanged(android.media.session.PlaybackState state) {
                changes.incrementAndGet();
            }
        };
        ctl.registerCallback(observer,new Handler(Looper.getMainLooper()));
        SystemClock.sleep(1500);
        ctl.unregisterCallback(observer);
        check(changes.get()==0,"redundant updates="+changes.get());
        check(ctl.getPlaybackState().getCustomActions().stream().anyMatch(
                a -> PlaybackService.ACTION_ALLPLAY_STOP.equals(a.getAction())),"missing custom STOP");
        android.app.NotificationManager manager = getTargetContext().getSystemService(android.app.NotificationManager.class);
        for (android.service.notification.StatusBarNotification record : manager.getActiveNotifications()) {
            if (record.getId()!=1) continue;
            android.app.Notification.Action[] actions = record.getNotification().actions;
            check(actions.length==4 && getTargetContext().getString(R.string.notif_stop).contentEquals(actions[3].title),"fourth action");
            actions[3].actionIntent.send();
            until("notification STOP", () -> !core.isReady() && !PlaybackService.isRunning());
            Log.i(TAG,"pause seek speed stable STOP OK");
            return;
        }
        throw new AssertionError("no playback card");
    }

    private void recovery() throws Exception {
        launch();
        select(media);
        MpvController previous = core;
        CountDownLatch closed = new CountDownLatch(1);
        runOnMainSync(() -> {
            previous.fatal();
            previous.fatal();
            MpvController.whenOpen(closed::countDown);
        });
        check(closed.await(2,TimeUnit.SECONDS) && !previous.isReady(), "fatal cleanup");
        runOnMainSync(() -> core = MpvController.get(getTargetContext()));
        select(FILE);
        check(core.generation != previous.generation, "same engine");
        Log.i(TAG, "fatal cleanup and new load OK");
        close();
    }

    // Run under the application UID. The shell only launches instrumentation.
    private void mediaStoreProbe() {
        android.content.Context app = getTargetContext();
        android.content.ContentResolver resolver = app.getContentResolver();
        Uri files = android.provider.MediaStore.Files.getContentUri("external");
        String root = "Movies/allplay_test/sub_probe/";
        String tag = "allplay.probe";
        Log.i(tag, "uid=" + android.os.Process.myUid() + " sdk=" + Build.VERSION.SDK_INT
                + " video=" + app.checkSelfPermission("android.permission.READ_MEDIA_VIDEO")
                + " audio=" + app.checkSelfPermission("android.permission.READ_MEDIA_AUDIO"));
        String[] columns = {"_id", "_display_name", "mime_type", "media_type", "relative_path", "_size", "_data"};
        boolean failed = false;
        for (String query : new String[]{"A", "B"}) {
            boolean filtered = query.equals("A");
            String selection = "relative_path LIKE ?" + (filtered ? " AND media_type = ?" : "");
            String[] args = filtered ? new String[]{root + "%", "5"} : new String[]{root + "%"};
            int count = 0;
            try (Cursor c = resolver.query(files, columns, selection, args, null)) {
                if (c == null) throw new IllegalStateException("no cursor");
                while (c.moveToNext()) {
                    // SQL LIKE treats underscores as wildcards.
                    if (c.isNull(4) || !c.getString(4).startsWith(root)) continue;
                    long id = c.getLong(0);
                    Uri uri = android.content.ContentUris.withAppendedId(files, id);
                    String status = "OK";
                    long read = 0;
                    StringBuilder hex = new StringBuilder();
                    try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "r")) {
                        if (fd == null) throw new FileNotFoundException();
                        try (java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
                            byte[] buf = new byte[32768];
                            for (int n; (n = in.read(buf)) > 0; read += n) {
                                for (int i = 0; i < n && read + i < 8; i++)
                                    hex.append(String.format(java.util.Locale.ROOT, "%02x", buf[i] & 255));
                            }
                        }
                    } catch (Exception e) {
                        status = e.getClass().getSimpleName();
                    }
                    count++;
                    Log.i(tag, "query=" + query + " name=" + c.getString(1) + " id=" + id
                            + " media_type=" + c.getInt(3) + " mime_type=" + c.getString(2)
                            + " data=" + !c.isNull(6) + " size=" + c.getLong(5)
                            + " open=" + status + " bytes=" + read + " hex=" + hex);
                }
                Log.i(tag, "query=" + query + " rows=" + count);
            } catch (Exception e) {
                Log.e(tag, "query=" + query + " error=" + e.getClass().getSimpleName());
                failed = true;
            }
        }
        if (failed) throw new AssertionError("MediaStore query failed");
    }

    private void sheets() throws Exception {
        launch();
        int position=Prefs.subPosition(activity);
        float scale=Prefs.subScale(activity);
        try{sheetChecks();}
        catch(Throwable failure){
            if(core.isReady()){
                NativeCore engine=core.subtitleCore();
                Integer count=engine.getPropertyInt("track-list/count");
                for(int i=0;count!=null && i<count;i++){
                    StringBuilder line=new StringBuilder("track "+i);
                    for(String k:new String[]{"id","type","lang","title","codec","external-filename","selected"})
                        line.append(" ").append(k).append("=").append(engine.getPropertyString("track-list/"+i+"/"+k));
                    Log.e(TAG,line.toString());
                }
            }
            throw failure;
        }finally{
            runOnMainSync(()->{
                Prefs.apply(activity,Prefs.K_SUB_POSITION,position);
                Prefs.apply(activity,Prefs.K_SUB_SCALE,scale);
                if(core.isReady()){core.setSubPos(position);core.setSubScale(scale);}
            });
        }
    }
    private void sheetChecks() throws Exception {
        select(media);
        java.lang.reflect.Field neighbors=field(MpvController.class,"neighbors");
        until("automatic subtitle unresolved",()->{
            try{if(neighbors.get(core)!=null)return false;}
            catch(IllegalAccessException e){throw new AssertionError(e);}
            for(NativeCore.External f:core.subtitleCore().external.values())if(!f.waiting.isEmpty())return false;
            return true;
        });
        runOnMainSync(()->core.setPaused(true));
        String sample=SLOW+"sample.srt";
        int initial=core.subTrackCount();
        for(int i=0;i<2;i++){
            CountDownLatch done=new CountDownLatch(1);
            runOnMainSync(()->core.addSubtitle(sample,null,"sample.srt",null,rc->{if(rc>=0)done.countDown();}));
            check(done.await(3,TimeUnit.SECONDS),"attach");
            check(core.subTrackCount()==initial+1,"duplicate sid");
        }
        NativeCore.External file=core.subtitleCore().external.get(sample);
        check(file!=null && file.ids.size()==1,"missing external filename");
        CountDownLatch done=new CountDownLatch(1);
        runOnMainSync(()->core.reread(file,"UTF-8",rc->{if(rc>=0)done.countDown();}));
        check(done.await(3,TimeUnit.SECONDS) && core.subTrackCount()==initial+1,"reread failed");
        NativeCore mpv=core.subtitleCore();
        String other=SLOW+"other.srt";
        CountDownLatch second=new CountDownLatch(1);
        runOnMainSync(()->core.addSubtitle(other,null,"other.srt",null,rc->{if(rc>=0)second.countDown();}));
        check(second.await(3,TimeUnit.SECONDS),"add second");
        NativeCore.External b=mpv.external.get(other);
        String primary=mpv.external.get(sample).selected;
        runOnMainSync(()->{
            for(String key:new String[]{"sid","secondary-sid"}){
                core.setSubVisible(false);
                check(!mpv.getPropertyBoolean("sub-visibility") && !mpv.getPropertyBoolean("secondary-sub-visibility"),"hide");
                check(core.selectSub(core.getState(),key,key.equals("sid")?primary:b.selected),"select "+key);
                check(core.getSubVisible(),"hidden "+key);
            }
        });
        CountDownLatch reloaded=new CountDownLatch(1);
        runOnMainSync(()->core.reread(b,"UTF-8",rc->{if(rc>=0)reloaded.countDown();}));
        check(reloaded.await(3,TimeUnit.SECONDS),"secondary reread");
        check(primary.equals(mpv.getPropertyString("sid")) &&
                mpv.external.get(other).selected.equals(mpv.getPropertyString("secondary-sid")) &&
                !b.selected.equals(mpv.getPropertyString("secondary-sid")),"lost subtitle role");
        runOnMainSync(()->{core.setSubPos(94);activity.showSubtitles();});
        waitForIdleSync();
        java.lang.reflect.Field ref=field(MainActivity.class,"sheet");
        SubtitleSheet sub=(SubtitleSheet)ref.get(activity);
        check(sub.isShowing() && sub.getWindow().getAttributes().dimAmount==0,"subtitle dim");
        check(sub.getWindow().getAttributes().height<=activity.getWindow().getDecorView().getHeight()*.45+1,"height");
        check(core.getSubPos()<55,"no preview");
        runOnMainSync(sub::dismiss);
        until("overlay not respected",()->Prefs.subPosition(activity)==94 && core.getSubPos()<94);
        java.lang.reflect.Method hide=MainActivity.class.getDeclaredMethod("hideOverlay");
        java.lang.reflect.Method show=MainActivity.class.getDeclaredMethod("showOverlay");
        hide.setAccessible(true);show.setAccessible(true);
        runOnMainSync(()->{try{hide.invoke(activity);}catch(Exception e){throw new AssertionError(e);}});
        until("preview not restored",()->core.getSubPos()==94);
        runOnMainSync(()->{try{show.invoke(activity);}catch(Exception e){throw new AssertionError(e);}});
        runOnMainSync(()->{
            core.setSubPos(82);
            core.setSubScale(1.25);
            mpv.setPropertyDouble("sub-delay",1.5);
            activity.showSubtitles();
        });
        waitForIdleSync();
        check(Prefs.subPosition(activity)==82 && core.getSubPos()<=51,"preview persisted");
        select(media);
        until("subtitle settings",()->Prefs.subPosition(activity)==82 && core.getSubPos()<=82 && Math.abs(core.getSubScale()-1.25*core.subFactor())<.02
                && Double.valueOf(0).equals(mpv.getPropertyDouble("sub-delay")));
        runOnMainSync(activity::showPlaylist);
        waitForIdleSync();
        PlaylistSheet list=(PlaylistSheet)ref.get(activity);
        android.widget.ListView rows=(android.widget.ListView)field(PlaylistSheet.class,"list").get(list);
        until("playlist",()->list.isShowing() && rows.getCount()==core.playlistCount() && rows.getCount()>0);
        runOnMainSync(list::dismiss);
        runOnMainSync(()->activity.subtitleResult(NativeCore.SUB_CHANGED,null));
        osd(activity.getString(R.string.sub_changed));
        runOnMainSync(()->activity.subtitleResult(NativeCore.SUB_REPLACED,"sample.srt"));
        osd(activity.getString(R.string.sub_replaced));
    }

    private void staleActions() throws Exception {
        launch();
        select(media);
        java.lang.reflect.Field reference=field(MainActivity.class,"sheet");
        runOnMainSync(activity::showPlaylist);
        PlaylistSheet list=(PlaylistSheet)reference.get(activity);
        android.widget.ListView rows=(android.widget.ListView)field(PlaylistSheet.class,"list").get(list);
        until("initial row",()->rows.getChildCount()>0);
        android.widget.Button clear=(android.widget.Button)field(PlaylistSheet.class,"clear").get(list);
        runOnMainSync(clear::performClick);
        android.app.AlertDialog dialog=(android.app.AlertDialog)field(PlaylistSheet.class,"confirmation").get(list);
        android.view.ViewGroup line=(android.view.ViewGroup)rows.getChildAt(0);
        android.view.View jump=((android.view.ViewGroup)line.getChildAt(0)).getChildAt(0), remove=line.getChildAt(1);
        PlayerState old=core.getState();
        select(media);
        long current=core.getState().entry;
        runOnMainSync(()->{
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();
            jump.performClick();
            remove.performClick();
            core.retryFailed(old);
            for(String name:new String[]{"sid","encoding","delay"})
                check(!core.subtitleAction(old,()->{throw new AssertionError(name);}),"old "+name);
        });
        SystemClock.sleep(450);
        waitForIdleSync();
        check(!list.isShowing() && !dialog.isShowing() && core.getState().entry==current && !core.getState().idle,
                "replaced queue modified");
        runOnMainSync(()->{
            core.applyPlaybackMode(MpvController.MODE_SEQUENTIAL);
            core.play(FILE+".missing");
            core.enqueue(media);
            core.enqueue(media);
        });
        until("success after failure",()->core.hasMediaLoaded() && core.playlistPos()==1);
        SystemClock.sleep(450);
        waitForIdleSync();
        check(!core.canRetry(core.getState()) && core.playlistCount()==3 &&
                (activity.failureText==null || !activity.failureText.isShown()),"stale failure");
        runOnMainSync(()->{
            activity.onNewIntent(new android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse(media))
                    .putExtra("restart",true).putExtra("parent","forged"));
            check(!core.accepts(old),"stale picker accepted");
        });
        until("new VIEW",()->core.hasMediaLoaded() && core.playlistPos()==0 && core.getState().item!=null);
        check(!"forged".equals(core.getState().item.folder),"private extras accepted");
    }

    private void emptyLabel(LibraryActivity lib,android.view.ViewGroup holder,int label,int n){
        until("empty message "+label,()->holder.isShown() && holder.getChildCount()>=2 &&
            lib.getString(label,n).contentEquals(((android.widget.TextView)holder.getChildAt(1)).getText()));
    }

    private android.widget.TextView storageText(android.view.View view,String text,boolean click){
        if((!click||view instanceof android.widget.Button) && view instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView)view).getText()))
            return (android.widget.TextView)view;
        if(view instanceof android.view.ViewGroup){
            android.view.ViewGroup g=(android.view.ViewGroup)view;
            for(int i=0;i<g.getChildCount();i++){
                android.widget.TextView v=storageText(g.getChildAt(i),text,click);
                if(v!=null)return v;
            }
        }
        return null;
    }
    private void storageWait(StorageActivity a,String text,boolean click){
        until("storage "+text,45000,()->{
            android.widget.TextView v=storageText(a.getWindow().getDecorView(),text,click);
            if(v==null||!v.isShown())return false;
            if(click){
                if(!v.isEnabled())return false;
                v.performClick();
            }
            return true;
        });
    }
    private void verifyFixture(TrashPolicy.Row r,String suffix)throws Exception{
        String token=fixture.getString("token","");
        check(token.matches("[a-f0-9]{32}") && r!=null && r.volume.equals("external_primary")
            && !r.trashed && r.name.equals("ap203trash_"+token+suffix+".mp3")
            && r.folder.equals("Movies/allplay_test_203/") && r.size==Long.parseLong(fixture.getString("size"))
            && r.size>0 && r.size<4000000,"unexpected test file "+suffix);
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        try(java.io.InputStream in=getTargetContext().getContentResolver().openInputStream(MediaFiles.uri(r))){
            byte[] buffer=new byte[16384];
            for(int n;(n=in.read(buffer))!=-1;)digest.update(buffer,0,n);
        }
        check(String.format("%064x",new java.math.BigInteger(1,digest.digest())).equals(fixture.getString("sha")),"fixture hash");
    }

    // Only on newly generated, byte-verified pairs. The operator handles each Android dialog.
    private void trashButtons(StorageActivity ui,TrashPolicy.Row current)throws Exception{
        java.lang.reflect.Method show=StorageActivity.class.getDeclaredMethod("trash",java.util.List.class);
        show.setAccessible(true);
        java.lang.reflect.Field root=field(StorageActivity.class,"root");
        TrashPolicy.Row missing=current.uncertain();
        for(boolean reverse:new boolean[]{false,true}){
            java.util.List<TrashPolicy.Row> pair=reverse?java.util.Arrays.asList(missing,current):
                    java.util.Arrays.asList(current,missing);
            runOnMainSync(()->{
                try{
                    show.invoke(ui,pair);
                    android.widget.ListView list=(android.widget.ListView)((android.view.ViewGroup)root.get(ui)).getChildAt(2);
                    android.widget.TextView restore=null;
                    for(int i=0;i<list.getCount();i++){
                        android.view.View row=list.getAdapter().getView(i,null,list);
                        android.widget.TextView action=storageText(row,ui.getString(R.string.trash_undo),true);
                        if(action!=null){
                            check(restore==null,"two restore buttons for one ID");
                            restore=action;
                        }
                    }
                    check(restore!=null && restore.performClick(),"no restore button");
                }catch(Exception e){throw new AssertionError(e);}
            });
            TrashPolicy plan=(TrashPolicy)field(StorageActivity.class,"reviewed").get(ui);
            check(!plan.move && plan.targets.size()==1 && plan.targets.get(0)==current,"wrong restore target");
        }
    }

    private void trashTest()throws Exception{
        MediaFiles files=new MediaFiles(getTargetContext(),new CancellationSignal());
        TrashPolicy.Row a=files.resolve(Uri.parse(media)),b=files.resolve(Uri.parse(video));
        verifyFixture(a,"a");
        if("restore".equals(fixture.getString("phase"))){
            // Reconstruct an interrupted request only for a generated test pair.
            long id=android.content.ContentUris.parseId(Uri.parse(video));
            String name=a.name.substring(0,a.name.length()-5)+"b.mp3";
            TrashPolicy.Row old=new TrashPolicy.Row(a.volume,a.version,id,name,a.folder,a.kind,a.size,0,false,0);
            TrashPolicy.Row trash=files.current(old);
            check(old.matches(trash) && trash.trashed && trash.name.equals(name)
                    && (a.folder.equals(trash.folder)||(".trash-storage/"+a.folder).equals(trash.folder)),"fixture trash");
            if("yes".equals(fixture.getString("repair"))&&files.trash().isEmpty()){
                TrashPolicy plan=new TrashPolicy(java.util.Collections.singletonList(
                    new TrashPolicy.Group(a,java.util.Collections.singletonList(old))),true);
                check(files.journal.begin(java.util.UUID.randomUUID().toString(),42,plan),"record pending move");
            }
            check(files.trash().size()==1 && old.matches(files.trash().get(0)),"interrupted request");
            StorageActivity restore=(StorageActivity)startActivitySync(new android.content.Intent(getTargetContext(),
                    StorageActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
            try{
                storageWait(restore,restore.getString(R.string.trash_undo),true);
                Log.i(TAG,"203 fixture "+id+" RESTORE");
                storageWait(restore,restore.getString(R.string.trash_undo),true);
                storageWait(restore,restore.getString(R.string.restore_result,1,0,0),false);
                verifyFixture(files.current(old),"b");
                check(files.trash().isEmpty(),"pending should not show a restored row");
            }finally{runOnMainSync(restore::finish);}
            return;
        }
        verifyFixture(b,"b");
        check(files.trash().isEmpty(),"expected isolated empty test history");
        java.util.List<java.util.List<TrashPolicy.Row>> groups=files.compare(java.util.Arrays.asList(a,b));
        check(groups.size()==1 && groups.get(0).size()==2 && a.same(groups.get(0).get(0)),"duplicate pair");
        StorageActivity ui=(StorageActivity)startActivitySync(new android.content.Intent(getTargetContext(),
                StorageActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        try{
            storageWait(ui,ui.getString(R.string.trash_empty),false);
            java.lang.reflect.Method show=StorageActivity.class.getDeclaredMethod("copies",java.util.List.class);
            show.setAccessible(true);
            int keep=android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            check((ui.getWindow().getAttributes().flags&keep)==0,"screen kept after scan");
            String phase=fixture.getString("phase","");
            boolean recreate="recreate".equals(phase);
            if(recreate){
                create();
                loadedAt(-1,()->core.play(media));
            }
            StorageActivity receipt=ui;
            for(boolean cancel:new boolean[]{true,false}){
                runOnMainSync(()->{
                    try{show.invoke(ui,groups);}catch(Exception e){throw new AssertionError(e);}
                });
                storageWait(ui,ui.getString(R.string.dupes_keep),true);
                storageWait(ui,ui.getString(R.string.trash_move),true);
                if(cancel){
                    storageWait(ui,ui.getString(R.string.action_cancel),true);
                    storageWait(ui,ui.getString(R.string.trash_move),true);
                    for(boolean back:new boolean[]{true,false}){
                        runOnMainSync(()->{
                            android.view.View root=ui.getWindow().getDecorView();
                            storageText(root,ui.getString(R.string.trash_move),true).performClick();
                            if(back)ui.onBackPressed();
                            else storageText(root,ui.getString(R.string.cd_close),true).performClick();
                            check(!ui.isFinishing() && (ui.getWindow().getAttributes().flags&keep)==0,"lost selection during check");
                        });
                        storageWait(ui,ui.getString(R.string.dupes_keep),false);
                        storageWait(ui,ui.getString(R.string.trash_move),true);
                    }
                }
                TrashPolicy plan=(TrashPolicy)field(StorageActivity.class,"reviewed").get(ui);
                check(plan!=null && plan.targets.size()==1 && b.same(plan.targets.get(0)) && a.same(plan.groups.get(0).keep),"wrong selection");
                verifyFixture(files.current(a),"a");
                verifyFixture(files.current(b),"b");
                Log.i(TAG,"203 fixture "+b.id+(cancel?" CANCEL":" MOVE"));
                runOnMainSync(()->{
                    storageText(ui.getWindow().getDecorView(),ui.getString(R.string.trash_move),true).performClick();
                    check((ui.getWindow().getAttributes().flags&keep)!=0,"screen not kept during verification");
                });
                if(cancel){
                    java.lang.reflect.Field waiting=field(StorageActivity.class,"waiting");
                    until("waiting for consent",()->{
                        try{return waiting.getBoolean(ui);}catch(Exception e){return false;}
                    });
                    runOnMainSync(ui::onBackPressed);
                    check(!ui.isFinishing(),"lost consent receiver");
                    storageWait(ui,ui.getString(R.string.dupes_keep),false);
                    check((ui.getWindow().getAttributes().flags&keep)==0,"screen kept after cancel");
                    check(files.unchanged(b)&&files.trash().isEmpty(),"cancel changed file");
                }else if(recreate || "orphan".equals(phase)){
                    java.lang.reflect.Field waiting=field(StorageActivity.class,"waiting");
                    until("no system request",()->{
                        try{return waiting.getBoolean(ui);}catch(Exception e){return false;}
                    });
                    if(!recreate){
                        // Instrumentation ends normally before the operator answers the dialog.
                        return;
                    }
                    loadedAt(-1,()->core.play(video));
                    check(!core.getState().idle && video.equals(core.getState().source.uri.toString()),"track switch");
                    ActivityMonitor monitor=addMonitor(StorageActivity.class.getName(),null,false);
                    runOnMainSync(ui::recreate);
                    receipt=(StorageActivity)waitForMonitorWithTimeout(monitor,20000);
                    removeMonitor(monitor);
                    check(receipt!=null && receipt!=ui,"not recreated");
                }
            }
            storageWait(receipt,receipt.getString(R.string.trash_result,1,0,0),false);
            if(recreate)until("moved track still playing",()->core.getState().idle);
            java.util.List<TrashPolicy.Row> history=files.trash();
            check(history.size()==1&&b.identity(history.get(0))&&files.unchanged(a)&&files.inTrash(Uri.parse(video)),"trash state");
            trashButtons(receipt,history.get(0));
            Log.i(TAG,"203 fixture "+b.id+" RESTORE");
            storageWait(receipt,receipt.getString(R.string.trash_undo),true);
            storageWait(receipt,receipt.getString(R.string.restore_result,1,0,0),false);
            check(files.trash().isEmpty() && files.unchanged(a),"restore state");
            if(recreate)runOnMainSync(receipt::finish);
            // The same journal reopened after an interrupted dialog must block both roles.
            TrashPolicy first=new TrashPolicy(java.util.Collections.singletonList(
                new TrashPolicy.Group(a,java.util.Collections.singletonList(b))),true);
            String nonce=java.util.UUID.randomUUID().toString();
            check(files.journal.begin(nonce,51,first),"orphan move");
            TrashPolicy reverse=new TrashPolicy(java.util.Collections.singletonList(
                new TrashPolicy.Group(b,java.util.Collections.singletonList(a))),true);
            MediaFiles reopened=new MediaFiles(getTargetContext(),new CancellationSignal());
            reopened.journal.list(reopened,true);
            check(reopened.trash().isEmpty() && !reopened.journal.begin("reverse",52,reverse)
                && reopened.journal.answer(nonce,52,false)==null
                && !reopened.journal.begin("again",53,first),"orphan request lost");
            check(reopened.journal.answer(nonce,51,false)!=null,"orphan code");
            verifyFixture(files.current(b),"b");
        }finally{runOnMainSync(ui::finish);if(core!=null)close();}
    }

    // Run immediately after resumeWrite, without clearing test data.
    private long resumeTime()throws Exception{
        LibraryActivity lib=(LibraryActivity)startActivitySync(new android.content.Intent(getTargetContext(),
                LibraryActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        try{
            android.widget.Button[] tabs=(android.widget.Button[])field(LibraryActivity.class,"buttons").get(lib);
            MediaRows rows=(MediaRows)field(LibraryActivity.class,"adapter").get(lib);
            android.view.View list=(android.view.View)field(LibraryActivity.class,"list").get(lib);
            until("initial resume",()->tabs[0].isSelected() && rows.getCount()==1 && list.isShown());
            runOnMainSync(tabs[1]::performClick);
            until("video list",()->tabs[1].isSelected() && rows.getCount()>0 && list.isShown());
            CountDownLatch frame=new CountDownLatch(1);
            long[] times=new long[2];
            runOnMainSync(()->{
                list.getViewTreeObserver().addOnDrawListener(()->{
                    if(frame.getCount()>0 && tabs[0].isSelected() && list.isShown() && rows.getCount()==1
                        && media.equals(rows.getItem(0).url) && rows.getItem(0).position>0){
                        times[1]=SystemClock.elapsedRealtimeNanos();
                        frame.countDown();
                    }
                });
                times[0]=SystemClock.elapsedRealtimeNanos();
                tabs[0].performClick();
            });
            check(frame.await(5,TimeUnit.SECONDS),"resume row did not draw");
            return (times[1]-times[0])/1000;
        }finally{runOnMainSync(lib::finish);}
    }
    private void musicOnly() throws Exception {
        LibraryActivity lib=(LibraryActivity)startActivitySync(new android.content.Intent(getTargetContext(),
                LibraryActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        android.widget.CheckBox box=(android.widget.CheckBox)field(LibraryActivity.class,"music").get(lib);
        android.widget.Button[] tabs=(android.widget.Button[])field(LibraryActivity.class,"buttons").get(lib);
        android.widget.EditText query=(android.widget.EditText)field(LibraryActivity.class,"input").get(lib);
        MediaRows rows=(MediaRows)field(LibraryActivity.class,"adapter").get(lib);
        boolean original=box.isChecked();
        try{
            runOnMainSync(()->{
                if(box.isChecked())box.performClick();
                tabs[1].performClick();
                query.setText("ap203song");
                box.performClick();
            });
            until("filter or tab",()->tabs[1].getVisibility()==android.view.View.GONE && tabs[2].isSelected()
                    && rows.getCount()==1 && rows.getItem(0).kind==LibraryRules.AUDIO
                    && "ap203song".contentEquals(query.getText()));
            check(lib.getSharedPreferences(Prefs.FILE,0).getBoolean("musicOnly",false)
                && lib.getSharedPreferences(Prefs.FILE,0).getBoolean("backToVideo",false),"not saved");
            java.lang.reflect.Method select=LibraryActivity.class.getDeclaredMethod("toggleSelection",MediaItem.class);
            select.setAccessible(true);
            java.lang.reflect.Field selected=field(LibraryActivity.class,"selected");
            MediaItem fixtureSong=rows.getItem(0);
            check("Movies/allplay_test_203/".equals(fixtureSong.folder)&&"ap203song.mp3".equals(fixtureSong.name)
                && fixtureSong.size==2881035,"wrong music sample");
            runOnMainSync(()->{
                try{select.invoke(lib,fixtureSong);}catch(Exception e){throw new AssertionError(e);}
                check(!box.isEnabled(),"selection not guarded while reading");
                lib.onBackPressed();
            });
            SystemClock.sleep(300);
            check(box.isEnabled() && ((java.util.Map<?,?>)selected.get(lib)).isEmpty(),"late selection");
            runOnMainSync(()->{box.performClick();query.setText("ap203a.");});
            until("video tab not restored",()->tabs[1].isSelected()&&rows.getCount()==1
                    &&rows.getItem(0).kind==LibraryRules.MOVIE);
            runOnMainSync(()->{box.performClick();tabs[0].performClick();});
            until("empty resume",()->tabs[0].isSelected() && rows.getCount()==0 && box.isShown());
            android.view.ViewGroup holder=(android.view.ViewGroup)field(LibraryActivity.class,"placeholder").get(lib);
            emptyLabel(lib,holder,R.string.music_resume,0);
            runOnMainSync(tabs[2]::performClick);
            until("music tab",()->rows.getCount()>0&&tabs[2].isSelected());
            java.lang.reflect.Field all=field(LibraryActivity.class,"all");
            all.set(lib,java.util.Collections.emptyList());
            runOnMainSync(()->query.setText(""));
            emptyLabel(lib,holder,R.string.empty_audio,0);
            check(holder.getChildCount()==4,"missing show all or add folder");
            runOnMainSync(()->query.setText("ap203a."));
            emptyLabel(lib,holder,R.string.search_none,0);
            all.set(lib,java.util.Collections.singletonList(new MediaItem("content://media/external/video/media/1",
                "ap203a.mp4","video/mp4","",LibraryRules.MOVIE,1,0,0)));
            runOnMainSync(()->query.setText(""));
            emptyLabel(lib,holder,R.string.music_hidden,1);
            runOnMainSync(()->query.setText("ap203a."));
            emptyLabel(lib,holder,R.string.music_none,1);
            runOnMainSync(()->holder.getChildAt(2).performClick());
            until("show all lost query",()->tabs[1].isSelected()&&!box.isChecked()&&"ap203a.".contentEquals(query.getText())
                && rows.getCount()==1 && rows.getItem(0).kind==LibraryRules.MOVIE);
        }finally{
            runOnMainSync(()->{if(box.isChecked()!=original)box.performClick();lib.finish();});
        }
    }

    private void backgroundMusic() throws Exception {
        launch();
        select(media);
        NativeCore mpv=core.subtitleCore();
        long[] status=new long[7];
        until("no scene",()->{mpv.sceneStatus(status);return status[1]>2;});
        runOnMainSync(()->activity.moveTaskToBack(true));
        SystemClock.sleep(1800);
        mpv.sceneStatus(status);
        long frames=status[1];
        double pos=core.getTimePos();
        SystemClock.sleep(31000);
        mpv.sceneStatus(status);
        Log.i(TAG,"backgroundMusic frames="+frames+"->"+status[1]+" pos="+pos+"->"+core.getTimePos()
            +" vid="+mpv.getPropertyString("vid")+" vo="+mpv.getPropertyString("current-vo"));
        check(status[1]==frames&&core.getTimePos()>pos+28,"activity still rendering or audio stalled");
        check(!field(MpvController.class,"extracting").getBoolean(core) &&
            "no".equals(mpv.getPropertyString("vid")),"hidden decoder or extraction");
        close();
    }
    private void libraryTest() throws Exception {
        LibraryActivity lib=(LibraryActivity)startActivitySync(new android.content.Intent(getTargetContext(),
                LibraryActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        waitForIdleSync();
        check(MpvController.peek()==null,"engine started in library");
        if(!scenario.equals("library")){
            android.widget.Button[] buttons=(android.widget.Button[])field(LibraryActivity.class,"buttons").get(lib);
            runOnMainSync(buttons[1]::performClick);
            android.view.ViewGroup box=(android.view.ViewGroup)field(LibraryActivity.class,"permissions").get(lib);
            String expected=lib.getString(scenario.equals("libraryPartial")?R.string.perm_partial_banner:R.string.perm_denied_desc);
            until("permission banner",()->box.getChildCount()>0 &&
                    expected.contentEquals(((android.widget.TextView)box.getChildAt(0)).getText()));
            check(MpvController.peek()==null,"permission prompt started engine");
            return;
        }
        ActivityMonitor monitor=addMonitor(MainActivity.class.getName(),null,false);
        runOnMainSync(()->lib.startActivity(new android.content.Intent(lib,MainActivity.class)
                .setAction(android.content.Intent.ACTION_VIEW).setData(Uri.parse(media))));
        activity=(MainActivity)waitForMonitorWithTimeout(monitor,3000);
        removeMonitor(monitor);
        check(activity!=null,"player not started");
        until("view not playing",()->MpvController.peek()!=null && MpvController.peek().getState().timePos>0);
        runOnMainSync(activity::onBackPressed);
        until("back to library",lib::hasWindowFocus);
    }

    private void libraryPlayback() throws Exception {
        launch();
        if(scenario.equals("intents")){
            Uri uri=Uri.parse(media);
            select(media);
            long old=core.getState().attempt;
            runOnMainSync(()->activity.onNewIntent(new android.content.Intent(android.content.Intent.ACTION_SEND)
                    .putExtra(android.content.Intent.EXTRA_STREAM,uri)));
            until("SEND",()->core.getState().attempt>old && core.getState().timePos>0);
            long next=core.getState().attempt;
            java.util.ArrayList<Uri> two=new java.util.ArrayList<>(java.util.Arrays.asList(uri,Uri.parse(FILE)));
            runOnMainSync(()->activity.onNewIntent(new android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE)
                    .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM,two)));
            until("SEND_MULTIPLE",()->core.getState().attempt>next && core.playlistCount()==2 && core.playlistPos()==0);
            return;
        }
        if(scenario.equals("fill")){
            MediaCatalog cat=new MediaCatalog(activity,new CancellationSignal());
            MediaItem chosen=cat.resolve(Uri.parse(media));
            MediaCatalog.Folder folder=cat.siblings(chosen);
            int index=MediaCatalog.sort(folder.peers,0,false).indexOf(folder.peers.get(folder.selected));
            check(folder.peers.size()>1,"need peers");
            java.util.concurrent.atomic.AtomicInteger starts=new java.util.concurrent.atomic.AtomicInteger();
            core.addStateListener(s->{if(s.event==6)starts.incrementAndGet();});
            select(media);
            long entry=core.getState().entry;
            until("folder order",()->core.playlistCount()==folder.peers.size()&&core.playlistPos()==index);
            double t=core.getState().timePos;
            until("playback continues",()->core.getState().timePos>t+0.4);
            check(starts.get()==1 && core.getState().entry==entry,"unexpected restart");
            return;
        }
        select(media);
        if(scenario.equals("resumeCheck")){
            until("resume after process death",()->Math.abs(core.getState().timePos-18)<3);
            if(core.getState().hwdecActive){
                until("resume moving",()->core.getTimePos()>20);
                check(core.getState().hwdecActive && core.subtitleCore().decoderReason()==0,"fallback on resume");
            }
            return;
        }
        until("video",()->!core.getState().audioOnly && core.getState().duration>30 && core.getState().timePos>1);
        runOnMainSync(()->core.seekAbsolute(18));
        until("seek",()->Math.abs(core.getState().timePos-18)<2);
        runOnMainSync(()->core.setPaused(true));
        until("pause",()->core.getState().paused);
        CountDownLatch saved=new CountDownLatch(1);
        ResumeStore.list(activity,rows->{if(rows!=null)for(MediaItem m:rows)
            if(m.url.equals(media)&&Math.abs(m.position-18)<2)saved.countDown();});
        check(saved.await(3,TimeUnit.SECONDS),"missing checkpoint");
    }

    // Instrumentation covers dispatch and cleanup, not OS background restrictions.
    private void coldActions() throws Exception {
        android.content.Context ctx=getTargetContext();
        check(MpvController.peek()==null,"expected cold process");
        for(String action:new String[]{"PREV","NEXT","PLAYPAUSE","STOP","RELEASE"}){
            android.content.Intent i=new android.content.Intent(ctx,PlaybackService.class)
                    .setAction(ctx.getPackageName()+"."+action).putExtra("session",17L);
            ctx.startService(i);
            SystemClock.sleep(250);
            waitForIdleSync();
            check(!PlaybackService.isRunning() && MpvController.peek()==null,"orphan "+action);
            for(android.service.notification.StatusBarNotification n:ctx.getSystemService(android.app.NotificationManager.class).getActiveNotifications())
                check(n.getId()!=1,"stale notification "+action);
        }
        launch();
        long t=SystemClock.elapsedRealtime();
        select(media);
        until("foreground deadline",()->ongoing(ctx.getSystemService(android.app.NotificationManager.class)));
        check(SystemClock.elapsedRealtime()-t<5000,"foreground late");
        close();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if(scenario.equals("trash")){trashTest();result.putString("result","PASS");return;}
            if(scenario.equals("resumeTime")){result.putLong("resumeUs",resumeTime());result.putString("result","PASS");return;}
            if(scenario.equals("musicOnly")){musicOnly();result.putString("result","PASS");return;}
            if (scenario.equals("libraryDenied")||scenario.equals("libraryPartial")){
                libraryTest();
                result.putString("result","PASS");
                return;
            }
            if ("mediaStoreProbe".equals(scenario)) {
                mediaStoreProbe();
                result.putString("result", "DONE");
                return;
            }
            if(scenario.equals("killRead")){killRead();return;}
            check(media != null && media.startsWith("content://media/"), "pass -e media content://media/...");
            if(scenario.equals("coldActions"))coldActions();
            else if (scenario.equals("library")) libraryTest();
            else if(scenario.equals("sheets")) sheets();
            else if(scenario.equals("staleActions")) staleActions();
            else if (scenario.equals("fill")||scenario.equals("intents")||scenario.equals("resumeWrite")
                    ||scenario.equals("resumeCheck")) libraryPlayback();
            else if (scenario.equals("all")) {
                for (String mode : new String[]{"open","stop","pipe","read"}) stall(mode);
                playlist();
            } else if (scenario.equals("playlist")) playlist();
            else if (scenario.equals("shutdown")) shutdown();
            else if (scenario.equals("saturation")) saturation();
            else if (scenario.equals("screen")) screen();
            else if (scenario.equals("controls")) controls();
            else if (scenario.equals("navigation")) navigation();
            else if (scenario.equals("partial")) partial();
            else if (scenario.equals("partialThird")) partialThird();
            else if (scenario.equals("idle")) idle();
            else if (scenario.equals("emptyShuffle")) emptyShuffle();
            else if (scenario.equals("replay")) replay();
            else if (scenario.equals("boundaries")) boundaries();
            else if (scenario.equals("visualizer")) visualizer();
            else if (scenario.equals("videoOnly")) videoOnly();
            else if (scenario.equals("backgroundMusic"))backgroundMusic();
            else if (scenario.equals("decoderFirst")||scenario.equals("decoderStall")) pictureTest();
            else if (scenario.equals("decoderSeek"))longSeek();
            else if (scenario.startsWith("decoder")) decoderTest();
            else if (scenario.equals("extractOnly")) extractOnly();
            else if (scenario.equals("pipWindows")) pipWindows();
            else if (scenario.equals("rotation") || scenario.equals("surfaceSize") || scenario.equals("splitFocus")) windows();
            else if (scenario.equals("sceneOnly")) sceneOnly();
            else if (scenario.equals("sceneStress") || scenario.equals("sceneScreen")) sceneStress(scenario.equals("sceneScreen"));
            else if (scenario.equals("endReplay")) endReplay();
            else if (scenario.equals("eqSwitch")) eqSwitch();
            else if (scenario.equals("sessionUpdates")) sessionUpdates();
            else if (scenario.equals("handoff") || scenario.equals("stopFirst")
                    || scenario.equals("releaseFirst")) notification(scenario);
            else if (scenario.equals("recovery")) recovery();
            else if (scenario.equals("metadata")) metadata();
            else stall(scenario);
            result.putString("result","PASS");

        } catch (Throwable t) {
            Log.e(TAG, "regression failed", t);
            result.putString("error", t.toString());
        } finally {
            drain.countDown();
            try{
                drainProxy();
            }catch(Throwable t){
                Log.e(TAG,"proxy cleanup failed",t);
                result.remove("result");
                result.putString("error",result.getString("error","")+" "+t);
            }
            finish(result.containsKey("error") ? 0 : -1, result);
        }
    }
}
