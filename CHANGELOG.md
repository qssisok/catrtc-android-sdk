# CatRTC Android SDK 版本记录

## 1.7.0

- 修复节点迁移或媒体修复完成后短时间内再断网导致无法恢复的问题。每次掉线只允许当前连接重新授权一次，仍以服务端麦位和用户开闭麦选择为准。
- 依赖更新为 `com.keke.catrtc:catrtc-android-sdk:1.7.0`。升级后请重新编译使用会话类型的宿主模块。
- 新增绑定 AppID 和 UID 的 `CatGatewayClient`，由宿主按账号和业务房间向业务服务申请短期 Token。AppSecret 仅保存在服务端。
- 新增 `CatRtcEngineImpl.joinRoom(roomId)` 和 `renewToken`。SDK 核对应用、用户、房间和媒体凭证，并为路由查询、降级上报和水晶球遥测携带应用标识。
- 业务继续使用原房间 ID。不同 AppID 下同名房间的媒体连接由网关隔离。原单应用入口保留。具体用法见 [接入指南](README.md)。

## 1.6.0

- 采集、播放和调度间隔监控，授权范围内的设备恢复，以及持续重传压力下的码率保护。
