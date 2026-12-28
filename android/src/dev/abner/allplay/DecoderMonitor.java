package dev.abner.allplay;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;
import static android.media.MediaCodecInfo.CodecProfileLevel.*;

/** Android supplies device facts and visibility. The core owns the route and all thresholds. */
final class DecoderMonitor {
    private static CompletableFuture<String> table;
    private static synchronized CompletableFuture<String> capabilities(){
        if(table==null || "?".equals(table.getNow(null)))table=CompletableFuture.supplyAsync(DecoderMonitor::read);
        return table;
    }
    private volatile boolean retry;
    private final Handler main=new Handler(android.os.Looper.getMainLooper());
    private final SharedPreferences cache;
    private final NativeCore mpv;
    private final PowerManager power;
    private final IntConsumer result;
    private volatile int generation;
    private volatile boolean high;
    private boolean active;
    private long attempt,entry;
    private Surface surface;

    DecoderMonitor(Context context,NativeCore mpv,IntConsumer result){
        this.mpv=mpv;
        this.result=result;
        power=context.getSystemService(PowerManager.class);
        cache=context.getSharedPreferences("decoder_failures",0);
        mpv.decoderTask(()->{
            try {
                String version=Build.FINGERPRINT+"/"+Build.VERSION.SDK_INT+"/"+
                    context.getPackageManager().getPackageInfo(context.getPackageName(),0).versionCode;
                if(!version.equals(cache.getString("version","")))cache.edit().clear().putString("version",version).apply();
                configure();
            }catch(Exception e){android.util.Log.w("allplay","codec list: "+e.getClass().getSimpleName());}
        });
    }
    private void configure(){
        retry=false;
        capabilities().thenAccept(rows->mpv.decoderTask(()->{
            retry=rows.equals("?");
            mpv.configureDecoders(rows,cache.getString("failures",""));
        }));
    }
    private static boolean hardware(MediaCodecInfo info){
        if(Build.VERSION.SDK_INT>=29)return info.isHardwareAccelerated()&&!info.isSoftwareOnly();
        String name=info.getName().toLowerCase(Locale.ROOT);
        return !name.startsWith("omx.google.")&&!name.startsWith("omx.ffmpeg.")&&!name.startsWith("c2.android.")
                && !name.startsWith("c2.google.")&&!name.contains(".sw.")&&!name.startsWith("omx.sec.avc.sw.");
    }
    private static String codec(String mime){
        switch(mime){
            case "video/avc":return "h264";
            case "video/hevc":return "hevc";
            case "video/x-vnd.on2.vp9":return "vp9";
            case "video/av01":return "av1";
            case "video/x-vnd.on2.vp8":return "vp8";
            case "video/mp4v-es":return "mpeg4";
            case "video/mpeg2":return "mpeg2video";
            default:return null;
        }
    }
    private static boolean ten(String codec,int profile){
        switch(codec){
            case "hevc":return profile==HEVCProfileMain10||profile==HEVCProfileMain10HDR10||profile==HEVCProfileMain10HDR10Plus;
            case "vp9":return (profile & (VP9Profile2|VP9Profile3|VP9Profile2HDR|VP9Profile3HDR|VP9Profile2HDR10Plus|VP9Profile3HDR10Plus))!=0;
            case "av1":return profile==AV1ProfileMain10||profile==AV1ProfileMain10HDR10||profile==AV1ProfileMain10HDR10Plus;
            case "h264":return profile==AVCProfileHigh10;
            default:return false;
        }
    }
    private static String read(){
        StringBuilder rows=new StringBuilder();
        try{
            for(MediaCodecInfo info:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                if(info.isEncoder()||!hardware(info))continue;
                for(String mime:info.getSupportedTypes()){
                    String name=codec(mime);
                    if(name==null)continue;
                    int w=0,h=0,bits=-1;
                    try{
                        MediaCodecInfo.CodecCapabilities caps=info.getCapabilitiesForType(mime);
                        for(MediaCodecInfo.CodecProfileLevel p:caps.profileLevels)
                            bits=ten(name,p.profile)?1:Math.max(0,bits);
                        MediaCodecInfo.VideoCapabilities video=caps.getVideoCapabilities();
                        w=video.getSupportedWidths().getUpper();
                        h=video.getSupportedHeights().getUpper();
                    }catch(RuntimeException ignored){}
                    rows.append(name+" "+w+" "+h+" "+bits+"\n");
                }
            }
        }catch(RuntimeException e){return "?";}
        return rows.toString();
    }

    void stop(){
        generation++;
        active=false;
    }
    void update(PlayerState s,Surface window,boolean quality){
        if(retry && s.attempt!=attempt)configure();
        high=quality;
        if(s.paused||s.pausedForCache||!window.isValid()){stop();return;}
        if(active&&s.attempt==attempt&&window==surface&&s.event!=21)return;
        stop();
        surface=window;
        attempt=s.attempt;
        entry=s.entry;
        active=true;
        int id=generation;
        long a=attempt,e=entry;
        mpv.decoderTask(()->poll(id,a,e,window,0));
    }
    // The first picture can block main-thread metadata reads. Sample on the
    // ordered worker's own clock, without waiting for the UI between samples.
    private void poll(int id,long a,long e,Surface window,long previous){
        if(generation!=id || a!=mpv.latestAttempt)return;
        if(!window.isValid()||!power.isInteractive()){
            main.post(()->{if(id==generation)stop();});
            return;
        }
        long start=SystemClock.elapsedRealtime();
        int status=mpv.checkVideo(a,e,start,high,previous==0);
        long elapsed=SystemClock.elapsedRealtime()-start;
        if(NativeCore.DIAGNOSTICS)android.util.Log.i("allplay","video sample t="+start+" interval="+(previous==0?0:start-previous)+" cost="+elapsed);
        if((status&4)!=0)cache.edit().putString("failures",mpv.decoderCache()).apply();
        if((status&3)!=0)main.post(()->{if(id==generation)result.accept(status&3);});
        if((status&2)==0 && id==generation)
            mpv.scheduleDecoder(()->poll(id,a,e,window,start),Math.max(50,500-elapsed));
    }
}
