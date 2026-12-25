# Aion Assistant · Gnoix 风格 UI 改造方案

> 参考仓库：https://github.com/oilycn/Gnoix （commit `1568aed5fa6611507bef059b0aef888edc655ee1`，release v1.3.40，iOS 16+ SwiftUI，AGPL-3.0）
> 只学习设计语言与组件结构，不复制代码（AGPL 代码不进入本项目）。
> 预览：`index.html`，截图在 `shots/`（1920×1080 实尺寸渲染）。

---

## 1. 一句话结论

把现在「多彩渐变光斑 + 磨砂玻璃 + 大卡片网格」的首页，换成 Gnoix 的「**瓷白晨雾 / 深墨曜石**」体系：安静画布 + 顶部一处环境光、纯色卡片 + 发丝描边、同心圆角、彩色渐变图标块、**分组卡片 + 行式条目**、紧凑胶囊分段。保留横屏左栏（车机比手机更适合），左栏加宽到 348dp（主人反馈车上 300dp 偏小）并换成 Gnoix 的分组列表语言。

---

## 2. Gnoix UI 设计语言拆解（源码实测）

| # | 设计点 | 源码依据 | 关键值 |
|---|---|---|---|
| 1 | 双态调色板 | `Gnoix/Core/UI/GnoixDesignSystem.swift:29-52` | 画布 浅 `rgb(0.961,0.965,0.978)`≈#F5F6FA / 深 `rgb(0.045,0.048,0.062)`≈#0C0C10；卡片 浅 #FFFFFF / 深 `rgb(0.095,0.100,0.125)`≈#181A20 |
| 2 | 抬升填充 / 描边 | 同上 `:39-52` | elevatedFill 深：白 7.5%；浅：`rgba(15,23,41,0.055)`。cardBorder 深：白 8.5%；浅：`rgba(15,23,41,0.065)` |
| 3 | 同心连续圆角 | 同上 `:8-14` | hero 22 / card 18 / rowCard 16 / control 12 / icon 11 |
| 4 | 顶部环境光 | 同上 `:56-83` | 单一 RadialGradient：中心 `(0.28, -0.05)`，endRadius 340，高 320；深色 15% 透明、浅色 9% |
| 5 | 卡片材质 | 同上 `:85-127` | 浅色：静态柔和阴影 `radius 12, y 5, 5.5% #0F1729`；深色：无阴影靠描边；可选 `tintWash`（状态色 6%/11% 左上渐变）+ `accentBorder`（状态色 22% 描边） |
| 6 | 图标徽标 | 同上 `:162-225` | 32×32 圆角 9，颜色渐变（color → color 82% 左下到右上）+ 白色符号；或 soft tint（14% 底 + 原色图标）；Hero 58×58 圆角 14 |
| 7 | 分组卡片 | 同上 `:227-303` | 卡外 13sp semibold 小标题（可带 11.5sp 副标题）；卡内行式条目，分隔线 0.5px，默认左缩进 58（= 14 内边距 + 32 图标 + 12 间距） |
| 8 | 行式条目 | `Gnoix/Views/SettingsView.swift:776-810` | 图标 32 + 标题 15sp medium + 副标题 11.5sp secondary + 右侧值/箭头；行内边距 14×11.5 |
| 9 | 紧凑胶囊分段 | `GnoixDesignSystem.swift:305-373` | 胶囊轨道 elevatedFill + 描边；选中项为白色胶囊（深色 14% 白）+ accent 文字 + 轻阴影 |
| 10 | 值胶囊 / 状态标签 | `GnoixDesignSystem.swift:375-405`、`AutoSignView.swift:3052+` | 值胶囊：elevatedFill + 描边 + chevron.up.chevron.down；状态标签：10sp bold、12% 色底、同色文字 |
| 11 | Hero 卡 | `SettingsView.swift:325-414` | 58 图标 + 21 bold 标题 + 版本胶囊 + 副标题 + 右侧 tinted 胶囊动作 |
| 12 | Bento 双列卡 | `SettingsView.swift:416-512` | 图标块左上 + chevron 右上 + 标题 15 semibold + 摘要 11.5 secondary |
| 13 | 状态迷你卡 | `GnoixMultitaskSettingsView.swift:586-624` | 38 soft-tint 图标 + 标题 13.5 semibold + 状态色副标题 11.5 + chevron；`accentBorder` + `tintWash` 表示开启 |
| 14 | 应用行卡片 | `AutoSignView.swift:3052-3180` | 48 应用图标圆角 11 + 名称 15.5 semibold + 等宽包名 11.5 + 状态标签 + 右侧实心胶囊按钮 |
| 15 | 胶囊按钮 | `AutoSignView.swift:2993-3050` | 68×32 实心胶囊，13.5 bold 白字；或 12% tint 底 + 同色文字 |
| 16 | 按压反馈 | `GnoixDesignSystem.swift:139-160` | 按压缩放 0.978 + 透明度 0.92；spring response 0.22 / damping 0.80 |

