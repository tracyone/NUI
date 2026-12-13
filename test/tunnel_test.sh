#!/bin/bash
# ============================================================
# 高德 9.5 自动隧道模式测试：普陀寺公交站 → 北理工公交站
#
# 关键：**真的会发起导航**。
# 用高德自己的广播协议下发目的地（协议 4.1.3 传入终点直接导航，KEY_TYPE=10038），
# 高德算路后直接进导航界面，之后每秒发 10001（导航信息），
# 进/出隧道时发 10113（隧道）——桥就是靠这两条广播干活。
#
# 行驶方式：mock GPS 沿"当前位置→终点"直线推进，每 10s 修正一次航向，
# 让车始终朝终点走（金凤路大体是直线，高德会把位置吸附到路线上）。
#
# 用法：
#   ./tunnel_test.sh            默认 60km/h
#   ./tunnel_test.sh 80         80km/h
#   Ctrl-C 停止（会顺手 gps_sim stop）
#
# 前提：gpsmock 已安装并授权（./gps_sim.sh install / ./gps_sim.sh auth）
# ============================================================
set -e

ADB="adb -s 127.0.0.1:5555"
AMAP="com.autonavi.amapauto"
GPS="$(cd "$(dirname "$0")" && pwd)/gps_sim.sh"
GMOCK_SVC="com.nui.gpsmock/.MockGpsService"

SPD=60
[ "${1:-}" != "" ] && SPD="$1"

S_LAT=22.311840; S_LON=113.527904; S_NAME="普陀寺公交站"
D_LAT=22.362143; D_LON=113.549863; D_NAME="北理工公交站"

# 当前坐标 -> 终点方位角（正北为 0，顺时针）
bearing() {
  python3 - "$1" "$2" "$D_LAT" "$D_LON" <<'PY'
import math, sys
lat1, lon1, lat2, lon2 = [float(x) for x in sys.argv[1:5]]
dx = (lon2 - lon1) * 111320 * math.cos(math.radians((lat1 + lat2) / 2))
dy = (lat2 - lat1) * 110574
print(round(math.degrees(math.atan2(dx, dy)) % 360, 1))
PY
}

# 读 mock GPS 当前位置（gps_sim.sh status 输出 "gps lat,lon ..."）
cur_pos() {
  "$GPS" status 2>/dev/null \
    | grep -oE 'gps [0-9]+\.?[0-9]*,[0-9]+\.?[0-9]*' | head -1 \
    | sed 's/gps //; s/,/ /'
}

echo "== 自动隧道模式测试 =="
echo "  $S_NAME -> $D_NAME   ${SPD}km/h"

echo "== 1. 拉起高德 =="
$ADB shell am force-stop "$AMAP" >/dev/null 2>&1 || true
$ADB shell am start -n "$AMAP/com.autonavi.amapauto.MainMapActivity" >/dev/null 2>&1 || true
sleep 4

echo "== 2. mock GPS 放到 $S_NAME =="
$ADB shell am start-foreground-service -n "$GMOCK_SVC" -a "com.nui.gpsmock.SET" \
  --ed lat "$S_LAT" --ed lon "$S_LON" --ef heading 30 --ef speed 0 >/dev/null 2>&1
sleep 3

echo "== 3. 下发目的地并直接导航（KEY_TYPE=10038）=="
$ADB shell am broadcast -a AUTONAVI_STANDARD_BROADCAST_RECV \
  --ei KEY_TYPE 10038 --es SOURCE_APP NUI --es POINAME "$D_NAME" \
  --ed LAT "$D_LAT" --ed LON "$D_LON" \
  --ed ENTRY_LAT "$D_LAT" --ed ENTRY_LON "$D_LON" --ei DEV 0 --ei STYLE 0 >/dev/null

echo "== 4. 确认导航起来了（等 10001 导航广播）=="
STARTED=0
for i in $(seq 1 15); do
  sleep 1
  if $ADB logcat -d -s NuiAmapBridge:* 2>/dev/null | grep -q "tbt:"; then
    STARTED=1; break
  fi
done
if [ "$STARTED" = "0" ]; then
  echo "!! 15 秒内没收到 10001 导航广播，导航没起来。"
  echo "   核对：$ADB logcat -s NuiAmapBridge / 高德是否在前台 / 桥包是否安装"
  exit 1
fi
echo "   ✓ 导航已开始（已收到 10001 导航信息）"
$ADB logcat -d -s NuiAmapBridge:* | grep "tbt:" | tail -1

trap 'echo; echo "停止 GPS"; "$GPS" stop >/dev/null 2>&1 || true; exit 0' INT TERM

echo "== 5. 沿路行驶（Ctrl-C 停止）=="
( $ADB logcat -s NuiAmapBridge:V | grep --line-buffered -E "tunnel:|tts:" ) &
LOGCAT_PID=$!

while true; do
  POS=$(cur_pos)
  if [ -z "$POS" ]; then
    echo "   读不到 mock 位置，重试"
    sleep 3
    continue
  fi
  LAT=$(echo "$POS" | cut -d' ' -f1)
  LON=$(echo "$POS" | cut -d' ' -f2)
  HDG=$(bearing "$LAT" "$LON")
  $ADB shell am start-foreground-service -n "$GMOCK_SVC" -a "com.nui.gpsmock.MOVE" \
    --ed lat "$LAT" --ed lon "$LON" --ef heading "$HDG" --ef speed "$SPD" >/dev/null 2>&1
  echo "   [$LAT,$LON] -> heading $HDG"
  sleep 10
done
