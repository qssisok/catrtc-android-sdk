# CatRTC Android SDK

**1.9.8 · Android 8.0+ · arm64-v8a / armeabi-v7a · JDK 17**

用同一 AppID 下两个不同的 UID 加入同一语聊房，即可在 Android、iOS 和 Windows 之间收发语音。上麦后由用户控制麦克风，下麦后继续收听。网关与 SFU 由接入方部署。

[版本记录](CHANGELOG.md)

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

在应用模块的 build.gradle.kts 中合并以下配置。示例使用 AGP 8.5.2、Kotlin 1.9.24 和 JDK 17。开启 AndroidX，compileSdk 至少为 34，minSdk 至少为 26。主 AAR 内置 LiveKit Android 2.32.0 和独立的 Protobuf Lite 运行库。Maven 自动解析 WebRTC 150.7871.10、Oboe 1.9.3、OkHttp 和协程等其余依赖。单独复制 AAR 时需自行补齐其余依赖。

~~~kotlin
android {
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.keke.catrtc:catrtc-android-sdk:1.9.8")
}
~~~

**从标准 Maven 接入升级**　只将原依赖版本改为 `1.9.8` 并重新编译。保留宿主和 IM 的 Protobuf 依赖。若试用过临时兼容包，先移除该包、对应本地仓库和临时排除规则。若宿主还单独依赖原版 LiveKit，请先检查依赖树，避免同一 APK 包含两份 LiveKit。

