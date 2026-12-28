package dev.abner.allplay;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;
import java.util.function.Consumer;

/** Main-thread decisions scoped to one attempt. File-local mpv options reset on unload. */
final class VideoOutput {
    private static final String[] KEYS={"scale","cscale","dscale","temporal-dither","deband"};
    private static final String[] HIGH={"ewa_lanczossharp","ewa_lanczos","mitchell","yes","yes"};
    private final String[] defaults=new String[KEYS.length];
    private final NativeCore mpv;
    private final Context context;
    private final PowerManager power;
    private final Consumer<String> notice;
    private Surface surface;
    private float rate,candidate;
    private int rateFailures;
    private long retryAt,coolUntil;
    private long attempt=-1, next;
    private boolean high,limited;
    private final DecoderMonitor monitor;

    VideoOutput(NativeCore mpv,Context context,Consumer<String> notice){
        this.mpv=mpv;
        this.context=context;
        this.notice=notice;
        monitor=new DecoderMonitor(context,mpv,code->{
            if(code==1)fallback(context.getString(R.string.quality_stutter));
            if(code==2)notice.accept(context.getString(R.string.decoder_failed));
        });
        power=context.getSystemService(PowerManager.class);
        for(int i=0;i<KEYS.length;i++)defaults[i]=get(KEYS[i]);
    }
    private String get(String key){
        String value=mpv.getPropertyString(key);
        return value==null?"":value;
    }
    private double number(String key){
        try{
            double n=Double.parseDouble(get(key));
            return Double.isFinite(n)?n:0;
        }catch(NumberFormatException e){return 0;}
    }
    private boolean set(String key,String value){
        return mpv.set("file-local-options/"+key,value,false);
    }
    void surface(Surface nextSurface){
        frameRate(0);
        monitor.stop();
        surface=nextSurface;
        rate=candidate=0;
        rateFailures=0;
        next=0;
    }
    private void frameRate(float fps){
        if(Build.VERSION.SDK_INT<30 || surface==null || !surface.isValid())return;
        long now=SystemClock.elapsedRealtime();
        if(Math.abs(fps-candidate)>.1f){
            candidate=fps;
            rateFailures=0;
            // Ignore transient estimates while playback is settling.
            retryAt=rate>0 && fps>0 ? now+750 : now;
        }
        if(Math.abs(rate-fps)<=.1f || rateFailures>=3 || now<retryAt)return;
        try{
            surface.setFrameRate(fps,Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            rate=fps;
            rateFailures=0;
        }catch(RuntimeException e){
            rateFailures++;
            retryAt=now+1000;
            android.util.Log.w("allplay","frame rate: "+e.getClass().getSimpleName());
        }
    }
    void resized(){monitor.stop();}
    void choose(boolean enabled){
        Prefs.apply(context,Prefs.HIGH_VIDEO,enabled);
        next=0;
        limited=false;
    }
    private void filters(boolean enabled){
        if(high==enabled)return;
        boolean ok=true;
        for(int i=0;i<KEYS.length;i++)ok&=set(KEYS[i],enabled?HIGH[i]:defaults[i]);
        high=enabled;
        if(!ok && enabled)fallback(context.getString(R.string.quality_unavailable));
        else if(!ok)notice.accept(context.getString(R.string.quality_restore));
    }
    private void fallback(String message){
        limited=true;
        filters(false);
        notice.accept(message);
    }
    private String profile(){return get("current-tracks/video/codec-profile");}
    void update(PlayerState s,boolean loaded){
        if(attempt!=s.attempt){
            attempt=s.attempt;
            high=limited=false;
            frameRate(0);
            next=0;
        }
        if(!loaded || s.audioOnly || s.idle || s.eofReached || surface==null){
            monitor.stop();
            frameRate(0);
            next=0;
            return;
        }
        long now=SystemClock.elapsedRealtime();
        if(now<next && s.event!=25){monitor.update(s,surface,high);return;}
        monitor.update(s,surface,high);
        double fps=number("container-fps");
        if(fps<=0)fps=number("current-tracks/video/demux-fps");
        if(fps<=0)fps=number("estimated-vf-fps");
        if(fps>=1 && fps<=240)frameRate((float)fps);
        if(power!=null && Build.VERSION.SDK_INT>=29 && power.getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_LIGHT)
            coolUntil=now+3000;
        boolean saving=now<coolUntil || (power!=null && power.isPowerSaveMode());
        filters(!limited && !saving && Prefs.highVideo(context));
        next=now+1000;
    }

    private static final int[] REASONS={R.string.decoder_auto,R.string.decoder_missing,R.string.decoder_unsupported,
        R.string.decoder_previous,R.string.decoder_open,R.string.decoder_picture,R.string.decoder_drops,R.string.decoder_unknown};
    String info(){
        String fmt=get("video-params/pixelformat");
        String hw=get("video-params/hw-pixelformat");
        String transfer=get("video-params/gamma");
        int format=surface!=null && surface.isValid()?mpv.surfaceFormat(surface):0;
        String bits;
        switch(format){
            case 1:case 2:case 3:bits=context.getString(R.string.format_8);break;
            case 4:bits="RGB 565";break;
            case 22:bits=context.getString(R.string.format_float);break;
            case 43:bits=context.getString(R.string.format_10);break;
            default:bits=context.getString(R.string.unknown);
        }
        String decoder=get("hwdec-current");
        if("mediacodec".equals(decoder))bits=context.getString(R.string.format_8);
        String path=decoder.isEmpty()?context.getString(R.string.unknown):decoder.equals("no")?
                context.getString(R.string.decoder_sw):context.getString(R.string.decoder_hw)+" ("+decoder+")";
        String reason=context.getString(REASONS[mpv.decoderReason()],get("video-format").toUpperCase(java.util.Locale.ROOT));
        return "\n\n"+context.getString(R.string.video_info,get("video-format"),profile(),
                path+"\n"+reason,
                (fmt.isEmpty()?context.getString(R.string.unknown):fmt)+(hw.isEmpty()?"":" · "+hw),bits,high?context.getString(R.string.quality_high):context.getString(R.string.quality_default))
                +(("pq".equals(transfer)||"hlg".equals(transfer))?"\n"+context.getString(R.string.tone_map):"");
    }
}
