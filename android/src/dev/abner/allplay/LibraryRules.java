package dev.abner.allplay;

import java.util.Locale;

// Shared by the Android adapters and the plain JVM tests.
final class LibraryRules {
    private LibraryRules() {}
    static final int LIMIT = 200;
    static final String TRIM = "DELETE FROM history WHERE rowid IN " +
            "(SELECT rowid FROM history ORDER BY played DESC, rowid DESC LIMIT -1 OFFSET " + LIMIT + ")";
    static final String[] TYPES = {"video/*", "audio/*", "application/ogg",
            "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/x-matroska",
            "application/pls+xml", "application/xspf+xml", "application/octet-stream"};
    static final String VIDEO = "mp4 m4v mkv webm avi mov ts mts m2ts mpg mpeg 3gp 3g2 wmv flv vob ogv mxf asf rm rmvb divx";
    static final String MUSIC = "mp3 m4a m4b flac wav ogg oga opus aac wma alac aiff ape ac3 dts mid amr";
    static final String PLAYLIST = "m3u m3u8 pls xspf";
    static final String SUB = "srt vtt ass ssa smi sami sub idx sup";
    static final int UNKNOWN = 0, MOVIE = 1, AUDIO = 2, LIST = 3, SUBTITLE = 4, DIRECTORY = 5;

    static boolean visibleKind(int kind,boolean musicOnly) {
        return kind==AUDIO || kind==DIRECTORY || !musicOnly && (kind==MOVIE || kind==LIST);
    }
    enum Empty { NO_FILES, HIDDEN, NO_MATCH, NO_MUSIC_MATCH, SHORT_MUSIC }
    static Empty emptyState(boolean search,boolean hidden,boolean resumeMusic){
        if(search)return hidden?Empty.NO_MUSIC_MATCH:Empty.NO_MATCH;
        if(resumeMusic)return Empty.SHORT_MUSIC;
        return hidden?Empty.HIDDEN:Empty.NO_FILES;
    }
    static int showAllTab(int tab,boolean returnToVideo,boolean emptyMusic,boolean showAll){
        return tab==AUDIO && (returnToVideo || emptyMusic || showAll)?MOVIE:tab;
    }
    static int initialTab(boolean musicOnly,boolean hasResume){
        return hasResume?0:musicOnly?AUDIO:MOVIE;
    }
    static boolean has(String extensions, String ext) {
        return !ext.isEmpty() && (" " + extensions + " ").contains(" " + ext + " ");
    }
    static int kind(String name, String mime) {
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (has(SUB, ext)) return SUBTITLE;
        if (has(PLAYLIST, ext) || mime.contains("mpegurl") || mime.contains("scpls")
                || mime.equals("application/pls+xml") || mime.equals("application/xspf+xml")) return LIST;
        if (mime.startsWith("audio/") || has(MUSIC, ext)) return AUDIO;
        if (mime.startsWith("video/") || has(VIDEO, ext) || mime.equals("application/x-matroska")) return MOVIE;
        return "application/ogg".equals(mime) ? AUDIO : UNKNOWN;
    }
    // ExternalStorageProvider document IDs use primary: or the removable
    // volume UUID. A relative path alone cannot identify a granted directory.
    static String directoryId(String volume,String path){
        if(path==null)return null;
        if(path.startsWith("/storage/emulated/")){
            int slash=path.indexOf('/',18);
            if(slash<0)return null;
            path=path.substring(slash+1);volume="primary";
        }else if(path.startsWith("/sdcard/")){
            path=path.substring(8);volume="primary";
        }else if(path.startsWith("/storage/")){
            int slash=path.indexOf('/',9);
            if(slash<0)return null;
            volume=path.substring(9,slash);path=path.substring(slash+1);
        }
        if("external_primary".equals(volume))volume="primary";
        if(volume==null || !volume.matches("(?i)primary|[0-9a-f]{4}-[0-9a-f]{4}"))return null;
        if(path.endsWith("/"))path=path.substring(0,path.length()-1);
        if(path.startsWith("/") || path.contains("//") || path.contains(":"))return null;
        for(String part:path.split("/"))if(part.equals("..") || part.equals("."))return null;
        return (volume.equalsIgnoreCase("primary")?"primary":volume.toUpperCase(Locale.ROOT))+":"+path;
    }
    static boolean restricted(String id){
        return id!=null && (id.endsWith(":") || id.matches("(?i)[^:]+:Download/?"));
    }
    static boolean under(String root,String id){
        return id!=null && !restricted(root) && (id.equalsIgnoreCase(root)
                || id.regionMatches(true,0,root+"/",0,root.length()+1));
    }
    static boolean directMedia(String authority, String path) {
        return "media".equals(authority) && path != null && path.matches(
                "/(internal|external|external_primary|[0-9a-fA-F]{4}-[0-9a-fA-F]{4})/(file|downloads|video/media|audio/media|images/media)/[0-9]+");
    }
    static boolean permittedScheme(String scheme) {
        return "content".equals(scheme) || "file".equals(scheme) || "https".equals(scheme)
                || "http".equals(scheme) || "rtsp".equals(scheme) || "mms".equals(scheme) || "mmsh".equals(scheme);
    }
    static boolean remember(boolean audio, double duration, double pos) {
        return (!audio || duration >= 1200) && pos > 0 && (duration <= 0 || pos < duration - 5);
    }
    static String key(String fingerprint, String legacy, String address) {
        return fingerprint != null ? fingerprint : legacy != null ? legacy : address;
    }
    static int[] fillOrder(int count, int selected) {
        if (selected < 0 || selected >= count) return new int[0];
        int[] out = new int[count - 1];
        int n = 0;
        for (int i = selected + 1; i < count; i++) out[n++] = i;
        for (int i = selected - 1; i >= 0; i--) out[n++] = i;
        return out;
    }
    static boolean bitmap(String codec){
        if(codec==null)return false;
        String c=codec.toLowerCase(Locale.ROOT);
        return c.contains("dvd_subtitle")||c.contains("dvdsub")||c.contains("vobsub")||c.contains("pgs")
                ||c.contains("dvb")||c.equals("xsub");
    }
    static String time(double seconds) {
        long t = Double.isFinite(seconds) ? Math.max(0, Math.round(seconds)) : 0;
        return t < 3600 ? String.format(Locale.ROOT, "%02d:%02d", t / 60, t % 60)
                : String.format(Locale.ROOT, "%02d:%02d:%02d", t / 3600, t / 60 % 60, t % 60);
    }
}
