package dev.abner.allplay;

import android.content.*;
import android.net.Uri;
import java.util.*;

final class MediaIntents {
    static Intent picker() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,LibraryRules.TYPES)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    }

    static List<Uri> items(Intent intent) {
        ArrayList<Uri> result = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<?> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (streams!=null) for (Object value:streams) if (value instanceof Uri) result.add((Uri)value);
        } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object value=intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (value instanceof Uri) result.add((Uri)value);
        }
        if (result.isEmpty() && intent.getClipData()!=null && !Intent.ACTION_VIEW.equals(intent.getAction())) {
            ClipData clip=intent.getClipData();
            for (int i=0;i<clip.getItemCount();i++) result.add(clip.getItemAt(i).getUri());
        }
        if (result.isEmpty() && intent.getData()!=null) result.add(intent.getData());
        result.removeIf(u -> u==null || !LibraryRules.permittedScheme(u.getScheme()));
        return result;
    }
}
