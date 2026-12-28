package dev.abner.allplay;

import java.util.*;
import static dev.abner.allplay.TrashPolicy.*;

public final class TrashPolicyTest {
    static Row file(String volume, long id, long generation) {
        return new Row(volume,"v1",id,"song.mp3","Music/",2,400000,generation,false,0);
    }
    static void denied(Runnable invalid) {
        try { invalid.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid selection");
    }
    static TrashPolicy pair(Row keep,Row target) {
        return new TrashPolicy(Collections.singletonList(new Group(keep,Collections.singletonList(target))),true);
    }
    public static void main(String[] args) {
        Row a=file("external_primary",1,1), b=file("abcd-1234",1,1);
        assert !a.identity(b);
        denied(()->Group.selected(Arrays.asList(a,b),new HashSet<>(Arrays.asList(a.key,b.key))));
        denied(()->pair(a,a));
        List<Row> many=new ArrayList<>();
        for(int i=1;i<=2001;i++)many.add(file("external_primary",i,1));
        denied(()->new TrashPolicy(Collections.singletonList(new Group(null,many)),true));
        many.remove(2000);
        TrashPolicy max=new TrashPolicy(Collections.singletonList(new Group(null,many)),true);
        many.clear();
        assert max.targets.size()==2000;
        TrashPolicy first=pair(a,b), reverse=pair(b,a);
        int code=begin(first);
        assert code!=0 && begin(reverse)==0 && !answer(reverse,code);
        assert !answer(first,code+1) && answer(first,code) && !answer(first,code);
        assert begin(reverse)==0;
        finish(first);
        int next=begin(reverse);
        assert next!=0 && !answer(first,code) && !answer(reverse,code);
        finish(first);
        assert begin(max)==0;
        class Store implements Check {
            Row left=a,right=b;
            boolean matching=true;
            public boolean equal(Row keep,Row move){return matching;}
            public boolean unchanged(Row file){return file.same(file.key.equals(a.key)?left:right);}
        }
        Store s=new Store();
        assert reverse.verified(s)==reverse;
        s.right=null; // other window has already moved this copy
        assert reverse.verified(s)==null;
        s.right=file(b.volume,b.id,2);
        assert first.verified(s)==null;
        s.right=a; // same ID, wrong volume
        assert first.verified(s)==null;
        s.right=b;
        s.matching=false; // compare_again_before_trash covers the actual middle-byte change
        assert first.verified(s)==null;
        assert answer(reverse,next);
        finish(reverse);
        Row c=file("external_primary",3,1);
        Row d=file("external_primary",4,1);
        TrashPolicy orphan=pair(a,b);
        int pending=begin(orphan);
        assert pending>0;
        finish(orphan); // destroyed Activity. The durable request survives.
        assert orphan.pending(7,7) && orphan.pending(7,-1);
        assert !orphan.pending(7,8);
        assert orphan.conflicts(reverse) && orphan.conflicts(pair(a,b));
        assert orphan.conflicts(pair(c,a)) && orphan.conflicts(pair(b,c));
        assert orphan.conflicts(pair(c,b)) && orphan.conflicts(pair(a,c));
        assert !orphan.conflicts(pair(c,d));
        Row trash=new Row(b.volume,b.version,b.id,".trashed-123-song.mp3",
            ".trash-storage/Music/",2,b.size,27,true,123);
        assert b.matches(trash) && !b.same(trash);
        assert trash.original(b).name.equals(b.name) && trash.original(b).generation==27;
        TrashPolicy restore=new TrashPolicy(Collections.singletonList(
            new Group(null,Collections.singletonList(trash))),false);
        assert !orphan.conflicts(restore) && !restore.conflicts(restore);
        assert begin(restore)!=0 && begin(restore)==0 && begin(first)==0;
        finish(restore);
        assert orphan.pending(7,7) && orphan.conflicts(reverse);
        Row changed=new Row(b.volume,"new",8,trash.name,trash.folder,2,b.size,88,true,123);
        Row unique=b.reconnect(Collections.singletonList(changed));
        assert unique.id==8 && unique.relinked && unique.name.equals(b.name);
        assert b.reconnect(Arrays.asList(changed,trash)).generation<0;
        assert b.reconnect(Collections.emptyList()).generation<0;
        s.matching=true;
        s.right=file(b.volume,1,27);
        assert first.verified(s)==null && !b.same(s.right);
        System.out.println("trash policy OK");
    }
}
