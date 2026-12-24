# Apple SwiftUI / HIG 设计语言落地说明（车机版）

参考 Apple Human Interface Guidelines 与 SwiftUI 默认组件行为，原生 Java 自绘实现，不引入第三方库。

## 设计原则
- **层级靠材质与留白，不靠描边堆叠**：背景 systemGroupedBackground + 彩色光晕，内容浮在 regularMaterial 毛玻璃上。
- **Large Title**：页面标题 46sp 粗体，副标题 18sp secondaryLabel，左对齐，无面包屑。
- **insetGrouped 分组**：组标题在卡外（13sp 大写灰字，letterSpacing），卡片圆角 26，行间分隔线从文字处内缩，组间 28dp 留白。
- **侧边栏（NavigationSplitView）**：毛玻璃浮卡，选中项 accent 色胶囊高亮，图标为 SF Symbols 风格实心圆角块（52dp，圆角 14，系统色渐变）。
- **系统色**：systemBlue #007AFF/#0A84FF、systemGreen #34C759/#30D158、systemOrange、systemPurple、systemPink、systemTeal、systemGray；开关开态 #30D158。
- **控件自绘**：iOS 开关 62×36、白滑块带阴影；分段控件灰轨道+选中白块；滑杆白圆 thumb+系统色轨道；胶囊按钮。
- **字体层级**：大标题 46 / 组标题 13 大写 / 行标题 23 semibold / 副标题 16 secondary / 状态胶囊 15。
- **浅深两套**：浅色 #F2F2F7 底+白卡+黑字；深色纯黑底+#1C1C1E 卡+白字，secondaryLabel #98989F，separator #38383A。
- **车机适配**：触控目标 ≥72dp 行高 96dp；uiScale 按 1920×1080 设计稿等比缩放（clamp 0.6–1.3），1560×700 与 1920×1080 同版式。
- **信息架构**：概览只放状态行不堆开关；文件管理/壁纸行下内联展开设置，不跳二级页。
