# Third-Party Notices / 第三方致谢

OriginChanger is a **derivative work** of the open-source Xposed module
**HyperChanger** for the control-center (notification shade / Quick Settings)
portion of this project. The original design concepts, visual goals and tuning
parameters for the control-center glass effect come from HyperChanger; the hook
points were re-implemented against vivo / iQOO system classes and the vivo
MaterialSDK (`com.spacesystem.materialsdk.Material`,
`com.vivo.blur.VivoMaterialBlurDelegator`, SystemUI plugin
`com.vivo.systemuiplugin`), because HyperChanger's original hook targets are
Xiaomi/MIUI-private classes that do not exist on vivo devices.

---

## HyperChanger

- **Project**: https://github.com/ColdP/HyperChanger
- **Author / Copyright**: ColdP — see upstream `NOTICE` (Copyright 2026 btm_m)
- **License**: GNU Affero General Public License v3 (AGPL-3.0) / AGPL-3.0-or-later
  (see upstream `LICENSE` and `NOTICE`; earlier releases were MIT / Apache-2.0)
- **What is used / adapted**:
  - Control-center glass tuning concepts (panel background blur enhancement,
    tile / card glass material parameters, material-consumption-chain hooks)
  - The overall "keep the visual goal, re-target the hook points" adaptation
    methodology for porting a HyperOS module to vivo/iQOO.
- **Relationship**: This project is a port/adaptation of HyperChanger's
  control-center features to vivo iQOO 15 (V2505A, Android 17 / API 37) under
  the LSPosed framework. The rest of the module (hollow battery digits, network
  card grid, media card icons, signal/status-bar styling) is original work by
  the OriginChanger author.

Per the AGPL-3.0 terms, the complete corresponding source of this project is
published in this repository: https://github.com/Oops60/originchanger

---

## Other components

- **LSPosed framework** — https://github.com/LSPosed/LSPosed (used at runtime;
  not bundled).
- **libxposed (modern API)** — io.github.libxposed:api, used at compile time
  only; not bundled into the APK.
- **vivo / iQOO system firmware** — all hook targets are system-owned classes;
  no third-party proprietary code is bundled.

If any component's license requires additional attribution, please open an
issue in this repository and it will be addressed promptly.