# 0.11.3 / code35 — 面板温度显示（电池 + 主板/CPU）

## 变更

- 状态行下方新增**独立一行温度**：`电池 38.4°C · 主板 51.2°C`，与 dBm/守护状态分开，不挤占速率主视觉。
- 颜色语义：常温为弱化灰；电池 ≥43°C 琥珀、≥48°C 红；主板 ≥60°C 琥珀、≥70°C 红并加粗。只改文字颜色与字重，不改行高与宽度，避免面板抖动。
- 读不到温度时显示 `—`，并使用更暗的灰色，避免被误读成「温度很低」。
- 数值格式固定一位小数、等宽字体，数字跳动时右边界稳定。
- `compact`（横屏且高度 <300dp×fontScale）下隐藏该行，与状态行保持一致，避免小屏挤压速率区；竖屏（宽度 <280dp）自动折行，不需要单独布局。

## 数据来源

| 指标 | 来源 | 说明 |
| --- | --- | --- |
| 电池温度 | `ACTION_BATTERY_CHANGED` 的 `EXTRA_TEMPERATURE`（单位 0.1°C） | 无需 Root。`ACTION_POWER_CONNECTED/DISCONNECTED` 不携带温度，保留上一次读数 |
| 主板/CPU 温度 | ① 应用进程直接读 `/sys/class/thermal/thermal_zone*/temp` → ② Root 通道读同一路径 → ③ Root 下 `dumpsys thermalservice` 的 Thermal HAL 输出 → ④ `null` | ① 命中时不启动额外 su 进程；④ 时显示 `—`，不猜数字 |

选择 zone 的规则：排除 `battery/charger/gpu/skin/pa/wifi/cam` 等明显非 SoC 节点，按 `cpu/soc/tsens/ap-therm/cluster/big/little/mtktscpu` 关键字打分取最高；若无关键字命中，取剩余节点中的最高温度作为代理值。

## 实现位置

| 文件 | 作用 |
| --- | --- |
| `ThermalProbe.java` | sysfs 扫描 + Thermal HAL 兜底，应用侧与 Root 侧共用同一份逻辑 |
| `ThermalMonitor.kt` | 10s 轮询，直接读失败时才创建 `RootClient` 走 `thermal` 操作；0.1°C 抖动不触发重组 |
| `BatteryMonitor.kt` | 从电池广播取 `EXTRA_TEMPERATURE`，插拔事件不覆盖 |
| `RouterState.kt` | 新增 `batteryTempC: Double?`、`cpuTempC: Double?` |
| `RootMain.java` | 新增 `thermal` 操作，回包 `{ok, celsius, source}` |
| `RouterDisplay.kt` | 新增 `TemperatureLine` / `TemperatureValue` / `temperatureTint` |
| `MainActivity.kt` | `onCreate` 启动、`onDestroy` 关闭温度监控 |

## 已知限制

- 部分 ROM 关闭了 thermal sysfs，且 Thermal HAL 只上报 `SKIN/GPU`，此时 CPU 温度只能显示 `—`。
- 电池温度在边充边共享时会明显高于 SoC 温度，两者含义不同，标签已区分。
- 未在真机验证不同厂商的 zone 命名；`source` 字段记录了实际命中的节点，便于诊断。