# UI SwiftUI 风格重设计（2026-12-24，未装车）

- 文件：`ui/MainActivity.java`（2459→3948 行，新增 `buildSwiftUI()` 权重网格视觉层，保留全部 Feature/对话框/内联面板逻辑）；`ui/HomeGlassDrawable.java`（+2 行，夜间底色对齐）。
- 视觉：侧栏 292dp / 7 模块 / 底部返回·车机主页·主题；46sp 标题 + ADB 状态胶囊；卡片圆角 26、`rgba(28,28,30,.62)` + 白 8.5% 描边；52dp 图标块；自绘 `SwSwitch` 62×36 绿 #30D158、`SwSlider` 10dp 轨 + 28dp 钮、`SwGlyph`；iOS 分段控件。
- 布局：12 栏权重网格铺满内容区，替换 `stretchRows`；概览只显示 7 项状态行；文件管理 / 车机壁纸 / 自动亮度 / 沉浸模式在胶囊下方内联展开。
- 分辨率适配：`initUiScale()` → `uiScale = clamp(min(longSide/(1920*density), shortSide/(1080*density)), 0.6, 1.3)`；`dp()` 与 `ts()` 都乘 uiScale，不写死 px。1024×600 等极端小屏需把下限降到 0.53。
- 其他修复：`perms/PermController.java` 新增 `unsafeOpMethod()` 缓存反射句柄（SDK<28 直接走公开 API），消除权限页 600 行 NoSuchMethodException 堆栈。
- 验证：VPS assembleRelease + lintRelease 成功（lint 0 error / 333 warnings），HOST_REGRESSIONS_PASS；模拟器 emulator-5558 隔离包无 FATAL；未上真车。版本仍 70 / 0.5.20（未 bump，v0.5.21 APK 为重设计前源码所打，已过时）。
