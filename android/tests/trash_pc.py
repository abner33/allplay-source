"""Exercise the durable request rules with in-memory Android services, without a phone."""
from pathlib import Path
import os
import subprocess
import tempfile

src = Path(__file__).resolve().parents[1] / 'src/dev/abner/allplay'
cache = Path.home() / '.gradle/caches/modules-2/files-2.1/org.json/json'
jar = os.environ.get('JSON_JAR') or next(cache.glob('*/*/json-[0-9]*.jar'), None)
if not jar:
    raise SystemExit('Set JSON_JAR to a local org.json jar')

stubs = {
    'android/content/Context': '''
        package android.content;
        public class Context {
            public final SharedPreferences prefs = new SharedPreferences();
            public SharedPreferences getSharedPreferences(String name, int mode){return prefs;}
            public Object getContentResolver(){return this;}
        }
    ''',
    'android/content/SharedPreferences': '''
        package android.content;
        import java.util.*;
        public class SharedPreferences {
            public boolean writable = true;
            private final Map<String,String> data = new HashMap<>();
            public Map<String,?> getAll(){return new HashMap<>(data);}
            public String getString(String k,String d){return data.getOrDefault(k,d);}
            public Editor edit(){return new Editor();}
            public class Editor {
                Map<String,String> copy = new HashMap<>(data);
                public Editor putString(String k,String v){copy.put(k,v);return this;}
                public Editor remove(String k){copy.remove(k);return this;}
                public boolean commit(){
                    if(!writable)return false;
                    data.clear();data.putAll(copy);return true;
                }
            }
        }
    ''',
    'android/provider/Settings': '''
        package android.provider;
        public class Settings {
            public static class Global {
                public static String BOOT_COUNT="boot";
                public static int boot=7;
                public static int getInt(Object resolver,String key,int d){return boot;}
            }
        }
    ''',
    'JournalTest': '''
        package dev.abner.allplay;
        import static dev.abner.allplay.TrashPolicy.*;
        import static dev.abner.allplay.TrashPolicyTest.*;
        import android.content.Context;
        import android.provider.Settings.Global;
        import java.util.*;
        import org.json.JSONArray;
        class MediaFiles {
            Row result;
            Row recover(Row r){return result;}
        }
        public class JournalTest {
            static void collision(boolean oldFirst)throws Exception {
                Context app=new Context();
                Row a=new Row("external_primary","v1",1,"A.mp3","Music/",2,123,1,false,0);
                Row b=new Row(a.volume,"v1",2,"B.mp3","Music/",2,123,1,false,0);
                Row found=new Row(a.volume,"v2",1,".trashed-123-B.mp3","Other/",2,123,27,true,123);
                MediaFiles files=new MediaFiles(){
                    Row recover(Row r){return r.reconnect(Collections.singletonList(found));}
                };
                TrashJournal journal=new TrashJournal(app);
                List<Row> ordered=oldFirst?Arrays.asList(a,b):Arrays.asList(b,a);
                TrashPolicy move=new TrashPolicy(Collections.singletonList(new Group(null,ordered)),true);
                assert journal.begin("move",41,move);
                assert journal.answer("move",41,true)!=null;
                for(int pass=0;pass<2;pass++){
                    List<Row> rows=journal.list(files,false);
                    assert rows.size()==2 : "lost entry: oldFirst="+oldFirst;
                    List<Row> buttons=new ArrayList<>();
                    for(Row r:rows)if(r.generation>=0)buttons.add(r);
                    assert buttons.size()==1;
                    Row selected=buttons.get(0);
                    assert selected.relinked && selected.name.equals(b.name);
                    assert selected.folder.equals("Other/");
                    TrashPolicy restore=new TrashPolicy(Collections.singletonList(new Group(null,buttons)),false);
                    assert journal.begin("undo",42,restore);
                    TrashPolicy sent=journal.answer("undo",42,false);
                    assert !sent.move && sent.targets.size()==1;
                    Row target=sent.targets.get(0);
                    assert target.id==1 && target.version.equals("v2") && target.name.equals(b.name);
                    journal=new TrashJournal(app);
                }
            }
            public static void main(String[] args)throws Exception {
                collision(false);
                collision(true);
                Context app=new Context();
                Row a=file("external_primary",1,1),b=file(a.volume,2,1);
                Row c=file(a.volume,3,1),d=file(a.volume,4,1);
                Row moved=new Row(b.volume,b.version,b.id,b.name,b.folder,b.kind,b.size,27,true,0);
                TrashPolicy restore=new TrashPolicy(Collections.singletonList(
                    new Group(null,Collections.singletonList(moved))),false);
                MediaFiles files=new MediaFiles();
                assert new TrashJournal(app).begin("one",11,pair(a,b));
                // Unanswered system dialog after Activity destruction and a full day.
                JSONArray old=new JSONArray(app.prefs.getString("pending/one",null));
                old.put(3,System.currentTimeMillis()-86400001L);
                app.prefs.edit().putString("pending/one",old.toString()).commit();
                TrashJournal second=new TrashJournal(app);
                assert second.list(files,true).isEmpty();
                assert second.list(files,false).isEmpty();
                assert !second.begin("two",12,pair(b,a));
                assert !second.begin("two",12,pair(c,a));
                assert !second.begin("two",12,pair(a,b));
                assert second.begin("unrelated",13,pair(c,d));
                assert second.answer("unrelated",13,false)!=null;
                assert second.answer("one",13,false)==null;
                // The target entered the trash independently, then came back.
                files.result=moved;
                assert second.list(files,false).size()==1;
                assert second.begin("undo",14,restore);
                assert new TrashJournal(app).begin("again",15,restore);
                assert second.answer("again",15,true)!=null;
                assert second.answer("undo",14,true)!=null;
                files.result=null;
                assert second.list(files,false).isEmpty();
                assert !second.begin("two",12,pair(b,a));
                Global.boot=-1;
                assert !new TrashJournal(app).begin("two",12,pair(b,a));
                Global.boot=8;
                TrashJournal reboot=new TrashJournal(app);
                assert reboot.list(files,true).isEmpty();
                assert reboot.begin("two",12,pair(b,a));
                assert reboot.answer("two",12,true)!=null;
                assert reboot.answer("two",12,true)==null;
                files.result=a.uncertain();
                assert reboot.list(files,false).get(0).generation==-1;
                files.result=new Row(a.volume,a.version,a.id,a.name,a.folder,a.kind,a.size,27,true,0);
                assert reboot.list(files,false).get(0).generation==27;
                app.prefs.writable=false;
                try{reboot.begin("fail",16,pair(c,d));throw new AssertionError("commit failure");}
                catch(IllegalStateException expected){}
                int blocked=0,allowed=0;
                Row[] rows={a,b,c,d};
                for(Row w:rows)for(Row x:rows)if(w!=x)
                    for(Row y:rows)for(Row z:rows)if(y!=z){
                        boolean conflict=pair(w,x).conflicts(pair(y,z));
                        assert conflict==(w==y||w==z||x==y||x==z);
                        if(conflict)blocked++;else allowed++;
                    }
                assert blocked==120 && allowed==24;
                System.out.println("PASS durable requests, restore, reboot, unavailable DB, failed commit, 120 blocked / 24 allowed");
            }
        }
    '''
}

with tempfile.TemporaryDirectory() as tmp:
    files = [src/'TrashJournal.java', src/'TrashPolicy.java', Path(__file__).with_name('TrashPolicyTest.java')]
    for name, body in stubs.items():
        java = Path(tmp, name+'.java')
        java.parent.mkdir(parents=True, exist_ok=True)
        java.write_text(body, encoding='utf8')
        files.append(java)
    subprocess.run(['javac', '-encoding', 'utf8', '--release', '8', '-cp', jar, '-d', tmp, *files], check=True)
    subprocess.run(['java', '-ea', '-cp', tmp+os.pathsep+str(jar), 'dev.abner.allplay.JournalTest'], check=True)
