package dev.abner.allplay;

import android.content.*;
import android.provider.Settings;
import java.util.*;
import org.json.*;
import static dev.abner.allplay.TrashPolicy.*;

/** Accessed only on StorageActivity.IO. Each system dialog owns one durable record. */
final class TrashJournal {
    private final SharedPreferences log;
    private final int boot;
    TrashJournal(Context app){
        log=app.getSharedPreferences("local_trash",0);
        boot=Settings.Global.getInt(app.getContentResolver(),Settings.Global.BOOT_COUNT,-1);
    }
    private static JSONArray pack(Row r){
        return new JSONArray().put(r.volume).put(r.version).put(r.id).put(r.name).put(r.folder)
            .put(r.kind).put(r.size).put(r.generation).put(r.stat);
    }
    private static Row read(JSONArray a,boolean trashed)throws JSONException{
        return new Row(a.getString(0),a.getString(1),a.getLong(2),a.getString(3),a.getString(4),
            a.getInt(5),a.getLong(6),a.getLong(7),trashed,0,false,a.getString(8));
    }
    private static TrashPolicy plan(JSONArray record)throws JSONException{
        boolean move=record.getBoolean(2);
        List<Group> groups=new ArrayList<>();
        for(int i=4;i<record.length();i++){
            JSONArray group=record.getJSONArray(i);
            List<Row> targets=new ArrayList<>();
            for(int k=1;k<group.length();k++)targets.add(read(group.getJSONArray(k),!move));
            groups.add(new Group(group.isNull(0)?null:read(group.getJSONArray(0),false),targets));
        }
        return new TrashPolicy(groups,move);
    }
    boolean begin(String token,int code,TrashPolicy plan)throws JSONException{
        for(Map.Entry<String,?> entry:log.getAll().entrySet()){
            if(!entry.getKey().startsWith("pending/"))continue;
            JSONArray old=new JSONArray((String)entry.getValue());
            TrashPolicy previous=plan(old);
            if(previous.pending(old.getInt(1),boot)&&previous.conflicts(plan))return false;
        }
        JSONArray record=new JSONArray().put(code).put(boot).put(plan.move).put(System.currentTimeMillis());
        for(Group g:plan.groups){
            JSONArray group=new JSONArray().put(g.keep==null?JSONObject.NULL:pack(g.keep));
            for(Row r:g.targets)group.put(pack(r));
            record.put(group);
        }
        if(!log.edit().putString("pending/"+token,record.toString()).commit())throw new IllegalStateException();
        return true;
    }
    TrashPolicy answer(String token,int code,boolean ok)throws JSONException{
        String key="pending/"+token;
        String data=log.getString(key,null);
        if(data==null)return null;
        JSONArray record=new JSONArray(data);
        if(code!=record.getInt(0))return null;
        TrashPolicy plan=plan(record);
        SharedPreferences.Editor edit=log.edit().remove(key);
        if(ok && plan.move)edit.putString("moved/"+token,data);
        if(!edit.commit())throw new IllegalStateException();
        return plan;
    }

    List<Row> list(MediaFiles files,boolean pendingOnly)throws JSONException{
        Map<String,Row> entries=new LinkedHashMap<>();
        for(Map.Entry<String,?> item:log.getAll().entrySet()){
            String key=item.getKey();
            boolean pending=key.startsWith("pending/");
            if(!pending && pendingOnly)continue;
            JSONArray record=new JSONArray((String)item.getValue());
            TrashPolicy plan=plan(record);
            List<Row> remaining=new ArrayList<>();
            if(plan.move)for(int i=0;i<plan.targets.size();i++){
                Row old=plan.targets.get(i);
                Row now=files.recover(old);
                if(now==null)continue;
                remaining.add(old);
                // Unresolved rows still carry an old ID that may now belong to another file.
                entries.put(now.generation<0?key+"/"+i:now.key,now);
            }
            if(pending && plan.pending(record.getInt(1),boot))continue;
            if(!pending && remaining.size()==plan.targets.size())continue;
            SharedPreferences.Editor edit=log.edit().remove(key);
            if(!remaining.isEmpty()){
                JSONArray compact=new JSONArray().put(0).put(boot).put(true).put(record.getLong(3));
                JSONArray group=new JSONArray().put(JSONObject.NULL);
                for(Row old:remaining)group.put(pack(old));
                compact.put(group);
                edit.putString("moved/"+key.substring(key.indexOf('/')+1),compact.toString());
            }
            if(!edit.commit())throw new IllegalStateException();
        }
        return new ArrayList<>(entries.values());
    }
}