---

## 3. 车机适配规则

Gnoix 是手机竖屏、近距观看（15sp 正文）；车机是 1920×1080 @160dpi 横屏、约 60–80cm 观看、行驶中触摸。按 **×1.35** 标定字号与控件，触控目标 ≥ 44dp。

| 项目 | Gnoix（phone） | 车机方案（dp=px @160dpi） |
|---|---|---|
| 页面标题 | 17sp inline nav | 36sp bold（原 46sp 收小，减少压迫感） |
| 页面副标题 | — | 17sp secondary |
| 分组小标题 | 13sp semibold | 16sp semibold |
| 行标题 | 15sp medium | 21sp semibold |
| 行副标题 | 11.5sp | 16sp |
| 正文/值 | 13–15sp | 17–18sp |
| 状态标签 | 9.5–10sp | 13sp bold |
| 图标徽标 | 32×32 r9 | 44×44 r13（行内）/ 48×48 r14（Bento）/ 76×76 r20（Hero） |
| 圆角 | 22/18/16/12/11 | 30/24/20/16/13 |
| 行高 | ~56 | 86（分组行）/ 92（应用行） |
| 开关 | iOS Toggle | 60×34（轨道 #34C759/#30D158，白钮 28） |
| 分段胶囊 | 高 ~29 | 高 46（文字 17，选中白胶囊） |
| 左右边距 | 16 | 26；卡片间距 18 |
| 侧栏 | 无（底部 Tab） | 保留左栏 **348dp**（原 300dp，主人要求放大），圆角 28 卡片，图标块 44dp，模块文字 22sp |

---

## 4. Design Tokens（直接可写进 Java 常量）

### 4.1 颜色

| Token | 浅色（瓷白晨雾） | 深色（深墨曜石） |
|---|---|---|
| canvas | `#F5F6FA` | `#0C0C10` |
| card | `#FFFFFF` | `#181A20` |
| side | `#FFFFFF` | `#15171C` |
| elevatedFill | `#0F17290E` (5.5%) | `#FFFFFF13` (7.5%) |
| cardBorder / hairline | `#0F172911` (6.5%) | `#FFFFFF16` (8.5%) |
| 文本主 | `#0F1729` | `#FFFFFF` |
| 文本副 | `#0F172994` (58%) | `#EBEBF599` (60%) |
| 文本弱 | `#0F172957` (34%) | `#EBEBF55C` (36%) |
| 卡片阴影 | `0 10px 24px rgba(15,23,41,.055) + 0 2px 5px rgba(15,23,41,.035)` | 无 |
| 顶部环境光 | `rgba(10,132,255,.10)` 径向 900×520 @ (28%,-5%) | `rgba(10,132,255,.16)` |
| 强调色 | 蓝 #007AFF / 绿 #34C759 / 橙 #FF9500 / 黄 #D99B00 / 紫 #AF52DE / 粉 #FF2D55 / 青 #30B0C7 / 靛 #5856D6 / 灰 #8E8E93 / 红 #FF3B30 | 蓝 #0A84FF / 绿 #30D158 / 橙 #FF9F0A / 黄 #FFD60A / 紫 #BF5AF2 / 粉 #FF375F / 青 #40C8E0 / 靛 #5E5CE6 / 灰 #98989F / 红 #FF453A |

> 浅色使用 iOS light 系统色、深色使用 dark 系统色（Gnoix 用 SwiftUI 系统色自适应，效果一致）。

### 4.2 圆角 / 间距

- 圆角：Hero 30、卡片 24、行 20、控件 16、图标块 13、胶囊 999。
- 屏边距 26；侧栏 300；栏间距 22；卡片间距 18；行内边距 24；行内图标-文字间距 16；分隔线左缩进 84（= 24 + 44 + 16）。
- 图标块渐变：`linear-gradient(135deg, 白 24%, 黑 14%)` 叠在基色上（等价 Gnoix color→color@82%）。
- 状态 tintWash：卡片 `linear-gradient(135deg, 状态色 10% → 透明 58%)` + 1px 状态色 22% 描边。

---

## 5. 页面改造清单

### 5.1 概览（`buildOverviewPage`）
- 顶栏：标题 36 + 副标题；右侧状态胶囊（ADB 已开启 / 夜间 · 跟随车机）。
- Row1：Hero 设备卡（76 渐变车图标 + 型号 30 bold + 3 个 tag + 版本胶囊；下方 3×3 信息格：设备/系统/版本/屏幕/内存/存储/运行时长/进程/昼夜）。
- Row1 右：2×2 统计卡（可用内存 / 存储空间 / 后台进程 / 运行时长，带 6px 进度条）。
- 「车机状态」4 张 `statusMiniCard`：日行灯 / 沉浸模式 / 车机壁纸 / 文件管理；开启的卡用 tintWash + 状态色描边，状态文字用状态色。
- 「快捷开关」分组卡：ADB 开关 / 悬浮返回键 / 权限与自启（行 + 开关 / 箭头）。

