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
import com.yagay.common.services.hosted.YHostedServices;
import com.yagay.common.services.hosted.YHostedDocumentTree;
import java.util.*;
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
    @Override public AutoCloseable start(Context application,YCommon common)throws Exception{
        this.common=common;services=common.services().require(YHostedServices.class);
        config=services.config("yfiles",Map.of("tree",""));
        worker=new YTaskScope("yfiles",1,8);active.set(true);
        return ()->{active.set(false);cancelPicker();worker.close();};
    }
    private synchronized void cancelPicker(){
        if(request!=null){try{request.close();}catch(Exception ignored){}request=null;}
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
        var refresh=ui.button(zh?"刷新":"Refresh",()->{});
        controls.addView(status);controls.addView(open);controls.addView(back);controls.addView(create);controls.addView(refresh);controls.addView(search);
        ui.body(page,list);
        class State {
            Uri tree;
            final Deque<Uri> path=new ArrayDeque<>();
            List<YHostedDocumentTree.Item> rows=Collections.emptyList(),shown=Collections.emptyList();
            final AtomicLong generation=new AtomicLong();
            void render(){
                if(!active.get())return;
                String q=search.getText().toString().trim().toLowerCase(Locale.ROOT);
                shown=rows.stream().filter(i->i.name()!=null&&i.name().toLowerCase(Locale.ROOT).contains(q)).collect(java.util.stream.Collectors.toList());
                ui.setRows(list,shown.stream().map(i->(i.directory()?"▸ ":"")+i.name()+(i.directory()?"":("  ·  "+(i.bytes()<0?"—":i.bytes()/1024+" KiB")))).collect(java.util.stream.Collectors.toList()));
            }
            void load(){
                long serial=generation.incrementAndGet();
                Uri selected=tree;
                if(selected==null){status.setText(zh?"请选择文件夹":"Choose a folder");return;}
                Uri doc=path.peekLast();
                try{worker.submit(()->{
                    try{
                        var fs=new YHostedDocumentTree(context,selected);
                        Uri current=doc==null?fs.root():doc;
                        var items=fs.list(current);
                        page.post(()->{
                            if(!active.get()||generation.get()!=serial)return;
                            if(path.isEmpty())path.addLast(current);
                            rows=items;
                            status.setText(DocumentsContract.getDocumentId(current)+" · "+items.size());
                            back.setEnabled(path.size()>1);create.setEnabled(true);render();
                        });
                    }catch(Exception e){page.post(()->{
                        if(generation.get()==serial){rows=Collections.emptyList();render();status.setText(zh?"文件夹不可用，请重新授权":"Folder unavailable; select it again");}
                    });}
                    return null;
                });}catch(RuntimeException e){status.setText(zh?"任务繁忙":"Busy");}
            }
            void openTree(Uri chosen){
                tree=chosen;path.clear();rows=Collections.emptyList();render();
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
            void mutate(java.util.function.Consumer<YHostedDocumentTree> action){
                Uri selected=tree;
                if(selected==null)return;
                try{worker.submit(()->{
                    try{action.accept(new YHostedDocumentTree(context,selected));page.post(()->{if(active.get())load();});}
                    catch(Exception e){page.post(()->status.setText(zh?"操作失败，检查文件夹写入授权":"Operation failed; check write grant"));}
                    return null;
                });}catch(RuntimeException e){status.setText(zh?"任务繁忙":"Busy");}
            }
        }
        State state=new State();
        create.setEnabled(false);back.setEnabled(false);
        open.setOnClickListener(v->{
            cancelPicker();
            try{
                request=services.documents().requestTree(result->{
                    cancelPicker();
                    if(!active.get())return;
                    if(result.readable()&&result.tree()!=null)state.openTree(result.tree());
                    else status.setText(zh?"未获得文件夹读取权限":"Folder read permission not granted");
                });
            }catch(RuntimeException e){status.setText(zh?"文件夹选择器不可用":"Folder picker unavailable");}
        });
        back.setOnClickListener(v->{if(state.path.size()>1){state.path.removeLast();state.load();}});
        refresh.setOnClickListener(v->state.load());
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
            try{context.startActivity(new YHostedDocumentTree(context,state.tree).openIntent(item));}
            catch(RuntimeException e){status.setText(zh?"没有可用的文件查看器":"No file viewer available");}
        });
        list.setOnItemLongClickListener((parent,v,pos,id)->{
            if(pos<0||pos>=state.shown.size())return false;
            var item=state.shown.get(pos);
            List<String> choices=new ArrayList<>();
            if(item.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME))choices.add(zh?"重命名":"Rename");
            if(item.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE))choices.add(zh?"删除":"Delete");
            if(choices.isEmpty())return false;
            ui.dialog(item.name(),"").setMessage(null).setItems(choices.toArray(new String[0]),(d,w)->{
                String action=choices.get(w);
                if(action.equals(zh?"重命名":"Rename")){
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
        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View v){}
            public void onViewDetachedFromWindow(View v){cancelPicker();state.generation.incrementAndGet();}
        });
        String saved=config.snapshot().values().text("tree","");
        if(!saved.isEmpty())state.tree=Uri.parse(saved);
        page.post(state::load);return page;
    }
}
