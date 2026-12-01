# SmartMaid PR #1 修复计划验收记录

更新：2026-11-29（Asia/Shanghai）

## 结论与范围

本地隔离分支 `fix/pr1-review` 已按获批计划完成 A–F 的代码、回归测试与本机验证；**没有推送、更新 PR、修改分支保护或合并**。本报告记录的源码受测提交为 `394818096105cc70d6e146ff8e374525bf48d015`，基于 `9e5034c43aca342dd3287fc154f755772d85badd`；PR base 为 `c7094701bea239a2ea8eb9033ee2cec3f206b1a5`。

最终只读核对时，GitHub PR #1 仍为 OPEN、MERGEABLE/CLEAN，远端 head 仍是旧提交 `9e5034c43aca342dd3287fc154f755772d85badd`，base 为 `c7094701bea239a2ea8eb9033ee2cec3f206b1a5`，`statusCheckRollup` 为空。因此下列结果是**本地候选分支**的证据，不是远端 PR 检查；PR 本身尚未包含本轮修复。合并建议保持“需修改后合并”，直到维护者有权限地更新 PR 并取得所需检查及风险验收。

## 计划项

| 项 | 状态 | 结果 |
|---|---|---|
| A Loader 下限 | PASS | 26.2/26.3 的构建默认与元数据最低值为 Fabric Loader `0.19.5`；实际 `runtimeClasspath` 两版都选中 `0.19.5`。保留 Fabric Language Kotlin `1.14.2+kotlin.2.4.21` 与 Kotlin `2.4.21`。低于下限的覆盖值此前已验证被构建拒绝。 |
| B 长期任务轮次 | PASS | 成功的 LONG 项保留同一个队列项/ID，但按原构造上下文建立新 runtime；清除前轮 progress/start 状态，回归覆盖重新调度、失败隔离、回调改换 current 与重跑上限。`MAX_ATTEMPTS=3` 未改变。 |
| C 提升/停止生命周期 | PASS | 统一 managed activation，保护挂起和当前任务资源，避免停止未启动/不相关任务；修复重复任务 ID、满队列即时任务、暂停中的脚本子任务释放与完成回调重入边界；存档中重复/缺失 ID 会重映射，单条任务工厂普通异常不会中止整段恢复。 |
| D 桥接输入 | PASS | `/maidai`、结构化/旧式 WS 与菜单入口共享严格解析/参数验证；idless 请求使用独立相关 ID，错误输入不进入业务路径，脚本普通任务在引用解析后验证参数。WS 鉴权、默认禁用、ACK、TLS 与白名单策略未放宽。 |
| E 快照事务 | PASS | 选源固定一次；读取/结构损坏 fail-closed；完整 equipment/inventory 区段必需；有界读回保护复制后与常规保存的新快照；插入后才提交 `.latest`，失败回滚及清理不破坏已选历史。合成 41 格组件背包 + 21 条队列占用 `3,357,198` bytes，使用 8 MiB NBT budget；注册表绑定的真实物品组件包仍需实机存档验收。 |
| F1 行尾 | PASS | `.gitattributes` 仅针对计划列出的 wrapper 和五个既有 CRLF 噪声文件；重新检出验证 POSIX wrapper 为 LF、批处理为 CRLF；JSON 语义不变。当前 base→候选分支 `git diff --check` 为 0。 |
| F2 构建/校验器/CI | PASS（本机）；NOT RUN（托管 CI） | 本机两版 clean build、Loader 解析和最终 JAR/JUnit 校验全部通过。GitHub Actions workflow 已添加并固定 action commit SHA，但未推送，因而没有 hosted run。 |
| F3 文档/实机 | PASS（文档与隔离专服 smoke）；BLOCKED/NOT RUN（客户端/玩家验收） | 依赖与 WS 安全文档已核对/同步；最终两个安装 JAR 均在 loopback-only 专用服加载并正常停止。没有客户端 GUI/真实世界玩法证据。 |
| G 可选项 | NOT RUN | 按计划单独跟踪，未混入 A–F 修复。 |

## 最终构建和产物证据

受测 checkout：`394818096105cc70d6e146ff8e374525bf48d015`；JDK `25.0.5.1`；Gradle Wrapper `9.9.1`；Kotlin `2.4.21`。两次构建在 Windows 本地隔离工作区分别执行：

```bash
bash ./gradlew --offline --no-daemon --console=plain clean build dependencyInsight --configuration runtimeClasspath --dependency net.fabricmc:fabric-loader
bash ./gradlew --offline --no-daemon --console=plain clean build dependencyInsight --configuration runtimeClasspath --dependency net.fabricmc:fabric-loader -Pmc_series=26.3 -Pminecraft_version=26.3 -Ploader_version=0.19.5 -Ploom_version=1.18.4 -Pfabric_api_version=0.161.0+26.3
```

