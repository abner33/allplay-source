"""JVM tests for production window policy and seek accumulation, using a fake main queue."""
from pathlib import Path
import subprocess, tempfile
src = Path(__file__).resolve().parents[1]/"src/dev/abner/allplay"
import xml.etree.ElementTree as ET
layout=ET.parse(src.parents[3]/"res/layout/activity_main.xml")
a="{http://schemas.android.com/apk/res/android}"
transport=layout.find(f".//*[@{a}id='@+id/transport']")
for hidden in (("btn_queue","btn_playmode"),("btn_seek_back","btn_seek_fwd")):
    controls=[v for v in transport if v.get(a+"id").split("/")[-1] not in hidden]
    widths=[int(v.get(a+"layout_width")[:-2]) for v in controls]
    assert widths==[48,48,64,48,48] and sum(widths)+16<=320
    assert all(int(v.get(a+"layout_height")[:-2])>=48 for v in controls)
print("PASS transport XML and button touch size")
controller = (src/"MpvController.java").read_text(encoding="utf8")
def part(start,end):
    a=controller.index(start)
    return controller[a:controller.index(end,a)]
code="""
package dev.abner.allplay;
import static dev.abner.allplay.WindowLayout.*;
import static dev.abner.allplay.WindowLayout.Size.*;
import static dev.abner.allplay.WindowLayout.Back.*;
class WindowProbe {
    static class PlayerState {
        long engine=1,batch=2,entry=3,attempt=4;
        boolean seekable=true;
        double timePos=54,duration=61;
    }
    PlayerState state=new PlayerState(),userTarget;
    PlayerState getState(){return new PlayerState();}
    boolean isReady(){return true;}
    long generation=1,latestAttempt=4,batch=2;
    WindowProbe mpv=this,mainHandler=this;
    int requests;
    double last;
    Runnable task;
    static long now;
    long due;
    static class Clock{static long uptimeMillis(){return now;}}
    void removeCallbacks(Runnable r){if(task==r)task=null;}
    void postDelayed(Runnable r,long ms){task=r;due=now+ms;}
    void tick(int ms){now+=ms;if(task!=null && now>=due){Runnable r=task;task=null;r.run();}}
    boolean stillPlaying(PlayerState s){return accepts(s);}
    void seekAccepted(double seconds){userTarget=getState();userTarget.timePos=seconds;}
    String command(String[] args){
        assert args[2].equals("absolute+exact");
        requests++;
        last=Double.parseDouble(args[1]);
        return null;
    }
""" + part("    boolean accepts(","    boolean subtitleAction(") + part("    private PlayerState pendingSeek;","    public void setSpeed(").replace("android.os.SystemClock","Clock") + part("    public void seekAbsolute(","    public void setSpeedRaw(") + """
    void run(){
        for(int dir:new int[]{-1,1}){
            assert !canMove(0,1,false,dir) && !canMove(0,1,true,dir);
            assert canMove(1,3,false,dir);
            assert canMove(0,3,true,dir) && canMove(2,3,true,dir);
        }
        assert !canMove(0,3,false,-1) && !canMove(2,3,false,1);
        System.out.println("PASS transport boundaries");
        assert size(599,480)==COMPACT && size(600,480)==MEDIUM;
        assert size(839,480)==MEDIUM && size(840,480)==EXPANDED;
        assert size(840,479)==LOW && size(320,479)==LOW;
        assert transportWidth()==256 && transportWidth()+16<=320;
        System.out.println("PASS size boundaries and 320dp transport");
        for(int[] wh:new int[][]{{1080,2316},{2316,1080},{320,640},{1000,1060}}){
            int w=wh[0],h=wh[1];
            assert Math.abs(h*subtitleFactor(w,h,false)-Math.min(w,h))<.01;
            assert subtitleFactor(w,h,true)==.6;
            int pos=subtitlePos(w,h,16./9);
            assert pos==(w==1080?62:w==2316?95:w==320?63:74);
            assert shortcuts(w,h,0)==(w>h?3:0);
        }
        assert shortcuts(320,240,0)==3 && shortcuts(320,240,56)==3;
        assert shortcuts(250,220,0)==2 && shortcuts(201,180,0)==1 && shortcuts(163,140,0)==0;
        assert !inline(true,true,410,370) && !inline(true,true,410,230);
        assert !inline(true,false,411,448) && !inline(true,true,411,448);
        assert inline(true,false,411,180) && inline(true,true,411,180);
        assert !inline(true,true,320,370) && inline(true,false,720,340);
        assert !canSplit(640,240) && canSplit(320,640);
        System.out.println("PASS short edge, PiP, letterbox, shortcuts, split");
        Panes table=panes(800,900,0,440,800,460,true,false);
        assert table.mediaHeight==440 && table.top==460 && table.mediaWidth==800 && table.left==0;
        Panes book=panes(901,700,441,0,461,700,true,false);
        assert book.mediaWidth==441 && book.left==461 && book.mediaHeight==700 && book.top==0;
        assert !panes(800,900,0,440,800,460,false,false).divided();
        assert !panes(800,900,0,900,800,960,true,false).divided();
        assert panes(800,901,0,0,0,0,false,true).top==450;
        assert panes(800,900,400,0,400,900,true,false).left==400;
        System.out.println("PASS horizontal, vertical, flat, invalid, manual and line hinges");
        assert back(true,true,true,true,true)==SHEET;
        assert back(false,true,true,true,true)==SUBTITLE;
        assert back(false,false,true,true,true)==KIDS;
        assert back(false,false,false,true,true)==LOCK;
        assert back(false,false,false,false,true)==FINISH;
        assert back(false,false,false,false,false)==LIBRARY;
        System.out.println("PASS back precedence");
        seekRelative(-10);tick(10);seekRelative(10);tick(100);
        assert requests==1 && last==54;
        userTarget=null;state.timePos=4;
        for(int i=0;i<12;i++){seekRelative(1);tick(64);}
        tick(100);
        assert requests==4 && last==16;
        seekRelative(100);tick(100);
        assert last==60.75 && requests==5;
        seekRelative(-10);latestAttempt++;tick(100);
        assert requests==5;
        System.out.println("PASS seek reversal 10ms, burst 64ms, end clamp, stale attempt");
    }
    public static void main(String[] args){new WindowProbe().run();}
}
"""
with tempfile.TemporaryDirectory() as d:
    test=Path(d)/"WindowProbe.java"
    test.write_text(code,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8","-d",d,src/"WindowLayout.java",test],check=True)
    subprocess.run(["java","-ea","-cp",d,"dev.abner.allplay.WindowProbe"],check=True)
