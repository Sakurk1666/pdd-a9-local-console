# A9 摄像头 · 去电脑方案：旧手机流量卡 + App 内嵌反向隧道

> 文档版本：**v1.0（设计评审稿）** · 2026-12-28
> 状态：**待实施**（本文是设计/实施规范，尚未落到代码；现网仍是「电脑 + SSH 反向隧道」方案）
> 适用项目：`pdd-a9-local-console`（A9 控制台）
> 关联文档：[`README.md`](../README.md) · [`PUBLIC-ACCESS-REVIEW.md`](PUBLIC-ACCESS-REVIEW.md) · [`PUBLIC-ACCESS-IMPLEMENTED.md`](PUBLIC-ACCESS-IMPLEMENTED.md)

> **占位符约定**（本文已脱敏，不写真实服务器 IP、端口、域名、密钥、口令）
> `<SERVER_IP>` 公网服务器地址；`<PUBLIC_PORT>` 已有站点的对外端口；`<TUNNEL_PORT>` 服务器本机隧道端口（建议 `18081`，仅监听 `127.0.0.1`）；`<SSH_KEY>` 隧道专用私钥路径；`<SSH_USER>` SSH 登录用户；`<SITE_CONF>` 站点 Nginx 配置。
> 密钥、口令、真实地址一律不入库。

---

## 1. 结论摘要（TL;DR）

**用一张有流量的 SIM 卡替代“USB 数据线 + 常开电脑”这一段**：旧手机同时保持 Wi-Fi 连摄像头热点（取流）和蜂窝数据（出网），在 A9 控制台 App 内嵌一个反向隧道客户端，主动连上现有公网服务器；服务器端 **完全沿用现状**（OpenSSH `-R` + Nginx `/a9/` 反代），**不需要新开端口，不需要新装服务端软件**。

```
外网浏览器
  │ http://<SERVER_IP>:<PUBLIC_PORT>/a9/
  ▼
Nginx（已有站点）──► 127.0.0.1:<TUNNEL_PORT>
                          ▲
                          │ SSH 反向隧道（TCP 22，手机主动出站）
                          │
旧手机（单机，无电脑、无 USB）
  ├─ Wi-Fi（绑摄像头网络 192.168.9.50）──► A9 摄像头 192.168.9.252:20190
  ├─ 蜂窝数据（绑移动网络，rmnet/ccmni）──► 公网服务器
  └─ App：PPRPC 客户端 + 8080 Web 服务 + 内嵌 SSH 隧道
```

- ✅ 去掉电脑：不用开机、不用插 USB、不怕 `adb forward` 失效
- ✅ 复用现有服务器配置：入口、路径、Nginx、SSH 端口都不变
- ⚠️ 前提：旧手机能插卡且有可用的移动数据；看画面时**手机流量是上行**（约 0.7–0.9 GB/小时，第 7 节）
- ⚠️ 本文档不包含真实密钥/口令；实施前需按第 13 节确认 3 项信息

---

## 2. 目标与非目标

**目标**

1. 外网（手机流量/任意网络）通过现有地址 `http://<SERVER_IP>:<PUBLIC_PORT>/a9/` 打开控制台、看实时画面。
2. 旧手机是唯一数据源与服务器，**不再依赖电脑、USB 线或校园网**。
3. 保持“摄像头永不连外网、画面不出本机隧道”的原有边界。

**非目标**

- 不改造摄像头固件、不做配网（摄像头仍保持自带热点 AP 模式，原因见第 3 节）。
- 不替换公网服务器，不改 Nginx 子路径方案，不引入 frps（备选见 5.2）。
- 不做多用户/多租户；访问认证仍沿用 A9 控制台登录口令。

---

## 3. 现状约束（实测依据）

