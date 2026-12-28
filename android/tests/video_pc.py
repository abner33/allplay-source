"""Production video, cover and PiP decisions with a deterministic clock and fake Android calls."""
from pathlib import Path
import tempfile,subprocess,json,re
import xml.etree.ElementTree as ET
src=Path(__file__).resolve().parents[1]/"src/dev/abner/allplay"
def part(name,start,end=None):
    text=(src/(name+".java")).read_text(encoding="utf8")
    i=text.index(start)
    return text[i:text.index(end,i) if end else None].replace("android.util.Log","Log")
labels={s.get("name"):s.text for s in ET.parse(src.parents[3]/"res/values-ko/strings.xml").getroot()}
keys=set(re.findall(r"R\.string\.(\w+)",part("VideoOutput","final class VideoOutput")))
resources="".join(f"static String {k}={json.dumps(labels[k])};" for k in keys)
probe="""import java.util.function.Consumer;
import java.util.*;
class Log{static void w(String tag,String message){}}
class PowerManager{static int THERMAL_STATUS_LIGHT=1; int heat;boolean save;
    boolean isPowerSaveMode(){return save;} int getCurrentThermalStatus(){return heat;}}
class R{static class string{"""+resources+"""}}
class Context{
    String getString(String format,Object... args){return String.format(format,args);}
    PowerManager p=new PowerManager();PowerManager getSystemService(Class<?> c){return p;}}
class Build{static class VERSION{static int SDK_INT=30;}}
class SystemClock{static long t;static long elapsedRealtime(){return t;}}
class Surface{static int FRAME_RATE_COMPATIBILITY_FIXED_SOURCE=1;float rate;int requests;
    int fail;
    boolean isValid(){return true;}void setFrameRate(float r,int k){requests++;if(fail-->0)throw new IllegalStateException();rate=r;}}
class DecoderMonitor{
    static java.util.function.IntConsumer result;
    DecoderMonitor(Context c, NativeCore m,java.util.function.IntConsumer f){result=f;}
    void stop(){}
    void update(PlayerState s,Surface w,boolean high){}
}
class NativeCore extends HashMap<String,String>{
    int decoderReason(){return 0;}
    int switches;static void cancel(Object o){}
    String getPropertyString(String k){return get(k);}
    boolean set(String key,String v,boolean option){
        assert key.startsWith("file-local-options/");
        if(key.endsWith("/hwdec"))switches++;
        put(key.substring(19),v);return true;
    }
    int surfaceFormat(Surface s){return 43;}
}
class Prefs{
    static boolean high;
    static String HIGH_VIDEO="quality";
    static boolean highVideo(Context c){return high;}
    static void apply(Context c,String k,boolean v){high=v;}
}
class PlayerState{long attempt;boolean paused,pausedForCache,audioOnly,idle,eofReached,hasCover;
    double timePos;int event;PlayerState source;String uri;}
"""+part("VideoOutput","final class VideoOutput").replace("int[] REASONS","String[] REASONS")+"""
class Probe{
    static class CancellationSignal{}
    static class Bitmap{boolean recycled;void recycle(){recycled=true;}}
    Consumer<Bitmap> done;
    int decodes,ready;
    int busy;
    boolean load(Context c,String uri,CancellationSignal t,Consumer<Bitmap> callback){decodes++;if(busy-->0)return false;done=callback;return true;}
"""+part("AlbumArt","    private CancellationSignal request","    // A blocked")+"""
    Probe host=this;
    boolean reject;
    boolean valid(){return true;}
    int params(){return 0;}
    boolean enterPictureInPictureMode(int p){if(reject)throw new IllegalStateException();return false;}
"""+part("PipControls","    boolean enter()","    void leave()")+part("MainActivity","    boolean openPip()","    @Override protected void onUserLeaveHint")+"""
    Probe pip=this,controller=this;
    boolean playing=true;
    boolean ownsPlayer(){return true;}boolean loadedVideo(){return playing;}
    void closeSheets(){}void update(Probe p,boolean b){}void showOsd(String s,int t){}
    static class R{static class string{static int ui_no_pip;}}
    String getString(int k){return "denied";}
    void run(){
        Context c=new Context();NativeCore n=new NativeCore();
        List<String> hints=new ArrayList<>();
        n.put("scale","lanczos");n.put("deband","no");
        VideoOutput v=new VideoOutput(n,c,hints::add);
        Surface surface=new Surface();v.surface(surface);
        PlayerState s=new PlayerState();
        n.put("video-params/w","1920");n.put("video-params/h","1080");n.put("container-fps","30");
        n.put("video-params/pixelformat","yuv420p");n.put("hwdec-current","mediacodec-copy");
        v.choose(true);v.update(s,true);
        assert surface.rate==30 && "yes".equals(n.get("deband")) && n.switches==0;
        c.p.heat=1;SystemClock.t+=1000;v.update(s,true);
        assert n.get("scale").equals("lanczos") && n.get("deband").equals("no");
        c.p.heat=0;c.p.save=true;SystemClock.t+=1000;v.update(s,true);assert n.get("deband").equals("no");
        System.out.println("PASS 8-bit default, high, thermal and power");
        c.p.save=false;SystemClock.t+=3000;s.attempt++;n.put("current-tracks/video/codec-profile","Main 10");
        v.update(s,true);assert n.switches==0 && n.get("deband").equals("yes");
        DecoderMonitor.result.accept(1);
        assert n.switches==0 && hints.size()==1 && n.get("deband").equals("no");
        assert v.info().contains("10비트") && v.info().contains("mediacodec-copy");
        System.out.println("PASS 10-bit quality filter never switches decoder, native reduction notification");
        int calls=surface.requests;s.eofReached=true;v.update(s,true);v.update(s,true);
        assert surface.rate==0 && surface.requests==calls+1;
        s.eofReached=false;v.update(s,true);v.surface(null);
        assert surface.rate==0 && surface.requests==calls+3;
        System.out.println("PASS rate requests and release");
        n.remove("current-tracks/video/codec-profile");
        s.attempt++;surface.fail=1;v.surface(surface);calls=surface.requests;
        n.put("container-fps","24");
        for(int i=0;i<6;i++){SystemClock.t+=1000;v.update(s,true);}
        assert surface.rate==24 && surface.requests==calls+2;
        n.put("container-fps","60");s.event=25;v.update(s,true);
        assert surface.rate==24;
        SystemClock.t+=1000;v.update(s,true);assert surface.rate==60;
        surface.fail=10;calls=surface.requests;n.put("container-fps","30");
        for(int i=0;i<10;i++){SystemClock.t+=1000;v.update(s,true);}
        assert surface.rate==60 && surface.requests==calls+3;
        System.out.println("PASS retry rate limit and stable fps change");
        s.event=0;n.put("seeking","yes");
        for(int i=0;i<4;i++){
            SystemClock.t+=1000;s.timePos++;n.put("frame-drop-count",""+(11+i));v.update(s,true);
        }
        n.put("seeking","no");s.event=21;v.update(s,true);s.event=0;
        assert hints.size()==1 && n.get("deband").equals("yes");
        for(int i=0;i<8;i++){
            c.p.heat=1-i%2;SystemClock.t+=1000;v.update(s,true);
            assert n.get("deband").equals("no");
        }
        SystemClock.t+=2000;v.update(s,true);assert n.get("deband").equals("yes");
        System.out.println("PASS seeking before restart and thermal cooldown");
        s.audioOnly=s.hasCover=true;s.source=s;s.attempt=2;
        update(c,s,true,()->ready++);Consumer<Bitmap> stale=done;
        s=new PlayerState();s.audioOnly=s.hasCover=true;s.source=s;s.attempt=3;
        for(int i=0;i<100;i++)update(c,s,true,()->ready++);
        Bitmap old=new Bitmap(),fresh=new Bitmap();stale.accept(old);
        assert old.recycled && ready==0 && forTrack(3)==null;
        done.accept(fresh);assert decodes==2 && ready==1 && forTrack(3)==fresh;
        s.attempt++;s.hasCover=false;update(c,s,true,()->ready++);
        assert forTrack(4)==null && forTrack(3)==null;
        System.out.println("PASS artwork once, late callback rejected, next cover cleared");
        s.attempt++;s.hasCover=true;busy=2;
        for(int i=0;i<100;i++){SystemClock.t+=100;update(c,s,true,()->ready++);}
        assert decodes==5;done.accept(new Bitmap());assert ready==2;
        s.attempt++;busy=100;
        for(int i=0;i<100;i++){SystemClock.t+=100;update(c,s,true,()->ready++);}
        assert decodes==8 && forTrack(s.attempt)==null;
        System.out.println("PASS cover retry on saturation, at most three submissions per track");
        assert !openPip() && playing;reject=true;assert !openPip() && playing;
        System.out.println("PASS PiP false and thrown rejection keep playback");
    }
    public static void main(String[] args){new Probe().run();}
}
"""
with tempfile.TemporaryDirectory() as tmp:
    path=Path(tmp)/"Probe.java"
    path.write_text(probe,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","UTF-8",path],check=True)
    subprocess.run(["java","-ea","-cp",tmp,"Probe"],check=True)
