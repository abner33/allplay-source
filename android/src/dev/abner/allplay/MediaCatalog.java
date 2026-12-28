package dev.abner.allplay;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import java.util.*;
import java.util.concurrent.*;
import static dev.abner.allplay.LibraryRules.*;

final class MediaCatalog {
    static final ExecutorService IO = Executors.newFixedThreadPool(3);
    static final ExecutorService NEIGHBORS = Executors.newFixedThreadPool(2);
    static final ExecutorService FILTER = Executors.newSingleThreadExecutor();
    private final Context app;
    private final ContentResolver resolver;
    private final CancellationSignal signal;
    private static final String[] DOC = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    private static final boolean MODERN = Build.VERSION.SDK_INT >= 29;
    private static final String[] MEDIA = {"_id","_display_name","mime_type","_size","date_modified",
            "duration", MODERN ? "relative_path" : "_data", MODERN ? "volume_name" : "media_type"};

    MediaCatalog(Context context, CancellationSignal signal) {
        this.app = context.getApplicationContext();
        this.resolver = app.getContentResolver();
        this.signal = signal;
    }

    private Cursor query(Uri collection, String[] fields, String where, String... args) {
        signal.throwIfCanceled();
        Cursor c = resolver.query(collection, fields, where, args.length == 0 ? null : args, null, signal);
        if (c == null) throw new IllegalStateException("No provider cursor");
        return c;
    }

    static int[] ordered(List<MediaItem> rows) {
        String[] names = new String[rows.size()];
        for (int i=0; i<names.length; i++) names[i] = rows.get(i).name;
        return NativeCore.naturalOrder(names);
    }

    static List<MediaItem> sort(List<MediaItem> rows, int by, boolean descending) {
        List<MediaItem> sorted = new ArrayList<>(rows.size());
        for (int i : ordered(rows)) sorted.add(rows.get(i));
        if (by == 1) sorted.sort(Comparator.comparingLong(v -> v.modified));
        if (by == 2) sorted.sort(Comparator.comparingDouble(v -> v.duration));
        if (by == 3) sorted.sort(Comparator.comparingLong(v -> v.size));
        if (descending) Collections.reverse(sorted);
        return sorted;
    }

    static Uri collection(String volume, int kind) {
        if (kind == MOVIE) return MediaStore.Video.Media.getContentUri(volume);
        if (kind == AUDIO) return MediaStore.Audio.Media.getContentUri(volume);
        return MediaStore.Files.getContentUri(volume);
    }

    private MediaItem row(Cursor c) {
        String name = c.getString(1);
        String mime = c.isNull(2) ? "" : c.getString(2);
        int type = kind(name, mime);
        String path = c.isNull(6) ? "" : c.getString(6);
        if (!MODERN) path = path.substring(0, path.lastIndexOf('/')+1);
        String volume = MODERN && !c.isNull(7) ? c.getString(7) : "external";
        Uri uri = ContentUris.withAppendedId(collection(volume, type), c.getLong(0));
        return new MediaItem(uri.toString(), name, mime, path, type, c.getLong(3),
                c.getLong(4)*1000, c.getLong(5)/1000.);
    }

    List<MediaItem> media(int type) {
        ArrayList<MediaItem> out = new ArrayList<>();
        String[] fields=MEDIA;
        Map<String,String> versions=new HashMap<>();
        if(Build.VERSION.SDK_INT>=30){
            fields=Arrays.copyOf(MEDIA,MEDIA.length+1);
            fields[MEDIA.length]="generation_modified";
            for(String volume:MediaStore.getExternalVolumeNames(app)){
                try{versions.put(volume,MediaStore.getVersion(app,volume));}
                catch(RuntimeException ignored){}
            }
        }
        try (Cursor c = query(collection("external", type), fields, null)) {
            while (c.moveToNext()) {
                signal.throwIfCanceled();
                if (!c.isNull(1)) {
                    MediaItem m = row(c);
                    if(fields!=MEDIA && !c.isNull(MEDIA.length)){
                        m.volumeVersion=versions.get(c.getString(7));
                        m.generation=c.getLong(MEDIA.length);
                    }
                    if (m.kind == type) out.add(m);
                }
            }
        }
        return out;
    }

    // Run only after dispatching the original URI. Never substitute a resolved URI for it.
    private static final String STORAGE="com.android.externalstorage.documents";
    MediaItem resolve(Uri original) {
        String path=null;
        if("file".equals(original.getScheme()))path=original.getPath();
        if(STORAGE.equals(original.getAuthority()) && DocumentsContract.isDocumentUri(app,original))
            path=DocumentsContract.getDocumentId(original);
        if(path!=null){
            int start=path.indexOf(':')+1, end=Math.max(start,path.lastIndexOf('/')+1);
            String name=path.substring(end);
            String id=directoryId(start==0?null:path.substring(0,start-1),path.substring(start,end));
            if(id!=null){
                Uri folder=DocumentsContract.buildDocumentUri(STORAGE,id);
                return new MediaItem(original.toString(),name,"",folder.toString(),kind(name,""),-1,0,0);
            }
        }
        if (!"content".equals(original.getScheme())) return null;
        Uri uri = original;
        if (!directMedia(uri.getAuthority(), uri.getPath())) {
            if (!DocumentsContract.isDocumentUri(app, uri)) return null;
            if (Build.VERSION.SDK_INT < 29) return null;
            uri = MediaStore.getMediaUri(app, uri);
            if (uri == null || !directMedia(uri.getAuthority(),uri.getPath())) return null;
        }
        try (Cursor c = query(uri, MEDIA, null)) {
            return c.moveToFirst() && !c.isNull(1) ? row(c) : null;
        }
    }

