"""Run with Python, a JDK and no Android runtime."""
from pathlib import Path
import sqlite3
import subprocess
import tempfile

tests = Path(__file__).resolve().parent
rules = tests.parent / "src/dev/abner/allplay/LibraryRules.java"
with tempfile.TemporaryDirectory() as out:
    subprocess.run(["javac", "-encoding", "utf-8", "--release", "8", "-d", out, rules, rules.with_name("GrantPolicy.java"), rules.with_name("CacheFiles.java"), tests / "GrantTest.java",
                    tests / "LibraryRulesTest.java", rules.with_name("TrashPolicy.java"), tests / "TrashPolicyTest.java"], check=True)
    subprocess.run(["java", "-ea", "-cp", out, "dev.abner.allplay.TrashPolicyTest"],check=True)
    sql = subprocess.check_output(["java", "-cp", out, "dev.abner.allplay.LibraryRulesTest"], text=True)
    for mode in ("empty", "corrupt", "new"):
        path = Path(out) / (mode + ".db")
        if mode == "empty":
            with sqlite3.connect(path) as db:
                db.execute("CREATE TABLE grants(uri TEXT PRIMARY KEY NOT NULL)")
                db.execute("CREATE TABLE history(uri TEXT)")
            db.close()
        elif mode == "corrupt":
            path.write_bytes(b"not SQLite" * 500)
        try:
            with sqlite3.connect(path) as db:
                assert db.execute("PRAGMA quick_check(1)").fetchone()[0] == "ok"
                known = [r[0] for r in db.execute("SELECT uri FROM grants")]
                keep = [r[0] for r in db.execute("SELECT uri FROM history")]
                assert not known and not keep
                status = "empty"
        except sqlite3.DatabaseError:
            status = "unavailable"
        finally:
            db.close()
        subprocess.run(["java","-cp",out,"dev.abner.allplay.GrantTest",status],check=True)
        print("PASS",mode,"database, released 0")
