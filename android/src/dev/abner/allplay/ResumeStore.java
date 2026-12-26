package dev.abner.allplay;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.net.Uri;
import android.util.Log;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.DoubleConsumer;

// One FIFO for migration, restore, checkpoints, completion and the close barrier.
// Each queued write owns an immutable copy of the fields it needs.
final class ResumeStore extends SQLiteOpenHelper {
    private static final ExecutorService DB = Executors.newSingleThreadExecutor();
    private static ResumeStore instance;
    private final Context app;

    private ResumeStore(Context app) {
        super(app,"allplay.db",null,5);
        this.app=app;
    }

    private static SQLiteDatabase db(Context context) {
        if (instance == null) instance = new ResumeStore(context.getApplicationContext());
        return instance.getWritableDatabase();
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE history (key TEXT PRIMARY KEY, uri TEXT NOT NULL, title TEXT NOT NULL, " +
                "kind INTEGER, position REAL, duration REAL, played INTEGER, parent TEXT, bytes INTEGER, legacy_pending INTEGER NOT NULL DEFAULT 1)");
        createGrants(db);
        createRestarts(db);
        createDirectKeys(db);
    }
    private static void createDirectKeys(SQLiteDatabase db){
        db.execSQL("CREATE TABLE direct_keys (uri TEXT PRIMARY KEY NOT NULL, key TEXT NOT NULL)");
    }
    private static final String TRIM_RESTARTS="DELETE FROM restarts WHERE rowid IN (SELECT rowid FROM restarts ORDER BY requested DESC,rowid DESC LIMIT -1 OFFSET 200)";
    private static void createRestarts(SQLiteDatabase db){
        db.execSQL("CREATE TABLE restarts (key TEXT PRIMARY KEY NOT NULL, requested INTEGER NOT NULL)");
    }
    private static void createGrants(SQLiteDatabase db){
        db.execSQL("CREATE TABLE grants (uri TEXT PRIMARY KEY NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if(oldVersion<2)createGrants(db);
        if(oldVersion<3)db.execSQL("ALTER TABLE history ADD COLUMN legacy_pending INTEGER NOT NULL DEFAULT 1");
        if(oldVersion<4){
            createRestarts(db);
            if(oldVersion==3){
                db.execSQL("INSERT INTO restarts SELECT key,played FROM history WHERE legacy_pending=2");
                db.execSQL(TRIM_RESTARTS);
                db.execSQL("UPDATE history SET legacy_pending=1 WHERE legacy_pending=2");
                db.execSQL("DELETE FROM history WHERE position<=0");
            }
        }
        if(oldVersion<5){
            createDirectKeys(db);
            db.execSQL("INSERT OR REPLACE INTO direct_keys SELECT uri,key FROM history " +
                    "WHERE (uri LIKE 'file:%' OR uri LIKE '/%') AND key LIKE 'v1-%' ORDER BY played,rowid");
        }
    }

    // Folder registration, history changes and permission release share the same FIFO.
    private static final Map<String,Integer> registering=new ConcurrentHashMap<>();
    static void folderTask(Uri tree,Runnable task){
        String key=String.valueOf(tree);
        registering.merge(key,1,Integer::sum);
        DB.execute(()->{
            try {task.run();}
            finally {registering.computeIfPresent(key,(k,v)->v==1?null:v-1);}
        });
    }
    static void take(Context app,Uri uri){
        ContentResolver resolver=app.getContentResolver();
        List<UriPermission> prior=resolver.getPersistedUriPermissions();
        for(UriPermission g:prior)if(g.isReadPermission() && uri.equals(g.getUri()))return;
        SQLiteDatabase database=db(app);
        resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);
        database.execSQL("INSERT OR IGNORE INTO grants(uri) VALUES(?)",new Object[]{uri.toString()});
    }
    static void afterWrites(Runnable done) { DB.execute(done); }
    static void list(Context c, java.util.function.Consumer<List<MediaItem>> done) {
        DB.execute(() -> {
            List<MediaItem> rows=new ArrayList<>();
            try (Cursor r=db(c).rawQuery("SELECT key,uri,title,kind,position,duration,played,parent,bytes " +
                    "FROM history WHERE position>0 ORDER BY played DESC,rowid DESC",null)) {
                while (r.moveToNext()) {
                    MediaItem m=new MediaItem(r.getString(1),r.getString(2),"",r.getString(7),
                            r.getInt(3),r.getLong(8),r.getLong(6),r.getDouble(5));
                    m.position=r.getDouble(4);
                    m.historyKey=r.getString(0);
                    Uri u=Uri.parse(m.url);
                    if("content".equals(u.getScheme()) && !LibraryRules.directMedia(u.getAuthority(),u.getPath())){
                        m.needsPermission=c.checkUriPermission(u,android.os.Process.myPid(),android.os.Process.myUid(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED;
                    }
                    rows.add(m);
                }
            } catch (RuntimeException e) { Log.e("allplay","History query: "+e.getClass().getSimpleName()); rows=null; }
            done.accept(rows);
        });
    }

    private static String address(PlayerState s) { return s.item == null ? s.resumeKey : s.item.url; }
    private static String key(PlayerState s) {
        // A provider can supply name and size long after the first checkpoint.
        return LibraryRules.key(s.fingerprint,null,address(s));
    }

    private static boolean direct(String uri){
        return uri!=null && (uri.startsWith("file:") || uri.startsWith("/"));
    }

    // Only the DB worker resolves aliases. A timeout keeps using the last verified
    // fingerprint. A different verified fingerprint starts a separate history.
    private static String resolve(SQLiteDatabase db,String uri,String id){
        if(!direct(uri))return id;
        String known=null;
        try(Cursor r=db.rawQuery("SELECT key FROM direct_keys WHERE uri=?",new String[]{uri})){
            if(r.moveToFirst())known=r.getString(0);
        }
        if(uri.equals(id)){
            if(known==null)return uri;
            id=known;
        }
        if(id.equals(known)){
            try(Cursor r=db.rawQuery("SELECT 1 FROM history WHERE key=? UNION ALL SELECT 1 FROM restarts WHERE key=?",
                    new String[]{uri,uri})){
                if(!r.moveToFirst())return id;
            }
        }
        db.beginTransaction();
        try{
            if(known==null || known.equals(id)){
                // A restart/finish removes the earlier checkpoint, not a subsequent
                // backward seek. Keep the newest action even across a v4 upgrade.
                db.execSQL("DELETE FROM history WHERE key IN (?,?) AND EXISTS (SELECT 1 FROM restarts " +
                        "WHERE key IN (?,?) AND (requested>history.played OR (requested=history.played AND key<>history.key)))",
                        new Object[]{uri,id,uri,id});
                db.execSQL("DELETE FROM history WHERE rowid IN (SELECT rowid FROM history WHERE key IN (?,?) " +
                        "ORDER BY played DESC,rowid DESC LIMIT -1 OFFSET 1)",new Object[]{uri,id});
                db.execSQL("UPDATE history SET key=? WHERE key=?",new Object[]{id,uri});
                db.execSQL("DELETE FROM restarts WHERE rowid IN (SELECT rowid FROM restarts WHERE key IN (?,?) " +
                        "ORDER BY requested DESC,rowid DESC LIMIT -1 OFFSET 1)",new Object[]{uri,id});
                db.execSQL("UPDATE restarts SET key=? WHERE key=?",new Object[]{id,uri});
            }
            db.execSQL("INSERT OR REPLACE INTO direct_keys VALUES(?,?)",new Object[]{uri,id});
            db.execSQL("DELETE FROM direct_keys WHERE rowid IN (SELECT rowid FROM direct_keys " +
                    "WHERE key NOT IN (SELECT key FROM history UNION SELECT key FROM restarts) " +
                    "ORDER BY rowid DESC LIMIT -1 OFFSET 200)");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        return id;
    }

    // Commit the restart and removal together. Keep this marker until cleanup
    // of the old preferences succeeds, including across process death.
    private static boolean restarting(SQLiteDatabase db,String id,boolean restart){
        if(restart){
            db.beginTransaction();
            try{
                db.execSQL("INSERT OR REPLACE INTO restarts VALUES(?,?)",new Object[]{id,System.currentTimeMillis()});
                db.execSQL(TRIM_RESTARTS);
                erase(db,id);
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
            return true;
        }
        try(Cursor r=db.rawQuery("SELECT 1 FROM restarts WHERE key=?",new String[]{id})){
            return r.moveToFirst();
        }
    }
    // Older databases used the display name and size. Only adopt a row
    // belonging to this URI. A checkpoint or restart at the stable key wins.
    private static void adopt(SQLiteDatabase db,PlayerState s,String id){
        if(s.fingerprint!=null || s.item==null || id.equals(s.item.legacy()))return;
        String old=s.item.legacy();
        db.beginTransaction();
        try{
            db.execSQL("UPDATE OR IGNORE history SET key=? WHERE key=? AND uri=? AND NOT EXISTS (SELECT 1 FROM restarts WHERE key=?)",
                    new Object[]{id,old,id,id});
            db.delete("history","key=? AND uri=?",new String[]{old,id});
            db.execSQL("UPDATE OR IGNORE restarts SET key=? WHERE key=?",new Object[]{id,old});
            db.delete("restarts","key=?",new String[]{old});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    private static int pending(PlayerState s){
        return address(s).startsWith("content:") && (s.item==null || s.item.name.isEmpty() || s.item.size<0)?1:0;
    }
    // DB worker only. A delayed merge must survive the next periodic checkpoint
    // of the same play, even when it was too late to seek automatically.
    private static long mergedEngine, mergedAttempt;
    private static double mergedFloor;

    static void beginRestart(Context c,PlayerState s){
        String uri=address(s),id=key(s);
        DB.execute(()->{
            try{
                SQLiteDatabase db=db(c);
                restarting(db,resolve(db,uri,id),true);
                mergedFloor=0;
            }catch(RuntimeException e){Log.e("allplay","History restart: "+e.getClass().getSimpleName());}
        });
    }

    static void lookup(Context c, PlayerState s, boolean restart, DoubleConsumer done) {
        if(s.audioOnly && !(s.duration>0)){done.accept(0);return;}
        DB.execute(() -> {
            double position=0;
            try {
                SQLiteDatabase db=db(c);
                String id=resolve(db,address(s),key(s));
                if(!direct(address(s)))adopt(db,s,id);
                int priorPending=1;
                try (Cursor r=db.rawQuery("SELECT position,legacy_pending FROM history WHERE key=?",new String[]{id})) {
                    if (r.moveToFirst()){
                        position=r.getDouble(0);
                        priorPending=r.getInt(1);
                    }
                }
                // legacy_pending=2 on a positive v4 checkpoint means the user
                // explicitly sought before legacy metadata was available.
                boolean discard=restarting(db,id,restart) || priorPending==2;
                if(restart){
                    position=0;
                    mergedFloor=0;
                }
                int pending=pending(s);
                if(!restart && priorPending==2 && pending!=0)pending=2;
                SharedPreferences old=c.getSharedPreferences("allplay_resume",0);
                Set<String> keys=new LinkedHashSet<>();
                if(pending==0 && s.item!=null)keys.add(s.item.legacy());
                keys.add(s.resumeKey);
                keys.add(address(s));
                keys.removeIf(k->k==null || !old.contains(k));
                double prior=0;
                if(!discard)for(String k:keys){
                    double p=old.getFloat(k,0);
                    if(LibraryRules.remember(s.audioOnly,s.duration,p))prior=Math.max(prior,p);
                }
                boolean shortSong=s.audioOnly && s.duration<1200;
                if(shortSong){
                    if(position>0)erase(db,id);
                    position=0;
                }else position=Math.max(position,prior);
                if(position>0 && (prior>0 || (!discard && priorPending!=pending))){
                    put(c,s,position,pending);
                    try(Cursor saved=db.rawQuery("SELECT position,legacy_pending FROM history WHERE key=?",new String[]{id})){
                        if(!saved.moveToFirst() || saved.getDouble(0)!=position || saved.getInt(1)!=pending)
                            throw new IllegalStateException("History merge not committed");
                    }
                    if(prior>0){
                        mergedEngine=s.engine;
                        mergedAttempt=s.attempt;
                        mergedFloor=position;
                    }
                }
                if(!keys.isEmpty() && (discard || prior>0)){
                    SharedPreferences.Editor edit=old.edit();
                    for(String k:keys)edit.remove(k);
                    if(!edit.commit())throw new IllegalStateException("Legacy history cleanup failed");
                }
                if(discard && pending==0){
                    if(position>0 && priorPending!=0)db.execSQL("UPDATE history SET legacy_pending=0 WHERE key=?",new Object[]{id});
                    if(!direct(id))db.delete("restarts","key=?",new String[]{id});
                }
            } catch (RuntimeException e) { Log.e("allplay","History restore: "+e.getClass().getSimpleName()); }
            done.accept(position);
        });
    }

    private static void erase(SQLiteDatabase db,String id) {
        if (db.delete("history","key=?",new String[]{id})!=0) prune(instance.app);
    }

    static void clear(Context c, PlayerState s) { clear(c,address(s),key(s)); }
    static void clear(String id) { clear(null,id,id); }
    private static void clear(Context c,String uri,String id) {
        if (id==null) return;
        DB.execute(() -> {
            try {
                if(instance==null && c==null)return;
                SQLiteDatabase db=db(c);
                String resolved=resolve(db,uri,id);
                if(direct(resolved))restarting(db,resolved,true);
                else erase(db,resolved);
            }
            catch (RuntimeException e) { Log.e("allplay","History remove: "+e.getClass().getSimpleName()); }
        });
    }

    static void save(Context c,PlayerState s,boolean manual,Runnable saved) {
        DB.execute(() -> {
            try {
                if(!LibraryRules.remember(s.audioOnly,s.duration,s.timePos))return;
                boolean merged=s.engine==mergedEngine && s.attempt==mergedAttempt;
                if(!manual && merged && s.timePos<mergedFloor)return;
                put(c,s,s.timePos,manual?2:-1);
                if(merged)mergedFloor=0;
                saved.run();
            }
            catch (RuntimeException e) { Log.e("allplay","History save: "+e.getClass().getSimpleName()); }
        });
    }

    private static void put(Context c,PlayerState s,double pos,int pending) {
        if(!LibraryRules.remember(s.audioOnly,s.duration,pos))return;
        MediaItem m=s.item;
        String uri=address(s);
        String title=m==null?Uri.parse(uri).getLastPathSegment():m.name;
        if (title==null || title.isEmpty() || (m==null && uri.startsWith("content:") && title.matches("[0-9]+")))
            title=s.mediaTitle==null || s.mediaTitle.startsWith("allplay://") ? c.getString(R.string.app_name):s.mediaTitle;
        SQLiteDatabase db=db(c);
        String id=resolve(db,uri,key(s));
        boolean changed,found;
        try (Cursor r=db.rawQuery("SELECT uri,legacy_pending FROM history WHERE key=?",new String[]{id})) {
            found=r.moveToFirst();
            changed=!found || !uri.equals(r.getString(0));
            int previous=found?r.getInt(1):1;
            if(pending<0 || (pending==2 && previous==0))pending=previous;
        }
        db.beginTransaction();
        try {
            db.execSQL("INSERT OR REPLACE INTO history VALUES(?,?,?,?,?,?,?,?,?,?)",new Object[]{
                id,uri,title,s.audioOnly?LibraryRules.AUDIO:LibraryRules.MOVIE,pos,s.duration,
                System.currentTimeMillis(),m==null?"":m.folder,m==null?-1L:m.size,pending});
            if(!found && android.database.DatabaseUtils.queryNumEntries(db,"history")>LibraryRules.LIMIT)
                db.execSQL(LibraryRules.TRIM);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        Uri u=Uri.parse(uri);
        if("content".equals(u.getScheme()) && !android.provider.DocumentsContract.isTreeUri(u)
                && !LibraryRules.directMedia(u.getAuthority(),u.getPath())){
            try { take(c,u); }
            catch(SecurityException e){if(NativeCore.DIAGNOSTICS)Log.i("allplay","Temporary read grant only");}
        }
        if(changed)prune(c);
    }

    static void prune(Context c) {
        Context app=c.getApplicationContext();
        DB.execute(() -> {
            try {
                SQLiteDatabase database=db(app);
                Set<String> keep=MediaCatalog.roots(app), owned=new HashSet<>();
                try(Cursor check=database.rawQuery("PRAGMA quick_check(1)",null)){
                    if(!check.moveToFirst()||!"ok".equals(check.getString(0)))return;
                }
                try(Cursor r=database.rawQuery("SELECT uri FROM history",null)){
                    while(r.moveToNext()) keep.add(MediaCatalog.grant(r.getString(0)));
                }
                try(Cursor r=database.rawQuery("SELECT uri FROM grants",null)){
                    while(r.moveToNext())owned.add(r.getString(0));
                }
                ContentResolver resolver=app.getContentResolver();
                List<UriPermission> grants=new ArrayList<>(resolver.getPersistedUriPermissions());
                grants.sort(Comparator.comparingLong(UriPermission::getPersistedTime));
                List<String> persisted=new ArrayList<>();
                for(UriPermission grant:grants) if(grant.isReadPermission() && !grant.isWritePermission())
                    persisted.add(grant.getUri().toString());
                // Roots and history cannot change during this DB job. Pending registrations
                // and the active source map can, so check both just before release.
                for(String uri:GrantPolicy.unused(persisted,owned,keep)){
                    MpvController active=MpvController.peek();
                    if(registering.containsKey(uri) || active!=null && active.usesGrant(uri))continue;
                    try {
                        resolver.releasePersistableUriPermission(Uri.parse(uri),Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        database.delete("grants","uri=?",new String[]{uri});
                    }catch(SecurityException e){Log.w("allplay","Permission release denied: "+e.getClass().getSimpleName());}
                }
            } catch (RuntimeException e) { Log.w("allplay","Reconcile grants: "+e.getClass().getSimpleName()); }
        });
    }
}
