# 高德隧道播报 → NUI 系统语音 通道

高德 9.5 反编译包（`amap_9.5` 改造版）在自动隧道模式进出洞时，**不在自己进程里发声**，改为发一条定向广播，
由 NUI 用它自己的系统语音（`NuiTts`）播报。

## 为什么不让高德自己说

本包没有可自定义文本的语音通道，三条硬证据（都已实测）：

1. `se.playText()` 恒返回 `false`：`se` 的单例字段 `b` 永远是 `new di()`，而 `di.playText(ILjava/lang/String;)Z`
   方法体就是 `const/4 p1,0x0; return p1`——空实现。
2. 引擎真实入口 `AndroidAudioControl.playByTextToSpeech(String,int,int)` 在整个导航过程中调用次数为 0，
   高德只播预录音频包。
3. `g3.mIsNeedSystemTTS` 为 `false`；唯一能出声的分支是系统 `TextToSpeech.speak`，需要先经
   `AndroidAudioControl.setIsUseSystemTTS` → `g3.q(Z)` 打开，而 `g3` 里 `c` 为空，走到 `c.speak` 必然 NPE。

即：**想让高德说自定义文本，只能塞系统 TTS，而这正是要避免的**。广播方案把发声职责交给 NUI，高德只管业务时机。

## 广播契约

| 项 | 值 |
| --- | --- |
| action | `com.nui.amap.TUNNEL_VOICE` |
| package | `com.nui.launcher`（`Intent.setPackage`，定向广播） |
| extra `event` | `enter` / `exit` |
| extra `text` | `自动隧道模式` / `退出隧道模式`（可缺省，缺省时 NUI 用默认文案） |
| extra `src` | `amap` |
| extra `ts` | 发送时刻，毫秒 |

`setPackage` 使其成为**显式广播**，不受 Android 8+ 隐式广播限制，NUI 动态注册也能收到。

## 两端实现

- 高德侧：`java/com/nui/amapbridge/TunnelMode.java`
  - `announce(text, enter)` = 先调 `tts(text)`（本包恒无效，保留不删）+ `notifyNui()` 发广播
  - 调用点三处：ARM（距隧道 ≤200 m 且 `NEXT_ROAD_NAME` 含"隧道"）、EXIT（`CUR_ROAD_NAME` 连续 2 次不含"隧道"）、
    10113 EXIT
  - 日志：`NuiAmapBridge: nui: sent enter/exit "..."`
- NUI 侧：
  - `app/src/main/java/com/nui/launcher/nav/AmapTunnelSignal.kt`：解析 action/extras，同一事件 4 s 内去重，调 `NuiTts(ctx).speak(text)`
  - `MainActivity.kt`：`amapTunnelReceiver` 在 `onCreate` 注册（targetSdk 34，SDK≥33 必须带 `Context.RECEIVER_EXPORTED`），
    `onDestroy` 反注册
  - 日志：`AmapTunnelSignal: speak(enter): 自动隧道模式` → `NuiTts: speak: ...` → 引擎 `sherpa-onnx-tts-engine`

## 验证记录（模拟器 127.0.0.1:5555，2026-12-12 22:02 一趟普陀寺→北理工，100 km/h）

```
22:03:27.419  tunnel: ARM at 197m (凤凰山隧道)
22:03:27.423  nui: sent enter "自动隧道模式"   → NUI 播报
22:03:35.090  tunnel: INSIDE (凤凰山隧道)
22:04:38.426  tunnel: EXIT after 2 samples (cur=金凤路)
22:04:38.427  nui: sent exit "退出隧道模式"    → NUI 播报
22:05:19.635  tunnel: ARM at 196m (北师大隧道) → 同一趟第二处隧道，同样进出各一次
```

## 已知边界

- 车窗/内循环控制在模拟器上永远走不到（`car not ready (CarEx missing (no CarService?))`），只能在真车验证。
- 若 NUI 未运行/未装（真车没装 NUI），广播无人接收，静默失败，对高德无影响。
- 车机若无可用系统 TTS 引擎，NUI 会 toast「系统语音不可用」，高德侧无感。
