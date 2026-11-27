package com.yunx.nopopup

import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Modifier

/**
 * 基于 DexKit 的抗 R8 混淆目标定位器。
 * 不写死任何混淆后的类名、方法名或字段名，所有定位均依赖稳定的持久化键、运行时反射字段与资源 ID。
 */
object HookTargetLocator {

    private const val ATOMIC_REF_UPDATER = "java.util.concurrent.atomic.AtomicReferenceFieldUpdater"

    fun locate(
        bridge: DexKitBridge,
        latestStringResId: Int = 0,
        viewDetailStringResId: Int = 0,
        log: (String) -> Unit = {},
    ): HookTargets {
        // ---- 主防线：AnnouncementReadStore -> AnnouncementViewModel -> StateFlowImpl ----
        val readStore = locateReadStore(bridge)
        log("locateReadStore -> ${readStore?.name}")

        var viewModel: ClassData? = null
        var stateFlowImpl: ClassData? = null
        var getValueMethod: MethodData? = null
        var updateStateMethod: MethodData? = null
        var setValueMethod: MethodData? = null

        if (readStore != null) {
            val pair = locateViewModelAndStateFlow(bridge, readStore)
            if (pair != null) {
                viewModel = pair.first
                stateFlowImpl = pair.second
                log("locateViewModel -> ${viewModel.name}, StateFlowImpl -> ${stateFlowImpl.name}")

                getValueMethod = locateStateFlowGetValue(stateFlowImpl)
                updateStateMethod = locateStateFlowUpdateState(stateFlowImpl)
                setValueMethod = locateStateFlowSetValue(stateFlowImpl)
                log(
                    "StateFlowImpl methods -> getValue=${getValueMethod?.name}, " +
                        "updateState=${updateStateMethod?.name}, setValue=${setValueMethod?.name}"
                )
            }
        }

        // ---- 副防线（UI 层双保险）：AnnouncementPopupDialog ----
        val popupDialog = locatePopupDialog(bridge, latestStringResId, viewDetailStringResId)
        log(
            "locatePopupDialog -> ${popupDialog?.className}.${popupDialog?.name}" +
                "(${popupDialog?.paramTypeNames?.joinToString()})"
        )

        return HookTargets(
            readStoreClass = readStore?.name,
            viewModelClass = viewModel?.name,
            stateFlowImplClass = stateFlowImpl?.name,
            stateFlowGetValueMethod = getValueMethod?.name,
            stateFlowUpdateStateMethod = updateStateMethod?.name,
            stateFlowSetValueMethod = setValueMethod?.name,
            popupDialogClass = popupDialog?.className,
            popupDialogMethod = popupDialog?.name,
            popupDialogParamTypes = popupDialog?.paramTypeNames ?: emptyList(),
        )
    }

    /**
     * 定位 AnnouncementReadStore：
     * 使用持久化 SharedPreferences 名 "announcement_prefs" 与键名 "read_ids"。
     */
    private fun locateReadStore(bridge: DexKitBridge): ClassData? {
        val exact = bridge.findClass {
            matcher {
                usingStrings("announcement_prefs", "read_ids")
            }
        }
        if (exact.size == 1) return exact.first()

        val fallback = bridge.findClass {
            matcher {
                usingStrings("announcement_prefs")
            }
        }
        return fallback.singleOrNull() ?: exact.firstOrNull() ?: fallback.firstOrNull()
    }

    /**
     * 定位 AnnouncementViewModel 与其内部持有的 MutableStateFlow 实现类（StateFlowImpl）：
     * 1. 构造函数形参为 (AnnouncementReadStore)；
     * 2. 在候选中排除 ViewModelProvider.Factory（后者只持有 readStore 一个字段），
     *    选择持有 >= 2 个相同 StateFlowImpl 实例字段的类（AnnouncementViewModel 持有 _list/_detail/_popup 三个）。
     */
    private fun locateViewModelAndStateFlow(
        bridge: DexKitBridge,
        readStore: ClassData,
    ): Pair<ClassData, ClassData>? {
        val candidates = bridge.findClass {
            matcher {
                methods {
                    add {
                        name = "<init>"
                        paramTypes(readStore.name)
                    }
                }
            }
        }

        for (candidate in candidates) {
            val typeCounts = candidate.fields
                .filter { !Modifier.isStatic(it.modifiers) }
                .groupingBy { it.typeName }
                .eachCount()

            // 按该字段类型在 ViewModel 内出现次数从高到低检查（_list/_detail/_popup 共 3 个 StateFlowImpl 字段）
            val repeatedTypes = typeCounts.entries
                .filter { (type, count) ->
                    count >= 2 &&
                        type != readStore.name &&
                        !type.startsWith("java.") &&
                        !type.startsWith("android.")
                }
                .sortedByDescending { it.value }

            for ((typeName, _) in repeatedTypes) {
                val fieldClass = bridge.getClassData(typeName) ?: continue
                if (isStateFlowImpl(fieldClass)) {
                    return candidate to fieldClass
                }
            }
        }
        return null
    }

