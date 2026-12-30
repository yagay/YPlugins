package com.yagay.yplugins.ydownload

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import com.yagay.common.YHostedViews
import com.yagay.common.androidx.YHostedBackgroundWorker
import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.plugin.hosted.YHostedPlugin
import com.yagay.common.sdk.plugin.hosted.YHostedPluginAccess
import com.yagay.common.sdk.plugin.hosted.YHostedTargetSpec
import com.yagay.common.services.hosted.YHostedServices
import com.yagay.yplugins.ydownload.api.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class DownloadPlugin:YHostedPlugin {
    private lateinit var repository:YDownloadRepository
    private lateinit var settings:YDownloadSettingsRepository
    private lateinit var engine:YDownloadEngine
    private lateinit var services:YHostedServices
    private lateinit var scope:CoroutineScope
    private lateinit var metadata:YDownloadMetadataFetcher
    @Volatile private var active=false
    @Volatile private var treeRequest:AutoCloseable?=null
    @Synchronized private fun cancelTreeRequest(){
        try{treeRequest?.close()}catch(_:Exception){}
        treeRequest=null
    }
    override fun start(application:Context,common:YCommon, access: YHostedPluginAccess):AutoCloseable{
        services=YHostedServices.forPlugin(common, access)
        settings=YDownloadSettingsRepository(services.config("ydownload",YDownloadSettingsRepository.schema()))
        repository=YDownloadRepository(application)
        val client=services.streamingHttp()
        metadata=YDownloadMetadataFetcher(client)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        engine=YDownloadEngine(application,repository,settings,client,TransferLog(common),
            { services.capabilityGranted("documents") }) { settings.patch() }
        try {
            YHostedBackgroundWorker.register(application, access) { engine.awaitQueue() }
        } catch (error: Exception) {
            runBlocking { scope.coroutineContext[Job]?.cancelAndJoin(); engine.close() }
            repository.close()
            throw error
        }
        active=true
        scope.launch {
            repository.refresh()
            repository.restartable().forEach{engine.start(it.id)}
            while(isActive){
                val now=System.currentTimeMillis()
                repository.items.value.filter{it.state==YDownloadState.Scheduled&&(it.scheduledAtMillis?:Long.MAX_VALUE)<=now}
                    .forEach{engine.start(it.id)}
                engine.pumpQueue()
                delay(5000)
            }
        }
        return AutoCloseable{
            active=false
            cancelTreeRequest()
            try {
                runBlocking {
                    withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.cancelAndJoin() }
                    engine.close()
                    engine.stopDelegatedDownloads()
                }
            } finally {
                repository.close()
            }
        }
    }
    override fun targetHooks():List<YHostedTargetSpec>{
        if(!::settings.isInitialized)return emptyList()
        val value=settings.settings.value
        val patch=settings.patch()
        if(!settings.systemPatchEnabled())return emptyList()
        val targets=value.targets.split(',', ';', ' ', '\t', '\n').map{it.trim()}.filter{it.isNotEmpty()}
        val packages=(targets.map{it.substringBefore(':')}+patch.throttleRules.keys).distinct().take(32)
        if(packages.isEmpty())return emptyList()
        val base=mapOf(
            "enabled" to "true",
            "allowMetered" to patch.allowMetered.toString(),
            "allowRoaming" to patch.allowRoaming.toString(),
            "forceCompletionNotification" to patch.forceCompletionNotification.toString(),
            "requireCharging" to patch.requireCharging.toString(),
            "requireDeviceIdle" to patch.requireDeviceIdle.toString())
        return packages.map{pkg->
            val config=base.toMutableMap()
            patch.throttleRules[pkg]?.let{config["throttleMaxPerMinute"]=it.toString()}
            YHostedTargetSpec(pkg.substringBefore(':'),pkg,DownloadTarget::class.java.name,config)
        }
    }
    private fun requestEditor(
        ui: YHostedViews,
        parent: android.widget.LinearLayout,
        word: (String, String) -> String,
        initial: YDownloadItem? = null,
    ): (String, YDownloadBackend, String?) -> DownloadRequestHeaders {
        val referer=ui.search("Referer")
        val agent=ui.search(word("User-Agent（留空用默认）","User-Agent (blank uses default)"))
        val cookies=ui.search("Cookie")
        val username=ui.search(word("HTTP Basic 用户名","HTTP Basic username"))
        val password=ui.search(word("HTTP Basic 密码","HTTP Basic password"))
        val headers=ui.search(word("每行一个请求头：名称: 值","One header per line: Name: Value"))
        for(secret in listOf(cookies,password)){
            secret.inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            secret.isSaveEnabled=false
        }
        headers.setSingleLine(false)
        headers.inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        headers.isSaveEnabled=false
        if(initial!=null){
            referer.setText(initial.referer)
            agent.setText(initial.userAgent)
            cookies.setText(initial.cookies)
            username.setText(initial.username)
            password.setText(initial.password)
            headers.setText(initial.customHeaders.entries.joinToString("\n"){ (name,value)->"$name: $value" })
        }
        parent.addView(ui.label(word(
            "高级请求使用 HTTPS 私有下载，且不会跟随重定向。",
            "Advanced requests use private HTTPS downloads without redirects."
        )))
        listOf(referer,agent,cookies,username,password,headers).forEach{ parent.addView(it) }
        return { url, backend, defaultAgent ->
            validateDownloadRequestHeaders(url,backend,DownloadRequestHeaders(
                referer.text.toString().trim().ifBlank{null},
                agent.text.toString().trim().ifBlank{defaultAgent},
                cookies.text.toString().trim().ifBlank{null},
                username.text.toString().ifBlank{null},
                password.text.toString().ifEmpty{null},
                parseRequestHeaders(headers.text.toString()),
            ))
        }
    }

    private fun safeName(name:String):String{
        val result=name.trim().replace(Regex("[/\\\\\\p{Cntrl}]"),"_").take(180)
        require(result.isNotEmpty()&&result!="."&&result!="..")
        return result
    }
    override fun createPage(context:Context):View{
        val zh=context.resources.configuration.locales[0].language=="zh"
        fun word(c:String,e:String)=if(zh)c else e
        val ui=YHostedViews(context)
        val page=ui.page()
        val header=ui.card(page)
        val status=ui.summary(word("本地下载任务","Local download tasks"))
        header.addView(status)
        val mode=ui.choices(listOf(word("任务列表","Tasks"),word("新建任务","New task"),word("下载设置","Settings")))
        header.addView(mode)
        val taskPage=ui.page()
        val taskControls=ui.card(taskPage)
        val search=ui.search(word("搜索文件名","Search filename"))
        taskControls.addView(search)
        val tabs=YDownloadTab.entries.toList()
        val filter=ui.choices(listOf(word("全部","All"),word("下载中","Downloading"),word("等待","Pending"),word("队列","Queue"),word("已完成","Finished"),word("失败","Error"),word("定时","Scheduled")))
        taskControls.addView(filter)
        val sort=ui.choices(listOf(word("排序：最新添加","Sort: newest added"),word("排序：最早添加","Sort: oldest added"),word("排序：文件名 A-Z","Sort: name A-Z"),word("排序：文件名 Z-A","Sort: name Z-A")))
        taskControls.addView(sort)
        val stats=ui.summary("")
        taskControls.addView(stats)
        val list=ui.list()
        ui.body(taskPage,list)
        var shown=emptyList<YDownloadItem>()
        fun human(bytes:Long):String{
            val units=arrayOf("B","KiB","MiB","GiB","TiB")
            var value=bytes.coerceAtLeast(0L).toDouble(); var index=0
            while(value>=1024.0&&index<units.size-1){value/=1024.0;index++}
            return if(index==0)"${value.toLong()} ${units[index]}" else String.format(java.util.Locale.US,"%.1f %s",value,units[index])
        }
        fun refresh(){
            val all=repository.items.value
            val filtered=all.forTab(tabs[filter.selectedItemPosition.coerceAtLeast(0)],search.text.toString())
            shown=when(sort.selectedItemPosition.coerceAtLeast(0)){
                1->filtered.sortedBy{it.addedAtMillis}
                2->filtered.sortedBy{it.fileName.lowercase()}
                3->filtered.sortedByDescending{it.fileName.lowercase()}
                else->filtered.sortedByDescending{it.addedAtMillis}
            }
            ui.setRows(list,shown.map{
                val progress=it.progress?.let{p->" · "+(p*100).toInt()+"%"}?:""
                val eta=if(it.state==YDownloadState.Downloading&&it.etaSeconds>0)" · ETA "+it.etaSeconds+"s" else ""
                "${it.fileName}\n${it.backend} · ${it.state}$progress · ${human(it.downloadedBytes)} · ${human(it.speedBytesPerSecond)}/s$eta"
            })
            val downloading=all.count{it.state==YDownloadState.Downloading||it.state==YDownloadState.Connecting}
            val pending=all.count{it.state==YDownloadState.Pending||it.state==YDownloadState.Scheduled}
            val completed=all.count{it.state==YDownloadState.Completed}
            val failed=all.count{it.state==YDownloadState.Failed}
            val speed=all.sumOf{it.speedBytesPerSecond}
            val downloaded=all.sumOf{it.downloadedBytes}
            val base=context.getExternalFilesDir(null)?.absolutePath?:context.filesDir.absolutePath
            val stat=runCatching{android.os.StatFs(base)}.getOrNull()
            val free=stat?.availableBytes?:0L
            val total=stat?.totalBytes?:0L
            stats.text=word("共 ","Total ")+all.size+word(" 个任务 · 下载中 "," · active ")+downloading+
                word(" · 等待 "," · pending ")+pending+word(" · 已完成 "," · done ")+completed+
                word(" · 失败 "," · failed ")+failed+"\n"+word("已下载 ","Downloaded ")+human(downloaded)+
                word(" · 当前速度 "," · speed ")+human(speed)+"/s\n"+
                word("下载目录：","Download folder: ")+(settings.settings.value.defaultTreeUri?.ifBlank{null}?:"(default)")+"\n"+
                word("可用空间：","Free space: ")+human(free)+" / "+human(total)
            status.text=word("任务：","Tasks: ")+all.size+word(" · 显示 "," · shown ")+shown.size
        }
        taskControls.addView(ui.button(word("刷新","Refresh")){refresh()})
        fun action(block:suspend ()->Unit){
            if(!active)return
            scope.launch{
                try{block();page.post{if(active)refresh()}}
                catch(e:CancellationException){throw e}
                catch(e:Exception){page.post{status.text=word("操作失败","Operation failed")}}
            }
        }
        taskControls.addView(ui.button(word("全部暂停","Pause all")){
            val targets=repository.items.value.filter{it.state==YDownloadState.Downloading||it.state==YDownloadState.Connecting||it.state==YDownloadState.Pending||it.state==YDownloadState.Scheduled}
            if(targets.isEmpty()){status.text=word("没有可暂停的任务","No active tasks");return@button}
            action{targets.forEach{engine.pause(it.id)}}
        })
        taskControls.addView(ui.button(word("全部继续","Resume all")){
            val targets=repository.items.value.filter{it.state==YDownloadState.Paused||it.state==YDownloadState.Failed||it.state==YDownloadState.Cancelled}
            if(targets.isEmpty()){status.text=word("没有可继续的任务","No resumable tasks");return@button}
            action{targets.forEach{engine.start(it.id)}}
        })
        taskControls.addView(ui.button(word("重试失败任务","Retry failed")){
            val targets=repository.items.value.filter{it.state==YDownloadState.Failed}
            if(targets.isEmpty()){status.text=word("没有失败任务","No failed tasks");return@button}
            action{targets.forEach{engine.start(it.id)}}
        })
        taskControls.addView(ui.button(word("清理已完成","Clear completed")){
            val targets=repository.items.value.filter{it.state==YDownloadState.Completed}
            if(targets.isEmpty()){status.text=word("没有已完成任务","No completed tasks");return@button}
            ui.dialog(word("清理已完成任务？","Clear completed tasks?"),word("将删除 ","Removes ")+targets.size+word(" 个已完成任务及其文件。"," completed tasks and their files."))
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(android.R.string.ok){_,_->action{targets.forEach{engine.remove(it,true)}}}.show()
        })
        taskControls.addView(ui.button(word("清理已完成和已取消","Clear completed and cancelled")){
            val targets=repository.items.value.filter{it.state==YDownloadState.Completed||it.state==YDownloadState.Cancelled}
            if(targets.isEmpty()){status.text=word("没有可清理任务","Nothing to clear");return@button}
            ui.dialog(word("清理已完成和已取消任务？","Clear completed and cancelled tasks?"),word("将删除 ","Removes ")+targets.size+word(" 个任务及其文件。"," tasks and their files."))
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(android.R.string.ok){_,_->action{targets.forEach{engine.remove(it,true)}}}.show()
        })
        taskControls.addView(ui.button(word("从剪贴板 / 文本导入 URL","Import URLs from clipboard / text")){
            val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val pasted=clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            val input=ui.search(word("每行一个 URL（最多 20 个）","One URL per line (max 20)"))
            input.setSingleLine(false);input.setMinLines(4);input.setText(pasted)
            ui.dialog(word("批量导入下载链接","Import download URLs"),"").setView(input)
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(word("导入","Import")){_,_->
                    val urls=input.text.toString().lines().map{it.trim()}.filter{it.isNotEmpty()}.distinct().take(20)
                    if(urls.isEmpty()){status.text=word("没有有效 URL","No URLs");return@setPositiveButton}
                    val cfg=settings.settings.value
                    val backendChoice=cfg.defaultBackend
                    action{
                        var added=0
                        for(address in urls){
                            val parsed=address.toHttpUrlOrNull()?:continue
                            if(parsed.username.isNotEmpty()||parsed.password.isNotEmpty())continue
                            val title=safeName(parsed.pathSegments.lastOrNull()?.ifBlank{null}?:"download")
                            val id=repository.add(YDownloadRequest(backend=backendChoice,url=address,fileName=title,
                                destinationTreeUri=cfg.defaultTreeUri,threadCount=cfg.defaultThreadCount),false)
                            engine.start(id);added++
                        }
                        page.post{status.text=word("已导入 ","Imported ")+added+word(" 个任务"," tasks")}
                    }
                }.show()
        })
        taskControls.addView(ui.button(word("导出任务列表","Export task list")){
            val all=repository.items.value
            if(all.isEmpty()){status.text=word("暂无任务","No tasks");return@button}
            val array=org.json.JSONArray()
            all.take(200).forEach{it->
                array.put(org.json.JSONObject()
                    .put("fileName",it.fileName).put("state",it.state.name)
                    .put("backend",it.backend.name).put("downloadedBytes",it.downloadedBytes)
                    .put("totalBytes",it.totalBytes).put("url",it.url)
                    .put("outputUri",it.outputUri?:org.json.JSONObject.NULL)
                    .put("sha256",it.sha256?:org.json.JSONObject.NULL)
                    .put("error",it.errorMessage?:org.json.JSONObject.NULL)
                    .put("addedAt",it.addedAtMillis))
            }
            val full=array.toString(2)
            val preview=if(full.length>12000)full.take(12000)+"\n…" else full
            ui.dialog(word("任务列表 JSON","Task list JSON"),preview)
                .setPositiveButton(word("复制","Copy")){_,_->
                    val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("YDownload tasks",full))
                    status.text=word("已复制任务列表","Task list copied")
                }
                .setNegativeButton(android.R.string.cancel,null).show()
        })
        list.setOnItemClickListener{_,_,position,_->
            val item=shown.getOrNull(position)?:return@setOnItemClickListener
            val labels=listOf(word("启动 / 继续","Start / resume"),word("暂停","Pause"),word("取消任务","Cancel"),word("查看详情","Details"),word("打开文件","Open file"),word("删除任务及文件","Delete task and file"),word("仅删除任务（保留文件）","Delete task only (keep file)"),word("分享文件","Share file"),word("复制下载链接","Copy download URL"),word("打开保存文件夹","Open output folder"),word("重新下载","Download again"))
            val actions=if(item.canEditRequest()) labels+word("编辑请求","Edit request") else labels
            ui.dialog(item.fileName,"").setMessage(null).setItems(actions.toTypedArray()){_,which->
                when(which){
                    0->if(item.state!=YDownloadState.Completed&&item.state!=YDownloadState.Cancelled)engine.start(item.id)
                    1->action{engine.pause(item.id)}
                    2->action{engine.cancel(item.id)}
                    6->ui.dialog(word("仅删除任务？","Delete task only?"),item.fileName).setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok){_,_->action{engine.remove(item,false)}}.show()
                    7->try{
                        val uri=Uri.parse(requireNotNull(item.outputUri))
                        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(item.mimeType.ifBlank{"*/*"}).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),word("分享文件","Share file")))
                    }catch(e:Exception){status.text=word("文件不可分享","File unavailable")}
                    8->{
                        val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("YDownload URL",item.url))
                        status.text=word("已复制下载链接","Download URL copied")
                    }
                    9->try{
                        val uri=Uri.parse(item.destinationTreeUri?:requireNotNull(item.outputUri))
                        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"vnd.android.document/directory").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }catch(e:Exception){status.text=word("无法打开保存文件夹","Output folder unavailable")}
                    10->action{
                        val id=repository.add(YDownloadRequest(backend=item.backend,url=item.url,fileName=item.fileName,mimeType=item.mimeType,
                            totalBytes=-1L,supportsRanges=item.supportsRanges,userAgent=item.userAgent,referer=item.referer,cookies=item.cookies,
                            username=item.username,password=item.password,customHeaders=item.customHeaders,destinationTreeUri=item.destinationTreeUri,
                            threadCount=item.threadCount,speedLimitBytesPerSecond=item.speedLimitBytesPerSecond),false)
                        engine.start(id)
                    }
                    11->{
                        val editor=ui.page()
                        val read=requestEditor(ui,editor,::word,item)
                        val scroll=ui.scroll(editor)
                        val dialog=ui.dialog(word("编辑请求","Edit request"),"")
                            .setView(scroll)
                            .setPositiveButton(android.R.string.ok,null)
                            .setNegativeButton(android.R.string.cancel,null)
                            .show()
                        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener{button->
                            val request=runCatching{read(item.url,item.backend,null)}.getOrElse{
                                status.text=word("检查请求字段及 HTTPS 和私有下载设置",
                                    "Check request fields, HTTPS and private backend settings")
                                return@setOnClickListener
                            }
                            button.isEnabled=false
                            scope.launch{
                                try{
                                    engine.editRequest(item.id,request)
                                    if(active){dialog.dismiss();refresh()}
                                }catch (cancel:CancellationException){
                                    throw cancel
                                }catch (_:Exception){
                                    if(active){
                                        status.text=word("任务已开始或无法编辑","Task has started or cannot be edited")
                                        dialog.dismiss()
                                    }
                                }
                            }
                        }
                    }
                    3->{
                        val size=if(item.totalBytes>0)human(item.totalBytes) else "—"
                        val progress=item.progress?.let{(it*100).toInt().toString()+"%"}?:"—"
                        val eta=if(item.etaSeconds>0)item.etaSeconds.toString()+"s" else "—"
                        val detail=word("文件名：","File: ")+item.fileName+"\n"+
                            word("状态：","State: ")+item.state+"\n"+
                            word("后端：","Backend: ")+item.backend+"\n"+
                            word("进度：","Progress: ")+progress+" ("+human(item.downloadedBytes)+" / "+size+")\n"+
                            word("速度：","Speed: ")+human(item.speedBytesPerSecond)+"/s · ETA "+eta+"\n"+
                            word("线程：","Threads: ")+item.threadCount+" · "+word("重试：","Retries: ")+item.retryCount+"\n"+
                            word("限速：","Speed limit: ")+(if(item.speedLimitBytesPerSecond>0)human(item.speedLimitBytesPerSecond)+"/s" else word("不限","unlimited"))+"\n"+
                            word("定时开始：","Scheduled: ")+(item.scheduledAtMillis?.let{java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",java.util.Locale.US).format(java.util.Date(it))}?:"—")+"\n"+
                            word("自定义请求头：","Custom headers: ")+(if(item.customHeaders.isEmpty())"—" else item.customHeaders.entries.joinToString("; "){it.key})+"\n"+
                            word("URL：","URL: ")+item.url+"\n"+
                            word("保存位置：","Output: ")+(item.outputUri?:"—")+"\n"+
                            "SHA-256: "+(item.sha256?:"—")+"\n"+
                            (item.errorMessage?.let{word("错误：","Error: ")+it+"\n"}?:"")
                        ui.dialog(item.fileName,detail)
                            .setPositiveButton(word("复制详情","Copy details")){_,_->
                                val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("YDownload task",detail))
                                status.text=word("已复制任务详情","Task details copied")
                            }
                            .setNegativeButton(android.R.string.cancel,null).show()
                    }
                    4->try{
                        val uri=Uri.parse(requireNotNull(item.outputUri))
                        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,item.mimeType.ifBlank{"*/*"}).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }catch(e:Exception){status.text=word("文件不可打开","File unavailable")}
                    5->ui.dialog(word("删除文件？","Delete file?"),item.fileName).setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok){_,_->action{engine.remove(item,true)}}.show()
                }
            }.show()
        }
        val form=ui.page()
        val input=ui.card(form)
        val url=ui.search("https://…")
        val name=ui.search(word("文件名（可自动获取）","Filename (automatic if blank)"))
        val backend=ui.choices(listOf(word("系统下载","System DownloadManager"),word("私有多线程下载","Private segmented download")))
        backend.setSelection(if(settings.settings.value.defaultBackend==YDownloadBackend.System)0 else 1)
        val threads=ui.search(word("线程数 1–16","Threads 1–16"));threads.setText(settings.settings.value.defaultThreadCount.toString())
        val limit=ui.search(word("任务限速 KiB/s，0 不限","Task speed limit KiB/s, 0 unlimited"));limit.setText("0")
        val minutes=ui.search(word("多少分钟后开始，0 立即","Start after minutes, 0 now"));minutes.setText("0")
        listOf(url,name,backend,threads,limit,minutes).forEach{input.addView(it)}
        val advanced=ui.card(input)
        advanced.visibility=View.GONE
        input.addView(ui.button(word("高级请求设置","Advanced request settings")){
            advanced.visibility=if(advanced.visibility==View.GONE) View.VISIBLE else View.GONE
        })
        var requestFields=requestEditor(ui,advanced,::word)
        val add=ui.button(word("加入下载任务","Add download")){
            val address=url.text.toString().trim()
            val parsed=address.toHttpUrlOrNull()
            val filename=name.text.toString()
            val threadCount=threads.text.toString().toIntOrNull()
            val speed=limit.text.toString().toLongOrNull()
            val delayMinutes=minutes.text.toString().toLongOrNull()
            if(parsed==null||parsed.username.isNotEmpty()||parsed.password.isNotEmpty()||threadCount==null||threadCount !in 1..16||speed==null||speed !in 0..1_000_000||delayMinutes==null||delayMinutes !in 0..10080){
                status.text=word("请检查下载地址及参数","Check URL and parameters");return@button
            }
            val selected=if(backend.selectedItemPosition==0)YDownloadBackend.System else YDownloadBackend.Private
            val config=settings.settings.value
            val request=runCatching{ requestFields(address,selected,config.defaultUserAgent.ifBlank{null}) }.getOrElse{
                status.text=word("检查请求字段及 HTTPS 和私有下载设置","Check request fields, HTTPS and private backend settings")
                return@button
            }
            status.text=word("读取下载信息…","Reading download metadata…")
            action{
                val info=metadata.fetch(address,request.referer,request.userAgent,request.cookies,request.username,request.password,request.custom).getOrNull()
                val title=safeName(filename.ifBlank{info?.fileName?:parsed.pathSegments.lastOrNull().orEmpty().ifBlank{"download"}})
                val id=repository.add(YDownloadRequest(backend=selected,url=address,fileName=title,mimeType=info?.mimeType.orEmpty(),
                    totalBytes=info?.totalBytes?:-1L,supportsRanges=info?.supportsRanges?:false,userAgent=request.userAgent,referer=request.referer,cookies=request.cookies,
                    username=request.username,password=request.password,customHeaders=request.custom,
                    destinationTreeUri=config.defaultTreeUri,threadCount=threadCount,speedLimitBytesPerSecond=speed*1024,
                    scheduledAtMillis=if(delayMinutes>0)System.currentTimeMillis()+delayMinutes*60000 else null),false)
                if(delayMinutes==0L)engine.start(id)
                page.post{
                    advanced.removeAllViews()
                    requestFields=requestEditor(ui,advanced,::word)
                    advanced.visibility=View.GONE
                    mode.setSelection(0)
                }
            }
        }
        input.addView(add)
        val options=ui.page()
        val prefs=ui.card(options)
        val c=settings.settings.value
        val defaultBackend=ui.choices(listOf(word("默认后端：系统下载","Default backend: system"),word("默认后端：私有多线程","Default backend: private")))
        defaultBackend.setSelection(if(c.defaultBackend==YDownloadBackend.System)0 else 1)
        val defaultThreads=ui.search(word("默认线程数 1–16","Default threads 1–16"));defaultThreads.setText(c.defaultThreadCount.toString())
        val defaultUa=ui.search(word("默认 User-Agent（留空用内置）","Default User-Agent (blank uses built-in)"));defaultUa.setText(c.defaultUserAgent)
        listOf(defaultBackend,defaultThreads,defaultUa).forEach{prefs.addView(it)}
        val wifi=ui.switchControl(word("仅 Wi-Fi","Wi-Fi only"),c.wifiOnly)
        val resume=ui.switchControl(word("网络恢复后继续","Resume after network returns"),c.autoResumeNetwork)
        val retry=ui.switchControl(word("自动重试","Automatic retry"),c.autoRetry)
        val hash=ui.switchControl(word("计算 SHA-256","Calculate SHA-256"),c.calculateSha256)
        val notifications=ui.switchControl(word("任务通知","Task notifications"),c.notificationsEnabled)
        val parallel=ui.search(word("并行任务 1–8","Concurrent tasks 1–8"));parallel.setText(c.maxConcurrentDownloads.toString())
        val globalspeed=ui.search(word("全局限速 KiB/s","Global speed KiB/s"));globalspeed.setText((c.globalSpeedLimitBytesPerSecond/1024).toString())
        val counters=ui.search(word("最大重试 0–10","Retry limit 0–10"));counters.setText(c.maxRetries.toString())
        listOf(wifi,resume,retry,hash,notifications,parallel,globalspeed,counters).forEach{prefs.addView(it)}
        val patch=settings.patch()
        val targetApps=ui.search(word("目标应用包名（逗号分隔，启用系统下载请求策略）","Target packages for DownloadManager policy (comma-separated)"))
        targetApps.setText(c.targets)
        val throttleApps=ui.search(word("按应用节流 pkg:每分钟请求数（逗号分隔，默认 30）","Per-app throttle pkg:requestsPerMinute (comma-separated, default 30)"))
        throttleApps.setText(c.throttlePackages)
        val allowMetered=ui.switchControl(word("允许流量网络","Allow metered networks"),patch.allowMetered)
        val allowRoaming=ui.switchControl(word("允许漫游网络","Allow roaming networks"),patch.allowRoaming)
        val notifyCompleted=ui.switchControl(word("完成时通知","Notify on completion"),patch.forceCompletionNotification)
        val systemPatch=ui.switchControl(word("启用系统下载请求策略","Enable system DownloadManager policy"),settings.systemPatchEnabled())
        val requireCharging=ui.switchControl(word("仅充电时下载","Require charging"),patch.requireCharging)
        val requireIdle=ui.switchControl(word("仅空闲时下载","Require device idle"),patch.requireDeviceIdle)
        prefs.addView(ui.label(word("系统 DownloadManager 请求策略（目标应用）","System DownloadManager request policy (target apps)")))
        prefs.addView(systemPatch)
        prefs.addView(ui.summary(word("保存后对目标应用进程中的 DownloadManager.enqueue 生效：仅收紧请求策略，失败保持系统原行为；超过按应用每分钟配额时收紧网络策略延迟下载，不吞掉调用。","Applied to DownloadManager.enqueue inside target app processes after saving: only tightens request policy and fails open; exceeding a per-app per-minute quota tightens network policy to defer the download without swallowing the call.")))
        listOf(targetApps,throttleApps,allowMetered,allowRoaming,notifyCompleted,requireCharging,requireIdle).forEach{prefs.addView(it)}
        prefs.addView(ui.button(word("选择下载目录","Select download folder")){
            cancelTreeRequest()
            try{
                synchronized(this@DownloadPlugin){
                    treeRequest=services.requestTree{selection->
                        cancelTreeRequest()
                        if(!active||!page.isAttachedToWindow)return@requestTree
                        if(selection.writable()&&selection.tree()!=null)action{settings.save(mapOf("tree" to selection.tree().toString()))}
                        else status.text=word("未获得写入权限","Write grant unavailable")
                    }
                }
            }catch(e:Exception){status.text=word("目录选择器不可用","Picker unavailable")}
        })
        prefs.addView(ui.button(word("使用默认下载目录","Use default download directory")){action{settings.save(mapOf("tree" to ""))}})
        prefs.addView(ui.button(word("保存下载设置","Save download settings")){
            val p=parallel.text.toString().toIntOrNull()
            val r=counters.text.toString().toIntOrNull()
            val s=globalspeed.text.toString().toLongOrNull()
            val dt=defaultThreads.text.toString().toIntOrNull()
            val ua=defaultUa.text.toString().trim()
            if(p==null||p !in 1..8||r==null||r !in 0..10||s==null||s !in 0..1_000_000||dt==null||dt !in 1..16||ua.length>512||ua.any{it.code<0x20||it.code==0x7f}){status.text=word("设置无效","Invalid settings");return@button}
            val targets=targetApps.text.toString().trim()
            val packagePattern=Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
            if(targets.length>1024||targets.split(',',';',' ','\t','\n').any{token->token.isNotBlank()&&!packagePattern.matches(token.trim().substringBefore(':'))}){
                status.text=word("目标包名无效","Invalid target package");return@button
            }
            val throttleRaw=throttleApps.text.toString().trim()
            val throttleRules=runCatching{parseDownloadThrottleRules(throttleRaw)}.getOrElse{
                status.text=word("按应用节流规则无效（pkg 或 pkg:1–600）","Invalid per-app throttle rule (pkg or pkg:1-600)")
                return@button
            }
            if((targets.split(',',';',' ','\t','\n').map{it.trim().substringBefore(':')}.filter{it.isNotEmpty()}.distinct().size+throttleRules.size)>32){
                status.text=word("目标应用总数不能超过 32","Too many target packages (max 32)");return@button
            }
            val changes=mapOf("wifi" to wifi.isChecked,"resume" to resume.isChecked,"retry" to retry.isChecked,"sha256" to hash.isChecked,"notifications" to notifications.isChecked,"concurrent" to p,"retries" to r,"speed" to s*1024,
                "backend" to (if(defaultBackend.selectedItemPosition==0)"System" else "Private"),"threads" to dt,"ua" to ua,
                "metered" to allowMetered.isChecked,"roaming" to allowRoaming.isChecked,"charging" to requireCharging.isChecked,
                "idle" to requireIdle.isChecked,"notifyCompleted" to notifyCompleted.isChecked,"systemPatch" to systemPatch.isChecked,"targets" to targets,
                "throttlePackages" to throttleRaw)
            action{
                settings.save(changes)
                services.events().publish("ydownload",com.yagay.common.sdk.plugin.hosted.YHostedTargetContext.REFRESH_TOPIC,"changed")
            }
        })
        val formScroll=ui.scroll(form);val optionsScroll=ui.scroll(options)
        ui.body(page,taskPage);ui.body(page,formScroll);ui.body(page,optionsScroll)
        val views=listOf(taskPage,formScroll,optionsScroll)
        mode.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener{
            override fun onItemSelected(p:android.widget.AdapterView<*>?,v:View?,i:Int,id:Long){views.forEachIndexed{index,view->view.visibility=if(index==i)View.VISIBLE else View.GONE};refresh()}
            override fun onNothingSelected(p:android.widget.AdapterView<*>?){}
        }
        filter.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener{
            override fun onItemSelected(p:android.widget.AdapterView<*>?,v:View?,i:Int,id:Long){refresh()}
            override fun onNothingSelected(p:android.widget.AdapterView<*>?){}
        }
        formScroll.visibility=View.GONE;optionsScroll.visibility=View.GONE
        var observer:Job?=null
        page.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener{
            override fun onViewAttachedToWindow(view:View){observer=scope.launch{repository.items.collect{page.post{if(page.isAttachedToWindow&&active)refresh()}}}}
            override fun onViewDetachedFromWindow(view:View){cancelTreeRequest();observer?.cancel();observer=null}
        })
        refresh()
        return page
    }
}
