package com.yagay.yplugins.yfiles;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;

final class ZipArchiveIndex {
    record Folder(String path,String parent) {}
    record Item(String path,String name,boolean directory,long size) {}

    private final Map<String,Folder> folders = new LinkedHashMap<>();
    private final Map<String,Map<String,Item>> children = new LinkedHashMap<>();
    private int count;

    private ZipArchiveIndex() {
        folders.put("",new Folder("",""));
        children.put("",new LinkedHashMap<>());
    }

    static ZipArchiveIndex read(Enumeration<? extends ZipEntry> entries) throws IOException {
        var index=new ZipArchiveIndex();
        int sourceEntries=0;
        while(entries.hasMoreElements()){
            if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException("ZIP browsing cancelled");
            if(++sourceEntries>20_000)throw new IOException("Too many archive entries");
            ZipEntry entry=entries.nextElement();
            var parts=FilePlugin.zipPath(entry.getName(),entry.isDirectory());
            String parent="";
            for(int i=0;i<parts.size();i++){
                String name=parts.get(i);
                boolean directory=i<parts.size()-1||entry.isDirectory();
                String path=parent.isEmpty()?name:parent+"/"+name;
                var folderChildren=index.children.get(parent);
                Item existing=folderChildren.get(name);
                if(existing!=null && (!directory||!existing.directory()))
                    throw new IOException("Conflicting archive entry");
                if(existing==null){
                    if(++index.count>20_000)throw new IOException("Too many archive items");
                    folderChildren.put(name,new Item(path,name,directory,directory?-1:entry.getSize()));
                    if(directory){
                        index.folders.put(path,new Folder(path,parent));
                        index.children.put(path,new LinkedHashMap<>());
                    }
                }
                parent=path;
            }
        }
        return index;
    }

    Folder root(){return folder("");}

    Folder folder(String path){return folders.get(path);}

    List<Item> entries(Folder folder){
        var result=new ArrayList<>(children.get(folder.path()).values());
        result.sort(Comparator.comparing(Item::directory).reversed()
            .thenComparing(Item::name,String.CASE_INSENSITIVE_ORDER).thenComparing(Item::name));
        return result;
    }
}
