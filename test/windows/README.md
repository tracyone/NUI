NUI GPS 模拟测试包（Windows / 32 位模拟器 / 兼容低版本 Android）
====================================================================

文件说明
--------
gpsmock-debug.apk     GPS 模拟 App v1.2（versionCode=3，含 NAVI 动作，纯 Java/Kotlin，32/64 位通用）
gps_sim.bat           模拟定位控制脚本
cruise_light_test.bat 巡航红绿灯往返测试脚本
amap_navi_test.bat    高德导航 + 沿金凤路(含凤凰山隧道)行驶测试脚本
diag.bat              一键诊断（地图不动时先跑这个）
README.txt            本文件

与旧版 am 的兼容性
------------------
低版本 Android 的 am 不支持：
  - am start-foreground-service   -> 脚本改用 am startservice
  - --ed（Double extra）          -> 脚本改用 --es 传字符串，APK 侧已支持解析
保留可用的：
  - --ef（Float extra）用于 heading / speed
APK 已改为按 extra 实际类型解析（String / Float / Double 都认）。
lat/lon 同时用 --es（字符串）和 --ef latf/lonf（Float 兜底）两条通道传，
旧版 am 无论哪条能用，坐标都能生效。
本包 APK 为 versionCode=2 / versionName=1.1，install 后会打印实际版本，
如果不是 versionCode=2，说明设备上还是旧包。

快速开始
--------
1) 安装 + 授权（只需一次）
     gps_sim.bat install

2) 让车动起来（珠海示例，40km/h 向东）
     gps_sim.bat move 22.278211 113.542516 90 40

3) 确认注入生效
     gps_sim.bat status

4) 停止
     gps_sim.bat stop

5) 红绿灯往返测试（默认每段 20 秒、10km/h）
     cruise_light_test.bat
     cruise_light_test.bat 90 63    （先跑这个让高德进入巡航态）

高德导航行驶测试（普陀寺 -> 北理工，287 点 / 6156 m，默认 100km/h）
--------------------------------------------------------------------
用法：在本目录执行
     amap_navi_test.bat                      默认 100 km/h
     amap_navi_test.bat 80                   自定义速度
     amap_navi_test.bat 100 127.0.0.1:5555   指定设备
     amap_navi_test.bat 100 07               改用 10007（路线规划 + 5 秒倒计时）
流程：mock 授权 -> 重启高德 -> 把当前位置设到普陀寺 -> 下发终点（NUI 真机验证过的
10007 广播 + EXTRA_DLAT/EXTRA_DLON + 指定 AmapAutoBroadcastReceiver；失败再试 10038，
最后才退到 androidauto://route Intent）-> 每秒沿折线推一个点直到终点。
导航指令默认走 KEY_TYPE=10038（协议 4.1.3「传入终点直接导航」，没有倒计时）；
加参数 07 则退回 KEY_TYPE=10007（会先进路线规划再 5 秒倒计时，便于改路线）。
中途 Ctrl-C 停止后，记得执行  gps_sim.bat stop  释放模拟位置。
与 amap_navi_test.py 逐点对比，路径最大偏差 0.14 m，终点精确落到目标点。

已知限制（BlueStacks / Android 7.1，sdk 25）
------------------------------------------
这台模拟器的 am 没有 --ed（Double extra），高德的导航广播（10007 / 10038）
需要 double 坐标，所以 shell 发不出去：am 会直接打印 usage。
解决方式：gpsmock v3（versionCode=3 / versionName=1.2）加了两个动作，
由 App 内部构造广播，shell 只用 --es 传字符串：
     am startservice -n com.nui.gpsmock/.MockGpsService -a com.nui.gpsmock.NAVI \
         --es dlat 22.362143 --es dlon 113.549863 --es dname BIT-Bus-Stop
     （NAVI = KEY_TYPE 10007，NAVI38 = KEY_TYPE 10038，均为真机验证过的字段）
首次使用先执行  gps_sim.bat install  覆盖安装 v3，脚本第 1 段会打印 versionCode。
versionCode < 3 时脚本自动退回"广播 -> androidauto://route URI"老路径。
走 URI 时 & 必须在 adb shell 层用单引号包住，否则 sh 会在 & 处截断命令，
高德只收到半截 URI（症状：只把高德带到前台，不规划路线）。

模拟位置授权（脚本自动判断）
---------------------------
SDK >= 23：appops set com.nui.gpsmock android:mock_location allow
           settings put secure mock_location com.nui.gpsmock
SDK <  23：settings put secure mock_location 1
（旧系统还需要在开发者选项里打开"允许模拟位置"）

地图不动怎么办
--------------
运行 diag.bat，生成同目录的 diag.txt，重点看：
  - 第 4 段：授权值是否正确
  - 第 5 段：有没有 gpsmock 进程
  - 第 7 段：NUI.GpsMock 日志（SET/MOVE 是否收到、inject 是否失败）
  - 第 8 段：崩溃信息

多设备
------
脚本自动取第一台设备。多设备时打开 gps_sim.bat，把
    set "SERIAL="
改成
    set "SERIAL=emulator-5554"

原理
----
gpsmock 用 LocationManager.addTestProvider / setTestProviderLocation 注入系统 GPS 位置，
高德认为车辆在移动，自动进入巡航或沿路线导航，并发出真实的
AUTONAVI_STANDARD_BROADCAST_SEND 广播，NUI 据此更新巡航卡、红绿灯和语音提醒。
全程是真实广播链路，不伪造 NUI 侧数据。
