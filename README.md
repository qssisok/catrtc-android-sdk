# CatRTC Android SDK

**1.1.0 · Android 8.0+ · arm64-v8a / armeabi-v7a · JDK 17**

用两个不同的 UID 加入同一语聊房，即可在 Android、iOS 和 Windows 之间收发语音。上麦后由用户控制麦克风，下麦后继续收听。网关与 SFU 由接入方部署。

## 安装

在 `settings.gradle.kts` 的 `dependencyResolutionManagement.repositories` 中加入以下公开源，无需登录。保留 google() 与 mavenCentral()。JitPack 限定用于音频路由依赖。

~~~kotlin
maven {
    url = uri("https://qssisok.github.io/catrtc-ios-sdk/maven")
    content { includeGroup("com.keke.catrtc") }
}
maven {
    url = uri("https://jitpack.io")
    content { includeGroup("com.github.davidliu") }
}
~~~

在应用模块的 build.gradle.kts 中合并以下配置。示例使用 AGP 8.5.2、Kotlin 1.9.24 和 JDK 17。开启 AndroidX，compileSdk 至少为 34，minSdk 至少为 26。Maven 会解析 LiveKit Android 2.32.0、WebRTC、Oboe、OkHttp 和协程等依赖。单独复制 AAR 时需自行补齐。

~~~kotlin
android {
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.keke.catrtc:catrtc-android-sdk:1.1.0")
}
~~~

