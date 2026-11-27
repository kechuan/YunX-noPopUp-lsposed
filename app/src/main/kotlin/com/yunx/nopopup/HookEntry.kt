package com.yunx.nopopup

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * YunX (云析) 去启动公告弹窗 LSPosed 模块入口。
 *
 * 效果：
 * - 彻底屏蔽启动时自动弹出的公告/推广 AlertDialog（零闪烁）；
 * - 完整保留启动拉取公告列表、顶栏公告图标、未读红点角标、公告列表页、公告详情页与已读状态。
 */
class HookEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    companion object {
        private const val TARGET_PACKAGE = "com.yunx.app"
        private const val TARGET_APP_CLASS = "com.yunx.app.YunXApp"
        private const val LOG_TAG = "[YunX-NoPopup]"

        @Volatile
        private var modulePath: String? = null

        private val hookedInProcess = AtomicBoolean(false)

        /**
         * 记录被识别为 AnnouncementViewModel._popup 的 StateFlowImpl 实例。
         * StateFlowImpl 未重写 equals/hashCode，使用弱引用集合按对象身份跟踪且不会导致 ViewModel 内存泄漏。
         */
        private val blockedPopupFlows: MutableMap<Any, Boolean> =
            Collections.synchronizedMap(WeakHashMap())

        private fun log(msg: String) {
            XposedBridge.log("$LOG_TAG $msg")
        }
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        modulePath = startupParam.modulePath
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        // 跳过 :crash 等辅助进程，仅在主进程安装 Hook
        if (lpparam.processName != TARGET_PACKAGE) return

        val classLoader = lpparam.classLoader
        val appClass = XposedHelpers.findClassIfExists(TARGET_APP_CLASS, classLoader)
            ?: Application::class.java

