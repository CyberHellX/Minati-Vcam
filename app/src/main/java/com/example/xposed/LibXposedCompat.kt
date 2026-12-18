package com.example.xposed

import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Callback base mimicking hook interception lifecycle cleanly atop modern libxposed API 101/102
 * (XposedInterface.HookBuilder + OkHttp-style Chain.proceed()).
 */
abstract class MethodHookCallback {
    open fun beforeHookedMethod(param: MethodHookParam) {}
    open fun afterHookedMethod(param: MethodHookParam) {}

    class MethodHookParam(
        val method: Executable,
        val thisObject: Any?,
        val args: Array<Any?>
    ) {
        internal var returnEarly: Boolean = false
            private set

        var result: Any? = null
            set(value) {
                field = value
                throwable = null
                returnEarly = true
            }

        var throwable: Throwable? = null
            set(value) {
                field = value
                if (value != null) {
                    result = null
                    returnEarly = true
                }
            }

        internal fun setOriginalResult(value: Any?) {
            result = value
            throwable = null
            returnEarly = false
        }

        internal fun setOriginalThrowable(t: Throwable) {
            throwable = t
            result = null
            returnEarly = false
        }
    }
}

object LibXposedBridge {
    private const val TAG = "MinatiVCam"

    @Volatile
    private var xposedInterface: XposedInterface? = null

    fun attach(iface: XposedInterface) {
        xposedInterface = iface
    }

    fun getApiVersion(): Int = runCatching { xposedInterface?.apiVersion ?: 0 }.getOrDefault(0)

    fun getRemotePreferences(group: String): SharedPreferences? {
        return runCatching { xposedInterface?.getRemotePreferences(group) }.getOrNull()
    }

    fun log(message: String) {
        val iface = xposedInterface
        if (iface != null) {
            runCatching {
                iface.log(Log.INFO, TAG, message)
                return
            }
        }
        runCatching { Log.i(TAG, message) }
    }

    fun hookAllMethods(clazz: Class<*>, methodName: String, callback: MethodHookCallback) {
        val iface = xposedInterface ?: return
        runCatching {
            clazz.declaredMethods
                .filter {
                    it.name == methodName &&
                        !Modifier.isAbstract(it.modifiers) &&
                        !Modifier.isNative(it.modifiers) &&
                        !it.isSynthetic &&
                        !it.isBridge
                }
                .forEach { method ->
                    hookExecutable(iface, method, callback)
                }
        }
    }

    fun findAndHookMethod(
        className: String,
        classLoader: ClassLoader,
        methodName: String,
        vararg parameterTypesAndCallback: Any
    ) {
        val clazz = LibXposedHelpers.findClass(className, classLoader)
        findAndHookMethod(clazz, methodName, *parameterTypesAndCallback)
    }

    fun findAndHookMethod(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any
    ) {
        val iface = xposedInterface ?: return
        if (parameterTypesAndCallback.isEmpty()) return
        val callback = parameterTypesAndCallback.last() as? MethodHookCallback ?: return
        val paramTypes = Array(parameterTypesAndCallback.size - 1) { i ->
            parameterTypesAndCallback[i] as Class<*>
        }
        val method = LibXposedHelpers.findMethodExact(clazz, methodName, paramTypes) ?: return
        if (!Modifier.isAbstract(method.modifiers) && !Modifier.isNative(method.modifiers)) {
            hookExecutable(iface, method, callback)
        }
    }