需要本地源时，从 [Android 发行页](https://github.com/qssisok/catrtc-android-sdk/releases/tag/v1.1.0) 下载 `catrtc-maven.zip`，按 SHA256SUMS 校验并解压至项目根目录的 catrtc-maven 文件夹。将第一个仓库的 URL 表达式替换为 `uri(rootDir.resolve("catrtc-maven"))`。第三方依赖仍从 Google Maven、Maven Central 和上述 JitPack 源获取。

## 语聊房接入

1. 使用经业务层认证的 HTTPS 网关。服务端校验身份、房间和麦位，覆盖客户端提交的身份提示，生产环境禁用开发麦位功能。不要在应用内保存服务端密钥。
2. 用 `CatGatewayClient("https://rtc.example.com") { ticketStore.currentTicket() }` 获取网关实例。由业务服务完成登录和房间准入校验，再向客户端签发短期业务票据。闭包每次返回当前房间的有效票据原文，不带 Bearer 前缀。取票、复网、查询路由与降级上报都会重新调用。业务凭证过期时请刷新，开发用的麦位提示与生产票据不能混用。遥测只使用 RTC 会话凭证。
3. 在后台线程调用 `gateway.fetchTokenSession(uid, roomId)`。以返回的房间、账号、服务商和路由版本为准，其他服务商的会话应交给对应引擎。
4. 创建 RoomAudio，传入同一网关客户端、CatRtcEventListener 实现和采样处理函数。调用 join，收到 0 后以听众身份收听。避免在回调中做阻塞操作。
5. 用户点击上麦后，申请 RECORD_AUDIO 运行时权限。Android 12 及以上访问蓝牙设备信息时申请 BLUETOOTH_CONNECT。等待业务服务确认 SFU 已授权，再调用 takeSeat。主播默认可以保持闭麦，由用户主动开麦。
6. 闭麦调用 mute(true)，恢复时传 false。下麦立即停止本地发布，并让业务服务收回发布权限。退出页面或切换房间前调用 leave，等回调完成后再入房。

~~~kotlin
import android.content.Context
import com.keke.catrtc.*
import com.keke.catrtc.network.CatGatewayClient

class RoomAudio(
    context: Context,
    gateway: CatGatewayClient,
    listener: CatRtcEventListener,
    sample: (CatMediaSample) -> Unit
) {
    private val rtc = CatRtcEngineImpl(
        context.applicationContext, gatewayClient = gateway
    ).apply {
        setEventListener(listener)
        onMediaSample = sample
    }

    fun join(config: CatRtcSessionConfig, result: (Int) -> Unit) {
        require(config.provider == "catrtc")
        rtc.joinRoomAudio(config, result)
    }

    fun takeSeat(accepted: (Boolean) -> Unit) =
        rtc.setRoleType(CatRole.BROADCASTER, accepted)

    fun mute(muted: Boolean) = rtc.setMuteLocalAudioStream(muted)

    fun muteRemote(uid: String, muted: Boolean) = rtc.setMuteRemoteAudioStream(uid, muted)
    fun volume(uid: String, value: Int) = rtc.setRemoteUserVolume(uid, value)
    fun muteAll(muted: Boolean) = rtc.setMuteAllRemoteAudioStreams(muted)
    fun observePeerAudio(handler: (CatRemoteAudioSample) -> Unit) {
        rtc.onRemoteAudioSample = handler
    }
    fun observeRoute(handler: (com.keke.catrtc.network.CatRoomRoute) -> Unit) {
        rtc.onRoomRouteChanged = handler
    }
    fun refreshRoute() = rtc.refreshRoomRoute()
    fun resumeMedia() = rtc.resumeMediaAfterInterruption()

    fun dropSeat(done: (Boolean) -> Unit) {
        mute(true)
        rtc.setRoleType(CatRole.AUDIENCE, done)
    }

    fun refresh(token: String) = rtc.refreshAuthInfo(token)
    fun leave(done: () -> Unit) = rtc.leaveChannel(done)
}
~~~

## 1.1.0 接入与升级

升级时请重新编译宿主及使用会话类型的模块。会话新增 `routeVersion`。提供网关后，语聊房每 10 秒复核一次服务端路由，退房后自动停止。收到切换通知或应用返回前台时调用 `refreshRoomRoute()` 立即复核。也可以在后台调用 `gateway.fetchRoute(uid, roomId)` 独立查询。当收到服务商变化的更新版本时，SDK 关闭旧媒体并回调 `onRoomRouteChanged`。宿主应重新取同房同账号的最新票据，交给目标引擎或 `CatRtcDualEngineRouter.hotSwitchProvider`。调用 `reportFallback` 时附上当前 `routeVersion`。请求超时、单人断网和客户端错误不触发自行换引擎。媒体重连时只查询当前授权，重连后遵循最新开闭麦选择。

- 选择某个 UID，只在本机调整其播放音量。音量范围 0 至 100，默认 100。单人静音保留原音量，解除全体静音后仍尊重个人静音。对方重新订阅和同房断线重连时保留设置，离房清空。
- `onRemoteAudioSample` 每秒按 UID 回调订阅音频的解码帧数、解码电平、有效静音和个人音量。`muted` 为本机全局或个人静音，远端主动闭麦请看 `onRemoteAudioMuted`。解码有声时，本地播放仍可能被静音。
- 语聊房使用系统媒体输出设备，不强制切换通话模式。短暂焦点丢失会暂停收听和发送，焦点恢复后只在角色、授权和开麦选择仍有效时恢复。永久失焦后，在前台由用户操作调用 `resumeMediaAfterInterruption()` 请求恢复收听，用户主动开麦后再发送。通过 `onMediaInterruption` 监听状态。

## 状态、错误和监控

角色回调成功表示本地接受了角色变更。真正发布后，onMediaSample 中的 muted 为 false。对端用 decodedFrames 和 decodedLevel 检查是否有声。每秒采样，txKbps 和 rxKbps 为 RTP 差分码率。空值表示暂时没有可用测量。传入 gatewayClient 后自动上报水晶球，按房间和 UID 对照上下行。监控不上传语音内容。

| 回调或错误码 | 接入动作 |
| --- | --- |
| onRemoteUserJoined / onRemoteUserLeft | 更新成员列表，远端音频自动订阅。 |
| onRemoteAudioMuted | 同步远端麦克风状态，结合业务麦位事件显示席位。 |
| onTokenPrivilegeWillExpire | 在后台为同一用户和房间申请新票据，调用 refresh 更新监控票据和提醒。媒体信令由 LiveKit 管理。身份、密钥或服务商变化时退房重进。 |
| onConnectionFatalError | 记录错误码和脱敏原因，先处理权限或网络问题，避免循环重试。 |
| -5 / 1001 / 1002 | 分别检查发布授权、系统录音权限和音频设备。授权恢复后需重新主动开麦。 |
| 2004 | 服务端确认已切换引擎且未设置 onRoomRouteChanged 时通知宿主，重新查询房间路由和票据。 |
| 2001 / 2002 | 分别检查入房连接和已建立的媒体连接，确认网关、地址、身份、网络和同房加密配置。 |

语聊房使用 joinRoomAudio，使用媒体音量，申请 48 kHz。通过 AudioManager 的 MODE_NORMAL、活动播放的 USAGE_MEDIA 和当前音频设备核对实际路由。joinAudio 面向一对一通话。请勿同时运行其他录音引擎。Oboe 本地混音、音效和声卡控制暂未接入房间发布轨道。

### 如何排查有上行但对端无声

1. 先看业务麦位、发言权限和 muted。闭麦、下麦或权限被收回时不会补偿或自动开麦。完整重连后 SDK 会再次核对本地开麦意图。
2. 在语聊房开麦时，对比同一秒的 captureLevel 与 audioLevel。前者取自采集回调，后者从 1.0.1 起取自音频处理后、编码前的电平，取值 0 至 100。两者都低时先查麦克风、系统权限和是否有其他应用占用。空值表示没有测量。
3. 如果采集有声、处理后接近零，记录远端播放内容、路由、aecEnabled、echoRecoveryCount，结合对端 decodedLevel 和 decodedFrames 定位。持续强纯音或 10 毫秒重复波形可能让软件回声消除过度压制近端语音。1.0.1 在 48 kHz 单声道、参考稳定且连续过度抑制时，去除周期性分量后补偿近端信号。回声消除保持开启，正常帧不修改。建议在目标设备复核音乐、移动外放与轻声双讲。
4. 水晶球按 UID 核对 audio_level、aec_enabled、码率、路由、麦位与静音状态。aecEnabled 表示采集轨的回声消除配置，不能用来估算衰减量。自 1.1.0 起，水晶球按实际采样上报 capture_level 和 remote_audio（最多 64 人）。renderLevel 与 renderFrames 是本机 WebRTC 混音参考，空值表示没有测量，不能代表实际扬声器声压。每周期补偿的 10 毫秒帧数 echoRecoveryCount 仅供本地诊断。新增诊断值不参与 Kotlin 数据类的 copy 和相等性比较，持久化时请单独提取。

**跨端验证范围**　Android 15 模拟器和 iPhone 真机在独立测试房完成了媒体路由、麦位控制、静音、加密收发和监控核对。模拟器的虚拟麦克风在长时间采集时曾返回全零样本，独立 AudioRecord 应用中也能复现。连续双向测试使用测试应用在安卓录音回调叠加的已知语音，正式包不带测试音。请在目标真机上复核长时采集、外放回声和听感。

[三端指南](https://qssisok.github.io/catrtc-ios-sdk/) · [提交问题](https://github.com/qssisok/catrtc-android-sdk/issues)
