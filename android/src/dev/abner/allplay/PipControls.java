package dev.abner.allplay;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.util.Rational;
import android.view.View;
import java.util.Arrays;

final class PipControls extends BroadcastReceiver {
    private final MainActivity host;
    private final String action;
    private final View video;
    private MpvController player;
    private PlayerState target;
    private boolean playing,automatic,enabled,prev,next;
    private int width,height,ratio=1778;
    private long revision;

    static boolean supported(Context c){
        return c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }
    PipControls(MainActivity host,View video){
        this.host=host;
        this.video=video;
        action=host.getPackageName()+".pip."+java.util.UUID.randomUUID();
        IntentFilter filter=new IntentFilter(action);
        if(Build.VERSION.SDK_INT>=33)host.registerReceiver(this,filter,Context.RECEIVER_NOT_EXPORTED);
        else host.registerReceiver(this,filter);
    }
    void close(){host.unregisterReceiver(this);}
    private RemoteAction button(int index,int icon,int text){
        Intent i=new Intent(action).setPackage(host.getPackageName())
                .putExtra("revision",revision).putExtra("index",index);
        PendingIntent click=PendingIntent.getBroadcast(host,(int)(revision*4+index),i,
                PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_CANCEL_CURRENT);
        String label=host.getString(text);
        RemoteAction button=new RemoteAction(Icon.createWithResource(host,icon),label,label,click);
        button.setEnabled(index==1 || (index==0?prev:next));
        return button;
    }
    private boolean valid(){
        return enabled && player.owns(host) && player.accepts(target) && player.loadedVideo();
    }
    @Override public void onReceive(Context c,Intent i){
        if(!host.isInPictureInPictureMode() || !action.equals(i.getAction()) ||
                i.getLongExtra("revision",-1)!=revision || !valid())return;
        switch(i.getIntExtra("index",-1)){
            case 0:if(prev)player.pipMove(target,-1);break;
            case 1:player.togglePause();break;
            case 2:if(next)player.pipMove(target,1);break;
        }
    }
    private PictureInPictureParams params(){
        PictureInPictureParams.Builder b=new PictureInPictureParams.Builder();
        if(Build.VERSION.SDK_INT>=31)b.setAutoEnterEnabled(automatic);
        if(enabled){
            b.setActions(Arrays.asList(button(0,R.drawable.ic_previous,R.string.pl_prev),
                    button(1,playing?R.drawable.ic_pause:R.drawable.ic_play,playing?R.string.ui_pause:R.string.ui_play),
                    button(2,R.drawable.ic_next,R.string.pl_next)));
            b.setAspectRatio(new Rational(ratio,1000));
            Rect rect=new Rect();
            if(video.getGlobalVisibleRect(rect))b.setSourceRectHint(rect);
        }else b.setActions(java.util.Collections.emptyList());
        return b.build();
    }
    void update(MpvController owner,boolean force){
        boolean can=owner!=null && owner.owns(host) && owner.loadedVideo() && !host.isFinishing();
        if(!can && !enabled)return;
        PlayerState s=can?owner.getState():null;
        boolean play=can && !s.paused && !s.eofReached;
        boolean auto=play && host.getSharedPreferences(Prefs.FILE,0).getBoolean("autoPip",false);
        boolean changed=can && (owner!=player || !owner.accepts(target));
        boolean left=can && owner.canMove(-1),right=can && owner.canMove(1);
        if(can && target!=null && (target.playlistPos!=s.playlistPos || target.playlistCount!=s.playlistCount))force=true;
        if(left!=prev || right!=next)force=true;
        prev=left;next=right;
        if(!force && !changed && enabled==can && play==playing && automatic==auto &&
                width==video.getWidth() && height==video.getHeight())return;
        width=video.getWidth();height=video.getHeight();
        enabled=can;playing=play;automatic=auto;
        player=owner;target=s;revision++;
        if(changed || (can && force)){
            NativeCore mpv=owner.subtitleCore();
            Integer w=mpv.getPropertyInt("dwidth"),h=mpv.getPropertyInt("dheight");
            if(w!=null && h!=null && w>0 && h>0)ratio=Math.max(419,Math.min(2390,Math.round(w*1000f/h)));
        }
        try{host.setPictureInPictureParams(params());}
        catch(RuntimeException e){android.util.Log.w("allplay","PiP parameters: "+e.getClass().getSimpleName());}
    }
    boolean enter(){
        if(!valid())return false;
        try{return host.enterPictureInPictureMode(params());}
        catch(RuntimeException e){android.util.Log.w("allplay","PiP entry: "+e.getClass().getSimpleName());return false;}
    }
    void leave(){
        if(Build.VERSION.SDK_INT<31 && automatic && !host.isFinishing())enter();
    }
}
