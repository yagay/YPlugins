package com.yagay.yplugins.ydownload

import com.yagay.common.sdk.YCommon
import com.yagay.common.sdk.config.YConfigStore
import com.yagay.yplugins.ydownload.api.YDownloadBackend
import kotlinx.coroutines.flow.MutableStateFlow

data class YDownloadSettings(
    val defaultBackend:YDownloadBackend,
    val defaultTreeUri:String?,
    val maxConcurrentDownloads:Int,
    val defaultThreadCount:Int,
    val globalSpeedLimitBytesPerSecond:Long,
    val wifiOnly:Boolean,
    val autoResumeNetwork:Boolean,
    val autoRetry:Boolean,
    val maxRetries:Int,
    val calculateSha256:Boolean,
    val notificationsEnabled:Boolean,
    val defaultUserAgent:String,
    val targets:String,
    val throttlePackages:String
)
data class YDownloadSystemPatchSettings(
    val allowMetered:Boolean=true,
    val allowRoaming:Boolean=true,
    val requireCharging:Boolean=false,
    val requireDeviceIdle:Boolean=false,
    val forceCompletionNotification:Boolean=false,
    val throttleRules:Map<String,Int> = emptyMap()
)
/** Parses `package[:maxEnqueuesPerMinute]` rules; bare package defaults to 30/min. */
fun parseDownloadThrottleRules(raw:String):Map<String,Int>{
    if(raw.length>2048)throw IllegalArgumentException("throttle list too long")
    val pattern=Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    val result=LinkedHashMap<String,Int>()
    for(token in raw.split(',',';',' ','\t','\n')){
        val entry=token.trim()
        if(entry.isEmpty())continue
        val parts=entry.split(':')
        require(parts.size<=2){ "invalid throttle rule" }
        val pkg=parts[0].trim()
        require(pattern.matches(pkg)){ "invalid throttle package" }
        val limit=if(parts.size==2)parts[1].trim().toIntOrNull()?.takeIf{it in 1..600}
            ?:throw IllegalArgumentException("invalid throttle limit") else 30
        result[pkg]=limit
    }
    require(result.size<=32){ "too many throttle rules" }
    return result
}
class YDownloadSettingsRepository(private val store:YConfigStore) {
    val configStore: YConfigStore get() = store
    companion object {
        fun schema():Map<String,Any> = mapOf("backend" to "System","tree" to "","concurrent" to 3,
            "threads" to 4,"speed" to 0L,"wifi" to false,"resume" to true,"retry" to true,
            "retries" to 2,"sha256" to false,"notifications" to true,"metered" to true,"roaming" to true,
            "charging" to false,"idle" to false,"notifyCompleted" to false,"ua" to "","targets" to "",
            "throttlePackages" to "","systemPatch" to false)
    }
    private fun read():YDownloadSettings {
        val v=store.snapshot().values()
        return YDownloadSettings(YDownloadBackend.valueOf(v.text("backend","System")),v.text("tree","").ifBlank{null},
            v.integer("concurrent",3).coerceIn(1,8),v.integer("threads",4).coerceIn(1,16),
            v.longValue("speed",0L).coerceAtLeast(0L),v.flag("wifi",false),v.flag("resume",true),
            v.flag("retry",true),v.integer("retries",2).coerceIn(0,10),v.flag("sha256",false),v.flag("notifications",true),v.text("ua",""),
            v.text("targets",""),v.text("throttlePackages",""))
    }
    val settings=MutableStateFlow(read())
    fun save(changes:Map<String,Any>){
        val snapshot=store.refresh()
        check(store.patch(snapshot.revision(),changes)!=YConfigStore.Result.STALE)
        settings.value=read()
    }
    fun reload(){settings.value=read()}
    fun systemPatchEnabled():Boolean = store.snapshot().values().flag("systemPatch",false)
    fun patch():YDownloadSystemPatchSettings{
        val v=store.snapshot().values()
        return YDownloadSystemPatchSettings(v.flag("metered",true)&&!v.flag("wifi",false),
            v.flag("roaming",true),v.flag("charging",false),v.flag("idle",false),v.flag("notifyCompleted",false),
            runCatching{parseDownloadThrottleRules(v.text("throttlePackages",""))}.getOrDefault(emptyMap()))
    }
}
/** Only fixed event identifiers may leave download business data; local plugin log keeps bounded details. */
class TransferLog(private val common:YCommon, private val host: com.yagay.yplugins.shared.PluginHost? = null){
    fun error(tag:String,message:String,error:Throwable){
        common.log(5,"ydownload.transfer_failed",null)
        host?.log("ERROR","transfer_failed tag=$tag message=$message error=${error.javaClass.simpleName}")
    }
    fun debug(tag:String,message:String){
        common.log(4,"ydownload.transfer_state",null)
        host?.log("DEBUG","transfer_state tag=$tag message=$message")
    }
}
