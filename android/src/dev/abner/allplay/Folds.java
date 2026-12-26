package dev.abner.allplay;

import android.app.Activity;
import android.graphics.Rect;
import java.util.function.Consumer;

/** Optional vendor API. Use the Activity/Java 8 listener common to vendor levels. */
final class Folds {
    private static final String BASE="androidx.window.extensions.";
    private Object component;
    private Consumer<Object> listener;
    private java.lang.reflect.Method remove;
    Rect hinge;
    void start(Activity owner,Runnable changed){
        try{
            Object ext=Class.forName(BASE+"WindowExtensionsProvider").getMethod("getWindowExtensions").invoke(null);
            component=Class.forName(BASE+"WindowExtensions").getMethod("getWindowLayoutComponent").invoke(ext);
            if(component==null)return;
            Class<?> layout=Class.forName(BASE+"layout.WindowLayoutComponent");
            remove=layout.getMethod("removeWindowLayoutInfoListener",Consumer.class);
            listener=new Consumer<Object>(){
                public void accept(Object info){
                    Rect bounds=read(info);
                    owner.runOnUiThread(()->{
                        if(listener==this && !java.util.Objects.equals(hinge,bounds)){
                            hinge=bounds;changed.run();
                        }
                    });
                }
            };
            layout.getMethod("addWindowLayoutInfoListener",Activity.class,Consumer.class).invoke(component,owner,listener);
        }catch(ReflectiveOperationException | RuntimeException | LinkageError ignored){stop();}
    }
    private Rect read(Object info){
        try{
            Class<?> feature=Class.forName(BASE+"layout.FoldingFeature");
            int half=feature.getField("STATE_HALF_OPENED").getInt(null);
            int hinge=feature.getField("TYPE_HINGE").getInt(null);
            Object features=Class.forName(BASE+"layout.WindowLayoutInfo").getMethod("getDisplayFeatures").invoke(info);
            for(Object f:(Iterable<?>)features){
                if(feature.isInstance(f) && ((int)feature.getMethod("getState").invoke(f)==half
                        || (int)feature.getMethod("getType").invoke(f)==hinge))
                    return new Rect((Rect)feature.getMethod("getBounds").invoke(f));
            }
        }catch(ReflectiveOperationException | RuntimeException | LinkageError ignored){}
        return null;
    }
    void stop(){
        Consumer<Object> old=listener;
        listener=null;
        hinge=null;
        if(old!=null)try{remove.invoke(component,old);}
        catch(ReflectiveOperationException | RuntimeException | LinkageError ignored){}
        component=null;
    }
}
