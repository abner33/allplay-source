"""Run the production service start and rejection paths with a host JVM."""
from pathlib import Path
import sys
import subprocess, tempfile
src=(Path(__file__).resolve().parents[1]/"src/dev/abner/allplay/PlaybackService.java").read_text(encoding="utf8")
def method(name):
    i=src.index(name)
    return src[i:src.index("\n    }",i)+6]
base=Path(sys.argv[1]) if len(sys.argv)>1 else Path(__file__).resolve().parents[1]/"src/dev/abner/allplay"
src=(base/"PlaybackService.java").read_text(encoding="utf8")
ctl=(base/"MpvController.java").read_text(encoding="utf8")
def block(s,a,b):
    i=s.index(a)
    return s[i:s.index(b,i)]
preparation=block(ctl,"    boolean preparingAudio;","    long serviceId").replace("NativeCore.Source","MpvController")
resume=block(ctl,"    public void resumeInternal()", "\n    }")+"\n    }"
late=next(line for line in ctl.splitlines() if "metadata==signal" in line and "prepareAudio()" in line)
after=block(ctl[ctl.index("if (s.event == 7) loadedAttempt = -1;"):],"            if(s.idle || s.playbackError","            for (StateListener listener")
notify=block(src,"    private void onPlayerState(","        boolean playing =").replace("PlayerState s","MpvController s")+"    }"
assert "startForeground" not in method("public void onCreate(")
code="""
class PlaybackService {
    static final String TAG="svc";
    static class Build {static class VERSION{static int SDK_INT=33;} static class VERSION_CODES{static int Q=29;}}
    static class ServiceInfo{static int FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK=2;}
    static class Notification{}
    static class Log{static void w(Object... args){}}
    static class Intent{
        long id;String action;Intent(long id,String a){this.id=id;action=a;}
        long getLongExtra(String k,int d){return id;}String getAction(){return action;}
    }
    static class MpvController {
        static MpvController owner;
        static MpvController peek(){return owner;}
        long serviceId=2,loadedAttempt=-1,minEpoch;
        boolean dead,audioOnly=true,idle,fileLoaded,restoredLoad,reclassified,paused,playIntent=true,focusBlocked;
        Object playbackError,visibleOwner=new MainActivity();
        static class MainActivity{}
        MpvController context=this,mpv=this,source=this,metadata=this,signal=this,state=this;
        int queued=2,batch=1;
        boolean isCanceled(){return false;} boolean isReady(){return !dead;}
        void pauseTemporarily(){paused=true;}
        void setPaused(boolean p){paused=p;playIntent=false;}
        void setPropertyBoolean(String k,boolean v){paused=v;}
"""+preparation+resume+"""
        void open(){
            audioOnly=false;
"""+("preparingSource=this;prepareEpoch=minEpoch;" if "preparingSource" in preparation else "")+"""
            prepareAudio();
        }
        void late(){"""+late+"""}
        void snapshot(boolean end,boolean loaded,boolean error){
            MpvController s=this;
            idle=end;fileLoaded=loaded;audioOnly=loaded;playbackError=error?new Object():null;
            loadedAttempt=loaded?2:-1;
            if(end)playIntent=false;
"""+after+"""
            if(active!=null)active.onPlayerState(this);
        }
        void destroy(){dead=true;}
        MpvController getState(){return this;}
        int playlistCount(){return 1;}
        void playlistPrev(){} void playlistNext(){} void seekRelative(int n){} void togglePause(){}
    }
    int NOTIF_ID=1,STOP_FOREGROUND_REMOVE=1,START_NOT_STICKY=2,lastStartId,attempts,cancels,cleanups,stops;
    static final String ACTION_ALLPLAY_NEXT="NEXT",ACTION_ALLPLAY_PREV="PREV",ACTION_ALLPLAY_STOP="STOP",
        ACTION_ALLPLAY_RELEASE="RELEASE",ACTION_ALLPLAY_PLAYPAUSE="PLAYPAUSE";
    static long starting,clock=42;static Intent pending;boolean foreground,denied,cleanedUp;long target;String lastNotifSig;Object session;
    static PlaybackService active;
    PlaybackService notificationManager=this;
    MpvController controller;
    void cancel(int id){cancels++;}
    void stopSelfResult(int id){assert id==lastStartId;stops++;}
    void cleanup(boolean destroy){cleanups++;active=null;session=null;cleanedUp=true;}
    void stopForeground(int flag){foreground=false;}
    void startForeground(Object... args){attempts++;foreground=true;if(denied)throw new IllegalStateException();}
    Notification buildMinimalNotification(){return new Notification();}
    void initSession(MpvController c){
        controller=c;target=c.serviceId;active=this;session=this;cleanedUp=false;
        c.resumePrepared();onPlayerState(c);
    }
    static void start(MpvController c){
        c.serviceId=++clock;starting=c.serviceId;pending=new Intent(starting,null);
    }
    void doStop(){}
"""+notify+method("private boolean current(")+method("static boolean ready(")+method("public static void releaseService(").replace("Context ctx","MpvController ctx")+method("private void doRelease(").replace("android.os.SystemClock.elapsedRealtimeNanos()","++clock")+"""
    void deliver(){Intent i=pending;pending=null;onStartCommand(i,0,lastStartId+1);}
    boolean scenario(int n){
        active=null;pending=null;starting=0;
        MpvController c=MpvController.owner=new MpvController();
        c.open();deliver();
        assert ready(c) && foreground;
        if(n==0){
            c.snapshot(true,false,false);
            c.late();
            if(pending!=null)deliver();
            c.visibleOwner=null;c.hiddenPlayback();
            return !foreground && !ready(c) && !c.preparingAudio;
        }
        c.visibleOwner=null;c.hiddenPlayback();
        if(n==1)c.snapshot(false,false,true);
        c.snapshot(false,true,false);
        return !c.paused && foreground && ready(c) && !c.preparingAudio;
    }
    String getPackageName(){return "test";}
""" +method("public int onStartCommand(")+method("private boolean promote(")+"""
    void run(){
        int start=0;
        for(String action:new String[]{"NEXT","PREV","PLAYPAUSE","STOP","RELEASE"})
            onStartCommand(new Intent(1,"test."+action),0,++start);
        assert attempts==0 && cancels==5 && stops==5;
        MpvController owner=MpvController.owner=new MpvController();
        starting=2;denied=true;
        onStartCommand(new Intent(1,null),0,++start);
        assert attempts==1 && !owner.dead && starting==2 && cleanups==0;
        denied=false;
        onStartCommand(new Intent(2,null),0,++start);
        assert attempts==2 && current(2) && starting==0;
        denied=true;
        onStartCommand(new Intent(1,null),0,++start);
        assert current(2) && !owner.dead && cancels==5 && stops==5 && cleanups==0;
        onStartCommand(new Intent(2,null),0,++start);
        assert owner.dead && stops==6 && cleanups==1;
        System.out.println("PASS cold actions x5, denied stale -> valid start, denied stale while active, denied current");
    }
    public static void main(String[] args){
        new PlaybackService().run();
        int fails=0;
        for(int n=0;n<3;n++){
            boolean ok=new PlaybackService().scenario(n);
            System.out.println((ok?"PASS ":"FAIL ")+new String[]{"late after idle","A error first","B START first"}[n]);
            if(!ok)fails++;
        }
        assert fails==0;
    }
}
"""
with tempfile.TemporaryDirectory() as folder:
    f=Path(folder)/"ServiceProbe.java"
    f.write_text(code,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8",f],check=True)
    subprocess.run(["java","-ea","-cp",folder,"PlaybackService"],check=True)
