# MiniHub 原生级重构 — 实施蓝图（jadx 源码定稿）

> 2026-12-08 · 基于本地 dex jadx 反编译实证
> 状态：**研究完成，实施未开始，未上机**
> 记忆：`originos-connect-group-native` / `minihub-native-architecture`

---

## 1. 结论先行

**原生级入口找到了：`QSConnectGroupTileInteractor.loadTileSpec()`**

连接组（控制中心右下那个 2x2 卡）的原生实现只有 26 行：

```java
public final void loadTileSpec() {
    ArrayList specs = superTileRepo.getConnectGroupTileSpecs(spsMode);
    for (TileRecord tr : _tileRecords.getValue()) {     // 清旧
        tr.tile.removeCallback(tr.callback);
        tr.tile.destroy();
    }
    ArrayList list = new ArrayList();
    for (String spec : CollectionsKt___CollectionsKt.take(specs, 3)) {   // ⚠ 硬编码 3
        VivoQSTile tile = superHost.createTile(spec, false);            // 真实磁贴
        tile.setVivoQSModel(new VivoQSModel(TileType.CONNECT_GROUP_ITEM,
                                            TileSizeEnum.SIZE_1x1_CONNECT_GROUP_ITEM));
        list.add(superHost.createTileRecord(tile));                     // 真实 TileRecord
    }
    _tileRecords.setValue(list);
}
```

**关键点**：
- 磁贴来自 `superHost.createTile(spec, false)` —— 100% 真实系统磁贴
- `setVivoQSModel(new VivoQSModel(TileType.CONNECT_GROUP_ITEM, TileSizeEnum.X))` 决定**尺寸和类型**
- `take(specs, 3)` 硬编码了只有 3 个

**我们要的 7 个磁贴 + 4x1/2x2 尺寸，全部可以通过 hook 这一个方法实现，不需要任何自建 View。**

---

## 2. 实施设计

### 2.1 Hook 目标

```java
类: com.vivo.systemuiplugin.systemui.vivoqscenter.mvvm.domain.QSConnectGroupTileInteractor
方法: loadTileSpec()V
```

### 2.2 实现（伪代码）

```java
hook(loadTileSpec):
    // 方案 X1：完全接管 —— 自己构建 7 个 TileRecord
    chain.proceed();                      // 先让系统建立基础 3 个（拿到 superHost 引用）
    
    SuperQSTileRepository repo   = getField(this, "superTileRepo");
    VivoSuperQSTileHost    host  = getField(this, "superHost");
    MutableStateFlow       flow  = getField(this, "_tileRecords");
    
    // 清掉系统建的 3 个
    for (TileRecord tr : (List) flow.getValue()) {
        tr.tile.removeCallback(tr.callback);
        tr.tile.destroy();
    }
    
    // 按我们的顺序和尺寸重建 7 个
    String[]     specs = {"wifi", "bluetooth", "cellular", "hotspot",
                          "location", "vivo_share", "airplane"};
    TileSizeEnum[] sizes = {SIZE_1x4, SIZE_2x2, SIZE_2x2, SIZE_2x2,
                            SIZE_2x2, SIZE_1x4, SIZE_1x4};
    List<TileRecord> out = new ArrayList<>();
    for (int i = 0; i < specs.length; i++) {
        VivoQSTile t = host.createTile(specs[i], false);
        t.setVivoQSModel(new VivoQSModel(TileType.CONNECT_GROUP_ITEM, sizes[i]));
        out.add(host.createTileRecord(t));
    }
    flow.setValue(out);   // StateFlow → UI 自动重绘
```

### 2.3 必须先验证的 5 件事

| # | 问题 | 验证方式 |
|---|---|---|
| 1 | `TileSizeEnum.SIZE_1x4` 在 CONNECT_GROUP_ITEM 上下文里渲染成什么样 | 先只改尺寸，看截图 |
| 2 | `take(3)` 改 7 后，父容器 `connect_group` 会不会被撑破 | 磁贴容器尺寸是 2x2，装 7 个会溢出 |
| 3 | spec 名：`vivo_share` / `airplane` / `hotspot` / `location` 是否合法 | `createTile` 返回 null 就说明不对 |
| 4 | 改完 `_tileRecords` 后谁触发重绘 | StateFlow 订阅者（ViewModel） |
| 5 | 长按展开的入口在哪 | 见 §3 |

**问题 2 是致命的**：`connect_group` 本身是 `SIZE_2x2`，塞 7 个磁贴必然溢出。
所以真正的做法应该是：**改布局配置让 connect_group 变成 1x4 通栏（或多行），而不是硬塞**。

---

## 3. 三条路径（按优先级）

### 路径 A：hook `loadTileSpec`（主方案）

