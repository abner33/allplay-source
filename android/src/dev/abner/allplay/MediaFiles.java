package dev.abner.allplay;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.system.*;
import java.io.*;
import java.util.*;
import org.json.*;
import static dev.abner.allplay.LibraryRules.*;
import static dev.abner.allplay.TrashPolicy.*;

/** API 30+. All provider and file calls run on the storage worker. */
final class MediaFiles implements TrashPolicy.Check {
    static { System.loadLibrary("allplay_core"); }
    private static native int[] candidates(long[] sizes);
    private static native long edges(int fd,long size);
    private static native boolean equal(int a,int b,long size,CancellationSignal cancel);

    private static final String[] COLUMNS={"volume_name","_id","_display_name","relative_path",
        "media_type","_size","generation_modified","is_pending","is_trashed","date_expires","mime_type"};
    private final Context app;
    private final ContentResolver resolver;
    private final CancellationSignal signal;
    final TrashJournal journal;

    MediaFiles(Context app,CancellationSignal signal){
        this.app=app;
        this.signal=signal;
        resolver=app.getContentResolver();
        journal=new TrashJournal(app);
    }
    static Uri uri(Row row){
        return ContentUris.withAppendedId(MediaCatalog.collection(row.volume,row.kind),row.id);
    }
    private Cursor query(Uri address,boolean scan){
        Bundle args=new Bundle();
        args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,scan?MediaStore.MATCH_EXCLUDE:MediaStore.MATCH_INCLUDE);
        args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_EXCLUDE);
        if(scan)args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,"media_type IN (2,3) AND _size>0");
        Cursor c=resolver.query(address,COLUMNS,args,signal);
        if(c==null)throw new IllegalStateException();
        return c;
    }
    private Row row(Cursor c,String volume,String version){
        for(int i=0;i<9;i++)if(c.isNull(i))return null;
        if(!volume.equals(c.getString(0)) || c.getLong(1)<=0 || c.getLong(5)<=0 || c.getInt(7)!=0)return null;
        int kind=c.getInt(4)==2?AUDIO:c.getInt(4)==3?MOVIE:UNKNOWN;
        if(c.getInt(8)!=0 && c.getInt(8)!=1)return null;
        boolean trashed=c.getInt(8)==1;
        String name=c.getString(2);
        if(kind==UNKNOWN || (!trashed && (name.isEmpty() || c.isNull(10) ||
                LibraryRules.kind(name,c.getString(10))!=kind)))return null;
        return new Row(volume,version,c.getLong(1),name,c.getString(3),kind,c.getLong(5),
                c.getLong(6),trashed,c.getLong(9));
    }
    private Row lookup(Uri address){
        if(address==null || !"content".equals(address.getScheme()) || !directMedia(address.getAuthority(),address.getPath())
            || address.getQuery()!=null || address.getFragment()!=null)return null;
        String volume=address.getPathSegments().get(0);
        long id=ContentUris.parseId(address);
        Uri single=ContentUris.withAppendedId(MediaStore.Files.getContentUri(volume),id);
        try(Cursor c=query(single,false)){
            if(!c.moveToFirst() || c.getCount()!=1 || c.getLong(1)!=id)return null;
            String actual=c.getString(0);
            if(actual==null || !MediaStore.getExternalVolumeNames(app).contains(actual)
                || (!"external".equals(volume)&&!volume.equals(actual)))return null;
            Row r=row(c,actual,MediaStore.getVersion(app,actual));
            if(r==null)throw new IllegalStateException();
            Uri typed=ContentUris.withAppendedId(MediaCatalog.collection(volume,r.kind),id);
            return address.equals(single)||address.equals(typed)?r:null;
        }
    }
    Row current(Row old){
        try{return lookup(uri(old));}
        catch(RuntimeException e){signal.throwIfCanceled();return null;}
    }
    public boolean unchanged(Row r){
        Row now=current(r);
        if(r.trashed)return r.matches(now)&&now.trashed&&now.version.equals(r.version);
        if(!r.same(now))return false;
        if(r.stat.isEmpty())return true;
        try(ParcelFileDescriptor f=resolver.openFileDescriptor(uri(r),"r",signal)){
            return r.stat.equals(stamp(f,r.size));
        }catch(Exception e){signal.throwIfCanceled();return false;}
    }
    private static String stamp(ParcelFileDescriptor fd,long size)throws Exception{
        StructStat st=Os.fstat(fd.getFileDescriptor());
        if(st.st_size!=size || st.st_ino==0 || !OsConstants.S_ISREG(st.st_mode))throw new IOException();
        return st.st_dev+":"+st.st_ino+":"+size+":"+st.st_mtim.tv_sec+":"+st.st_mtim.tv_nsec;
    }

    private String inode(Uri uri,long size)throws Exception{
        try(ParcelFileDescriptor f=resolver.openFileDescriptor(uri,"r",signal)){
            return inode(f,size);
        }
    }
    private static String inode(ParcelFileDescriptor f,long size)throws Exception{
        StructStat st=Os.fstat(f.getFileDescriptor());
        if(st.st_size!=size || st.st_ino==0 || !OsConstants.S_ISREG(st.st_mode))throw new IOException();
        return st.st_dev+":"+st.st_ino;
    }
    Row resolve(Uri original){
        try{
            boolean document="com.android.externalstorage.documents".equals(original.getAuthority())
                || "com.android.providers.media.documents".equals(original.getAuthority());
            if(!"content".equals(original.getScheme()))return null;
            Row r=lookup(document?MediaStore.getMediaUri(app,original):original);
            if(r==null || r.trashed)return null;
            if(!original.equals(uri(r)) && !inode(original,r.size).equals(inode(uri(r),r.size)))return null;
            return r;
        }catch(Exception e){signal.throwIfCanceled();return null;}
    }
    Row capture(MediaItem m,boolean fromMedia){
        Row r=resolve(Uri.parse(m.url));
        if(r==null || r.kind!=m.kind || !r.name.equals(m.name) || r.size!=m.size)return null;
        if(fromMedia && (m.generation!=r.generation || !r.version.equals(m.volumeVersion) || !r.folder.equals(m.folder)))return null;
        return r;
    }
    List<Group> selection(List<Row> rows){
        Set<String> seen=new HashSet<>();
        List<Group> result=new ArrayList<>();
        for(Row r:rows){
            signal.throwIfCanceled();
            if(seen.add(r.key)&&unchanged(r))result.add(new Group(null,Collections.singletonList(r)));
        }
        return result;
    }
    public boolean equal(Row a,Row b){
        if(a.size!=b.size || a.key.equals(b.key) || !unchanged(a) || !unchanged(b))return false;
        try(ParcelFileDescriptor left=resolver.openFileDescriptor(uri(a),"r",signal);
            ParcelFileDescriptor right=resolver.openFileDescriptor(uri(b),"r",signal)){
            String first=stamp(left,a.size),second=stamp(right,b.size);
            return !inode(left,a.size).equals(inode(right,b.size))
                    && first.equals(a.stat) && second.equals(b.stat)
                    && equal(left.getFd(),right.getFd(),a.size,signal)
                    && first.equals(stamp(left,a.size)) && second.equals(stamp(right,b.size))
                    && unchanged(a) && unchanged(b);
        }catch(Exception e){signal.throwIfCanceled();return false;}
    }
    List<List<Row>> duplicates(){
        List<Row> rows=new ArrayList<>();
        Set<String> keys=new HashSet<>();
        for(String volume:MediaStore.getExternalVolumeNames(app)){
            signal.throwIfCanceled();
            String version=MediaStore.getVersion(app,volume);
            try(Cursor c=query(MediaStore.Files.getContentUri(volume),true)){
                while(c.moveToNext()){
                    signal.throwIfCanceled();
                    Row r=row(c,volume,version);
                    if(r!=null && !r.trashed && keys.add(r.key))rows.add(r);
                }
            }
        }
        return compare(rows);
    }
    List<List<Row>> compare(List<Row> rows){
        Set<String> files=new HashSet<>();
        long[] sizes=new long[rows.size()];
        for(int i=0;i<sizes.length;i++)sizes[i]=rows.get(i).size;
        Map<String,List<List<Row>>> buckets=new LinkedHashMap<>();
        for(int i:candidates(sizes)){
            signal.throwIfCanceled();
            Row r=rows.get(i);
            long hash;
            try(ParcelFileDescriptor f=resolver.openFileDescriptor(uri(r),"r",signal)){
                if(!files.add(inode(f,r.size)))continue;
                r=r.stamp(stamp(f,r.size));
                hash=edges(f.getFd(),r.size);
            }catch(Exception e){signal.throwIfCanceled();continue;}
            List<List<Row>> bucket=buckets.computeIfAbsent(r.size+"/"+hash,k->new ArrayList<>());
            List<Row> group=null;
            for(List<Row> set:bucket)if(equal(r,set.get(0))){group=set;break;}
            if(group==null){group=new ArrayList<>();bucket.add(group);}
            group.add(r);
        }
        List<List<Row>> groups=new ArrayList<>();
        for(List<List<Row>> bucket:buckets.values())for(List<Row> g:bucket)if(g.size()>1)groups.add(g);
        return groups;
    }

    // Return null only for confirmed absence or a file outside the trash.
    Row recover(Row old){
        try{
            if(!MediaStore.getExternalVolumeNames(app).contains(old.volume))return old.uncertain();
            String version=MediaStore.getVersion(app,old.volume);
            if(!old.version.equals(version)){
                Bundle args=new Bundle();
                args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,MediaStore.MATCH_ONLY);
                args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,"_size=?");
                args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,new String[]{Long.toString(old.size)});
                Uri volume=MediaStore.Files.getContentUri(old.volume);
                List<Row> candidates=new ArrayList<>();
                try(Cursor c=resolver.query(volume,COLUMNS,args,signal)){
                    if(c==null)return old.uncertain();
                    while(c.moveToNext()){
                        signal.throwIfCanceled();
                        Row r=row(c,old.volume,version);
                        if(r!=null)candidates.add(r);
                    }
                }
                return old.reconnect(candidates);
            }
            Row now=lookup(ContentUris.withAppendedId(MediaStore.Files.getContentUri(old.volume),old.id));
            if(now==null || !now.trashed)return canRead(old.kind)?null:old.uncertain();
            return old.matches(now)?now.original(old):old.uncertain();
        }catch(RuntimeException e){signal.throwIfCanceled();return old.uncertain();}
    }
    List<Row> trash() throws JSONException {return journal.list(this,false);}
    boolean canRead(int kind){
        String permission=Build.VERSION.SDK_INT<33?"android.permission.READ_EXTERNAL_STORAGE":
            kind==MOVIE?"android.permission.READ_MEDIA_VIDEO":"android.permission.READ_MEDIA_AUDIO";
        return app.checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    static final class Result {
        final List<Row> done=new ArrayList<>();
        int remaining,unknown;
        boolean lost;
        final List<String> changedPaths=new ArrayList<>();
    }
    Result result(TrashPolicy request){
        Result result=new Result();
        for(Row r:request.targets){
            Row now=current(r);
            if(!r.matches(now)){result.unknown++;continue;}
            if(now.trashed!=request.move){result.remaining++;continue;}
            result.done.add(now.trashed?now.original(r):now);
            if(!now.trashed && !r.folder.equals(now.folder))result.changedPaths.add(now.folder+now.name);
        }
        for(Group g:request.groups)if(g.keep!=null && !unchanged(g.keep))result.lost=true;
        return result;
    }
    boolean inTrash(Uri source){
        signal.throwIfCanceled();
        if(!"content".equals(source.getScheme()))return false;
        try{
            if(!"media".equals(source.getAuthority()))source=MediaStore.getMediaUri(app,source);
            Row now=lookup(source);
            return now!=null && now.trashed;
        }catch(RuntimeException ignored){signal.throwIfCanceled();return false;}
    }
    boolean affected(Uri source,List<Row> moved){
        try{
            if(!"media".equals(source.getAuthority()))source=MediaStore.getMediaUri(app,source);
            Row now=lookup(source);
            return now!=null && now.trashed && moved.stream().anyMatch(now::matches);
        }catch(RuntimeException ignored){return false;}
    }
}
