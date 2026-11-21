# 模组兼容性测试工具（compat-test）

对 `run-client/mods` 与 `run-server/mods` 里的每个模组做“最小集”兼容性测试：只启用该模组和它声明的依赖（按端别展开），再启动开发服务端与开发客户端，让客户端用 quickPlay 直连进服，观察是否在进服后立刻被断开；断连时保存两端日志，最后生成中文报告。

NEB（本项目的 `notenoughbandwidth`）不在 `mods` 目录里，它由 `build/classes` 通过 classpath 加载，因此每个用例都天然带着它；`fabric-api` 与 `fabric-language-kotlin` 是基线依赖，也始终启用。

## 目录结构

```
compat-test/
├── extract.py              扫描两个 mods 目录，生成 meta.json
├── harness.py              测试主程序
├── report.py               由运行结果生成中文报告
├── templates/
│   ├── launch-client.args  客户端启动参数（JVM 参数 + 程序参数）
│   └── launch-server.args  服务端启动参数
├── meta.json               extract.py 生成（已 gitignore）
├── .gitignore
└── README.md
```

运行产物写到项目根目录的 `compat-reports/<runid>/`（已加入根 `.gitignore`）。

## 前置条件

1. 项目已构建：`gradlew build`（至少 `compileJava compileKotlin compileClientKotlin processResources` 要是最新的）。
2. Java 25（本项目 `targetJavaVersion = 25`）。默认依次尝试：
   - `F:\Java\zulu25.38.201-ca-jdk25.0.5.1-win_x64\bin\java.exe`
   - `C:\Users\28146\.jdks\azul-25.0.3\bin\java.exe`

   其他位置用 `--java <path>` 指定。
3. Python 3.9+（只用标准库，无需安装依赖）。
4. 端口 25565 空闲，且没有正在运行的开发客户端/服务端。
5. `run-client/mods`、`run-server/mods` 处于正常状态：只有 `.jar`，没有上次中断留下的 `.jar.disabled`。
6. Windows 环境，且有可用的图形渲染环境（客户端要真正进入主菜单并连接服务器）。

## 快速开始

```powershell
# PowerShell 5.1 建议先设置，避免中文输出乱码
[Console]::OutputEncoding=[System.Text.UTF8Encoding]::new($false); $env:PYTHONIOENCODING='utf-8'

# 1. 生成模组元数据（mods 目录有增删改后必须重跑）
python compat-test/extract.py

# 2. 只打印测试计划，不修改任何文件
python compat-test/harness.py --dry-run

# 3. 冒烟测试：只测 NEB 基线（不装任何第三方模组）
python compat-test/harness.py --baseline --post 30

# 4. 全量测试（约 47 个用例，每个 1~2 分钟，失败会重试）
python compat-test/harness.py --attempts 3 --post 40 --runid full-20261122

# 4b. 快速联调：全部模组一起装，连跑 N 次（不逐模组隔离，适合验证 NEB 自身改动）
python compat-test/harness.py --all --attempts 12 --repeat --post 40 --runid fix-verify-all

# 5. 生成中文报告
python compat-test/report.py full-20261122
```

`report.py` 不带参数时会列出已有的 runid。

## 参数说明

| 参数 | 默认值 | 说明 |
|---|---|---|
| `--only a,b` | 空（全部） | 只测指定 mod id，逗号分隔 |
| `--skip a,b` | 空 | 跳过指定 mod id |
| `--baseline` | 关 | 只跑 NEB 基线，不装第三方模组 |
| `--all` | 关 | 两个 mods 目录全部启用，只做“进服 + 观察”测试，不逐模组隔离 |
| `--all-except a,b` | 空 | 配合 `--all` 使用：这些 mod id 保持禁用，用于二分排查 |
| `--dry-run` | 关 | 只打印测试计划并退出，不改动 mods 目录 |
| `--attempts N` | 3 | 每个模组最多尝试次数；通过一次即停止 |
| `--post N` | 40 | 进服成功后继续观察的秒数 |
| `--startup N` | 180 | 服务端启动超时（秒） |
| `--join N` | 150 | 客户端进服超时（秒） |
| `--runid NAME` | 时间戳 | 报告子目录名：`compat-reports/<runid>/` |
| `--repeat` | 关 | 通过后仍继续跑满 `--attempts` 次，用于统计失败率 |
| `--no-neb` | 关 | 从 classpath 移除项目类，做“无 NEB”对照实验 |
| `--java PATH` | 自动 | 指定 `java.exe` |

