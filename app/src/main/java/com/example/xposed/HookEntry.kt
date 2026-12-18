package com.example.xposed

import android.app.Application
import android.content.Context
import android.os.Build
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minati VCam Modern LibXposed Entry Point (API 101 / 102)
 * Developer: Professor Minati (@professorminati)
 * Compatible with Android 12 - 17 (API 31 - 37)
 */
class HookEntry : XposedModule() {

    private val selfHooked = AtomicBoolean(false)
    private val appAttachHooked = AtomicBoolean(false)
    private val appHooksInstalled = AtomicBoolean(false)

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        LibXposedBridge.attach(this)
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        // Intentionally left as a fast no-op: Minati VCam uses its 127.0.0.1 local bridge and
        // LibXposed RemotePreferences directly per hooked app without touching system_server.
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        LibXposedBridge.attach(this)
        handlePackage(param.packageName, param.defaultClassLoader)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        LibXposedBridge.attach(this)
        handlePackage(param.packageName, param.classLoader)
    }

    private fun handlePackage(pkg: String, classLoader: ClassLoader) {
        // Never inject into Android isolated / WebView sandbox processes (prevents renderer crashes & SELinux aborts)
        if (Build.VERSION.SDK_INT >= 28 && android.os.Process.isIsolated()) {
            return
        }
        val procName = if (Build.VERSION.SDK_INT >= 28) {
            runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        } else {
            ""
        }
        if (procName.contains(":sandboxed_process", ignoreCase = true) ||
            procName.contains(":isolated", ignoreCase = true) ||
            procName == "webview_zygote"
        ) {
            return
        }

        // Self-hook inside Minati VCam to report live LSPosed activation status
        if (pkg == SELF_PACKAGE) {
            if (selfHooked.get()) return
            val statusClass = LibXposedHelpers.findClassIfExists(
                "com.example.xposed.SelfHookStatus",
                classLoader
            ) ?: return
            if (!selfHooked.compareAndSet(false, true)) return
            val ver = LibXposedBridge.getApiVersion()
            val versionLabel = "MinatiVCam Engine v2.0 (LibXposed API $ver)"
            runCatching {
                statusClass.getMethod("markActivated", String::class.java)
                    .invoke(null, versionLabel)
            }
            runCatching {
                LibXposedBridge.findAndHookMethod(
                    statusClass,
                    "isModuleActive",
                    object : MethodHookCallback() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.result = true
                        }
                    }
                )
                LibXposedBridge.findAndHookMethod(
                    statusClass,
                    "getHookEngineVersion",
                    object : MethodHookCallback() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.result = versionLabel
                        }
                    }
                )
            }
            return
        }

        // Never hook system_server, SystemUI, or standalone WebView provider packages
        if (pkg == "system" ||
            pkg == "android" ||
            pkg == "com.android.systemui" ||
            pkg == "com.google.android.webview" ||
            pkg == "com.android.webview"
        ) {
            return
        }

        // Capture Application context cleanly across Android 12-17 multi-process apps
        if (appAttachHooked.compareAndSet(false, true)) {
            runCatching {
                LibXposedBridge.findAndHookMethod(
                    Application::class.java,
                    "attach",
                    Context::class.java,
                    object : MethodHookCallback() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val ctx = param.args.firstOrNull() as? Context
                            RemoteConfigClient.setContext(ctx)
                        }
                    }
                )
            }
        }

        if (appHooksInstalled.compareAndSet(false, true)) {
            runCatching { Camera2HookEngine.install(pkg, classLoader) }
                .onFailure { LibXposedBridge.log("Camera2HookEngine error in $pkg: ${it.message}") }
            runCatching { ImageReaderHookEngine.install(pkg, classLoader) }
                .onFailure { LibXposedBridge.log("ImageReaderHookEngine error in $pkg: ${it.message}") }
            runCatching { MediaCodecHookEngine.install(pkg) }
                .onFailure { LibXposedBridge.log("MediaCodecHookEngine error in $pkg: ${it.message}") }
            runCatching { Camera1HookEngine.install(pkg) }
                .onFailure { LibXposedBridge.log("Camera1HookEngine error in $pkg: ${it.message}") }
            val apiVer = LibXposedBridge.getApiVersion()
            LibXposedBridge.log("Minati VCam (@professorminati) hooked package (API $apiVer): $pkg")
            RemoteConfigClient.reportHook(
                pkg,
                "LSPosed",
                "Module attached to $pkg (API $apiVer)",
                "SUCCESS"
            )
        }
    }

    companion object {
        private const val SELF_PACKAGE = "io.github.cyberhellx.vcam"
    }
}
