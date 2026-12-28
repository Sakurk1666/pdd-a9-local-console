# A9 摄像头公网访问 · 实施记录（SSH 反向隧道 + Nginx 子路径）

> 状态：**已上线并实测通过**（2026-12-28）
> 适用项目：`pdd-a9-local-console`（A9 控制台）
> 关联文档：`docs/PUBLIC-ACCESS-DEPLOY.md`（原方案）、`docs/PUBLIC-ACCESS-REVIEW.md`（评审）
> 说明：本文档已脱敏——不写真实服务器 IP、端口、站点名、密钥路径、口令。占位符约定：
> `<SERVER_IP>` 公网服务器 IP；`<PUBLIC_PORT>` 对外服务端口；`<SITE_NAME>` 已有站点名；
> `<SITE_CONF>` 该站点的 Nginx 配置文件；`<TUNNEL_PORT>` 隧道端口（仅本机监听）；`<SSH_KEY>` 隧道专用私钥路径。

---

## 1. 结论摘要（TL;DR）

外网入口：`http://<SERVER_IP>:<PUBLIC_PORT>/a9/`

- 打开后直接进入 A9 控制台自带的登录页，输入访问口令后进入控制台，看到实时画面（640×480 / 10fps / 有声）。
- 与原文档方案（服务器 frps + 电脑 frpc）的差异：**没有使用 frp**，改用 **Windows 自带 OpenSSH 反向隧道** + **Nginx 反代到 `/a9/` 子路径**。原因见第 2 节。
- 服务器上零新增常驻进程（不需要 frps、不需要 7000/18080 端口），只改了已有站点的 nginx 配置。
- 手机（服务端）上的 A9 控制台口令已从演示默认值改掉（实际值不入库）；现网为 4 位数字口令，属临时方案，长期暴露需改强口令或按需开隧道（见第 8 节）。

---

## 2. 为什么没按原文档跑 frp

评估时实测到的约束：

| 约束 | 实测结果 | 影响 |
|---|---|---|
| 云服务器防火墙入站端口 | 只放行了 SSH 和已有站点的 `<PUBLIC_PORT>` 等少数端口；`7000`、`18080` 不通 | 原方案 3.4 要求放行 7000+18080，做不到（除非改云安全组） |
| 服务器直连 GitHub | 极慢，14MB 的 frp 包下到 2.4MB 就断 | 服务器侧装 frps 费时 |
| 电脑侧 `frpc.exe` | Windows Defender 直接报"病毒或潜在垃圾软件"并拦截解压 | 电脑上不宜放 frp |
| 服务器 SSH | 22 端口通；服务器面板可用（可写 `/root/.ssh/authorized_keys`） | **可走 OpenSSH 反向隧道**，零额外二进制 |

结论：**用 `ssh -R` 替代 frp**，对外只复用已放行的 `<PUBLIC_PORT>` 端口，入口挂在 `/a9/` 子路径下。

---

## 3. 最终拓扑

```
外网浏览器（手机流量 / 任意网络）
  │  http://<SERVER_IP>:<PUBLIC_PORT>/a9/
  ▼
Nginx（`<PUBLIC_PORT>` 端口，已有站点 `<SITE_NAME>`）
  │  location ^~ /a9/  → proxy_pass http://127.0.0.1:<TUNNEL_PORT>
  ▼
服务器 127.0.0.1:<TUNNEL_PORT>（如 18081，仅本机监听）
  ▲
  │  SSH 反向隧道（出站连接，服务器 22 端口）
  │  ssh -N -R 127.0.0.1:<TUNNEL_PORT>:127.0.0.1:8080 root@<SERVER_IP>
  │
Windows 电脑（保持开机、USB 连手机、能出公网）
  │  adb forward tcp:8080 tcp:8080
  ▼
旧手机 127.0.0.1:8080（A9 控制台 App，监听 0.0.0.0:8080）
  │  Wi-Fi 连摄像头热点 LLM_Y0A9_1DE655（手机 IP 192.168.9.50）
  ▼
A9 摄像头 192.168.9.252:20190（PPRPC，MJPEG）
```

数据流和原方案一致：摄像头 → 手机取流/出网页 → USB/adb → 电脑 → 公网服务器 → 外网浏览器。差别只在"电脑 → 服务器"这一段由 frp 换成 SSH。

---

## 4. 服务器侧改造

### 4.1 SSH 密钥登录

