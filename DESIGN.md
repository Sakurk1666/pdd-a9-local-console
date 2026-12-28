# 设计思路（DESIGN）

本文说明「PDD A9 摄像头 · 本地化远程连接方案」为什么这么设计、协议怎么走、代码怎么分工、哪些坑值得后来者避开。

## 1. 目标与约束

| 目标 | 约束 |
|---|---|
| 摄像头**永远不接外网**，不用厂商 App、不注册账号 | 摄像头只有 2.4G 热点模式 + 联网客户端模式两种形态；联网会触达厂商云和固件更新 |
| 不用常开电脑，随时用手机看 | 需要一台低成本常开设备当“本地服务器” |
| 实时画面 + 声音 + 拍照 + 录像 + 夜间模式 | 摄像头只输出私有协议（PPRPC），没有 RTSP/HTTP/ONVIF |
| 多人、多设备同时看 | 摄像头**一次只接受一个会话**，断开后约 8 秒冷却 |

## 2. 方案选型

| 候选方案 | 结论 | 原因 |
|---|---|---|
| 主手机直连摄像头热点看 | ❌ 不作为最终形态 | 单会话：主手机占着，其他设备都看不了；锁屏/切后台就断；没有录像和分享 |
| 摄像头当客户端连旧手机热点 / 家里路由（关掉热点模式、改用路由模式 / STA） | ❌ 实测淘汰 | 画面掉到 0.1–1.6 fps、每 7–11 秒卡一次；且把摄像头放进了一个可能能上网的网络，违背“不触网” |
| 电脑跑 `console.py` | ⚠️ 仅调试用 | 功能和 App 相同，但要常开电脑 |
| Home Assistant / NAS 桥接 | ⚠️ 备选 | 功能更全但需要现成的 HA/容器环境，配置重 |
| 给 BK7252 刷开源固件 | ❌ 不走 | 需拆机烧录，变砖风险高 |
| **旧手机跑「A9 控制台」App 做常驻桥** | ✅ **采用** | 旧手机插电常开成本为零；独占摄像头唯一会话；App 内置 HTTP 服务把画面分发给任何浏览器；录像/照片落在旧手机 |

**核心思路**：把“摄像头只允许一个客户端”的限制，变成“一台专属网关独占连接，其他设备访问网关”。

## 3. 系统结构

```
摄像头（AP: LLM_xxx, 192.168.9.252:20190）
   │  TCP 20190：PPRPC（RPC 控制 + AV 音视频共用一条连接）
   │  UDP 20190：发现（Qp + RPC 2600）
   ▼
旧手机 App（静态 IP 192.168.9.50）
   ├─ Pprpc.java     协议编解码、AES、发现、AV 包头解密、MJPEG 分片重组、A-law 解码表
   ├─ CameraClient   会话状态机、500ms 心跳、断线重连、状态统计、录像写文件、音频环形缓冲
   ├─ WebServer      8080 端口 HTTP/1.1 服务，每连接一个线程；内置登录口令与 Cookie 鉴权
   ├─ PublicStore    录像/快照写入公共目录 Download/A9Console（Android 10+ 走 MediaStore）
   ├─ Mp4Converter   停止录像后把 MJPG 转成 MP4（MediaCodec H.264 + MediaMuxer）
   ├─ A9Service      前台服务（connectedDevice）、通知显示访问地址、WakeLock + WiFiLock、每 3 秒刷新绑定的 Wi-Fi 网络
   ├─ MainActivity   全屏 WebView 打开 http://127.0.0.1:8080/（含下载桥 A9Native）
   └─ BootReceiver   开机 / 升级后自动拉起服务
   ▼
主手机浏览器 http://192.168.9.50:8080/
```

**为什么是“旧手机 WebView 打开本机页面”而不是原生界面**：界面（`assets/page.html`）与 HTTP 接口完全解耦，同一套接口 PC 版 `console.py` 也在用；改界面只需改一个 HTML，不用重新写安卓布局。WebView 只是这台“服务器”自己的一块显示屏，主手机访问的页面是同一份。

