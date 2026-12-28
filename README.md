# 🎥 PDD A9 摄像头 · 本地化远程连接方案（A9 控制台）

> 🛒 拼多多上几十块钱的 **A9 小摄像头**，🚫 不用厂商 App、不连外网、不上云，
> 📱 用一台常插电的旧安卓手机当本地服务器，手机浏览器就能看实时画面、听声音、拍照、录像。

## 🔎 搜索关键词 / Keywords

方便同样在找这款摄像头本地化方案的人搜到。**本项目对应的就是拼多多十几块钱的 A9 小摄像头里 `PPRPC / 20190` 这一支**，不是 PPPP 版 A9，也不是 Naxclow V720：

- **中文**：拼多多 A9 摄像头、PDD A9、A9 小摄像头、A9 监控摄像头、A9 摄像机、免厂商 App、不联网摄像头、局域网摄像头、旧手机改造、本地录像
- **型号 / 丝印**：`INO-A9-V2.8`、`INNO-IPC-48N-V2.5`、`Linklemo HWA9`、`LLM_` 热点（`LLM_00A9_…` / `LLM_Y0A9_…`）、App 包名 `com.xcthings.fchan`
- **协议 / 芯片**：`PPRPC`、`avsdk`、`XC Things` / `XCThings`、TCP + UDP `20190`、`BK7252N`（Beken）、MJPEG、G.711 A-law
- **English**：PDD A9 camera, cheap A9 WiFi camera, A9 mini camera, Linklemo camera, XCThings camera, PPRPC protocol, port 20190, LLM_ hotspot, BK7252N, local MJPEG stream, no cloud, offline camera, LAN only
- **同协议公开项目**：`Yeti47/cheap-shot`、`IvanFogel/ino-a9-local-bridge`、`zkiiito/A9`、`fusetim/insecurity-camera-tools`

## 📦 0. 产品外观（拼多多同款）

| 商品主图 | 拼多多商品页 |
|---|---|
| ![A9 摄像头外观](docs/images/a9-camera.jpg) | ![拼多多 A9 商品页](docs/images/pdd-listing.jpg) |

- 拼多多商品标题：**“A9摄像头高清WIFI可远程摄像头监控家用A9摄像机”**，页面显示大促价约 **¥11.78** 起（常被称作“PDD A9”“A9 小摄像头”）。
- 外观特征：黑色小圆筒机身 + 万向底座，顶部为镜头，机身侧面有 **`MODE`** 和 **`ON/OFF`** 两个实体按键（商品图里按键文字是倒置的，即图里那台是倒着拍的；以你手上实物为准）。
- 注意：拼多多上叫“A9”的摄像头不止一种方案，**外观长得像不代表一定是本方案适用的 PPRPC 版**，请以下面第 1 节的网络特征为准来最终确认。

---

## ✅ 1. 先确认：你的摄像头是不是这一款

满足下面任意 3 条以上，基本就是本方案对应的型号（PPRPC / 20190 这一支，和常见的 PPPP 版 A9 不是一回事）：

| 特征 | 本方案对应的 A9 |
|---|---|
| 开机后的 Wi-Fi 热点名 | `LLM_` 开头（例如 `LLM_Y0A9_1DE655`、社区里的 `LLM_00A9_0AC564`），默认密码常见 `12345678` |
| 摄像头地址 / 端口 | `192.168.9.252`，TCP + UDP `20190`；协议是 XC Things 的 `pprpc` / `avsdk`，不是 PPPP |
| 厂商 App | Linklemo / XCThings（包名 `com.xcthings.fchan`） |
| 型号 / PCB 丝印 | 社区已确认：`INO-A9-V2.8`（Linklemo）、`INNO-IPC-48N-V2.5`（Linklemo HWA9）；拼多多商品页只写“A9摄像头” |
| 芯片 / 画面 | Beken BK7252N，640×480 MJPEG 约 10fps，声音 8 kHz G.711 A-law |

**不是这一款**：热点名是 `FTYC…` / `DGOK…` / `PTZA…`（PPPP 协议），或者 `Nax_…`（Naxclow V720），或者摄像头能开 RTSP/ONVIF（iCam365 系）。文末有这几类的对应项目。

---

## 💡 2. 推荐方案（一句话版）