1. 本地生成专用密钥（不覆盖已有密钥，私钥保存为仓库外的 `<SSH_KEY>`，**不要提交到仓库**）：
   ```bash
   ssh-keygen -t ed25519 -f <SSH_KEY> -N "" -C "a9tunnel"
   ```
2. 把公钥追加到服务器 `/root/.ssh/authorized_keys`（`/root/.ssh` 权限 700、文件 600）。
3. 服务器 `sshd_config` 已有 `PermitRootLogin yes`，未改动；验证：
   ```bash
   ssh -i <SSH_KEY> root@<SERVER_IP> 'hostname; id'
   ```
   返回 `uid=0(root)` 即通。

> 原来用服务器面板 API 中转命令的临时通道（临时命令执行脚本 + root crontab 行 + 原站点下的 PHP 探针）在 SSH 通了之后**已全部删除**，服务器上不留后门。

### 4.2 建立反向隧道

在**电脑**上执行（保持运行）：

```bash
ssh -N -R 127.0.0.1:18081:127.0.0.1:8080 \
    -i <SSH_KEY> \
    -o IdentitiesOnly=yes \
    -o ServerAliveInterval=15 \
    -o ServerAliveCountMax=3 \
    -o ExitOnForwardFailure=yes \
    root@<SERVER_IP>
```

- `-R 127.0.0.1:18081:127.0.0.1:8080`：在服务器上监听 `127.0.0.1:18081`（只绑本机，不对外），转发到电脑本机 `127.0.0.1:8080`。
- `ServerAliveInterval=15`：每 15 秒发心跳，网络断了能较快发现并退出，便于重连。
- 本机 `127.0.0.1:8080` 由 `adb forward tcp:8080 tcp:8080` 映射到手机 8080。**USB 重新插拔或电脑重启后要重新执行 adb forward。**
- 验证（在服务器上）：`curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18081/login` 应返回 `200`。

### 4.3 Nginx：把已有站点的 `/a9/` 反代到隧道

在站点配置文件 `/www/server/panel/vhost/nginx/<SITE_CONF>` 的 `server { ... }` 内、`access_log` 之前插入下面这段（完整快照留在仓库外工作区）：

```nginx
    # ==== A9 摄像头控制台（SSH 反向隧道 -> 127.0.0.1:18081 -> 本机 adb -> 手机 8080）====
    location = /a9 { return 301 /a9/; }
    location ^~ /a9/ {
        proxy_pass http://127.0.0.1:18081/;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header Connection "";
        proxy_buffering off;          # MJPEG / 音频流必须不缓冲
        proxy_request_buffering off;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
        proxy_redirect / /a9/;        # 后端 302 Location:/ 改写成 /a9/

        # 页面里全是 '/api/...'、"/stream.mjpeg" 这类根绝对路径，逐条加 /a9 前缀
        proxy_set_header Accept-Encoding "";
        sub_filter_once off;
        sub_filter_types text/html text/css application/javascript application/json application/manifest+json;
        sub_filter 'action="/api/' 'action="/a9/api/';
        sub_filter "'/api/" "'/a9/api/";
        sub_filter '"/api/' '"/a9/api/';
        sub_filter "'/stream.mjpeg" "'/a9/stream.mjpeg";
        sub_filter '"/stream.mjpeg' '"/a9/stream.mjpeg';
        sub_filter "'/audio.pcm" "'/a9/audio.pcm";
        sub_filter '"/audio.pcm' '"/a9/audio.pcm';
        sub_filter "'/snapshots/" "'/a9/snapshots/";
        sub_filter '"/snapshots/' '"/a9/snapshots/';
        sub_filter "'/rec/" "'/a9/rec/";
        sub_filter '"/rec/' '"/a9/rec/';
        sub_filter '"/icon.svg' '"/a9/icon.svg';
        sub_filter '"/manifest.webmanifest' '"/a9/manifest.webmanifest';
        sub_filter '"start_url":"/"' '"start_url":"/a9/"';
    }
```

关键点与踩过的坑：

