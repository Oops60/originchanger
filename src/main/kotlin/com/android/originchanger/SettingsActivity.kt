package com.android.originchanger

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.Canvas
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sign
import kotlin.math.pow
import kotlin.math.PI
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.render.backdrops.LayerBackdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberLayerBackdrop
import io.github.neoruaa.glasmio.glass.rememberSharedGlassBackdrop
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.preference.GlasmioSwitchPreference
import io.github.neoruaa.glasmio.scaffold.GlasmioPageBody
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBar
import io.github.neoruaa.glasmio.ui.GlasmioTabItem

/**
 * OriginChanger 设置面板（Glassmio / iOS 27 Liquid Glass）。
 *
 * ══════════════════════════════════════════════════════════════
 * ⚠️ 这是模块**唯一的用户界面**，桌面图标打开的就是这里。
 * ══════════════════════════════════════════════════════════════
 *   要加设置项 / 新页面，请改这个文件：
 *     · 加 Tab        → enum class Tab（需要 SfSymbol 图标）
 *     · 加条目        → 对应的 xxxItems()（LazyListScope 扩展函数）
 *     · 加开关        → GlasmioSwitchPreference
 *     · 加可点击行    → GlasmioListRow(..., onClick = ...)
 *
 *   不要新建 Activity 当入口，也不要手撸 LinearLayout / TextView 页面。
 *   详见仓库根目录 AGENTS.md 第零节。
 *
 *   构建：`tools\build-and-install.ps1`（Gradle，含本页，~6.3 MB）
 *          `build.ps1`（只编 Xposed 模块，不含本页）
 *
 * 实现上完全按 Glasmio 官方 sample 的写法组织：
 *   rememberLayerBackdrop → rememberSharedGlassBackdrop → GlasmioBackdropProvider → 底栏
 * 底栏需要采样真实滚动内容才能呈现 Liquid Glass，缺了这条链就会发灰。
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GlasmioTheme {
                SettingsRoot()
            }
        }
    }
}

private enum class Tab(val label: String, val symbol: SfSymbol) {
    Appearance("外观", SfSymbol.Sparkles),
    ControlCenter("控制中心", SfSymbol.SquareStack),
    MiniHub("二级菜单", SfSymbol.Layers),
    Status("状态", SfSymbol.Waveform),
    About("关于", SfSymbol.InfoCircle),
}

@Composable
private fun SettingsRoot() {
    var tab by remember { mutableStateOf(Tab.ControlCenter) }
    val compact = remember { mutableFloatStateOf(0f) }
    val items = remember { Tab.entries.map { GlasmioTabItem(it, it.label, it.symbol) } }

    // 与官方 sample 一致：先有 layer backdrop，再派生出底栏用的 shared backdrop
    val navigationBackdrop = rememberLayerBackdrop()
    val bottomBackdrop = rememberSharedGlassBackdrop(navigationBackdrop, navigationBackdrop)

    Box(Modifier.fillMaxSize()) {
        TabPage(tab = tab, backdrop = navigationBackdrop)

        GlasmioBackdropProvider(bottomBackdrop) {
            GlasmioNavigationBar(
                items = items,
                selectedKey = tab,
                onSelected = { tab = it },
                onExpand = {},
                compactProgress = compact,
                compactSize = 44.dp,
                backdrop = bottomBackdrop,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 8.dp)
                    .navigationBarsPadding(),
            )
        }
    }
}

@Composable
private fun TabPage(tab: Tab, backdrop: LayerBackdrop) {
    val listState = rememberLazyListState()
    val dir = LocalLayoutDirection.current
    GlasmioPageBody(
        contentPadding = PaddingValues(horizontal = 20.dp),
        scrollBarState = listState,
        backdrop = backdrop,
        modifier = Modifier.fillMaxSize(),
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(dir),
                end = padding.calculateEndPadding(dir),
                top = 56.dp,
                bottom = 140.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "title") {
                Text(
                    "OriginChanger",
                    style = IosTypography.largeTitle,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            when (tab) {
                Tab.Appearance -> appearanceItems()
                Tab.ControlCenter -> controlCenterItems()
                Tab.MiniHub -> miniHubItems()
                Tab.Status -> statusItems()
                Tab.About -> aboutItems()
            }
        }
    }
}

// ───────────────────────────── 外观 ─────────────────────────────
private fun LazyListScope.appearanceItems() {
    item("ap-battery") {
        GlasmioGroupedList {
            GlasmioListRow(
                "电池镂空数字",
                subtitle = "状态栏电量按 1% 精确取帧",
                systemName = "battery.100percent",
                showTopSeparator = false,
            )
            GlasmioListRow(
                "信号图标定制",
                subtitle = "自绘 5G / 箭头",
                systemName = "antenna.radiowaves.left.and.right",
            )
        }
    }
    item("ap-note") { Note("外观开关尚在接入，当前为只读展示。") }
}

// ─────────────────────────── 控制中心 ───────────────────────────
private fun LazyListScope.controlCenterItems() {
    item("cc-glass") {
        GlasmioGroupedList {
            GlasmioListRow(
                "面板玻璃",
                subtitle = "iOS 风格毛玻璃背景",
                systemName = "square.on.square",
                showTopSeparator = false,
            )
            GlasmioListRow(
                "磁贴玻璃",
                subtitle = "磁贴材质与高光",
                systemName = "square.grid.2x2",
            )
        }
    }
    item("cc-layout") {
        GlasmioGroupedList {
            GlasmioListRow(
                "四宫格扩展",
                subtitle = "连接中心 2x2 组合",
                systemName = "square.grid.3x3",
                showTopSeparator = false,
            )
            GlasmioListRow(
                "展开组合磁贴",
                subtitle = "右下角小 2x2 一键展开",
                systemName = "arrow.up.left.and.arrow.down.right",
            )
            GlasmioListRow(
                "媒体卡片",
                subtitle = "原 qscard 能力",
                systemName = "music.note",
            )
        }
    }
    item("cc-corners") { CornerSettings() }
}

// ─────────────────────── 控制中心圆角设置（G3 连续打断）───────────────────────
/**
 * 与 SystemUI 侧 CcG3Corner 共用同一套超椭圆连续曲率公式与 CcCornerConfig 配置。
 * 保存后按文件 mtime 通知 hook，下一次下拉控制中心即生效，无需重启 SystemUI。
 */