需要本地源时，从 [Android 发行页](https://github.com/qssisok/catrtc-android-sdk/releases/tag/v1.9.8) 下载 `catrtc-maven.zip`，按 SHA256SUMS 校验并解压至项目根目录的 catrtc-maven 文件夹。将第一个仓库的 URL 表达式替换为 `uri(rootDir.resolve("catrtc-maven"))`。第三方依赖仍从 Google Maven、Maven Central 和上述 JitPack 源获取。

## 语聊房接入

1. 在开发者平台创建应用，用 AppID 初始化客户端。AppSecret 仅保存在业务服务端。业务服务先校验登录用户、房间准入和麦位，再为该 AppID、UID 和业务房间签发短期入房 Token。
2. 调用 `applicationGateway(baseUrl, appId, businessToken)`。网关使用 HTTPS 根地址，可带端口和末尾斜杠，不能带业务路径、查询参数、片段或登录信息。传入服务端签发的 `catrtc-join` 业务 Token 原文，不加 Bearer 前缀。请勿打印或持久化票据。客户端从票中读取用户、房间与场景，最终由网关验签和授权。仅隔离测试时可显式允许 HTTP/WS。
3. 创建 `RoomAudio`，传入同一个网关、事件监听器和采样处理函数。调用 `joinBound`，收到 0 后以听众身份收听。核对当前登录账号与 `gateway.userId`、当前业务房间与 `gateway.businessRoomId`。在业务票过期前和收到 `onTokenPrivilegeWillExpire` 时，由宿主向业务后端申请新票，串行调用 `renewBusinessToken`。失败后核对鉴权、网络和房间状态。身份、房间或场景变更时先退房，再创建新实例。
4. 需要指定首选地域时，在后台线程调用 `requestSession`，传入与票据一致的 UID 和房间号，以返回的声道能力和路由版本为准。将返回会话交给 `join(config)`。两种入房方式选一种即可。
5. 用户点击上麦后，申请 RECORD_AUDIO 运行时权限。Android 12 及以上访问蓝牙设备信息时申请 BLUETOOTH_CONNECT。等待业务服务确认 SFU 已授权，再调用 takeSeat。主播默认可以保持闭麦，由用户主动开麦。
6. 闭麦调用 mute(true)，恢复时传 false。下麦立即停止本地发布，并让业务服务收回发布权限。退出页面或切换房间前调用 leave，等回调完成后再入房。

~~~kotlin
import android.content.Context
import com.keke.catrtc.*
import com.keke.catrtc.network.CatGatewayClient

fun applicationGateway(baseUrl: String, appId: String, businessToken: String) =
    CatGatewayClient.fromBusinessToken(baseUrl, appId, businessToken)

// 原有按用户、房间自动取票的应用也可继续使用回调方式。
fun applicationGateway(
    baseUrl: String,
    appId: String,
    uid: String,
    ticket: (uid: String, roomId: String) -> String
) = CatGatewayClient(baseUrl, appId, uid, tokenProvider = ticket)

// 在后台线程取票。可不指定首选地域。
fun requestSession(gateway: CatGatewayClient, uid: String, roomId: String, preference: String?) =
    gateway.fetchTokenSession(uid, roomId, preferredRegion = preference)

fun describeNetwork(s: CatMediaSample): String = listOfNotNull(
    s.joinMs?.let { "入房 ${it} ms" },
    s.firstAudioMs?.let { "首次远端音频 ${it} ms" },
    s.reconnectCount?.let { "已重连 ${it} 次" },
    s.emittedSamples?.let { "发出 ${it} 个接收样本" },
    s.audioHealth,
    s.captureGapMs?.let { "采集间隔 ${it} ms" },
    s.playoutGapMs?.let { "播放前间隔 ${it} ms" },
    s.schedulerGapMs?.let { "调度迟到 ${it} ms" },
    s.networkState,
    s.txTargetKbps?.let { "发送上限 ${it} kbps" },
    s.txKbps?.let { "发送实测 ${it.toInt()} kbps" },
    s.concealedSamples?.let { "补偿 ${it} 个样本" },
    s.jitterBufferMs?.let { "实际缓冲 ${it} ms" },
    s.jitterTargetMs?.let { "目标缓冲 ${it} ms" },
    s.txRetransmitKbps?.let { "上行重传 ${it} kbps" },
    s.rxNackCount?.let { "下行 NACK ${it} 次" },
    s.neuralNsEnabled?.let { if (it) "本期执行了神经降噪" else "本期未执行神经降噪" },
    s.nsEnabled?.let { if (it) "人声降噪已开" else "人声降噪已关" }
).joinToString(" · ")

class RoomAudio(
    context: Context,
    private val gateway: CatGatewayClient,
    listener: CatRtcEventListener,
    sample: (CatMediaSample) -> Unit
) {
    private val rtc = CatRtcEngineImpl(
        context.applicationContext, gatewayClient = gateway
    ).apply {
        setEventListener(listener)
        onMediaSample = sample
    }

    val music = MusicControls(rtc)

    fun setSoundCardMode(mode: String) = rtc.setSoundCardMode(mode)
    fun setAudio3A(aec: Boolean, ans: Boolean, agc: Boolean) = rtc.setAudio3A(aec, ans, agc)

    fun joinBound(result: (Int) -> Unit) =
        rtc.joinRoom(requireNotNull(gateway.businessRoomId), result)

    fun renewBusinessToken(next: String, result: (Boolean) -> Unit) {
        if (gateway.updateBusinessToken(next)) rtc.renewToken(result) else result(false)
    }

    fun join(roomId: String, result: (Int) -> Unit) = rtc.joinRoom(roomId, result)

    fun renew(result: (Boolean) -> Unit) = rtc.renewToken(result)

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

## 1.9.8 · 立体声外放回声修复

修复播放延迟突变或麦克风短时漏采后，立体声回声消除可能继续使用错位播放参考的问题。重复开启同一条已启用的麦克风轨道时，保留已学习的回声特征。媒体音、双讲保护和接入接口保持不变，升级后自动生效。

已通过模拟器合成信号与原生音频回归测试。建议在目标真机上复测外放回声、双方同时说话和闭麦重开。

## 1.9.6 · 外放双讲与接收延迟

升级依赖后，语聊房自动请求低延迟媒体输出，实际效果取决于设备和网络。双方同时说话时，已识别外放的立体声软件回声消除与降噪链路会保护较轻的人声。无需额外开关，保留原有鉴权与麦位流程。

真机外放听感与端到端延迟尚未验收。部分双讲场景可能增加残余回声，弱网恢复加快时也可能增加丢包补偿。建议在目标机型上分别测试双方同时起音、轻声与大声换边、闭麦重开和弱网恢复，并在水晶球核对 SDK 版本、音频路由、接收缓冲和补偿采样。

## 1.9.5 · 收发统计兼容性

修复宿主需要完整 Protobuf 时，加入房间或切换引擎后 LiveKit 首次采集收发指标可能抛出 `VerifyError` 的问题。水晶球统计默认保留。业务麦位授权独立于版本升级，获批后由业务服务签发允许发布的新票，再更新业务票和媒体权限。

## 1.9.4 · 按业务票绑定房间

更新依赖后重新编译应用，进房后在水晶球核对 SDK 版本。新入口从业务票读取 `party_voice` 或 `1v1_voice`，取票、重连和续期沿用相同场景。只在当前应用、账号、房间和场景一致时替换票据，格式或范围校验失败时保留原票。替换只影响后续请求，需再调用 `renewToken` 更新当前媒体连接。麦位仍须由业务服务授权，遥测继续使用媒体票。请勿将媒体 JWT、AppSecret 或管理凭据传给新入口。

原有 `CatGatewayClient(baseUrl, appId, uid, tokenProvider = ticket)` 保持兼容，适合反向代理有路径前缀或由宿主在每次请求时提供新票的场景。此时 `businessRoomId` 为空，使用 `join(roomId)` 和 `renew`，无需调用 `updateBusinessToken`。

## 1.9.3 · 升级与整房切换

1.9.3 的常规通话兼容 1.9.1 网关，音频处理和公开接口沿用 1.9.2。

上述 AppID 接入仅使用 CatRTC。非租户房间如需在声网和 CatRTC 之间整房切换，需先升级至 1.9.3 网关，再由业务宿主集成两个引擎、分别取票并复核房间路由版本。离开旧引擎后按当前麦位及静音意图加入目标引擎，收到入会确认后再上报结果。入会成功后仍需核对双向收发。SDK 不包含声网，也不会自动切换引擎。

## 1.9.2 · 双声道回声保护

当左右声道接近反相时，SDK 会调整长延迟回声的时延估计，避免合并两声道后丢失参考信号。实际采播保留原有双声道与媒体音策略。沿用 1.9.1 网关和现有 3A 接口，无需额外开关。

## 1.9.1 · 连接结束核对

在网关启用 LiveKit 签名回调后，SDK 会自动上报当前媒体连接的标识，无需更改房间和麦位接口。升级到 1.9.1 网关后，在水晶球「通话调查」中按房间和 UID 选择会话，核对「服务端确认的媒体连接结束」与客户端离房上报。

同一通话在重连后可能出现多条媒体连接。较早连接的结束不代表用户已离房。强制退出应用时，可能只有服务端记录。缺少连接标识或未收到签名回调时，不推断离房时刻。媒体连接标识仅用于核对，不授予麦位权限，也不计费。

## 1.9.0 · 主播声卡

从业务认可的上麦流程接入。申请媒体票时可在 `gateway.fetchTokenSession(uid, roomId, preferSoundCard = true)` 中请求声卡档。最终编码档位以网关返回为准。设备热插拔和下列接口都不会授予麦权，也不会改变用户的闭麦选择。

| 选择 | 适用条件 |
| --- | --- |
| `rtc.setSoundCardMode("auto")` | 默认。声卡档且活动录音源为 USB 声卡或线路输入、媒体输出在有线或 USB 端点时，自动旁路软件处理。仅检测到 USB 耳机不自动直通。 |
| `rtc.setSoundCardMode("direct")` | 外接设备已完成人声处理时使用，允许明确选择 USB 耳机。仍需确认外部录音和安全输出。关闭 SDK 的回声消除、降噪、增益、人声效果和软件耳返，建议用硬件监听。 |
| `rtc.setSoundCardMode("processed")` | 声卡提供未经处理的麦克风输入时使用。处理人声后再混合 SDK 数字伴奏。 |

- 手动请求直通不要求声卡档，仍需系统确认输入和输出。Android 无法判断外接声卡后端是否连接音箱、是否把返听混回上行。直通前请戴耳机并确认声卡的 Loopback 不包含房间回放。使用外接音箱或不确定接线时选 `processed` 并开启 AEC。切换设备时先闭麦，待路由稳定后再开麦。
- 使用 `rtc.setAudio3A(aec = true, ans = true, agc = false)` 请求回声消除、降噪、自动增益。默认仅语音档自动增益。掉卡时退出直通，外放或输出路由未知时强制开启回声消除。受保护的声卡档默认开启降噪，即使旧网关曾为声卡直通下发关闭标记。两项设置按引擎保存，返回 true 表示接受请求。切换到另一名主播时请重新设置。
- 软件参考来自播放器。持续周期信号会减轻人声降噪和增益，外放时检测到高能、持续的窄带反馈会做陷波。环境噪声、现场乐器和回声可能影响判定。SDK 直通无法绕过声卡自身、系统或编码器的处理。
- 该功能用于 `joinRoomAudio`。Android 13 及以上查询媒体属性路由，Android 12 系列查询活动播放设备。Android 11 及以下或系统无法确定唯一活动路由时使用保护处理。不要让多个录音引擎同时采集。
- 对照 `onMediaSample` 中 `soundCardMode`、`externalInput`、`soundCardDirect` 和 `aecEnabled`、`nsEnabled`、`agcEnabled`。查看 `musicDetected` 和 `feedbackSuppressed` 确认本期是否检测到周期信号和触发反馈抑制。没有处理采样时状态留空。
- 在线 `playEffect(key, filePath, loops, volume)` 仅在本机媒体输出播放。要求本地 PCM16 WAV、8 至 48 kHz、单或双声道、最多 10 秒且 PCM 不超过 2 MiB。同时最多 8 个不同 key。负数循环次数表示持续播放，0 或 1 均播一次。同 key 替换上一条，调用 `setEffectVolume` 调整、`stopEffect` 停止。文件同步读取，建议在工作线程调用。返回 true 表示已加入本地播放队列。

收到远端发布静音事件后，SDK 会清空该音轨未结算的电平和帧数。水晶球中远端音轨的 muted 仍表示本地屏蔽。仅关闭人声且继续发布伴奏时，解码电平可以非零。

## 1.8.0 弱网保护与水晶球补报

- 无需更改入房接口。建议先升级网关，再更新 SDK 并重新编译宿主。应用仍使用同一 AppID 和业务房间 ID，AppSecret 仅用于服务端签发短期票据。
- 当发送速率至少为 16 kbps 且单个窗口重传占比达到 40%，或有上行流量且发送端选中 ICE 候选对的 RTT 达到 500 ms，编码预算立即进入 poor 档。继续使用媒体音设备和当前声道。连续六份含有效丢包测量的健康上行反馈才允许升一档。只测到较低 RTT 时保持保护。
- 使用网关的引擎将遥测与采播分开处理。单次通话内存队列最多等待 64 条，按采样顺序发送，临时网络错误和 HTTP 408、429、5xx 使用退避重试。每条最多尝试 32 次，约 45 秒后过期。退房时最多再给队列 5 秒。长时间离线、权限失效、强退进程或容量不足可能造成缺口。
- 排查时按应用、通话 ID 和 `sample_seq` 对齐样本。`sampled_at_ms` 是首次入队时终端的 Unix 毫秒时间，`upload_attempt` 从 1 起，重试或排队至少一秒的样本带 `replayed=true`。重试沿用序号与采集时间。终端时钟可能偏移，用量和账单以服务端记录为准。

## 1.7.0 应用隔离与迁移

- 首次发包修复、设备修复或节点切换后再次掉线，SDK 仍会按当前连接的离线状态判断能否恢复。仅在应用已离线、原生重试策略确认停止并收到对应断连事件时，允许一次重新签票和建连，整个恢复过程超时为 30 秒。离房、移除、账号冲突或重新授权失败时不会继续重试。
- 业务房间 ID 最长 72 个 UTF-8 字节，保留前缀 `ca17.` 由平台使用。服务端签发业务 Token 时应将 `iss` 设为 AppID、`aud` 设为 `catrtc-join`，绑定 `sub`、`room_id`、`scene`、`can_publish` 和 `can_subscribe`。使用 HS256 和 AppSecret 的 UTF-8 原文签名，`iat`、`exp` 为整数 Unix 秒，有效期不超过 3600 秒。
- 请重新编译使用会话类型的宿主模块。原单应用网关构造方式保留，接入开放平台时改用带 AppID 和 UID 的构造方式。AppID 为 8 至 32 位 ASCII 字母或数字。切换应用或账号先离房，再创建新网关和引擎。
- 业务侧使用逻辑房间 ID。网关负责生成隔离的媒体房间名，SDK 校验应用、用户、房间及媒体票据是否匹配。水晶球排查问题时，先选应用，再按逻辑房间 ID 和 UID 查询。同一 ID 可在不同应用中使用。
- 续期时先确保取票函数能返回当前有效的业务 Token。`renew` 换取新的媒体凭证，并更新遥测和过期提醒。底层连接由 LiveKit 管理。发布权限变更须由业务服务同步到 SFU。
- 默认要求 HTTPS 和 WSS。仅在隔离的本地联调环境可向构造函数显式传入 `allowInsecureDevelopment = true`。请勿将票据写入日志、错误追踪或本地持久化配置。

## 1.6.0 采集与播放连续性

接入 `joinRoomAudio` 后自动监测。已有 1.5.0 项目更新依赖并重新编译即可。为开启自动恢复，把可持续签发当前身份、房间和麦权的 `CatGatewayClient` 传给引擎。通过 `onMediaSample` 读取下表字段，升级网关后可按 `callId` 和 `sampleSeq` 对照水晶球。

| CatMediaSample | 水晶球 | 说明 |
| --- | --- | --- |
| `publishWaitMs` | `publish_wait_ms` | 已连接且应发送时，当前音轨等待首个可确认的 RTP 包进度的时间。对当前发送源做两次独立计数，确认发送包数增长后省略。不能将缺少发送包简单判为麦克风静音。 |
| `captureGapMs` | `capture_gap_ms` | 有授权且已打开麦克风时，本地音轨 PCM 回调的最大间隔（毫秒），包括最近一帧至采样时的等待。 |
| `playoutGapMs` | `playout_gap_ms` | 有可听的远端订阅时，播放前 PCM 回调的最大间隔（毫秒）。不能证明设备扬声器实际出声。 |
| `schedulerGapMs` | `scheduler_gap_ms` | 工作线程与主线程每 100 ms 一次心跳，本周期超出预定间隔的最大毫秒数。 |
| `captureRestarts`、`playoutRestarts` | `capture_restarts`、`playout_restarts` | 因该方向停顿重建并已确认新回调的累计次数。新通话归零，普通重连不计。 |
| `audioHealth` | `audio_health` | `healthy`、`scheduler_late`、`capture_stalled`、`playout_stalled`、`recovering`。表示本周期观察到的事件，结合相邻窗口和恢复计数判断当前状态。 |

音频电平为零的有效帧仍算进度。闭麦、仅伴奏、失去麦权时不监测人声采集。静音全部远端、没有可听订阅时不监测播放。音频焦点中断和连接中断时暂停两项监测。无适用数据的间隔留空。

当调度迟到至少 250 ms，SDK 先等待 1 秒稳定期。正常调度下，回调停顿至少 750 ms（启动首帧允许 2.5 秒）会触发网关重新取票，同一次通话最多每 15 秒尝试一次。签票期间如果帧已恢复、权限或用户操作发生变化，SDK 会重新判断。持续故障时，SDK 用新票重建房间和音频设备，双向音频会短暂中断，沿用原通话 ID。恢复发布前重新核对麦权、系统录音权限、静音选择和回声处理状态。网关不可用时保留现有连接并继续监测。宿主无需针对单条告警重复入房。

## 1.5.0 通话质量与跨节点恢复

从 1.4.0 升级时，更新依赖并重新编译宿主和所有调用取票方法、会话配置构造或 `copy` 的模块。旧网关可继续接入，展示新增指标、跨地域分配和主动迁移需同步升级服务端。

使用同一个 `CatGatewayClient` 获取会话并创建引擎。`preferredRegion` 只向网关建议新房地域，已有房间按网关绑定加入。会话的 `region` 和 `nodeId` 是可选的逻辑标识，接入方不能据此拼接地址。网关根据已验证的凭证确认地域、节点和路由版本。

收到成功遥测回执里的 `data.rejoin_required = true` 时，SDK 通过原网关重新取票，同一时间只触发一次切换。新票的房间和用户必须匹配，跨节点切换还要求路由版本更新。旧房间先停止发送，成功连接新房间后根据新麦权和用户当前静音状态决定是否恢复发布。离房、换房或凭证已更新后的陈旧回执会被忽略。普通续票继续使用原接口。旧网关未提供迁移指令时保留原有断线恢复机制。

| CatMediaSample | 水晶球 | 核对方法 |
| --- | --- | --- |
| `carrier` | `carrier` | 只有宿主获用户授权后设置 `gateway.telemetryCarrier = brand` 才会随事件上报。品牌名称最多 48 个 UTF-8 字节。赋值 `null` 后停止上报，SDK 不读取 SIM 信息或推断运营商。 |
| `callId` | `call_id` | 一次显式入房对应一个随机 UUID。自动恢复沿用，同一用户退出后再入房会更换。 |
| `participantSid` | `participant_sid` | 该采样所属的 LiveKit 本地参与者 SID。未知时省略。排队重试保留原值。 |
| `sampleSeq` | `sample_seq` | 入房事件占用序号 1，周期采样和离房事件继续递增。上报未送达会出现缺号，不能直接当成音频丢包。 |
| `joinMs` | `join_ms` | 从 SDK 发起连接到确认首次进入媒体房的单调时钟耗时，单位为毫秒。 |
| `firstAudioMs` | `first_audio_ms` | 从同一起点到首次远端 PCM 解码回调的耗时，包含等待他人发布的时间。静音帧也计入，未收到帧则缺省。 |
| `reconnectCount` | `reconnect_count` | 仅累计已完成的媒体重连。首次连接、失败的重试和单独续票均不计入。 |
| `emittedSamples` | `emitted_samples` | 当前接收轨道的 WebRTC 抖动缓冲发出样本数增量之和。首次观测、换轨、缺测或计数器重置时缺省。 |

用 `callId` 和 `sampleSeq` 对齐客户端同一事件与水晶球记录。计算补偿占比时，在两种计数都有实测值的相同窗口内，用 `concealedSamples` 的总和除以 `emittedSamples` 的总和。分母为零时不计算。首帧回调并不能确认用户已经听到扬声器声音。

## 弱网和语音处理

从 1.3.0 升级时，只需更新依赖并重新编译。原有入房、授权、麦位和音乐控制调用保持不变。在 `onMediaSample` 回调里读取新字段，例如用示例的 `describeNetwork(sample)` 展示本期可用数据。旧网关和旧看板需同步升级才能展示全部新增指标。

| CatMediaSample | 水晶球 | 说明 |
| --- | --- | --- |
| `jitterBufferMs` | `jitter_buffer_ms` | 接收端本周期的平均实际缓冲时长，单位为毫秒。 |
| `jitterTargetMs` | `jitter_target_ms` | 接收端本周期的平均目标缓冲时长，单位为毫秒。 |
| `txRetransmitKbps` | `tx_retransmit_kbps` | 本次发布音轨实际重传字节增量折算的上行 kbps。 |
| `rxNackCount` | `rx_nack_count` | 接收端本周期发送的 NACK 报告次数。一份报告可请求多个包，不能据此计算恢复包数。 |
| `neuralNsEnabled` | `neural_ns_enabled` | 本周期发声时至少有一帧麦克风数据实际执行神经推理。静音、静音帧旁路、模型不可用或只用传统算法时为 false，无采集时可为空。 |
| `txTargetKbps` | `tx_target_kbps` | 当前音频 RTP 发送器实际回读的编码上限。与包含冗余、编码波动和拥塞控制影响的实测 `txKbps` 分开显示。 |
| `networkState` | `network_state` | 根据新鲜上行 RTCP、重传压力或发送端 ICE 高时延选择的档位。没有可用证据的周期留空。 |
| `nsEnabled` | `ns_enabled` | 当前人声降噪是否工作。仅发伴奏时为 false，未发布时留空。 |
| `concealedSamples` | `concealed_samples` | 所有活动接收音轨本周期由解码端补偿的样本数增量。首次观测、订阅集合变化、计数器重置或缺失时留空。数值 0 表示本周期实测没有补偿。 |

**缓冲与重传**　WebRTC 的 NetEq 按到包情况动态调整播放缓冲，启用积压时加速追赶。Android 的当前 WebRTC 接口未开放逐接收器的目标延迟设置。上述毫秒数由所有活动接收流的累计时长增量之和除以实际发出样本数增量之和，再换算并四舍五入。首次采样、换流、计数缺失或回退时相应结果为空。未发出样本时无时延均值。目标和实际缓冲都不代表端到端时延。

接收者核对两种缓冲值、NACK 和补偿样本数，发送者核对当前轨道的重传和总码率。同房其他人的下行重传由媒体节点负责。SDK 不把对端的 NACK 当成本机上行重传。媒体节点上的重传限流需要对应服务端支持。缺测保留空值，实测增量为零才显示 0。

**弱网恢复**　SDK 在同一条发送轨上修改编码预算，保留媒体音路由、声道选择和麦位状态。音乐档的 `good / strained / poor` 分别对应 128 / 96 / 64 kbps，语音档为 48 / 36 / 24，声卡档为 192 / 144 / 96。单次上行丢包率达到 10% 或往返时延达到 500 ms 时进入 poor。连续两份报告达到 3% 或 250 ms 时从 good 转为 strained。连续六份健康报告上调一级。重上麦或恢复发布后，SDK 只使用当前发送器、本次发布开始后的反馈。在第一份有效报告到达前，`txLossPct` 留空。发送器只有在参数回读成功后才报告上限。读取或修改失败时保留现有发送轨。

1.6.0 还独立监测上行重传。当前音轨实测发送总码率至少为 16 kbps 时，重传码率占比连续两个窗口达到 18% 时至少进入 strained，连续两个窗口达到 25% 时进入 poor。从 1.8.0 起，单窗达到 40% 即进入 poor。因重传或发送端 ICE 触发保护后，占比仍达 8% 时暂停升档。低于 8% 后仍需六份新鲜、健康的 RTCP 报告才能回升一级。无有效重传测量时沿用 RTCP 规则，重复的 RTCP 报告不计数。

**重新上麦**　使用网关的加密房间保留正常开闭麦和重新上麦的连接。已发布过的同一连接收到服务端撤权，随后重新获准开麦时，SDK 会检查首次发布。若已等待至少 1.5 秒，连续两个采样窗口都显示采集和网络正常、发送轨没有 RTP，且连接仍在等待协商应答，SDK 会提前请求新票。拿到票后再次检查旧连接、发包、麦位和用户操作。仅在仍然卡住时更换媒体连接，水晶球会记录这次重连。普通静音、下麦和撤权会取消本次检查。缺失统计或不支持协商状态查询时沿用常规超时保护。

在加密媒体房中，首次发布前短暂等待并发订阅绑定。麦克风回调、开麦授权和信令连接都不能证明已成功发包。SDK 只用当前发布和发送源的 RTP 发包增量确认媒体就绪，正常静音电平不会触发恢复。若连续 5 秒仍无进展且有多个有效观察机会，SDK 将向网关重新获取当前权限，再复核发包进度。未出现迟到的首包且仍有发布意图时，才会重建传输。该路径最多尝试两次，失败后通过 `onConnectionFatalError` 报告 `ICE_MEDIA_FAILED` 和 `audio_publish_timeout`。没有注入网关时由宿主处理该错误。彻底闭麦、下麦和离房均会取消等待，仅闭人声且继续发送伴奏时保持对发送进度的监测。

加密媒体房关闭上行 RED 封装并请求单连接模式，以便在发布和订阅两个方向协商 Opus NACK。请确保信令反向代理将 `/rtc/v1` 和 `/rtc` 的 WebSocket 升级请求转发到相同的媒体节点。旧节点仅支持双连接时，未提供的 `/rtc/v1` 路径应返回 HTTP 404，LiveKit Android 2.32.0 才会自动切回 `/rtc`。401、403 需排查凭证和权限，其他拒绝需修复代理或服务端配置。不要把鉴权错误改写为 404，避免掩盖鉴权失败。详见 [LiveKit 单连接兼容说明](https://github.com/livekit/client-sdk-android/pull/1081)。回退后上行可能没有 NACK，SDK 按当前发布轨的实测 RTCP 报告调档。上线前请验证加密、开闭麦与重连，按 [Opus NACK 协商规则](https://github.com/livekit/client-sdk-android/pull/1072) 检查音频段双方是否都支持 NACK，并在可控丢包环境中核实实测重传码率与对端补偿样本。未加密房保留原有 RED 请求。两种场景都保留 Opus 带内纠错协商和 WebRTC 丢包补偿。NACK 重传取决于接收端与媒体节点的实际协商。排查时应同时核对接收端的 NACK、丢包、FEC 和补偿计数。上行目标与实测码率之差无法说明重传是否成功。适配层使用 LiveKit Android 2.32.0 的 JVM 音频发送器接口。强制覆盖 LiveKit 或 WebRTC 版本前，需重新验证动态调整、回读和断网重连。

**人声处理**　双声道音乐档下，麦克风先通过独立回声消除，再进入本地降噪和音效处理，最后才混入左右伴奏。回声参考来自真实远端播放和本地伴奏。算法在最近的播放历史中检索主反射，连续确认清晰的时延变化后切换参考点并重建自适应滤波。双讲和有歧义的周期信号不会单独触发切换。设备路由变化、静音和撤麦时重置处理历史。

降噪使用 [Xiph RNNoise v0.1](https://github.com/xiph/rnnoise/tree/v0.1) 内置模型和 SpeexDSP 频谱估计，结合谐波连续性、语音概率和噪声底保护近讲人声。两条处理支路共享一帧 10 ms 的对齐延迟。模型不可用时保留可用的传统降噪。语音和兼容单声道路径使用 WebRTC 回声消除，48 kHz 单声道处理可用时再单独处理人声。已确认的声卡直通绕过 3A。库的来源和本地修改见 [CMake 构建文件](src/main/cpp/CMakeLists.txt)，AAR 的 assets 包含两个第三方许可。

运行 `sh src/test/cpp/run.sh` 可以复现受控音频测试，包括多次反射、32 → 290 → 58 ms 路径切换、近讲起音和持续双讲。它使用合成信号测量回声衰减、信号相关性和语音增益。实机扬声器、系统音效和非线性失真需要在目标设备另行复核。

## 娱乐音频

从 1.1.0 升级时，请同步更新依赖并重新编译宿主和使用会话配置、远端采样的模块。优先使用网关返回的完整会话配置，自建配置时保留 `stereoSupported`。房间音乐控制和入房使用同一个 `CatRtcEngineImpl` 实例。音乐混音仅供 `joinRoomAudio` 房间使用。

**如何选择声道**　语音档请求单声道，音乐和声卡档默认请求立体声。仅当会话明确返回 `stereo_supported=true` 时尝试双声道发布。需要限制上行带宽时，在 `joinRoomAudio` 前调用 `setMusicStereoEnabled(false)`。伴奏左右等权合成单声道，音乐档仍保留立体声接收和本地立体声伴奏。设置对同一引擎的后续进房及重连持续生效，离房后传 `true` 可恢复。已在房间内调用返回 `false`，不会重启录音。

上麦、等待授权并开麦后再开始播放。以下示例在主线程调用，传入本机私有目录的 PCM16 WAV 文件路径。支持单声道或双声道、8 至 48 kHz，建议使用 48 kHz。SDK 在后台读入音频数据，单曲 PCM 上限 64 MiB，使用低内存设备时建议缩短音源。负数循环播放，0 和 1 都播放一次。加载失败返回 -4，未授权返回 -5。返回 0 表示文件加载成功，发布与解码需另看采样。

~~~kotlin
class MusicControls(private val rtc: CatRtcEngineImpl) {
    fun beforeJoin(stereo: Boolean = true): Boolean = rtc.setMusicStereoEnabled(stereo)

    fun start(wavPath: String, done: (Int) -> Unit) {
        rtc.adjustAudioMixingPlayoutVolume(65)
        rtc.adjustAudioMixingPublishVolume(80)
        rtc.setVoiceEffect(CatVoiceEffect.BRIGHT)
        rtc.setReverb(CatReverb.ROOM)
        rtc.playBackgroundMusic(wavPath, 1, done)
    }

    fun monitor(enabled: Boolean): Boolean {
        rtc.setInEarMonitoringVolume(35)
        return rtc.enableInEarMonitoring(enabled)
    }

    fun muteVocal(muted: Boolean) = rtc.setMuteLocalMicIgnoreMusic(muted)
    fun pause() = rtc.pauseAudioMixing()
    fun resume() = rtc.resumeAudioMixing()
    fun seek(ms: Int) = rtc.setAudioMixingPositionMs(ms)
    fun position() = rtc.getAudioMixingCurrentPositionMs()

    fun reset() {
        rtc.stopAudioMixing()
        rtc.enableInEarMonitoring(false)
        rtc.setVoiceEffect(CatVoiceEffect.ORIGINAL)
        rtc.setReverb(CatReverb.OFF)
    }
}
~~~

- 本地和推流音量独立调整，范围均为 0 至 100。仅闭人声时，麦克风样本与混响尾音被屏蔽，已授权的伴奏仍可发布。单轨混音依赖 Android 录音时钟，系统仍可能显示录音指示。调用 `setMuteLocalAudioStream(true)` 禁止整个上行，本地伴奏继续。此时仅恢复人声会返回 -5，须由用户显式恢复整个上行。下麦、失去发布权或离房停止伴奏和耳返。
- 变声可选 ORIGINAL、BRIGHT、DEEP，混响可选 OFF、ROOM、HALL。耳返默认关闭，只播放本机处理后的人声。仅确认有线耳机或 USB 耳机为媒体输出时允许开启。无法确认路由返回 false。Android 12 及以前需要在本机伴奏播放期间确认路由。外放、蓝牙和普通 USB 音箱均不启用耳返。
- `onMediaSample` 的 `music` 包含伴奏状态、进度、两个音量、实际混入发布轨的标记、耳返和音效及实际送编码的 PCM 声道数。仅闭人声时 `muted` 为 true，人声电平缺省。对端解码结果通过接收端 `onRemoteAudioSample` 核对。声道数缺省表示当期没有可用帧。
### 声道、回声与监控

1. 上行、下行和播放端点分别测量。`requestedChannels` 表示本地请求，`music?.txChannels` 是实际送编码的 PCM 声道数，`remoteAudio[i].rxChannels` 来自对应远端的解码回调，`playoutChannels` 来自 AudioTrack 的实际播放回调。缺省表示当期没有有效测量。两个声道也可能承载完全相同的样本，核验时应让源文件左右声道播放不同频率，并在对端分别测量两种频率的左右能量。
2. 兼容 SFU 须在发布和更新名为 `catrtc-music-stereo` 的麦克风音轨时保留双声道设置。请求双声道但只能使用单声道时检查 `channelFallback`。旧网关缺少能力或明确不支持时为 `server`，设备、处理链或强制回声策略不支持时为 `capture`，双声道采集后实际协商为单声道时为 `negotiation`。用户主动选择单声道不算降级。采集链不可用时保留 WebRTC 单声道回声消除。重新建连会按新会话重新判断。
3. 音乐档使用自动回声策略且双声道可用时，独立原生滤波器先处理麦克风，再混入左右伴奏。回声参考取自 WebRTC 实际播放 PCM 和已写入本地播放器的 PCM。不会在混合后的总线上重复做回声消除，混入音乐期间也不会对整个音乐总线降噪。单声道路径继续使用 WebRTC 消除回声，随后处理人声并混入伴奏。外放保护优先于关闭回声消除的偏好。
4. `captureLevel` 测量原始录音。双声道下 `audioLevel` 测量回声处理、变声和混响后的人声，不包含伴奏。独立原生路径的 `echoProcessedFrames` 是本周期通过滤波器的采样帧数，仅供本机诊断。麦克风单独静音时仍可处理被清零的采集帧。不能从框架音轨自身的回声开关推断整条链路的状态。
5. WebRTC 的 Opus 立体声解码开关是进程级设置。此版在每次创建房间（含断网后重建、切换备用地址）前通过 `initializeFieldTrials` 启用 `WebRTC-Audio-OpusDecodeStereoByDefault`，保留所依赖 LiveKit 的默认选项。该入口已被 WebRTC 标记弃用。宿主若自行配置同一 WebRTC 库，或升级 LiveKit，请复测首进房、退房重进与断网重连后解码和实际播放的左右分离。
6. 原生滤波器使用 [SpeexDSP 1.2.1](https://www.speex.org/downloads/) 的多通道回声消除模块。[许可](src/main/cpp/speexdsp/COPYING)随源码及 AAR 内的 `assets/catrtc-speexdsp-LICENSE.txt` 分发。支持 arm64-v8a、armeabi-v7a。开发机运行 `sh src/test/cpp/run.sh` 可检查合成延迟回声与双讲人声，仍需在目标设备上实测外放。

## 1.1.0 接入与升级

升级时请重新编译宿主及使用会话类型的模块。会话新增 `routeVersion`。提供网关后，语聊房每 10 秒复核一次服务端路由，退房后自动停止。收到切换通知或应用返回前台时调用 `refreshRoomRoute()` 立即复核。也可以在后台调用 `gateway.fetchRoute(uid, roomId)` 独立查询。当收到服务商变化的更新版本时，SDK 关闭旧媒体并回调 `onRoomRouteChanged`。宿主应重新取同房同账号的最新票据，交给目标引擎或 `CatRtcDualEngineRouter.hotSwitchProvider`。调用 `reportFallback` 时附上当前 `routeVersion`。请求超时、单人断网和客户端错误不触发自行换引擎。媒体重连时只查询当前授权，重连后遵循最新开闭麦选择。

- 选择某个 UID，只在本机调整其播放音量。音量范围 0 至 100，默认 100。单人静音保留原音量，解除全体静音后仍尊重个人静音。对方重新订阅和同房断线重连时保留设置，离房清空。
- `onRemoteAudioSample` 每秒按 UID 回调订阅音频的解码帧数、解码电平、有效静音和个人音量。`muted` 为本机全局或个人静音，远端主动闭麦请看 `onRemoteAudioMuted`。解码有声时，本地播放仍可能被静音。
- 语聊房使用系统媒体输出设备，不强制切换通话模式。短暂焦点丢失会暂停收听和发送，焦点恢复后只在角色、授权和开麦选择仍有效时恢复。永久失焦后，在前台由用户操作调用 `resumeMediaAfterInterruption()` 请求恢复收听，用户主动开麦后再发送。通过 `onMediaInterruption` 监听状态。

## 状态、错误和监控

角色回调成功表示本地接受了角色变更。发送人声时，onMediaSample 中的 muted 为 false。闭人声后仍可能发布伴奏，请同时检查 music?.bgmPublishing。对端用 decodedFrames 和 decodedLevel 检查是否有声。每秒采样，txKbps 和 rxKbps 为 RTP 差分码率。空值表示暂时没有可用测量。传入 gatewayClient 后自动上报水晶球，按房间和 UID 对照上下行。监控不上传语音内容。

| 回调或错误码 | 接入动作 |
| --- | --- |
| onRemoteUserJoined / onRemoteUserLeft | 更新成员列表，远端音频自动订阅。 |
| onRemoteAudioMuted | 同步远端麦克风状态，结合业务麦位事件显示席位。 |
| onTokenPrivilegeWillExpire | 应用模式调用 renew。旧接口 refresh 只接收同一会话的媒体票据。身份、密钥或服务商变化时退房重进。 |
| onConnectionFatalError | 记录错误码和脱敏原因，先处理权限或网络问题，避免循环重试。 |
| -5 / 1001 / 1002 | 分别检查发布授权、系统录音权限和音频设备。授权恢复后需重新主动开麦。 |
| 2004 | 服务端确认已切换引擎且未设置 onRoomRouteChanged 时通知宿主，重新查询房间路由和票据。 |
| 2001 / 2002 | 分别检查入房连接和已建立的媒体连接，确认网关、地址、身份、网络和同房加密配置。 |

语聊房使用 joinRoomAudio，使用媒体音量，申请 48 kHz。通过 AudioManager 的 MODE_NORMAL、活动播放的 USAGE_MEDIA 和当前音频设备核对实际路由。joinAudio 面向一对一通话。请勿同时运行其他录音引擎。在线音效只在本地播放，声卡策略作用于人声采集。

### 如何排查有上行但对端无声

1. 先看业务麦位、发言权限和 muted。闭麦、下麦或权限被收回时不会补偿或自动开麦。完整重连后 SDK 会再次核对本地开麦意图。
2. 在语聊房开麦时，对比同一秒的 captureLevel 与 audioLevel。前者取自采集回调，后者从 1.0.1 起取自音频处理后、编码前的电平，取值 0 至 100。两者都低时先查麦克风、系统权限和是否有其他应用占用。空值表示没有测量。
3. 如果采集有声、处理后接近零，记录远端播放内容、路由、aecEnabled、echoRecoveryCount，结合对端 decodedLevel 和 decodedFrames 定位。持续强纯音或 10 毫秒重复波形可能让软件回声消除过度压制近端语音。1.0.1 在 48 kHz 单声道、参考稳定且连续过度抑制时，去除周期性分量后补偿近端信号。回声消除保持开启，正常帧不修改。建议在目标设备复核音乐、移动外放与轻声双讲。
4. 水晶球按 UID 核对 audio_level、aec_enabled、码率、路由、麦位与静音状态。aecEnabled 在独立回声路径表示本周期确实处理过采集帧，在 WebRTC 路径表示采集轨的回声消除配置，不能用来估算衰减量。自 1.1.0 起，水晶球按实际采样上报 capture_level 和 remote_audio（最多 64 人）。renderLevel 与 renderFrames 是本机 WebRTC 混音参考，空值表示没有测量，不能代表实际扬声器声压。每周期补偿的 10 毫秒帧数 echoRecoveryCount 仅供本地诊断。新增诊断值不参与 Kotlin 数据类的 copy 和相等性比较，持久化时请单独提取。

**跨端验证范围**　Android 15 模拟器和 iPhone 真机在独立测试房完成了媒体路由、麦位控制、静音、加密收发和监控核对。1.2.0 在模拟器与 Windows 同一 .NET 媒体核心之间用左右不同频率的伴奏核对了双向声道分离，并在模拟器端核对了最终 AudioTrack 播放回调。模拟器的虚拟麦克风在长时间采集时曾返回全零样本，独立 AudioRecord 应用中也能复现。连续双向测试使用测试应用在安卓录音回调叠加的已知语音，正式包不带测试音。请在目标真机上复核长时采集、外放回声和听感。

[三端指南](https://qssisok.github.io/catrtc-ios-sdk/) · [提交问题](https://github.com/qssisok/catrtc-android-sdk/issues)
