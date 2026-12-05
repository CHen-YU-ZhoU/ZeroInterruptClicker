package com.zerointerrupt.clicker

import android.app.Application
import com.zerointerrupt.clicker.automation.LocalRpcServer
import com.zerointerrupt.clicker.logging.AppLogStore
import com.zerointerrupt.clicker.shizuku.ShizukuController

class ZeroInterruptApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLogStore.initialize(this)
        AppLogStore.i("APP", "应用进程启动")
        ShizukuController.initialize(this)
        LocalRpcServer.syncWithSettings(this)
    }
}
