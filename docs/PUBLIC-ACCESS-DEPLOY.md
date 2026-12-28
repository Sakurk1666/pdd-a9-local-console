# A9 摄像头公网访问 · 部署实施文档

> 给执行人：照本文档可以独立完成部署与验收。文中 `<尖括号>` 是待填占位符，不要把真实密码/密钥写回仓库。
> 相关文档：`docs/PUBLIC-ACCESS-REVIEW.md`（方案评审与实测结论）、`docs/MOBILE-DATA-TUNNEL.md`（去电脑方案·手机流量卡 + App 内嵌隧道设计稿）、`docs/protocol-notes.md`（A9 协议）、`README.md`。

---

## 1. 目标与前提（先读）

目标：在**外网**（手机流量或任意网络）用浏览器打开一个公网地址，看到 A9 摄像头实时画面并可用控制台功能（拍照、云台、录像、下载 MP4）。访问带口令登录。

已确认的客观约束（均已实测，不要重复踩坑）：

1. **摄像头不能直接对公网提供服务**：它是热点 AP（`LLM_Y0A9_1DE655`，IP `192.168.9.252`），只支持本地 PPRPC 协议（端口 20190，MJPEG），无 HTTP/RTSP，不能配置自定义服务器。**必须**由一台在摄像头热点局域网内的设备取流并转成网页。
2. **旧手机（服务端）**：Android 16，未 root，运行自研 App「A9 控制台」（`com.a9.console`），监听 `0.0.0.0:8080`，负责取流/网页/控制。旧手机**只连摄像头热点**，固定 IP `192.168.9.50`。
3. **旧手机不能自己上外网**：同一时刻只能连一个 Wi-Fi（不能同时连摄像头热点 + 校园网），没有 SIM 卡（方案二若插卡可改变），非 root 无法启用 USB 反向共享。
4. **校园网 KCXY-Student 有客户端隔离**：同网设备互相访问超时（实测 `10.162.60.192 → 10.162.60.238:8080` Timeout）。所以不能靠"电脑 IP:8080"给其他设备访问，外网更进不来。**公网服务器中转是必须的**。
5. 合规：仅限本人或经明确同意的小范围使用；不要对准他人隐私区域；遵守学校网络规定。

---

## 2. 两条可选方案（建议先用方案一）

| | 方案一：电脑精简版（推荐） | 方案二：手机流量卡版（电脑零参与） |
|---|---|---|
| 谁取流/网页 | 旧手机（不变） | 旧手机（不变） |
| 外网出口 | 旧手机—USB—电脑—校园网—公网服务器 | 旧手机插流量卡用移动数据—公网服务器 |
| 电脑要装 | `adb` + `frpc.exe`（单文件） | **什么都不用**（不用开机） |
| 手机要装 | 无（只有现有 A9 控制台 APK） | App 内嵌 SSH 隧道（推荐，见 `MOBILE-DATA-TUNNEL.md`）；或 Termux 临时跑 frpc |
| 额外条件 | 电脑保持开机、USB 插着、连校园网 | 旧手机能插 SIM 流量卡且数据可用 |
| 稳定性 | 较好（校园网稳定，电脑常开） | 受移动数据信号/省电策略影响，需保活 |
| 建议 | **首选** | 有流量卡再考虑 |

> 原 `tools/usb_gateway.py`（Python 网关）**不需要**：让 `frpc` 直接映射 `127.0.0.1:18080` 即可，也不用改 Windows 防火墙（frpc 是出站连接）。
> 也**不需要** `gnirehtet`、Tailscale、Cloudflare Trial 等任何其他软件。

---

## 3. 方案一部署步骤（电脑 + 旧手机 + 公网服务器）

### 3.1 拓扑

```
外网浏览器
  │ http(s)://<公网服务器>:18080  （建议加 HTTPS，见 3.5）
  ▼
公网服务器 frps  ←  frp 隧道（TCP 7000，frpc 出站） —  电脑 frpc.exe
                                                          │ 127.0.0.1:18080
                                                          │ adb forward tcp:18080 tcp:8080
                                                          │ USB 数据线
                                                          ▼
                                                   旧手机 8080（A9 控制台）
                                                          │ Wi-Fi：LLM_Y0A9_1DE655
                                                          ▼
                                                   A9 摄像头 192.168.9.252:20190
```

### 3.2 手机侧检查（约 2 分钟）

1. 手机 Wi-Fi 只连 `LLM_Y0A9_1DE655`（密码 `12345678`），IP 必须是 `192.168.9.50`。
   临时检查：`adb -s <序列号> shell ip -o -4 addr show wlan0`。