@Composable
private fun CornerSettings() {
    val ctx = LocalContext.current
    var cfg by remember { mutableStateOf(CcCornerConfig.load(ctx)) }
    var savedOk by remember { mutableStateOf(true) }

    fun update(mutate: (CcCornerConfig.Config) -> Unit) {
        val next = cfg.copy()
        mutate(next)
        savedOk = CcCornerConfig.save(ctx, next)
        cfg = next
    }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        GlasmioGroupedList {
            GlasmioListRow(
                "圆角与连续曲率",
                subtitle = "G3 连续打断圆角 · 与 SystemUI 同一套渲染",
                systemName = "square.on.square",
                showTopSeparator = false,
            )
        }

        GlasmioGroupedList {
            CornerPreview(cfg)
        }

        GlasmioGroupedList {
            GlasmioSwitchPreference(
                title = { Text("启用 G3 连续打断圆角") },
                description = "关闭后恢复系统原生圆角",
                checked = cfg.enabled,
                onCheckedChange = { on -> update { it.enabled = on } },
                showTopSeparator = false,
            )
            CornerSlider(
                title = "G3 曲率指数 N",
                value = cfg.g3N,
                range = 2.0f..4.5f,
                default = 2.3f,
                suffix = "",
                onValue = { v -> update { it.g3N = v } },
            )
            CornerSlider(
                title = "2×2 连接区 / 媒体卡圆角",
                value = cfg.bigCardDp,
                range = 8f..60f,
                default = 28f,
                suffix = " dp",
                onValue = { v -> update { it.bigCardDp = v } },
            )
            CornerSlider(
                title = "4×1 横条圆角",
                value = cfg.rowCardDp,
                range = 8f..60f,
                default = 28f,
                suffix = " dp",
                onValue = { v -> update { it.rowCardDp = v } },
            )
            GlasmioListRow(
                "恢复默认",
                subtitle = "N=2.3（iOS 圆润曲率） · 全部 28dp",
                systemName = "arrow.counterclockwise",
                onClick = {
                    update {
                        it.enabled = true
                        it.g3N = 2.3f
                        it.bigCardDp = 28f
                        it.rowCardDp = 28f
                    }
                },
            )
        }

        Note(
            if (savedOk)
                "保存后下拉控制中心即生效，无需重启 SystemUI。1×1 圆格与亮度/音量滑条保持正圆与胶囊，不受影响。"
            else "保存失败：请检查应用存储权限。"
        )
    }
}

