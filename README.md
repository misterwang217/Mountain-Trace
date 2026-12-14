# 山迹 · Mountain Trace Hiking Tracker

山迹是一个本地 Android 徒步工具，可记录实际轨迹、管理计划路线，并在活动结束后回看距离、用时和海拔。应用使用 Kotlin、Jetpack Compose、Room、Android LocationManager 和高德地图 SDK。

**Offline-first Android hiking log · GPX import · Route history.** Record a hike, compare it with your planned route, and keep the original route reference even if the plan changes later.

- **先看效果，不用装 App：** 下方是真机界面。也可以看[合成样例的轨迹与海拔预览](./docs/demo-preview.png)，也可[下载演示 GPX](https://raw.githubusercontent.com/misterwang217/shanji-v2/main/demo/demo-hike.gpx)，用常用 GPX 查看器打开。
- **想在 Android 上体验：** [直接下载 APK](https://github.com/misterwang217/shanji-v2/releases/download/v2-preview.1/shanji-v2-preview.apk)（Android 8.0+，约 69 MB）。这是不含在线底图密钥的 Debug 体验版，可查看本机轨迹轮廓。[版本说明](https://github.com/misterwang217/shanji-v2/releases/tag/v2-preview.1) · [自行构建](#构建与测试)。
- **想读工程实现：** 从[参考路线快照](./docs/reference-route-snapshot.md)开始，看修改计划路线后，历史活动为什么仍保留原来的参考路线。

## 真机界面 · Product screenshots

<p align="center">
 <img src="docs/screenshots/home.png" width="245" alt="山迹首页：开始记录、个人路线库与最近活动">
 <img src="docs/screenshots/activity.png" width="245" alt="活动详情：实际轨迹、距离、用时与海拔曲线">
 <img src="docs/screenshots/route-library.png" width="245" alt="计划路线详情：查看海拔并选择出发参考">
</p>

**首页与记录 → 活动复盘 → 计划路线。** 从开始记录，到回看实际走过的轨迹，再把计划路线设为下一次出发的参考。三张都是开发阶段的 Android 真机截图，未重绘界面；截图中的路线和统计只用于说明交互，不代表定位精度。公开体验包不带在线底图配置，默认可体验本机轨迹轮廓。

## 体验主要流程

1. 在首页导入 [合成演示 GPX](demo/demo-hike.gpx)，打开活动详情查看轨迹轮廓和海拔曲线。
2. 在个人路线库导入同一份 GPX，将它保存为计划路线。路线库和活动档案有各自的入口和数据。
3. 开始一次记录时可以选计划路线作为参考。详情中的实际轨迹和出发参考可分别查看和导出。

演示 GPX 的坐标、时间和海拔为人为构造，仅用于操作演示。

## 工程阅读入口

- [参考路线快照](docs/reference-route-snapshot.md) 讲解路线修改或删除后，历史活动如何保留出发时的参考。
- [记录服务](android-app/app/src/main/java/com/example/shanji/dev/recording/RecordingLocationService.kt) 处理系统定位回调，跟踪开始、暂停和继续等状态。
- [轨迹分析](android-app/app/src/main/java/com/example/shanji/dev/domain/track/TrackAnalyzer.kt) 计算轨迹统计，[路线跟随](android-app/app/src/main/java/com/example/shanji/dev/navigation/RouteFollowing.kt) 根据定位和参考路线更新进度。

## 构建与测试

```sh
git clone https://github.com/misterwang217/shanji-v2.git
cd shanji-v2
```

使用 JDK 17 和已安装 Android SDK Platform 37 的 Android Studio。用 Android Studio 打开 `android-app` 生成本机配置，也可以将 `android-app/local.properties.example` 复制为同目录的 `local.properties` 并填写 SDK 路径。应用要求 Android 8.0（API 26）或更高版本。在 Windows 上运行单元测试时，建议把项目放在只含 ASCII 字符的路径下。

在仓库根目录运行以下 PowerShell 命令。macOS 或 Linux 可将 `.\gradlew.bat` 换成 `./gradlew`。

```powershell
cd android-app
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

在线底图需要在本机配置与应用包名和调试签名匹配的 `AMAP_API_KEY`。演示可以使用本机轨迹轮廓模式。

应用使用项目内生成的山景插图。随仓库提供的 GPX 和内置地形为合成样例，内置地形仅用于示范数据格式。导入其他地形资源时请核对来源和授权。

## 验证范围

公开版使用 JDK 17、Android SDK Platform 37 和 Gradle 9.6.0 完成 Debug 构建。JVM 单元测试共 1,788 项，1,786 项通过，2 项因本次 Windows 环境不支持相应用例所需的符号链接而跳过，0 项失败。锁屏长时间记录、离线道路底图和多设备场景仍待实地验证。
