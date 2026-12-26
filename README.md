# thirdpart-plugin

vbz 应用的插件仓库与插件源码。仓库索引入口为 `index.jsonl`，其原始字节由仓库 P-256 公钥签名（`index.jsonl.sig`，ASN.1 DER）。

仓库签名公钥指纹（SHA-256）：

```
817f73d6a7f373b74bbad3603dcf56a5d2d71619e2b2e0a1084dd3581f9ddc02
```

## 目录

- `index.jsonl` — 插件索引，逐行一条：
  - `kind=mihon_apk`：受限 Mihon 扩展 APK（`apk`、`sha256`、`size`、`signerSha256`、`className`、`extensionId` 等）。
  - `kind=vbz_plugin`：自有动态插件包（`file` / `.vbzplugin`、`sha256`、`size`、`code`、`provider`、`entrySourceId`、`sourceIds` 等）。包内只允许 `manifest.json` 与连续的 `classes*.dex`，应用通过内存类加载运行，不安装 APK。
  - `kind=legado_json`：Legado 社区书源 JSON（`file`、`sha256`、`size`、`code` 等，JSON 可为书源数组或单对象），应用以独立 JS 规则引擎执行并限制域名白名单。
  - `kind=builtin`：自研/内置插件的只读目录元数据（无可下载包；当前仅 `douyin`、`legado_community`、`wasm_plugins` 三项尚未打包为 `.vbzplugin`）。
- `index.jsonl.sig` — `index.jsonl` 原始字节的 P-256 ECDSA 签名信封。
- `tachiyomi-*.apk` — `kind=mihon_apk` 条目对应的扩展 APK。
- `*.vbzplugin` — `kind=vbz_plugin` 条目对应的自有动态插件包。
- `plugins/` — 自研/内置插件源码（Kotlin），按插件/来源分目录：

| 目录 | 插件 / 来源 ID | 说明 |
| --- | --- | --- |
| `plugins/fanqie/` | `fanqie` | 番茄听书 / 短剧 / 漫剧 / 漫画原生协议 |
| `plugins/douyin/` | `douyin` | 抖音下载（应用内 Agent 工作流：官方 WebView 会话采集、本地书架） |
| `plugins/wenku8/` | `wenku8` | 轻小说文库 |
| `plugins/tencent_comic/` | `tencent_comic` | 腾讯动漫 |
| `plugins/dongman/` | `dongman` | 咚漫漫画 |
| `plugins/bilibili_manga/` | `bilibili_manga` | 哔哩哔哩漫画 |
| `plugins/iqiyi_comic/` | `iqiyi_comic` | 爱奇艺漫画 |
| `plugins/kuaikan/` | `kuaikan` | 快看漫画 |
| `plugins/zhiyin_manke/` | `zhiyin_manke` | 知音漫客 |
| `plugins/sa_manga/` | `sa_manga` | 飒漫画 |
| `plugins/ddys/` | `ddys` | 低调影视 |
| `plugins/shuqi/` | `shuqi` | 书旗小说 |
| `plugins/rawkuma/` | `rawkuma` | RawKuma |
| `plugins/komiic/` | `komiic` | Komiic |
| `plugins/pixivic/` | `pixivic` | 虾萌 ShareMoe（m.pixivic.com） |
| `plugins/copymanga_host/` | `copymanga_host` | 受限 Mihon API 1.6 宿主与 CopyManga 接入、签名仓库客户端 |
| `plugins/legado_community/` | `legado_community` | Legado 社区书源（JSON 导入 + 独立 JS 规则引擎） |
| `plugins/wasm_plugins/` | `wasm_plugins` | WASM ZIP 书源插件（独立 WASM 运行时） |
| `plugins/shared/` | — | 插件注册表、定义与通用漫画阅读辅助 |
| `plugins/definitions/` | — | 各内置插件的 `PluginDefinition` / 元数据 |

## 说明

- `kind=mihon_apk` 的 4 个扩展 APK 是第三方 Mihon 扩展，其源码归各自上游作者所有，本仓库仅分发经校验的构建产物与索引元数据。
- `kind=builtin` 的自研插件源码在本仓库 `plugins/` 下，与应用内实现保持一致；仅作只读目录展示，应用不会从此仓库下载自研插件包。
- 应用只会使用身份、包名、入口类、扩展 ID 与 APK 签名证书 SHA-256 均在内置允许列表内的扩展；索引与 APK 均校验 SHA-256 与大小，更新只允许更高 `versionCode`。