    private fun hookExecutable(
        iface: XposedInterface,
        executable: Executable,
        callback: MethodHookCallback
    ) {
        runCatching {
            iface.hook(executable)
                .setPriority(XposedInterface.PRIORITY_DEFAULT)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val argsArray = chain.args.toTypedArray()
                    val initialArgs = argsArray.clone()
                    val param = MethodHookCallback.MethodHookParam(
                        method = chain.executable,
                        thisObject = chain.thisObject,
                        args = argsArray
                    )

                    runCatching { callback.beforeHookedMethod(param) }
                        .onFailure { log("beforeHookedMethod error (${executable.name}): ${it.message}") }
                    if (param.returnEarly) {
                        runCatching { callback.afterHookedMethod(param) }
                            .onFailure { log("afterHookedMethod early error (${executable.name}): ${it.message}") }
                        val earlyErr = param.throwable
                        if (earlyErr != null) throw earlyErr
                        return@intercept param.result
                    }

                    var argsMutated = false
                    for (i in argsArray.indices) {
                        if (argsArray[i] !== initialArgs[i]) {
                            argsMutated = true
                            break
                        }
                    }

                    val origResult: Any? = try {
                        if (argsMutated) {
                            chain.proceed(argsArray)
                        } else {
                            chain.proceed()
                        }
                    } catch (t: Throwable) {
                        param.setOriginalThrowable(t)
                        runCatching { callback.afterHookedMethod(param) }
                            .onFailure { log("afterHookedMethod throw error (${executable.name}): ${it.message}") }
                        val outErr = param.throwable
                        if (outErr != null) throw outErr
                        return@intercept param.result
                    }

                    param.setOriginalResult(origResult)
                    runCatching { callback.afterHookedMethod(param) }
                        .onFailure { log("afterHookedMethod error (${executable.name}): ${it.message}") }
                    val outErr = param.throwable
                    if (outErr != null) throw outErr
                    param.result
                }
        }.onFailure {
            log("hookExecutable failed for ${executable.name}: ${it.message}")
        }
    }
}

object LibXposedHelpers {
    fun findClass(className: String, classLoader: ClassLoader): Class<*> {
        return Class.forName(className, false, classLoader)
    }

    fun findClassIfExists(className: String, classLoader: ClassLoader): Class<*>? {
        return runCatching { Class.forName(className, false, classLoader) }.getOrNull()
    }

    fun findMethodExact(clazz: Class<*>, methodName: String, paramTypes: Array<Class<*>>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            val found = runCatching {
                cur!!.getDeclaredMethod(methodName, *paramTypes).apply { isAccessible = true }
            }.getOrNull()
            if (found != null) return found
            cur = cur.superclass
        }
        return null
    }

    fun findFieldIfExists(clazz: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            val f = runCatching {
                cur!!.getDeclaredField(fieldName).apply { isAccessible = true }
            }.getOrNull()
            if (f != null) return f
            cur = cur.superclass
        }
        return null
    }

    fun getObjectField(obj: Any, fieldName: String): Any? {
        val f = findFieldIfExists(obj.javaClass, fieldName)
            ?: throw NoSuchFieldException("$fieldName on ${obj.javaClass.name}")
        return f.get(obj)
    }

    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        var cur: Class<*>? = obj.javaClass
        while (cur != null) {
            val candidates = cur.declaredMethods.filter {
                it.name == methodName && it.parameterTypes.size == args.size
            }
            for (m in candidates) {
                if (parametersCompatible(m.parameterTypes, args)) {
                    m.isAccessible = true
                    return m.invoke(obj, *args)
                }
            }
            cur = cur.superclass
        }
        throw NoSuchMethodException("$methodName(${args.size} args) on ${obj.javaClass.name}")
    }

    private fun parametersCompatible(paramTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        for (i in paramTypes.indices) {
            val arg = args[i]
            val p = paramTypes[i]
            if (arg == null) {
                if (p.isPrimitive) return false
            } else if (!p.isAssignableFrom(arg.javaClass) && !primitiveMatches(p, arg.javaClass)) {
                return false
            }
        }
        return true
    }

    private fun primitiveMatches(primitive: Class<*>, boxed: Class<*>): Boolean {
        return when (primitive) {
            java.lang.Boolean.TYPE -> boxed == java.lang.Boolean::class.java
            java.lang.Integer.TYPE -> boxed == java.lang.Integer::class.java
            java.lang.Long.TYPE -> boxed == java.lang.Long::class.java
            java.lang.Float.TYPE -> boxed == java.lang.Float::class.java
            java.lang.Double.TYPE -> boxed == java.lang.Double::class.java
            java.lang.Byte.TYPE -> boxed == java.lang.Byte::class.java
            java.lang.Short.TYPE -> boxed == java.lang.Short::class.java
            java.lang.Character.TYPE -> boxed == java.lang.Character::class.java
            else -> false
        }
    }
}
