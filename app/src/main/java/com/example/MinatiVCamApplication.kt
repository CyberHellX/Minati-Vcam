package com.example

import android.app.Application
import com.example.data.HookLogRepository
import com.example.model.LogSeverity
import com.example.xposed.SelfHookStatus
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

class MinatiVCamApplication : Application() {

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            val fwName = runCatching { service.frameworkName }.getOrDefault("LSPosed")
            val fwVer = runCatching { service.frameworkVersion }.getOrDefault("")
            val apiVer = runCatching { service.apiVersion }.getOrDefault(102)
            val label = if (fwVer.isNotBlank()) {
                "$fwName $fwVer (API $apiVer)"
            } else {
                "$fwName (API $apiVer)"
            }
            SelfHookStatus.onServiceBound(label)
            HookLogRepository.addLog(
                packageName = packageName,
                pipeline = "LSPosed",
                message = "Successfully Activated • Connected to $label",
                severity = LogSeverity.SUCCESS
            )
        }

        override fun onServiceDied(service: XposedService) {
            SelfHookStatus.onServiceDied()
            HookLogRepository.addLog(
                packageName = packageName,
                pipeline = "LSPosed",
                message = "XposedService connection closed",
                severity = LogSeverity.WARN
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching {
                XposedServiceHelper.registerListener(serviceListener)
            }
        }
    }
}
