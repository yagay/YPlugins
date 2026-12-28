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
    val defaultUserAgent:String
)
data class YDownloadSystemPatchSettings(
    val allowMetered:Boolean=true,
    val allowRoaming:Boolean=true,
    val requireCharging:Boolean=false,
    val requireDeviceIdle:Boolean=false,
    val forceCompletionNotification:Boolean=false
)
class YDownloadSettingsRepository(private val store:YConfigStore) {
    companion object {
        fun schema():Map<String,Any> = mapOf("backend" to "System","tree" to "","concurrent" to 3,
            "threads" to 4,"speed" to 0L,"wifi" to false,"resume" to true,"retry" to true,
            "retries" to 2,"sha256" to false,"metered" to true,"roaming" to true,
            "charging" to false,"idle" to false,"notifyCompleted" to false,"ua" to "")
    }
    private fun read():YDownloadSettings {
        val v=store.snapshot().values()
        return YDownloadSettings(YDownloadBackend.valueOf(v.text("backend","System")),v.text("tree","").ifBlank{null},
            v.integer("concurrent",3).coerceIn(1,8),v.integer("threads",4).coerceIn(1,16),
            v.longValue("speed",0L).coerceAtLeast(0L),v.flag("wifi",false),v.flag("resume",true),
            v.flag("retry",true),v.integer("retries",2).coerceIn(0,10),v.flag("sha256",false),true,v.text("ua",""))
    }
    val settings=MutableStateFlow(read())
    fun save(changes:Map<String,Any>){
        val snapshot=store.refresh()
        check(store.patch(snapshot.revision(),changes)!=YConfigStore.Result.STALE)
        settings.value=read()
    }
    fun patch():YDownloadSystemPatchSettings{
        val v=store.snapshot().values()
        return YDownloadSystemPatchSettings(v.flag("metered",true)&&!v.flag("wifi",false),
            v.flag("roaming",true),v.flag("charging",false),v.flag("idle",false),v.flag("notifyCompleted",false))
    }
}
/** Only fixed event identifiers may leave download business data. */
class TransferLog(private val common:YCommon){
    @Suppress("UNUSED_PARAMETER")
    fun error(tag:String,message:String,error:Throwable){common.log(5,"ydownload.transfer_failed",null)}
    @Suppress("UNUSED_PARAMETER")
    fun debug(tag:String,message:String){common.log(4,"ydownload.transfer_state",null)}
}