1. **必须用 `location ^~ /a9/`**：已有站点里还有 `location ~* \.html?$`、`\.(js|css|webp|...)$` 等正则 location，`^~` 前缀匹配优先级高于正则，否则 `/a9/` 会被站点静态规则抢走。
2. **不能用笼统的 `sub_filter '"/' '"/a9/'`**：页面内联 SVG 里有 `d="..."/>`、`"/></svg>`，会把 SVG 改坏；JS 里若出现 `'/'`（如 `split('/')`）也会被误改。所以只对已知前缀逐条替换。已确认页面（`android/assets/page.html`）与登录页（`WebServer.java` 内联 HTML）里以 `/` 开头的引用只有：`/api/*`、`/stream.mjpeg`、`/audio.pcm`、`/snapshots/`、`/rec/`、`/icon.svg`、`/manifest.webmanifest` 和 manifest 里的 `start_url:"/"`。
3. `proxy_redirect / /a9/;`：后端未登录时返回 `302 Location: /login`、登录成功后返回 `302 Location: /` 且带 `Set-Cookie: a9auth=...; Path=/`，都必须改写到 `/a9/` 前缀；Cookie 的 `Path=/` 不需要改，浏览器对 `/a9/*` 会照常携带。
4. `sub_filter_types` 里**不能**加 `*/*`：`/stream.mjpeg` 返回 `multipart/x-mixed-replace` 的 JPEG 二进制，被过滤会花屏。
5. `sub_filter` 要求上游响应未压缩，所以加了 `proxy_set_header Accept-Encoding ""`。
6. Nginx 访问 `/www/server/panel/vhost/nginx/`（700 root）之外的 htpasswd 文件时被拒，所以认证文件后来放到了 `/www/server/nginx/conf/a9.htpasswd`（当前已不启用认证，见 6.3）。
7. 改完先 `/www/server/nginx/sbin/nginx -t`，通过后 `/www/server/nginx/sbin/nginx -s reload`。
8. 原配置备份：服务器 `/root/<PUBLIC_PORT>.conf.bak`（首次修改前 `cp -n` 保存）。

---

## 5. 手机侧：改口令并重装 APK

A9 控制台口令硬编码在 `android/src/com/a9/console/WebServer.java`：

```java
static final String PASSWORD = "12345678";   // 改前（默认）
```

实施时已改为新的自定义口令（实际值不入库；现网为 4 位数字，仅作临时访问，见第 8 节）。改完执行：

```bash
python android/build.py                      # 产物 android/build/a9-console.apk
adb install -r android/build/a9-console.apk  # 覆盖安装，App 会被重启
adb shell monkey -p com.a9.console -c android.intent.category.LAUNCHER 1   # 拉起 App
adb forward tcp:8080 tcp:8080                # 重装后 forward 可能失效，重新建立
```

说明：

- 登录 Cookie 值来自 `md5("a9:" + PASSWORD)`，**改口令后所有旧 Cookie 立即失效**，已登录的浏览器需要重新登录。
- 安装后 App 自动重连摄像头，约 3~5 秒恢复画面。

---

## 6. 实测验证记录

### 6.1 外网链路（公网地址访问）

| 项目 | 结果 |
|---|---|
| `GET http://<SERVER_IP>:<PUBLIC_PORT>/a9/` | 302 → `/a9/login`，200 返回登录页（大小 1314B） |
| 登录页表单 `action` | 已被改写为 `/a9/api/login` |
| 错误口令 POST | 302 → `/a9/login?e=1`（提示密码不对） |
| 正确口令 POST | 302 → `/a9/`；`Set-Cookie: a9auth=...; Path=/` |
| 登录后主页 | 200，17533B，标题「A9 本地摄像头」，全部 `'/api/...'` 已改写为 `'/a9/api/...'` |
| `GET /a9/api/status` | `connected:true, fps:10.1, res:640x480, audio_live:true`，`seq` 持续增长 |
| `GET /a9/stream.mjpeg` | 200，`multipart/x-mixed-replace`，内含 `--frame` + `Content-Type: image/jpeg` |
| `GET /a9/icon.svg` | 200 `image/svg+xml`（SVG 未被 sub_filter 破坏） |
| `GET /a9/manifest.webmanifest` | `"start_url":"/a9/"`、`icons[0].src="/a9/icon.svg"` |
| 无头浏览器整页打开（外网） | 画面 640×480 加载成功，状态栏「在线 640x480 · 10fps · 17 KB · 有声」，快照「共 3 张」 |

### 6.2 手机侧

| 检查 | 命令 | 正常值 |
|---|---|---|
| USB 连接 | `adb devices` | `device` |
| 连摄像头热点 | `adb shell cmd wifi status` | `Wifi is connected to "LLM_Y0A9_1DE655"` |
| 手机 IP | `adb shell ip -o -4 addr show wlan0` | `192.168.9.50/24` |
| 端口转发 | `adb forward --list` | `tcp:18080 tcp:8080`（可用一条即可） |

### 6.3 认证层决策

