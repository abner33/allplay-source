package dev.abner.allplay;

import java.io.IOException;
import java.nio.file.*;

final class CacheFiles {
    static void removeTracks(Path dir) throws IOException {
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(dir)){
            for(Path p:files) if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)
                    && p.getFileName().toString().matches("track(?:-[0-9]+)?\\.(idx|sub)"))
                Files.delete(p);
        }
        try{Files.delete(dir);}catch(DirectoryNotEmptyException preserveUnrelated){}
    }
}
