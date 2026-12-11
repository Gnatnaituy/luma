# Luma 局域网同步协议 v1（规范）

本文档是 macOS 端与 Android 端同步实现的**规范性契约**。两端实现必须语义一致，一致性由 `docs/fixtures/sync/` 下的共享 fixtures 在两端单测中验证：`merge(local, remote) == merged`。

角色：**macOS 端为服务端**（常驻菜单栏进程），**Android 端为客户端**。无云端、无账号。

---

## 1. 传输与发现

- 传输层：HTTP/1.1（服务端为 Network.framework 手写子集）。监听所有网卡，但在 accept 阶段只接受回环与私有地址（RFC1918 / 链路本地 / CGNAT / IPv6 ULA）。
- 端口：`NWListener` 使用端口 0 让系统分配高位端口，实际端口写入 Bonjour TXT 与配对二维码。
- 服务发现：Bonjour 类型 `_luma._tcp.`，TXT 记录 `v=1`。v1 的首次地址由二维码/手动输入提供（配对 key 必须经屏幕光学通道，NSD 无法替代）；`NsdManager` 仅作为未来可选的地址刷新手段。
- 服务端**默认关闭**，用户在设置中开启。

## 2. 配对（密钥不经网络传输）

配对密钥通过**屏幕光学通道**（二维码）传递，明文网络中不出现任何密钥。

1. Mac 设置页展示二维码，内容：

   ```
   luma://pair?v=1&host=192.168.1.5&port=45678&key=<base64url 32字节随机密钥>&mac=<mac端deviceId>
   ```

   `key` 每次生成新的；同屏提供可复制的文本形式（IP:端口 + key），供无相机场景手动粘贴。
2. Android 发起 `POST /v1/pair`，请求体（明文 JSON）：

   ```json
   {
     "deviceId": "android端UUID",
     "deviceName": "Pixel 8",
     "platform": "android",
     "proof": "<base64: HMAC-SHA256(key, deviceId + \"\\n\" + deviceName + \"\\n\" + platform)>"
   }
   ```

   `proof` 向 Mac 证明 Android 持有二维码中的 key，而 key 本身不出现在网络上。
3. Mac 校验 proof（与当前展示的 key 比对，key 生成后 10 分钟过期，每分钟最多接受 5 次尝试）。通过后：

   ```json
   { "token": "<base64url 24字节随机token>", "deviceName": "MacBook Pro", "protocol": 1 }
   ```

   Mac 在钥匙串（`app.luma.launcher.sync` / `devices`）记录 `{deviceId, deviceName, platform, token, key, grantedAt}`；Android 在 Keystore 加密文件中记录 `{host, port, macDeviceId, key, token, myDeviceId}`。
4. 之后所有请求携带 `Authorization: Luma <base64url token>`；撤销 = Mac 删除该设备条目，token 立即失效（401）。

## 3. 加密信封

`POST /v1/sync` 的请求与响应体均为明文 JSON：

```json
{ "nonce": "<base64 12字节>", "ciphertext": "<base64 AES-256-GCM密文+16字节tag>" }
```

- 明文 = 同步信封（第 4 节）的 UTF-8 JSON。
- 加密密钥：`AEAD = HKDF-SHA256(ikm=配对key, salt="luma-sync-v1" + macDeviceId + androidDeviceId, info="luma-aead-v1", L=32)`。两端设备 id 均已知，可各自独立派生。
- AAD = 请求路径字节串 `/v1/sync`。
- nonce 每次请求/响应随机生成，不得重用。

## 4. 同步信封

`POST /v1/sync`：请求体解密后为**发起方全量状态**；服务端执行 merge（第 6 节），把合并结果应用到本地存储，并以**合并后的全量状态**作为响应。客户端收到后对 `merge(本地, 响应)` 再做一次幂等合并并应用。两次合并由幂等性保证收敛到同一结果。

```jsonc
{
  "protocol": 1,
  "deviceId": "本端UUID",
  "deviceName": "Pixel 8",
  "platform": "android" | "macos",
  "appVersion": "1.0",
  "syncedAt": 1765432100.5,
  "datasets": {
    "<datasetKey>": {
      "records": [
        {
          "id": "记录id（字符串）",
          "deviceId": "最后修改此记录的设备UUID",
          "updatedAt": 1765432100.5,       // epoch秒，Double，毫秒精度
          "deletedAt": null,               // 墓碑时间戳，null=存活
          "payload": { }                    // 见数据集表；墓碑记录 payload 为空对象 {}
        }
      ]
    }
  }
}
```

字段规范：

- 所有时间戳为 **epoch 秒、Double**、毫秒精度（Mac 端负责与 reference-date 互转）。
- 不认识的顶层字段、不认识的 datasetKey、记录内不认识的 payload 字段一律**保留忽略**（前向兼容）。
- `datasets` 中**缺失的 datasetKey 表示「本端对该数据集无话可说」**：合并时保留另一端的原样记录，不做任何删除推断。墓碑（`deletedAt != null`）才是显式删除。

## 5. 数据集

