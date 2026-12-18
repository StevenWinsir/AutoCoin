package com.autocoin.assistant

import android.app.Application
import com.autocoin.assistant.log.RunLogger

/** 崩溃时把异常写进日志（规划书 R4 第 6 项），下次导出日志就能看到；之后交给系统默认处理。 */
class AutoCoinApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { RunLogger.get(this).crash(thread.name, e) }
            previous?.uncaughtException(thread, e)
        }
    }
}
