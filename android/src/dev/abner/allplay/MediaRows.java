package dev.abner.allplay;

import android.content.*;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.util.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.abner.allplay.Ui.*;

final class MediaRows extends BaseAdapter {
    private final Context app;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(2,2,15,TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(12*1024*1024) {
        protected int sizeOf(String key,Bitmap image){return image.getAllocationByteCount();}
    };
    private final Set<Row> rows=new HashSet<>();
    private List<MediaItem> data=Collections.emptyList();
    private boolean active,musicOnly;

    private final java.util.function.Consumer<MediaItem> menu;
    MediaRows(GridView list,java.util.function.Consumer<MediaItem> menu) {
        this.menu=menu;
        app=list.getContext().getApplicationContext();
        list.setRecyclerListener(view->((Row)view.getTag()).cancel());
        workers.allowCoreThreadTimeOut(true);
    }
    void set(List<MediaItem> items,boolean music) {musicOnly=music;data=items;notifyDataSetChanged();}
    private Set<String> selection=Collections.emptySet();
    void selection(Set<String> items){selection=items;notifyDataSetChanged();}
    void active(boolean on) {
        active=on;
        if (!on) for (Row row:rows) row.cancel();
        else notifyDataSetChanged();
    }
    void close() {active(false);workers.shutdownNow();cache.evictAll();}
    public int getCount(){return data.size();}
    public MediaItem getItem(int i){return data.get(i);}
    public long getItemId(int i){return i;}

    private final class Row {
        final ImageView image;
        final ImageButton more;
        final TextView name,detail;
        final LinearLayout root;
        final ProgressBar progress;
        CancellationSignal signal;
        Runnable task;
        Row(Context c) {
            root=row(c);
            root.setTag(this);
            root.setPadding(dp(c,14),dp(c,10),dp(c,12),dp(c,10));
            image=new ImageView(c);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackground(round(c,PANEL,8));
            image.setClipToOutline(true);
            root.addView(image,dp(c,80),dp(c,56));
            LinearLayout words=column(c);
            words.setPadding(dp(c,14),0,0,0);
            flex(root,words);
            name=text(c,16,0xffedf3ff);
            name.setMaxLines(2);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            words.addView(name);
            detail=text(c,13,MUTED);
            detail.setSingleLine();
            words.addView(detail);
            progress=new ProgressBar(c,null,android.R.attr.progressBarStyleHorizontal);
            words.addView(progress,-1,dp(c,6));
            more=new ImageButton(c,null,android.R.attr.borderlessButtonStyle);
            more.setImageResource(R.drawable.ic_more);
            root.addView(more,dp(c,48),dp(c,48));
            root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            rows.add(this);
        }
        void cancel(){
            if (task!=null) workers.remove(task);
            NativeCore.cancel(signal);
            signal=null;task=null;
        }
        void bind(MediaItem item) {
            cancel();
            name.setText(item.name);
            boolean selecting=!selection.isEmpty(),checked=selection.contains(item.url);
            more.setImageResource(!selecting?R.drawable.ic_more:checked?
                    android.R.drawable.checkbox_on_background:android.R.drawable.checkbox_off_background);
            more.setSelected(checked);
            if(android.os.Build.VERSION.SDK_INT>=30)root.setStateDescription(!selecting?null:
                app.getString(checked?R.string.trash_selected:R.string.trash_unselected));
            more.setContentDescription(item.name+" · "+app.getString(selecting?R.string.trash_select:R.string.cd_more));
            more.setOnClickListener(v->menu.accept(item));
            boolean dir=item.kind==LibraryRules.DIRECTORY;
            String info=dir ? (item.size<0?app.getString(R.string.folder_inaccessible):app.getString(R.string.tab_folder))
                    : item.kind==LibraryRules.AUDIO?app.getString(R.string.tab_audio):app.getString(R.string.tab_video);
            if (!dir && item.size>=0) info=app.getString(R.string.lib_more,info,android.text.format.Formatter.formatShortFileSize(app,item.size));
            if (item.duration>0) info=app.getString(R.string.lib_more,info,item.position>0
                    ?app.getString(R.string.lib_progress,LibraryRules.time(item.position),LibraryRules.time(item.duration))
                    :LibraryRules.time(item.duration));
            detail.setText(item.needsPermission?app.getString(R.string.lib_repick):info);
            progress.setVisibility(item.position>0 && item.duration>0?View.VISIBLE:View.GONE);
            if (item.duration>0) progress.setProgress((int)(item.position*100/item.duration));
            image.setScaleType(ImageView.ScaleType.CENTER);
            image.setImageResource(dir?R.drawable.ic_folder:item.kind==LibraryRules.AUDIO?
                    android.R.drawable.ic_media_play:android.R.drawable.ic_menu_slideshow);
            if (!active || !item.url.startsWith("content://"))return;
            if(dir){
                if(item.size<0 || !item.folder.isEmpty())return;
                boolean only=musicOnly;
                CancellationSignal countToken=signal=new CancellationSignal();
                task=()->{
                    try{
                        int count=0;
                        for(MediaItem child:new MediaCatalog(app,countToken).children(Uri.parse(item.url)))
                            if(LibraryRules.visibleKind(child.kind,only))count++;
                        String result=app.getString(R.string.folder_count,count);
                        main.post(()->{if(active && signal==countToken)detail.setText(result);});
                    }catch(RuntimeException ignored){/* Leave the folder name visible. */}
                };
                workers.execute(task);
                return;
            }
            String key=item.url+"#"+item.modified;
            Bitmap hit=cache.get(key);
            if (hit!=null){show(hit);return;}
            CancellationSignal token=new CancellationSignal();
            signal=token;
            task=()->{
                try {
                    Uri uri=Uri.parse(item.url);
                    Bitmap b;
                    if (Build.VERSION.SDK_INT>=29) {
                        b=app.getContentResolver().loadThumbnail(uri,new Size(240,168),token);
                    } else if (DocumentsContract.isDocumentUri(app,uri)) {
                        b=DocumentsContract.getDocumentThumbnail(app.getContentResolver(),uri,new android.graphics.Point(240,168),token);
                    } else if (item.kind==LibraryRules.MOVIE && "media".equals(uri.getAuthority())) {
                        b=android.provider.MediaStore.Video.Thumbnails.getThumbnail(app.getContentResolver(),
                                ContentUris.parseId(uri),android.provider.MediaStore.Video.Thumbnails.MICRO_KIND,null);
                    } else return;
                    if (b!=null && !token.isCanceled()) main.post(()->{
                        if (signal==token && active) {cache.put(key,b);show(b);}
                    });
                } catch (Exception ignored) { /* keep type icon */ }
            };
            workers.execute(task);
        }
        void show(Bitmap b) {image.setScaleType(ImageView.ScaleType.CENTER_CROP);image.setImageBitmap(b);}
    }

    public View getView(int i,View recycled,ViewGroup parent) {
        Row row=recycled==null?new Row(parent.getContext()):(Row)recycled.getTag();
        row.image.setVisibility(((GridView)parent).getColumnWidth()<dp(parent.getContext(),256)?View.GONE:View.VISIBLE);
        row.bind(getItem(i));
        return row.root;
    }
}
