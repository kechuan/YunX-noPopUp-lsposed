# YunX-NoPopup (LSPosed 模块)

独立轻量 LSPosed 模块，直接作用于上游官方原版 **YunX（云析，`com.yunx.app`）**，仅屏蔽启动自动弹出的公告/推广对话框，**完整保留顶栏公告图标、未读角标、公告列表与详情页**。

## 工作原理（抗 R8 混淆、零热路径开销双防线）

1. **主防线（ViewModel 层一次性指针解耦，0 热路径 Hook）**
   - 借助 [DexKit](https://github.com/LuckyPray/DexKit) 通过本地持久化键（`announcement_prefs` / `read_ids`）定位 `AnnouncementReadStore` → 定位 `AnnouncementViewModel` 与 `StateFlowImpl`。
   - 仅在 `AnnouncementViewModel` 构造完成瞬间执行一次：将唯一初始值为 `null` 的内部写入端 `_popup` 替换为独立哑元 `StateFlowImpl`，而对外暴露给 Compose 的 `popup`（`ReadonlyStateFlow`）仍指向原本永不更新的 `null` 实例。
   - **完全不 Hook 全局高频 `StateFlowImpl` 更新方法**，下载、滑动与界面渲染 100% 保持原生路径零开销；`_list` 与 `unreadCount` 完全不受影响，公告页与未读红点角标 100% 保持原样。
2. **副防线（UI 层双保险）**
   - 通过特征字符串（`onDetail` / `onDismiss`）及资源 ID（`vm_announcement_latest` / `vm_announcement_view_detail`）兜底定位 `AnnouncementPopupDialog`，直接跳过弹窗渲染。
3. **版本缓存，冷启动零开销**
   - 仅在首次运行或 YunX 覆盖升级新版本后执行一次 DEX 扫描（约数十毫秒），定位结果按 `versionCode + lastUpdateTime` 缓存；日常启动直接读取缓存，不加载 `libdexkit.so`。

## 使用方法

1. 直接安装官方原版 YunX（`com.yunx.app`）。
2. 安装本模块 APK（`app/build/outputs/apk/release/app-release.apk`）。
3. 打开 **LSPosed 管理器** → 模块 → 启用 **「YunX 去启动公告弹窗」** → 勾选作用域 **「云析（com.yunx.app）」**。
4. 强行停止 YunX 后重新打开即可生效（无需重启系统）。
5. 可在 LSPosed 日志中搜索 `[YunX-NoPopup]` 查看命中与拦截日志。

## 本地构建

```bash
./gradlew testReleaseUnitTest assembleRelease
```

默认输出已签名的安装包：`app/build/outputs/apk/release/app-release.apk`。

## GitHub Actions 自动构建与发布

仓库内置 [.github/workflows/build.yml](.github/workflows/build.yml)：

- 每次推送到 `lsposed`（或 `main`/`master`）分支或手动触发 `workflow_dispatch`，自动执行单元测试、构建并上传已签名 APK 到 Actions Artifacts。
- 推送 `v*` 标签（例如 `git tag v1.0.0 && git push origin v1.0.0`）时，自动创建 GitHub Release 并附带安装包。
- 默认无需配置 Secrets 即可使用仓库自带 `debug.keystore` 产出可直接安装的 APK；如需使用自己的正式发布证书，在仓库 **Settings → Secrets and variables → Actions** 中配置 `KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` 四项即可自动切换。