| datasetKey | 记录 id | payload 字段 |
| --- | --- | --- |
| `calendar.events` | 事件 UUID | `{title: String, date: Double(epoch秒), reminderLead: Int?（分钟，0=准时）, createdAt: Double}` |
| `weather.locations` | Open-Meteo geocoding id 的十进制字符串 | `{name, admin1, country: String, latitude, longitude: Double, timezone: String}` |
| `weather.dataSource` | `"default"` | `{value: "automatic"\|"openMeteo"\|"metNorway"\|"chinaMeteorologicalAdministration"\|"nationalMeteorologicalCenter"}` |
| `stocks.watchlist` | canonical 代码（如 `0700.HK`） | `{providerCode, name, marketName, currency: String}` |
| `stocks.colorTheme` | `"default"` | `{value: "greenUpRedDown"\|"redUpGreenDown"}` |
| `stocks.dataSource` | `"default"` | `{value: "automatic"\|"tencent"\|"eastMoney"\|"sina"}` |
| `twofactor.accounts` | 账户 UUID | `{issuer, name: String, algorithm: "sha1"\|"sha256"\|"sha512", digits: Int, period: Int, createdAt: Double}` |
| `twofactor.secrets`（可选） | 账户 UUID | `{secret: String（Base32，已归一化大写）}` |

规则：

- 快照类数据（天气实况、股票行情、缓存字段）**不同步**；地点/自选的元数据是权威数据，各端拿到后自行拉取行情。
- `twofactor.secrets`：本端设置里「同步两步验证密钥」开关打开时才**发送**；接收端同样只有本地开关打开才**应用**（开关关闭时静默忽略，不删除本地密钥）。开关状态本身不同步。
- 删除一个 2FA 账户时，若密钥同步开启，**两个 datasetKey 都要产生墓碑**。
- 记录首次进入同步体系（尚无元数据）时：`updatedAt` 取 payload 的 `createdAt`（有此字段者），否则取首次观测时刻，`deviceId` 取当前设备。
- 数据集按客户端实现能力可选：未实现的 `datasetKey` 不上报；对端按 §4 的缺失数据集规则透传。Android 客户端自 1.2.0 起不包含天气模块，不上报/不应用 `weather.*`。
- 应用合并结果时，已有记录必须采用 winner 的 payload：`calendar.events`/`twofactor.accounts` 可整体替换；`weather.locations`/`stocks.watchlist` 只替换同步字段，保留本地行情/快照缓存。不要只增删而不更新，否则会用 winner 的新时间戳反复发送旧 payload。

## 6. 合并算法（规范性）

```
merge(local, remote) -> merged:
  merged.datasets = {}
  for key in (local.datasets.keys ∪ remote.datasets.keys):        # 顺序无关
    if key ∉ local.datasets:   merged.datasets[key] = remote.datasets[key]   # 原样透传
    elif key ∉ remote.datasets: merged.datasets[key] = local.datasets[key]    # 原样透传
    else:
      records = {}
      for id in (local[key].ids ∪ remote[key].ids):
        l = local[key][id]; r = remote[key][id]
        records[id] = (l==nil) ? r : (r==nil) ? l : winner(l, r)
      merged.datasets[key].records = 排序(records.values, by id 字典序)
  return merged

winner(l, r):                                  # 完全确定，与输入顺序无关
  1. updatedAt 大者胜
  2. updatedAt 相等 → deviceId 字典序大者胜
  3. 再相等（同一设备同一毫秒双写，实际不可达）→ payload 的规范 JSON 字典序大者胜：
     规范形 = 紧凑 JSON、对象键按码点排序、无空白；墓碑视为 payload={}（只比较 payload，不比较记录头）
```

性质：

- 幂等：`merge(A, merge(A, B)) == merge(A, B)`。
- 「复活」不需要特判：删除后再添加，新记录 `updatedAt` 更大，自然胜过墓碑。
- 墓碑保留：合并后丢弃 `updatedAt < 本端now - 30天` 的墓碑（两端各自清理，轻微偏移无害：被对端墓碑覆盖的一端最多多保留 30 天）。
- 时钟偏差：LWW 按 `updatedAt` 数值比较，不承诺因果正确。两端时钟需大致准确。

## 7. 同步时机

- Android：进入前台时自动同步一次；同步设置页手动按钮；可选「前台期间每 5 分钟」。
- Mac：不主动连接手机（无推送、无常驻连接）；本地数据变更只置 dirty 标记，等 Android 下一次来取。
- 数据量：单端全量 < 100 KB，全量快照同步不需要断点续传。

## 8. 错误与前向兼容

| 场景 | 行为 |
| --- | --- |
| token 无效/被撤销 | 401，客户端清空配对信息并提示重新配对 |
| `protocol` 大于本端支持 | 客户端提示升级，不盲同步 |
| 解密失败 | 400，双方不改变任何本地状态 |
| merge 期间本地变更 | 无锁：快照在读取瞬间取值，下一次同步收敛 |

## 9. 一致性测试（共享 fixtures）

`docs/fixtures/sync/*.json`，每件格式：

```jsonc
{ "name": "…", "local": <envelope>, "remote": <envelope>, "merged": <envelope> }
```

两端单测各读取全部 fixtures，断言 `merge(local, remote)` 与 `merged` **语义相等**（解析为各自信封模型后按 datasetKey→id 对齐比较，忽略 JSON 键序与空白）。fixtures 覆盖：双向首次同步、LWW 冲突、墓碑、复活、deviceId 平局、缺失 dataset 透传、单例数据集、时钟回拨、空对空。

新增 fixture 必须两端同步更新。
