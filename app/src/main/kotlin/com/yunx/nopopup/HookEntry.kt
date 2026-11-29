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
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * YunX (云析) 去启动公告弹窗 LSPosed 模块入口（v1.1.0 零热路径 Hook 架构）。
 *
 * 特点：
 * - 不 Hook 任何全局高频方法（如 StateFlowImpl.updateState/setValue），下载与日常渲染 0 额外开销；
 * - 仅在 AnnouncementViewModel 构造完成瞬间执行一次指针解耦（将内部写入端 _popup 替换为独立哑元流，
 *   对外监听端 popup 仍保持初始值 null），并保留 AnnouncementPopupDialog UI 层双保险；
 * - 完整保留顶栏公告图标、未读红点角标、公告列表页与详情页。
 */
class HookEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {

    companion object {
        private const val TARGET_PACKAGE = "com.yunx.app"
        private const val TARGET_APP_CLASS = "com.yunx.app.YunXApp"
        private const val LOG_TAG = "[YunX-NoPopup]"

        @Volatile
        private var modulePath: String? = null

        private val hookedInProcess = AtomicBoolean(false)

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
            anyBound = bindPrimaryDecoupleHook(targets, classLoader) || anyBound
        }
        if (targets.hasFallbackUi) {
            anyBound = bindFallbackUiHook(targets, classLoader) || anyBound
        }
        return anyBound
    }

    /**
     * 主防线（零热路径开销）：
     * 仅 Hook AnnouncementViewModel.<init>(AnnouncementReadStore) 一次。
     * 构造完成后，将唯一初始值为 null 的内部写入端 StateFlowImpl（_popup）替换为一个全新哑元实例，
     * 而对外暴露给 Compose 订阅的 ReadonlyStateFlow（popup）仍指向原本永不更新的 null 实例。
     */
    private fun bindPrimaryDecoupleHook(targets: HookTargets, classLoader: ClassLoader): Boolean {
        return runCatching {
            val readStoreClass = XposedHelpers.findClass(targets.readStoreClass!!, classLoader)
            val viewModelClass = XposedHelpers.findClass(targets.viewModelClass!!, classLoader)
            val stateFlowClass = XposedHelpers.findClass(targets.stateFlowImplClass!!, classLoader)

            val getValueMethod = stateFlowClass.getDeclaredMethod(targets.stateFlowGetValueMethod!!).apply {
                isAccessible = true
            }
            val stateFlowCtor = stateFlowClass.getDeclaredConstructor(Any::class.java).apply {
                isAccessible = true
            }
            val rawStateField: Field = stateFlowClass.declaredFields
                .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == Any::class.java }
                ?.apply { isAccessible = true }
                ?: run {
                    log("Primary hook aborted: raw state field not found in ${stateFlowClass.name}")
                    return false
                }

            val stateFlowFields: List<Field> = viewModelClass.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) && it.type == stateFlowClass }
                .onEach { it.isAccessible = true }

            if (stateFlowFields.isEmpty()) {
                log("Primary hook aborted: no ${stateFlowClass.name} fields found in ${viewModelClass.name}")
                return false
            }

            XposedHelpers.findAndHookConstructor(
                viewModelClass,
                readStoreClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val vm = param.thisObject ?: return
                        var decoupled = 0
                        for (field in stateFlowFields) {
                            val originalFlow = runCatching { field.get(vm) }.getOrNull() ?: continue
                            val initialValue = runCatching { getValueMethod.invoke(originalFlow) }.getOrNull()
                            if (initialValue != null) continue

                            if (!hasWrapperReferencing(vm, field, originalFlow)) {
                                log("Skipped decoupling ${viewModelClass.name}.${field.name}: no wrapper flow found (relying on UI fallback)")
                                continue
                            }

                            val rawNullSentinel = runCatching { rawStateField.get(originalFlow) }.getOrNull()
                            if (rawNullSentinel == null) {
                                log("Skipped decoupling ${viewModelClass.name}.${field.name}: null sentinel unavailable")
                                continue
                            }

                            runCatching {
                                val sinkFlow = stateFlowCtor.newInstance(rawNullSentinel)
                                field.set(vm, sinkFlow)
                                decoupled++
                                log("Decoupled ${viewModelClass.name}.${field.name} from public StateFlow (zero hot-path hooks)")
                            }.onFailure { err ->
                                log("Failed to decouple ${viewModelClass.name}.${field.name}: $err")
                            }
                        }
                        if (decoupled == 0) {
                            log("No _popup field decoupled in ${viewModelClass.name}; UI fallback remains active")
                        }
                    }
                },
            )

            log("Primary decouple hook active on ${viewModelClass.name}(${readStoreClass.name}) [0 hot-path hooks]")
            true
        }.onFailure { err ->
            log("Failed to bind primary decouple hook: $err")
        }.getOrDefault(false)
    }

    /**
     * 检查 ViewModel 中是否存在另一个包装字段（如 ReadonlyStateFlow `val popup = _popup.asStateFlow()`）
     * 持有对 [originalFlow] 的引用，确认将写入端替换为哑元流后订阅端仍保持原 null 实例。
     */
    private fun hasWrapperReferencing(vm: Any, sourceField: Field, originalFlow: Any): Boolean {
        for (other in vm.javaClass.declaredFields) {
            if (other == sourceField || Modifier.isStatic(other.modifiers)) continue
            if (other.type.isPrimitive) continue
            val wrapper = runCatching {
                other.isAccessible = true
                other.get(vm)
            }.getOrNull() ?: continue
            if (wrapper === originalFlow) continue

            var cls: Class<*>? = wrapper.javaClass
            while (cls != null && cls != Any::class.java) {
                for (inner in cls.declaredFields) {
                    if (Modifier.isStatic(inner.modifiers) || inner.type.isPrimitive) continue
                    val ref = runCatching {
                        inner.isAccessible = true
                        inner.get(wrapper)
                    }.getOrNull()
                    if (ref === originalFlow) return true
                }
                cls = cls.superclass
            }
        }
        return false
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
