#!/usr/bin/env python3
"""巡航模式穿隧道探测（不发起导航）。

用途：验证高德在"巡航模式"下会不会通过广播暴露隧道信息。
做法：复用 amap_navi_test.py 的 142 点金凤路折线（含凤凰山隧道），
      只推 GPS、不发起导航，让高德自己进巡航态。

用法：
    python3 test/cruise_tunnel_test.py [速度km/h]
观察：
    adb -s 127.0.0.1:5555 logcat -s NuiAmapBridge
    关键行：`guide type=2 cur=... roadType=...`、`rx KEY_TYPE=...`
结论（2026-12-13 实测）：
    巡航下 10001 的 TYPE=2、NEXT_ROAD_NAME 空、SEG_REMAIN_DIS=0，CUR_ROAD_NAME 全程"金凤路"，
    roadType 恒为 6；60021 的 curRoadName 也是"金凤路"。即巡航下没有任何隧道信号。
"""
import sys
import time

sys.path.insert(0, __file__.rsplit('/', 1)[0])
import amap_navi_test as t

SPEED = float(sys.argv[1]) if len(sys.argv) > 1 else 100.0

print("== 巡航穿隧道测试：不发起导航，只沿金凤路折线推 GPS ==")
print("   %.0f km/h，全长 %.0f m" % (SPEED, t.TOTAL))
t.mock("STOP")
t.sh("shell", "am", "force-stop", t.AMAP)
t.sh("shell", "am", "start", "-n", t.AMAP + "/" + t.ACT)
time.sleep(6)
t.mock("SET", t.START[0], t.START[1], 20.0, 0.0)
time.sleep(2)
s = 0.0
while s < t.TOTAL:
    p, h = t.at(s)
    t.mock("MOVE", p[0], p[1], h, SPEED)
    s += SPEED / 3.6
    time.sleep(1.0)
t.mock("STOP")
print("== 走完 %.0f m ==" % t.TOTAL)
