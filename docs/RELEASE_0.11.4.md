# 0.11.4 / code36 — 移除底部上滑手势，原桌面入口移入设置页

## 变更

- **删除面板底部的 36dp 全宽上滑热区**：箭头绘制、`detectVerticalDragGestures` 判定、`WindowInsets.systemGestures` 底部内边距一并移除，面板上不再有任何返回原桌面的手势。
- 开关行下方原本被热区占用的 36dp 转为常规留白，不再贴着系统手势条。
- **长按面板进入设置页 →「桌面模式」新增「打开原桌面」按钮**，入口从隐式手势改为显式点击，误触风险归零。
- 「设为默认桌面」状态文案由「已生效 · 底部上划进入原桌面」改为「已生效 · 可用下方按钮进入原桌面」，并补一行说明。

## 未改动

- `OriginalLauncher`、`HomeOverrides`、`RootHomeController` 全部保留：启动时捕获原桌面、Home 接管、恢复原桌面的逻辑与手势无关。
- 面板其他元素（时钟、电量、温度行、速率、三个共享开关）位置与尺寸不变。

## 实现位置

| 文件 | 改动 |
| --- | --- |
| `RouterDisplay.kt` | 删除 `OriginalHomeGesture` composable 及调用；`RouterDisplay` 去掉 `openOriginal` 参数；移除 `detectVerticalDragGestures`、`pointerInput` import |
| `SettingsScreen.kt` | `SettingsActions` 新增 `openOriginal`；「桌面模式」新增按钮与说明文字；更新默认桌面状态文案 |
| `MainActivity.kt` | `::openOriginalHome` 从 `RouterDisplay` 移到 `SettingsActions` |

## 验证

- `./gradlew :app:testDebugUnitTest` 与 `:app:assembleRelease` 通过（GitHub Actions，JDK 17，compileSdk 37）。
- 面板横竖屏均无底部手势区；设置页按钮仍调用原有的 `OriginalLauncher.open`，失败时以 Toast 提示「无法打开原桌面」。