    /**
     * 判断一个类是否为 kotlinx.coroutines.flow.StateFlowImpl：
     * 必含 AtomicReferenceFieldUpdater 静态字段（用于反射操作 _state$volatile，R8 无法消除）。
     */
    private fun isStateFlowImpl(cls: ClassData): Boolean {
        val hasAtomicUpdaterField = cls.fields.any {
            Modifier.isStatic(it.modifiers) && it.typeName == ATOMIC_REF_UPDATER
        }
        if (!hasAtomicUpdaterField) return false
        val hasStateVolatileField = cls.fields.any {
            !Modifier.isStatic(it.modifiers) && it.name.contains("state", ignoreCase = true) && it.typeName == "java.lang.Object"
        }
        if (hasStateVolatileField) return true
        // 兜底：存在无参返回 Object 的 getValue 以及 (Object, Object)->boolean 的 updateState
        return locateStateFlowGetValue(cls) != null && locateStateFlowUpdateState(cls) != null
    }

    /** 定位 StateFlowImpl.getValue(): Object */
    private fun locateStateFlowGetValue(stateFlowImpl: ClassData): MethodData? {
        val candidates = stateFlowImpl.methods.filter {
            it.isMethod &&
                !Modifier.isStatic(it.modifiers) &&
                it.paramCount == 0 &&
                it.returnTypeName == "java.lang.Object"
        }
        // 优先匹配调用了 AtomicReferenceFieldUpdater.get(Object) 的方法
        candidates.firstOrNull { method ->
            method.invokes.any { it.className == ATOMIC_REF_UPDATER && it.name == "get" }
        }?.let { return it }

        return candidates.firstOrNull { it.name == "getValue" } ?: candidates.singleOrNull()
    }

    /** 定位 StateFlowImpl.updateState(Object, Object): Boolean（setValue / compareAndSet / emit 最终都汇总到此） */
    private fun locateStateFlowUpdateState(stateFlowImpl: ClassData): MethodData? {
        val candidates = stateFlowImpl.methods.filter {
            it.isMethod &&
                !Modifier.isStatic(it.modifiers) &&
                it.returnTypeName == "boolean" &&
                it.paramTypeNames == listOf("java.lang.Object", "java.lang.Object")
        }
        // compareAndSet 也是 (Object, Object)->boolean，但只有 updateState 直接调用 AtomicReferenceFieldUpdater.set
        candidates.firstOrNull { method ->
            method.invokes.any { it.className == ATOMIC_REF_UPDATER && it.name == "set" }
        }?.let { return it }

        // 兜底：compareAndSet 只是一层极短的代理调用，updateState 包含完整同步循环，指令数显著更长
        return candidates.maxByOrNull { it.opCodes.size }
    }

    /** 定位 StateFlowImpl.setValue(Object): Unit */
    private fun locateStateFlowSetValue(stateFlowImpl: ClassData): MethodData? {
        return stateFlowImpl.methods.singleOrNull {
            it.isMethod &&
                !Modifier.isStatic(it.modifiers) &&
                it.returnTypeName == "void" &&
                it.paramTypeNames == listOf("java.lang.Object")
        }
    }

    /**
     * 定位 AnnouncementPopupDialog（UI 层双保险）：
     * 路径 A：通过 Kotlin 参数非空校验字符串 "onDetail" + "onDismiss" 以及 Composable 5 参数签名精准定位。
     * 路径 B：若未来 R8 移除空参校验字符串，通过全局唯一资源 ID（vm_announcement_latest / vm_announcement_view_detail）
     *         反查实例化该 Compose Lambda 的 5 参数静态方法。
     */
    private fun locatePopupDialog(
        bridge: DexKitBridge,
        latestStringResId: Int,
        viewDetailStringResId: Int,
    ): MethodData? {
        // 路径 A：字符串特征 + 5 参数签名 (Announcement, Function0, Function0, Composer, int) -> void
        val byStrings = bridge.findMethod {
            matcher {
                modifiers = Modifier.STATIC
                returnType = "void"
                paramCount = 5
                usingStrings("onDetail", "onDismiss")
            }
        }.filter(::looksLikePopupDialogSignature)
        if (byStrings.size == 1) return byStrings.first()

        // 路径 B：通过资源 ID 追踪 lambda 的调用方
        val resIds = listOf(latestStringResId, viewDetailStringResId).filter { it != 0 }
        for (resId in resIds) {
            val lambdaMethods = bridge.findMethod {
                matcher {
                    usingNumbers(resId)
                }
            }
            for (lambdaMethod in lambdaMethods) {
                val lambdaClassName = lambdaMethod.className
                val callers = bridge.findMethod {
                    matcher {
                        modifiers = Modifier.STATIC
                        returnType = "void"
                        paramCount = 5
                        addInvoke {
                            declaredClass = lambdaClassName
                            name = "<init>"
                        }
                    }
                }.filter(::looksLikePopupDialogSignature)
                if (callers.size == 1) return callers.first()
            }
        }
        return byStrings.firstOrNull()
    }

    private fun looksLikePopupDialogSignature(method: MethodData): Boolean {
        val params = method.paramTypeNames
        if (params.size != 5) return false
        // param[1] (onDetail) 与 param[2] (onDismiss) 都是 Function0，类型相同；param[4] 是 Composer 的 changed: Int
        return params[1] == params[2] && params[4] == "int"
    }
}
