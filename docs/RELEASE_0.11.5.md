# 0.11.5 / code37 · CPU 温度读取加固

0.11.3 的温度行上线后，部分机器上电池温度正常、CPU（主板）温度一直是 `—`。这一版处理读不到的原因，并把判断依据显式暴露出来。

## 读取链路改动

- **新增 hwmon 通道**：除了 `/sys/class/thermal/thermal_zone*`，现在还会扫 `/sys/class/hwmon/hwmon*/temp*_input`。有些 ROM 的 SoC 温度只挂在这里，`temp*_label` 或芯片 `name` 会作为节点名显示。
- **修复 dumpsys 卡死**：原来先 `waitFor` 再读输出，`dumpsys thermalservice` 的输出超过管道缓冲就会互相等死，直到 4 秒超时才放弃。现在边读边等，超时只作为真正的兜底。
- **回包附带来源与原因**：`ThermalProbe` 返回 `source`（命中的节点，例如 `sysfs:soc-thermal`）、`reason`（读不到的原因）、`zones`（实际扫到的节点表，最多 24 条）。

## 面板与诊断

- 首次读数如果失败，会以 3 秒间隔重试，成功后再回到 10 秒轮询，缩短刚开机时的 `—` 空窗。
- 设置页诊断卡片新增两行：
  - `温度：电池 38.4°C · CPU 51.2°C`
  - `CPU 温度来源：sysfs:soc-thermal`，读不到时显示 `unavailable（没有可读的 thermal/hwmon 节点）` 这类原因。
- 每次读数变化会写入诊断日志（`thermal.read`），可以在诊断页导出查看。

## 判断方法

看到 `—` 时先看来源那一行：

- `sysfs:xxx` 有值 → 正常。
- `unavailable（没有可读的 thermal/hwmon 节点）` → 应用进程无权读节点，且 Root 通道也没取到，检查 Root 授权状态。
- `sysfs:xxx` 有名字但屏幕上仍是 `—` → 数值被判为异常（超出 -20~150°C 或 ≤0），把节点名告诉我。