package dev.abner.allplay;

import java.util.*;

final class GrantPolicy {
    static List<String> unused(List<String> persisted,Set<String> owned,Set<String> keep){
        List<String> release=new ArrayList<>();
        if(owned==null || keep==null) return release;
        for(String uri:persisted)
            if(owned.contains(uri) && !keep.contains(uri)) release.add(uri);
        return release;
    }
}
