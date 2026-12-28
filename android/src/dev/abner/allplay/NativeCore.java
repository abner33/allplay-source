package dev.abner.allplay;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;
import java.util.ArrayList;
import android.os.CancellationSignal;
import java.util.concurrent.*;

/** Main-thread commands. Rust calls openFd and onSnapshot on its own threads. */
final class NativeCore {
    static final boolean DIAGNOSTICS = false;
    static { System.loadLibrary("allplay_core"); }

    private final Context context;
    private final MpvController controller;
    private final ConcurrentHashMap<Long, Source> sources = new ConcurrentHashMap<>();
    static final class Source {
        final long tag, batch;
        final Uri uri;
        final String key;
        volatile MediaItem item;
        boolean expand, restart;
        CompletableFuture<MediaItem> metadata;
        Source(long tag, long batch, String url, String key) {
            this.tag = tag;
            this.batch = batch;
            this.uri = Uri.parse(url);
            this.key = key;
        }
        String url() { return "content".equals(uri.getScheme()) ? "allplay://" + tag : uri.toString(); }
    }
    private long nextId;
    private final Object sourceLock = new Object();
    private ArrayList<String> options = new ArrayList<>();

    NativeCore(Context context, MpvController controller) {
        this.context = context;
        this.controller = controller;
    }

    private native boolean nativeCreate(Context context, String[] options);
    private native void destroy();
    private native long cancelIo();
    // Signed result codes are separate from mpv's command errors.
    static final int SUB_CHANGED = -1000, SUB_REPLACED = 1;
    static final class SubtitleMatch {
        final long id, pair; // pair = -1 for a single file
        final String lang, flags, format, title;
        final boolean secondary;

        SubtitleMatch(long id, long pair, String lang, String flags, String format,
                      boolean secondary, String title) {
            this.id = id;
            this.pair = pair;
            this.lang = lang;
            this.flags = flags;
            this.format = format;
            this.secondary = secondary;
            this.title = title;
        }
    }

