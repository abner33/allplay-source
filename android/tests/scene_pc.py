"""Exercise the same scene selection and sync mapping used on Android."""
from pathlib import Path
import subprocess, tempfile

src = (Path(__file__).resolve().parents[1]/"src/dev/abner/allplay/MusicScenes.java").read_text(encoding="utf8")
code = """
class SceneProbe {
    boolean sparse, manual;
    int auto, scene, step;
    long section;
""" + src[src.index("    static int coreOffset"):src.index("    void refresh()")] + src[src.index("    private boolean automatic"):src.index("    void swipe")] + """
    static class NativeCore {static void cancel(Object obj){}}
    class View{
        static final int VISIBLE=0,GONE=8;
        int visibility=GONE;
        void removeCallbacks(Object x){}void setImageDrawable(Object v){}
        void setVisibility(int n){
            if(this==surface && visibility==VISIBLE && n==GONE)surfaceDestroyed(null);
            visibility=n;
        }
    }
    interface SurfaceHolder {}
    View surface=new View(),placeholder=new View();
    long windowId,track;
    SceneProbe player,core;
    Object poll,cover,art;
    boolean presented;
    void analysis(boolean v){}
    void sceneWindow(Object a,int b,int c){}
"""+src[src.index("    void hide()"):src.index("    private int device()")]+src[src.index("    @Override public void surfaceDestroyed"):src.rindex("}")].replace("@Override ","")+"""
    void handoff(String name,boolean failed){
        player=core=this;
        surface.setVisibility(failed?View.GONE:View.VISIBLE);
        windowId=failed?0:1;
        placeholder.setVisibility(failed?View.VISIBLE:View.GONE);
        hide();
        assert placeholder.visibility==View.GONE && surface.visibility==View.GONE:name;
        hide();
        assert placeholder.visibility==View.GONE && surface.visibility==View.GONE:name;
        System.out.println("PASS "+name);
    }
    void check() {
        handoff("music to video",false);
        handoff("video music video",false);
        handoff("scene failure to video",true);
        handoff("music to idle",false);
        for (int delay : new int[]{-300, -75, 0, 150, 300})
            assert 1000 + coreOffset(delay) == 1000 - delay;
        auto=1;
        for (int start=0; start<6; start++){
            sparse=false; scene=start; manual=true;
            assert !automatic(true,0) && scene==start;
            manual=false;
            boolean needsKick=start==1 || start==4;
            assert automatic(true,0)==needsKick;
            assert (scene!=start)==needsKick;
            assert !automatic(true,1);
            auto=2;
            for (int part=2; part<20; part++)
                assert automatic(true,part) && scene!=1 && scene!=4;
            auto=1;
        }
        sparse=false; scene=4; auto=0;
        assert !automatic(true,0);
        auto=2; step=2;
        assert !automatic(true,1);
        step=0;
        assert automatic(true,1) && scene==5;
        System.out.println("PASS sync direction and automatic scene eligibility");
    }
    public static void main(String[] args){new SceneProbe().check();}
}
"""
with tempfile.TemporaryDirectory() as folder:
    f = Path(folder)/"SceneProbe.java"
    f.write_text(code,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8",f],check=True)
    subprocess.run(["java","-ea","-cp",folder,"SceneProbe"],check=True)
