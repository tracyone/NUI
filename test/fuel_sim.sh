#!/usr/bin/env bash
# 油耗分析模拟器注入/验证脚本
#
# 用法:
#   ./test/fuel_sim.sh reset                 清空 NUI 油耗统计
#   ./test/fuel_sim.sh demo                  注入一套完整历史（6 次加油 + 当前油量，走真实判定逻辑）
#   ./test/fuel_sim.sh sample <level%> <odoKm> [capacityL] [epochMs] [rangeKm]
#   ./test/fuel_sim.sh startup-set <level%> <odoKm> [capacityL] [rangeKm]
#                                            写入 Settings.Global，用于验证 NUI 冷启动自动采样
#   ./test/fuel_sim.sh clear-debug           清除 Settings.Global 调试覆盖
#
# 指定设备：ADB_SERIAL=emulator-5554 ./test/fuel_sim.sh demo
set -u

SERIAL="${ADB_SERIAL:-}"
if [ -z "$SERIAL" ]; then
  SERIAL=$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')
fi
if [ -z "$SERIAL" ]; then
  echo "错误: 未检测到在线 adb 设备" >&2
  exit 1
fi
ADB=(adb -s "$SERIAL")
PKG_ACTION="com.nui.launcher.FUEL_DEBUG"
RECEIVER="com.nui.launcher/.fuel.FuelDebugReceiver"

broadcast() {
  "${ADB[@]}" shell am broadcast -n "$RECEIVER" -a "$PKG_ACTION" "$@" >/dev/null
  sleep 0.16
}

cmd_reset() {
  broadcast --ez reset true
  echo "已清空油耗统计"
}

cmd_sample() {
  local level="$1" odo="$2" cap="${3:-47.0}" time="${4:-}" range="${5:-}"
  local args=(--ef level "$level" --ef odometer "$odo" --ef capacity "$cap")
  [ -n "$time" ] && args+=(--el time "$time")
  [ -n "$range" ] && args+=(--ei range "$range")
  broadcast "${args[@]}"
  echo "sample level=$level odo=$odo cap=$cap time=${time:-now} range=${range:--}"
}

cmd_startup_set() {
  local level="$1" odo="$2" cap="${3:-47.0}" range="${4:-320}"
  "${ADB[@]}" shell settings put global nui_fuel_debug_level "$level"
  "${ADB[@]}" shell settings put global nui_fuel_debug_odometer "$odo"
  "${ADB[@]}" shell settings put global nui_fuel_debug_capacity "$cap"
  "${ADB[@]}" shell settings put global nui_fuel_debug_range "$range"
  echo "已写入 Settings.Global：level=$level odo=$odo cap=$cap range=$range"
}

cmd_clear_debug() {
  for k in nui_fuel_debug_level nui_fuel_debug_odometer nui_fuel_debug_capacity nui_fuel_debug_range; do
    "${ADB[@]}" shell settings delete global "$k" >/dev/null
  done
  echo "已清除 Settings.Global 调试覆盖"
}

cmd_demo() {
  local now
  now=$(date +%s)
  local day=86400
  ts() { echo $(( (now - $1) * 1000 )); }

  echo "== 清空旧数据 =="
  cmd_reset >/dev/null
  sleep 0.3

  echo "== 建立基线（52 天前，油量 12%，里程 8200）=="
  broadcast --ef level 12.0 --ef odometer 8200 --ef capacity 47.0 --el time "$(ts $((52 * day)))" --ei range 70

  # 第 1 次加油：8% -> 90%，首次记录
  echo "== 第 1 次加油 =="
  broadcast --ef level 8.0  --ef odometer 8235 --ef capacity 47.0 --el time "$(ts $((50 * day)))"
  broadcast --ef level 90.0 --ef odometer 8235 --ef capacity 47.0 --el time "$(ts $((49 * day)))" --ei range 430
  broadcast --ef level 90.0 --ef odometer 8235 --ef capacity 47.0 --el time "$(( $(ts $((49 * day))) + 3000 ))" --ei range 430

  # 第 2 次加油：区间 560 km，9% -> 88%
  echo "== 第 2 次加油（区间 560 km）=="
  broadcast --ef level 9.0  --ef odometer 8795 --ef capacity 47.0 --el time "$(ts $((43 * day)))"
  broadcast --ef level 88.0 --ef odometer 8795 --ef capacity 47.0 --el time "$(ts $((42 * day)))" --ei range 420
  broadcast --ef level 88.0 --ef odometer 8795 --ef capacity 47.0 --el time "$(( $(ts $((42 * day))) + 3000 ))" --ei range 420

  # 第 3 次加油：区间 480 km，10.4% -> 92%
  echo "== 第 3 次加油（区间 480 km）=="
  broadcast --ef level 10.4 --ef odometer 9275 --ef capacity 47.0 --el time "$(ts $((34 * day)))"
  broadcast --ef level 92.0 --ef odometer 9275 --ef capacity 47.0 --el time "$(ts $((33 * day)))" --ei range 450
  broadcast --ef level 92.0 --ef odometer 9275 --ef capacity 47.0 --el time "$(( $(ts $((33 * day))) + 3000 ))" --ei range 450

  # 第 4 次加油：区间 600 km，4% -> 90%
  echo "== 第 4 次加油（区间 600 km）=="
  broadcast --ef level 4.0  --ef odometer 9875 --ef capacity 47.0 --el time "$(ts $((25 * day)))"
  broadcast --ef level 90.0 --ef odometer 9875 --ef capacity 47.0 --el time "$(ts $((24 * day)))" --ei range 470
  broadcast --ef level 90.0 --ef odometer 9875 --ef capacity 47.0 --el time "$(( $(ts $((24 * day))) + 3000 ))" --ei range 470

  # 第 5 次加油：区间 520 km，4% -> 87%
  echo "== 第 5 次加油（区间 520 km）=="
  broadcast --ef level 4.0  --ef odometer 10395 --ef capacity 47.0 --el time "$(ts $((16 * day)))"
  broadcast --ef level 87.0 --ef odometer 10395 --ef capacity 47.0 --el time "$(ts $((15 * day)))" --ei range 440
  broadcast --ef level 87.0 --ef odometer 10395 --ef capacity 47.0 --el time "$(( $(ts $((15 * day))) + 3000 ))" --ei range 440

  # 第 6 次加油：区间 450 km，10% -> 91%
  echo "== 第 6 次加油（区间 450 km）=="
  broadcast --ef level 10.0 --ef odometer 10845 --ef capacity 47.0 --el time "$(ts $((7 * day)))"
  broadcast --ef level 91.0 --ef odometer 10845 --ef capacity 47.0 --el time "$(ts $((6 * day)))" --ei range 460
  broadcast --ef level 91.0 --ef odometer 10845 --ef capacity 47.0 --el time "$(( $(ts $((6 * day))) + 3000 ))" --ei range 460

  # 当前状态：已行驶 380 km，油量 34.5%，续航 260 km
  echo "== 当前读数（上次加油后已行驶 380 km）=="
  broadcast --ef level 34.5 --ef odometer 11225 --ef capacity 47.0 --el time "$(ts 3600)" --ei range 260
  echo "注入完成"
}

case "${1:-}" in
  reset) cmd_reset ;;
  demo) cmd_demo ;;
  sample) shift; cmd_sample "$@" ;;
  startup-set) shift; cmd_startup_set "$@" ;;
  clear-debug) cmd_clear_debug ;;
  *)
    sed -n '1,18p' "$0"
    exit 1
    ;;
esac