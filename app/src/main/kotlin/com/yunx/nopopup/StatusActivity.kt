package com.yunx.nopopup

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 轻量模块状态与使用说明页（仅通过 LSPosed 管理器点开，不在桌面创建图标）。
 */
class StatusActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dp = { value: Int ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                resources.displayMetrics,
            ).toInt()
        }

        val targetInfo = queryTargetAppStatus()

        val root = ScrollView(this).apply {
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        container.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 22f
        })

        container.addView(TextView(this).apply {
            setPadding(0, dp(12), 0, 0)
            textSize = 15f
            text = buildString {
                appendLine("目标应用：com.yunx.app（$targetInfo）")
                appendLine()
                appendLine("功能说明：")
                appendLine("• 自动拦截 YunX 启动后弹出的公告/推广对话框（零闪烁）")
                appendLine("• 完整保留顶栏公告图标、未读红点角标、公告列表页与详情页")
                appendLine("• 采用 DexKit 动态特征匹配 + 按版本缓存，直接兼容上游官方原版升级")
                appendLine()
                appendLine("启用方法：")
                appendLine("1. 在 LSPosed 管理器中启用本模块")
                appendLine("2. 作用域勾选「云析（com.yunx.app）」（模块已默认声明推荐作用域）")
                appendLine("3. 强行停止 YunX 后重新打开即可生效，无需重启手机")
                appendLine()
                appendLine("验证方式：")
                appendLine("打开 LSPosed 日志，搜索关键词 [YunX-NoPopup] 即可查看定位命中与拦截记录。")
            }
        })

        root.addView(container)
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun queryTargetAppStatus(): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo("com.yunx.app", PackageManager.PackageInfoFlags.of(0))
            } else {
                packageManager.getPackageInfo("com.yunx.app", 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                info.versionCode.toLong()
            }
            "已安装 v${info.versionName} ($code)"
        } catch (_: Exception) {
            "未安装"
        }
    }
}
