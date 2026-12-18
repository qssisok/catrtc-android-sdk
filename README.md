# CatRTC Android SDK

**1.0.0-alpha.1 · Android 8.0+ · arm64-v8a / armeabi-v7a · JDK 17**

此版提供 Oboe 音频、混音、蓝牙路由和网关会话能力。默认引擎是本地回环。WebSocket 仅供信令联调，远端音频尚未打通，不用于生产通话。

## 安装

从 [Release](https://github.com/qssisok/catrtc-android-sdk/releases/tag/v1.0.0-alpha.1) 下载 catrtc-maven.zip，按 SHA256SUMS 校验后解压至项目根目录的 catrtc-maven，使其下一级为 com。在 settings.gradle.kts 的 dependencyResolutionManagement.repositories 中添加本地 Maven 源并保留 google() 与 mavenCentral()。

~~~kotlin
maven { url = uri(rootDir.resolve("catrtc-maven")) }
~~~

在应用模块的 build.gradle.kts 中添加依赖。Maven 方式会同时解析 Oboe、OkHttp 和协程，单独复制 AAR 时需自行补齐。

~~~kotlin
dependencies {
    implementation("com.keke.catrtc:catrtc-android-sdk:1.0.0-alpha.1")
}
~~~

## 接入检查

网关请求使用后台线程。所有域名和用户身份应由接入方提供，使用经业务层认证的代理服务。不要将密钥打包进应用。

~~~kotlin
import com.keke.catrtc.network.CatGatewayClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

suspend fun checkRoom(baseUrl: String, uid: String, roomId: String) =
    withContext(Dispatchers.IO) {
        val cfg = CatGatewayClient(baseUrl).fetchTokenSession(uid, roomId)
        check(cfg.uid == uid && cfg.roomId == roomId && cfg.token.isNotBlank())
        cfg.audioProfile
    }
~~~

测试本地音频前动态申请 RECORD_AUDIO。Android 12 及以上使用蓝牙时还应申请 BLUETOOTH_CONNECT。退出时调用 leaveChannel。回调 0 表示本地初始化成功，不能作为远端已听到声音的验收条件。

[三端指南](https://github.com/qssisok/CatRTCKit#readme) · [提交问题](https://github.com/qssisok/catrtc-android-sdk/issues)
