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
        val list=ui.list()
        ui.body(taskPage,list)
        var shown=emptyList<YDownloadItem>()
        fun refresh(){
            shown=repository.items.value.forTab(tabs[filter.selectedItemPosition.coerceAtLeast(0)],search.text.toString())
            ui.setRows(list,shown.map{
                val progress=it.progress?.let{p->" · "+(p*100).toInt()+"%"}?:""
                "${it.fileName}\n${it.backend} · ${it.state}$progress · ${it.downloadedBytes/1024} KiB · ${it.speedBytesPerSecond/1024} KiB/s"
            })
            status.text=word("任务：","Tasks: ")+repository.items.value.size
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
        list.setOnItemClickListener{_,_,position,_->
            val item=shown.getOrNull(position)?:return@setOnItemClickListener
            val labels=listOf(word("启动 / 继续","Start / resume"),word("暂停","Pause"),word("取消任务","Cancel"),word("查看详情","Details"),word("打开文件","Open file"),word("删除任务及文件","Delete task and file"))
            val actions=if(item.canEditRequest()) labels+word("编辑请求","Edit request") else labels
            ui.dialog(item.fileName,"").setMessage(null).setItems(actions.toTypedArray()){_,which->
                when(which){
                    0->if(item.state!=YDownloadState.Completed&&item.state!=YDownloadState.Cancelled)engine.start(item.id)
                    1->action{engine.pause(item.id)}
                    2->action{engine.cancel(item.id)}
                    6->{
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
                    3->ui.dialog(item.fileName,"${item.state}\n${item.downloadedBytes} / ${item.totalBytes} B\nSHA-256: ${item.sha256?:"—"}\n${item.errorMessage?:""}").setPositiveButton(android.R.string.ok,null).show()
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
        val wifi=ui.switchControl(word("仅 Wi-Fi","Wi-Fi only"),c.wifiOnly)
        val resume=ui.switchControl(word("网络恢复后继续","Resume after network returns"),c.autoResumeNetwork)
        val retry=ui.switchControl(word("自动重试","Automatic retry"),c.autoRetry)
        val hash=ui.switchControl(word("计算 SHA-256","Calculate SHA-256"),c.calculateSha256)
        val parallel=ui.search(word("并行任务 1–8","Concurrent tasks 1–8"));parallel.setText(c.maxConcurrentDownloads.toString())
        val globalspeed=ui.search(word("全局限速 KiB/s","Global speed KiB/s"));globalspeed.setText((c.globalSpeedLimitBytesPerSecond/1024).toString())
        val counters=ui.search(word("最大重试 0–10","Retry limit 0–10"));counters.setText(c.maxRetries.toString())
        listOf(wifi,resume,retry,hash,parallel,globalspeed,counters).forEach{prefs.addView(it)}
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
            if(p==null||p !in 1..8||r==null||r !in 0..10||s==null||s !in 0..1_000_000){status.text=word("设置无效","Invalid settings");return@button}
            val changes=mapOf("wifi" to wifi.isChecked,"resume" to resume.isChecked,"retry" to retry.isChecked,"sha256" to hash.isChecked,"concurrent" to p,"retries" to r,"speed" to s*1024)
            action{settings.save(changes)}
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