| 约束 | 实测/已知 | 对方案的影响 |
|---|---|---|
| 手机型号/系统 | 旧手机 MI 8 SE，LineageOS Android 16（API 36），应用 `targetSdk 34`、`minSdk 26` | 可直接用 `Network`/`ConnectivityManager` 等 API 21+ 能力 |
| 当前蜂窝状态 | 无 SIM：`settings get global mobile_data = 0`，无 `rmnet/ccmni` 接口，电话状态 `OUT_OF_SERVICE` | **必须插一张可用流量卡**；无卡时隧道模块应显示不可用并保持局域网可用 |
| Wi-Fi 与蜂窝能否共存 | Android 原生支持 Wi-Fi STA 与蜂窝数据同时附着；问题只在“默认路由给谁” | 不能依赖系统默认网络：**摄像头 socket 绑 Wi-Fi 网络、隧道 socket 绑蜂窝网络**（现有 App 已对摄像头 socket 做过 `Network.bindSocket`，见 `CameraClient.java`、`Pprpc.java`） |
| 单 Wi-Fi 限制 | 旧手机同一时刻只能连一个 Wi-Fi；连着摄像头热点就没有 Wi-Fi 外网 | 外网出口只能走蜂窝（或电脑 USB），不能走第二个 Wi-Fi |
| 摄像头模式 | 摄像头连路由（STA 模式）实测 0.1–1.6 fps、7–11 秒停顿；AP 热点模式 10 fps | 保持摄像头热点 + 手机 Wi-Fi 取流不变 |
| 摄像头会话 | 一次只允许 1 个会话，断开后约 8 秒冷却 | 仍由手机独占会话并分发给浏览器 |
| 现有公网入口 | 已上线：Nginx `/a9/` → 隧道端口 → 手机 8080（见 `PUBLIC-ACCESS-IMPLEMENTED.md`） | 服务器侧零改动即可复用 |
| 校园网隔离 | 校园网内设备互访超时 | 与手机流量方案无关（手机直接走蜂窝出公网） |

---

## 4. 总体架构与数据流

### 4.1 组件与职责

| 组件 | 位置 | 职责 |
|---|---|---|
| A9 摄像头 | 192.168.9.252:20190 | 热点 AP，提供 PPRPC / MJPEG / G.711 A-law |
| 摄像头网络通道 | 旧手机 `wlan0` | 连 `LLM_Y0A9_1DE655`，静态 IP `192.168.9.50/24`；App 将摄像头 TCP/UDP socket 绑定到该 Wi-Fi `Network` |
| **蜂窝网络通道（新增）** | 旧手机 `rmnet*`/`ccmni*` | 用 `ConnectivityManager.requestNetwork(TRANSPORT_CELLULAR)` 申请一个可用蜂窝网络，**只给隧道连接使用** |
| **隧道管理器（新增）** | App 进程内 | 维护 SSH 反向隧道：`127.0.0.1:<TUNNEL_PORT>`（服务器）→ `127.0.0.1:8080`（手机） |
| A9 控制台 Web | 手机 `0.0.0.0:8080` | 既有功能（登录、页面、MJPEG、音频、录像） |
| 公网服务器 | — | 仅做入口：Nginx `/a9/` 反代 + `sshd` 接受反向隧道（与现状相同） |
| 外网浏览器 | 任意网络 | 访问 `http://<SERVER_IP>:<PUBLIC_PORT>/a9/` |

### 4.2 数据面

```
外网浏览器 ──HTTP──► Nginx (:PUBLIC_PORT, /a9/) ──► 127.0.0.1:<TUNNEL_PORT>
                                                          ▲
                        SSH 反向转发（tcpip-forward：服务器本机端口 → 手机 8080）
                                                          │
手机 127.0.0.1:8080 (WebServer) ◄── 手机进程内 ──► PPRPC/摄像头 socket（绑 Wi-Fi 网络）
       │
       └─ 出站 SSH 连接（绑蜂窝网络）──► <SERVER_IP>:22
```

**为什么需要两条网络“总线”**：手机连着的 Wi-Fi 没有互联网，系统默认路由并不可靠（不同 ROM 的“无网络 Wi-Fi 自动切移动数据”策略不同）。本方案不依赖默认网络：
- 摄像头连接：`Network.bindSocket(socket)` 绑 Wi-Fi 网络（既有实现，复用）；
- 隧道连接：`ConnectivityManager.requestNetwork(...)` 拿到蜂窝 `Network`，通过 `Network.getSocketFactory()` 创建 socket（强制走蜂窝）；
- 其余 HTTP 服务监听 `0.0.0.0:8080` 是本地监听，不涉及出网。

