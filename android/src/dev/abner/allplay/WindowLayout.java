package dev.abner.allplay;

/** Window size classes and player navigation. All sizes here are in dp. */
final class WindowLayout {
    enum Size { COMPACT, MEDIUM, EXPANDED, LOW }
    static Size size(int w,int h){
        if(h<480)return Size.LOW;
        if(w<600)return Size.COMPACT;
        return w<840?Size.MEDIUM:Size.EXPANDED;
    }

    static double subtitleFactor(int w,int h,boolean pip){
        if(pip)return .6;
        return w<=0 || h<=0?1:Math.min(w,h)/(double)h;
    }
    static int subtitlePos(int w,int h,double aspect){
        if(w<=0 || h<=0 || !(aspect>0))return 95;
        double fraction=w/(aspect*h);
        // Leave narrow letterboxes available for subtitles.
        return fraction<.75 ? (int)Math.round(50+45*fraction):95;
    }
    static int shortcuts(int width,int height,int badge){
        if(width<=height)return 0;
        // 16 padding + 52 back + 48 decoder + 48 more. Title yields first.
        return Math.max(0,Math.min(3,(width-164-badge)/48));
    }
    static boolean canSplit(int width,int height){
        return width>=280 && height>=(width>=388?320:416);
    }
    static boolean canMove(int pos,int count,boolean wrap,int step){
        return count>1 && pos>=0 && pos<count && (wrap || pos+step>=0 && pos+step<count);
    }
    static boolean inline(boolean low,boolean side,int width,int height){
        int remaining=width-16-transportWidth();
        return low && remaining>=116 && (height<208 || remaining>=240 && (!side || height<264));
    }
    static int transportWidth(){return 4*48+64;}
    static final class Panes {
        final int mediaWidth,mediaHeight,left,top;
        Panes(int w,int h,int x,int y){mediaWidth=w;mediaHeight=h;left=x;top=y;}
        boolean divided(){return left>0 || top>0;}
    }
    static Panes panes(int w,int h,int l,int t,int r,int b,boolean halfOpen,boolean manual){
        if(halfOpen && l>=0 && t>=0 && l<=r && t<=b && r<=w && b<=h){
            if(r-l>b-t && t>0 && b<h)return new Panes(w,t,0,b);
            if(b-t>r-l && l>0 && r<w)return new Panes(l,h,r,0);
        }
        if(manual && h>=2)return new Panes(w,h/2,0,h/2);
        return new Panes(w,h,0,0);
    }

    enum Back { SHEET, SUBTITLE, KIDS, LOCK, FINISH, LIBRARY }
    static Back back(boolean sheet,boolean subtitle,boolean kids,boolean locked,boolean external){
        if(sheet)return Back.SHEET;
        if(subtitle)return Back.SUBTITLE;
        if(kids)return Back.KIDS;
        if(locked)return Back.LOCK;
        return external?Back.FINISH:Back.LIBRARY;
    }
}