    static native int[] naturalOrder(String[] names);
    // Paths are directories relative to the video. Use "" for the same folder.
    static native SubtitleMatch[] matchSubtitles(String video, int videoCount, long[] ids,
            String[] names, String[] dirs, long[] sizes, String[] mimes, String[] preferred);
    native int positionFor(long attempt,long entry);
    native boolean isCurrent(long attempt,long entry);
    native boolean selectTrack(long attempt,long entry,boolean secondary,String id);
    private native int submitSubtitle(long tag, long pair, long attempt, long entry,
            String name, String lang, String title, String cache, String encoding);
    private native String runCommand(long tag, String[] args);
    String command(String[] args) { return runCommand(0, args); }
    native String getPropertyString(String key);
    native void sceneConfig(long attempt,int index,int step,boolean calm,int offset,int auto,boolean paused,boolean trace);
    native long sceneWindow(Surface window,int w,int h);
    native void sceneArt(long attempt,int[] pixels);
    native void sceneStatus(long[] status);
    native int surfaceFormat(android.view.Surface surface);
    native void nextSound(int[] values,int mode);
    native int soundRate();
    native void configureDecoders(String rows,String failures);
    native int checkVideo(long attempt,long entry,long now,boolean high,boolean reset);
    native int decoderReason();
    native String decoderCache();
    void scheduleDecoder(Runnable task,long delay){
        ORDER.schedule(()->{if(!closing)task.run();},delay,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    void decoderTask(Runnable task){ORDER.execute(()->{if(!closing)task.run();});}
    native boolean adoptSound(String graph,boolean extract);
    native String sound(int[] before,int[] after);
    native boolean audioFilters(String eq,boolean extract);
    native long signalCount();
    private native String[] playlistRows();

    static final class Row {
        final long entry;
        final String name;
        final double duration;
        Row(long entry,String title,double seconds){this.entry=entry;name=title;duration=seconds;}
    }

    boolean sameRows(java.util.List<Row> rows){
        String[] raw=playlistRows();
        if(raw.length!=rows.size()*3)return false;
        for(int i=0;i<rows.size();i++)if(!Long.toString(rows.get(i).entry).equals(raw[i*3]))return false;
        return true;
    }

    void rows(java.util.function.Consumer<ArrayList<Row>> done){
        long version=batch;
        ORDER.execute(()->{
            if(closing || version!=batch)return;
            ArrayList<Row> rows=new ArrayList<>();
            String[] raw=playlistRows();
            for(int i=0;i<raw.length;i+=3){
                Source s=sources.get(Long.parseLong(raw[i+1]));
                MediaItem m=s==null?null:s.item;
                Uri uri=s==null?Uri.parse(raw[i+2]):s.uri;
                String name=m==null?uri.getLastPathSegment():m.name;
                if(name!=null && m==null){
                    name=name.substring(name.lastIndexOf('/')+1);
                    if("com.android.externalstorage.documents".equals(uri.getAuthority()))
                        name=name.substring(name.lastIndexOf(':')+1);
                }
                if(m==null && s!=null && "content".equals(uri.getScheme()) &&
                        (name==null || name.matches("[0-9]+"))) name=null;
                rows.add(new Row(Long.parseLong(raw[i]),name,m==null?0:m.duration));
            }
            controller.mainHandler.post(()->{if(!closing && version==batch)done.accept(rows);});
        });
    }

    private volatile long listVersion;
    void clearQueue(){
        filling=false;
        listVersion++;
        interrupt();
        long version=batch;
        ORDER.execute(()->{
            if(!closing && version==batch) command(new String[]{"stop"});
        });
    }
    native boolean set(String key, String value, boolean option);
    private native void surface(Surface surface);

    void init() {
        if (!nativeCreate(context, options.toArray(new String[0]))) {
            throw new IllegalStateException("mpv initialization failed");
        }
        options = null;
    }

    void setOptionString(String key, String value) {
        if (options != null) {
            options.add(key);
            options.add(value);
        } else if (!set(key, value, true)) Log.w("allplay", "Option rejected: " + key);
    }

    void setPropertyString(String key, String value) {
        if (!set(key, value, false)) Log.w("allplay", "Property rejected: " + key);
    }

    void setPropertyBoolean(String key, boolean value) { setPropertyString(key, value ? "yes" : "no"); }
    void setPropertyDouble(String key, double value) { setPropertyString(key, Double.toString(value)); }
    Boolean getPropertyBoolean(String key) { return "yes".equals(getPropertyString(key)); }
    Integer getPropertyInt(String key) {
        String value = getPropertyString(key);
        return value == null ? null : Integer.valueOf(value);
    }
    Double getPropertyDouble(String key) {
        String value = getPropertyString(key);
        return value == null ? null : Double.valueOf(value);
    }
    private PlayerState disabledVideo;
    private String priorVid;
    void attachSurface(Surface value) {
        if (!value.isValid()) throw new IllegalStateException("Invalid Surface");
        surface(value);
        if (!set("vo", "gpu", false))
            throw new IllegalStateException("Cannot enable video output");
        if(disabledVideo!=null){
            if(isCurrent(disabledVideo.attempt,disabledVideo.entry)
                    && !set("file-local-options/vid",priorVid,false))
                throw new IllegalStateException("Cannot restore video track");
            disabledVideo=null;
        }
    }

    void detachSurface() {
        for (int retry = 0; retry < 3; retry++) {
            boolean stopped = set("vo", "null", false);
            stopped &= set("force-window", "no", true);
            String vo = getPropertyString("current-vo");
            if(DIAGNOSTICS)Log.i("allplay", "detach current-vo=" + vo + " retry=" + retry);
            if (stopped && (vo == null || "null".equals(vo))) {
                surface(null);
                return;
            }
            // A property read is a synchronous barrier. Keep the global ref through retry.
            if(retry==1 && disabledVideo==null){
                PlayerState item=controller.getState();
                String vid=getPropertyString("vid");
                if(vid!=null && !"no".equals(vid) && isCurrent(item.attempt,item.entry)){
                    if(set("file-local-options/vid","no",false)){
                        priorVid=vid;
                        disabledVideo=item;
                    }else Log.w("allplay","Video disable failed");
                }
            }
        }
        throw new IllegalStateException("VO still active after retries");
    }

    private static ThreadPoolExecutor pool(int size) {
        return new ThreadPoolExecutor(0, size, 15, TimeUnit.SECONDS, new SynchronousQueue<>());
    }
    // A stalled local open must leave one local slot available. Total open concurrency is four.
    private static final ThreadPoolExecutor LOCAL_OPEN = new ThreadPoolExecutor(
            2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    private static final ExecutorService REMOTE_OPEN = pool(2);
    static final ExecutorService LOCAL_METADATA = pool(2);
    private static final ExecutorService CANCEL = Executors.newFixedThreadPool(4);
    static final ExecutorService METADATA = pool(2);
    // All index-changing commands share one worker. Explicit appends may be
    // waiting for their input without blocking relative moves in the live list.
    private static final java.util.concurrent.ScheduledExecutorService ORDER = Executors.newSingleThreadScheduledExecutor();
    private static final ExecutorService COMMANDS = Executors.newSingleThreadExecutor();
    private static final ExecutorService SUBTITLES = new ThreadPoolExecutor(
            1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
    private final java.util.Map<Long, java.util.function.IntConsumer> replies = new java.util.HashMap<>();
    private final java.util.Set<Request> pending = ConcurrentHashMap.newKeySet();
    volatile long batch;
    volatile long minEpoch;
    private final java.util.Set<Long> cancelledAttempts = ConcurrentHashMap.newKeySet();
    private volatile boolean closing;
    private long sequence;
    volatile long latestAttempt;

    private static class Request implements Runnable {
        final long epoch;
        final Context context;
        final Uri uri;
        Request(long epoch, Context context, Uri uri) {
            this.epoch = epoch;
            this.context = context;
            this.uri = uri;
        }
        final CancellationSignal signal = new CancellationSignal();
        final CompletableFuture<ParcelFileDescriptor> ready = new CompletableFuture<>();

        void cancel() {
            if (!ready.complete(null)) return;
            LOCAL_OPEN.remove(this);
            // CancellationSignal.cancel may itself block in Binder.
            NativeCore.cancel(signal);
        }

        @Override public void run() {
            if (ready.isDone()) return;
            try {
                ParcelFileDescriptor result = context.getContentResolver()
                        .openFileDescriptor(uri, "r", signal);
                if (!ready.complete(result) && result != null) result.close();
            } catch (Exception e) {
                if (ready.complete(null)) Log.w("allplay", (DIAGNOSTICS?"Provider open failed: ":"Open: ")+e.getClass().getSimpleName());
            }
        }
    }

    static void cancel(CancellationSignal signal) {
        if (signal == null) return;
        CANCEL.execute(signal::cancel);
    }

    synchronized void interrupt() {
        cancelledAttempts.add(latestAttempt);
        minEpoch = cancelIo();
        for (Request r : pending) if (r.epoch < minEpoch) r.cancel();
    }

    static void terminate(Runnable destroy, java.util.function.Consumer<Boolean> done) {
        boolean success = false;
        try {
            destroy.run();
            success = true;
        } catch (Throwable e) {
            Log.e("allplay", "Native termination failed: "+e.getClass().getSimpleName());
        } finally {
            done.accept(success);
        }
    }

    void close(java.util.function.Consumer<Boolean> done) {
        closing = true;
        replace();
        ORDER.execute(() -> terminate(this::destroy, done));
    }

    void replace() {
        synchronized (sourceLock) {
            batch++;
            sources.clear();
        }
        filling=false;
        for (long id : new ArrayList<>(replies.keySet())) onReply(id, SUB_CHANGED);
        interrupt();
    }

    boolean usesGrant(String grant){
        for(Source s:sources.values())if("content".equals(s.uri.getScheme()) &&
                grant.equals(MediaCatalog.grant(s.uri.toString())))return true;
        return false;
    }

    Source source(String url, String key) {
        synchronized (sourceLock) {
            Source source = new Source(++nextId, batch, url, key);
            sources.put(source.tag, source);
            return source;
        }
    }

    private static String[] arguments(Source item, String mode) {
        String index = "insert-at".equals(mode) ? "0" : "-1";
        return isLocal(item.uri)
                ? new String[]{"loadfile",item.url(),mode,index,
                    "cache=no,demuxer-max-bytes=16MiB,demuxer-max-back-bytes=4MiB"}
                : new String[]{"loadfile",item.url(),mode,index};
    }

    private volatile boolean filling;
    volatile boolean shuffle;
    private volatile long lastLoad;
    private volatile int navigation;

    void ordered(Runnable task){
        long version=batch, order=listVersion;
        ORDER.execute(()->{
            if(!closing && version==batch && order==listVersion)task.run();
        });
    }
    void move(int direction){
        int request=navigation;
        ordered(()->{if(request==navigation)controller.moveNow(this,direction);});
    }
    void reorder(boolean random){
        navigation++;
        ordered(()->{
            if(!random || !filling)command(new String[]{random?"playlist-shuffle":"playlist-unshuffle"});
        });
    }
    private void finishOrder(){
        if(shuffle && !closing){
            controller.clearTarget();
            command(new String[]{"playlist-shuffle"});
        }
    }
    void fill(java.util.List<MediaItem> peers,int selected,Runnable failed){
        long version=batch,order=listVersion;
        filling=true;
        ORDER.execute(new Runnable(){
            int[] indices;
            int offset;
            public void run(){
                if(indices==null)indices=LibraryRules.fillOrder(peers.size(),selected);
                int end=Math.min(indices.length,offset+16);
                while(offset<end){
                    int i=indices[offset++];
                    MediaItem item=peers.get(i);
                    Source s;
                    synchronized(sourceLock){
                        if(closing || version!=batch || order!=listVersion)return;
                        s=source(item.url,item.legacy());
                        s.item=item;
                    }
                    String error=runCommand(s.tag,arguments(s,i<selected?"insert-at":"append"));
                    if(error!=null){
                        sources.remove(s.tag);
                        controller.mainHandler.post(()->{if(!closing && version==batch && order==listVersion)failed.run();});
                    }else if(i<selected)controller.prepended();
                }
                if(closing || version!=batch || order!=listVersion)return;
                if(offset<indices.length)ORDER.execute(this);
                else{filling=false;finishOrder();}
            }
        });
    }

    void load(Source source,boolean append,Runnable onError){
        long order=listVersion;
        lastLoad=source.tag;
        Runnable submit=()->{
            if(closing || source.batch!=batch || order!=listVersion)return;
            String error=runCommand(source.tag,arguments(source,append?"append":"replace"));
            if(error!=null)controller.mainHandler.post(()->{
                if(!closing && source.batch==batch && order==listVersion){
                    Log.w("allplay","Load command failed");
                    onError.run();
                }
            });
            if(append && source.tag==lastLoad && !filling && source.batch==batch && order==listVersion)finishOrder();
        };
        if(append)COMMANDS.execute(()->{
            if(!closing && source.batch==batch && order==listVersion)ORDER.execute(submit);
        });
        else ORDER.execute(submit);
    }

    static final class External {
        final String url,pair,name;
        final SubtitleMatch match;
        final long attempt,tag;
        final ArrayList<String> ids=new ArrayList<>();
        final java.util.Map<String,String> languages=new java.util.HashMap<>();
        String selected;
        String replacement(External old,String id){
            if(!old.ids.contains(id))return id;
            String lang=old.languages.get(id);
            int ordinal=0;
            for(String other:old.ids){
                if(other.equals(id))break;
                if(java.util.Objects.equals(lang,old.languages.get(other)))ordinal++;
            }
            for(String other:ids)if(java.util.Objects.equals(lang,languages.get(other)) && ordinal--==0)return other;
            return null;
        }
        final ArrayList<java.util.function.IntConsumer> waiting=new ArrayList<>();
        External(String uri,String bin,String filename,SubtitleMatch m,long a,long t) {
            url=uri;pair=bin;name=filename;match=m;attempt=a;tag=t;
        }
        boolean owns(String path){
            return path!=null && (path.startsWith("allplay://sub/"+tag+"-")
                    || path.equals("allplay://"+tag) || path.endsWith("/track-"+tag+".idx"));
        }
    }
    final java.util.Map<String,External> external=new java.util.LinkedHashMap<>();

    boolean changingEncoding;
    // sub-add auto leaves the current roles intact. Resolve them at reply time
    // so a newer choice while decoding takes precedence.
    private boolean replaceTracks(External old,External file,long entry){
        String primary=getPropertyString("sid"), secondary=getPropertyString("secondary-sid");
        String a=file.replacement(old,primary), b=file.replacement(old,secondary);
        if(file.ids.isEmpty() || a==null || b==null)return false;
        boolean first=!a.equals(primary), second=!b.equals(secondary);
        if(first && !selectTrack(file.attempt,entry,false,a))return false;
        if(second && !selectTrack(file.attempt,entry,true,b)){
            if(first)selectTrack(file.attempt,entry,false,primary);
            return false;
        }
        file.selected=first?a:second?b:file.replacement(old,old.selected);
        if(file.selected==null)file.selected=file.ids.get(0);
        return true;
    }

    void subtitle(String url, String pairUrl, String name, SubtitleMatch match,
                  long attempt, long entry, String encoding, java.util.function.IntConsumer callback) {
        if (attempt != latestAttempt || cancelled(attempt) || closing) {
            callback.accept(SUB_CHANGED);
            return;
        }
        External previous=external.get(url);
        boolean reread=!encoding.isEmpty();
        if(reread && (changingEncoding || previous==null || previous.attempt!=attempt || !previous.waiting.isEmpty())){
            callback.accept(SUB_CHANGED);return;
        }
        if(previous!=null && previous.attempt==attempt){
            if(!previous.waiting.isEmpty()){previous.waiting.add(callback);return;}
            if(encoding.isEmpty() && previous.selected!=null){
                if(!selectTrack(attempt,entry,false,previous.selected)){callback.accept(SUB_CHANGED);return;}
                setPropertyBoolean("sub-visibility",true);
                setPropertyBoolean("secondary-sub-visibility",true);
                callback.accept(0);
                return;
            }
        }
        Source source = source(url, null);
        External file=new External(url,pairUrl,name,match,attempt,source.tag);
        file.waiting.add(callback);
        if(reread)changingEncoding=true;
        external.put(url,file);
        Source pair = pairUrl == null ? null : source(pairUrl, null);
        replies.put(source.tag, result -> {
            sources.remove(source.tag);
            if (pair != null) sources.remove(pair.tag);
            int rc=closing || attempt != latestAttempt || cancelled(attempt)
                    || source.batch != batch ? SUB_CHANGED : result;
            if(reread)changingEncoding=false;
            if(rc>=0 || (reread && rc!=SUB_CHANGED)) {
                Integer n=getPropertyInt("track-list/count");
                for(int i=0;n!=null && i<n;i++){
                    String path="track-list/"+i+"/";
                    if(file.owns(getPropertyString(path+"external-filename"))){
                        String id=getPropertyString(path+"id");
                        if(id!=null){
                            file.ids.add(id);
                            file.languages.put(id,getPropertyString(path+"lang"));
                        }
                    }
                }
                String sid=getPropertyString("sid");
                if(file.ids.contains(sid))file.selected=sid;
                else if(file.ids.size()==1)file.selected=file.ids.get(0);
                if(reread){
                    if(rc>=0 && !replaceTracks(previous,file,entry))rc=-1;
                    for(String id:(rc>=0?previous:file).ids){
                        if(attempt!=latestAttempt || source.batch!=batch)break;
                        command(new String[]{"sub-remove",id});
                    }
                }
            }
            if(rc<0 && external.remove(url,file) && previous!=null && rc!=SUB_CHANGED) {
                external.put(url,previous);
            }
            for(java.util.function.IntConsumer done:new ArrayList<>(file.waiting)) done.accept(rc);
            file.waiting.clear();
        });
        try {
            SUBTITLES.execute(() -> {
                int rc = SUB_CHANGED;
                try {
                    if (!closing && source.batch == batch && latestAttempt == attempt)
                        rc = submitSubtitle(source.tag, pair == null ? 0 : pair.tag, attempt, entry,
                                name, match == null ? "und" : match.lang,
                                match == null ? "" : match.title, context.getCacheDir().getPath(),
                                encoding.isEmpty()?context.getSharedPreferences(Prefs.FILE,0)
                                        .getString("subtitleEncoding",""):encoding);
                } catch (RuntimeException e) {
                    Log.w("allplay", (DIAGNOSTICS?"Subtitle preparation failed: ":"Subtitle: ")+e.getClass().getSimpleName());
                    rc = -1;
                }
                if (rc < 0) onReply(source.tag, rc);
            });
        } catch (RejectedExecutionException busy) {
            onReply(source.tag, -1);
        }
    }

    private void onReply(long id, int error) {
        controller.mainHandler.post(() -> {
            java.util.function.IntConsumer callback = replies.remove(id);
            if (callback != null) callback.accept(error);
        });
    }

    static boolean isLocal(Uri uri) {
        if (uri.getScheme() == null || "file".equals(uri.getScheme())) return true;
        if (!"content".equals(uri.getScheme())) return false;
        if ("com.android.externalstorage.documents".equals(uri.getAuthority())) return true;
        if (!"media".equals(uri.getAuthority())) return false;
        return LibraryRules.directMedia(uri.getAuthority(), uri.getPath());
    }

    private long openFd(long id, long epoch) {
        Source source = sources.get(id);
        if (source == null || closing || epoch < minEpoch) return -1;
        Uri uri = source.uri;
        long version = source.batch;
        Request request = new Request(epoch, context, uri);
        pending.add(request);
        try {
            if (closing || version != batch || sources.get(id) != source || epoch < minEpoch) return -1;
            (isLocal(uri) ? LOCAL_OPEN : REMOTE_OPEN).execute(request);
            if (request.ready.isDone()) LOCAL_OPEN.remove(request);
            try (ParcelFileDescriptor pfd = request.ready.get(10, TimeUnit.SECONDS)) {
                if (pfd == null || closing || batch != version || epoch < minEpoch) return -1;
                boolean local = isLocal(uri);
                return (local ? 0L : 1L << 32) | pfd.detachFd();
            }
        } catch (Exception e) {
            request.cancel();
            // A result may have won the race immediately after the timeout.
            ParcelFileDescriptor late = request.ready.getNow(null);
            if (late != null) try { late.close(); } catch (Exception ignored) {}
            Log.w("allplay", (DIAGNOSTICS?"Cannot open stream "+id+": ":"Stream: ")+e.getClass().getSimpleName());
            return -1;
        } finally {
            pending.remove(request);
        }
    }

    // mpv/client.h, enum mpv_error
    private static final int MPV_ERROR_LOADING_FAILED = -13;
    private static final int MPV_ERROR_AO_INIT_FAILED = -14;
    private static final int MPV_ERROR_VO_INIT_FAILED = -15;
    private static final int MPV_ERROR_NOTHING_TO_PLAY = -16;
    private static final int MPV_ERROR_UNKNOWN_FORMAT = -17;
    private static final int MPV_ERROR_UNSUPPORTED = -18;

    private static int playbackError(int error) {
        switch (error) {
            case MPV_ERROR_LOADING_FAILED:
                return R.string.err_file;
            case MPV_ERROR_AO_INIT_FAILED:
            case MPV_ERROR_VO_INIT_FAILED:
                return R.string.err_device;
            case MPV_ERROR_NOTHING_TO_PLAY:
                return R.string.err_empty;
            case MPV_ERROR_UNKNOWN_FORMAT:
            case MPV_ERROR_UNSUPPORTED:
                return R.string.err_format;
            default:
                return R.string.err_play;
        }
    }

    private void onSnapshot(double time, double duration, double speed, boolean pause,
            boolean buffering, boolean eof, String title, String hw, int pos, int count,
            boolean audio, boolean cover, String artist, String album,
            int event, int reason, int error, long tag, long attempt, long entry,
            boolean seekable, boolean readError, boolean loaded, boolean cancelled,
            int inserted, String childPath, String fingerprint) {
        if (closing) return;
        if (event == -3) {
            controller.mainHandler.post(controller::fatal);
            return;
        }
        Source source = sources.get(tag);
        boolean idle = event == 26;
        if (source == null || source.batch != batch || (cancelled && !idle && inserted == 0)) return;
        latestAttempt = attempt;
        PlayerState s = new PlayerState();
        s.attempt = attempt;
        s.batch = source.batch;
        s.entry = entry;
        s.sequence = ++sequence;
        s.engine = controller.generation;
        s.idle = idle;
        s.inserted = inserted;
        s.fingerprint = fingerprint;
        // null denotes a direct load, "" a child whose path was no longer available.
        if (childPath == null) {
            s.source = source;
            s.item = source.item;
            s.resumeKey = s.item == null ? source.key : s.item.legacy();
        } else if (!childPath.isEmpty()) {
            s.resumeKey = childPath.startsWith("/") ? Uri.fromFile(new java.io.File(childPath)).toString() : childPath;
        }
        s.seekable = seekable;
        s.readError = readError;
        s.event = event;
        s.timePos = time;
        s.duration = duration;
        s.speed = speed;
        s.paused = pause;
        s.pausedForCache = buffering;
        s.eofReached = eof;
        s.mediaTitle = title;
        s.hwdecCurrent = hw;
        s.hwdecActive = hw != null && !hw.isEmpty() && !"no".equals(hw);
        s.playlistPos = pos;
        s.playlistCount = count;
        s.audioOnly = audio;
        s.hasCover = cover;
        s.artist = artist;
        s.album = album;
        s.fileLoaded = event == 8;
        s.restoredLoad = event == 24 && loaded;
        s.reclassified = event == -1;
        if (event == -2) s.playbackError = readError ? R.string.err_read : R.string.err_engine;
        if (event == 7) {
            s.endReason = reason;
            if(DIAGNOSTICS)Log.i("allplay", "END_FILE reason=" + reason + " error=" + error);
            if (reason == 4 && !readError) s.playbackError = playbackError(error);
        } else if (DIAGNOSTICS && s.fileLoaded) {
            Log.i("allplay", "FILE_LOADED attempt=" + attempt + " entry=" + entry + " seekable=" + seekable + " audio=" + audio + " duration=" + duration);
        }
        controller.onSnapshot(s);
    }

    boolean cancelled(long attempt) {
        // The single waiter posts attempts in order. A later attempt retires old marks.
        if (!cancelledAttempts.isEmpty()) cancelledAttempts.removeIf(id -> id < attempt);
        return cancelledAttempts.contains(attempt);
    }
}