## 4. 会话状态机（CameraClient.Session.open）

```
UDP 发现  ──► did, lsign（设备序列号、登录凭据）
   │  TCP 20190 连接
   ▼
1. LanAuth(2650)  {f2: did, f3: lsign}      ──► 响应 f1 = 32 字节 ASCII hex 会话前缀 prefix
2. SyncConn(106)  {f1: 1}
3. 等待摄像头主动发来的两个 ConnHB(107) 并应答   ← 不应答就不会出画面（关键坑）
   （应答：f1 回显、f2 = -30、f3 = 当前毫秒时间）
4. VideoPlay(2610) {f2: 30}                 ──► 开始收到 type 6 AV 帧（format=4 MJPEG）
5. AudioPlay(2614) 空包                      ──► 响应 f5=21（G.711 A-law）、f6=8000
6. 读循环：解析 TCP 流 → RPC 响应 / 摄像头 107 请求 / AV 帧；
   同时每 500ms 发一次 107 心跳（f4 = 最近收到的 AV seq）
7. 异常或 45 秒收不到视频帧 → 关闭会话，2 秒后从 UDP 发现重新开始
```

所有 RPC 响应/请求都走 `packRpc`：AES-256-CBC（PKCS5 填充），密钥 = `MD5(prefix + ",ID:{cmd}-SEQ:{seq}-RPC:{type}")` 的 ASCII hex，IV = 密钥前 16 字节。AV 帧头用另一套派生：`MD5(prefix + ",AVSeq:{seq}-TT:{ts}-AVChannel:{ch}")`，AES-256-CBC/NoPadding，IV = 密钥后 16 字节，只加密头部 `encLength` 字节。细节见 [docs/protocol-notes.md](docs/protocol-notes.md)。

## 5. 安卓端的关键决定

- **前台服务 + 常驻通知**：Android 8+ 后台服务很快被杀；前台服务让进程常驻，通知顺带显示访问地址，用户不用记 IP。类型用 `connectedDevice`（USB/Wi-Fi 外设场景，Android 14+ 需要声明）。
- **PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_HIGH_PERF 锁**：旧手机熄屏时不掉帧、不休眠。实测拆掉这两把锁前画面会断断续续。
- **固定静态 IP（192.168.9.50）**：摄像头热点的 DHCP 池地址会变，主手机需要固定入口；在系统 WLAN 设置里静态配置，不依赖 App 改网络接口（无 root 也改不了）。
- **socket 绑定无外网 Wi-Fi**：Android 在 Wi-Fi 无互联网时，普通 socket 直接 `ENETUNREACH`。`A9Service` 每 3 秒通过 `ConnectivityManager.getAllNetworks()` 找到地址在 `192.168.9.*` 的 Wi-Fi `Network`，赋给 `CameraClient.wifiNetwork`，UDP 发现和 TCP 连接都用 `network.bindSocket()`。
- **无 Gradle 构建**：只有一个 APK 的小工程，用 SDK 自带工具链即可：`aapt2 compile/link → javac -source 8 -target 8 → d8 → 把 classes.dex 塞进 APK → zipalign -p 4 → apksigner`（debug keystore）。`android/build.py` 自动完成，产物 `android/build/a9-console.apk`。
- **45 秒帧超时**：发夜间模式/校时指令后摄像头有时会断开重连，10 秒超时会误报；放宽到 45 秒让重连接管。
- **录像与导出**：录制时逐帧 JPEG 写入公共目录 `Download/A9Console/rec-*.mjpg`；停止后 `Mp4Converter` 用 MediaCodec（软件 H.264）+ MediaMuxer 自动转成 `rec-*.mp4` 并删除原 MJPG；网页“下载”按钮通过 `A9Native.saveToDownloads` 再复制一份到手机公共 Download 目录。
- **访问口令**：`WebServer.PASSWORD` 默认演示值 `12345678`，登录成功后下发 `a9auth` Cookie（`HttpOnly; SameSite=Lax`）；公网暴露前必须改为强口令并重新构建 APK。
- **音频**：G.711 A-law → PCM16 查找表解码，写入 64 KB 环形缓冲；`/audio.pcm` 长连接持续吐出，页面用 Web Audio 播放。无外网也能工作。

