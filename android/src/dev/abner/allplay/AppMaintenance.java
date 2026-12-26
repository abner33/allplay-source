package dev.abner.allplay;

import android.content.Context;
import android.os.Process;
import android.system.*;
import java.io.File;

final class AppMaintenance {
    private static boolean started;
    static synchronized void start(Context context) {
        if (started) return;
        started=true;
        Context app=context.getApplicationContext();
        ResumeStore.prune(app);
        MediaCatalog.IO.execute(() -> {
            File[] dirs=app.getCacheDir().listFiles();
            if (dirs==null) return;
            for (File dir:dirs) {
                if (!dir.getName().matches("allplay-[1-9][0-9]*-[0-9]+") || !dir.isDirectory()
                        || java.nio.file.Files.isSymbolicLink(dir.toPath())) continue;
                try {
                    int pid=Integer.parseInt(dir.getName().split("-")[1]);
                    if (pid==Process.myPid()) continue;
                    Os.kill(pid,0);
                } catch (ErrnoException e) {
                    if (e.errno!=OsConstants.ESRCH) continue;
                    try { CacheFiles.removeTracks(dir.toPath()); }
                    catch(java.io.IOException error){android.util.Log.w("allplay","Subtitle cache: "+error.getClass().getSimpleName());}
                } catch (NumberFormatException ignored) {}
            }
        });
    }
}