> **摄像头保持自带热点、永远不接外网；一台一直插电的旧手机连上这个热点，装「A9 控制台」App 当本地服务器（固定地址 `http://192.168.9.50:8080/`）；主手机连同一个热点，浏览器打开旧手机这个地址即可。**
>
> 💡 上面是**局域网内**方案，不需要电脑。如果你想在宿舍/校园网之外也能看（公网访问），**必须额外准备一台个人公网服务器**；出口要么用一台常开的电脑（方案 C），要么给旧手机插一张流量卡、用方案 D 去掉电脑。详见下文「🌐 方案 C」与「📶 方案 D」。

```
        ┌─────────────────────────────┐
        │  A9 摄像头（自带热点 AP）    │   192.168.9.252:20190
        │  640×480 MJPEG + A-law 音频  │   全程不接触外网
        └──────────────┬──────────────┘
                       │ Wi-Fi（摄像头只允许 1 个会话）
        ┌──────────────┴──────────────┐
        │  旧安卓手机 · 「A9 控制台」   │   192.168.9.50:8080
        │  PPRPC 客户端 + 音频缓冲      │   前台服务 + 常驻通知 + 熄屏保活
        │  HTTP 服务 + 网页界面         │   录像/照片都存在旧手机里
        └──────────────┬──────────────┘
                       │ 同一个热点
        ┌──────────────┴──────────────┐
        │ 主手机 / 平板 / 电脑 浏览器   │   http://192.168.9.50:8080/
        └─────────────────────────────┘
```

**为什么推荐这样做**

- 🔒 **摄像头零外网**：不注册账号、不连厂商云，数据不出局域网。
- 📵 **局域网内不需要电脑**：旧手机本身就是服务器，插着电一直开着就行（外网访问见方案 C；想连电脑都省掉看方案 D）。
- 👨‍👩‍👧‍👦 **多人/多设备能同时看**：摄像头一次只接受一个连接，所以让旧手机独占这个会话，再由旧手机把画面分发给所有浏览器。
- 🧰 **功能全**：直播、声音、夜间模式、拍照、录像（存旧手机，可下载回放）、时间校准。

---

## ✨ 3. 功能

| 功能 | 地址 / 方式 | 说明 |
|---|---|---|
| 网页控制台 | `http://旧手机IP:8080/` | 手机适配，可“添加到主屏幕”；带登录密码（默认 `12345678`，公网暴露前请改强口令） |
| 实时画面 | `/stream.mjpeg` | 640×480 MJPEG，约 10fps |
| 实时声音 | `/audio.pcm`（解码后 PCM16，8 kHz 单声道） | 来自摄像头麦克风 G.711 A-law |
| 拍快照 | `/api/shot` → `/snapshots/<名字>` | JPEG，存旧手机，并同步到 `Download/A9Console/` |
| 录像 | `/api/record?action=start\|stop` → `/rec/rec-*.mp4` | 停止录像后自动把 MJPG 转成 MP4（H.264），存旧手机 `Download/A9Console/`，页面可直接点下载 |
| 夜间模式 | `/api/night?mode=enabled\|disabled\|automatic` | 摄像头红外/彩转黑控制 |
| 摄像头时钟 | `/api/camtime`、`/api/time` | 摄像头掉电后时钟会回到 2018 年，一键校准 |
| 状态 | `/api/status` | 在线、帧率、码率、音频是否在线、本机地址等 |
| 多设备同时访问 | — | 旧手机 HTTP 服务多线程，来几个浏览器都行 |

---

## 📸 实际运行截图

![A9 控制台在旧手机上的实际画面](docs/images/a9-console-screenshot.png)

> 旧手机（小米 8 SE · LineageOS）上的真实运行画面：640×480、10.1 fps、约 17 KB/帧、声音在线；下方显示本页由旧手机「A9 控制台」提供（`http://192.168.9.50:8080/`）。

---

## 🗂️ 4. 仓库结构

