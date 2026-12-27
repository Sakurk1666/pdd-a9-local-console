# PPRPC 协议要点（Port 20190 · Linklemo / XCThings A9）

> 整理自公开逆向资料（cheap-shot、ino-a9-local-bridge、insecurity-camera-tools）以及本项目在真机上的抓包验证。
> 不包含任何厂商闭源代码；字段含义未完全确认的地方标注了“未验证”。

## 1. 传输

- **发现**：UDP 20190。一个数据报 = ASCII `Qp` + 一个 RPC 包（`seq=1, cmd=2600`，空负载，密钥用 PREKEY）。
- **会话**：TCP 20190。RPC 控制包和 AV 音视频包复用同一条连接，按包头的 type 区分。
- 一机**只能同时存在一个认证会话**，断开后约 8 秒内新连接会被直接关闭（`read: EOF`）。

## 2. 封包格式

```
+--------+----------------+---------------------------+
| header | varint length  | body (length 字节)        |
+--------+----------------+---------------------------+
header = (type << 4) | flag，本项目只接受 flag ∈ {8,9,10}，type ∈ {3..8}
```

- **type 4 / 5：RPC 包**
  ```
  varint seq
  varint cmd
  byte   flags = (encType << 2) | rpcType      encType: 3 = AES-256-CBC；rpcType: 0 请求 / 1 响应
  [varint code]                                仅响应有：0 = 成功
  payload                                      请求/响应体，AES-256-CBC/PKCS5 加密
  ```
- **type 6：AV 包**
  ```
  byte   fmt = (keyFrame << 7) | mediaFormat     mediaFormat: 4 = MJPEG，21 = G.711 A-law
  byte   avEncType
  varint channel                                视频 0 / 音频 0
  varint seq
  varint timestamp
  varint encLength                              被加密的头部长度
  payload
  ```

## 3. 密钥

- 固件级共享密钥 PREKEY（发现包和 ACK 心跳包使用）：
  `A2r0i1m1a2M0a1x6toriQue`
- 登录后的**会话前缀 prefix** 来自 LanAuth 响应 `f1`，是 32 字节 ASCII hex 字符串。
- RPC 包密钥：`key = ASCII_HEX(MD5(prefix + ",ID:{cmd}-SEQ:{seq}-RPC:{rpcType}"))`，AES-256-CBC，PKCS5 填充，IV = key 前 16 字节。
- AV 包密钥：`key = ASCII_HEX(MD5(prefix + ",AVSeq:{seq}-TT:{timestamp}-AVChannel:{channel}"))`，AES-256-CBC，NoPadding，IV = key 后 16 字节，只作用于包头的前 `encLength` 字节。
- 负载为 protobuf wire 格式（本项目只用到 varint 和 length-delimited 两类字段）。

## 4. 会话流程

| 步骤 | 方向 | cmd | 负载 | 响应 / 说明 |
|---|---|---|---|---|
| 发现 | C→S | 2600（UDP） | 空 | 响应 `f2 = did`，`f3 = lsign`（每次发现 lsign 可能不同，配网请用同一次发现拿到的值） |
| 认证 | C→S | 2650 | `{f2: did, f3: lsign}` | 响应 `f1 = prefix`（32 字节 ASCII hex） |
| 同步 | C→S | 106 | `{f1: 1}` | 摄像头随后主动发两个 `ConnHB(107)` **请求** |
| 时间同步 | S→C | 107 | `{f1: 随机, ...}` | 客户端回 `107` 响应：`f1` 回显、`f2 = -30`、`f3 = 当前毫秒时间`；**至少应答一个，VideoPlay 才会被处理** |
| 开始视频 | C→S | 2610 | `{f2: 30}` | code 0 后开始收到 AV 帧 |
| 开始音频 | C→S | 2614 | 空 | 响应 `f5 = 21`（A-law）、`f6 = 8000`；`f5` 不支持时无音频 |
| 心跳 | C→S | 107 | `{f4: 最近收到的 AV seq}` | 每 500 ms 一次；摄像头也会在会话中再发 107 请求，同样按上表应答 |

## 5. 控制指令

| cmd | 名称 | 请求负载 | 响应 | 备注 |
|---|---|---|---|---|
| 2636 | 夜间模式读取 | 空 | `f1`: 1=开启 2=关闭 3=自动 | |
| 2635 | 夜间模式设置 | `{f2: 1/2/3}` | code 0 | 切换后摄像头可能断开会话 |
| 2632 | 摄像头时间读取 | 空 | `f3` = Unix 时间戳（秒） | |
| 2631 | 摄像头时间设置 | `{f3: 值}` | code 0 | 不同固件字段不同；本项目实测 `f3 = 毫秒` 生效，并依次尝试 `f3=秒`、`f2=秒`、`f1=秒` 后用 2632 回读确认 |
| 2602 | Wi-Fi 配网（WifiSet） | `{f2: SSID, f3: 密码}` | code 0 | 摄像头离开热点模式去连指定路由；想回到热点模式：按住 `MODE` 约 15 秒 |
| 2612 | QoS 设置 | `{f2: 5..30}` | — | 本型号摄像头忽略该值，码率/帧率不变 |

（`tools/migrate.py` 是 2602 的完整可运行示例。）

## 6. 媒体负载

- **视频（format 4，MJPEG）**：单个 JPEG 被切成多片 AV 包，按包头与负载重建后以 `FF D8` 开头、`FF D9` 结尾。本项目按“帧首/分片序号 1..0xFF”重组，单帧上限 2 MB，帧间隔正常约 95–190 ms。
- **音频（format 21，G.711 A-law）**：8 kHz 单声道；AV 负载在解密头之后的前 2 字节（`01 00`）是前缀，去掉后每字节一个 A-law 样本，按标准 A-law 表展开为 PCM16。原始码率 64 kbit/s。

## 7. 其他实测现象

- 摄像头时钟掉电后回到 2018-01-01（`1514765163`）。
- 装 SD 卡时画面约 4.7 fps 且每 5–7 秒停顿约 5.8 秒；拔卡后稳定 10 fps（与音频、心跳间隔、手机亮灭屏无关）。
- 摄像头以路由模式（station 模式，连路由器/热点）时只有 0.1–1.6 fps、7–11 秒停顿；热点模式（AP）下正常 10 fps。原因未完全定位，推测与省电或 AP 特性有关（未验证）。
