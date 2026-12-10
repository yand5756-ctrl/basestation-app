# 基站助手 (Basestation App)

输入一个地址，就能看到这个地址附近的基站数据。

Android (Kotlin + Jetpack Compose) 实现，当前版本 v2.1。

## 怎么做到的，先说清楚

手机本身只能拿到**当前连接的那个基站**，拿不到任意地址的基站。
所以这个 App 是两步：

1. **地址 → 经纬度**：优先用腾讯地图，其次高德，最后 Nominatim (OpenStreetMap)
2. **经纬度 → 附近基站**：用 OpenCellID 数据库查这个点附近的基站，需要你自己的免费 Key

OpenCellID 是全球众包的基站数据库，中国数据没有国外全，但 4G/5G 主流基站基本都有。

## 功能

- 搜地址，显示附近基站列表：制式（5G NR / 4G LTE / 3G UMTS / 2G GSM）、MCC / MNC / LAC 或 TAC / CID、经纬度、距离、覆盖半径、采样数
- 制式筛选：5G / 4G / 3G / 2G / 全部，默认 4G
- 搜索半径：500m / 1km / 2km / 5km，打开 App 默认 500m
- 底部显示「当前基站」：手机现在连的基站（需要定位 + 电话权限）
- 没有 Demo 模式，没有假数据；没填 OpenCellID Key 会提示「请先在设置 Key 里填 OpenCellID Key」
- 低可信基站也显示，卡片上不显示任何可信度文字
- 支持手动输入经纬度

## 准备工作

1. 去 https://opencellid.org 注册，免费拿一个 API Key（登录是邮箱链接，无密码，Key 在 Dashboard → Access Tokens）
2. 在 App 里点「设置 Key」，填入 OpenCellID Key；国内地址解析可选填腾讯地图 / 高德 Key
3. 用 Android Studio 打开本项目，SDK 34，Kotlin + Compose，点 Run；或用命令行：`./gradlew assembleDebug`

Key 只存在你手机本地，不会写进代码和仓库。

## 权限

`app/src/main/AndroidManifest.xml` 里已声明：

- `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` - 定位、查当前基站
- `READ_PHONE_STATE` - 读当前 CellInfo
- `INTERNET` - 查地址解析和 OpenCellID

首次打开会自动申请权限；拒绝也能搜地址看基站，只是「当前基站」读不到。

## 文件结构

```
app/src/main/java/com/example/basestation/
  MainActivity.kt          入口 + Compose 界面
  model/Models.kt          地址 / 基站数据模型
  data/GeocodingApi.kt     腾讯 / 高德 / Nominatim 地址转经纬度
  data/OpenCellIdApi.kt    OpenCellID 查附近基站
  data/CellRepository.kt   组合两步，对外一个方法 searchCellsByAddress()
  ui/MainViewModel.kt      状态管理
  util/CellUtils.kt        距离计算、运营商名、制式名、当前基站读取
app/src/main/AndroidManifest.xml
app/build.gradle.kts
```

## 常见问题

- **搜到了地址，但基站是 0 条？**
  1. 半径改大一点，试 5km（实际查询框最大约 1.9km × 1.9km）
  2. OpenCellID 在这个区域没数据，换个市中心地址试试
  3. Key 错了，看 Logcat 里的 HTTP 状态码

- **MCC 460 是什么意思？**
  460 = 中国，MNC 0 = 中国移动，1 = 中国联通，11 = 中国电信。

- **能看到信号强度吗？**
  搜出来的基站是数据库里的历史位置，没有实时信号。
  只有底部「当前基站」，用 `TelephonyManager.getAllCellInfo()` 读的，才有实时信号 dBm。

- **要挂 VPN 吗？**
  国内地址解析用高德/腾讯不用 VPN；OpenCellID 是国外服务器，在国内有时连不上或很慢，挂 VPN 能连上，但 VPN 的 IP 有时也会被拉黑报 403。

## 安全说明

- 权限只有上面 4 个，无短信、通讯录、相机、麦克风、存储等
- 联网全是 HTTPS：OpenCellID、腾讯地图、高德、Nominatim
- 代码里没有硬编码的 API Key
- v2.1 是 debug 签名包，`debuggable=true`、`allowBackup=true`，Key 明文存在本地 SharedPreferences，仅供自己用，不适合直接上架

## License

MIT