```
pdd-a9-local-console/
├─ README.md                 ← 你正在看的文件
├─ DESIGN.md                 ← 整体设计思路（选型、协议、踩坑、改进方向）
├─ docs/
│  ├─ protocol-notes.md             ← PPRPC 协议要点整理（发现/认证/取流/控制指令）
│  ├─ PUBLIC-ACCESS-REVIEW.md       ← 公网访问方案评审（实测约束、方案对比、安全风险）
│  ├─ PUBLIC-ACCESS-DEPLOY.md       ← 公网访问通用部署手册（frp / SSH 隧道 / HTTPS 模板）
│  ├─ PUBLIC-ACCESS-IMPLEMENTED.md  ← 已上线实施记录（SSH 反向隧道 + Nginx 子路径，已脱敏）
│  ├─ MOBILE-DATA-TUNNEL.md         ← 去电脑方案设计稿（旧手机流量卡 + App 内嵌 SSH 隧道）
│  └─ images/
│     ├─ a9-camera.jpg       ← 产品主图
│     ├─ pdd-listing.jpg     ← 拼多多商品页截图
│     └─ a9-console-screenshot.png ← 旧手机 App 实际运行截图
├─ android/                  ← 「A9 控制台」安卓 App 源码（推荐）
│  ├─ AndroidManifest.xml
│  ├─ build.py               ← 不用 Gradle：aapt2 + javac + d8 + zipalign + apksigner
│  ├─ assets/page.html       ← 网页界面（打包进 APK）
│  ├─ res/                   ← 图标、主题、名称
│  └─ src/com/a9/console/
│     ├─ Pprpc.java          ← PPRPC 封包/加解密/发现/AV 解密重组
│     ├─ CameraClient.java   ← 摄像头会话（握手、心跳、断线重连、音频缓冲、录像）
│     ├─ PublicStore.java    ← 录像/快照写入公共目录 Download/A9Console（Android 10+ MediaStore）
│     ├─ Mp4Converter.java   ← 停止录像后把 MJPG 转成 MP4（MediaCodec + MediaMuxer）
│     ├─ WebServer.java      ← 8080 端口 HTTP 服务（登录鉴权 + 页面 + 接口）
│     ├─ A9Service.java      ← 前台服务、常驻通知、WakeLock / WiFiLock
│     ├─ MainActivity.java   ← 全屏 WebView 打开本机页面
│     └─ BootReceiver.java   ← 开机自启
├─ pc/                       ← 电脑 Python 版控制台（尝鲜/调试用）
│  ├─ console.py             ← 单文件 HTTP 控制台，功能与 App 相同
│  ├─ console.bat            ← 双击运行（先手动连摄像头热点）
│  └─ console_lan.bat        ← 双击运行（自动连摄像头热点）
└─ tools/                    ← 辅助脚本
   ├─ migrate.py             ← 通过 WifiSet(2602) 把摄像头从热点模式切到指定 Wi-Fi（配网；不推荐日常用）
   ├─ app_lan_check.py       ← 模拟“第二台设备”连热点访问旧手机控制台，自检用
   ├─ set_static_ip.py       ← 用 adb 帮旧手机填静态 IP（LineageOS 界面自动点）
   ├─ usb_gateway.py         ← 可选：电脑 8080 → adb forward 18080 → 手机 8080 的 TCP 网关（frp 方案的旧写法）
   └─ allow-8080.cmd         ← 可选：以管理员身份放行 Windows 防火墙 8080 入站
```

---

## 🚀 5. 快速开始

### 📱 方案 A：旧手机 + 「A9 控制台」App（推荐）

**准备**：A9 摄像头（**取出 SD 卡**，见第 6 节）、一台闲置安卓手机（Android 8.0 及以上，常插电）、主手机。

1. **让摄像头回到自带热点**：开机状态下按住摄像头 `MODE` 键约 15 秒，手机能搜到 `LLM_...` 热点即成功。
2. **旧手机连上摄像头热点**：WLAN 设置 → 连 `LLM_...`（密码看机身标签，常见 `12345678`）。
3. **旧手机设静态 IP**：同一 WLAN 详情 → IP 设置改“静态”：
   - IP：`192.168.9.50`，前缀长度 `24`（掩码 `255.255.255.0`）
   - 网关：`192.168.9.252`，DNS：`192.168.9.252`
4. **构建并安装 App**（需要 JDK 17、Android SDK build-tools 34、platform android-34）：
   ```bash
   set ANDROID_SDK=D:\Android\Sdk          # 改成你的 SDK 路径
   python android/build.py                  # 产出 android/build/a9-console.apk
   adb install -r android/build/a9-console.apk
   ```
   也可以直接用别人构建好的 APK 安装。首次打开请允许通知权限。
5. **旧手机保活**（系统设置里）：
   - 应用信息 → 电池 → 不限制 / 允许后台运行
   - 插着电使用，屏幕常亮或锁屏均可（App 持有唤醒锁和 Wi-Fi 锁）
   - 重启后会自动启动（BootReceiver）
