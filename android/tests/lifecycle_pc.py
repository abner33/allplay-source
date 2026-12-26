"""Exercise the production Java method bodies with deterministic JVM stand-ins.
Optional argument is a Git tree, e.g. 5b68a9af, to run the identical failure sequences.
"""
import subprocess
import sys
import tempfile
from pathlib import Path

root = Path(__file__).resolve().parents[2]
src = Path("android/src/dev/abner/allplay")

def java(name):
    file = src / (name + ".java")
    if len(sys.argv) == 1:
        return (root/file).read_text(encoding="utf8")
    return subprocess.check_output(["git","show",sys.argv[1]+":"+file.as_posix()],cwd=root).decode("utf8")

def method(source, prefix):
    start = source.index(prefix)
    depth = 0
    for pos in range(source.index("{",start), len(source)):
        if source[pos] == "{":
            depth += 1
        if source[pos] == "}":
            depth -= 1
            if depth == 0:
                return source[start:pos+1]
    raise ValueError(prefix)

def optional(source, *names):
    return "\n".join(method(source,n) for n in names if n in source)

controller, core, activity, store, maintenance = map(java, [
    "MpvController","NativeCore","MainActivity","ResumeStore","AppMaintenance"])
cleanup = maintenance.split("if (e.errno!=OsConstants.ESRCH) continue;")[1].split("} catch (NumberFormatException")[0]
code = """
package dev.abner.allplay;
import java.util.*;
import java.util.function.*;
import java.util.concurrent.*;
import java.io.*;
import java.nio.file.*;
class Parent {protected void onStop(){}}
class Probe extends Parent {
    boolean activityStarted=true,subscribed=true;
    Probe controller=this,sheet=null,handler=this,mainHandler=this;
    Object uiStateListener,retrySurface;
    boolean scrubCancelled,userSeeking;
    Context context=new Context();
    long surfaceId=1;
    void removeStateListener(Object l){subscribed=false;}
    void stopExploration(){}
    void finishPreparation(boolean keep){}
    Probe folds=this,pip=null; void stop(){} void update(Object o,boolean b){} void smallVideo(boolean b){}
    void closeSheets(){} boolean ownsPlayer(){return subscribed;} void flushSeek(){}
    boolean loadedVideo(){return !state.audioOnly;}
    static class PlaybackService{static boolean isRunning(){return false;} static void releaseService(Object a){}}
    void dismiss(){} void visibility(Object o,boolean v){}
    void detachSurface(long id){} void removeCallbacks(Object o){} void postDelayed(Object o,long ms){}
    void post(Runnable r){r.run();}
    boolean isReady(){return true;}
    static final int MODE_NONE=0,MODE_REPEAT_ONE=1,MODE_SEQUENTIAL=2,MODE_SHUFFLE=3;
    int queued=5,targetIndex=-1;
    long manualSeek,seekAtLoad,lookingUp=1,loadedAttempt=1,restored,completed;
    double lastSaved;
    PlayerState state=new PlayerState(),userTarget,pendingSeek;
    PlayerState getState(){return new PlayerState();}
    static class PlayerState {
        boolean seekable=true,readError,eofReached,audioOnly;
        double timePos=0,duration=240;String resumeKey="clip",fingerprint;
        long engine=1,batch,entry=1,attempt=1; MediaItem item; boolean idle; int playlistPos; NativeCore.Source source;
    }
    static class SubtitleMatch {String lang,title;long id,pair=-1;}
    static class Source {long tag,batch; MediaItem item;String uri;}
    static class Log {static void w(Object... a){}static void e(Object... a){}}
    NativeCore mpv=new NativeCore(this);
    static class NativeCore {
        static final boolean DIAGNOSTICS=false;
        static class Source extends Probe.Source {}
        static class Row {long entry;Row(long id){entry=id;}}
        static void cancel(Object o){}
        void clearQueue(){throw new AssertionError("stale clear");}
        boolean sameRows(List<Row> list){return true;}
        long realEntry=1;
        boolean swap;
        int positionFor(long attempt,long entry){
            int result=isCurrent(attempt,entry)?position:-1;
            if(swap){position=1;realEntry=2;}
            return result;
        }
        boolean isCurrent(long attempt,long entry){return attempt==latestAttempt && realEntry==entry;}
        NativeCore(Probe owner){controller=owner;}
        static final int SUB_CHANGED=-1000;
        long latestAttempt=1;
        boolean cancelled(long attempt){return false;}
        Map<String,External> external=new HashMap<>();
        Map<Long,IntConsumer> replies=new HashMap<>();
        String sid="2";
        boolean changingEncoding;
        String secondary="no";
        boolean selectTrack(long attempt,long entry,boolean second,String id){
            if(second)secondary=id;else sid=id;
            return true;
        }
        int submitted;
        Executor SUBTITLES=Runnable::run;
        Context context=new Context();
        boolean primaryVisible,secondaryVisible;
        void setPropertyBoolean(String key,boolean val){
            if(key.equals("sub-visibility"))primaryVisible=val;
            if(key.equals("secondary-sub-visibility"))secondaryVisible=val;
        }
        boolean getPropertyBoolean(String key){return key.equals("sub-visibility")?primaryVisible:secondaryVisible;}
        void onReply(long tag,int rc){replies.remove(tag).accept(rc);}
        int submitSubtitle(long tag,long pair,long attempt,long entry,String... ignored){submitted++;return 0;}
        int position=0,next=-1,shuffles,adds,navigation;
        boolean closing,shuffle,filling;
        long listVersion,batch;
        Probe controller;
        Map<Long,Source> sources=new HashMap<>();
        Object sourceLock=new Object();
        Deque<Runnable> tasks=new ArrayDeque<>();
        Executor COMMANDS=tasks::add,ORDER=tasks::add;
        void drain(){while(!tasks.isEmpty())tasks.remove().run();}
        void interrupt(){} void setPropertyString(String k,String v){if(k.equals("sid"))sid=v;}
        Integer getPropertyInt(String k){return k.equals("track-list/count")?2:k.equals("playlist-count")?5:position;}
        String getPropertyString(String k){
            if(k.equals("loop-playlist"))return "inf";
            if(k.equals("sid"))return sid;
            if(k.equals("secondary-sid"))return secondary;
            if(k.endsWith("external-filename"))return "allplay://sub/0-"+k.charAt(11)+".smi";
            if(k.endsWith("/id"))return k.contains("/0/")?"1":"2";
            return "no";
        }
        Source source(String a,String b){return new Source();}
        String[] arguments(Source s,String action){return new String[]{action};}
        String runCommand(long tag,String[] args){adds++;return null;}
        String command(String[] args){
            if(args[0].equals("playlist-play-index"))next=Integer.parseInt(args[1]);
            if(args[0].equals("playlist-shuffle") && adds==4)shuffles++;
            return null;
        }
""" + optional(core,"static final class External","private boolean replaceTracks(","void subtitle(String url","void ordered(","void move(int direction)","private void finishOrder(","void fill(") + """
    }
""" + optional(activity,"protected void onStop(") + optional(controller,
    "void pipMove(","private void move(int direction)","void moveNow(","void prepended(","void clearTarget(",
    "public void applyPlaybackMode(","void savePosition(","private void checkpoint(","private void seekAccepted(","public void seekAbsolute(") + """
    static class Uri {static String parse(String uri){return uri;}}
    static class UriPermission {String getUri(){return "legacy";}
        boolean isReadPermission(){return true;}boolean isWritePermission(){return false;}
        long getPersistedTime(){return 0;}}
    static class Intent {static final int FLAG_GRANT_READ_URI_PERMISSION=1;}
    static class ContentResolver {
        List<UriPermission> getPersistedUriPermissions(){return Arrays.asList(new UriPermission());}
        void releasePersistableUriPermission(String addr,int mode){releases++;}
    }
    static class Prefs {static final String FILE="settings";}
    static class Context {
        File getCacheDir(){return new File(".");}
        Context getApplicationContext(){return this;}
        ContentResolver getContentResolver(){return new ContentResolver();}
        SharedPreferences getSharedPreferences(String name,int flags){return new SharedPreferences();}
    }
    static class CatalogBase {static Set<String> roots(Context c){return new HashSet<>();}
        static String grant(String s){return s;}}
    static class MpvController {static MpvController peek(){return null;} boolean usesGrant(String u){return false;}}
    static class SharedPreferences{
        String getString(String key,String fallback){return fallback;}
        static Map<String,Float> old=new HashMap<>();
        boolean contains(String s){return old.containsKey(s);}
        float getFloat(String s,int v){return old.get(s);}
        Editor edit(){return new Editor();}
        static class Editor {
            Editor remove(String s){old.remove(s);return this;}
            boolean commit(){return true;}
        }
    }
    static class SQLiteDatabase {
        Cursor rawQuery(String sql,String[] args){return new Cursor();}
        void execSQL(String sql,Object[] args){pendingState=0;}
        void delete(String a,String b,String[] c){if(a.equals("restarts"))restartMarker=false;}
    }
    static class Cursor implements AutoCloseable {
        boolean moveToFirst(){return true;}String getString(int n){return "ok";}
        int getInt(int n){return pendingState;}boolean moveToNext(){return false;}double getDouble(int n){return position;}
        public void close(){}
    }
    static int releases,failures;
    static double position=66,checkpoint;
    static boolean rejectWrite,restartMarker;
    static int pendingState=1;
    static class ResumeStore {
        static Executor DB=Runnable::run;
        static Map<String,Integer> registering=new HashMap<>();
        static SQLiteDatabase db(Context c){return new SQLiteDatabase();}
""" + method(store,"private static String key(") + method(store,"private static String address(") + """
        static String resolve(SQLiteDatabase db,String uri,String id){return id;}
        static boolean direct(String uri){return uri!=null && uri.startsWith("file:");}
        static void adopt(SQLiteDatabase db,PlayerState s,String id){}

        static void erase(SQLiteDatabase db,String id){position=0;}
        static boolean restarting(SQLiteDatabase db,String id,boolean restart){if(restart)position=0;return restartMarker|=restart;}
        static long mergedEngine,mergedAttempt;
        static double mergedFloor;
        static void put(Context c,PlayerState s,double p){position=p;}
        static void put(Context c,PlayerState s,double p,int next){if(p<=0)throw new AssertionError("zero-position history insert");if(!rejectWrite){checkpoint=position=p;if(next>=0)pendingState=next;}}
        static void save(Object c,PlayerState s){checkpoint=s.timePos;}
""" + optional(store,"private static int pending(","static void save(Context c,PlayerState s,boolean manual") + method(store,"static void lookup(") + method(store,"static void prune(") + """
    }
    static void test(String name,boolean ok){
        System.out.println((ok?"PASS ":"FAIL ")+name);if(!ok)failures++;
    }
""" + ("""
    long generation=1,manualSub;
    static class MediaCatalog extends CatalogBase {
        static final String STORAGE="com.android.externalstorage.documents";
        static class Uri {
            java.net.URI uri;
            static Uri parse(String url){Uri u=new Uri();u.uri=java.net.URI.create(url);return u;}
            String getAuthority(){return uri.getAuthority();}
            List<String> getPathSegments(){return Arrays.asList(uri.getRawPath().substring(1).split("/"));}
        }
        static class DocumentsContract{
            static String getDocumentId(Uri u){return u.uri.getPath().split("/document/")[1];}
        }
        static class Folder{List<MediaItem> subs=new ArrayList<>();}
""" + method(java("MediaCatalog"),"static String subtitleKey(").replace("directoryId(","LibraryRules.directoryId(") + """
    }
    Map<String,String> candidateUrls=new HashMap<>();
    MediaCatalog.Folder folder=new MediaCatalog.Folder();
""" + optional(controller,"void addSubtitle(String url,String pair","void addSubtitle(String url, String pair","void attachCandidate(").replace("NativeCore.SubtitleMatch","SubtitleMatch") + """
    void aliasTest(boolean directFirst,boolean different){
        String direct="content://com.android.externalstorage.documents/document/primary%3A"+
            (different?"Other":"Movies")+"%2Ffilm.srt";
        folder.subs.add(new MediaItem("content://media/external_primary/file/15","film.srt","","Movies/",4,10,0,0));
        for(boolean directNow:new boolean[]{directFirst,!directFirst}){
            if(directNow)addSubtitle(direct,null,"film.srt",null,rc->{});
            else attachCandidate(new SubtitleMatch(),rc->{});
            if(!mpv.replies.isEmpty())mpv.onReply(0,0);
        }
        test("subtitle directFirst="+directFirst+" otherParent="+different,mpv.submitted==(different?2:1));
    }
    int warnings;
    boolean singleFailure,stoppedFailures,reportingPlayback,playIntent,focusBlocked;
    String failureHint;
    int failureHintRes;
    Object neighbors;
    PlayerState failure;
    Runnable reportFailures=this::reportFailures;
    Probe focus=this;
    Set<Long> failedEntries=new HashSet<>(),badges=new HashSet<>(),inaccessible=new HashSet<>();
    void showMessage(String text){warnings++;}
    void open(String a,String b,boolean c,boolean d){throw new AssertionError("lost queue");}
    void play(String a){throw new AssertionError("lost queue");}
    void rows(Consumer<ArrayList<NativeCore.Row>> done){
        done.accept(new ArrayList<>(Arrays.asList(new NativeCore.Row(1),new NativeCore.Row(2))));
    }
    static class R {static class string {static int pl_all_failed,pl_summary,reopen_file;}}
    String getString(Object... args){return "";}
    int requests;
    void abandonFocus(){} boolean requestFocus(){requests++;return true;}
    void resumeByUser(){throw new AssertionError("stale resume");}
    void resumeInternal(){}void pauseTemporarily(){}
""" + optional(controller,"boolean accepts(","private boolean requestPlayback(","private void playIdle(","boolean subtitleAction(","boolean stillPlaying(","boolean selectSub(","public boolean getSubVisible(","public void setSubVisible(",
        "boolean clearQueue(","void changeRow(","boolean canRetry(","void retryFailed(","private void clearFailure(",
        "private void reportFailures(").replace("context.getString","getString").replace("failures","notices") + """
    int notices;
    void staleActions(){
        PlayerState old=state;
        failure=old;badges.add(1L);notices=1;
        state=new PlayerState();queued=1;
        mpv.batch=state.batch=2;
        mpv.next=-1;
        changeRow(old,0,1,false,ok->test("stale move",!ok));
        changeRow(old,0,1,true,ok->test("stale delete last row",!ok));
        test("stale clear dialog",!clearQueue(old,Arrays.asList(new NativeCore.Row(1))));
        reportFailures();
        test("late banner suppressed",warnings==0);
        retryFailed(old);
        mpv.drain();
        test("stale retry",mpv.next==-1);
        for(String action:Arrays.asList("sid","encoding","delay")){
            test("stale "+action,!subtitleAction(old,()->{throw new AssertionError(action);}));
        }
        old.batch=state.batch;
        state.entry=2;
        test("different entry in same list",!accepts(old));
        state.idle=true;
        queued=2;
        failure=state;
        badges.add(2L);
        retryFailed(state);mpv.drain();
        test("retry keeps queue and plays failed row",queued==2 && mpv.next==1);
        test("accepted subtitle command",subtitleAction(state,()->warnings++) && warnings==1);
        for(int d:new int[]{1,-1,0}){
            int before=requests;
            failedEntries.add(1L);playIntent=false;
            playIdle(d);mpv.drain();
            test("idle from entry 2 direction "+d,mpv.next==(d==0?1:0) && playIntent && requests==before+1 && failedEntries.isEmpty());
        }
        state.idle=false;
        for(String key:Arrays.asList("sid","secondary-sid")){
            setSubVisible(false);
            test("hide both before "+key,!mpv.primaryVisible && !mpv.secondaryVisible);
            selectSub(state,key,key.equals("sid")?"1":"2");
            test("show both after "+key,getSubVisible() && mpv.primaryVisible && mpv.secondaryVisible);
        }
        NativeCore.External prev=new NativeCore.External("url",null,"sample",null,1,1);
        NativeCore.External now=new NativeCore.External("url",null,"sample",null,1,2);
        prev.ids.add("2");prev.languages.put("2","ko");
        now.ids.addAll(Arrays.asList("3","4"));now.languages.put("3","en");now.languages.put("4","ko");
        test("secondary keeps language",mpv.replaceTracks(prev,now,1) && mpv.sid.equals("1") && mpv.secondary.equals("4"));
        test("inactive file leaves both roles",mpv.replaceTracks(prev,now,1) && mpv.sid.equals("1") && mpv.secondary.equals("4"));
        mpv.sid="2";mpv.secondary="1";
        now.ids.remove("4");
        test("missing language retains roles",!mpv.replaceTracks(prev,now,1) && mpv.sid.equals("2") && mpv.secondary.equals("1"));
    }
""" if "boolean accepts(" in controller else "void staleActions(){}") + """
    void run()throws Exception{
        ResumeStore.prune(new Context());
        test("P0-1 unowned grant retained",releases==0);
        onStop();
        test("P1-1 inactive screen unsubscribed",!subscribed);
        pipMove(getState(),1);mpv.realEntry=2;mpv.drain();
        test("PiP ORDER rejects automatic progression",mpv.next!=1);
        mpv.realEntry=1;mpv.swap=true;mpv.next=-1;
        pipMove(getState(),1);mpv.drain();
        test("PiP current position race",mpv.next==-1);
        mpv.swap=false;mpv.realEntry=1;mpv.position=0;
        pipMove(getState(),1);mpv.drain();
        test("PiP current position accepted",mpv.next==1);
        // Insertions have been submitted, but their worker has not run yet.
        mpv.tasks.add(()->mpv.position=2);
        move(1);
        mpv.drain();
        test("P1-2 NEXT reaches 4 after two prepends",mpv.next==3);
        applyPlaybackMode(3);
        MediaItem m=new MediaItem("x","x","","",1,1,1,1);
        mpv.fill(Collections.nCopies(5,m),2,()->{throw new AssertionError();});
        mpv.drain();
        test("P1-3 saved shuffle once after last insert",mpv.shuffles==1);
        seekAbsolute(37);
        savePosition();
        test("P1-4 close before lookup and first tick saves target",checkpoint==37);
        position=66;pendingState=1;
        state.audioOnly=true;state.duration=0;
        ResumeStore.lookup(new Context(),state,false,v->{});
        state.duration=3600;
        ResumeStore.lookup(new Context(),state,false,v->test("P1-5 unknown duration retains 66s",v==66));
        state.audioOnly=false;state.resumeKey="content://clip";
        m=new MediaItem(state.resumeKey,"old.mp4","","",1,12,1,1);
        position=0;
        SharedPreferences.old.put(m.legacy(),66f);
        ResumeStore.lookup(new Context(),state,false,v->test("timeout before legacy lookup",v==0));
        position=5;
        state.item=m;
        rejectWrite=true;
        ResumeStore.lookup(new Context(),state,false,v->{});
        test("failed migration keeps old key",SharedPreferences.old.containsKey(m.legacy()));
        rejectWrite=false;
        SharedPreferences.old.put(m.legacy(),66f);
        ResumeStore.lookup(new Context(),state,false,v->test("late migration keeps 66 over 5",v==66));
        test("DB confirmed before removal",position==66 && !SharedPreferences.old.containsKey(m.legacy()));
        SharedPreferences.old.put(m.legacy(),22f);
        ResumeStore.lookup(new Context(),state,false,v->test("keep newer DB progress",v==66));
        state.timePos=37;
        lastSaved=66;
        seekAtLoad=manualSeek;
        userTarget=null;
        savePosition();
        test("skipped automatic checkpoint",position==66 && lastSaved==66);
        manualSeek++;
        savePosition();
        test("manual seek after merge",position==37 && lastSaved==37);
        pendingState=1;
        state.item=null;
        state.timePos=38;
        savePosition();
        state.item=m;
        SharedPreferences.old.put(m.legacy(),66f);
        ResumeStore.lookup(context,state,false,v->test("manual seek before late metadata",v==38));
        for(String fp:new String[]{null,"fingerprint"}){
            state.fingerprint=fp;
            state.item=null;
            state.resumeKey=m.url;
            String early=ResumeStore.key(state);
            state.item=m;
            state.resumeKey=m.legacy();
            test("E1 stable checkpoint and restart key "+fp,early.equals(ResumeStore.key(state)));
        }
        state.fingerprint=null;
        state.resumeKey=m.url;
        state.item=null;
        SharedPreferences.old.put(m.legacy(),66f);
        ResumeStore.lookup(new Context(),state,true,v->test("explicit restart",v==0));
        state.item=m;
        ResumeStore.lookup(new Context(),state,false,v->test("late metadata respects restart",v==0));
        state.audioOnly=true;
        for(int i=0;i<50;i++){
            state.item=null;
            state.resumeKey="content://short/"+i;
            state.duration=0;
            ResumeStore.lookup(new Context(),state,false,v->{});
            state.duration=180;
            SharedPreferences.old.put(state.resumeKey,66f);
            ResumeStore.lookup(new Context(),state,false,v->{});
            ResumeStore.lookup(new Context(),state,true,v->{});
        }
        test("50 short, delayed duration, restart without history inserts",position==0);
        mpv.subtitle("sample",null,"clip.smi",null,1,1,"",rc->{});
        mpv.onReply(0,0);
        mpv.sid="no";
        mpv.subtitle("sample",null,"clip.smi",null,1,1,"",rc->{});
        test("P1-6 Korean sid retained when English arrives first",mpv.submitted==1 && mpv.sid.equals("2"));
        File dir=Files.createTempDirectory("dead-pid-test").toFile();
        Files.createFile(dir.toPath().resolve("track-3.idx"));
        Files.createFile(dir.toPath().resolve("track-3.sub"));
""" + cleanup.replace("android.util.Log","Log") + """
        test("P1-7 dead PID cache removed",!dir.exists());
        for(String ext:new String[]{"idx","sub"})Files.deleteIfExists(dir.toPath().resolve("track-3."+ext));
        Files.deleteIfExists(dir.toPath());
        for(boolean direct:new boolean[]{true,false})for(boolean other:new boolean[]{true,false})new Probe().aliasTest(direct,other);
        staleActions();
        if(failures!=0)throw new AssertionError(failures+" failures");
    }
    public static void main(String[] args)throws Exception{new Probe().run();}
}
"""
with tempfile.TemporaryDirectory() as tmp:
    probe=Path(tmp)/"Probe.java"
    probe.write_text(code,encoding="utf8")
    inputs=[root/src/(name+".java") for name in ("MediaItem","LibraryRules","GrantPolicy","CacheFiles","WindowLayout")]
    subprocess.run(["javac","--release","8","-encoding","utf-8","-d",tmp,probe,*inputs],check=True)
    sys.exit(subprocess.run(["java","-cp",tmp,"dev.abner.allplay.Probe"]).returncode)