---

## 5. 手机端改造设计

### 5.1 隧道客户端选型

| 方案 | 做法 | 蜂窝绑定 | 依赖/体积 | 结论 |
|---|---|---|---|---|
| **A. App 内嵌 JSch（推荐）** | `com.github.mwiede:jsch`（维护分支，支持 ed25519 / rsa-sha2 / Java 8）在 App 进程内建立 SSH 会话并做 `-R` 远程端口转发 | 原生可控：`Session.setSocketFactory` 返回蜂窝 `Network.getSocketFactory().createSocket(...)` | jar 约 0.4 MB，进 dex | ✅ 无 root、无 Termux、可做状态/自动重连/密钥加密 |
| B. Termux + OpenSSH（仅 M1 验证） | Termux 里 `ssh -N -R 127.0.0.1:<TUNNEL_PORT>:127.0.0.1:8080 -i <SSH_KEY> ...` | 取决于系统默认网络是否为蜂窝；不可靠 | 需装 Termux/插件 | 只用于手动验证链路与流量，不做交付 |
| C. frpc 二进制 | 打包 frpc arm64，连接 frps | 子进程无法 `bindSocket`，强依赖默认网络；且服务器 7000 端口未放行 | 2–10 MB，需改云安全组 | ❌ 不推荐 |
| D. USB 反向共享（gnirehtet） | 手机经 USB 借电脑网络 | 需要电脑 | — | ❌ 与“去电脑”目标矛盾 |

> **JSch 版本提醒**：经典 `com.jcraft:jsch:0.1.55` 不支持 ed25519 密钥、对 OpenSSH 8.8+ 的 `rsa-sha2-*` / 禁用 `ssh-rsa` 兼容性差。必须用维护分支 `com.github.mwiede:jsch`（0.2.x）。如果现网 `<SSH_KEY>` 是 ed25519，可继续用它，或为手机单独生成一把 ed25519/ECDSA 专用密钥（推荐，见 6.2）。

### 5.2 隧道管理器（新增 `TunnelManager.java`）

**状态机**

```
IDLE ──(启用隧道且存在可用蜂窝)──► CONNECTING ──成功──► ONLINE
 ▲                                     │ 失败/超时                │
 │                                   ▼                          │ 断开/心跳超时/网络切换
 └──(用户关闭/无蜂窝)── RETRY ◄────────┴──────────────────────────┘
                         (指数退避 5s→10s→30s→60s，封顶 60s)
```

**核心逻辑（伪代码）**

```java
// 1) 申请蜂窝网络（不要用默认网络）
NetworkRequest req = new NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    .build();
cm.requestNetwork(req, new ConnectivityManager.NetworkCallback() {
    onAvailable(Network n)   { cellNetwork = n; tunnel.restart(); }
    onLost(Network n)        { if (n.equals(cellNetwork)) { cellNetwork = null; tunnel.stop(); } }
});

// 2) JSch 会话：出站 socket 用蜂窝网络工厂
Session s = new JSch().getSession(user, serverHost, 22);
s.setConfig("StrictHostKeyChecking", "yes");       // 配合 setKnownHosts 固定服务器指纹
s.setIdentity(keyPathInAppPrivateDir);              // 私钥只存 App 私有目录，不入 APK/assets
s.setSocketFactory(new SocketFactory() {            // com.jcraft.jsch.SocketFactory
    public Socket createSocket(String host, int port) throws IOException {
        return cellNetwork.getSocketFactory().createSocket(host, port);  // 关键：强制走蜂窝
    }
    public InputStream getInputStream(Socket so) throws IOException { return so.getInputStream(); }
    public OutputStream getOutputStream(Socket so) throws IOException { return so.getOutputStream(); }
});
s.setServerAliveInterval(15000);                    // 心跳
s.setServerAliveCountMax(3);
s.setPortForwardingR("127.0.0.1", TUNNEL_PORT, "127.0.0.1", 8080);  // 服务器回环端口→手机 8080
s.connect(15000);
```