## 判定规则

每次尝试的结果：

| 尝试结果 | 判定依据 |
|---|---|
| `PASS` | 服务端日志出现 `DevPlayer joined the game`，且观察窗口内没有断连 |
| `DISCONNECT` | 进服**之后**的客户端日志命中 `Client disconnected with reason` / `Internal Exception` / `Network Protocol Error` / `网络协议` / `Lost connection to the server`，或服务端出现 `DevPlayer lost connection`（仅统计结束进程前的日志）。模组自己请求 HTTP 产生的 `Read timed out`、`Connection reset` 之类不算断连 |
| `CRASH` | 客户端在 `run-client/crash-reports` 下生成了新的崩溃报告 |
| `CLIENT_EXITED` | 客户端在进服前就退出了 |
| `SERVER_FAIL` | 服务端没有到达 `Done (`，或启动过程中退出 |
| `ERROR` | 启动器异常（参数文件缺失等） |

单个模组的最终判定：

| 最终判定 | 含义 |
|---|---|
| `COMPATIBLE` | 首次尝试即通过 |
| `FLAKY_OK` | 首次断连/未进服，重试后通过 |
| `CONFLICT` | 从未通过，且出现过断连 |
| `CRASH` | 尝试均为崩溃，或从未进服且存在崩溃 |
| `NO_JOIN` | 从未进服，也没有断连特征 |
| `INVALID` | 服务端没起来，或日志里找不到 NEB（除非 `--no-neb`） |
| `SKIPPED` | 该模组已在其他用例中作为依赖、在它存在的所有端都验证通过 |

说明：

- “进服”只以服务端日志为准，避免客户端只连上 TCP 就被误判。
- 收尾时脚本会向服务端 stdin 写 `stop` 正常关服，关服过程产生的 `lost connection` 不计入断连。
- 玩家主动退出不会出现（进程由脚本控制），所以断连都是被动断开；日志原文会保留在报告里，可人工复核是网络层还是协议层原因。

## 输出结构

```
compat-reports/<runid>/
├── summary.json                本次运行的所有用例与判定
├── report.md                   report.py 生成的中文报告
└── 01-<modid>/
    ├── result.txt              本次用例的汇总（判定、启用/禁用的模组、每轮耗时）
    ├── client.log              最后一轮客户端日志
    ├── server.log              最后一轮服务端日志
    ├── client-k1.log           第 1 轮失败时的客户端日志（失败的轮次才有）
    ├── server-k1.log           第 1 轮失败时的服务端日志
    ├── excerpt-client.txt      客户端日志中与断连/崩溃/异常相关的行
    ├── excerpt-server.txt      服务端日志中相关行
    ├── launch-client.args      本轮实际使用的客户端启动参数
    ├── launch-server.args      本轮实际使用的服务端启动参数
    ├── client-stdout.log       客户端进程 stdout/stderr
    ├── server-stdout.log       服务端进程 stdout/stderr
    └── crash-*.txt             崩溃报告（如果游戏生成了）
```

`summary.json` 结构：

```json
{"runid": "full-...", "tests": [
  {"seq": 1, "target": "badpackets", "verdict": "COMPATIBLE",
   "dir": "compat-reports/full-.../01-badpackets", "sides": ["client"]}
]}
```

## 依赖闭包规则