曾按原文档 3.5 节在 `/a9/` 上加了 Nginx Basic Auth（第二层口令），实测正常；但部分客户端（内嵌浏览器/不弹框的浏览器）直接停在 `401 Authorization Required` 白页，体验太差，**已撤掉 Basic Auth**。

- 当前只有 A9 控制台自己的一层登录口令（`/a9/login`）。
- `/www/server/nginx/conf/a9.htpasswd` 文件还在服务器上但配置里已不再引用；如需重新启用，在 `location ^~ /a9/` 里加回 `auth_basic` 两行即可。

### 6.4 清理项

- 删除 `/root/.a9run`（临时 root 命令执行器）、root crontab 中对应行、原站点下的 PHP 探针。
- 未安装过 frps（安装前即改方案）；`/etc/frp`、`/usr/local/bin/frps`、`/tmp/frp*` 均不存在。
- 电脑上被 Defender 误报的 frp 压缩包已删除。

---

## 7. 运维手册

### 7.1 启动 / 恢复隧道（电脑重启、断网、会话结束后）

按顺序执行：

```bash
# 1) 确认手机在线、USB 正常
adb devices
adb forward tcp:8080 tcp:8080

# 2) 确认本机 A9 页面可访问
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/login      # 期望 200

# 3) 建立反向隧道（保持这个窗口不要关）
ssh -N -R 127.0.0.1:18081:127.0.0.1:8080 -i <SSH_KEY> \
    -o IdentitiesOnly=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=3 \
    -o ExitOnForwardFailure=yes root@<SERVER_IP>
```

服务器上验证隧道：`curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:18081/login` → `200`。

### 7.2 查看摄像头状态（带登录 Cookie）

```bash
# 登录取 token
TOK=$(curl -s -D - -o /dev/null -d 'pw=<口令>' http://<SERVER_IP>:<PUBLIC_PORT>/a9/api/login \
      | grep -i set-cookie | sed -E 's/.*a9auth=([^;]+).*/\1/')
curl -s -H "Cookie: a9auth=$TOK" http://<SERVER_IP>:<PUBLIC_PORT>/a9/api/status
```

### 7.3 故障对照

| 现象 | 原因 | 处理 |
|---|---|---|
| 打开 `/a9/` 是 502 Bad Gateway | 隧道断了（电脑休眠 / 断网 / ssh 进程被杀） | 按 7.1 重新起隧道 |
| `/a9/` 或 `/a9/login` 返回 401 | `location` 里还留着 `auth_basic`（或浏览器缓存了旧认证） | 检查 nginx 配置里有无 `auth_basic`；换无痕窗口再试 |
| 能开登录页，输对吧切口令又被踢回 `?e=1` | 改过口令后旧页面/旧 Cookie 不匹配 | 强制刷新；清 Cookie；确认输入的是新口令 |
| 登录成功但页面白屏 / 404 | 已有站点的正则 location 抢走了 `/a9/*` 或 `sub_filter` 没生效 | 确认是 `location ^~ /a9/`；确认 `nginx -t` 通过并 reload |
| 页面正常但状态栏"服务未响应"/`connected:false`，帧号不涨 | ① 手机没连摄像头热点；② 摄像头没开/没电；③ A9 App 被杀 | `adb shell cmd wifi status` 看是否 `LLM_Y0A9_1DE655`；把摄像头开机；`adb shell monkey -p com.a9.console ...` 重拉 App |
| 能把页面打开但点按钮 404 | 新增了页面没覆盖到的路径 | 在 `android/assets/page.html` 里找出以 `/` 开头的引用，补一条 `sub_filter` |
| 画面卡顿 / 帧率掉到 1fps | 摄像头进了路由(站)模式，或手机离摄像头太远 | 按 MODE 键 15 秒复位摄像头热点模式 |
| 手机 IP 不是 192.168.9.50 | 热点静态 IP 没生效 | 手机重新连热点或检查静态 IP 配置 |

### 7.4 回滚

- 只回滚网页入口：把服务器 `/root/<PUBLIC_PORT>.conf.bak` 覆盖回 `/www/server/panel/vhost/nginx/<SITE_CONF>`，`nginx -t && nginx -s reload`。
- 回滚口令：把 `WebServer.java` 的 `PASSWORD` 改回旧值重新 `python android/build.py` + `adb install -r`（不建议）。

---

## 8. 安全与限制（现状，务必知悉）

