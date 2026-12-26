package dev.abner.allplay;

import android.content.Context;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class AlbumArt {
    private static final ThreadPoolExecutor workers=new ThreadPoolExecutor(0,2,10,
            TimeUnit.SECONDS,new SynchronousQueue<>());
    private static final int SIDE=512;
    // One decode per attempt, shared by the scene and the background service.
    private CancellationSignal request;
    private Bitmap image;
    private long attempt=-1,retryAt;
    private int rejections;

    Bitmap forTrack(long id){return attempt==id?image:null;}
    void clear(){
        NativeCore.cancel(request);
        request=null;
        image=null;
        attempt=-1;
        rejections=0;
        retryAt=0;
    }
    void update(Context app,PlayerState s,boolean loaded,Runnable ready){
        if(s.attempt!=attempt || s.idle || !s.audioOnly || !loaded){
            if(attempt!=-1)clear();
        }
        if(!loaded || s.idle || !s.audioOnly || !s.hasCover || s.source==null || request!=null)return;
        if(rejections>=3 || SystemClock.elapsedRealtime()<retryAt)return;
        attempt=s.attempt;
        CancellationSignal token=request=new CancellationSignal();
        if(!load(app,s.source.uri,token,b->{
            if(request==token && attempt==s.attempt){
                image=b;
                ready.run();
            }else b.recycle();
        })){
            request=null;
            retryAt=SystemClock.elapsedRealtime()+500L*++rejections;
        }
    }
    // A blocked document provider must not delay the next title pattern.
    private static final ThreadPoolExecutor copies=new ThreadPoolExecutor(0,1,10,
            TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),new ThreadPoolExecutor.DiscardOldestPolicy());
    static void pixels(Bitmap image,Consumer<int[]> done){
        Handler main=new Handler(Looper.getMainLooper());
        copies.execute(()->{
            int[] pixels=new int[SIDE*SIDE];
            image.getPixels(pixels,0,SIDE,0,0,SIDE,SIDE);
            main.post(()->done.accept(pixels));
        });
    }
    static Bitmap pattern(String title){
        int hue=Math.floorMod(title.hashCode(),360);
        Bitmap b=Bitmap.createBitmap(SIDE,SIDE,Bitmap.Config.ARGB_8888);
        int dark=Color.HSVToColor(new float[]{hue,.74f,.28f});
        int light=Color.HSVToColor(new float[]{(hue+55)%360,.6f,.94f});
        Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new RadialGradient(332,196,76,dark,light,Shader.TileMode.MIRROR));
        new Canvas(b).drawPaint(p);
        return b;
    }
    static boolean load(Context app,Uri uri,CancellationSignal token,Consumer<Bitmap> done){
        Handler main=new Handler(Looper.getMainLooper());
        try{
            workers.execute(()->{
                try(ParcelFileDescriptor fd=app.getContentResolver().openFileDescriptor(uri,"r",token)){
                    if(fd==null || fd.getStatSize()<0 || token.isCanceled())return;
                    MediaMetadataRetriever reader=new MediaMetadataRetriever();
                    byte[] bytes;
                    try{
                        reader.setDataSource(fd.getFileDescriptor());
                        bytes=reader.getEmbeddedPicture();
                    }finally{reader.release();}
                    if(bytes==null || bytes.length>16*1024*1024 || token.isCanceled())return;
                    BitmapFactory.Options opt=new BitmapFactory.Options();
                    opt.inJustDecodeBounds=true;
                    BitmapFactory.decodeByteArray(bytes,0,bytes.length,opt);
                    if(opt.outWidth<=0||opt.outHeight<=0)return;
                    opt.inSampleSize=1;
                    while(Math.max(opt.outWidth,opt.outHeight)/opt.inSampleSize>SIDE*2)opt.inSampleSize*=2;
                    opt.inJustDecodeBounds=false;
                    Bitmap raw=BitmapFactory.decodeByteArray(bytes,0,bytes.length,opt);
                    if(raw==null)return;
                    try{
                        if(token.isCanceled())return;
                        Bitmap image=Bitmap.createBitmap(SIDE,SIDE,Bitmap.Config.ARGB_8888);
                        Canvas canvas=new Canvas(image);
                        canvas.drawColor(0xff101018);
                        float k=SIDE/(float)Math.max(raw.getWidth(),raw.getHeight());
                        float x=(SIDE-raw.getWidth()*k)/2,y=(SIDE-raw.getHeight()*k)/2;
                        canvas.drawBitmap(raw,null,new RectF(x,y,SIDE-x,SIDE-y),new Paint(Paint.FILTER_BITMAP_FLAG));
                        main.post(()->{if(!token.isCanceled())done.accept(image);else image.recycle();});
                    }finally{raw.recycle();}
                }catch(Exception ignored){/* Keep the title pattern. */}
            });
            return true;
        }catch(RejectedExecutionException busy){return false;}
    }
}