- 必须 `setPortForwardingR("127.0.0.1", ...)` 明确只绑服务器回环地址，不暴露到公网（与现状 `-R 127.0.0.1:18081:127.0.0.1:8080` 等价）。
- 断线检测：`session.isConnected()` + 心跳；失败后按退避重连并保留最后错误原因。
- 网络切换：`NetworkCallback` 变化时重建会话；Wi-Fi 掉线（摄像头热点）**不影响**隧道，隧道状态与摄像头在线状态分开显示。
- 线程：JSch 阻塞调用放到独立后台线程；不要占用 WebServer 线程。

### 5.3 配置与密钥管理

- 配置项（服务器地址、端口、`<SSH_USER>`、`<TUNNEL_PORT>`、是否启用隧道）通过 App 本地设置页填写，存 `SharedPreferences`；**不写入 APK 默认值，不进入仓库**。
- 私钥：用户在设置页粘贴/导入一次，写入 App 私有目录（`filesDir/tunnel_key`，`MODE_PRIVATE`）；可选再用 Android Keystore 的 AES-GCM 包裹。
- 服务器主机密钥：首次配置时把 `known_hosts` 指纹写入 App 私有文件（或设置页粘贴指纹），开启 `StrictHostKeyChecking=yes`，避免中间人。
- 页面/状态接口：`/api/status` 增加 `"tunnel":"online|connecting|retry|no_cell|off|error"` 字段，并在控制台页状态栏显示一句“公网隧道：已连接/未启用”；不暴露密钥、服务器地址等敏感配置到页面。

### 5.4 保活与前台服务

- 复用现有 `A9Service`（前台服务、常驻通知、`WakeLock`、`WiFiLock`）；把隧道线程纳入同一个服务生命周期，通知文案增加隧道状态即可，避免 Android 14+ 多前台服务类型限制。
- App 关闭/开机自启后按“上次是否启用隧道”自动恢复（`BootReceiver` 已存在）。
- 电池优化不限制（沿用 README 的保活步骤）；移动数据自动保持连接（Android 开发者选项“移动数据始终活跃”可选，非必需）。

### 5.5 改动文件清单（预估）

| 文件 | 改动 |
|---|---|
| `android/src/com/a9/console/TunnelManager.java` | 新增：蜂窝网络申请、JSch 会话、状态机、重连、状态回调 |
| `android/src/com/a9/console/WebServer.java` | `/api/status` 增加 `tunnel` 字段；如需设置页可加本地鉴权的 `/api/tunnel`（仅本机/WebView 用，谨慎） |
| `android/src/com/a9/console/A9Service.java` | 启动/停止隧道管理器，通知栏展示状态 |
| `android/assets/page.html` | 状态栏显示“公网隧道：…”（可选）；设置弹层（可选） |
| `android/AndroidManifest.xml` | `INTERNET`/`ACCESS_NETWORK_STATE` 已有；如需新前台服务则声明类型（优先不做） |
| `android/build.py` | 引入 JSch（mwiede）jar 参与 `javac` classpath 与 dex 合并；保持单 dex |
| `docs/`、`README.md` | 本文档与索引、实施后更新 `PUBLIC-ACCESS-IMPLEMENTED.md` |

> 200 KB 以内的 JSch 一般不会触发 64K 方法数限制；`build.py` 目前只合并一个 `classes.dex`，若库变成多 dex 需开启 `--multi-dex` 并合并全部 dex（实施时验证）。

---

## 6. 服务器端配置

### 6.1 Nginx（无改动）