2. 打开「A9 控制台」App，页面能看到实时画面（热点模式下应为约 10 fps）。
3. **改口令（公网暴露前必做）**：默认口令硬编码在 `android/src/com/a9/console/WebServer.java` 的 `PASSWORD` 常量（默认 `12345678`）。
   修改后重建安装：`python android/build.py`（产物 `android/build/a9-console.apk`），`adb install -r android/build/a9-console.apk`。
   口令不要用弱口令，不要提交真实口令到仓库。
4. 手机保持充电、常亮/允许后台（关闭该 App 的电池优化），不要让系统休眠断 Wi-Fi。

### 3.3 电脑侧（Windows，只需 adb + frpc）

1. **adb**：已有 platform-tools 即可（如 `D:\Android\Sdk\platform-tools\adb.exe`）。USB 连接手机，手机弹出"允许 USB 调试"点允许。
   ```
   adb devices                       # 应显示 device
   adb forward tcp:18080 tcp:8080    # 建立转发
   ```
   验证（电脑本机）：
   ```
   curl -I http://127.0.0.1:18080/login
   # 期望 HTTP/1.1 200 OK
   ```
2. **frp**：从 `https://github.com/fatedier/frp/releases` 下载与服务器**相同版本**的 Windows amd64 包，解压取 `frpc.exe`，放到例如 `C:\A9\frpc\`。
   新建 `C:\A9\frpc\frpc.toml`（把占位符换成实际值）：
   ```toml
   serverAddr = "<SERVER_PUBLIC_IP>"
   serverPort = 7000
   auth.method = "token"
   auth.token = "<FRP_TOKEN>"
   loginFailExit = false

   [[proxies]]
   name = "a9-console"
   type = "tcp"
   localIP = "127.0.0.1"
   localPort = 18080
   remotePort = 18080
   ```
   启动：`C:\A9\frpc\frpc.exe -c C:\A9\frpc\frpc.toml`。
   成功时日志应出现 `login to server success` 与 `start proxy success`。

   **开机自启与断线重连（任选）**：
   - 用 NSSM 把 `frpc.exe -c frpc.toml` 注册为 Windows 服务；
   - 或用任务计划程序，登录时启动一个 `start_a9.bat`：
     ```bat
     @echo off
     :loop
     "D:\Android\Sdk\platform-tools\adb.exe" wait-for-device
     "D:\Android\Sdk\platform-tools\adb.exe" forward tcp:18080 tcp:8080
     "C:\A9\frpc\frpc.exe" -c "C:\A9\frpc\frpc.toml"
     timeout /t 10 /nobreak >nul
     goto loop
     ```
   - 电脑需保持开机、不休眠、USB 线不松。电脑只需连校园网（能出公网即可）。
3. 电脑**不需要**装 Python、不需要改防火墙规则、不需要跑 `usb_gateway.py`。

### 3.4 公网服务器侧（Linux，frps）

1. 下载 frp 同版本（按架构选 `linux_amd64` / `linux_arm64`），解压取 `frps`，放 `/usr/local/bin/frps`。
2. `/etc/frp/frps.toml`：
   ```toml
   bindPort = 7000
   auth.method = "token"
   auth.token = "<FRP_TOKEN>"     # 与 frpc 一致，用随机长字符串

   # 可选面板（仅监听本机，用 SSH 隧道查看）
   webServer.addr = "127.0.0.1"
   webServer.port = 7500
   webServer.user = "admin"
   webServer.password = "<面板口令>"
   ```
3. systemd：`/etc/systemd/system/frps.service`
   ```ini
   [Unit]
   Description=frp server
   After=network.target

   [Service]
   Type=simple
   ExecStart=/usr/local/bin/frps -c /etc/frp/frps.toml
   Restart=always
   RestartSec=5
   LimitNOFILE=1048576

   [Install]
   WantedBy=multi-user.target
   ```
   ```
   systemctl daemon-reload && systemctl enable --now frps
   systemctl status frps
   ```
4. 防火墙/云安全组放行：
   - `7000/tcp`（frp 控制面；如可能，限制来源为电脑的公网出口 IP）；
   - `18080/tcp`（对外服务端口；**建议只用于内网/临时验证**，正式建议走 3.5 的 HTTPS 443）。
   - 例：`ufw allow 7000/tcp; ufw allow 18080/tcp`；云厂商安全组也要同步放行。
5. 服务器自检：
   ```
   curl -I http://127.0.0.1:18080/login        # 期望 200
   ```
   然后外网自检：手机用流量浏览器打开 `http://<SERVER_PUBLIC_IP>:18080`，看到"访问验证"页，输入口令后看到画面。

