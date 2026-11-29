# ETCOS Push

Minecraft **26.3（1.26.5）Fabric** 服务端模组自动推送：玩家进服后自动把服务端 `mods/` 里的模组同步到客户端，客户端落盘后无需重启即可生效。

- **服务端 jar 与客户端 jar 是同一个文件**，两边都放 `mods/` 即可。
- 协议 **v2**，两端必须同时使用 `1.26.6+26.3`。

## 功能

| 能力 | 说明 |
| --- | --- |
| 自动推送 | 进服后服务端扫描 `mods/`，客户端缺失或版本不同的模组按序推送 |
| 进度条 | 蓝色 BossBar 实时显示：`2/5 · 45% · 8.4 MB/s · 剩余 12 秒`（速度 + 剩余时间） |
| 断线重推 | 推送中途掉线会立即关闭文件句柄并清理 `.part`；**再次进服自动重新校验、重新推送**，不会“中断一次就永远不推” |
| 相同即跳过 | 客户端已有 SHA-256 完全相同的 jar 才跳过；只按文件名相同不算 |
| 旧版自动替换 | 同名旧版推送时自动改名为 `名字-旧时间戳.bak` 备份，不覆盖成乱码 |
| 兼容性预检 | 推送前校验 `fabric.mod.json` 的 `depends`（minecraft / fabricloader / java 版本谓词）与依赖闭包；客户端装不了的模组**直接跳过**，并写明跳过原因，绝不把客户端推崩 |
| OP 专属 | `opOnly`（默认 `registrationlist`）只发给达到 `opOnlyMinLevel` 的 OP |
| 超大跳过 | 单个模组超过 `maxFileSizeMb` 跳过，日志告警 |
| 安全断开 | 客户端收包异常、服务端断开、断线时全部清理会话，不崩游戏 |

## 配置

服务端 `config/etcos-push.json`（不存在则首次启动自动生成）：

```json
{
  "versionStrict": true,
  "opOnlyMinLevel": 2,
  "chunksPerTick": 4,
  "maxFileSizeMb": 64
}
```

## 构建

### 本地（离线，不需要 Gradle / Loom / 联网）

```bash
bash build.sh
# 产物：build/etcos-push-1.26.6+26.3.jar
```

依赖放在 `../registrationlist/libs`（可用环境变量 `ETCOS_LIBS=路径` 覆盖）：Minecraft 26.3 client jar、Fabric Loader 0.20.1、Fabric API 0.167.0+26.3 及 gson / slf4j / brigadier / authlib / datafixerupper / fastutil / netty / jspecify。

### GitHub Actions（推荐）

推送代码后自动触发 `.github/workflows/build.yml`：

1. 安装 JDK 25（Temurin）
2. 从 Mojang / Fabric / Maven Central 下载上述依赖（URL 已验证可用）
3. `bash build.sh` 离线编译打包
4. 上传 `etcos-push-jar` 构件 —— 在仓库 **Actions → Build → 最后的 run → Artifacts** 里下载

## 安装

1. 服务端 `mods/` 放入 `etcos-push-1.26.6+26.3.jar`，启动一次生成配置。
2. 客户端 `.minecraft/mods/` 放入**同一个 jar**。
3. 进服后自动同步；两端版本不一致时会提示“协议过旧，请更新到 1.26.6+26.3”。

## 1.26.6+26.3 修复内容

- 进度条增加实时速度与剩余秒数（不足 1 秒显示“计算速度中…”）。
- **修复推送中断后再次进服不再推送**：客户端原来从不断线清理、`.part` 文件句柄在 Windows 上残留导致下次进服无法创建临时文件而永久中止；现在断线即清理、新握手先清理、同 id 残留句柄先关闭、临时文件名冲突自动加时间戳兜底。
- 协议升级 v2，Info 上报客户端 `mod id / version / java / loader`，服务端据此做兼容预检。
- 客户端落盘前二次校验依赖，不满足就跳过该文件并计入“跳过不兼容”统计。
- `onJoin` 关闭旧会话防 BossBar 泄漏；大文件校验时间窗 6s → 120s。

## 许可

源码公开；`fabric.mod.json` 版权字段为 All Rights Reserved，商用请先联系作者。

## 1.26.6+26.3（Minecraft 26.3）

- 全量移植到 Minecraft 26.3：适配 authlib 10.0.77（`net.minecraft.server.players.NameAndId` 新构造签名）、brigadier 1.3.11。
- Fabric API 升级到 0.167.0+26.3，Fabric Loader 0.20.1，Java 25。
- 协议保持 v2，功能与 1.26.5+26.2 完全一致：速度/剩余秒数进度条、断线重推、按内容跳过、两阶段兼容预检。
- 已在 26.3 真实服务端启动验证：`推送模组 v1.26.6+26.3 初始化完成，协议 v2`、`Done`、预热扫描正常。