沿用现已上线的配置：`location ^~ /a9/` → `proxy_pass http://127.0.0.1:<TUNNEL_PORT>/;`、`proxy_buffering off;`、`sub_filter` 逐条改路径、`proxy_redirect / /a9/;`（详见 `PUBLIC-ACCESS-IMPLEMENTED.md` 4.3 节）。手机隧道连上后 `127.0.0.1:<TUNNEL_PORT>` 自然可访问，外网入口不变。

### 6.2 sshd（无强制改动，建议做最小加固）

- 保持 `GatewayPorts no`（默认）或显式写 `GatewayPorts no`：强制 `-R` 端口只能绑回环，防止误绑到公网。
- 为手机隧道单独生成一对密钥（**不要复用电脑的密钥**，便于单独吊销）：
  ```bash
  ssh-keygen -t ed25519 -f <SSH_KEY> -N "" -C "a9-phone-tunnel"
  ```
- 在服务器 `/root/.ssh/authorized_keys` 为该公钥加限制（OpenSSH 7.5+ 支持 `permitlisten`）：
  ```
  restrict,port-forwarding,permitlisten="127.0.0.1:18081" ssh-ed25519 AAAA... a9-phone-tunnel
  ```
  说明：`restrict` 关闭 shell/pty/agent/X11 转发等，只允许端口转发；`permitlisten` 限定只能申请监听 `127.0.0.1:18081`。**实施时先备份 `authorized_keys` 并在测试会话中验证**，避免锁死电脑现有隧道（电脑密钥不要改成 restrict，或同步改好测试）。
- `sshd` 不新增监听端口；服务器安全组、面板防火墙都不用动。
- 可选但推荐：只允许 `<SSH_USER>` 从 `Match` 心跳保活，`ClientAliveInterval 30`。

### 6.3 若将来改用 frp（备选，不推荐）

frps 的 `proxy_bind_addr = "127.0.0.1"` 可让代理端口只绑本机、Nginx 不变；但需要在服务器放行 `bindPort`（如 7000）且手机端 frpc 无法 `bindSocket` 蜂窝（只能依赖默认网络），当前环境还要改云安全组。**除非后续要接多台手机/多路摄像头，否则不引入。**

---

## 7. 流量、电量与性能估算（需在 M3 实测修正）

| 项目 | 估算 | 说明 |
|---|---|---|
| 实时视频上行 | 约 1.5–1.9 Mbit/s（0.19–0.24 MB/s） | 手机→服务器方向；看 1 小时约 **0.7–0.9 GB** |
| 音频 | 64 kbit/s ≈ 29 MB/小时 | G.711 A-law |
| 隧道开销 | 约 5–10% | SSH 封装；MJPEG 帧大，效率较高 |
| 无人观看时 | 仅心跳/状态轮询，几 MB/天量级 | 浏览器断开后 MJPEG 连接关闭，不产生视频流量 |
| 手机电量 | 需常插电 | Wi-Fi + 蜂窝 + 屏幕/唤醒锁同时运行，电池老化需注意 |
| 端到端延迟 | 比局域网多约 50–150 ms | 多一跳 手机→公网→服务器→浏览器；监控够用 |

> 流量卡选型建议：优先选**上行稳定、不限速**的卡；按“每次看多久”评估月流量（每天看 2 小时 ≈ 45–55 GB/月）。画面分辨率/帧率由摄像头决定，`QoS 2612` 指令实测无效，无法在协议层降码率（可在页面层做帧抽样优化，属后续项）。

---

## 8. 实施步骤（里程碑）

### M1 · 可行性验证（半天，不改代码）

1. 给旧手机插入可用流量卡，开启移动数据，确认 `adb shell ip -o -4 addr` 出现蜂窝接口 IP、`dumpsys connectivity` 默认网络可上网（临时关 Wi-Fi 测试一下）。
2. 重新连上摄像头热点（`LLM_Y0A9_1DE655`，192.168.9.50），确认摄像头在线。
3. 安装 Termux（或临时用 USB 转发等价验证），导入专用 `<SSH_KEY>`，执行：
   ```bash
   ssh -N -R 127.0.0.1:<TUNNEL_PORT>:127.0.0.1:8080 -i <SSH_KEY> \
       -o IdentitiesOnly=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=3 \
       -o ExitOnForwardFailure=yes -o StrictHostKeyChecking=yes <SSH_USER>@<SERVER_IP>
   ```
   - 注意：Termux 的 ssh 默认走系统默认网络；若系统默认仍是摄像头 Wi-Fi，会连不出去 → 这正说明**最终必须做 5.1/5.2 的 App 内进程绑定**，Termux 仅当作链路验证。
