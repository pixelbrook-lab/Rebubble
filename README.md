<p align="center">
  <img src="assets/icon.png" alt="Rebubble Icon" width="96" height="96" />
</p>

<h1 align="center">Rebubble</h1>

<p align="center">
  轻量级 Android 13–16 Xposed / LSPosed 模块，让失活白屏的通知气泡随时点开即活。
</p>

---

**Rebubble** 体积约 41 KB，无桌面图标、无后台常驻服务、不联网，内置原生纯矢量 Adaptive Icon（支持 Android 13+ 单色主题图标）。它专门解决 **Android 13–16 上通知气泡展开后变成一片纯白、或者划掉后台后气泡跟着消失** 的通病。

## 为什么需要它

如果你平时用通知气泡回复消息、看对话（例如 Antigravity、Telegram、部分聊天或 AI 助手应用），在 HyperOS、ColorOS、OriginOS、One UI 乃至原生 Android 14–16 上，常会遇到这几种糟心情况：

- **多任务上滑清后台后，气泡彻底白屏**：悬浮球还在，点开顶部图标也都在，但正文区域只剩一块纯白卡片，怎么点、怎么从 `+` 溢出区重新点回都打不开。
- **应用只是退到后台，没杀进程，点气泡照样白屏**：Android 15/16 收紧了后台弹出限制，部分没有前台界面的应用发出的通知气泡会被系统直接拦截，结果界面不报错也不消失，就卡死在纯白界面。
- **一划后台，正在看的气泡连同 `+` 溢出区里的记录一起没了**：清后台时系统顺手把该应用的通知全部撤销，气泡管理模块直接连坐把气泡一锅端。

## 装完之后的直观变化

- **清后台不再白屏**：即使把原应用从多任务卡片划掉强停，桌面悬浮球或 `+` 溢出区里的气泡点开后会自动冷启动原应用并正常加载对应会话。
- **不需要为了防白屏把应用加锁或改无限制省电**：照常省电、照常划卡清后台，不影响续航。
- **多气泡切换不串会话**：同时开多个同一应用的对话气泡，强停后逐个点开依然各自对应原本的对话。
- **后台未打开过的应用也能正常弹出气泡**：不再被系统后台弹出限制莫名拦成白屏。
- **卸载或停用应用后不留幽灵气泡**：应用一旦被卸载或停用，气泡会自动清理干净，不会卡在屏幕上。

## 适用范围与兼容边界

- **系统版本**：Android 13–16（API 33–36），通用适配基于 AOSP 气泡框架的系统（已实机验证小米 HyperOS 3 / Android 16，架构层面零写死机型或 ROM 内部类编号，适用于 AOSP、Pixel、HyperOS、ColorOS、OriginOS、One UI 等）。
- **Root 与框架要求**：
  - 现代框架：Vector、支持 libxposed API 101/102 的新版 LSPosed；
  - 经典框架：支持经典 Xposed API 82–93 的 LSPosed v1.9.x 等。
- **仅作用于单个系统进程**：只需勾选 **系统界面（`com.android.systemui`）**，不需要勾选其他任何应用。
- **无损回滚、不影响普通通知**：不会修改任何应用数据；禁用或卸载模块并重启系统界面（或重启手机）即可 100% 恢复原状。
- **已知边界**：
  - 仅针对使用 `PendingIntent` 构造的通知气泡生效；原生使用快捷方式 ID（`ShortcutInfo`）构造的气泡本身不受上述失效问题影响，模块不会干预。
  - 若某应用的气泡本身需要跨应用拉起其他非公开页面，或携带临时文件 URI 授权，模块会主动放行原逻辑，不越权代启。

## 安装与使用

