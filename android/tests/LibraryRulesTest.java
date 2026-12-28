package dev.abner.allplay;

import java.nio.file.*;
import java.util.Arrays;
import static dev.abner.allplay.LibraryRules.*;

public class LibraryRulesTest {
    private static void check(boolean ok){ if(!ok)throw new AssertionError(); }
    public static void main(String[] args) throws Exception{
        for(int kind:new int[]{AUDIO,MOVIE,DIRECTORY,LIST,SUBTITLE,UNKNOWN}){
            check(visibleKind(kind,true)==(kind==AUDIO||kind==DIRECTORY));
            check(visibleKind(kind,false)==(kind!=SUBTITLE&&kind!=UNKNOWN));
        }
        check(emptyState(false,false,false)==Empty.NO_FILES);
        check(emptyState(false,true,false)==Empty.HIDDEN);
        check(emptyState(true,false,false)==Empty.NO_MATCH);
        check(emptyState(true,true,false)==Empty.NO_MUSIC_MATCH);
        check(emptyState(false,false,true)==Empty.SHORT_MUSIC);
        check(showAllTab(AUDIO,false,true,false)==MOVIE);
        check(showAllTab(AUDIO,false,false,false)==AUDIO);
        for(int tab:new int[]{0,AUDIO,3})check(showAllTab(tab,false,false,true)==(tab==AUDIO?MOVIE:tab));
        check(initialTab(true,false)==AUDIO&&initialTab(true,true)==0&&initialTab(false,false)==MOVIE);
        check(!remember(true,1199,30)&&remember(true,1200,30));
        check(!remember(false,40,36)&&remember(false,40,34));
        check(key("fp","name","address").equals("fp")&&key(null,null,"addr").equals("addr"));
        check(bitmap("hdmv_pgs_subtitle")&&bitmap("dvd_subtitle")&&!bitmap("subrip")&&!bitmap("ass"));
        check(time(3600).equals("01:00:00")&&time(7201).equals("02:00:01")&&time(60).equals("01:00"));
        check(directMedia("media","/external/video/media/10")&&directMedia("media","/1234-abcd/file/1"));
        check(!directMedia("media","/picker/0/media/1")&&!directMedia("other","/external/file/1"));
        check(kind("foo.ogg","application/ogg")==AUDIO&&kind("x.m3u","")==LIST&&kind("1917.MKV","application/octet-stream")==MOVIE);
        check(!permittedScheme("javascript")&&permittedScheme("content")&&!permittedScheme(null));
        check("primary:Movies/Series".equals(directoryId("external_primary","Movies/Series/")));
        check("primary:Movies/Series".equals(directoryId("external","/storage/emulated/0/Movies/Series/")));
        check("1234-ABCD:Movies".equals(directoryId("1234-abcd","Movies/")));
        check(under("primary:Movies","primary:Movies/Series"));
        check(!under("primary:Movies","primary:Movies2/Series"));
        check(!under("1234-ABCD:Movies","primary:Movies"));
        check(!under("primary:Download","primary:Download/TV"));
        check(!restricted("primary:Movies/Download") && !restricted("primary:Download/TV"));
        check(restricted(directoryId("external_primary","Download/")));
        check(restricted(directoryId("external_primary","/")));
        check(directoryId("external_primary","Movies/../Other/")==null);
        check(Arrays.equals(fillOrder(5,2),new int[]{3,4,1,0}));
        for(int pos:new int[]{0,1532,4999}){
            java.util.List<Integer> items=new java.util.ArrayList<>(); items.add(pos);
            for(int i:fillOrder(5000,pos)) items.add(i<pos?0:items.size(),i);
            check(items.size()==5000);
            for(int i=0;i<5000;i++) check(items.get(i)==i);
        }
        java.util.List<String> all=Arrays.asList("old","older","folder","history","playing","registering","unused");
        java.util.Set<String> known=new java.util.HashSet<>(all.subList(2,all.size()));
        java.util.Set<String> keep=new java.util.HashSet<>(all.subList(2,6));
        check(GrantPolicy.unused(all,known,keep).equals(Arrays.asList("unused")));
        Path cache=Files.createTempDirectory("cache-");
        for(String name:new String[]{"track.idx","track.sub","track-12.idx","track-12.sub","track-user.sub"})
            Files.createFile(cache.resolve(name));
        CacheFiles.removeTracks(cache);
        check(Files.exists(cache.resolve("track-user.sub")));
        Files.delete(cache.resolve("track-user.sub"));
        Files.delete(cache); // fails if even one generated track remains
        System.out.println(TRIM);
    }
}
