package com.yagay.yplugins.yfiles;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.view.View;
import com.yagay.common.YHostedViews;
import com.yagay.common.sdk.YCommon;
import com.yagay.common.sdk.concurrent.YTaskScope;
import com.yagay.common.sdk.config.YConfigStore;
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin;
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess;
import com.yagay.common.services.hosted.YHostedServices;
import com.yagay.common.services.hosted.YHostedDocumentTree;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Embedded SAF file browser. Picker and persisted tree permissions belong to the manager. */
public final class FilePlugin implements YHostedPlugin {
    private final AtomicBoolean active=new AtomicBoolean();
    private YCommon common;
    private YHostedServices services;
    private YConfigStore config;
    private YTaskScope worker;
    private AutoCloseable request;
    @Override public AutoCloseable start(Context application,YCommon common, YHostedPluginAccess access)throws Exception{
        this.common=common;services=YHostedServices.forPlugin(common, access);
        config=services.config("yfiles",Map.of("tree","","bookmarks","[]","targets","","sort","system","direction","system","localOnly",false,"allowMultiple",false,"initialUri",""));
        worker=new YTaskScope("yfiles",1,8);active.set(true);
        return ()->{active.set(false);cancelPicker();worker.close();};
    }
    @Override public List<com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec> targetHooks(){
        var v=config.snapshot().values();
        var out=new ArrayList<com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec>();
        for(String token:v.text("targets","").split("[,;\\s]+")){
            if(token.isEmpty())continue;
            String pkg=token.split(":",2)[0];
            if(!com.yagay.common.sdk.plugin.YPluginProtocol.validPackage(pkg))continue;
            Map<String,String> target=new LinkedHashMap<>();
            target.put("enabled","true");
            target.put("sort",v.text("sort","system"));
            target.put("direction",v.text("direction","system"));
            target.put("localOnly",Boolean.toString(v.flag("localOnly",false)));
            target.put("allowMultiple",Boolean.toString(v.flag("allowMultiple",false)));
            target.put("initialUri",v.text("initialUri",""));
            out.add(new com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec(pkg,token,FileTarget.class.getName(),target));
            if(out.size()>=32)break;
        }
        return out;
    }
    private synchronized void cancelPicker(){
        if(request!=null){try{request.close();}catch(Exception ignored){}request=null;}
    }
    private record DirectorySnapshot(YHostedDocumentTree.Item item, List<DirectorySnapshot> children) {}

    private static String documentKey(Uri uri) {
        return uri.getAuthority() + "/" + DocumentsContract.getDocumentId(uri);
    }

    private static YHostedDocumentTree.Item currentItem(YHostedDocumentTree tree,Uri parent,Uri item)
            throws java.io.IOException {
        return tree.list(parent).stream().filter(candidate -> candidate.uri().equals(item)).findFirst()
            .orElseThrow(() -> new java.io.IOException("Source document is no longer available"));
    }