两版均为 `BUILD SUCCESSFUL`（26.2：55 秒；26.3：56 秒），实际 Loader 为 `0.19.5`。产物检查器逐一验证二进制/源码 JAR 配对、Fabric 元数据系列与依赖、未展开占位符、JUnit XML、要求的回归套件、失败/错误/跳过计数及 SHA-256。每版 **23 suites / 133 tests / 0 failures / 0 errors / 0 skipped**。

| 版本 | 二进制 JAR SHA-256 | 源码 JAR SHA-256 | 证据目录 |
|---|---|---|---|
| 26.2 | `9c11c552b2a9da36e426d76afe0ef8afd2016f12d91c465fbd8177d5690e224b` | `e0014bdd83b9f6f3d19e32da38b30262f7f450d07a6313ff7e154e1dce95b2ce` | 本地未跟踪目录 `SmartMaid/build-evidence-final/26.2/` |
| 26.3 | `d55d2cee316d291f56f54cf79625bb7d170d933196615f890f8b11cb98ca720f` | `887f70e584767f956292d8c21e73b6c7b17292684e21d5291ac9ace825fc2047` | 本地未跟踪目录 `SmartMaid/build-evidence-final/26.3/` |

每个目录含 `gradle.log`、`verification.log`（含解析元数据、JUnit 套件/用例名、计数及哈希）、`SHA256SUMS`、测试 XML 和两个 JAR。集中定向回归命令分别选择任务/队列，以及快照/桥接/WS/菜单测试；均 exit 0。`python -B -m unittest SmartMaid.tools.test_verify_build_artifacts -v`：7/7 通过。改动后的整体验证日志在上述两个目录。

## 隔离专用服务器 smoke

使用上表**最终 JAR**，Fabric Loader `0.19.5`，分别启动 Minecraft 26.2 / 26.3 临时专服；`server-ip=127.0.0.1`、`server-port=0`，WS/file bridge 顶层保持禁用。两版日志均包含对应 Minecraft/Loader 启动、`Smart Maid initialized`、`Done (` 与 `Stopping server`，Java 进程 exit 0；没有桥接连接。完整日志保存在本地未跟踪目录 `SmartMaid/build-evidence-final/26.2/standalone-server-smoke.log` 和 `SmartMaid/build-evidence-final/26.3/standalone-server-smoke.log`，不随源码提交分发。

该 smoke 只证明最终安装 JAR 能在相应专服加载与退出；**不证明玩家召唤、GUI、导航/战斗、任务运行或存档跨重启**。

## 评审闭环与未完成验收

独立 reviewer `repair-review` 在 m01377 提出 3 项 Important，本分支以先红后绿测试完成一轮修复：暂停/恢复资源生命周期；满短队列时即时任务不取消当前任务且走正确启动路径；恢复保留“当前项 + 满队列”，修复 ID 冲突并隔离单条工厂异常。另覆盖常规快照写入预算、idless bridge ID、菜单严格 JSON、解析后脚本参数验证。随后 26.2/26.3 全矩阵均绿。按执行流程不进行第二次 reviewer 循环；以 RED→GREEN 和最终全矩阵作为该轮修复门槛。

**延后 Minor（未混入本轮修复）：**

1. 独立 reviewer 建议把 `MaidWsSessionTest` 与 `MaidWsPolicyTest` 也列为 verifier 的必需类名。当前本轮实际 JUnit 结果两套都存在并通过，但 verifier 默认的必需类名列表没有逐项锁定它们；这是未来套件删除可能漏检的低风险缺口。
2. `ScriptTask` 的 query/harvest 专用解析分支与通用参数验证的覆盖/错误策略仍有差异；需单独界定兼容输入及 fail-continue 语义后补测。
3. reviewer 对共享坐标解析器的数值缩窄提出建议；当前计划以位置数组恰好三项及拒绝非法/部分 build block 为门槛，本轮未扩展坐标协议。

**BLOCKED / NOT RUN，不得当作 PASS：** hosted GitHub Actions（候选分支未推送，远端 PR 仍无 checks）；客户端 GUI/Shift+E 与真实客户端游戏玩法；`collect` 实际后续轮次、`guard` 第四次重跑、跨维度召唤及重启存档；真实非 OP/非房主第二角色的菜单越权测试；真实旧发行版存档迁移；专服 30 分钟长稳和 26.3 完整 GUI 矩阵。以前的 26.2 合成快照/旧档与历史 PASS/FAIL 仍按原日期留存，不被本轮纯 JVM 或启动 smoke 改写。

**远端与工作区状态：** PR #1 仍 OPEN/MERGEABLE，远端 head 未变化；本地修复提交 `394818096105cc70d6e146ff8e374525bf48d015` 尚未推送。最终 JAR 与验收报告保留在本地隔离工作区，构建证据目录未纳入源码提交。维护者需要决定是否将本地分支集成到 PR，并安排上述受限实机/权限验收。没有执行推送、PR 修改、分支保护修改或合并。
