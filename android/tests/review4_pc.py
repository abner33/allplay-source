"""Exercise the production scrub listener and repeated seeks with a deterministic UI queue."""
from pathlib import Path
import tempfile, subprocess
root=Path(__file__).resolve().parents[1]/"src/dev/abner/allplay"
def read(name):return (root/(name+".java")).read_text(encoding="utf8")
a,c,g,n,l,s=map(read,["MainActivity","MpvController","GestureController","NativeCore","LibraryActivity","SettingsActivity"])
def part(src,x,y):
    i=src.index(x)
    return src[i:src.index(y,i)]
def method(src,x):
    i=src.index(x)
    return src[i:src.index("\n    }",i)+6]
probe="""
class P {
 static boolean scrubCancelled;
 static class Motion{int getActionMasked(){return 0;}}
 static class SeekBar {
   interface Touch{boolean touch(Object v,Motion e);}
   void setOnTouchListener(Touch t){}
   interface OnSeekBarChangeListener {
     void onProgressChanged(SeekBar sb,int p,boolean user);
     void onStartTrackingTouch(SeekBar sb);
     void onStopTrackingTouch(SeekBar sb);
   }
   OnSeekBarChangeListener cb;
   int getProgress(){return 800;}
   void setOnSeekBarChangeListener(OnSeekBarChangeListener c){cb=c;}
 }
 static class PlayerState{
   double timePos=54,duration=61;
   long entry=1,attempt=1,engine=1,batch=1;
   boolean seekable=true,audioOnly;
 }
 P controller=this,mpv=this,mainHandler=this,timeText=this;
 PlayerState state=new PlayerState(),userTarget;
 double cachedDuration=61,last;
 boolean userSeeking;
 SeekBar seekBar=new SeekBar();
 long generation=1,latestAttempt=1,batch=1;
 int requests;
 boolean isReady(){return true;}
 boolean ownsPlayer(){return true;}
 PlayerState getState(){PlayerState copy=new PlayerState();copy.entry=state.entry;copy.attempt=state.attempt;
     copy.timePos=state.timePos;copy.duration=state.duration;return copy;}
 boolean stillPlaying(PlayerState t){return accepts(t);}
 void seekAccepted(double t){userTarget=getState();userTarget.timePos=t;}
 String command(String[] args){requests++;last=Double.parseDouble(args[1]);return null;}
 void setText(String s){} String formatTime(double t){return "";}
 void scheduleAutoHide(){}void cancelAutoHide(){}void resetScrub(){}
 static long now;
 static class Clock{static long uptimeMillis(){return now;}}
 long due;Runnable callback;
 void removeCallbacks(Runnable r){if(callback==r)callback=null;}
 void postDelayed(Runnable r,long ms){due=now+ms;callback=r;}
 void tick(long ms){now+=ms;if(callback!=null&&now>=due){Runnable r=callback;callback=null;r.run();}}
""" + method(a,"private void wireSeekBar()").replace("MpvController","P").replace("android.view.MotionEvent.ACTION_CANCEL","3") + part(c,"    boolean accepts(","    boolean subtitleAction(")+part(c,"    private PlayerState pendingSeek;","    public void setSpeed(").replace("android.os.SystemClock","Clock")+method(c,"public void seekAbsolute(")+"""
 static class PlaybackService{
     static void start(P p){active=true;} static void releaseService(P p){active=false;}
     static boolean active;static boolean ready(P p){return active;}
 }
 static class MainActivity{}
 P context=this;
 Object visibleOwner;
 long minEpoch,prepareEpoch;
 Object preparingSource=this;
 boolean preparingAudio;
"""+method(c,"    void prepareAudio(")+method(c,"    private void finishPreparation(")+"""
 int queued=2;
 void afterEvent(boolean idle,boolean error,boolean loaded){
    class Snapshot{
      boolean idle,fileLoaded,audioOnly=true,reclassified,restoredLoad;
      Object playbackError;
    }
    Snapshot s=new Snapshot();
    s.idle=idle;s.playbackError=error?new Object():null;s.fileLoaded=loaded;
"""+part(c[c.index("            if (s.event == 7) loadedAttempt = -1;"):],"            if(s.idle || s.playbackError","            for (StateListener listener : listeners)")+"""
 }
 void late(){
    visibleOwner=new MainActivity();loadedAttempt=-1;
    prepareAudio();assert PlaybackService.active;
    finishPreparation(false);prepareAudio();
    assert !PlaybackService.active && !preparingAudio : "late metadata restarted service";
    preparingSource=this;minEpoch++;prepareAudio();assert !PlaybackService.active;
    prepareEpoch=minEpoch;prepareAudio();assert PlaybackService.active;
    visibleOwner=null;loadedAttempt=-1;
    afterEvent(false,true,false);
    assert PlaybackService.active && preparingAudio : "first error killed preparation";
    loadedAttempt=2;state.audioOnly=true;afterEvent(false,false,true);
    assert PlaybackService.active && !paused && !preparingAudio;
    preparingAudio=true;afterEvent(true,false,false);
    assert !PlaybackService.active;
    System.out.println("late preparation ignored, failed A -> B stays active until idle");
 }

 boolean playIntent=true,resumeOnReturn,paused;
 long loadedAttempt=1;
 void setPaused(boolean value){paused=value;playIntent=false;}
 void pauseTemporarily(){paused=true;}
 void resumeInternal(){paused=false;}
 int subFloor,limit;
 void subtitleLimit(int n){limit=n;}
 java.util.Map<String,String> props=new java.util.HashMap<>();
 void setPropertyString(String key,String value){props.put(key,value);}
"""+method(c,"private void hiddenPlayback(")+method(c,"void resumePrepared(")+method(c,"void safeSubtitles(")+"""
 void policies(){
    state.audioOnly=true;
    hiddenPlayback();assert paused && resumeOnReturn;
    visibleOwner=this;resumePrepared();assert !paused;
    visibleOwner=null;PlaybackService.active=true;hiddenPlayback();assert !paused;
    state.audioOnly=false;hiddenPlayback();assert paused;
    safeSubtitles(120,120,1080,88);
    assert props.get("file-local-options/secondary-sub-pos").equals("11");
    assert props.get("file-local-options/sub-margin-x").equals("80");
    assert limit==88;
 }
 void test(){
    wireSeekBar();seekBar.cb.onStartTrackingTouch(seekBar);
    state.attempt=state.entry=latestAttempt=2;cachedDuration=state.duration=120;
    seekRelative(-10);
    seekBar.cb.onStopTrackingTouch(seekBar);
    System.out.println("scrub requests="+requests+" last="+last);
    assert requests==0 && pendingSeek!=null;
    tick(80);assert requests==1 && last==44;
    seekBar.cb.onStartTrackingTouch(seekBar);seekBar.cb.onStopTrackingTouch(seekBar);
    assert requests==2 && last==96;
 }
 void repeat(){
    for(int i=0;i<20;i++){seekRelative(-1);tick(64);}
    System.out.println("continuous requests="+requests);
    assert requests>=4;
    tick(100);assert last==34;
 }
 public static void main(String[] args){new P().late();new P().policies();if(args.length==0)new P().test();else new P().repeat();}
}
"""
checks={
 "TalkBack lock recovery":all(t in a for t in ("addTouchExplorationStateChangeListener","removeTouchExplorationStateChangeListener","!touchExploring()) Anim.hide(btnUnlock)","ACTION_ACCESSIBILITY_FOCUS","if (!touchExploring()) handler.postDelayed(unlockFlashHide")),
 "lock overflow menu":"lockInMenu=room<margin+topBar.getHeight()" in a and "options.add(R.string.cd_lock)" in a,
 "service before load and hidden fallback":"preparingAudio" in c and "resumeOnReturn" in c and "preparingAudio" in read("PlaybackService"),
 "secondary and lateral safety":"secondary-sub-pos" in c and "sub-margin-x" in c and "sub-margin-y" in c,
 "exit seek and first tap identity":"flushSeek();" in method(c,"public void destroy()") and "accepts(tapTarget)" in g,
 "bounded reattach and vid restore":"surfaceRetries" in a and "disabledVideo" in n,
 "dialogs and density":"closeDialogs()" in l and "closeDialogs()" in s and "density" in a,
}
with tempfile.TemporaryDirectory() as d:
    f=Path(d)/"P.java";f.write_text(probe,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8",f],check=True)
    for name,flags in [("scrub owner",[]),("bounded seek burst",["repeat"])]:
        checks[name]=subprocess.run(["java","-ea","-cp",d,"P",*flags]).returncode==0
for k,v in checks.items():print(("PASS" if k in ("scrub owner","bounded seek burst") else "STATIC") if v else "FAIL",k)
assert all(checks.values())