6. **主手机看画面**：连同一个 `LLM_...` 热点，浏览器打开 `http://192.168.9.50:8080/`，输入访问密码（**默认 `12345678`**，暴露到公网前务必改 `WebServer.java` 的 `PASSWORD` 重新构建），菜单里“添加到主屏幕”就像一个 App。录像/快照自动保存到旧手机的 `Download/A9Console/`。

> App 工作时会弹一条常驻通知，内容就是访问地址（`http://192.168.9.50:8080/ · 画面在线`），地址忘了看通知即可。

### 💻 方案 B：电脑 Python 版（不装 App，临时用）

```bash
# 1. 下载 Python 依赖源码（console.py 用到了它的 PPRPC 基础库，已内置在协议实现里）
git clone https://github.com/IvanFogel/ino-a9-local-bridge vendor/ino-a9-local-bridge
cd pc
python console.py          # Windows 可直接双击 console.bat；需要自动连摄像头热点用 console_lan.bat
```

浏览器打开 `http://电脑IP:8080/`。电脑版适合调试；长期运行推荐方案 A（手机更省电、不用开电脑）。

### 🌐 方案 C：公网访问（进阶 · 需要电脑 + 个人服务器）

> ⚠️ **先说清楚门槛**：外网看画面**不是开箱即用**，必须额外有：
> 1. 🖥️ **一台常开电脑**（Windows 即可，USB 连着旧手机，负责 `adb forward` 并保持隧道）；
> 2. ☁️ **一台个人公网服务器**（有公网 IP、22 端口能 SSH；只做流量中转）。

为什么必须这两样：
- 摄像头只会发本地热点（PPRPC 20190），旧手机同一时刻只能连一个 Wi-Fi、没有 SIM 卡，自己上不了外网（若插流量卡并按方案 D 改造 App，可去掉电脑）；
- 校园网/宿舍网普遍有客户端隔离（实测设备之间互访超时），且没有公网 IP，别的设备进不来；
- 所以链路是：**摄像头 → 旧手机取流出网页 → USB/adb → 电脑 → 公网服务器 → 外网浏览器**。服务和画面还在手机上，电脑和服务器只是“数据线 + 中转站”。

**当前已落地的实现**（不使用 frp，服务器零新增常驻进程）：
- 电脑：`adb forward tcp:8080 tcp:8080` + Windows 自带 OpenSSH 反向隧道（`ssh -N -R 127.0.0.1:<TUNNEL_PORT>:127.0.0.1:8080 root@<服务器>`）；
- 服务器：Nginx 在已放行端口上把 `/a9/` 反代到 `127.0.0.1:<TUNNEL_PORT>`（`sub_filter` 逐条改页面里的根路径，MJPEG 关闭缓冲）；
- 完整配置、排障、安全注意见 [`docs/PUBLIC-ACCESS-IMPLEMENTED.md`](docs/PUBLIC-ACCESS-IMPLEMENTED.md)（已脱敏，含占位符约定）。

**替代方案对照**（都绕不开“电脑或手机能出网 + 一个公网入口”）：

| 方案 | 还需要什么 | 适合 |
|---|---|---|
| 🌐 **SSH 反向隧道 + Nginx 子路径**（已实现） | 电脑 + 服务器 22 端口；服务器已有 Nginx 站点 | 服务器端口不想多开、不想装新东西 |
| 🔁 **frp**（frps + frpc） | 电脑 + 服务器放行 7000 和映射端口 | 服务器端口可自由开放；见 [`docs/PUBLIC-ACCESS-DEPLOY.md`](docs/PUBLIC-ACCESS-DEPLOY.md) |
| 📶 **手机流量卡 + 手机跑隧道**（方案 D，设计稿） | 旧手机插一张有流量的 SIM 卡，App 内嵌 SSH 隧道走蜂窝数据，见 [`docs/MOBILE-DATA-TUNNEL.md`](docs/MOBILE-DATA-TUNNEL.md) | 不想长期开电脑（电脑零参与） |
| 🧭 **Tailscale / Cloudflare Tunnel** | 电脑 + 同一账号 / 域名 | 不想自己配隧道，接受第三方中转（国内可用性需自测） |

评审与实测数据、风险清单：[`docs/PUBLIC-ACCESS-REVIEW.md`](docs/PUBLIC-ACCESS-REVIEW.md)

