package com.vivo.batteryhollow

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.core.IosTypography
import io.github.neoruaa.glasmio.glass.GlasmioBackdropProvider
import io.github.neoruaa.glasmio.glass.render.backdrops.LayerBackdrop
import io.github.neoruaa.glasmio.glass.render.backdrops.rememberLayerBackdrop
import io.github.neoruaa.glasmio.glass.rememberSharedGlassBackdrop
import io.github.neoruaa.glasmio.icons.SfSymbol
import io.github.neoruaa.glasmio.scaffold.GlasmioPageBody
import io.github.neoruaa.glasmio.ui.GlasmioGroupedList
import io.github.neoruaa.glasmio.ui.GlasmioListRow
import io.github.neoruaa.glasmio.ui.GlasmioNavigationBar
import io.github.neoruaa.glasmio.ui.GlasmioTabItem

/**
 * OriginChanger 设置面板（Glassmio / iOS 27 Liquid Glass）。
 *
 * 完全按 Glasmio 官方 sample 的写法组织：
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
    Status("状态", SfSymbol.Waveform),
    About("关于", SfSymbol.InfoCircle),
}

@Composable
private fun SettingsRoot() {
    var tab by remember { mutableStateOf(Tab.Appearance) }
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
