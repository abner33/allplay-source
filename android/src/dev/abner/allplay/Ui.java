package dev.abner.allplay;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;

final class Ui {
    static final int BG=0xff101318, PANEL=0xff1c222b, ACCENT=0xff81bcff, MUTED=0xffacb8ca;
    static int dp(Context c,int n) {
        return Math.round(n*c.getResources().getDisplayMetrics().density);
    }
    static LinearLayout row(Context c) {
        LinearLayout layout=new LinearLayout(c);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }
    static LinearLayout column(Context c) {
        LinearLayout layout=new LinearLayout(c);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }
    static TextView text(Context c,int size,int color) {
        TextView v=new TextView(c);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }
    static Button button(Context c,int label,Runnable action) {
        Button b=new Button(c,null,android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setSingleLine(false);
        b.setHorizontallyScrolling(false);
        b.setMinWidth(dp(c,48));
        b.setMinimumWidth(dp(c,48));
        b.setMinHeight(dp(c,48));
        b.setMinimumHeight(dp(c,48));
        b.setContentDescription(c.getText(label));
        b.setPadding(dp(c,10),0,dp(c,10),0);
        b.setTextColor(ACCENT);
        b.setOnClickListener(v->action.run());
        return b;
    }
    static String subtitleTitle(Context c,String title){
        if(!title.startsWith("allplay-sub:"))return title;
        String[] fields=title.substring("allplay-sub:".length()).split("\\|",-1);
        if(fields.length!=3)return title;
        String lang=fields[0];
        java.util.List<String> labels=new java.util.ArrayList<>();
        java.util.Locale display=c.getResources().getConfiguration().getLocales().get(0);
        String language=java.util.Locale.forLanguageTag(lang).getDisplayLanguage(display);
        labels.add(lang.isEmpty() || lang.equals("und") ? c.getString(R.string.label_subtitle_default)
                : language.isEmpty()?lang:language);
        if(lang.contains("-") && !labels.contains(lang))labels.add(lang);
        for(String flag:fields[1].split("\\+")){
            switch(flag){
                case "sdh":labels.add(c.getString(R.string.sub_sdh));break;
                case "forced":labels.add(c.getString(R.string.sub_forced));break;
                case "default":labels.add(c.getString(R.string.sub_default));break;
                case "commentary":labels.add(c.getString(R.string.sub_commentary));break;
            }
        }
        labels.add(fields[2]);
        return android.text.TextUtils.join(" · ",labels);
    }
    static void flex(LinearLayout parent,View view) {
        boolean row=parent.getOrientation()==LinearLayout.HORIZONTAL;
        parent.addView(view,new LinearLayout.LayoutParams(row?0:-1,row?-2:0,1));
    }
    static HorizontalScrollView scroll(Context c,View content) {
        HorizontalScrollView box=new HorizontalScrollView(c);
        box.setHorizontalScrollBarEnabled(false);
        box.addView(content);
        return box;
    }
    static float rescale(View view,float previous){
        float density=view.getResources().getDisplayMetrics().density;
        if(previous>0 && previous!=density)scale(view,density/previous);
        return density;
    }
    private static void scale(View v,float factor){
        ViewGroup.LayoutParams params=v.getLayoutParams();
        if(params!=null){
            if(params.width>0)params.width=Math.round(params.width*factor);
            if(params.height>0)params.height=Math.round(params.height*factor);
            if(params instanceof ViewGroup.MarginLayoutParams){
                ViewGroup.MarginLayoutParams p=(ViewGroup.MarginLayoutParams)params;
                p.topMargin=Math.round(p.topMargin*factor);
                p.bottomMargin=Math.round(p.bottomMargin*factor);
                p.setMarginStart(Math.round(p.getMarginStart()*factor));
                p.setMarginEnd(Math.round(p.getMarginEnd()*factor));
            }
            v.requestLayout();
        }
        v.setPadding(Math.round(v.getPaddingLeft()*factor),Math.round(v.getPaddingTop()*factor),
                Math.round(v.getPaddingRight()*factor),Math.round(v.getPaddingBottom()*factor));
        v.setMinimumWidth(Math.round(v.getMinimumWidth()*factor));
        v.setMinimumHeight(Math.round(v.getMinimumHeight()*factor));
        if(v instanceof TextView){
            TextView t=(TextView)v;
            t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,t.getTextSize()*factor);
        }
        if(v instanceof ViewGroup){
            ViewGroup group=(ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)scale(group.getChildAt(i),factor);
        }
    }
    static WindowLayout.Size size(View view){
        float d=view.getResources().getDisplayMetrics().density;
        return WindowLayout.size((int)(view.getWidth()/d),(int)(view.getHeight()/d));
    }
    static void back(android.app.Activity owner,Runnable action){
        if(android.os.Build.VERSION.SDK_INT>=33)owner.getOnBackInvokedDispatcher()
            .registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,action::run);
    }
    static void insets(android.app.Activity owner,View controls,Runnable changed){
        Window w=owner.getWindow();
        if(android.os.Build.VERSION.SDK_INT>=30)w.setDecorFitsSystemWindows(false);
        else w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        controls.setOnApplyWindowInsetsListener((v,i)->{
            int l,t,r,b;
            if(android.os.Build.VERSION.SDK_INT>=30){
                android.graphics.Insets safe=i.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l=safe.left;t=safe.top;r=safe.right;b=safe.bottom;
                if(!(owner instanceof MainActivity))b=Math.max(b,i.getInsets(WindowInsets.Type.ime()).bottom);
            }else{
                l=i.getStableInsetLeft();r=i.getStableInsetRight();
                t=i.getStableInsetTop();b=Math.max(i.getStableInsetBottom(),i.getSystemWindowInsetBottom());
                if(android.os.Build.VERSION.SDK_INT>=28 && i.getDisplayCutout()!=null){
                    DisplayCutout c=i.getDisplayCutout();
                    l=Math.max(l,c.getSafeInsetLeft());r=Math.max(r,c.getSafeInsetRight());
                    t=Math.max(t,c.getSafeInsetTop());b=Math.max(b,c.getSafeInsetBottom());
                }
            }
            v.setPadding(l,t,r,b);
            if(changed!=null)changed.run();
            return i;
        });
        controls.requestApplyInsets();
    }
    static void immersive(Window w){
        if(android.os.Build.VERSION.SDK_INT>=30){
            WindowInsetsController c=w.getInsetsController();
            if(c!=null){
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            }
        }else w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }
    static void beforeSheet(android.app.Dialog dialog){
        Window w=dialog.getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        immersive(w);
    }
    static void bottom(android.app.Dialog dialog,android.app.Activity owner,float fraction,float dim){
        Window w=dialog.getWindow();
        w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(PANEL));
        w.setDimAmount(dim);
        View decor=owner.getWindow().getDecorView();
        WindowLayout.Size kind=size(decor);
        boolean right=kind==WindowLayout.Size.EXPANDED || kind==WindowLayout.Size.LOW;
        w.setGravity(Gravity.BOTTOM|(right?Gravity.END:Gravity.CENTER_HORIZONTAL));
        int width=kind==WindowLayout.Size.COMPACT?decor.getWidth():Math.min(decor.getWidth(),dp(owner,480));
        int height=(int)(decor.getHeight()*fraction);
        WindowLayout.Panes panes=panes(owner);
        if(panes!=null && panes.divided()){
            w.setGravity(Gravity.BOTTOM|Gravity.RIGHT);
            width=Math.min(decor.getWidth()-panes.left,dp(owner,480));
            int cap=decor.getHeight()-panes.top;
            if(fraction==0){
                View content=w.getDecorView();
                content.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(cap,View.MeasureSpec.AT_MOST));
                height=Math.min(cap,content.getMeasuredHeight());
                fraction=1;
            }else height=Math.min(height,cap);
        }
        w.setLayout(width,fraction==0?-2:height);
        if(owner instanceof MainActivity){
            immersive(w);
            w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
    }
    private static WindowLayout.Panes panes(android.app.Activity owner){
        if(owner instanceof MainActivity)return ((MainActivity)owner).panes;
        if(owner instanceof LibraryActivity)return ((LibraryActivity)owner).dialogPanes();
        return null;
    }
    static void fitDialog(android.app.Activity owner,android.app.Dialog dialog){
        WindowLayout.Panes p=panes(owner);
        if(p==null || !p.divided())return;
        Window w=dialog.getWindow();
        View root=owner.getWindow().getDecorView();
        int width=Math.min(dp(owner,420),root.getWidth()-p.left);
        int height=root.getHeight()-p.top;
        w.setGravity(Gravity.BOTTOM|Gravity.RIGHT);
        w.getDecorView().measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST));
        w.setLayout(width,Math.min(height,w.getDecorView().getMeasuredHeight()));
    }
    static void label(TextView v,String text){
        v.setText(text);
        v.setContentDescription(text);
    }
    static GradientDrawable round(Context c,int color,int radius) {
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(c,radius));
        return bg;
    }
}