⚠️ 公网暴露前必做：把默认口令 `12345678` 改掉（`WebServer.java` 的 `PASSWORD`）、尽量加 HTTPS（有域名用证书，纯 IP 只能明文）、不需要远程看时直接停隧道、不要把服务器 IP/密钥/口令写进仓库。

### 📶 方案 D：去掉电脑 · 旧手机流量卡 + App 内嵌反向隧道（设计稿，待实施）

> 不想让电脑一直开机？给旧手机插一张有流量的 SIM 卡，手机同时保持「Wi-Fi 连摄像头热点（取流）+ 蜂窝数据出网（隧道）」，在 A9 控制台 App 内嵌 SSH 隧道客户端，直接复用现有的服务器入口 `http://<SERVER_IP>:<PUBLIC_PORT>/a9/`。
>
> - 不改服务器（沿用 SSH `-R` + Nginx `/a9/`，无需新开端口、无需 frps）
> - 手机端需要改造：单向绑定蜂窝网络、JSch（mwiede 分支）远程端口转发、状态显示与重连
> - 代价：看画面时手机上行约 1.5–1.9 Mbit/s（**看 1 小时约 0.7–0.9 GB 流量**）
>
> 完整设计（选型对比、双网络绑定、状态机、改动清单、里程碑 M1–M3、验收清单、流量估算、风险与回退）：[`docs/MOBILE-DATA-TUNNEL.md`](docs/MOBILE-DATA-TUNNEL.md)

---

## ⚠️ 6. 实测数据与踩过的坑（重要）

以下都是在这套硬件上实测的，想复现或排障请先看。

**实测性能（拔掉 SD 卡、摄像头自带热点/AP 模式）**

- 视频：640×480 MJPEG，30 秒 300 帧，平均 **9.99 fps**；帧间隔中位数 96 ms，95 分位 167 ms，最大 190 ms，**0 次卡顿**；码率约 1.5–1.9 Mbit/s。
- 音频：8 kHz G.711 A-law 单声道，原始码率约 64 kbit/s。
- 录像：录 3 秒约 653 KB（MJPG）。
- App 体积：dex 约 53 KB、内置页约 17 KB。

**问题清单（全部踩过，按影响从大到小）**

1. **路由模式会卡到只剩几帧 —— 所以千万别关热点模式**：把摄像头从自带热点切到“连路由器/连旧手机热点”（路由模式 / STA 模式）后，实测画面只有 **0.1–1.6 fps**，每 **7–11 秒**停顿一次（停顿时 ping 仍通、控制指令也秒回）。手机亮屏/熄屏、关音频、改心跳间隔都试过，**无改善**。所以本方案让摄像头**一直待在自带热点（AP）模式**；万一被切过去了：按住摄像头 `MODE` 键约 15 秒即可切回热点模式。配网命令 `WifiSet(2602)` 我们留在了 `tools/migrate.py`，但不推荐日常使用。
2. **插着 SD 卡也会卡**：约 4.7 fps，每 5–7 秒出现一次约 5.8 秒的整段停顿；**拔掉 SD 卡后稳定 10 fps、零卡顿**。录像改存旧手机。
3. **摄像头一次只允许一个会话**，断开后约 8 秒冷却，期间新连接被直接关闭。所以不能让主手机直连摄像头：由旧手机独占会话，其他设备访问旧手机。
4. **Android 把“没网的热点”标记为永不自动加入**：旧手机一旦掉线（见下一条），系统把 `LLM_...` 记成 `NETWORK_SELECTION_DISABLED_NO_INTERNET_PERMANENT`，**不会自己重连回来**（虽然 App 每 2 秒重试，但系统不让连）。
   - 恢复：在旧手机 WLAN 列表里手动点一下 `LLM_...`；或用 adb：`adb shell cmd wifi connect-network LLM_Y0A9_1DE655 wpa2 12345678`。