## 6. PC 版（console.py）

单文件 `ThreadingHTTPServer`，接口与 App 完全一致；协议层调用 [ino-a9-local-bridge](https://github.com/IvanFogel/ino-a9-local-bridge) 的 `wificam_bridge` Python 包（需按 README 克隆到 `vendor/ino-a9-local-bridge`）。它先于 App 存在，用于验证协议和接口；App 是把这套逻辑用 Java 重写、搬到旧手机上的结果。

## 7. 实测结论

| 项目 | 数据 |
|---|---|
| 视频（拔 SD 卡） | 640×480 MJPEG，30 秒 300 帧，9.99 fps；帧间隔 p50 96ms / p95 167ms / max 190ms，无卡顿 |
| 插 SD 卡 | 约 4.7 fps，每 5–7 秒停顿约 5.8 秒 |
| 关热点模式、改用路由模式（摄像头连热点/路由器） | 0.1–1.6 fps，7–11 秒停顿；心跳间隔、音频开关、手机亮灭屏均无改善 |
| 音频 | G.711 A-law 8 kHz 单声道，约 64 kbit/s |
| 录像 | 3 秒约 653 KB |
| 控制指令 | 夜间模式切换、时钟校准、拍照、录像起停均通过 |

> 完整的问题清单（含 Android 无互联网热点不自动重连、第二客户端加入时旧手机 Wi-Fi 被关、时钟回到 2018、`ENETUNREACH` 等）见 README 第 6 节。

## 8. 已知问题与后续改进

1. **旧手机掉线后不自动重连**：Android 会把无互联网的 `LLM_...` 网络记为 `NETWORK_SELECTION_DISABLED_NO_INTERNET_PERMANENT`。目前靠手动点一下热点恢复。改进方向：App 检测到 Wi-Fi 断开时尝试 `WifiManager.enableNetwork(netId, true)` 或改用 `WifiNetworkSuggestion` 接管。
2. **第二台设备加入摄像头热点时旧手机曾被踢**：日志显示旧手机自己的 Wi-Fi 被本地关闭一瞬（`CTRL-EVENT-DISCONNECTED ... locally_generated=1`），随后因第 1 条不回来。需要更多路由器侧抓包确认是摄像头 AP 行为还是旧手机驱动/省电策略。
3. **公网暴露安全**：局域网内已有登录口令，但页面与视频仍为 HTTP 明文，且默认口令是演示值。长期或公网暴露前必须改强口令、尽量上 HTTPS，并参考 `docs/PUBLIC-ACCESS-*`；不需要远程访问时停掉隧道最安全。
4. **配网没有做进 App**：`tools/migrate.py` 已有 `WifiSet(2602)` 的可跑通实现，可移植进 App 加一个“连接路由器”按钮（但按设计，摄像头当 station 时很卡，不推荐）。
5. **单摄像头**：一个 App 只桥接一台；多台需要多台旧手机，或改造为多会话管理（受摄像头单会话限制，只能轮询）。

## 9. 安全边界

本方案默认假设运行环境是**摄像头自带的封闭热点**：不接外网、只有自己的设备加入。App 现已带登录口令（`WebServer.PASSWORD`），但**不提供传输加密（HTTP 明文）**；如果要按 `docs/PUBLIC-ACCESS-IMPLEMENTED.md` 做公网访问，必须改强口令并加 HTTPS（有域名时），不要把热点密码给外人，也不要把这个热点桥接到主网络。