### 5.2 系统控制（`buildSystemPage`）
- 左列：开关分组卡（ADB / 返回键 / 日行灯）；旋转与熄屏分组卡（两行用 `GnoixCompactPillToggle`：自动·0°·90°·180°·270°；30秒·1分钟·2分钟·5分钟·10分钟·永不）；更多（系统工具、Shell 终端）。
- 右列：显示与沉浸分组卡——沉浸模式行 + 就地展开内嵌面板（恢复系统栏「执行」、全局沉浸开关、policy_control 值胶囊、全部关闭并恢复）；当前状态分组卡（昼夜 / 屏幕 / 内存 / 运行时长）。
- 开关状态「无法读取」用 `?` 灰胶囊，与现有三态逻辑一致。

### 5.3 应用管理（`buildAppsPage`）
- 顶部 3 张迷你统计卡（已安装应用 / 本地应用包 / 后台进程）。
- 「最近使用」分组卡：AppRowCard 式行（62 应用图标 + 名称 21 + 状态 tag + 等宽包名 14.5 + 箭头）。
- 「管理」分组卡：应用管理 / 本地商店 / 后台管理（带数量值）。

### 5.4 任务与终端（`buildTasksPage`）
- 两张 Bento 入口卡（开机任务 / Shell 终端，含 meta 行）。
- 「常用命令」分组卡：3 条预设命令（等宽文本）+ 自定义命令行；底部 footer 说明。

### 5.5 媒体与壁纸 / 快捷操作 / 设置
- 同一套语言：媒体卡用 Hero/Bento；文件管理用分组卡 + 内嵌面板；设置页用「外观与网络」式分组卡（权限管理、自启管理、昼夜模式分段、关于/致谢 + 版本胶囊）。
- 二级页（DisplayActivity / WallpaperActivity / FileManagerActivity 等）按同一 token 改背景/卡片/按钮即可，不动业务逻辑。

---

## 6. 实现方式（最小改动）

现有 `MainActivity.java`（v0.5.24，3848 行）已经有 SwiftUI 风格层（`swCardBg / swInsetBg / swTile / swText / swRound / buildPill / buildSegmented` 等），改造集中在视觉层，不动 Toggle/Options 业务逻辑：

1. **新增 `SwTokens.java`**（或 MainActivity 内部常量类）：上表全部颜色/圆角/字号；`light()/dark()` 按 `palette.night` 取值。
2. **改材质**：`swCardBg()` → 纯色 + `setStroke(1px, border)`，浅色加 `setElevation`/自绘阴影（Android `GradientDrawable` 不支持 blur；用 `setShadowLayer` 的 TextView 或 9-patch/自绘一层柔和阴影；深色不阴影）；去掉 `HomeGlassDrawable` 的多光斑，换成 1 个 RadialGradient（`android.graphics.RadialGradient` 自绘 View 或 `GradientDrawable` 的 radial 类型）。
3. **改图标块**：`swTile()` 由 20% tint 改为渐变实心（`GradientDrawable.Orientation.TL_BR`，颜色→加深 14%）；需要 soft 状态时保留 tint 分支。
4. **改行/分组卡**：新增 `swGroupCard()`（卡外标题 + 圆角 24 容器 + 行 + 缩进分隔线）；`buildEntryRow` 改为 44 图标 + 21/16 字号 + 17 值 + 箭头；分隔线缩进 84。
5. **改开关/分段**：`SwSwitch` 尺寸 62×36 → 60×34（或保留 62×36 也可）；`buildSegmented` 改成 Gnoix 胶囊轨道 + 选中白胶囊（当前是独立圆角块）。
6. **改标题/侧栏**：页面标题 46→36；侧栏选中态用 elevatedFill 胶囊；品牌区加版本胶囊；图标 38→44。
7. **逐页替换**：按 5.1–5.5 重排 `buildOverviewPage / buildSystemPage / buildAppsPage / buildTasksPage / buildMediaPage / buildQuickPage / buildSettingsPage`，复用现有 Feature/Toggle/Options，不改控制器。
8. **验证**：`scripts/build_release.py --execute`（assembleRelease + lintRelease + HOST_REGRESSIONS_PASS）；模拟器 `emulator-5558` 截图核对 1920×1080；真车装车后核对浅色/深色、点击热区、滚动。