4. 外网访问 `http://<SERVER_IP>:<PUBLIC_PORT>/a9/`，登录后确认画面/音频/录像正常。
5. 断开电脑与 USB，重复第 4 步，确认外网仍正常（这是“去电脑”的关键验收）。

### M2 · App 内嵌隧道

1. `build.py` 引入 JSch（mwiede 0.2.x）并验证编译、安装、启动正常。
2. 实现 `TunnelManager`（5.2）、设置页/配置存储、私钥导入、known_hosts 固定。
3. `A9Service` 启停与通知状态；`/api/status` 返回 `tunnel`。
4. 现场验证：开隧道、摄像头掉线不影响隧道、移动数据断/恢复自动重连、Wi-Fi 重连摄像头不影响隧道。

### M3 · 压测与交付

- 连续运行 72 小时，记录重连次数、内存/电量、流量消耗；模拟移动网络切换（飞行模式开关）后的恢复时间。
- 完整执行第 9 节验收清单；更新 `PUBLIC-ACCESS-IMPLEMENTED.md` 或新增实施记录。
- 文档同步：README、本文档状态改为“已实施”，补实测数据。

---

## 9. 验收清单

- [ ] 旧手机插卡、移动数据开启，Wi-Fi 连 `LLM_Y0A9_1DE655`（`cmd wifi status` 显示 connected），`wlan0` 为 `192.168.9.50/24`
- [ ] `ip -o -4 addr` 同时存在 `wlan0` 与蜂窝接口地址
- [ ] App 内隧道状态显示 online；`/api/status` 的 `tunnel=online`、`connected=true`
- [ ] 电脑关机、USB 拔掉、校园网断开后，外网通过 `http://<SERVER_IP>:<PUBLIC_PORT>/a9/` 能登录并看到实时画面（10 fps 左右、有声）
- [ ] 服务器上 `ss -ltnp | grep <TUNNEL_PORT>` 只监听 `127.0.0.1`（不是 `0.0.0.0`）
- [ ] 手机开飞行模式 10 秒再关：隧道在 60 秒内自动恢复（或按退避策略），无需人工操作
- [ ] 关闭移动数据：隧道标记 no_cell/retry，不影响局域网 `http://192.168.9.50:8080` 访问
- [ ] 连续 1 小时观看，核对流量消耗在估算范围（0.7–0.9 GB）内
- [ ] 未登录访问 `/a9/api/status` 返回 401；错误口令不能进入
- [ ] 仓库内无真实服务器地址/密钥/口令（`git grep` 自查）

---

## 10. 故障排查

| 现象 | 可能原因 | 排查/处理 |
|---|---|---|
| App 显示 `no_cell` | 未插卡 / 未开移动数据 / 卡无流量 | `adb shell ip -o -4 addr`、`settings get global mobile_data`；确认 SIM 卡有上网套餐 |
| 状态卡在 `connecting` 或报 `Algorithm negotiation fail` / `Auth fail` | JSch 版本旧；密钥类型不支持（ed25519）；known_hosts 不匹配；服务器不允许端口转发 | 确认使用 mwiede JSch 0.2.x；检查 `<SSH_KEY>` 公钥已写入 `authorized_keys` 且无 `permitlisten` 冲突；用 Termux `ssh -v` 对照 |
| 隧道 online 但外网 502 | 手机 8080 无响应（App 被杀/摄像头掉线不影响 8080）；Nginx 指向错端口；`permitlisten` 端口与 Nginx 不一致 | 手机本地 `curl http://127.0.0.1:8080/login`；服务器 `ss -ltn | grep <TUNNEL_PORT>`；对照 Nginx 配置 |
| 外网能开页面但画面不动 | 摄像头掉线/热点断开；App 摄像头线程未重连 | 手机 Wi-Fi 是否连 `LLM_...`；App 重启；检查 `/api/status connected` |
| 隧道频繁断开 | 移动信号弱；手机省电杀进程；屏幕/网络策略 | 关闭电池优化；查看 App 日志中的重连原因；尝试固定 4G/5G 网络模式 |
| 连上后手机发热/流量暴涨 | 浏览器页面保持 MJPEG 长连接；多标签同时打开 | 关闭多余标签；不观看时停隧道或关移动数据；检查流量统计 |
| 公网访问打通但手机自己不能上网 | 属正常：蜂窝接口仅被隧道使用；不影响短信/上网需求（若需要上网，可在系统设置里走默认网络） | — |

