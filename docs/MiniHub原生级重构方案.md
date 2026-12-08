# MiniHub 二级菜单「原生级体验」重构方案

> 2026-12-08 · 基于 HC 源码 + iOS-Control-Center-HyperOS 模块 README 深度研究
> 性质：**设计文档**，未改代码、未碰设备。

---

## 0. 现状问题（用户反馈）

1. **交互**：点击没反应、长按打开/关闭混乱、系统手势退出体验差
2. **页面**：割裂 —— 自建 View 盖在系统上，跟原生不是一个体系

---

## 1. 两个参考项目的研究结论

### 1.1 HyperChanger（本地源码，可读）

核心 6 条机制（详见记忆 `hyperchanger-native-feel-mechanism`）：

1. **复用系统容器，不自建** —— hook `qsDetail.mDetailContainer`，只改样式
2. **跟随系统展开进度** —— hook `setExpansion(float)`，所有效果挂在系统进度 `f` 上
3. **玻璃读系统资源** —— `notification_glass_params_normal` 42 槽配方，只做百分比微调
4. **层级坑** —— `setMiShadow` 会抬升 elevation 把模糊盖到前景上，必须清 0
5. **脏检查** —— 参数不变不重绘
6. **Default 模式完全跟随系统**

### 1.2 iOS-Control-Center-HyperOS（GitLab，闭源模块）

README 关键描述（https://gitlab.com/mods-center/iOS-Control-Center-HyperOS）：
- **"modules that expand in place"** —— 模块**原地展开**，不是覆盖一层
- **"Jelly effect and reworked open/close animations"** —— 果冻效果 + 重做开关动画
- **"switch to keep the stock animation"** —— 可保留系统原生动画
- **"long-press any page to enter edit mode"** —— 长按任意页进入编辑
- 实现载体：Magisk/KernelSU 模块，替换 SystemUI 插件 (`com.vivo.systemuiplugin`)

仓库只有编译产物（无源码），无法直接读实现。但其设计哲学与 HC 一致：**改系统自己的东西，而不是盖一层**。

---

## 2. 当前 MiniHub 的病根

| 问题 | 现状 | 为什么割裂 |
|---|---|---|
| 页面 | `new FrameLayout` 全屏覆盖 + `addView` 到 `NotificationShadeWindowView` | 与系统容器无关，是"外挂层" |
| 动画 | 打开瞬间自己播 `ValueAnimator` + 逐行 delay | 与系统下拉进度脱节 |
| 点击 | `OnClickListener` + `OnTouchListener` 双重绑定，ACTION_UP 时 cancel+animate | 与 click 判定打架 |
| 长按 | 只在 `br_container` 挂打开，菜单内无法长按关闭 | 开/关不对称 |
| 返回 | `ViewRootImpl` hook + `OnBackInvokedCallback` 双重拦截 | 互相打架，可能吞掉控制中心返回 |
| 空白关闭 | 屏幕坐标 vs 相对坐标混用 | 碰巧能用，不严谨 |

---

## 3. 重构方案（分两阶段）

### 阶段 A：交互重构（低风险，先做）

**目标**：消除所有交互打架，做到"点哪关哪、长按开关、返回只关菜单"

1. **长按开/关统一**
   - `br_container` 长按 → 打开（保留）
   - 二级菜单 root 长按 → 关闭（新增）
   - 两者互斥：`sOpen` 判断

2. **磁贴点击简化**
   - 去掉 `card.setOnTouchListener` 里 ACTION_UP 的 `animate().cancel()+animate()`
   - 改用 `StateListAnimator` 或只 DOWN 放大、UP 交给系统
   - `OnClickListener` 只负责切换 + 回读

3. **返回手势单一化**
   - **只保留 ViewRootImpl hook**（最可靠，能拦所有返回）
   - **移除 `OnBackInvokedCallback` 注册**（避免双重拦截）
   - `close()` 里不再需要反注册逻辑

4. **空白关闭坐标修正**
   - `recordTileRect` 改存**相对 root** 坐标（getLocationInWindow - root 位置）
   - 与 `e.getX/Y` 一致

### 阶段 B：页面/动画重构（高风险，后做）

**目标**：从"盖一层"变为"原地展开"

**方案 B1（保守，推荐）**：保留自建 View，但让动画跟随系统
- hook 系统的 `qsExpansion`（已有 `applyContainerExpansion` 先例）
- 二级菜单的 alpha/scale 挂到系统进度，下拉时连续出现

**方案 B2（激进，原生级）**：复用系统详情容器
- 找到 vivo 的 `qsDetail` 等价容器
- 把 7 个磁贴注入系统容器，而不是自建 root
- 玻璃用系统配方（`getQsInActiveMaterialParam` 微调）
- 风险：vivo 的详情页结构未完全摸清，可能耗时

---

## 4. 执行纪律（血泪教训）

- ⚠️ 刚因频繁 `pkill SystemUI` 触发过安全模式警告
- **两次重启间隔 ≥90 秒**
- **改一次 = 部署一次 = 验证一次，不要连着试**
- 阶段 A 改完只部署一次验证

---

## 5. 待用户确认

- 先做阶段 A（交互重构）？
- 还是 A+B 一起做？
- B 选 B1（保守）还是 B2（激进原生级）？