    private DirectorySnapshot snapshot(YHostedDocumentTree tree, YHostedDocumentTree.Item item,
                                       Set<String> visitedDirectories, int depth, int[] count) throws java.io.IOException {
        if (!active.get() || Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("Transfer cancelled");
        if (++count[0] > 20_000 || depth > 64) throw new java.io.IOException("Directory transfer limit exceeded");
        if (!item.directory()) return new DirectorySnapshot(item,List.of());
        if (!visitedDirectories.add(documentKey(item.uri()))) throw new java.io.IOException("Repeated directory");
        var children = new ArrayList<DirectorySnapshot>();
        for (var child : tree.list(item.uri())) {
            children.add(snapshot(tree,child,visitedDirectories,depth+1,count));
        }
        children.sort(Comparator.comparing(child -> documentKey(child.item().uri())));
        return new DirectorySnapshot(item,List.copyOf(children));
    }

    private static String keepBothName(String original, Uri source, Uri destination, Set<String> occupied) {
        var input = source.toString() + "\0" + destination;
        String suffix;
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (int i=0;i<6;i++) hex.append(String.format(Locale.ROOT,"%02x",hash[i] & 0xff));
            suffix = hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        int dot = original.lastIndexOf('.');
        String base = dot > 0 ? original.substring(0,dot) : original;
        String extension = dot > 0 ? original.substring(dot) : "";
        String name;
        int attempt = 0;
        do {
            String marker = " (copy-" + suffix + (attempt == 0 ? "" : "-" + attempt) + ")";
            String ext = extension.length() > 80 ? extension.substring(0,80) : extension;
            name = base.substring(0,Math.min(base.length(),255-marker.length()-ext.length()))+marker+ext;
            attempt++;
        } while (occupied.contains(name));
        return name;
    }

    private void copyChildren(Context context,YHostedDocumentTree target,DirectorySnapshot source,Uri destination)
            throws java.io.IOException {
        var used = new HashSet<String>();
        for (var child : source.children()) {
            if (!active.get() || Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("Transfer cancelled");
            var item = child.item();
            String name = item.name();
            if (used.contains(name)) name = keepBothName(name,item.uri(),destination,used);
            used.add(name);
            if (item.directory()) {
                copyChildren(context,target,child,target.createDirectory(destination,name));
            } else {
                copyFile(context,item.uri(),destination,name,item.mime());
            }
        }
    }

    private Uri copyDirectory(Context context,YHostedDocumentTree target,DirectorySnapshot source,Uri destination,String name)
            throws java.io.IOException {
        var root = target.createDirectory(destination,name);
        boolean complete = false;
        try {
            copyChildren(context,target,source,root);
            complete = true;
            return root;
        } finally {
            if (!complete) try {
                DocumentsContract.deleteDocument(context.getContentResolver(),root);
            } catch (Exception ignored) {
                common.log(5,"yfiles.incomplete_directory_cleanup_failed",null);
            }
        }
    }

    private Uri replaceFile(Context context, YHostedDocumentTree tree, Uri destination,
                            YHostedDocumentTree.Item source, YHostedDocumentTree.Item expected)
            throws java.io.IOException {
        var resolver = context.getContentResolver();
        String marker = UUID.randomUUID().toString();
        Uri staged = copyFile(context,source.uri(),destination,".yfiles-new-"+marker,source.mime());
        Uri backup = null;
        Uri installed = null;
        try {
            var matches = tree.list(destination).stream()
                .filter(entry -> expected.name().equals(entry.name())).toList();
            if (!active.get() || matches.size() != 1 || !expected.equals(matches.get(0)))
                throw new java.io.IOException("Replacement target changed");
            backup = DocumentsContract.renameDocument(resolver,expected.uri(),".yfiles-backup-"+marker);
            if (backup == null) throw new java.io.IOException("Could not stage the existing target");
            try {
                installed = DocumentsContract.renameDocument(resolver,staged,expected.name());
                if (installed == null) throw new java.io.IOException("Could not publish the replacement");
                Uri result = installed;
                boolean published = tree.list(destination).stream()
                    .anyMatch(entry -> result.equals(entry.uri()) && expected.name().equals(entry.name()));
                if (!published) throw new java.io.IOException("Provider renamed the replacement unexpectedly");
            } catch (Exception failure) {
                try {
                    if (installed != null) DocumentsContract.deleteDocument(resolver,installed);
                    if (DocumentsContract.renameDocument(resolver,backup,expected.name()) == null)
                        throw new java.io.IOException("Provider refused to restore the original");
                } catch (Exception recovery) {
                    failure.addSuppressed(recovery);
                    common.log(5,"yfiles.replace_recovery_failed",null);
                    throw new java.io.IOException("Replacement failed; look for .yfiles-backup-"+marker,failure);
                }
                throw failure;
            }
            try {
                if (!DocumentsContract.deleteDocument(resolver,backup))
                    common.log(5,"yfiles.replace_backup_retained",null);
            } catch (Exception cleanup) {
                common.log(5,"yfiles.replace_backup_retained",null);
            }
            return installed;
        } finally {
            if (installed == null) try {
                DocumentsContract.deleteDocument(resolver,staged);
            } catch (Exception cleanup) {
                common.log(5,"yfiles.replace_stage_retained",null);
            }
        }
    }

    private Uri copyFile(Context context, Uri source, Uri destination, String name, String mimeType)
            throws java.io.IOException {
        var resolver = context.getContentResolver();
        Uri copy = DocumentsContract.createDocument(resolver,destination,
            mimeType == null ? "application/octet-stream" : mimeType,name);
        if (copy == null) throw new java.io.IOException("Destination provider refused file creation");
        boolean complete = false;
        try {
            try (var input = resolver.openInputStream(source); var output = resolver.openOutputStream(copy,"w")) {
                if (input == null || output == null) throw new java.io.IOException("Document stream unavailable");
                byte[] bytes = new byte[64 * 1024];
                int count;
                while ((count = input.read(bytes)) != -1) {
                    if (!active.get() || Thread.currentThread().isInterrupted())
                        throw new java.io.InterruptedIOException("Transfer cancelled");
                    output.write(bytes,0,count);
                }
            }
            complete = true;
            return copy;
        } finally {
            if (!complete) try {
                DocumentsContract.deleteDocument(resolver,copy);
            } catch (Exception ignored) {
                common.log(5,"yfiles.incomplete_copy_cleanup_failed",null);
            }
        }
    }

    private void streamBytes(java.io.InputStream input,java.io.OutputStream output) throws java.io.IOException {
        if(input==null||output==null)throw new java.io.IOException("Document stream unavailable");
        byte[] buffer=new byte[64*1024];
        int count;
        while((count=input.read(buffer))!=-1){
            if(!active.get()||Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("Operation cancelled");
            output.write(buffer,0,count);
        }
    }

    private static String zipSegment(String name) throws java.io.IOException {
        if(name==null||name.isBlank()||name.equals(".")||name.equals("..")||name.indexOf('/')>=0||
                name.indexOf('\\')>=0||name.indexOf(':')>=0||name.chars().anyMatch(Character::isISOControl))
            throw new java.io.IOException("Unsafe archive entry name");
        return name;
    }

    private void addToZip(android.content.ContentResolver resolver,java.util.zip.ZipOutputStream zip,
                          DirectorySnapshot node,String prefix) throws java.io.IOException {
        if(!active.get()||Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("Archive cancelled");
        var item=node.item();
        String name=prefix+zipSegment(item.name())+(item.directory()?"/":"");
        var entry=new java.util.zip.ZipEntry(name);
        if(item.modified()>0)entry.setTime(item.modified());
        zip.putNextEntry(entry);
        if(!item.directory())try(var input=resolver.openInputStream(item.uri())){
            streamBytes(input,zip);
        }
        zip.closeEntry();
        for(var child:node.children())addToZip(resolver,zip,child,name);
    }

    private void createZip(Context context,Uri treeUri,Uri parent,YHostedDocumentTree.Item selected)
            throws java.io.IOException {
        var tree=services.openTree(context,treeUri);
        var item=currentItem(tree,parent,selected.uri());
        var source=snapshot(tree,item,new HashSet<>(),0,new int[1]);
        var resolver=context.getContentResolver();
        var temporary=java.io.File.createTempFile("yfiles-", ".zip",context.getCacheDir());
        Uri archive=null;
        boolean complete=false;
        try {
            try(var file=new java.io.FileOutputStream(temporary);
                var zip=new java.util.zip.ZipOutputStream(new java.io.BufferedOutputStream(file))){
                addToZip(resolver,zip,source,"");
            }
            services.openTree(context,treeUri);
            if(!active.get()||Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("Archive cancelled");
            String name=item.name();
            if(name.length()>250)name=name.substring(0,250);
            name+=".zip";
            var occupied=new HashSet<String>();
            for(var entry:tree.list(parent))occupied.add(entry.name());
            if(occupied.contains(name))name=keepBothName(name,item.uri(),parent,occupied);
            archive=DocumentsContract.createDocument(resolver,parent,"application/zip",name);
            if(archive==null)throw new java.io.IOException("Provider refused archive creation");
            try(var input=new java.io.FileInputStream(temporary);var output=resolver.openOutputStream(archive,"w")){
                streamBytes(input,output);
            }
            complete=true;
        } finally {
            if(!temporary.delete())common.log(5,"yfiles.archive_cache_cleanup_failed",null);
            if(!complete&&archive!=null)try{
                DocumentsContract.deleteDocument(resolver,archive);
            }catch(Exception error){common.log(5,"yfiles.incomplete_archive_cleanup_failed",null);}
        }
    }

    static List<String> zipPath(String name,boolean directory) throws java.io.IOException {
        String relative=directory && name.endsWith("/") ? name.substring(0,name.length()-1) : name;
        if(relative.length()>4096)throw new java.io.IOException("Archive path too long");
        String[] parts=relative.split("/",-1);
        if(parts.length>64)throw new java.io.IOException("Archive path too deep");
        for(String part:parts)if(zipSegment(part).length()>255 || !part.equals(part.trim()))
            throw new java.io.IOException("Unsupported archive entry name");
        return List.of(parts);
    }

    private void checkArchiveActive() throws java.io.InterruptedIOException {
        if(!active.get()||Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("Archive operation cancelled");
    }

    private static final long ARCHIVE_BYTE_LIMIT=4L*1024*1024*1024;

    private java.io.File stageZip(Context context,Uri source) throws java.io.IOException {
        var local=java.io.File.createTempFile("yfiles-read-", ".zip",context.getCacheDir());
        boolean complete=false;
        try {
            try(var input=context.getContentResolver().openInputStream(source);
                var output=new java.io.FileOutputStream(local)){
                if(input==null)throw new java.io.IOException("Archive unavailable");
                long copied=0;
                byte[] buffer=new byte[64*1024];
                int count;
                while((count=input.read(buffer))!=-1){
                    checkArchiveActive();
                    copied+=count;
                    if(copied>ARCHIVE_BYTE_LIMIT)throw new java.io.IOException("Archive exceeds size limit");
                    output.write(buffer,0,count);
                }
            }
            complete=true;
            return local;
        } finally {
            if(!complete&&!local.delete())common.log(5,"yfiles.archive_cache_cleanup_failed",null);
        }
    }

    private void browseZip(Context context,YHostedViews ui,View page,android.widget.TextView status,
                           Uri treeUri,Uri parent,YHostedDocumentTree.Item selected,boolean zh){
        status.setText(zh?"正在读取压缩包…":"Reading ZIP…");
        try {
            worker.submit(()->{
                try {
                    var tree=services.openTree(context,treeUri);
                    var source=currentItem(tree,parent,selected.uri());
                    var local=stageZip(context,source.uri());
                    ZipArchiveIndex index;
                    try(var archive=new java.util.zip.ZipFile(local)){
                        index=ZipArchiveIndex.read(archive.entries());
                    } finally {
                        if(!local.delete())common.log(5,"yfiles.archive_cache_cleanup_failed",null);
                    }
                    page.post(()->{
                        if(!active.get()||!page.isAttachedToWindow())return;
                        status.setText("");
                        showZipFolder(ui,page,index,index.root(),source.name(),zh);
                    });
                } catch(Exception error) {
                    page.post(()->{if(active.get())status.setText(zh?"无法打开压缩包":"Could not open ZIP");});
                }
                return null;
            });
        } catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
    }

    private void showZipFolder(YHostedViews ui,View page,ZipArchiveIndex index,ZipArchiveIndex.Folder folder,
                               String archive,boolean zh){
        if(!active.get()||!page.isAttachedToWindow())return;
        var entries=index.entries(folder);
        var dialog=ui.dialog(folder.path().isEmpty()?archive:folder.path(),
            entries.isEmpty()?(zh?"空文件夹":"Empty folder"):"");
        if(!entries.isEmpty()){
            String[] labels=entries.stream().map(entry->entry.directory()?entry.name()+"/":
                entry.name()+(entry.size()<0?"":"  ·  "+entry.size()+" B")).toArray(String[]::new);
            dialog.setMessage(null).setItems(labels,(d,which)->{
                var selected=entries.get(which);
                if(selected.directory())showZipFolder(ui,page,index,index.folder(selected.path()),archive,zh);
                else ui.dialog(selected.name(),selected.path()+(selected.size()<0?"":"\n"+selected.size()+" B"))
                    .setNeutralButton(zh?"返回列表":"Back to list",(detail,button)->showZipFolder(ui,page,index,folder,archive,zh))
                    .setPositiveButton(android.R.string.ok,null).show();
            });
        }
        if(!folder.path().isEmpty())
            dialog.setNeutralButton(zh?"上一级":"Up",(d,which)->showZipFolder(ui,page,index,index.folder(folder.parent()),archive,zh));
        dialog.setPositiveButton(android.R.string.cancel,null).show();
    }

    private void extractZip(Context context,Uri treeUri,Uri parent,YHostedDocumentTree.Item selected)
            throws java.io.IOException {
        var tree=services.openTree(context,treeUri);
        var source=currentItem(tree,parent,selected.uri());
        var resolver=context.getContentResolver();
        var local=stageZip(context,source.uri());
        Uri extraction=null;
        boolean complete=false;
        long byteLimit=ARCHIVE_BYTE_LIMIT;
        byte[] buffer=new byte[64*1024];
        try {
            try(var archive=new java.util.zip.ZipFile(local)){
                if(archive.size()>20_000)throw new java.io.IOException("Too many archive entries");
                String label=source.name();
                if(label.toLowerCase(Locale.ROOT).endsWith(".zip"))label=label.substring(0,label.length()-4);
                if(label.isBlank()||label.equals(".")||label.equals(".."))label="Extracted ZIP";
                if(label.length()>250)label=label.substring(0,250);
                var occupied=new HashSet<String>();
                for(var entry:tree.list(parent))occupied.add(entry.name());
                if(occupied.contains(label))label=keepBothName(label,source.uri(),parent,occupied);
                checkArchiveActive();
                extraction=tree.createDirectory(parent,label);
                var directories=new HashMap<String,Uri>();
                directories.put("",extraction);
                var files=new HashSet<String>();
                long written=0;
                var entries=archive.entries();
                while(entries.hasMoreElements()){
                    checkArchiveActive();
                    var entry=entries.nextElement();
                    var parts=zipPath(entry.getName(),entry.isDirectory());
                    int depth=entry.isDirectory()?parts.size():parts.size()-1;
                    String key="";
                    Uri target=extraction;
                    for(int index=0;index<depth;index++){
                        String segment=parts.get(index);
                        key+=segment+"/";
                        if(files.contains(key.substring(0,key.length()-1)))throw new java.io.IOException("Conflicting archive path");
                        Uri directory=directories.get(key);
                        if(directory==null){
                            if(directories.size()+files.size()>=20_000)throw new java.io.IOException("Too many output items");
                            directory=tree.createDirectory(target,segment);
                            directories.put(key,directory);
                        }
                        target=directory;
                    }
                    if(entry.isDirectory())continue;
                    String name=parts.get(parts.size()-1);
                    if(directories.containsKey(key+name+"/")||!files.add(key+name))
                        throw new java.io.IOException("Duplicate archive path");
                    if(directories.size()+files.size()>20_000||entry.getSize()>byteLimit-written)
                        throw new java.io.IOException("Archive expansion limit");
                    String mime=java.net.URLConnection.guessContentTypeFromName(name);
                    Uri result=DocumentsContract.createDocument(resolver,target,mime==null?"application/octet-stream":mime,name);
                    if(result==null)throw new java.io.IOException("Provider refused extracted file");
                    var crc=new java.util.zip.CRC32();
                    long size=0;
                    try(var input=archive.getInputStream(entry);var output=resolver.openOutputStream(result,"w")){
                        if(input==null||output==null)throw new java.io.IOException("Archive stream unavailable");
                        int count;
                        while((count=input.read(buffer))!=-1){
                            checkArchiveActive();
                            size+=count;
                            written+=count;
                            if(written>byteLimit)throw new java.io.IOException("Archive expansion limit");
                            crc.update(buffer,0,count);
                            output.write(buffer,0,count);
                        }
                    }
                    if(size!=entry.getSize()||crc.getValue()!=entry.getCrc())
                        throw new java.io.IOException("Archive entry checksum mismatch");
                }
            }
            complete=true;
        } finally {
            if(!local.delete())common.log(5,"yfiles.archive_cache_cleanup_failed",null);
            if(!complete&&extraction!=null)try{
                if(!DocumentsContract.deleteDocument(resolver,extraction))
                    common.log(5,"yfiles.incomplete_extraction_cleanup_failed",null);
            }catch(Exception error){common.log(5,"yfiles.incomplete_extraction_cleanup_failed",null);}
        }
    }

    private void saveBookmark(View page, android.widget.TextView status, boolean zh,
                              JSONObject addition, String document) {
        try {
            worker.submit(()->{
                try {
                    var snapshot = config.refresh();
                    var previous = new JSONArray(snapshot.values().text("bookmarks","[]"));
                    var updated = new JSONArray();
                    for (int i=0;i<previous.length();i++) {
                        JSONObject entry = previous.getJSONObject(i);
                        if (!document.equals(entry.getString("document"))) updated.put(entry);
                    }
                    if (addition != null) updated.put(addition);
                    if (config.patch(snapshot.revision(),Map.of("bookmarks",updated.toString())) == YConfigStore.Result.STALE)
                        throw new IllegalStateException("bookmarks changed");
                    page.post(()->{
                        if (active.get()) status.setText(addition == null
                            ? (zh?"\u5df2\u79fb\u9664\u6536\u85cf":"Bookmark removed")
                            : (zh?"\u5df2\u6536\u85cf":"Bookmark saved"));
                    });
                } catch (Exception e) {
                    page.post(()->status.setText(zh?"\u65e0\u6cd5\u4fdd\u5b58\u6536\u85cf":"Could not save bookmark"));
                }
                return null;
            });
        } catch (RuntimeException e) {
            status.setText(zh?"\u4efb\u52a1\u7e41\u5fd9":"Busy");
        }
    }
    private static String mimeForName(String name){
        String lower=name.toLowerCase(Locale.ROOT);
        if(lower.endsWith(".txt")||lower.endsWith(".log")||lower.endsWith(".md"))return "text/plain";
        if(lower.endsWith(".json"))return "application/json";
        if(lower.endsWith(".csv"))return "text/csv";
        if(lower.endsWith(".xml"))return "text/xml";
        if(lower.endsWith(".html")||lower.endsWith(".htm"))return "text/html";
        return "application/octet-stream";
    }

    @Override public View createPage(Context context){
        boolean zh=context.getResources().getConfiguration().getLocales().get(0).getLanguage().equals("zh");
        YHostedViews ui=new YHostedViews(context);
        var page=ui.page();var controls=ui.card(page);var status=ui.summary("");
        var search=ui.search(zh?"搜索当前文件夹":"Search this folder");
        var list=ui.list();
        var open=ui.button(zh?"选择文件夹":"Choose folder",()->{});
        var back=ui.button(zh?"返回上级":"Up",()->{});
        var create=ui.button(zh?"新建文件夹":"New folder",()->{});
        var newFile=ui.button(zh?"新建文件":"New file",()->{});
        var paste=ui.button(zh?"\u7c98\u8d34":"Paste",()->{});
        paste.setEnabled(false);
        var bookmarks=ui.button(zh?"\u6536\u85cf":"Bookmarks",()->{});
        var refresh=ui.button(zh?"刷新":"Refresh",()->{});
        var sortPicker=ui.choices(List.of(zh?"排序：名称":"Sort: name",zh?"排序：日期":"Sort: date",zh?"排序：大小":"Sort: size",zh?"排序：类型":"Sort: type"));
        var directionPicker=ui.choices(List.of(zh?"方向：升序":"Direction: ascending",zh?"方向：降序":"Direction: descending"));
        var foldersFirst=ui.switchControl(zh?"文件夹优先":"Folders first",true);
        var hideHidden=ui.switchControl(zh?"隐藏以 . 开头的项目":"Hide dotfiles",false);
        controls.addView(status);controls.addView(open);controls.addView(back);controls.addView(create);controls.addView(newFile);controls.addView(refresh);controls.addView(bookmarks);controls.addView(paste);controls.addView(search);
        controls.addView(sortPicker);controls.addView(directionPicker);controls.addView(foldersFirst);controls.addView(hideHidden);
        ui.body(page,list);
        record Transfer(Uri tree, Uri parent, YHostedDocumentTree.Item item, boolean move) {}
        class State {
            Transfer pending;
            Uri tree;
            final Deque<Uri> path=new ArrayDeque<>();
            List<YHostedDocumentTree.Item> rows=Collections.emptyList(),shown=Collections.emptyList();
            final AtomicLong generation=new AtomicLong();
            void render(){
                if(!active.get())return;
                String q=search.getText().toString().trim().toLowerCase(Locale.ROOT);
                boolean hideDots=hideHidden.isChecked();
                var filtered=rows.stream().filter(i->i.name()!=null
                    && !(hideDots&&i.name().startsWith("."))
                    && i.name().toLowerCase(Locale.ROOT).contains(q))
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
                int mode=Math.max(0,sortPicker.getSelectedItemPosition());
                java.util.Comparator<YHostedDocumentTree.Item> cmp;
                if(mode==1)cmp=java.util.Comparator.comparingLong(YHostedDocumentTree.Item::modified);
                else if(mode==2)cmp=java.util.Comparator.comparingLong(YHostedDocumentTree.Item::bytes);
                else if(mode==3)cmp=java.util.Comparator.comparing(i->i.mime()==null?"":i.mime());
                else cmp=java.util.Comparator.comparing(i->i.name()==null?"":i.name().toLowerCase(Locale.ROOT));
                if(directionPicker.getSelectedItemPosition()==1)cmp=cmp.reversed();
                if(foldersFirst.isChecked())cmp=java.util.Comparator.comparingInt((YHostedDocumentTree.Item i)->i.directory()?0:1).thenComparing(cmp);
                filtered.sort(cmp);
                shown=filtered;
                var dateFormat=new java.text.SimpleDateFormat("MM-dd HH:mm",Locale.getDefault());
                ui.setRows(list,shown.stream().map(i->{
                    String suffix;
                    if(i.directory())suffix="";
                    else{
                        String size=i.bytes()<0?"—":(i.bytes()<1024?i.bytes()+" B":i.bytes()/1024+" KiB");
                        String date=i.modified()>0?" · "+dateFormat.format(new java.util.Date(i.modified())):"";
                        suffix="  ·  "+size+date;
                    }
                    return (i.directory()?"▸ ":"")+i.name()+suffix;
                }).collect(java.util.stream.Collectors.toList()));
            }
            void load(){
                long serial=generation.incrementAndGet();
                Uri selected=tree;
                if(selected==null){status.setText(zh?"请选择文件夹":"Choose a folder");return;}
                Uri doc=path.peekLast();
                try{worker.submit(()->{
                    try{
                        var fs=services.openTree(context,selected);
                        Uri current=doc==null?fs.root():doc;
                        var items=fs.list(current);
                        page.post(()->{
                            if(!active.get()||generation.get()!=serial)return;
                            if(path.isEmpty())path.addLast(current);
                            rows=items;
                            status.setText(DocumentsContract.getDocumentId(current)+" · "+items.size());
                            back.setEnabled(path.size()>1);create.setEnabled(true);
                            paste.setEnabled(pending != null);render();
                        });
                    }catch(Exception e){page.post(()->{
                        if(generation.get()==serial){rows=Collections.emptyList();render();status.setText(zh?"文件夹不可用，请重新授权":"Folder unavailable; select it again");}
                    });}
                    return null;
                });}catch(RuntimeException e){status.setText(zh?"任务繁忙":"Busy");}
            }
            void openTree(Uri chosen){ openLocation(chosen, List.of()); }
            void openLocation(Uri chosen,List<Uri> folders){
                paste.setEnabled(false);
                tree=chosen;path.clear();path.addAll(folders);rows=Collections.emptyList();render();
                try{worker.submit(()->{
                    try{
                        var old=config.refresh();
                        if(config.patch(old.revision(),Map.of("tree",chosen.toString()))==YConfigStore.Result.STALE)
                            throw new IllegalStateException("settings busy");
                        page.post(()->{if(active.get())load();});
                    }catch(Exception e){page.post(()->status.setText(zh?"保存文件夹失败":"Could not save folder"));}
                    return null;
                });}catch(RuntimeException e){status.setText(zh?"任务繁忙":"Busy");}
            }
            void paste(boolean keepBoth, YHostedDocumentTree.Item replacement) {
                Transfer transfer = pending;
                Uri destination = path.peekLast();
                if (transfer == null || destination == null || tree == null) return;
                Uri destinationTree = tree;
                boolean sameTree = transfer.tree().equals(destinationTree);
                if (transfer.item().directory() && path.contains(transfer.item().uri())) {
                    status.setText(zh?"\u76ee\u6807\u4e0d\u80fd\u662f\u6e90\u6587\u4ef6\u5939\u7684\u5b50\u76ee\u5f55":"Choose a destination outside the source folder");
                    return;
                }
                if (transfer.move() && transfer.parent().equals(destination)) return;
                paste.setEnabled(false);
                try {
                    worker.submit(() -> {
                        try {
                            var sourceTree = services.openTree(context,transfer.tree());
                            var targetTree = services.openTree(context,destinationTree);
                            var resolver = context.getContentResolver();
                            var item = currentItem(sourceTree,transfer.parent(),transfer.item().uri());
                            var occupied = new HashSet<String>();
                            var destinationItems = targetTree.list(destination);
                            for (var entry : destinationItems) occupied.add(entry.name());
                            var matches = destinationItems.stream().filter(entry -> item.name().equals(entry.name())).toList();
                            boolean conflict = !matches.isEmpty();
                            var replaceable = matches.size() == 1 ? matches.get(0) : null;
                            boolean canReplace = replaceable != null && !item.directory() && !replaceable.directory()
                                && !documentKey(item.uri()).equals(documentKey(replaceable.uri()))
                                && replaceable.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME)
                                && replaceable.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE);
                            if (replacement != null && (!canReplace || !replacement.equals(replaceable)))
                                throw new java.io.IOException("Replacement target changed");
                            if (conflict && !keepBoth && replacement == null) {
                                page.post(() -> {
                                    if (!active.get() || pending != transfer || !destinationTree.equals(tree)
                                            || !destination.equals(path.peekLast())) return;
                                    paste.setEnabled(true);
                                    var dialog = ui.dialog(zh?"\u540c\u540d\u51b2\u7a81":"Name conflict",item.name())
                                        .setPositiveButton(zh?"\u4fdd\u7559\u4e24\u8005":"Keep both",(d,which)->paste(true,null))
                                        .setNegativeButton(zh?"\u8df3\u8fc7":"Skip",(d,which)->{
                                            pending = null;
                                            paste.setEnabled(false);
                                        });
                                    if (canReplace) dialog.setNeutralButton(zh?"\u66ff\u6362":"Replace",(d,which)->
                                        ui.dialog(zh?"\u786e\u8ba4\u66ff\u6362":"Confirm replacement",item.name())
                                            .setPositiveButton(android.R.string.ok,(confirm,button)->paste(false,replaceable))
                                            .setNegativeButton(android.R.string.cancel,null).show());
                                    dialog.show();
                                });
                                return null;
                            }
                            String destinationName = conflict
                                ? keepBothName(item.name(),item.uri(),destination,occupied) : item.name();
                            Uri result = replacement == null ? null : replaceFile(context,targetTree,destination,item,replacement);
                            if (result != null && transfer.move()) {
                                if (!active.get() || !item.equals(currentItem(sourceTree,transfer.parent(),item.uri())))
                                    throw new java.io.IOException("Replaced destination; source changed or transfer was stopped");
                                sourceTree.delete(item);
                            }
                            int flag = transfer.move() ? DocumentsContract.Document.FLAG_SUPPORTS_MOVE
                                : DocumentsContract.Document.FLAG_SUPPORTS_COPY;
                            if (!conflict && sameTree && item.supports(flag)) {
                                result = transfer.move()
                                    ? DocumentsContract.moveDocument(resolver,item.uri(),transfer.parent(),destination)
                                    : DocumentsContract.copyDocument(resolver,item.uri(),destination);
                            }
                            if (result == null) {
                                if (item.directory()) {
                                    var directories = new HashSet<String>();
                                    var before = snapshot(sourceTree,item,directories,0,new int[1]);
                                    if (directories.contains(documentKey(destination)))
                                        throw new java.io.IOException("Destination is in the source directory");
                                    result = copyDirectory(context,targetTree,before,destination,destinationName);
                                    if (transfer.move() && !before.equals(snapshot(sourceTree,item,new HashSet<>(),0,new int[1])))
                                        throw new java.io.IOException("Directory copied; source changed and was kept");
                                } else {
                                    result = copyFile(context,item.uri(),destination,destinationName,item.mime());
                                }
                                if (transfer.move()) {
                                    if (!active.get() || !item.equals(currentItem(sourceTree,transfer.parent(),item.uri())))
                                        throw new java.io.IOException("Copied; source changed or transfer was stopped");
                                    sourceTree.delete(item);
                                }
                            }
                            if (result == null) throw new java.io.IOException("Document provider refused transfer");
                            page.post(() -> {
                                if (!active.get()) return;
                                if (pending == transfer) pending = null;
                                load();
                            });
                        } catch (Exception e) {
                            page.post(() -> {
                                if (!active.get()) return;
                                paste.setEnabled(pending != null && tree != null);
                                status.setText((zh?"\u590d\u5236\u6216\u79fb\u52a8\u5931\u8d25":"Copy or move failed") + " ? " + e.getMessage());
                            });
                        }
                        return null;
                    });
                } catch (RuntimeException e) {
                    paste.setEnabled(true);
                    status.setText(zh?"\u4efb\u52a1\u7e41\u5fd9":"Busy");
                }
            }
            void mutate(java.util.function.Consumer<YHostedDocumentTree> action){
                Uri selected=tree;
                if(selected==null)return;
                try{worker.submit(()->{
                    try{action.accept(services.openTree(context,selected));page.post(()->{if(active.get())load();});}
                    catch(Exception e){page.post(()->status.setText(zh?"操作失败，检查文件夹写入授权":"Operation failed; check write grant"));}
                    return null;
                });}catch(RuntimeException e){status.setText(zh?"任务繁忙":"Busy");}
            }
        }
        State state=new State();
        create.setEnabled(false);back.setEnabled(false);
        sortPicker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onItemSelected(android.widget.AdapterView<?> parent,View view,int position,long id){state.render();}
            public void onNothingSelected(android.widget.AdapterView<?> parent){}
        });
        directionPicker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onItemSelected(android.widget.AdapterView<?> parent,View view,int position,long id){state.render();}
            public void onNothingSelected(android.widget.AdapterView<?> parent){}
        });
        foldersFirst.setOnCheckedChangeListener((button,checked)->state.render());
        hideHidden.setOnCheckedChangeListener((button,checked)->state.render());
        newFile.setOnClickListener(v->{
            Uri parent=state.path.peekLast();
            if(parent==null||state.tree==null){status.setText(zh?"请先选择文件夹":"Choose a folder first");return;}
            var input=ui.search(zh?"文件名（如 notes.txt）":"File name (e.g. notes.txt)");
            ui.dialog(zh?"新建文件":"New file","").setView(input).setPositiveButton(android.R.string.ok,(d,w)->{
                String name=input.getText().toString().trim();
                if(name.isEmpty()||name.contains("/")||name.contains("\\")||name.equals(".")||name.equals("..")||name.length()>120){
                    status.setText(zh?"文件名无效":"Invalid file name");return;
                }
                final Uri treeUri=state.tree;
                try{worker.submit(()->{
                    try{
                        var root=services.openTree(context,treeUri).root();
                        var resolver=context.getContentResolver();
                        if(resolver.getPersistedUriPermissions().stream().noneMatch(g->treeUri.equals(g.getUri())&&g.isWritePermission()))
                            throw new java.io.IOException("no write grant");
                        String mime=mimeForName(name);
                        var doc=DocumentsContract.createDocument(resolver,parent,mime,name);
                        if(doc==null)throw new java.io.IOException("create failed");
                        try(var out=resolver.openOutputStream(doc,"w")){if(out!=null)out.write(new byte[0]);}
                        page.post(()->{if(active.get()){status.setText(zh?"已创建：":"Created: "+name);state.load();}});
                    }catch(Exception e){page.post(()->{if(active.get())status.setText(zh?"创建文件失败":"Could not create file");});}
                    return null;
                });}catch(RuntimeException busy){status.setText(zh?"任务繁忙":"Busy");}
            }).show();
        });
        open.setOnClickListener(v->{
            cancelPicker();
            try{
                request=services.requestTree(result->{
                    cancelPicker();
                    if(!active.get())return;
                    if(result.readable()&&result.tree()!=null)state.openTree(result.tree());
                    else status.setText(zh?"未获得文件夹读取权限":"Folder read permission not granted");
                });
            }catch(RuntimeException e){status.setText(zh?"文件夹选择器不可用":"Folder picker unavailable");}
        });
        bookmarks.setOnClickListener(v -> {
            try {
                var entries = new JSONArray(config.snapshot().values().text("bookmarks","[]"));
                var labels = new ArrayList<String>();
                for (int index=0; index<entries.length(); index++) {
                    labels.add(entries.getJSONObject(index).getString("label"));
                }
                boolean canBookmark = state.tree != null && !state.path.isEmpty();
                if (labels.isEmpty() && !canBookmark) {
                    status.setText(zh?"\u8fd8\u6ca1\u6709\u6536\u85cf":"No bookmarks");
                    return;
                }
                var dialog = ui.dialog(zh?"\u6536\u85cf":"Bookmarks","").setMessage(null);
                if (!labels.isEmpty()) dialog.setItems(labels.toArray(new String[0]), (d, index) -> {
                    JSONObject selected = entries.optJSONObject(index);
                    if (selected == null) return;
                    ui.dialog(labels.get(index),"")
                        .setPositiveButton(zh?"\u6253\u5f00":"Open",(choice, button)->{
                            var folders = selected.optJSONArray("path");
                            var path = new ArrayList<Uri>();
                            if (folders != null) for (int j=0;j<folders.length();j++) {
                                path.add(Uri.parse(folders.optString(j)));
                            }
                            state.openLocation(Uri.parse(selected.optString("tree")),path);
                        })
                        .setNeutralButton(zh?"\u79fb\u9664\u6536\u85cf":"Remove bookmark",(choice, button)->
                            saveBookmark(page,status,zh,null,selected.optString("document")))
                        .show();
                });
                if (canBookmark) dialog.setPositiveButton(zh?"\u6536\u85cf\u5f53\u524d\u6587\u4ef6\u5939":"Bookmark current folder",(d, button)->{
                    Uri document = state.path.peekLast();
                    if (document == null || state.tree == null) return;
                    try {
                        var savedPath = new JSONArray();
                        for (Uri folder : state.path) savedPath.put(folder.toString());
                        var item = new JSONObject().put("tree",state.tree.toString())
                            .put("path",savedPath).put("document",document.toString())
                            .put("label",DocumentsContract.getDocumentId(document));
                        saveBookmark(page,status,zh,item,document.toString());
                    } catch (Exception e) {
                        status.setText(zh?"\u65e0\u6cd5\u4fdd\u5b58\u6536\u85cf":"Could not save bookmark");
                    }
                });
                dialog.show();
            } catch (Exception e) {
                status.setText(zh?"\u65e0\u6cd5\u8bfb\u53d6\u6536\u85cf":"Could not read bookmarks");
            }
        });
        back.setOnClickListener(v->{if(state.path.size()>1){state.path.removeLast();state.load();}});
        refresh.setOnClickListener(v->state.load());
        paste.setOnClickListener(v -> state.paste(false,null));
        create.setOnClickListener(v->{
            Uri parent=state.path.peekLast();if(parent==null)return;
            var input=ui.search(zh?"文件夹名称":"Folder name");
            ui.dialog(zh?"新建文件夹":"New folder","").setView(input).setPositiveButton(android.R.string.ok,(d,w)->{
                String name=input.getText().toString();
                state.mutate(fs->{try{fs.createDirectory(parent,name);}catch(Exception e){throw new IllegalStateException(e);}});
            }).show();
        });
        search.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){state.render();}
            public void afterTextChanged(android.text.Editable s){}
        });
        list.setOnItemClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=state.shown.size())return;
            var item=state.shown.get(pos);
            if(item.directory()){state.path.addLast(item.uri());state.load();return;}
            try{context.startActivity(services.openTree(context,state.tree).openIntent(item));}
            catch(RuntimeException e){status.setText(zh?"没有可用的文件查看器":"No file viewer available");}
        });
        list.setOnItemLongClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=state.shown.size())return false;
            var item=state.shown.get(pos);
            List<String> choices=new ArrayList<>();
            if(item.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME))choices.add(zh?"重命名":"Rename");
            if(item.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE))choices.add(zh?"删除":"Delete");
            String copy = zh?"\u590d\u5236":"Copy";
            String move = zh?"\u79fb\u52a8":"Move";
            String zip = zh?"压缩为 ZIP":"Compress to ZIP";
            String props = zh?"属性":"Properties";
            choices.add(copy);
            choices.add(zip);
            choices.add(props);
            String extract=zh?"解压 ZIP":"Extract ZIP";
            String browse=zh?"浏览 ZIP":"Browse ZIP";
            if(!item.directory()&&("application/zip".equals(item.mime())||
                item.name().toLowerCase(Locale.ROOT).endsWith(".zip"))){
                choices.add(browse);
                choices.add(extract);
            }
            if(item.supports(DocumentsContract.Document.FLAG_SUPPORTS_MOVE) ||
                item.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE))choices.add(move);
            if(choices.isEmpty())return false;
            ui.dialog(item.name(),"").setMessage(null).setItems(choices.toArray(new String[0]),(d,w)->{
                String action=choices.get(w);
                if (action.equals(browse)) {
                    Uri sourceParent=state.path.peekLast();
                    if(sourceParent!=null&&state.tree!=null)browseZip(context,ui,page,status,state.tree,sourceParent,item,zh);
                } else if (action.equals(zip) || action.equals(extract)) {
                    Uri sourceParent = state.path.peekLast();
                    Uri sourceTree = state.tree;
                    if(sourceParent==null||sourceTree==null)return;
                    state.mutate(fs->{
                        try{
                            if(action.equals(extract))extractZip(context,sourceTree,sourceParent,item);
                            else createZip(context,sourceTree,sourceParent,item);
                        }
                        catch(java.io.IOException e){throw new IllegalStateException(e);}
                    });
                } else if (action.equals(copy) || action.equals(move)) {
                    Uri sourceParent = state.path.peekLast();
                    if (sourceParent == null || state.tree == null) return;
                    state.pending = new Transfer(state.tree, sourceParent, item, action.equals(move));
                    paste.setEnabled(true);
                    status.setText(zh?"\u8bf7\u6253\u5f00\u76ee\u6807\u6587\u4ef6\u5939\u540e\u7c98\u8d34":"Open the destination folder and tap Paste");
                } else if(action.equals(props)){
                    String sizeText=item.bytes()<0?"—":(item.bytes()+" B ("+item.bytes()/1024+" KiB)");
                    String timeText=item.modified()>0
                        ?new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.getDefault()).format(new java.util.Date(item.modified()))
                        :"—";
                    String docId;
                    try{docId=DocumentsContract.getDocumentId(item.uri());}catch(Exception e){docId=item.uri().toString();}
                    String message=(zh?"名称：":"Name: ")+item.name()
                        +(zh?"\n类型：":"\nType: ")+(item.directory()?(zh?"文件夹":"Folder"):(item.mime()==null?"—":item.mime()))
                        +(zh?"\n大小：":"\nSize: ")+sizeText
                        +(zh?"\n修改时间：":"\nModified: ")+timeText
                        +(zh?"\n文档 ID：":"\nDocument ID: ")+docId
                        +(zh?"\nURI：":"\nURI: ")+item.uri();
                    ui.dialog(item.name(),message)
                        .setPositiveButton(zh?"复制信息":"Copy",(dd,ww)->{
                            var clipboard=(android.content.ClipboardManager)context.getSystemService(Context.CLIPBOARD_SERVICE);
                            if(clipboard!=null)clipboard.setPrimaryClip(android.content.ClipData.newPlainText("YFiles",message));
                            status.setText(zh?"已复制文件信息":"File info copied");
                        })
                        .setNegativeButton(android.R.string.cancel,null).show();
                } else if(action.equals(zh?"重命名":"Rename")){
                    var input=ui.search(zh?"新名称":"New name");input.setText(item.name());
                    ui.dialog(item.name(),"").setView(input).setPositiveButton(android.R.string.ok,(dd,ww)->{
                        String name=input.getText().toString();
                        state.mutate(fs->{try{fs.rename(item,name);}catch(Exception e){throw new IllegalStateException(e);}});
                    }).show();
                }else{
                    ui.dialog(zh?"确认删除":"Confirm deletion",item.name()+"\n"+(zh?"文件夹中的内容也可能被删除。":"Folder contents may also be deleted."))
                        .setPositiveButton(android.R.string.ok,(dd,ww)->state.mutate(fs->{try{fs.delete(item);}catch(Exception e){throw new IllegalStateException(e);}})).show();
                }
            }).show();return true;
        });
        var pickerCard=ui.card(page);
        pickerCard.addView(ui.label(zh?"系统文件选择器增强（目标应用）":"System file picker enhancement (target apps)"));
        pickerCard.addView(ui.summary(zh
            ?"为列出的目标应用注入 DocumentsUI 默认排序，并给 OPEN_DOCUMENT / GET_CONTENT / OPEN_DOCUMENT_TREE / CREATE_DOCUMENT 意图补充仅本地、多选与初始目录。失败保持系统原行为。"
            :"Injects DocumentsUI default sort for listed target apps and adds local-only, multi-select and initial URI extras to OPEN_DOCUMENT / GET_CONTENT / OPEN_DOCUMENT_TREE / CREATE_DOCUMENT intents. Fails open."));
        var pickerValues=config.snapshot().values();
        var pickerTargets=ui.search(zh?"目标应用包名（逗号分隔，含 com.android.documentsui）":"Target packages (comma-separated, include com.android.documentsui)");
        pickerTargets.setText(pickerValues.text("targets",""));
        var sortValues=List.of("system","name","date","size","type");
        var pickerSort=ui.choices(List.of(zh?"排序：跟随系统":"Sort: system",zh?"按名称":"By name",zh?"按日期":"By date",zh?"按大小":"By size",zh?"按类型":"By type"));
        pickerSort.setSelection(Math.max(0,sortValues.indexOf(pickerValues.text("sort","system"))));
        var directionValues=List.of("system","ascending","descending");
        var pickerDirection=ui.choices(List.of(zh?"方向：跟随系统":"Direction: system",zh?"升序":"Ascending",zh?"降序":"Descending"));
        pickerDirection.setSelection(Math.max(0,directionValues.indexOf(pickerValues.text("direction","system"))));
        var localOnly=ui.switchControl(zh?"仅本地文件（EXTRA_LOCAL_ONLY）":"Local files only (EXTRA_LOCAL_ONLY)",pickerValues.flag("localOnly",false));
        var allowMultiple=ui.switchControl(zh?"允许选择多个文件（EXTRA_ALLOW_MULTIPLE）":"Allow multiple selection (EXTRA_ALLOW_MULTIPLE)",pickerValues.flag("allowMultiple",false));
        var initialUri=ui.search(zh?"初始目录 content:// URI（可留空）":"Initial folder content:// URI (optional)");
        initialUri.setText(pickerValues.text("initialUri",""));
        var pickerStatus=ui.summary("");
        pickerCard.addView(pickerTargets);pickerCard.addView(pickerSort);pickerCard.addView(pickerDirection);
        pickerCard.addView(localOnly);pickerCard.addView(allowMultiple);pickerCard.addView(initialUri);
        pickerCard.addView(ui.button(zh?"保存选择器增强配置":"Save picker enhancement",()->{
            String rawTargets=pickerTargets.getText().toString().trim();
            if(rawTargets.length()>1024||!rawTargets.matches("[A-Za-z0-9_.,;:\\s]*")){pickerStatus.setText(zh?"目标包名无效":"Invalid target packages");return;}
            String uri=initialUri.getText().toString().trim();
            if(!uri.isEmpty()&&!(uri.startsWith("content://")&&uri.length()<=2048)){pickerStatus.setText(zh?"初始目录必须是 content:// URI":"Initial URI must be content://");return;}
            Map<String,Object> changes=new LinkedHashMap<>();
            changes.put("targets",rawTargets);
            changes.put("sort",sortValues.get(Math.max(0,pickerSort.getSelectedItemPosition())));
            changes.put("direction",directionValues.get(Math.max(0,pickerDirection.getSelectedItemPosition())));
            changes.put("localOnly",localOnly.isChecked());
            changes.put("allowMultiple",allowMultiple.isChecked());
            changes.put("initialUri",uri);
            try{worker.submit(()->{
                try{
                    var cur=config.refresh();
                    if(config.patch(cur.revision(),changes)==YConfigStore.Result.STALE)throw new IllegalStateException("settings busy");
                    services.events().publish("yfiles",com.yagay.common.sdk.plugin.hosted.YHostedTargetContext.REFRESH_TOPIC,"changed");
                    pickerStatus.post(()->pickerStatus.setText(zh?"已保存；请在 YPlugs 检查作用域并重启目标进程":"Saved; check scope and restart target process"));
                }catch(Exception e){pickerStatus.post(()->pickerStatus.setText(zh?"保存失败":"Save failed"));}
                return null;
            });}catch(RuntimeException busy){pickerStatus.setText(zh?"任务繁忙":"Busy");}
        }));
        pickerCard.addView(pickerStatus);
        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){}
            public void onViewDetachedFromWindow(View v){cancelPicker();state.generation.incrementAndGet();}
        });
        String saved=config.snapshot().values().text("tree","");
        if(!saved.isEmpty())state.tree=Uri.parse(saved);
        page.post(state::load);return page;
    }
}
