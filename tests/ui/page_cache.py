#!/usr/bin/env python3
"""Sidebar page-switch cache guard: reuse built pages, keep statsPage/media semantics."""
from pathlib import Path
s=(Path(__file__).resolve().parents[2]/'app/src/main/java/com/aion/assistant/ui/MainActivity.java').read_text()
def block(start,end):
    return s[s.index(start):s.index(end,s.index(start))]
sw=block('    private void switchModule(int idx) {','    private void buildPage(LinearLayout container) {')
assert 'statsPage = new Object();' in sw, 'switch must rotate statsPage token'
assert 'mediaPreviewRefresh = null;' in sw and 'mediaPreviewGeneration++;' in sw, 'switch must drop in-flight media preview'
assert 'buildPage(container);' in sw and 'refreshAdbStatus();' in sw, 'switch rebuilds only the page slot and adb status'
assert 'buildSections();' not in sw.split('if (navItems == null)')[1].split('return;')[1], 'cached path must not fall back to full rebuild'
assert 'item.setOnClickListener(v -> switchModule(idx));' in s, 'sidebar click uses switchModule'
assert 'sidebarFilter = MOD_SETTINGS;\n                    buildSections();' not in s, 'settings entry uses switchModule'
bs=block('    private void buildSections() {','    private void buildPage(LinearLayout container) {')
assert 'LinearLayout container = findViewById(R.id.ll_sections);' in bs and 'clearPageCache();' in bs, 'full rebuild drops stale cached pages'
bp=block('    private void buildPage(LinearLayout container) {','    /** 左栏底部按钮：图标在上、文字在下')
head=bp[:bp.index('        LinearLayout main = new LinearLayout(this);')]
for need in ['pageCache[module]','container.addView(cached','tvHeaderStatus = pageAdbTexts[module]','adbPillDot = pageAdbDots[module]',
             'rowsScrollView = pageScrolls[module]','mediaPreviewRefresh = module == MOD_MEDIA ? pageRefreshers[module] : null',
             'refresher.run()','refreshAllPills(cached)']:
    assert need in head, 'cache hit branch missing '+need
tail=bp[bp.index('        LinearLayout main = new LinearLayout(this);'):]
for need in ['if (module == MOD_MEDIA) pageRefreshers[MOD_MEDIA] = mediaPreviewRefresh;','pageCache[module] = main;','pageScrolls[module] = pageScroll;','pageAdbTexts[module] = tvHeaderStatus;','pageAdbDots[module] = adbPillDot;']:
    assert need in tail, 'fresh build must register '+need
assert 'pageRefreshers[MOD_OVERVIEW] = () -> loadStatsCard(cells);' in s
assert 'pageRefreshers[MOD_APPS] = () -> loadAppsPage(' in s
assert 'pageRefreshers[MOD_TASKS] = () -> loadTasksPage(bentoBoot);' in s
for loader in ['private void loadStatsCard(final SwStatCell[] cells) {','private void loadAppsPage(']:
    body=s[s.index(loader):]
    assert 'final Object pageToken = statsPage;' in body[:body.index('\n    }\n')], 'overview/apps loader must capture current statsPage token'
tasks=s[s.index('    private void loadTasksPage(final LinearLayout bentoBoot) {'):]
assert 'isFinishing() || isDestroyed()' in tasks[:tasks.index('\n    }\n')], 'tasks loader keeps destroy guard'
# 缓存页可滚动与生命周期：子页按内容高度布局，onDestroy 释放缓存，任务 loader 拒绝过期回调。
assert "pageScroll.setFillViewport(true);" in s
assert "pageScroll.addView(page, new ScrollView.LayoutParams(-1, -2));" in s, "cached page must wrap content so ScrollView keeps full scroll range"
destroy=s[s.index("    @Override protected void onDestroy() {"):]
destroy=destroy[:destroy.index("\n    }")]
assert "statsPage = null;" in destroy and "clearPageCache();" in destroy, "destroy releases cached pages"
tasks=s[s.index("    private void loadTasksPage(final LinearLayout bentoBoot) {"):]
tasks=tasks[:tasks.index("\n    }")]
assert "final Object token = statsPage;" in tasks, "tasks loader captures current token"
assert "token != statsPage" in tasks, "tasks loader discards stale callback"
assert "private LinearLayout swInfoRowLive" in s and "row.setTag((Runnable) () -> val.setText(value.get()));" in s, "live info rows re-read on cache hit"
assert "v.setTag((Runnable) () -> v.setText(swMemoryText()));" in s and "v.setTag((Runnable) () -> v.setText(swNightText()));" in s, "hero memory/night cells re-read on cache hit"
assert "swInfoRowLive(R.drawable.ic_taskmgr" in s and "this::swUptimeText" in s, "system status card uses live rows"
print('PASS page cache: sidebar switch reuses built page, refreshers re-run with fresh statsPage token, scroll range kept, full rebuild/destroy clears cache')
