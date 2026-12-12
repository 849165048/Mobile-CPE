# 0.11.2 / code34 — 顶部电量显示

## 变更

- 仪表顶部时钟右侧新增电量显示：电池图形（按比例填充）+ 百分比文字，等宽字体避免数字跳动。
- 颜色语义：充电中绿色并叠加闪电镂空；电量 ≤20% 琥珀色，≤10% 红色，其余白色。
- 数值来源为系统粘性广播 `ACTION_BATTERY_CHANGED`，界面首次组合即有读数；`ACTION_POWER_CONNECTED / DISCONNECTED` 只更新充电标记，不覆盖电量。
- 无障碍：整组语义描述为「电量 82%，充电中」，未知值显示「—」。
- 注册为不导出动态接收器（`RECEIVER_NOT_EXPORTED`），随 Activity 销毁注销，不额外持有唤醒锁。

## 实现位置

| 文件 | 作用 |
| --- | --- |
| `BatteryMonitor.kt` | 电池广播接收器与 `PowerManager.getBatteryCapacity()` 兜底探测 |
| `RouterState.kt` | 新增 `batteryLevel: Int?`、`batteryCharging: Boolean` |
| `MainActivity.kt` | `onCreate` 启动监控，`onDestroy` 注销 |
| `RouterDisplay.kt` | `DisplayClock` 接收电量，新增 `BatteryBadge` |

## 验证

- `./gradlew :app:assembleRelease` 通过（GitHub Actions Ubuntu，JDK 17，compileSdk 37）。
- 横屏窄布局（`maxWidth < 280dp`）下日期与「时间 + 电量」分两行，不挤压速率区。
- 未在真机验证充电状态切换时序；电量阈值配色为界面规则，不影响守护与共享逻辑。