    MediaItem describe(Uri uri, String parent) {
        try (Cursor c = query(uri,new String[]{"_display_name","_size"},null)) {
            if (!c.moveToFirst() || c.isNull(0)) return null;
            String name=c.getString(0);
            return new MediaItem(uri.toString(),name,"",parent,kind(name,""),
                    c.isNull(1)?-1:c.getLong(1),0,0);
        }
    }

    private static String treeKey(Uri uri) {
        return DocumentsContract.buildTreeDocumentUri(uri.getAuthority(),
                DocumentsContract.getTreeDocumentId(uri)).toString();
    }
    static Set<String> roots(Context app) {
        return new HashSet<>(app.getSharedPreferences("library",0).getStringSet("roots", Collections.emptySet()));
    }
    static synchronized void register(Context app, Uri tree, String remove) {
        Set<String> keep = roots(app);
        if (tree != null) {
            String id = DocumentsContract.getTreeDocumentId(tree);
            if (restricted(id)) throw new IllegalArgumentException();
            ResumeStore.take(app,tree);
            keep.add(tree.toString());
        }
        if (remove != null && !remove.equals(String.valueOf(tree))) keep.remove(remove);
        app.getSharedPreferences("library",0).edit().putStringSet("roots",keep).commit();
        ResumeStore.prune(app);
    }
    static Uri document(Uri uri) {
        return DocumentsContract.isTreeUri(uri) && uri.getPathSegments().size()==2
                ? DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri)) : uri;
    }
    static String grant(String address) {
        Uri uri = Uri.parse(address);
        return DocumentsContract.isTreeUri(uri) ? treeKey(uri) : address;
    }

    List<MediaItem> folders() {
        ArrayList<MediaItem> out = new ArrayList<>();
        for (String url : roots(app)) {
            Uri tree = Uri.parse(url);
            String name = DocumentsContract.getTreeDocumentId(tree);
            boolean ok = false;
            try (Cursor c = query(document(tree), DOC, null)) {
                if (c.moveToFirst()) { name = c.getString(1); ok = true; }
            } catch (RuntimeException e) { signal.throwIfCanceled(); }
            out.add(new MediaItem(url,name,"","",DIRECTORY,ok ? 0 : -1,0,0));
        }
        return out;
    }

    List<MediaItem> children(Uri parent) {
        Uri directory = document(parent);
        Uri list = DocumentsContract.buildChildDocumentsUriUsingTree(parent,
                DocumentsContract.getDocumentId(directory));
        List<MediaItem> out = new ArrayList<>();
        try (Cursor c = query(list,DOC,null)) {
            while (c.moveToNext()) {
                signal.throwIfCanceled();
                if (c.isNull(0) || c.isNull(1)) continue;
                String name = c.getString(1), mime = c.isNull(2) ? "" : c.getString(2);
                int type = Document.MIME_TYPE_DIR.equals(mime) ? DIRECTORY : kind(name,mime);
                if (type == UNKNOWN) continue;
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(parent,c.getString(0));
                out.add(new MediaItem(uri.toString(),name,mime,parent.toString(),type,
                        c.isNull(3) ? -1 : c.getLong(3),c.getLong(4),0));
            }
        }
        return out;
    }

    String pickedSubtitleKey(Uri uri,String name){
        if("media".equals(uri.getAuthority()) || "com.android.providers.media.documents".equals(uri.getAuthority())){
            try{
                MediaItem row=resolve(uri);
                if(row!=null && row.name.equals(name))return subtitleKey(row);
            }catch(RuntimeException ignored){}
        }
        return subtitleKey(new MediaItem(uri.toString(),name,"","",SUBTITLE,-1,0,0));
    }
    static String subtitleKey(MediaItem file){
        Uri uri=Uri.parse(file.url);
        String id=null;
        if(STORAGE.equals(uri.getAuthority()) && uri.getPathSegments().contains("document")){
            String path=DocumentsContract.getDocumentId(uri);
            int colon=path.indexOf(':'),end=path.lastIndexOf('/');
            if(colon>0 && end>colon && path.substring(end+1).equals(file.name))
                id=directoryId(path.substring(0,colon),path.substring(colon+1,end));
        }else if("media".equals(uri.getAuthority()) && !file.folder.isEmpty() && !uri.getPathSegments().isEmpty())
            id=directoryId(uri.getPathSegments().get(0),file.folder);
        return id==null?file.url:id+"/"+file.name;
    }

    static final class Folder {
        final List<MediaItem> peers = new ArrayList<>(), subs = new ArrayList<>();
        final List<String> dirs = new ArrayList<>();
        int selected = -1;
        Uri initial;
        boolean granted,blocked;
        void collect(List<MediaItem> rows, String dir, MediaItem selectedItem) {
            for (MediaItem m : rows) {
                if (m.kind==SUBTITLE) { subs.add(m); dirs.add(dir); }
                else if (dir.isEmpty() && m.kind==selectedItem.kind) peers.add(m);
            }
        }
        NativeCore.SubtitleMatch[] matches(String video,String preferred) {
            int n = subs.size();
            if (n == 0) return new NativeCore.SubtitleMatch[0];
            long[] ids = new long[n], sizes = new long[n];
            String[] names = new String[n], mimes = new String[n];
            for (int i=0; i<n; i++) {
                MediaItem m = subs.get(i);
                ids[i]=i; sizes[i]=m.size; names[i]=m.name; mimes[i]=m.mime;
            }
            return NativeCore.matchSubtitles(video, peers.size(), ids,names,dirs.toArray(new String[0]),
                    sizes,mimes,new String[]{preferred,"ko","en"});
        }
    }

    private List<MediaItem> files(String volume,String dir,boolean subdirs) {
        String where = MODERN ? "relative_path = ?" : "_data LIKE ?";
        String value = MODERN ? dir : dir+"%";
        if (subdirs) { where=MODERN ? "relative_path LIKE ?" : "_data LIKE ?"; value=dir+"sub%"; }
        List<MediaItem> rows = new ArrayList<>();
        try (Cursor c = query(collection(volume,UNKNOWN), MEDIA,where,value)) {
            while(c.moveToNext()) {
                signal.throwIfCanceled();
                if (c.isNull(1)) continue;
                MediaItem m=row(c);
                if (subdirs ? m.kind==SUBTITLE && m.folder.startsWith(dir) : dir.equals(m.folder)) rows.add(m);
            }
        }
        return rows;
    }

    private Uri grantedFolder(String id){
        if(id==null || restricted(id))return null;
        Uri best=null;
        int length=-1;
        for(String address:roots(app)){
            Uri tree=Uri.parse(address);
            if(!STORAGE.equals(tree.getAuthority()))continue;
            String prefix=DocumentsContract.getTreeDocumentId(tree);
            if(prefix.length()>length && under(prefix,id)){
                best=DocumentsContract.buildDocumentUriUsingTree(tree,prefix+id.substring(prefix.length()));
                length=prefix.length();
            }
        }
        return best;
    }

    Folder siblings(MediaItem chosen) {
        Folder result=new Folder();
        if(chosen.kind!=MOVIE && chosen.kind!=AUDIO)return result;
        Uri parent=chosen.folder.startsWith("content://")?Uri.parse(chosen.folder):null;
        boolean media=parent==null && "media".equals(Uri.parse(chosen.url).getAuthority());
        String volume=media?Uri.parse(chosen.url).getPathSegments().get(0):null;
        String id=parent!=null && STORAGE.equals(parent.getAuthority())
                ?DocumentsContract.getDocumentId(document(parent)):directoryId(volume,chosen.folder);
        result.blocked=restricted(id);
        if(result.blocked)return result;
        result.initial=id==null?parent:DocumentsContract.buildDocumentUri(STORAGE,id);
        Uri root=parent!=null && DocumentsContract.isTreeUri(parent) && roots(app).contains(treeKey(parent))
                ?parent:grantedFolder(id);
        if(root!=null)try {
            List<MediaItem> rows=children(root);
            result.granted=true;
            result.collect(rows,"",chosen);
            if (chosen.kind==MOVIE) for (MediaItem sub : rows) {
                if (sub.kind!=DIRECTORY || !sub.name.matches("(?i)subs|subtitles")) continue;
                try {
                    List<MediaItem> nested = children(Uri.parse(sub.url));
                    result.collect(nested,sub.name,chosen);
                    for (MediaItem stem : nested) {
                        if (stem.kind==DIRECTORY && chosen.name.lastIndexOf('.')>0 &&
                                stem.name.equalsIgnoreCase(chosen.name.substring(0,chosen.name.lastIndexOf('.'))))
                            result.collect(children(Uri.parse(stem.url)),sub.name+"/"+stem.name,chosen);
                    }
                } catch (RuntimeException e) { signal.throwIfCanceled(); }
            }
        }catch(RuntimeException e){signal.throwIfCanceled();}
        // A readable tree lists the whole directory, including SRT/SMI.
        // Use one subtitle source so the same file cannot be offered twice.
        if(media && !chosen.folder.isEmpty() && !result.granted)try{
            result.collect(files(volume,chosen.folder,false),"",chosen);
            if(chosen.kind==MOVIE)for(MediaItem sub:files(volume,chosen.folder,true)){
                result.subs.add(sub);
                result.dirs.add(sub.folder.substring(chosen.folder.length()));
            }
        }catch(RuntimeException e){signal.throwIfCanceled();}
        for(int i=0;i<result.peers.size();i++)
            if(result.peers.get(i).url.equals(chosen.url) ||
                    (result.granted && result.peers.get(i).name.equals(chosen.name)))result.selected=i;
        return result;
    }
}
