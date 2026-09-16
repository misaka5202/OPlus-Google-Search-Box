# OPlus 桌面 Google 搜索栏 (OPlus Google Search Box)

[![API](https://img.shields.io/badge/LibXposed-API%20102-brightgreen.svg)](https://github.com/libxposed)
[![Android](https://img.shields.io/badge/Android-14+-blue.svg)](https://www.android.com)
[![License](https://img.shields.io/badge/License-Apache%202.0-orange.svg)](LICENSE)

专为 **一加 (OnePlus)**、**OPPO**、**真我 (Realme)** ColorOS / OxygenOS 系统桌面打造的现代 Xposed 模块。

在国内版系统桌面中**原生解锁并启用底栏 Google 搜索栏 (QSB)**，完美**补全返回与手势上划回到主屏的过渡动画**，彻底消除切换开关时的布局重置与弹窗打扰，享受完全贴合原生的丝滑体验。

---

## ✨ 核心特性

- 🔍 **原生底栏 Google 搜索栏**  
  在不更改系统区域、不更换第三方桌面的前提下，直接激活 ColorOS 桌面底部的官方 Google 搜索栏。负一屏（智能助手/Breeno/Google Discover）完全不受影响。
  
- 🎬 **补全系统级过渡动画**  
  解决普通模块缺失动画的遗憾：
  - 点击底栏搜索框进入 Google 后，按**返回键**平滑回缩至底栏搜索框。
  - 全屏手势**上划回到桌面 (Swipe-to-Home)** 享受原生级图标缩放与位移动画。
  - 桌面普通 Google 搜索小组件同样享受完整回缩动画。

- ⚡ **无感秒切，零重载、零弹窗**  
  - 拦截了系统切换底栏开关时强制重排网格与重载桌面的逻辑（不重置 5×6 / 5×7 布局）。
  - **彻底去除开启与关闭时的“重置主屏幕布局”警告弹窗**，开关即时响应，桌面图标与小部件原封不动，零闪烁、零位移。

- 🎨 **保留官方底栏定制入口**  
  长按底栏搜索框依然保留官方原生的“**调整搜索栏样式**”入口，可无缝跳转微件外观自定义设置。

- 📐 **智能自适应桌面微件菜单**  
  修复了官方将桌面 Google 搜索组件菜单锁死在上方、导致微件置于屏幕顶层时长按菜单被挤出屏幕边缘无法点击的缺陷，自适应在下方/上方展开。

- 🛡️ **安全现代的 LibXposed API 102 架构**  
  采用现代 LibXposed 规范编写，安全挂载，绝不提前触发系统类加载，杜绝卡开机或桌面崩溃风险。

---

## 📱 兼容性与运行环境

- **系统要求**：ColorOS 14+ / OxygenOS 14+ / realme UI 5.0+（Android 14+）
- **框架要求**：支持 **LibXposed (API 102)** 的框架（如 LSPosed 现代环境）
- **依赖应用**：已安装并启用 Google App（搜索）

---

## 🚀 使用方法

1. 在 GitHub Releases 下载最新的 `OPlus桌面Google搜索栏-v2.3.apk`。
2. 安装 APK，并在 LSPosed / Xposed 管理器中启用本模块。
3. 作用域勾选 **系统桌面**（`com.android.launcher`）。
4. 强行停止桌面进程或重启手机使模块生效。
5. 进入手机 **设置 -> 桌面与锁屏 -> 搜索栏 / 任务栏搜索框**，直接开启开关即可体验！

---

## 🛠️ 技术原理 (Technical Highlights)

1. **安全特性激活**：通过在 `FeatureOption.initFeature(Context)` 中动态注入国际版特性，避开 Java 类加载器静态代码块执行时序问题。
2. **动画链还原**：
   - 挂载 `Launcher.getFirstMatchForAppClose` 修正返回键动画目标 View。
   - 挂载 `QuickstepTransitionManager.findLauncherView` 修正应用开启过渡视图。
   - 挂载 `LauncherSwipeHandlerV2.findWorkspaceView` 补全手势上划手势缩略动画。
3. **布局与弹窗抑制**：
   - 拦截 `BottomSearchCompat.applyLayoutCompat` 与 `needChangeLayoutRow` 消除桌面重新绑定。
   - 拦截 `LauncherQsbSettingsFragment.needShowLayoutCompatDialog` 与 `BottomSearchCompat.needShowAlert` 实现纯净静默切换。

---

## ⚠️ 免责声明

- 本模块仅供 Android 及逆向技术学习交流使用。
- 请在合规且了解 Xposed 机制的前提下使用。

---

## 📄 License

本项目基于 [Apache License 2.0](LICENSE) 开源。