1. 从 [Releases](https://github.com/pixelbrook-lab/Rebubble/releases) 下载最新 `Rebubble-v*.apk` 并安装。
   - 若使用 Vector 框架，建议覆盖安装时通过 ADB 执行：`adb install -r --no-incremental Rebubble-v1.0.0.apk`。
2. 打开 LSPosed / Vector 管理器，启用 **Rebubble**，作用域仅勾选 **系统界面（`com.android.systemui`）**。
3. 重启系统界面或重启手机即可生效。

## 本地自行编译

无需 Gradle 联网拉取重型依赖，准备好 JDK 11+、Android SDK（含 `build-tools` 与 `android-36`）以及 `libxposed` API Jar 即可秒级直编：

```powershell
# Windows (PowerShell)
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:ANDROID_HOME = 'C:\path\to\android-sdk'
$env:LIBXPOSED_API_JAR = 'C:\path\to\api-102.0.0-api.jar'
# 可选：指定自定义签名密钥；不填则自动生成临时调试签名
# $env:KEYSTORE_PATH = '...\release.p12'
# $env:KEY_ALIAS = 'rebubble'
# $env:KEYSTORE_PASS = '...'
.\build.ps1
```

```bash
# Linux / macOS
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export LIBXPOSED_API_JAR=/path/to/api-102.0.0-api.jar
./build.sh
```

<details>
<summary>开发者技术说明：根因链路、通用 Hook 锚点与安全边界</summary>

### 根因机制

1. **强停注销 `PendingIntentRecord`（`cancelReason=4 / OWNER_FORCE_STOPPED`）**：部分应用采用 `Notification.BubbleMetadata.Builder(PendingIntent, Icon)` 构建气泡。当用户清理后台触发 `forceStopPackage` 时，AMS 将其 `PendingIntentRecord` 置为已取消；WM Shell 通过异步 `WindowContainerTransaction.sendPendingIntent` 拉起任务时不抛异常，导致 `BubbleExpandedView` 的 `mInitialized` 锁死、`mTaskId=-1` 永久白屏并在 `ShellTaskOrganizer` 泄漏 `TaskViewTaskController:null` Launch Cookie。
2. **Android 15/16 BAL 拦截（`result code=102 / START_ABORTED`）**：当宿主应用处于后台且未获前台豁免时，三方 `creatorUid` 签发的 `PendingIntent` 在 `TaskView.startActivity` 中可能触发 `Abort background activity starts`，导致 `ShellTransitions: onAbort` 与白屏。
3. **`REASON_PACKAGE_CHANGED (5)` 连坐清理**：`forceStopPackage` 使 NMS 撤销应用通知并派发 `reason=5`，`BubblesManager` 的通知监听器会顺手移除栈内及溢出区气泡。

### 跨 ROM 通用切点设计（零硬编码 `$数字` / `$$ExternalSyntheticLambda`）

模块仅绑定四个 AOSP 稳定公开切点，内部匿名类与合成 Lambda 均在运行时按类型与方法特征动态发现：

- `com.android.wm.shell.bubbles.BubbleController.<init>`：捕获控制器、`Context`、`BubbleData` 及自适应参数顺序的 `removeBubble`（兼容 Android 13/14 `(String, int)` 与 Android 15/16 `(int, String)`）。
- `com.android.wm.shell.bubbles.Bubble.setEntry`：缓存原始 `Intent`，并读取 `mPendingIntentCancelListener` 实际运行时类动态 Hook 其 `onCanceled(PendingIntent)`，原地重建 SystemUI 归属的长生 `PendingIntent` 并阻断取消流程。
- `com.android.wm.shell.taskview.TaskViewTransitions.startActivity`（兼容 Android 13 `TaskViewTaskController.startActivity` 与 `TaskView.startActivity`）：统一拦截传统气泡栈与 BubbleBar 入口，且经接口分发不会被 ART 静态内联；结合 `BubbleData` 与弱引用表反查归属 `Bubble`（非气泡 `TaskView` 零干预）；在 Android 14+ 通过独立轻壳 `PendingIntent(IIntentSender)` 直连 AMS `addCancelListener`/`removeCancelListener` 同步探活（覆盖溢出区已被 `unregisterCancelListener` 的气泡），按需原地重签并替换 `PendingIntent` 入参放行；对已卸载/停用或彻底无有效 `Intent` 的僵尸气泡主动调 `removeBubble(10, key)` 清理。
- `com.android.systemui.statusbar.notification.collection.NotifPipeline.addCollectionListener`：运行时动态识别 `BubblesManager` 注册的 `NotifCollectionListener` 内部类（辅以结构扫描兜底）并 Hook `onEntryRemoved`，对 `reason == 5`、携带 `BubbleMetadata` 且宿主包仍已安装启用的气泡阻止误删。

### 安全与隔离保证

- **严格同包边界校验**：`AMS.getIntentForIntentSender` 对已取消记录仍可取回原始 `Intent`，但在借用 `SystemUI` 权限（`START_ANY_ACTIVITY` / `START_ACTIVITIES_FROM_BACKGROUND`）重签 `PendingIntent` 前，强制校验目标 `ComponentName`/包名必须等于原 `PendingIntent` 创建者包名，严禁跨包提权。
- **零碰撞独立 `requestCode`**：每个 `bubbleKey` 分配单调递增独立 `requestCode`，彻底避免 `Intent.filterEquals` 忽略 Extras 导致的多气泡串会话。
- **双引擎兼容**：单 APK 同时内嵌 `META-INF/xposed/*`（libxposed API 101/102）与 `assets/xposed_init`（经典 Xposed API 82–93），经编译期 `compileOnly` 接口 stub 构建，不打包任何外部框架实现。

</details>

## 开源协议

[MIT License](LICENSE)
