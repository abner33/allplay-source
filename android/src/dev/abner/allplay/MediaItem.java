package dev.abner.allplay;

final class MediaItem {
    final String url, name, mime, folder;
    final int kind;
    final long size, modified;
    final double duration;
    String historyKey;
    String volumeVersion;
    long generation=-1;
    boolean needsPermission;
    double position;

    MediaItem(String url, String name, String mime, String folder, int kind,
              long size, long modified, double duration) {
        this.url = url;
        this.name = name;
        this.mime = mime;
        this.folder = folder;
        this.kind = kind;
        this.size = size;
        this.modified = modified;
        this.duration = duration;
    }

    String legacy() {
        return url.startsWith("content:") && !name.isEmpty() ? "name:" + name + "|size:" + size : url;
    }
}