**工作量估计**：视觉层重构 + 7 页重排，约 1 个完整工作日；可先做「概览 + 系统控制」两页出 APK 给主人看效果，再铺开到其余页面。

---

## 6.1 实施状态（2026-12-25 09:45）

- 已按主人选择先做 **概览 + 系统控制** 两页（`dev/source-glass-immersive-20261223` 分支，VPS `/root/aion_wt_1225`），同时全局落地：Gnoix 画布/环境光（`HomeGlassDrawable`）、纯色卡+发丝描边（`swCardBg/swInsetBg`）、渐变图标块（`swTile`）+ soft tint（`swTileSoft`）、分组卡/行/标签/值胶囊/胶囊按钮、胶囊分段（`buildSegmented`）、放大左栏（348dp）与 36sp 页标题、顶部夜间/ADB 状态胶囊。
- 构建：`build_release.py --execute --bump-version` → **v0.5.25 (75)**，lint 0 error / 317 warnings，HOST_REGRESSIONS_PASS；APK 3,298,238 B，SHA256 `df30a67083ad3831b55cf705b09e027d5d4df9eda86bb065f77e4c7aba573760`，证书 c8a2e9bc…。
- 模拟器（Android 8.1 / 1920×1024）已验证：概览/系统控制浅色+深色、沉浸展开面板、状态迷你卡 tint、点击状态卡进壁纸页；其余 5 页沿用新材质/新分段（布局未重排）。
- 未装车、未合 main、未打 tag。
- **v0.5.26 (76) 第二批（09:55–10:50）**：主人 10:14 确认「全部按此修改；其它主题不要了只留这一版；昼夜模式支持首选和自动跟随车机」。
  - 其余 5 页全部按 Gnoix 语言重排：应用管理（3 迷你统计卡 + AppRowCard 最近使用 + 管理分组卡）、媒体与壁纸（壁纸分组卡 + 媒体监听 + 昼夜模式行）、快捷操作（文件管理分组卡 + 展开面板 + 使用说明）、任务与终端（Bento 入口 + 常用命令等宽文本）、设置（外观/管理/关于分组卡）。
  - 单一主题：`ThemeManager.getStyle()` 恒为 `STYLE_SIDEBAR`，旧主题选择弹窗删除；侧栏「主题」按钮改「昼夜」直接打开昼夜模式；`palette()` 改为 Gnoix 瓷白晨雾/深墨曜石（其它 Activity 的 recolor 同步换色）。
  - 昼夜模式：`自动跟随车机` / `首选浅色` / `首选深色`（存储 0/1/2 不变，新增 `ThemeManager.saveNight`）；模拟器验证自动跟随时改系统 `ui_night_mode=2`，助手自动切深色。
  - 构建 v0.5.26 (76)：lint 0 error / 318 warnings，HOST_REGRESSIONS_PASS；APK 3,298,238 B，SHA256 `af749a6b1813cfd85dc4ce807d084e9dc258293cf378d9fec70c5af958d5de07`。

---

## 7. 与当前 UI 的主要差异（为什么更像 Gnoix）

| 维度 | 当前 v0.5.24 | 本方案 |
|---|---|---|
| 背景 | 多色渐变光斑 + 玻璃模糊 | 单色画布 + 顶部一处蓝色环境光 |
| 卡片 | 半透明磨砂、圆角 26、白 8.5% 描边 | 纯色表面、圆角 24、6.5%/8.5% 发丝描边、浅色静态阴影/深色无阴影 |
| 布局 | 大卡片网格（每功能一张卡） | 分组卡片 + 行式条目（Gnoix 设置页语言） |
| 图标 | 20% 色底 + 原色图标 | 渐变实心图标块 + 白色图标；状态卡用 soft tint |
| 分段 | 独立圆角块 | 胶囊轨道 + 选中白胶囊 + 强调色文字 |
| 页面标题 | 46sp | 36sp + 17sp 副标题 |
| 概览 | 设备大卡 + 状态大卡 7 张 | Hero + 2×2 统计 + 4 张状态迷你卡 + 快捷开关分组卡 |
| 应用 | 入口卡 | AppRowCard 式列表（图标/名称/等宽包名/状态标签） |

---

## 8. 预览与文件

- `index.html`：方案总览（手机可直接打开）
- `overview-light.html` / `overview-dark.html`：概览浅色/深色
- `system-light.html`：系统控制
- `apps-light.html`：应用管理
- `tasks-light.html`：任务与终端
- `shots/*.png`：1920×1080 渲染截图（`shots/hi/` 为 3840×2160 原图）
- `style.css` / `icons.js`：预览用样式与线性图标（仅为 mockup，不是产品代码）

> 备注：预览里的数值（86 个应用、3 个本地包、3 小时 12 分等）为占位示意；实际实现时全部走现有控制器读取，不写死。