@Composable
private fun CornerSlider(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    default: Float,
    suffix: String,
    onValue: (Float) -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = IosTypography.footnote, modifier = Modifier.weight(1f))
            Text(
                (if (suffix.isEmpty()) "%.2f".format(value) else "%.1f".format(value)) + suffix,
                style = IosTypography.footnote,
            )
        }
        Slider(
            value = value,
            onValueChange = onValue,
            valueRange = range,
        )
        if (kotlin.math.abs(value - default) > 0.01f) {
            Text(
                "默认 ${if (suffix.isEmpty()) "%.2f".format(default) else "%.1f".format(default)}$suffix",
                style = IosTypography.footnote,
            )
        }
    }
}

/** 与 CcG3Corner 完全一致的超椭圆连续曲率 Path（N=2 圆弧，N>3 严格 G3）。 */
private fun g3Path(rect: Size, radius: Float, exp: Double): Path {
    val r = radius.coerceAtMost(minOf(rect.width, rect.height) / 2f)
    val p = Path()
    val l = 0f; val t = 0f; val rt = rect.width; val b = rect.height
    fun corner(cx: Float, cy: Float, sx: Int, sy: Int, fromTop: Boolean) {
        for (i in 0..32) {
            val a = (PI / 2) * (if (fromTop) (32 - i) else i) / 32
            val c = cos(a); val s = sin(a)
            val x = (cx + sx * r * sign(c) * kotlin.math.abs(c).pow(exp)).toFloat()
            val y = (cy + sy * r * sign(s) * kotlin.math.abs(s).pow(exp)).toFloat()
            p.lineTo(x, y)
        }
    }
    p.moveTo(l + r, t)
    p.lineTo(rt - r, t)
    corner(rt - r, t + r, +1, -1, true)
    p.lineTo(rt, b - r)
    corner(rt - r, b - r, +1, +1, false)
    p.lineTo(l + r, b)
    corner(l + r, b - r, -1, +1, true)
    p.lineTo(l, t + r)
    corner(l + r, t + r, -1, -1, false)
    p.close()
    return p
}

@Composable
private fun CornerPreview(cfg: CcCornerConfig.Config) {
    val scale = 0.32f           // 551px 宽卡 → 176dp 预览
    val density = 4f
    val cardW = 551f * scale
    val cardH = 553f * scale
    val rowH = 248f * scale
    val gap = 56f * scale
    val circleSize = 246f * scale
    val rBig = (cfg.bigCardDp * density / 551f) * cardW
    val rRow = (cfg.rowCardDp * density / 551f) * cardW
    val exp = (2f / cfg.g3N).toDouble()
    val fill = Color(0x55A0A8B4)
    val stroke = Color(0x88D8DEE8)

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(300.dp)
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        val x0 = 0f
        val x1 = cardW + gap
        // 2×2 连接区 / 媒体卡
        val big = g3Path(Size(cardW, cardH), rBig, exp)
        translate(x0, 0f) {
            drawPath(big, fill)
            drawPath(big, stroke, style = Stroke(1.5.dp.toPx()))
        }
        // 右上 4×1 横条 ×2
        val row = g3Path(Size(cardW, rowH), rRow, exp)
        translate(x1, 0f) {
            drawPath(row, fill)
            drawPath(row, stroke, style = Stroke(1.5.dp.toPx()))
        }
        translate(x1, rowH + gap) {
            drawPath(row, fill)
            drawPath(row, stroke, style = Stroke(1.5.dp.toPx()))
        }
        // 左侧两个 4×1 横条
        translate(x0, cardH + gap) {
            drawPath(row, fill)
            drawPath(row, stroke, style = Stroke(1.5.dp.toPx()))
        }
        translate(x0, cardH + gap * 2 + rowH) {
            drawPath(row, fill)
            drawPath(row, stroke, style = Stroke(1.5.dp.toPx()))
        }
        // 1×1 圆格（始终正圆）
        val circle = g3Path(Size(circleSize, circleSize), circleSize / 2f, 2.0)
        val cy = cardH + gap * 3 + rowH * 2
        for (i in 0..3) {
            translate(x1 + i * (circleSize + 14f), cy) {
                drawPath(circle, fill)
                drawPath(circle, stroke, style = Stroke(1.5.dp.toPx()))
            }
        }
    }
}

// ─────────────────────────── 二级菜单 ───────────────────────────
//
// 二级菜单（连接中心展开后的 7 个槽位）的排序与开关。
// 前 3 个槽位在一级菜单的大圆里显示，后 4 个在右下角的小圆里。
// 数据用 MiniHub 的静态数组（与 SystemUI 侧共享同一份持久化文件），
// 这里用 Compose 状态做镜像，改动后回写并 save()。
private fun LazyListScope.miniHubItems() {
    item("mh-title") {
        GlasmioGroupedList {
            GlasmioListRow(
                "二级菜单布局",
                subtitle = "前 3 个在大圆，后 4 个在右下小圆",
                systemName = "layers",
                showTopSeparator = false,
            )
        }
    }
    item("mh-slots") {
        MiniHubSlotList()
    }
}

