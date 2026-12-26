package dev.abner.allplay;
import java.util.*;

public class GrantTest {
    public static void main(String[] args){
        Set<String> rows="empty".equals(args[0])?Collections.emptySet():null;
        List<String> legacy=new ArrayList<>();
        for(int n=0;n<405;n++)legacy.add("old-"+n);
        if(!GrantPolicy.unused(legacy,rows,rows).isEmpty())throw new AssertionError();
    }
}