5. **第二台设备同时连摄像头热点时，旧手机 Wi-Fi 曾被系统关掉一瞬间**：日志是 `wpa_supplicant: CTRL-EVENT-DISCONNECTED ... locally_generated=1`，之后因第 4 条不自动回来。日常用的时候如果发现旧手机掉线，手动点一下热点即可；原因尚未完全定位（疑似旧手机驱动/省电策略或摄像头 AP 行为）。
6. **摄像头时钟掉电回到 2018 年**：默认 2018-01-01，网页里点一次“校准时间”即可（固件接受毫秒时间戳 `f3`）。
7. **改夜间模式/校准时钟可能让摄像头断开重连**：App 会等 45 秒帧超时后自动重连，属正常现象；重连期间画面会黑几秒。
8. **安卓无外网 Wi-Fi 下 socket 报 `ENETUNREACH`**：普通 socket 在无互联网的 Wi-Fi 上发不出包，App 已把 UDP/TCP socket 用 `Network.bindSocket` 绑定到摄像头所在的 Wi-Fi 网络。
9. **`VideoPlay` 前必须先应答两个心跳**：连上后摄像头会主动发两次 `ConnHB(107)` 请求，没应答它就不会开始出画面（表现为 `camera did not answer command 2610`）。
10. **摄像头忽略 QoS 设置**：`2612` 指令传 5–30 都试过，码率/帧率不变。
11. **没有云台（PTZ）、没有对讲**：这个型号摄像头只能看和听，不能转方向；声音是 8 kHz 单声道 A-law，够听清但音质一般。

---

## 🧭 7. 同类 GitHub 项目对比

本仓库的协议实现参考了以下公开研究；**如果只需要命令行或 Home Assistant，可以直接用它们**：

| 项目 | 语言/形态 | 能做什么 | 和本方案的区别 |
|---|---|---|---|
| [Yeti47/cheap-shot](https://github.com/Yeti47/cheap-shot) | Go，Docker | 本地取流桥，另有 `wifi-config` 配网命令、`night-mode`、`derive` | 需要 Linux + v4l2loopback；没有手机端网页控制台/录像 |
| [IvanFogel/ino-a9-local-bridge](https://github.com/IvanFogel/ino-a9-local-bridge) | Python，Home Assistant 插件+集成 | 本地 MJPEG/G.711，RTSP，HA 实体；配网文档需 Frida + Linklemo | 需要常开的 HA；作者已停止维护；本仓库 `pc/console.py` 复用了它的 Python 协议库 |
| `zkiiito/A9`（Home Assistant 论坛帖发布） | Python | 本地 `/stream.mjpg`、`/snapshot.jpg` | 纯取流，无控制/录像界面 |
| [fusetim/insecurity-camera-tools](https://github.com/fusetim/insecurity-camera-tools) | Python | 固件去 CRC、RPC 包解密、密钥生成 | 逆向工具，不是可用客户端 |
| [daniel-dona/beken7252-opencam](https://github.com/daniel-dona/beken7252-opencam) | 开源固件 | 给 BK7252 刷 RT-Thread 开源固件 | 需要拆机烧录，风险高，本方案不涉及 |

**名字里也有 A9、但协议不同不能混用**：PPPP 系（[devbis/pppp_camera](https://github.com/devbis/pppp_camera)、[DavidVentura/cam-reverse](https://github.com/DavidVentura/cam-reverse)）；Naxclow V720 系（[intx82/a9-v720](https://github.com/intx82/a9-v720)、[dbuezas/a9-camera-ha-add-on](https://github.com/dbuezas/a9-camera-ha-add-on)）。

---

## 🛡️ 8. 安全与免责声明

- 本方案的 HTTP 页面带**登录口令**（App 默认演示口令 `12345678`，在 `android/src/com/a9/console/WebServer.java` 的 `PASSWORD` 修改后重新构建）。公网暴露前**必须**改强口令并加 HTTPS；不要把默认口令当成安全措施。
- 如果做了公网访问（方案 C）：入口暴露在互联网上，请自行承担安全责任——建议按需开启隧道（不用时停掉）、使用强口令、配置 HTTPS，并妥善保管服务器密钥（绝不提交到仓库）。
- 本项目仅用于**你自己拥有的设备**，不得用于偷拍、侵犯他人隐私或其他违法用途。
- 协议知识来自公开逆向研究；修改摄像头设置（夜间模式、时钟、配网）有小概率导致会话断开，App 会自动重连。
- 本项目与任何摄像头厂商无关，不提供、不讨论固件。

## 🙏 9. 致谢与许可

协议资料与思路参考了 [Yeti47/cheap-shot](https://github.com/Yeti47/cheap-shot)、[IvanFogel/ino-a9-local-bridge](https://github.com/IvanFogel/ino-a9-local-bridge)、[fusetim/insecurity-camera-tools](https://github.com/fusetim/insecurity-camera-tools) 的公开文档与代码。

本项目以 MIT 许可证发布，详见 [LICENSE](LICENSE)。
