"""Run the production interpolation and control path with a failing native command."""
from pathlib import Path
import subprocess,tempfile
root=Path(__file__).resolve().parents[1]/"src/dev/abner/allplay"
def block(file,a,b):
    s=(root/(file+".java")).read_text(encoding="utf8")
    i=s.index(a)
    return s[i:s.index(b,i)]
source="""
import java.util.*;
class SharedPreferences extends HashMap<String,Object>{
    boolean contains(String k){return containsKey(k);}
    int getInt(String k,int d){return (int)getOrDefault(k,d);}
    long getLong(String k,long d){return (long)getOrDefault(k,d);}
    boolean getBoolean(String k,boolean d){return (boolean)getOrDefault(k,d);}
    float getFloat(String k,float d){return (float)getOrDefault(k,d);}
    String getString(String k,String d){return (String)getOrDefault(k,d);}
    class Editor{
        Map<String,Object> changes=new HashMap<>();
        boolean reset;
        Editor putInt(String k,int v){changes.put(k,v);return this;}
        Editor putLong(String k,long v){changes.put(k,v);return this;}
        Editor putString(String k,String v){changes.put(k,v);return this;}
        Editor putBoolean(String k,boolean v){changes.put(k,v);return this;}
        Editor putFloat(String k,float v){changes.put(k,v);return this;}
        Editor remove(String k){return putString(k,null);}
        Editor clear(){reset=true;return this;}
        boolean commit(){apply();return true;}
        void apply(){
            if(reset)SharedPreferences.this.clear();
            changes.forEach((k,v)->{if(v==null)SharedPreferences.this.remove(k);else put(k,v);});
        }
    }
    Editor edit(){return new Editor();}
}
class R { static class string { static int eq_restore; } }
class Context {
    String getString(int id){return "EQ restore";}
    static final int MODE_PRIVATE=0;
    SharedPreferences store=new SharedPreferences();
    SharedPreferences getSharedPreferences(String f,int m){return store;}
}
"""+"final class Prefs"+(root/"Prefs.java").read_text(encoding="utf8").split("final class Prefs",1)[1]+"""
class SoundProbe {
    SoundProbe mpv=this;
    Context context=new Context();
    static class NativeCore{static final boolean DIAGNOSTICS=false;}
    static class Log{static void i(String k,String v){}static void w(String k,String v){}}
    static class PlayerState{boolean paused,pausedForCache,eofReached,idle,audioOnly=true;long attempt=1;int event;double timePos,speed=1;}
    PlayerState state=new PlayerState();
    long latestAttempt=1;
    boolean adoptSound(String g,boolean viz){return false;}
    boolean attached=true,wantsAnalysis;
    int sentMode=-1;
    boolean noMarker;
    long signalCount(){return 1;}
    String getPropertyString(String key){return key.endsWith("type")?"audio":noMarker?null:Long.toString(eqRevision);}
    Integer getPropertyInt(String key){return 1;}
    int graphs,commands,alerts;
    boolean reject,eqFailed;
    String currentAf="";
    long loadedAttempt=1;
    String sound(int[] before,int[] after){
        if(before!=null){commands++;if(reject)return null;}
        return Arrays.equals(Arrays.copyOf(after,12),new int[12])?"":Arrays.toString(after);
    }
    int rejectGraphs;
    long eqRevision;
    double eqPosition,eqPlayback;
    boolean extracting,analysisPending,eqPending;
    boolean audioFilters(String eq,boolean extract){graphs++;return rejectGraphs--<=0;}
    void nextSound(int[] v,int m){sentMode=m;}
    void showMessage(String message){alerts++;}
"""+block("MpvController","    private int[] equalizer","    private int gain(")+block("MpvController","    private int[] values(","    String audioProperty")+block("MpvController","    private void loadSound","    private void logOutput")+"""
    void test(){
        assert Arrays.equals(Prefs.expand(new int[5]),new int[10]);
        int[] g=Prefs.expand(new int[]{-12,-7,1,3,12});
        System.out.println(Arrays.toString(g));
        assert Arrays.equals(g,new int[]{-12,-12,-9,-7,-2,1,2,4,8,12});
        assert tagGain("-5.34 dB")==-534 && tagGain("+3.00 DB")==300 && tagGain(null)==0 && tagGain("NaN")==0;
        for(String invalid:new String[]{"+100 dB","0x1.8p6","-25","1e1","NaN","24.01"}) assert tagGain(invalid)==0;
        assert tagGain("+24.00 dB")==2400;
        assert adjust(g,false,0,false) && graphs==1;
        for(int i=-10;i<=10;i++){
            g[0]=i;
            assert adjust(g,false,0,true);
        }
        assert graphs==1 && commands==21;
        assert adjust(g,true,0,false) && graphs==1 && commands==22;
        syncGraph();syncGraph();
        assert graphs==2 && installedAf.equals(currentAf);
        reject=true;g[3]=11;
        assert !adjust(g,true,0,true) && !adjust(g,true,0,true);
        assert alerts==1 && equalizer[3]==-7;
        reject=false;
        assert adjust(new int[10],false,0,false) && currentAf.isEmpty();
        g=new int[10];g[0]=-4;
        assert chooseSound(4,g,false,0,false);
        eqPending=false;commitSound();
        sampleRate=44100;rejectGraphs=1;g[0]=-5;
        assert !chooseSound(4,g,false,0,false) && Prefs.eqGains(context)[0]==-4 && equalizer[0]==-4 && installedAf.equals(currentAf);
        extracting=true;rejectGraphs=1;
        assert chooseSound(4,g,false,0,false) && !extracting && !currentAf.isEmpty();
        rollbackSound();
        assert Prefs.eqGains(context)[0]==-4 && equalizer[0]==-4;
        assert adjust(new int[10],false,0,true) && bypassPending && currentAf.isEmpty();
        applyEq();assert installedAf.isEmpty() && !bypassPending;
        System.out.println("PASS graph rejection, analysis retry, pending save, drag through bypass");
        System.out.println("PASS migration, tags, live commands, night, single warning and rollback");
    }
    void paused(){
        PlayerState s=new PlayerState();
        s.paused=true;
        int[] eq=new int[10];eq[5]=3;
        for(boolean all:new boolean[]{false,true}){
            assert chooseSound(4,eq,true,1,false);
            verifyEq(s);
            assert Prefs.eqGains(context)[5]==3 && Prefs.night(context) && Prefs.replay(context)==1;
            long request=pendingSound;assert request!=0;
            if(all)assert Prefs.resetDefaults(context);
            resetSound();
            s.paused=false;verifyEq(s);
            assert !Prefs.resolveSound(context,request,false);
            assert pendingSound==0 && bands()[5]==0 && preset()==0 && !nightMode() && gainMode()==0;
            assert Prefs.eqGains(context)[5]==0 && currentAf.isEmpty() && sentMode==0;
            s.paused=true;
        }
        System.out.println("PASS paused save, both resets and resume");
        assert chooseSound(4,eq,true,1,false);
        long old=pendingSound;
        SoundProbe p=new SoundProbe();p.context=context;p.setEqualizer(Prefs.eqGains(context));
        assert p.pendingSound==old && p.bands()[5]==3 && p.sentMode==1;
        eq[5]=5;
        assert p.chooseSound(4,eq,true,2,false);
        assert !Prefs.resolveSound(context,old,false);
        s.paused=false;p.verifyEq(s);
        assert Prefs.soundRequest(context)==0 && Prefs.eqGains(context)[5]==5;
        SoundProbe changed=new SoundProbe();changed.context=context;eq[5]=-2;
        assert changed.chooseSound(4,eq,false,0,false);
        SoundProbe restored=new SoundProbe();restored.context=context;
        restored.setEqualizer(Prefs.eqGains(context));restored.noMarker=true;
        for(int i=0;i<5;i++){s.timePos+=.4;restored.verifyEq(s);}
        assert Prefs.eqGains(context)[5]==5 && restored.bands()[5]==5 && restored.gainMode()==2 && restored.nightMode();
        System.out.println("PASS restart, stale rejection and rollback to confirmed sound");
    }
    void pausedLive(boolean restart,boolean rejectNew){
        int[] eq=new int[10];eq[5]=-4;
        assert chooseSound(4,eq,false,0,false);
        verifyEq(state);
        assert pendingSound==0;
        long old=eqRevision;
        state.paused=true;
        eq[5]=3;
        assert chooseSound(4,eq,true,1,false);
        verifyEq(state);
        assert Prefs.soundRequest(context)!=0 && pendingSound!=0;
        if(!restart){
            state.paused=false;
            verifyEq(state);
            assert eqRevision>old && pendingSound!=0;
            verifyEq(state);
            assert pendingSound==0 && bands()[5]==3 && nightMode();
            return;
        }
        for(int i=0;i<2;i++){
            SoundProbe p=new SoundProbe();
            p.context.store.putAll(context.store);
            p.loadedAttempt=-1;
            p.setEqualizer(Prefs.eqGains(p.context));
            p.loadedAttempt=1;
            if(p.bands()[5]==3){
                if(rejectNew)p.rejectGraphs=1;
                else p.noMarker=true;
            }
            p.loadSound();
            for(int k=0;k<5;k++){p.state.timePos+=.4;p.verifyEq(p.state);}
            context=p.context;
            assert Prefs.eqGains(context)[5]==-4 && p.bands()[5]==-4;
            assert !p.nightMode() && p.gainMode()==0 && !p.eqFailed && p.pendingSound==0;
            assert p.alerts==1-i;
        }
    }
    void bandLimits(){
        for(int[] pair:new int[][]{{48000,10},{32001,9},{16000,8},{8000,7}}){
            sampleRate=pair[0];
            for(int i=0;i<10;i++)assert bandEnabled(i)==(i<pair[1]);
        }
    }
    void modes(){
        setEqualizer(new int[10]);
        for(int m:new int[]{1,2,0}){
            assert chooseSound(0,new int[10],false,m,false);
            assert sentMode==m && Prefs.replay(context)==m && graphs==0;
        }
        System.out.println("PASS untagged A forwards all modes without reinstall");
    }
    public static void main(String[] args){new SoundProbe().test();new SoundProbe().paused();new SoundProbe().modes();
        new SoundProbe().pausedLive(false,false);
        new SoundProbe().pausedLive(true,true);
        new SoundProbe().pausedLive(true,false);
        System.out.println("PASS paused live, fresh output revision and two reopens after rejection or missing marker");
        new SoundProbe().bandLimits();
        System.out.println("PASS display limits for 48k, 32001, unknown and 8k");
    }
}
"""
with tempfile.TemporaryDirectory() as tmp:
    f=Path(tmp)/"SoundProbe.java"
    f.write_text(source,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8",f],check=True)
    subprocess.run(["java","-ea","-cp",tmp,"SoundProbe"],check=True)
