# pixivic 离线回归测试

虾萌 ShareMoe（`m.pixivic.com`，来源 id `pixivic`）动态插件的离线夹具与断言测试，不联网。

## 运行

先在本仓库根目录构建应用（生成 host classes，位于 `app/shared` 的 Android 编译产物）：

```powershell
. .\tools\dev.ps1
Build
```

然后运行：

```bash
python -I .agents/cache/thirdpart-plugin-repo/tests/pixivic/run_tests.py \
  --host-classes "E:/Projects/vbz/build/artifacts/CompiledJvmArtifact/sharedandroiddebug/kotlin-output"
```

也可以通过环境变量 `VBZ_HOST_CLASSES` 指定 host classes。脚本会优先寻找 JDK 25（host
classes 由 Java 25 编译），用 `kotlinc` 编译 `plugins/pixivic/` 与测试源码后运行
`PixivicOfflineTestKt`，输出 `ALL PASSED: 20 tests`。编译产物在 `tests/pixivic/build/`（已忽略，不提交）。

## 夹具来源

`fixtures/` 下为脱敏后的真实响应或有意构造的边界样本：

- `ranks.json`：真实 `/ranks?date=2026-12-25&mode=day&page=1&pageSize=30` 响应裁剪（1 条
  `ad_image` 广告、6 条可见作品、1 条 `sanityLevel=7` 受限作品）。
- `ranks_empty.json`：真实无数据响应（仅有 `message`，没有 `data`）。
- `ranks_restricted.json`：以真实条目字段为基础合成，覆盖 `xrestrict=1`、`sanityLevel=7`。
- `ranks_malformed.json`、`ranks_data_object.json`：畸形 JSON / `data` 非数组样本。
- `wallpapers_desktop.json`：真实 `/pixiv/wallpapers/desktop/artworks` 响应裁剪。
- `spotlights.json`：真实 `/spotlights?page=1&pageSize=...` 响应（12 条）。
- `spotlight_illustrations.json`：真实 `/spotlights/12341/illustrations` 响应（1 条广告 +
  14 条作品，其中 3 条 `sanityLevel=7`）。

## 覆盖范围

排行日期回退与分页游标、空/畸形响应容错、公开内容过滤（仅 `illust`/`manga`、非 R-18、
`sanityLevel<=6`）、官方图片镜像改写与精确域名白名单、remoteId/游标编解码校验、文本清洗、
metadata/能力/注册表校验、壁纸与专题分类、详情/章节/阅读器（缓存复用、图片仅内存）、
401/403/404/408/429/5xx 错误映射、官方 Web 入口。
