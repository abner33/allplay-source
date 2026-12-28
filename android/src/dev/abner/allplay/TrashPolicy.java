package dev.abner.allplay;

import java.util.*;

/** Only immutable, reviewed MediaStore rows may reach a system request. */
final class TrashPolicy {
    static final int LIMIT=2000;
    static final class Row {
        final String volume, version, name, folder, key;
        final int kind;
        final long id, size, generation, expires;
        final String stat;
        final boolean trashed, relinked;
        Row(String volume,String version,long id,String name,String folder,int kind,long size,
            long generation,boolean trashed,long expires){
            this(volume,version,id,name,folder,kind,size,generation,trashed,expires,false,"");
        }
        Row(String volume,String version,long id,String name,String folder,int kind,long size,
            long generation,boolean trashed,long expires,boolean relinked,String stat){
            this.stat=stat;
            this.relinked=relinked;
            this.volume=volume; this.version=version; this.id=id; this.name=name;
            this.folder=folder; this.kind=kind; this.size=size; this.generation=generation;
            this.trashed=trashed; this.expires=expires;
            key=volume+"/"+id;
        }
        Row stamp(String signature){
            return new Row(volume,version,id,name,folder,kind,size,generation,trashed,expires,relinked,signature);
        }
        boolean identity(Row b){
            return b!=null && key.equals(b.key) && version.equals(b.version) && kind==b.kind
                    && size==b.size && name.equals(b.name) && folder.equals(b.folder);
        }
        boolean matches(Row b){
            return b!=null && key.equals(b.key) && size==b.size && kind==b.kind;
        }
        Row original(Row old){
            return new Row(volume,version,id,old.name,old.folder,kind,size,generation,trashed,expires,old.relinked||!version.equals(old.version),"");
        }
        Row uncertain(){
            return new Row(volume,version,id,name,folder,kind,size,-1,true,0);
        }
        Row reconnect(Iterable<Row> candidates){
            Row found=null;
            for(Row r:candidates){
                if(!r.trashed || !volume.equals(r.volume) || kind!=r.kind || size!=r.size
                    || !name.equals(r.name.replaceFirst("^\\.trashed-[0-9]+-","")))continue;
                if(found!=null)return uncertain();
                found=r;
            }
            if(found==null)return uncertain();
            return new Row(found.volume,found.version,found.id,name,found.folder,kind,size,
                found.generation,true,found.expires,true,"");
        }
        boolean same(Row b){
            return identity(b) && generation==b.generation && trashed==b.trashed;
        }
    }

    static final class Group {
        final Row keep;
        final List<Row> targets;
        Group(Row keep,List<Row> targets){
            this.keep=keep;
            this.targets=Collections.unmodifiableList(new ArrayList<>(targets));
        }
        static Group selected(List<Row> copies,Set<String> selected){
            List<Row> moves=new ArrayList<>();
            Row keep=null;
            for(Row r:copies){
                if(selected.contains(r.key))moves.add(r);
                else if(keep==null)keep=r;
            }
            if(keep==null)throw new IllegalArgumentException();
            return new Group(keep,moves);
        }
    }

    final List<Group> groups;
    final List<Row> targets;
    final boolean move;
    TrashPolicy(List<Group> groups,boolean move){
        this.groups=Collections.unmodifiableList(new ArrayList<>(groups));
        this.move=move;
        Set<String> seen=new HashSet<>();
        List<Row> rows=new ArrayList<>();
        for(Group g:groups){
            if(g.keep!=null && (!move || g.keep.trashed || !seen.add(g.keep.key)))throw new IllegalArgumentException();
            for(Row r:g.targets){
                if(move==r.trashed || !seen.add(r.key))throw new IllegalArgumentException();
                rows.add(r);
            }
        }
        if(rows.isEmpty() || rows.size()>LIMIT)throw new IllegalArgumentException();
        targets=Collections.unmodifiableList(rows);
    }

    interface Check {
        boolean unchanged(Row r);
        boolean equal(Row a,Row b);
    }

    TrashPolicy verified(Check check){
        List<Group> safe=new ArrayList<>();
        for(Group g:groups){
            if(g.keep!=null){
                boolean ok=true;
                for(Row r:g.targets)if(!check.equal(g.keep,r)){ok=false;break;}
                if(!ok)continue;
            }
            safe.add(g);
        }
        // Metadata comes last, after all expensive file comparisons.
        safe.removeIf(g->(g.keep!=null && !check.unchanged(g.keep))
            || g.targets.stream().anyMatch(r->!check.unchanged(r)));
        return safe.isEmpty()?null:safe.size()==groups.size()?this:new TrashPolicy(safe,move);
    }

    boolean conflicts(TrashPolicy other){
        if(!move || !other.move)return false;
        Set<String> files=new HashSet<>();
        for(Row r:targets)files.add(r.key);
        for(Group g:groups)if(g.keep!=null)files.add(g.keep.key);
        for(Group g:other.groups)if(g.keep!=null && files.contains(g.keep.key))return true;
        for(Row r:other.targets)if(files.contains(r.key))return true;
        return false;
    }
    boolean pending(int boot,int current){
        return (boot<0 || current<0 || boot==current);
    }

    private static TrashPolicy active;
    private static int number;
    private boolean answered;
    synchronized static int begin(TrashPolicy plan){
        if(active!=null || plan.answered)return 0;
        active=plan;
        number=number%65534+1;
        return number;
    }
    synchronized static boolean answer(TrashPolicy plan,int code){
        if(plan==null || active!=plan || code!=number || plan.answered)return false;
        plan.answered=true;
        return true;
    }
    synchronized static void finish(TrashPolicy plan){
        if(plan==active)active=null;
    }
}
