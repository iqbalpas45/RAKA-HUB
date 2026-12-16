package com.rakahub.ptt

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Pengamat seluruh aplikasi: selama layanan PTT hidup, setiap perubahan keadaan
 * memperbarui widget dan memunculkan popup "panggilan masuk" bila aplikasi sedang tidak dibuka.
 */
class RakaPttApp : Application() {

    companion object {
        /** Jumlah layar Raka PTT yang sedang terlihat. */
        @Volatile var visible = 0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { visible++ }
            override fun onActivityStopped(activity: Activity) { if (visible > 0) visible-- }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        scope.launch {
            var last: PttState? = null
            PttService.state.collect { s ->
                try { PttWidget.refresh(this@RakaPttApp, s) } catch (e: Exception) { }
                IncomingAlert.onState(this@RakaPttApp, last, s)
                last = s
            }
        }
    }
}