### 3.5 建议加一层 HTTPS + 二次认证（公网必做）

A9 控制台自身是 HTTP 明文（Cookie 鉴权），口令不能明文过公网。推荐在服务器用 Caddy 反代并开 HTTPS + Basic Auth：

`/etc/caddy/Caddyfile`（Caddy ≥ 2.8）：
```
a9.<your-domain> {
    basic_auth {
        admin <bcrypt哈希，用 caddy hash-password 生成>
    }
    reverse_proxy 127.0.0.1:18080 {
        flush_interval -1        # MJPEG 长连接不要缓冲
    }
}
```
无域名可临时用自签证书 `tls internal`，但浏览器会警告。若用 Nginx：
```
location / {
    proxy_pass http://127.0.0.1:18080;
    proxy_buffering off;          # MJPEG 必须
    proxy_read_timeout 3600s;
    auth_basic "A9";
    auth_basic_user_file /etc/nginx/.htpasswd;
}
```
同时把 18080 从公网收回（服务器防火墙只对 127.0.0.1 开放或删除放行），对外只留 443。

---

## 4. 方案二部署步骤（手机流量卡，电脑零参与）

> 仅当旧手机能插一张可用的 SIM 流量卡时采用。
>
> ⚠️ **本节是早期 frp/Termux 版本，实施请以 [`MOBILE-DATA-TUNNEL.md`](MOBILE-DATA-TUNNEL.md) 为准**：推荐在 A9 控制台 App 内嵌 SSH 反向隧道（复用现有服务器 22 端口与 Nginx `/a9/`，无需放行 7000，且能在 App 内强制绑定蜂窝网络）；下面步骤可作为 M1 可行性验证的参考。

1. 把流量卡插入旧手机，打开"移动数据"，确认能上外网；同时保持 Wi-Fi 连着摄像头热点 `LLM_Y0A9_1DE655`（IP 保持 `192.168.9.50`）。
2. 系统设置：开发者选项里打开"移动数据始终活跃"（若需要），确保有 Wi-Fi 无外网时默认网络仍走移动数据。
   验证：`adb shell dumpsys connectivity | findstr -i "default"` 或手机浏览器打开任意外网页面。
3. 在手机上运行 frpc（不需要电脑）：
   - 方式 A（Termux）：安装 Termux，`pkg install -y wget tar`；下载 `frp_<ver>_linux_arm64.tar.gz` 解压到 `~/frp`；
     写 `~/frp/frpc.toml`：把方案一配置中的 `localPort` 改为 `8080`（`localIP = "127.0.0.1"`），其余同（`serverAddr/serverPort/token/remotePort=18080`）。
     运行 `~/frp/frpc -c ~/frp/frpc.toml`；执行 `termux-wake-lock` 保持后台；装 Termux:Boot 做开机自启。
   - 方式 B：自行把 frpc（或自研隧道）打进一个 APK 的 native lib 并随 App 前台服务启动；需要 Android 开发能力，本文不展开。
4. 手机侧保活：关闭 A9 控制台与 Termux 的电池优化；手机充电常驻；防止系统杀后台（MIUI/Lineage 需允许自启动）。
5. 服务器、域名/HTTPS、验证步骤与方案一 3.4/3.5 完全相同；**电脑无需开机**。

---

## 5. 验收清单（执行完逐项打勾）

- [ ] 外网（手机流量，Wi-Fi 关掉）打开 `https://<域名或IP>:<端口>`，出现访问验证页
- [ ] 错口令提示错误，对口令可登录
- [ ] 主页面出现实时画面（约 640×480 / 10 fps；热点模式下）
- [ ] 拍照成功；云台/夜视控制有效；录像开始/停止后生成 MP4，能下载
- [ ] 录像与快照保存位置为手机 `Download/A9Console/`
- [ ] 拔掉 USB 重插 / 重启电脑后，外网访问自动恢复（守护生效）
- [ ] 重启旧手机后：Wi-Fi 自动回 `LLM_Y0A9_1DE655`、IP 为 `192.168.9.50`、App 可访问
- [ ] 服务器重启后 `frps` 自启成功
- [ ] 18080 对外端口已按 3.5 收敛（HTTPS 443 对外），frps 日志无异常

---

