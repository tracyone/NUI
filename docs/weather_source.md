# 天气数据源：车机自带百度车载接口

> 相关代码：`app/src/main/java/com/nui/launcher/weather/BaiduWeatherApi.kt`、`WeatherFetcher.kt`
> 背景分析（固件侧逆向）：见伊兰特刷机工程里的《车机自带天气_接口逆向分析.md》

## 为什么换源

车机 SIM 有域名白名单，只放行原车自己在用的服务。此前的 Open-Meteo（`api.open-meteo.com`）在车上直接不通，天气永远拿不到数据。

改用原车**百度车载天气接口**（DuerOS `com.baidu.che.codriver` 用的同一个接口、同一个域名），必然在白名单内。

## 接口要点

| 项 | 值 |
| --- | --- |
| 端点 | `POST https://vehicle.baidu.com/iovservice/weather/weathersearch` |
| 头 | `User-Agent: dueros/okhttp/3.9.0`，`Content-Type: application/x-www-form-urlencoded` |
| 鉴权 | 仅参数签名（MD5），无登录态、无 token |
| 参数 | `coordtype=2`、`word=weather`、`crd=<lng>_<lat>`(BD09)、`av=5`、`ak`、`cn`、`pkg`、`packagename`、`sign` |
| 签名 | `md5(prefix + 按 key 升序的 "k=URLEncode(v)" 直接相连 + suffix)`，32 位小写 |
| 渠道常量 | `assets/channel_config`：`1004007003,hyundai_dn8c,jTJdctVrHu,0OuGq#p%v6,154786` |

两个坑：

1. 待签串段之间**不能加 `&`**，加了服务端回 `100120 sign error`。
2. `crd` 必须是 **BD09** 坐标。`BaiduWeatherApi.wgs84ToBd09()` 内部做了 WGS84→GCJ02→BD09 转换，调用方直接传 `LocationManager` 给的经纬度即可。

## 刷新时顺带获取定位

天气坐标不能只在启动时读一次：车机上该值可能是旧缓存或为空，之后车辆跨城行驶也不会变化，表现为永远显示珠海（代码里的默认坐标）。

`WeatherFetcher` 不注册常驻定位监听；它保持原来的 **30 分钟刷新频率**，每次真正发起天气请求前调用 `updateLocationForFetch()` 取一次当前位置：

- 有 2 分钟内的 `lastKnownLocation` 直接使用；
- 否则短暂请求一次 GPS/网络单点定位（最多等 5 秒，需要 `ACCESS_FINE_LOCATION` 才启用 GPS；老版本升级时补请求一次，拒绝后不反复弹窗）；
- 单点定位拿不到时退回各 provider 的 `lastKnownLocation`，再不行沿用旧坐标。

## 数据映射（百度 → WeatherInfo）

| WeatherInfo 字段 | 来源 | 说明 |
| --- | --- | --- |
| `temperature` | `result[0].weather.temperature` | 缺省回退 `current_temp`（去 ℃） |
| `apparentTemperature` | 同 `temperature` | 接口不提供体感温度 |
| `humidity` | `weather.humidity` | |
| `windSpeed` | `weather.wind_power_num` | 风力等级 → 取该级下限 m/s（与 8 级=17.2m/s 预警阈值对齐） |
| `windDirection` | `weather.wind_direction` | "东北风" → 45°，方向文本 → 角度 |
| `weatherCode` | `weather.weather` | 中文文本 → WMO 码（含"雷"→95、"暴雨/大雨"→65、"雪"→71/73/75…），驱动图标与动画 |
| `description` | `weather.weather` | 直接用百度原文，比 WMO 映射更准 |
| `city` | `result[0].city` | 原车逆地理结果，比内置城市表准 |
| `isDay` | 本地小时 | 6:00–18:00 记为白天 |
| `maxTemp`/`minTemp` | `data.list[0].temp`（"16℃~20℃"） | 拆区间 |
| `daily` | `data.list[0..4]` | 5 天，`temp` 拆成上下限；接口无降水量/降水概率，填 0 |
| `hourly` | 无 | 接口不提供逐小时，固定 `emptyList()` |
| `alerts` | 本地推导 | 复用原 `detectAlerts`（雷暴/强降雨/大雪/高温/低温/大风/暴雨） |
| `pm25` / `pm25Level` | `pm25` / `pm25_level` | 新增字段，仅百度源有 |
| `driverTips` | `mind_tts.driver_tips` | 行车提示，当前未展示 |

## UI 连带改动

- `WeatherActivity.renderHourly()`：`hourly` 为空时显示"当前天气源不提供逐小时预报"，避免空面板。
- `WeatherActivity.render()`：详情行追加 `PM2.5 <值> <等级>`（仅当 `pm25 >= 0`）。

## 兜底开关

`WeatherFetcher.ENABLE_OPEN_METEO_FALLBACK = false`（默认关）。百度接口失败时不会去撞公网，直接沿用上一次缓存；在 Wi-Fi 环境调试可临时打开走 Open-Meteo。

## 待实机确认

- 车机上 `vehicle.baidu.com` 是否真的放行（模拟器/家里 Wi-Fi 一定通，车机需上车看 logcat：`adb logcat -s NUI.Weather NUI.Weather.Baidu`，成功会打 `百度源 OK: 珠海市 19° 阴`）。
- 若车机 GPS 给的是 GCJ-02（部分车机框架会预偏移），BD09 转换会带来几百米误差——对城市级天气无影响。