```java
hook(QSConnectGroupTileInteractor.loadTileSpec):
    chain.proceed();                        // 先跑原逻辑，保证 superHost 等引用就绪

    VivoSuperQSTileHost host = getField(this, "superHost");
    MutableStateFlow   flow = getField(this, "_tileRecords");

    // 清掉系统刚建的 3 个
    for (TileRecord tr : (List) flow.getValue()) {
        tr.tile.removeCallback(tr.callback);
        tr.tile.destroy();
    }

    // 用系统自己的 createTile 建我们想要的 7 个
    String[]  specs = {"wifi","bluetooth","cellular","hotspot",
                       "location","vivo_share","airplane"};
    TileSizeEnum[] sizes = {SIZE_1x4, SIZE_2x2, SIZE_2x2, SIZE_2x2,
                            SIZE_2x2, SIZE_1x4, SIZE_1x4};
    List<TileRecord> out = new ArrayList<>();
    for (int i = 0; i < specs.length; i++) {
        VivoQSTile t = host.createTile(specs[i], false);
        t.setVivoQSModel(new VivoQSModel(TileType.CONNECT_GROUP_ITEM, sizes[i]));
        out.add(host.createTileRecord(t));
    }
    flow.setValue(out);                     // 系统 View 自己重绘
```

**为什么这是原生级**：磁贴是系统 `createTile` 建的真磁贴（点击/状态/图标/玻璃全原生），
推给系统自己的 `StateFlow`，由系统自己的 View 渲染。**没有任何自建 View。**

**待解决**：`connect_group` 本身是 2x2，塞 7 个会溢出 → 需要配合路径 B 腾出空间。

### 路径 B：改布局 JSON（辅助，只腾空间）

`Settings.Secure["super_qs_tiles"]` 是系统自己存布局的地方（用户在"编辑控制中心"
拖磁贴写的就是它）。定位：**只用来给连接组腾出足够的纵向空间，不承载交互**。

```json
{"items":[
  {"spec":"connect_group","size":"SIZE_1x4","slot":{"row":0,"column":0}},
  {"spec":"recycle_group","size":"SIZE_1x4","slot":{"row":1,"column":0},
   "childItems":[{"spec":"wifi","size":"SIZE_1x1"}, ...]}
]}
```

### 路径 C：改插件 smali（最终兜底）

如果 hook 时序/性能问题严重，再反编译 `SystemUIPlugin.apk` 改 smali 做 Magisk 模块。
iOS-Control-Center-HyperOS 就是这么做的。工作量大，作为最后手段。

---

## 4. 长按展开（二级菜单交互）

### ❌ 路径已证伪：vivo 详情页只服务 4 种 tile

`VivoQsTileDetailDialog.onStart()` 实证（jadx 207-284 行）：

```java
switch (mTile) {
    case "flashlight":  mDetailLayout = FlashlightDetailLayout.create(...)
    case "focus_mode":  mDetailLayout = VivoFocusModeDetailLayout.create(...)
    case "volume":      mDetailLayout = VivoVolumeDetailKt.convertOrInflate(...)
    case "brightness":  mDetailLayout = inflate(...VivoQsBrightnessDetail)
    default:            VLog.e("createDetailLayout: type is not exist");  // null!
}
```

**WiFi / 蓝牙 / 移动数据 / 热点 / 定位 / 互传 根本没有详情页。**
这彻底解释了之前 `mDetailLayout` 恒为 null —— 不是时机问题，是系统压根不创建。

→ **复用系统详情容器这条路永久排除。**

### ✅ 剩下的真原生机制

1. **`recycle_group` 的 childItems 展开** —— 系统原生有"通栏容器 + 子磁贴"，长按/点击是否有展开动画需实测
2. **`connect_group` 内容扩展** —— hook `loadTileSpec`，让 2x2 卡承载更多真实磁贴
3. **布局 JSON 重排** —— 直接改 `super_qs_tiles`，让想要的磁贴出现在想要的位置

其中 **2 + 3 组合**最可行：先用 JSON 把 `connect_group` 排成 1x4 通栏（空间够），
再用 hook 让它装 7 个磁贴并分别设成 4x1 / 2x2 尺寸。

---

## 5. 立即可做（不上机的前置工作）

1. ✅ 研究完成（本节）
2. ⬜ 研究 `QsDetailLayoutOpenScene` / `VivoQSDetailLayoutController`（长按展开机制）
3. ⬜ 确认 `createTile` 支持的 spec 全集
4. ⬜ 编写 JSON 构造脚本（本地，不执行）
5. ⬜ 备份方案：`settings get secure super_qs_tiles` 存文件

---

## 6. 纪律

- ⚠️ 用户明确要求：**写完前不上机**
- ⚠️ 不再给自建 View 打补丁
- ⚠️ 部署间隔 ≥90 秒
- ⚠️ 改之前先备份 `super_qs_tiles`