db = sqlite3.connect(":memory:")
db.execute("CREATE TABLE history(played INTEGER)")
db.executemany("INSERT INTO history VALUES (?)", [(i // 3,) for i in range(503)])
db.execute(sql)
assert db.execute("SELECT count(*),min(rowid),max(rowid) FROM history").fetchone() == (200,304,503)
print("PASS library, owned grants, SQLite trim 503 -> 200")

# Replay the production SQL with a full history and a grant for every row.
import re
source = rules.with_name("ResumeStore.java").read_text(encoding="utf8")
statements = re.findall(r'"((?:CREATE TABLE|INSERT |DELETE |UPDATE |SELECT 1 FROM)[^"]+)"',
                        re.sub(r'"\s*\+\s*"', '', source))
def query(prefix):
    return next(s for s in statements if s.startswith(prefix))

db = sqlite3.connect(":memory:")
for table in ("history", "restarts", "grants"):
    db.execute(query("CREATE TABLE "+table))
insert = query("INSERT OR REPLACE INTO history")
def record(i):
    return (str(i), "uri"+str(i), "title", 1, 66, 300, i, "", 123, 1)
db.executemany(insert,[record(i) for i in range(200)])
db.execute("INSERT INTO grants SELECT uri FROM history")
def snapshot():
    return (db.execute("SELECT * FROM history ORDER BY played").fetchall(),
            db.execute("SELECT * FROM grants ORDER BY uri").fetchall())
original = snapshot()
for mode in ("short", "restart", "late duration"):
    for i in range(50):
        key=mode+str(i)
        if mode=="restart":
            db.execute(query("INSERT OR REPLACE INTO restarts"),(key,i))
            db.execute(query("DELETE FROM restarts"))
        db.execute("DELETE FROM history WHERE key=?", (key,))
    assert snapshot()==original
    print("PASS", mode, "x50 history=200 grants=200")
for i in range(250):
    db.execute(query("INSERT OR REPLACE INTO restarts"),("pending"+str(i),i+100))
    db.execute(query("DELETE FROM restarts"))
assert db.execute("SELECT count(*),min(requested) FROM restarts").fetchone()==(200,150)
assert snapshot()==original
db.execute(insert,record(100))
assert snapshot()==original
db.execute(insert,record(200))
db.execute(sql)
assert snapshot()[0]==[record(i) for i in range(1,201)]
print("PASS restart limit 200, update 200, new item evicts only 0")
db.execute("DELETE FROM restarts")
db.execute(insert,("v3","x","x",1,0,0,2000,"",0,2))
for prefix in ("INSERT INTO restarts SELECT", "DELETE FROM restarts", "UPDATE history", "DELETE FROM history"):
    db.execute(query(prefix))
assert db.execute("SELECT * FROM restarts").fetchall()==[("v3",2000)]
assert len(snapshot()[0])==200
print("PASS v3 restart migration")

# Run the Java alias resolver with each query executed by real SQLite.
direct = source[source.index("    private static boolean direct("):source.index("    // Commit the restart")]
driver = """
import java.util.*;
class Alias {
    static class Cursor implements AutoCloseable {
        String value;
        boolean moveToFirst(){return !value.isEmpty();}
        String getString(int i){return value;}
        public void close(){}
    }
    static class SQLiteDatabase {
        Scanner input=new Scanner(System.in);
        Cursor rawQuery(String sql,String[] args){
            System.out.println(sql+"\\t"+String.join("\\t",args));
            Cursor r=new Cursor();r.value=input.nextLine();return r;
        }
        void execSQL(String sql,Object[] args){
            System.out.print(sql);
            for(Object arg:args)System.out.print("\\t"+arg);
            System.out.println();input.nextLine();
        }
        void execSQL(String sql){execSQL(sql,new Object[0]);}
        void beginTransaction(){execSQL("BEGIN");}
        void setTransactionSuccessful(){}
        void endTransaction(){execSQL("COMMIT");}
    }
""" + direct + """
    public static void main(String[] args){
        SQLiteDatabase db=new SQLiteDatabase();
        while(db.input.hasNextLine()){
            String[] fields=db.input.nextLine().split(" ");
            System.out.println("="+resolve(db,fields[0],fields[1]));
        }
    }
}
"""
db.execute(query("CREATE TABLE direct_keys"))
uri, fp, other = "file:///a.mp4", "v1-first", "v1-next"
def checkpoint(key, pos, time):
    db.execute(insert,(key,uri,"a",1,pos,300,time,"",0,0))
def positions():
    return dict(db.execute("SELECT key,position FROM history WHERE uri=?",(uri,)))
with tempfile.TemporaryDirectory() as tmp:
    f=Path(tmp)/"Alias.java"
    f.write_text(driver,encoding="utf8")
    subprocess.run(["javac","--release","8","-encoding","utf8",f],check=True)
    with subprocess.Popen(["java","-cp",tmp,"Alias"],text=True,stdin=subprocess.PIPE,stdout=subprocess.PIPE) as proc:
        def resolve(key):
            db.commit()
            answer=uri+" "+key
            while True:
                print(answer,file=proc.stdin,flush=True)
                line=proc.stdout.readline().rstrip("\r\n")
                assert line
                if line.startswith("="):return line[1:]
                sql,*args=line.split("\t")
                row=db.execute(sql,args).fetchone()
                answer=row[0] if row else ""
        try:
            checkpoint(resolve(fp),66,1)
            assert resolve(uri)==fp
            checkpoint(resolve(uri),5,2)
            assert resolve(fp)==fp and positions()=={fp:5}
            print("PASS normal / timeout / backward seek / normal")
            chosen=resolve(uri)
            db.execute(query("INSERT OR REPLACE INTO restarts"),(chosen,3))
            db.execute("DELETE FROM history WHERE key=?",(chosen,))
            assert resolve(fp)==fp and not positions()
            checkpoint(resolve(uri),4,4)
            assert resolve(other)==other and resolve(uri)==other and positions()=={fp:4}
            print("PASS restart on timeout and different fingerprint at same address")
            for marker,played,expected in [(0,8,5),(9,8,None),(9,10,5)]:
                for table in ("direct_keys","history","restarts"):db.execute("DELETE FROM "+table)
                assert resolve(uri)==uri
                checkpoint(uri,5,played)
                checkpoint(fp,66,7)
                if marker:db.execute(query("INSERT OR REPLACE INTO restarts"),(uri,marker))
                assert resolve(fp)==fp and positions()==({} if expected is None else {fp:expected})
                assert resolve(uri)==fp
            print("PASS timeout first, completion wins, later checkpoint wins")
            db.execute("DELETE FROM direct_keys")
            checkpoint(other,10,11)
            db.execute(query("INSERT OR REPLACE INTO direct_keys SELECT"))
            assert resolve(uri)==other
            print("PASS upgrade restores latest fingerprint")
        finally:
            proc.stdin.close()
        assert proc.wait(timeout=5)==0