/**
 * 7 个槽位的可编辑列表。
 *
 * MiniHub 的状态是 Java 静态数组，Compose 看不到它的变化，
 * 所以这里用 [remember] 建一份镜像；每次改动都回写静态数组 → save() → 重新镜像，
 * 保证界面与 SystemUI 侧读到的数据一致。
 */
@Composable
private fun MiniHubSlotList() {
    val ctx = LocalContext.current
    val count = MiniHub.SLOT_COUNT
    // revision 只用于触发重组：真正数据仍在 MiniHub 里
    var revision by remember { mutableIntStateOf(0) }
    // 最近一次保存结果：false 时给用户明确提示，不再静默丢弃
    var savedOk by remember { mutableStateOf(true) }

    @Suppress("UNUSED_EXPRESSION")
    revision // 读取以建立订阅

    fun persist() {
        savedOk = MiniHub.save(ctx)
        revision++
    }

    androidx.compose.foundation.layout.Column(
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        if (!savedOk) {
            GlasmioGroupedList {
                GlasmioListRow(
                    "保存失败",
                    subtitle = "改动只在本次运行有效，重启后恢复默认",
                    systemName = "exclamationmark.triangle",
                    titleColor = androidx.compose.ui.graphics.Color(0xFFFF453A),
                    showTopSeparator = false,
                )
            }
        }
        for (slot in 0 until count) {
            val tileId = MiniHub.tileIdAt(slot)
            val on = MiniHub.enabledAt(slot)
            val wide = MiniHub.isWide(slot)
            GlasmioGroupedList {
                GlasmioSwitchPreference(
                    title = { Text(MiniHub.tileName(tileId)) },
                    description = (if (slot < 3) "大圆" else "小圆") +
                            (if (wide) " · 4x1" else " · 2x2") +
                            " · 位置 ${slot + 1}",
                    checked = on,
                    onCheckedChange = { next ->
                        MiniHub.setEnabled(slot, next)
                        persist()
                    },
                    showTopSeparator = false,
                )
                if (slot > 0) {
                    GlasmioListRow(
                        "上移",
                        systemName = "chevron.up",
                        onClick = {
                            MiniHub.swap(slot, slot - 1)
                            persist()
                        },
                    )
                }
                if (slot < count - 1) {
                    GlasmioListRow(
                        "下移",
                        systemName = "chevron.down",
                        showTopSeparator = slot > 0,
                        onClick = {
                            MiniHub.swap(slot, slot + 1)
                            persist()
                        },
                    )
                }
            }
        }
    }
}

// ───────────────────────────── 状态 ─────────────────────────────
private fun LazyListScope.statusItems() {
    item("st-hook") {
        GlasmioGroupedList {
            GlasmioListRow(
                "模块注入",
                subtitle = "查看 SystemUI 是否已加载",
                systemName = "checkmark.seal",
                showTopSeparator = false,
            )
            GlasmioListRow(
                "Guard 保护",
                subtitle = "崩溃循环自动降级",
                systemName = "shield",
            )
        }
    }
    item("st-repair") {
        val ctx = LocalContext.current
        GlasmioGroupedList {
            GlasmioListRow(
                "运行自愈",
                subtitle = "修复 LSPosed 注入",
                systemName = "wrench.and.screwdriver",
                showTopSeparator = false,
                onClick = { ctx.startActivity(Intent(ctx, RepairActivity::class.java)) },
            )
        }
    }
}

// ───────────────────────────── 关于 ─────────────────────────────
private fun LazyListScope.aboutItems() {
    item("ab-main") {
        GlasmioGroupedList {
            GlasmioListRow("OriginChanger", detail = "1.0", showTopSeparator = false)
            GlasmioListRow(
                "基于 HyperChanger",
                subtitle = "ColdP 的开源实现",
                systemName = "link",
            )
            GlasmioListRow("AGPL-3.0", systemName = "scroll")
        }
    }
    item("ab-coming") {
        GlasmioGroupedList {
            GlasmioListRow(
                "应用倾斜",
                subtitle = "HC 的窗口倾斜效果（占位，待实现）",
                systemName = "rotate.3d",
                showTopSeparator = false,
                enabled = false,
            )
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = IosTypography.footnote,
        modifier = Modifier.padding(horizontal = 20.dp),
    )
}