        runCatching {
            XposedHelpers.findAndHookMethod(
                appClass,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        if (app.packageName != TARGET_PACKAGE) return
                        if (!hookedInProcess.compareAndSet(false, true)) return
                        installHooks(app, classLoader)
                    }
                },
            )
            log("Attached lifecycle trigger on ${appClass.name}.onCreate")
        }.onFailure { err ->
            log("Failed to attach Application.onCreate hook: $err")
        }
    }

    private fun installHooks(app: Application, classLoader: ClassLoader) {
        runCatching {
            val pkgInfo = getPackageInfoCompat(app)
            val versionCode = getVersionCodeCompat(pkgInfo)
            val lastUpdateTime = pkgInfo.lastUpdateTime
            val apkPath = app.applicationInfo.sourceDir

            var fromCache = false
            var targets = TargetCache.load(app, versionCode, lastUpdateTime)
            if (targets != null) {
                fromCache = true
                log("Cache hit (vCode=$versionCode, updated=$lastUpdateTime)")
            } else {
                targets = scanApkTargets(app, apkPath)
                if (targets.isUsable) {
                    TargetCache.save(app, versionCode, lastUpdateTime, targets)
                }
            }

            if (!applyHooks(targets, classLoader)) {
                if (fromCache) {
                    // 极少数场景（例如同时间戳覆盖安装）缓存失配：自动清缓存并重扫一次
                    log("Cached targets failed to bind; clearing cache and rescanning APK")
                    TargetCache.clear(app)
                    val rescanned = scanApkTargets(app, apkPath)
                    if (rescanned.isUsable) {
                        TargetCache.save(app, versionCode, lastUpdateTime, rescanned)
                        applyHooks(rescanned, classLoader)
                    } else {
                        log("Rescan found no hook targets; module stays inactive to avoid crashes")
                    }
                } else {
                    log("No hook targets could be bound for YunX vCode=$versionCode")
                }
            }
        }.onFailure { err ->
            log("Unexpected error during hook installation (ignored to keep YunX stable): $err")
        }
    }

    private fun scanApkTargets(app: Application, apkPath: String): HookTargets {
        val startMs = System.currentTimeMillis()
        NativeLibLoader.ensureDexKitLoaded(app, modulePath, ::log)

        val latestResId = app.resources.getIdentifier("vm_announcement_latest", "string", TARGET_PACKAGE)
        val viewDetailResId = app.resources.getIdentifier("vm_announcement_view_detail", "string", TARGET_PACKAGE)

        val targets = DexKitBridge.create(apkPath).use { bridge ->
            HookTargetLocator.locate(
                bridge = bridge,
                latestStringResId = latestResId,
                viewDetailStringResId = viewDetailResId,
                log = ::log,
            )
        }
        val elapsed = System.currentTimeMillis() - startMs
        log("DexKit scan finished in ${elapsed}ms (primary=${targets.hasPrimary}, uiFallback=${targets.hasFallbackUi})")
        return targets
    }

    private fun applyHooks(targets: HookTargets, classLoader: ClassLoader): Boolean {
        var anyBound = false
        if (targets.hasPrimary) {
            anyBound = bindPrimaryViewModelHook(targets, classLoader) || anyBound
        }
        if (targets.hasFallbackUi) {
            anyBound = bindFallbackUiHook(targets, classLoader) || anyBound
        }
        return anyBound
    }

    /**
     * 主防线：
     * 1. Hook AnnouncementViewModel.<init>(AnnouncementReadStore)，在构造完成瞬间找出唯一初始值为 null
     *    的 StateFlowImpl 字段（即 _popup），登记其对象实例。
     * 2. Hook StateFlowImpl.updateState(Object, Object) 与 setValue(Object)，阻断所有向该实例写入状态的操作。
     */
    private fun bindPrimaryViewModelHook(targets: HookTargets, classLoader: ClassLoader): Boolean {
        return runCatching {
            val readStoreClass = XposedHelpers.findClass(targets.readStoreClass!!, classLoader)
            val viewModelClass = XposedHelpers.findClass(targets.viewModelClass!!, classLoader)
            val stateFlowClass = XposedHelpers.findClass(targets.stateFlowImplClass!!, classLoader)

            val getValueMethod = stateFlowClass.getDeclaredMethod(targets.stateFlowGetValueMethod!!).apply {
                isAccessible = true
            }

            val stateFlowFields: List<Field> = viewModelClass.declaredFields
                .filter { it.type == stateFlowClass }
                .onEach { it.isAccessible = true }

            if (stateFlowFields.isEmpty()) {
                log("Primary hook aborted: no ${stateFlowClass.name} fields found in ${viewModelClass.name}")
                return false
            }

            val updateStateMethod: Method? = targets.stateFlowUpdateStateMethod?.let { name ->
                runCatching {
                    stateFlowClass.getDeclaredMethod(name, Any::class.java, Any::class.java)
                }.getOrNull()
            }
            val setValueMethod: Method? = targets.stateFlowSetValueMethod?.let { name ->
                runCatching {
                    stateFlowClass.getDeclaredMethod(name, Any::class.java)
                }.getOrNull()
            }

            if (updateStateMethod == null && setValueMethod == null) {
                log("Primary hook aborted: neither updateState nor setValue found on ${stateFlowClass.name}")
                return false
            }

            // 1. 监听 AnnouncementViewModel 构造，捕获初始值为 null 的 _popup StateFlow 实例
            XposedHelpers.findAndHookConstructor(
                viewModelClass,
                readStoreClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val vm = param.thisObject ?: return
                        var captured = 0
                        for (field in stateFlowFields) {
                            val flow = runCatching { field.get(vm) }.getOrNull() ?: continue
                            val initialValue = runCatching { getValueMethod.invoke(flow) }.getOrNull()
                            if (initialValue == null) {
                                blockedPopupFlows[flow] = true
                                captured++
                            }
                        }
                        log("Captured $captured popup StateFlow instance(s) from ${viewModelClass.name}")
                    }
                },
            )

            // 2. 拦截 StateFlowImpl.updateState(expected, newState) —— 所有更新路径（含 R8 内联）均汇入此方法
            if (updateStateMethod != null) {
                XposedBridge.hookMethod(
                    updateStateMethod,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            if (!blockedPopupFlows.containsKey(self)) return
                            val newValue = param.args.getOrNull(1)
                            if (newValue != null && !isNullSentinel(newValue)) {
                                log("Blocked startup announcement popup via updateState: ${newValue.toString().take(120)}")
                            }
                            param.result = true
                        }
                    },
                )
            }

            // 3. 同步拦截 StateFlowImpl.setValue(newValue)
            if (setValueMethod != null) {
                XposedBridge.hookMethod(
                    setValueMethod,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val self = param.thisObject ?: return
                            if (!blockedPopupFlows.containsKey(self)) return
                            val newValue = param.args.getOrNull(0)
                            if (newValue != null) {
                                log("Blocked startup announcement popup via setValue: ${newValue.toString().take(120)}")
                            }
                            param.result = null
                        }
                    },
                )
            }

            log(
                "Primary hook active: ${viewModelClass.name}(${readStoreClass.name}) -> " +
                    "${stateFlowClass.name}[update=${updateStateMethod?.name}, set=${setValueMethod?.name}]"
            )
            true
        }.onFailure { err ->
            log("Failed to bind primary ViewModel hook: $err")
        }.getOrDefault(false)
    }

    /**
     * 副防线（UI 层双保险）：
     * 拦截 AnnouncementPopupDialog 渲染函数；正常情况下主防线已阻止其被调用，
     * 仅在未来上游改写 ViewModel 状态流结构时作为第二道防线兜底。
     */
    private fun bindFallbackUiHook(targets: HookTargets, classLoader: ClassLoader): Boolean {
        return runCatching {
            val clazz = XposedHelpers.findClass(targets.popupDialogClass!!, classLoader)
            val paramClasses = targets.popupDialogParamTypes
                .map { resolveClass(it, classLoader) }
                .toTypedArray()
            val method = clazz.getDeclaredMethod(targets.popupDialogMethod!!, *paramClasses)
            XposedBridge.hookMethod(
                method,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val announcement = param.args.getOrNull(0)
                        log("Blocked AnnouncementPopupDialog render (UI fallback): ${announcement?.toString()?.take(120)}")
                        param.result = null
                    }
                },
            )
            log("Fallback UI hook active: ${clazz.name}.${method.name}(${targets.popupDialogParamTypes.joinToString()})")
            true
        }.onFailure { err ->
            log("Failed to bind fallback UI hook: $err")
        }.getOrDefault(false)
    }

    private fun resolveClass(typeName: String, classLoader: ClassLoader): Class<*> = when (typeName) {
        "boolean" -> Boolean::class.javaPrimitiveType!!
        "byte" -> Byte::class.javaPrimitiveType!!
        "short" -> Short::class.javaPrimitiveType!!
        "char" -> Char::class.javaPrimitiveType!!
        "int" -> Int::class.javaPrimitiveType!!
        "long" -> Long::class.javaPrimitiveType!!
        "float" -> Float::class.javaPrimitiveType!!
        "double" -> Double::class.javaPrimitiveType!!
        else -> XposedHelpers.findClass(typeName, classLoader)
    }

    /** Kotlin Coroutines 的 NullSurrogateKt.NULL 是一个 Symbol("NULL")，其 toString 为 "<NULL>" */
    private fun isNullSentinel(obj: Any): Boolean = obj.toString() == "<NULL>"

    @Suppress("DEPRECATION")
    private fun getPackageInfoCompat(context: Context): PackageInfo {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(TARGET_PACKAGE, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            pm.getPackageInfo(TARGET_PACKAGE, 0)
        }
    }

    @Suppress("DEPRECATION")
    private fun getVersionCodeCompat(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
    }
}