1. **当前链路是 HTTP 明文**（`http://<SERVER_IP>:<PUBLIC_PORT>/a9/`）：登录口令、Cookie、视频流都在公网明文传输。服务器 443 端口是通的，但纯 IP 没有受信证书，要加密需要域名。
2. **口令为 4 位数字**（原文档 7.1 明确要求不要弱口令）。4 位数字空间只有 1 万种，理论上可以暴力尝试；由于登录失败只跳 `?e=1`，接口本身没有频率限制。若要长期暴露公网，建议：改回强口令 / 只在需要时开隧道（不使用时停掉 ssh）/ 在 nginx 加一层 IP 白名单或重新启用 Basic Auth。
3. **依赖链条较长**：摄像头开机且手机连热点 → 手机 App 存活 → USB 线不松 → 电脑开机联网 → 隧道存活。任一段断，外网 502 或画面静止（`connected:false`）。手机端见 7.3。
4. 手机 App 的 WebView 页面仍提示"此页面只在本机热点内提供，不连接外网"，这是旧文案，未改。
5. 隐私：画面是室内实时视频，不要把链接公开分享；不需远程查看时停掉隧道最省心。

---

## 9. 与原 `PUBLIC-ACCESS-DEPLOY.md` 的差异对照

| 项目 | 原文档 | 实际实施 |
|---|---|---|
| 主机→服务器通道 | frps(7000) + frpc.exe | OpenSSH 反向隧道（22 端口出站） |
| 外网入口 | `<服务器>:18080`（或 443） | `<服务器>:<PUBLIC_PORT>/a9/`（复用已有站点端口） |
| 防火墙改动 | 需放行 7000、18080 | 无（只用已放行的 22、`<PUBLIC_PORT>`） |
| 服务器常驻进程 | frps（systemd） | 无 |
| 电脑需装软件 | adb + frpc.exe | 仅 adb + Windows 自带 ssh |
| 第二层认证 | Nginx Basic Auth | 曾加后撤（浏览器不弹框），只保留 A9 自己的登录口令 |
| 改口令 | 必做 | 已做（源码改 PASSWORD → 重编 → adb 安装） |
| HTTPS | 3.5 建议必做 | 未做（纯 IP 无受信证书；服务器 443 可用，需域名后可加） |
| 子路径挂载 | 未涉及（直接根路径） | `/a9/` 子路径 + nginx `sub_filter` 逐条改路径 |

---

## 10. 后续可选项（尚未做，需要时再做）

1. **隧道与 adb 守护/开机自启**：目前隧道是会话内手工启动的。可做 Windows 任务计划程序 + 循环脚本：

   ```bat
   @echo off
   :loop
   "D:\Android\Sdk\platform-tools\adb.exe" wait-for-device
   "D:\Android\Sdk\platform-tools\adb.exe" forward tcp:8080 tcp:8080
   "C:\Windows\System32\OpenSSH\ssh.exe" -N -R 127.0.0.1:18081:127.0.0.1:8080 -i "<key>" -o IdentitiesOnly=yes -o ServerAliveInterval=15 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes root@<SERVER_IP>
   timeout /t 10 /nobreak >nul
   goto loop
   ```

2. **HTTPS**：有域名后给站点配证书（443 已放行），入口改 `https://<domain>/a9/`；纯 IP 只能自签会弹红警告。
3. **改回强口令**或改成一次性/按需开隧道。
4. 若日后想让手机完全不依赖电脑：推荐按 [`MOBILE-DATA-TUNNEL.md`](MOBILE-DATA-TUNNEL.md) 在 App 内嵌 SSH 反向隧道（手机插流量卡，走蜂窝数据；复用现有 22 端口与 Nginx `/a9/`，无需放行 7000）。原文档方案二（Termux + frpc）仅作 M1 快速验证参考。

---

## 11. 本次涉及的文件与产物

| 位置 | 内容 | 是否提交仓库 |
|---|---|---|
| `android/src/com/a9/console/WebServer.java` | `PASSWORD` 常量（部署时必须修改；仓库内保留演示默认值） | 提交前已恢复为演示值，不记录真实值 |
| `android/build/a9-console.apk` | 重新编译签名的 APK（57883 字节） | 构建产物，不提交 |
| 服务器 `/www/server/panel/vhost/nginx/<SITE_CONF>` | 追加 `location = /a9`、`location ^~ /a9/` | 服务器配置，未入仓库 |
| 服务器 `/root/<PUBLIC_PORT>.conf.bak` | 改前备份 | — |
| 仓库外 `<SSH_KEY>`、`<SSH_KEY>.pub` | SSH 隧道专用密钥 | **绝不提交** |
| 仓库外工作区里的配置快照与验收截图 | 配置快照与验收截图 | 不提交 |