---

## 11. 安全与合规

1. **公网入口不变**：仍是 HTTP 明文（纯 IP 无证书）+ 控制台口令。公开暴露前必须改强口令（`WebServer.java` 的 `PASSWORD`）、有域名时上 HTTPS；不用时停隧道最省心。
2. **密钥隔离**：手机隧道用独立密钥并加 `restrict,permitlisten`；私钥存 App 私有目录，绝不进 APK、不进仓库、不做日志输出。
3. **服务器本机绑定**：`-R` 监听 `127.0.0.1`，`GatewayPorts no`；不要在路由器/云安全组把 `<TUNNEL_PORT>` 对外开放。
4. **仅用于自有设备**；不得用于偷拍或侵犯他人隐私；画面/录像涉及个人隐私，不公开分享链接。
5. **自启动与后台**：仅隧道连接出站，不改变摄像头始终不接外网、不注册厂商云的边界。

---

## 12. 风险与回退

| 风险 | 缓解 | 回退 |
|---|---|---|
| 旧手机 SIM 卡槽损坏/不支持该卡/无流量 | M1 先验证；提前准备电脑路径保留 | 回到现网「电脑 + SSH 隧道」 |
| 运营商限速/断网导致画面卡 | 优先选上行稳定的卡；监控隧道状态并告警 | 停隧道，用电脑通道 |
| JSch/Android 兼容性问题 | M1 先用 Termux 验证链路；M2 固定 JSch 版本；代码内可开关 | 关闭 App 隧道功能（不影响本地 8080） |
| 手机电池鼓包/长期插电 | 定期检查；必要时移除电池改供电（需硬件能力，自行评估） | 更换旧手机/回到电脑通道 |
| 服务器 sshd 改动锁死现有隧道 | 改 `authorized_keys` 前备份、单独会话验证、保留 root 面板 | 恢复备份文件 |

**回退操作**：App 设置里关掉“公网隧道”即可；电脑侧隧道与 Nginx 配置原样保留，随时可以重新启用。

---

## 13. 待确认事项（实施前）

| 项 | 说明 | 状态 |
|---|---|---|
| 旧手机 SIM 卡槽与可用流量卡 | 是否已有卡、是否需要新办、月流量预算（建议 ≥ 60 GB 或按观看时长） | 待确认 |
| 隧道网络条件 | 手机 4G/5G 下到 `<SERVER_IP>` 的 22 端口是否可达（校园卡一般可达；部分运营商可能限制出站 22） | 待确认 |
| 密钥/账号 | 是否沿用 `<SSH_USER>`；是否为手机单独建受限公钥（推荐） | 待确认 |
| 访问入口与域名 | 是否已有域名可用 HTTPS；没有则维持现状 HTTP 纯 IP | 待确认 |

---

## 14. 迭代记录

| 版本 | 日期 | 变更 |
|---|---|---|
| v1.0 | 2026-12-28 | 初稿：明确“手机流量卡 + App 内嵌 SSH 反向隧道”方案，复用现有服务器/ Nginx；补充选型、状态机、双网络绑定、流量估算、验收与回退 |

> 后续每次实施进展请在此表追加一行，并同步更新 README 的“公网访问”一节。