- `fabric-api`、`fabric-language-kotlin`、`minecraft`、`fabricloader`、`java` 视为平台，永远启用。
- 目标模组声明的 `depends` 递归展开，**按端别**分别计算（客户端只考虑客户端存在的 jar，服务端同理）。
- 依赖 id 以 `fabric-` 开头（`fabric-api` 的子模块）时，视为已被基线满足。
- 依赖由某个 jar 的嵌套 jar（`META-INF/jars/`）提供时：宿主 jar 已在集合里就算满足，否则把宿主的顶层 id 加入集合。
- `breaks` 不参与闭包（它们都带版本约束），只在报告里备注。
- 某模组若在某次用例中作为依赖被启用并通过，且在它存在的所有端都验证过，则后续直接 `SKIPPED`。

测试顺序按“被依赖数”升序排列（消费者先测），所以 axiom、sodium、malilib、cloth-config 这类库通常排到最后并被跳过。

## 常见问题

**端口被占用 / 有残留游戏进程**

脚本启动前会自动结束命令行里带 `compat-reports/.../launch-*.args` 的 `java.exe`。如果仍有残留，手动关闭即可。

**中断后模组没有恢复成 `.jar`**

```powershell
Get-ChildItem run-client\mods,run-server\mods -Filter *.jar.disabled -File |
  Rename-Item -NewName { $_.Name -replace '\.jar\.disabled$', '.jar' }
```

脚本在 `finally` 里一定会恢复，但强杀 Python 进程时可能来不及执行。

**新增/删除了模组后测试结果不对**

重新运行 `python compat-test/extract.py` 生成新的 `meta.json`。

**报告里出现“兼容（首次不稳定，重试后进入）”**

`FLAKY_OK` 在历史上是 NEB 自身在 configuration→play 切换时约 8% 概率断连（`网络协议错误`）造成的。该问题已在 `Aggregation.offer` 里修复（终端包不再走聚合），并在本工具的 `--all` 复测里验证。如果重新出现这类断连，先确认 `gradlew build` 已包含最新代码（`build/classes` 是 harness 的 classpath 来源）。

**全模组一起跑时服务端 5 秒内退出（`SERVER_FAIL`）**

常见于 `better-fabric-console` 在开发环境 classpath 下与 configurate/kyori 的版本冲突，报 `NoSuchFieldError ... OptionSchema SCHEMA`。这是第三方模组的间歇性问题，与 NEB 无关；harness 会自动重试，必要时用 `--all-except better-fabric-console` 排除后继续。

**客户端在加载界面崩溃（`Missing uniform Globals`）**

这是 Minecraft 26.2 自身的启动竞态（首帧渲染前图集动画已开始上传），模组多、启动慢会放大。规避方式已独立成单独模组 `TextureAtlasRaceFix`（与本仓库相邻的 `../TextureAtlasRaceFix`），NEB 只保留终端包修复；测试时把 `textureatlasracefix-1.0.0.jar` 放进 `run-client/mods` 即可。若日志里仍出现且该模组已安装，先确认它确实被加载。

**启动参数模板失效（移动了项目目录 / 重装了 Gradle 缓存）**

`templates/*.args` 里是绝对路径，来自本工作区一次成功的 Loom 开发启动。结构是：每行一个参数，其中 `-cp` 单独一行、下一行是加了引号的整串 classpath，最后是主类与程序参数。若路径变化，可运行 `gradlew runClient --info` / `gradlew runServer --info`，在输出里找到 `Starting process 'command ...'` 的完整命令行，按同样结构重建；客户端程序参数末尾必须保留 `--quickPlayMultiplayer 127.0.0.1:25565`。

## 已知限制

- 只验证“能否进服 + 进服后 40 秒内是否稳定”，不覆盖游戏内玩法、长时间运行和退出流程。
- 判定完全基于日志文本；如果某个模组在进服后静默损坏数据但不打印日志，本工具发现不了。
- 依赖闭包按 `fabric.mod.json` 声明计算，不处理“软依赖/可选依赖”在运行期动态加载的情况。
- 需要独占 25565 端口和图形界面，不能在无显示环境跑。