## 6. 故障排查对照表

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 外网无法连接（超时） | 服务器防火墙/安全组没放行 18080 或 7000；frps 没启动 | 查 `systemctl status frps`、`ufw status`、云安全组入站规则；`ss -lntp` 看端口 |
| 外网 502 / 连接被拒 | frpc 未连上服务器；token 不一致；版本不一致 | 看 frpc 日志 `login to server success`/`start proxy success`；核对 token 与版本 |
| 能开登录页但无画面/一直转 | 手机热点掉线、摄像头离线、adb forward 失效、手机 App 被杀 | `adb devices`、`adb forward --list`、`curl -I http://127.0.0.1:18080/login`；重设 forward；手机重连热点/重启 App |
| 电脑本机 `127.0.0.1:18080` 不通 | adb 未授权/线松/forward 未建立 | 手机点"允许 USB 调试"；`adb kill-server; adb start-server; adb forward ...` |
| 登录成功 Cookie 不生效 | 浏览器禁用 Cookie / 经过反代未透传 Cookie | 检查反代配置；用无痕窗口复测 |
| 画面卡顿严重 | 摄像头进了站（路由）模式（实测仅 0.1–1.6fps）；Wi-Fi 干扰/RSSI 差 | 确认摄像头热点模式（按 MODE 15 秒可复位）；手机靠近摄像头；见 `protocol-notes.md` |
| 手机 IP 不是 192.168.9.50 | 热点静态 IP 未生效/被别的设备占用 | 检查热点设置；`cmd wifi` 重连；必要时在 App 的静态 IP 配置里重新设置 |
| 校园网内其他设备直接访问电脑 IP 不通 | 校园网客户端隔离（已实测，非故障） | 必须走公网服务器方案 |
| 录像下载的 MP4 打不开 | 录像未停止/转换尚未完成（停止后后台转 MP4 需几秒）；文件 0 字节已被清理 | 等转码完成后刷新；检查 `Download/A9Console/` 下是否有 `rec-*.mp4` |

---

## 7. 安全与须知（执行人必读）

1. **改默认口令**：`12345678` 是源码里的演示口令，公网暴露前必须改（改 `WebServer.java` 的 `PASSWORD` 后重编译安装）。
2. **公网只暴露 HTTPS**：用 Caddy/Nginx 终止 TLS，并加 Basic Auth 做第二层；不要把明文 8080/18080 长期裸奔。
3. **frp token** 用随机长串（如 `openssl rand -hex 24`），不要写进公开仓库；建议 frp 开启 TLS（frp 0.52+ 默认）。
4. **服务器防火墙最小化**：7000 尽量限源（电脑出口 IP），443 才对外；SSH 用密钥登录。
5. **隐私合规**：画面属室内隐私，不公开分享、不拍他人隐私区域；不长期保存无关录像。
6. **不要把**服务器 IP、SSH 密码/密钥、frp token、真实访问口令提交到 GitHub 仓库或公开聊天。
7. **软件版本**：frps/frpc 用同一版本；建议 frp 0.61.x 或更新稳定版（TOML 配置）。网络环境不好的服务器注意 frp 下载来源是否正确（官方 GitHub Release）。

---

## 8. 交付信息清单（执行前向项目方索取，勿写入文档）

| 项 | 值 |
|---|---|
| 公网服务器 IP / 域名 | `<待填>` |
| SSH 端口 / 用户 / 登录方式（建议密钥） | `<待填>` |
| 服务器系统与 CPU 架构（amd64/arm64） | `<待填>` |
| 可开放端口（7000、18080、443） | `<待填>` |
| 是否有域名与 HTTPS 证书 | `<待填>` |
| 旧手机能否插流量卡（决定方案一/二） | `<待填>` |
| 新访问口令（不要用 12345678） | `<项目方自定>` |
| 电脑（方案一）是否可常开/常插 USB | `<待填>` |

## 9. 最快上手顺序（TL;DR for 执行人）

1. 服务器放 `frps` + `frps.toml`（token、7000），放行 7000/18080。
2. 电脑 `adb forward tcp:18080 tcp:8080`，放 `frpc.exe` + `frpc.toml`（映射 127.0.0.1:18080 → 服务器 18080），启动，看日志出现 `start proxy success`。
3. 旧手机确认只连 `LLM_Y0A9_1DE655`、IP `192.168.9.50`、App 有画面。
4. 外网手机流量打开 `http://<服务器>:18080` 验收；改口令；按 3.5 上 HTTPS。
5. 需要开机自启/重连：按 3.3 的 bat + 任务计划，或 NSSM 服务；服务器 `systemctl enable frps`。
