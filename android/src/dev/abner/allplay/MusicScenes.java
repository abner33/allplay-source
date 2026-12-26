package dev.abner.allplay;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.*;
import android.widget.*;
import static dev.abner.allplay.Ui.*;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.ImageView;

final class MusicScenes implements SurfaceHolder.Callback {
    static final String[] NAMES={"space","cells","draft","ridge","pond","cover"};
    private static final int[] LABELS={R.string.scene_space,R.string.scene_cells,R.string.scene_draft,
            R.string.scene_ridge,R.string.scene_pond,R.string.scene_cover};
    private final MainActivity activity;
    private final SharedPreferences prefs;
    private int output;
    private boolean manual,sparse;
    private long section,previous=-1,engine;
    private Bitmap art;
    private String artTitle;
    private boolean embedded;
    final SurfaceView surface;
    private final ImageView placeholder;
    private final PowerManager power;
    private MpvController player;
    private NativeCore core;
    private long track=-1, recovery,windowId;
    private int step,width,height;
    int scene,auto,offset;
    boolean calm,trace;
    private boolean paused,failed,presented;
    final long[] status=new long[7];

    MusicScenes(MainActivity activity){
        this.activity=activity;
        prefs=activity.getSharedPreferences(Prefs.FILE,0);
        scene=Math.floorMod(prefs.getInt("scene",0),6);
        calm=prefs.getBoolean("reduceMotion",Anim.scale(activity)==0);
        auto=prefs.getInt("sceneAuto",0);
        route();
        surface=activity.findViewById(R.id.music_surface);
        placeholder=activity.findViewById(R.id.audio_placeholder);
        power=activity.getSystemService(PowerManager.class);
        surface.setZOrderMediaOverlay(true);
        surface.getHolder().addCallback(this);
        surface.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->resize());
    }

    void update(MpvController controller,PlayerState s,String title){
        if(s.idle){hide();return;}
        if(s.event==6 || s.event==7)return;
        if(!s.audioOnly){hide();return;}
        boolean changed=player!=controller || track!=s.attempt;
        if(player!=controller){
            hide();
            player=controller;
            core=player.subtitleCore();
            failed=false;
            step=Math.max(step,severity());
        }
        track=s.attempt;
        if(changed){
            if(failed){failed=false;step=Math.max(step,severity());}
            if(engine!=controller.generation || previous!=track){
                boolean next=previous!=-1;
                engine=controller.generation;
                previous=track;
                section=0;sparse=false;manual=false;
                if(next && auto!=0 && step<2)advance();
            }
            embedded=false;
            if(!prefs.getBoolean("sceneHint",false)){
                activity.showOsd(activity.getString(R.string.scene_hint),4200);
                prefs.edit().putBoolean("sceneHint",true).apply();
            }
        }
        boolean stop=s.paused || s.pausedForCache || s.eofReached;
        if(changed || paused!=stop){
            paused=stop;
            refresh();
        }
        if(changed || (!embedded && !title.equals(artTitle))){
            artTitle=title;
            setArt(AlbumArt.pattern(title));
        }
        Bitmap image=controller.cover(s);
        if(image!=null && image!=art){
            embedded=true;
            setArt(image);
        }
    }
    private void setArt(Bitmap image){
        art=image;
        placeholder.setImageBitmap(image);
        if(!failed && step<4)upload();
    }
    private void upload(){
        Bitmap image=art;
        long request=track;
        AlbumArt.pixels(image,pixels->{
            if(core!=null && player.owns(activity) && track==request && art==image && !failed && step<4)
                core.sceneArt(request,pixels);
        });
    }

    private int severity(){
        int level=Build.VERSION.SDK_INT>=29?power.getCurrentThermalStatus():0;
        return Math.min(4,Math.max(level,power.isPowerSaveMode()?1:0));
    }
    private final Runnable poll=new Runnable(){
        @Override public void run(){
            if(core==null || !player.owns(activity))return;
            int target=severity(),before=step;
            long now=SystemClock.elapsedRealtime();
            if(target>=step){step=target; recovery=0;}
            else if(recovery==0)recovery=now;
            else if(now-recovery>=60000){step--;recovery=now;}
            core.sceneStatus(status);
            if(windowId!=0 && status[6]==windowId){
                if(status[0]!=0)failed=true;
                if(status[5]!=0 && !presented){
                    presented=true;
                    placeholder.setVisibility(View.GONE);
                }
            }
            boolean update=route() || before!=step;
            if(presented && !failed && automatic(status[4]!=0,status[3]))update=true;
            if(update || failed){
                refresh();
                if(before>=4 && step<4 && !failed && art!=null)upload();
                return;
            }
            surface.postDelayed(this,presented || step==4?500:60);
        }
    };
    static int coreOffset(int delayMs){return -delayMs;}

    void refresh(){
        surface.removeCallbacks(poll);
        if(core==null)return;
        boolean active=!failed && step<4;
        if(active){
            core.sceneConfig(track,scene,step,calm,coreOffset(offset),auto,paused,trace);
            surface.setVisibility(View.VISIBLE);
            resize();
        }else{
            detach();
            surface.setVisibility(View.GONE);
        }
        player.analysis(active);
        placeholder.setVisibility(active && presented?View.GONE:View.VISIBLE);
        if(!failed)surface.postDelayed(poll,presented || step==4?500:60);
    }
    void hide(){
        if(core!=null){
            surface.removeCallbacks(poll);
            if(windowId!=0)core.sceneWindow(null,0,0);
            windowId=0;presented=false;
            player.analysis(false);
            player=null;core=null;track=-1;
            art=null;
            placeholder.setImageDrawable(null);
        }
        // setVisibility can synchronously call surfaceDestroyed -> detach.
        surface.setVisibility(View.GONE);
        placeholder.setVisibility(View.GONE);
    }
    private int device(){
        AudioManager audio=activity.getSystemService(AudioManager.class);
        if(Build.VERSION.SDK_INT>=33)try{
            java.util.List<AudioDeviceInfo> devices=audio.getAudioDevicesForAttributes(
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
            if(!devices.isEmpty())return devices.get(0).getType();
        }catch(SecurityException | UnsupportedOperationException ignored){}
        if(audio.isBluetoothA2dpOn())return AudioDeviceInfo.TYPE_BLUETOOTH_A2DP;
        if(audio.isWiredHeadsetOn())return AudioDeviceInfo.TYPE_WIRED_HEADPHONES;
        for(AudioDeviceInfo device:audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)){
            int type=device.getType();
            if(type==AudioDeviceInfo.TYPE_USB_DEVICE || type==AudioDeviceInfo.TYPE_USB_HEADSET)return type;
        }
        return AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }
    private Runnable syncDisplay;
    private boolean route(){
        int kind;
        switch(device()){
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET: case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_HEARING_AID:kind=R.string.scene_bt;break;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:kind=R.string.scene_wired;break;
            case AudioDeviceInfo.TYPE_USB_DEVICE:case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:kind=R.string.scene_usb;break;
            default:kind=R.string.scene_speaker;
        }
        if(kind==output)return false;
        output=kind;
        offset=prefs.getInt(syncKey(),0);
        if(syncDisplay!=null)syncDisplay.run();
        return true;
    }
    private String syncKey(){return "sync."+activity.getResources().getResourceEntryName(output);}
    private boolean automatic(boolean quietSong,long currentSection){
        boolean part=currentSection>section;
        section=currentSection;
        if(manual || auto==0 || step>=2)return false;
        boolean skip=quietSong && !sparse && (scene==1 || scene==4);
        sparse|=quietSong;
        if(!skip && !(part && auto==2))return false;
        advance();
        return true;
    }
    private void advance(){
        do{scene=(scene+1)%6;}while(sparse && (scene==1 || scene==4));
    }
    void swipe(int direction){
        if(core==null)return;
        choose(Math.floorMod(scene+direction,6));
        activity.showOsd(activity.getString(LABELS[scene]),900);
    }
    private void choose(int index){
        manual=true;scene=index;
        prefs.edit().putInt("scene",index).apply();
        refresh();
    }
    void syncBy(int delta){
        route();
        offset=Math.min(300,Math.max(-300,offset+delta));
        prefs.edit().putInt(syncKey(),offset).apply();
        refresh();
    }
    void reload(){
        if(!prefs.contains("scene") && !prefs.contains("sceneAuto")){scene=0;manual=false;}
        calm=prefs.getBoolean("reduceMotion",Anim.scale(activity)==0);
        auto=prefs.getInt("sceneAuto",0);
        offset=prefs.getInt(syncKey(),0);
        if(core!=null)refresh();
    }
    Dialog settings(){
        MpvController owner=player;
        if(owner==null)return null;
        PlayerState target=owner.getState();
        Dialog panel=new Dialog(activity,android.R.style.Theme_Material_Dialog_NoActionBar);
        java.util.function.BooleanSupplier valid=()->{
            if(owner.owns(activity) && owner.accepts(target))return true;
            panel.dismiss();
            return false;
        };
        LinearLayout body=column(activity);
        int pad=dp(activity,16);
        body.setPadding(pad,pad,pad,pad);
        TextView title=text(activity,19,0xffffffff);
        title.setText(R.string.scene_list);
        body.addView(title);
        for(int i=0;i<6;i+=2){
            LinearLayout row=row(activity);
            for(int j=i;j<i+2;j++){
                int index=j;
                Button b=button(activity,LABELS[j],()->{if(valid.getAsBoolean())choose(index);panel.dismiss();});
                if(index==scene)b.setBackground(round(activity,0xff243d59,10));
                flex(row,b);
            }
            body.addView(row);
        }
        TextView mode=text(activity,15,MUTED);
        mode.setText(R.string.scene_auto);body.addView(mode);
        RadioGroup group=new RadioGroup(activity);
        group.setOrientation(RadioGroup.HORIZONTAL);
        int[] options={R.string.scene_off,R.string.scene_song,R.string.scene_section};
        for(int i=0;i<3;i++){
            RadioButton b=new RadioButton(activity);
            b.setId(View.generateViewId());b.setText(options[i]);b.setTextColor(0xffeeeeee);
            b.setMinHeight(dp(activity,48));group.addView(b);b.setChecked(auto==i);
            int modeIndex=i;
            b.setOnClickListener(v->{
                if(!valid.getAsBoolean())return;
                auto=modeIndex;manual=false;
                prefs.edit().putInt("sceneAuto",auto).apply();
                if(auto!=0 && step<2 && sparse && (scene==1 || scene==4))advance();
                refresh();
            });
        }
        body.addView(scroll(activity,group));
        Switch reduce=new Switch(activity);
        reduce.setText(R.string.scene_calm);reduce.setTextColor(0xffeeeeee);
        reduce.setMinHeight(dp(activity,48));reduce.setChecked(calm);
        reduce.setOnCheckedChangeListener((v,value)->{if(!valid.getAsBoolean())return;calm=value;prefs.edit().putBoolean("reduceMotion",value).apply();refresh();});
        body.addView(reduce);
        TextView sync=text(activity,15,0xffeeeeee);
        body.addView(sync);
        SeekBar bar=new SeekBar(activity);
        bar.setMax(600);
        Runnable update=()->{
            bar.setProgress(300+offset);
            sync.setText(activity.getString(R.string.scene_sync,activity.getString(output),offset));
            bar.setContentDescription(sync.getText());
        };
        syncDisplay=update;
        panel.setOnDismissListener(d->{if(syncDisplay==update)syncDisplay=null;});
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
            public void onProgressChanged(SeekBar b,int value,boolean user){
                if(!user || !valid.getAsBoolean())return;
                if(!route()){
                    offset=value-300;
                    prefs.edit().putInt(syncKey(),offset).apply();
                    update.run();
                }
                refresh();
            }
        });
        if(route())refresh();
        update.run();
        body.addView(bar,-1,dp(activity,48));
        TextView hint=text(activity,13,MUTED);hint.setText(R.string.scene_sync_hint);body.addView(hint);
        body.addView(button(activity,R.string.cd_close,panel::dismiss));
        ScrollView content=new ScrollView(activity);content.addView(body);panel.setContentView(content);
        beforeSheet(panel);panel.show();bottom(panel,activity,.75f,.4f);
        return panel;
    }

    private void resize(){
        int w=surface.getWidth(),h=surface.getHeight();
        if(core==null || Math.min(w,h)==0 || step>=4)return;
        float ratio=Math.min(1f,(step==0?720:step<3?540:360)/(float)Math.min(w,h));
        int x=Math.round(w*ratio),y=Math.round(h*ratio);
        if(x!=width || y!=height){
            width=x;height=y;
            surface.getHolder().setFixedSize(x,y);
        }
    }
    @Override public void surfaceCreated(SurfaceHolder holder){resize();}
    @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h){
        if(core==null || !player.owns(activity) || failed || step>=4 || w!=width || h!=height)return;
        detach();
        player.analysis(true);
        windowId=core.sceneWindow(holder.getSurface(),w,h);
        placeholder.setVisibility(View.VISIBLE);
        if(windowId==0){failed=true;refresh();}
        else {surface.removeCallbacks(poll);surface.postDelayed(poll,50);}
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder){
        detach();
        if(player!=null)player.analysis(false);
    }
    private void detach(){
        if(windowId!=0 && core!=null)core.sceneWindow(null,0,0);
        windowId=0;
        presented=false;
        if(core!=null)placeholder.setVisibility(View.VISIBLE);
    }
}
