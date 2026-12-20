# jbounds (Tai-e Bounds)

基于 **指针分析 + 扩展 Octagon 抽象解释 + 定向 BV32 符号执行** 的 Java 数组越界静态检测工具，构建于 [Tai-e](Tai-e/) 0.5.5-SNAPSHOT、[JavaSMT](https://github.com/sosy-lab/java-smt) 与 [Z3](https://github.com/Z3Prover/z3) 之上。

[直观能力展示](#直观能力展示) · [工作原理](#工作原理) · [快速开始](#快速开始) · [命令行用法](#命令行用法) · [综合效果](#综合效果一览) · [完整技术报告](docs/report.md)

---

## 核心特性

- **自动扩展的 Octagon 数值域**：在保留多项式时间 DBM 闭包的前提下，自动从乘除法与自然循环步长中提取倍数维度（如 `j = 2i`、`p += 2`、`a.length / 2`），无需线性规划求解器即可证明交错访问与倍速循环安全。
- **堆感知与稀疏化过程间分析**：流敏感、上下文敏感（`k`-CFA）指针分析配合 `HeapCell + AccessPath` 混合字段抽象、按语句活跃度动态压缩 DBM 布局、带类型异常控制流与空引用分支精化。
- **定向 BV32 符号执行与真实 JVM 重放**：仅对前两阶段未决的 `UNKNOWN` 目标做反向可达性剪枝和 32 位位向量求解；找到越界时自动生成可读 Java 复现代码，并可在隔离子 JVM 中校验异常类型、行号与调用栈。
- **开箱即用的 CLI 与交互式报告**：`./jbounds` 自动以 `-g` 编译 `.java` 源码并静默框架内部日志，输出彩色终端诊断与零外部依赖的单文件 HTML 报告（基于 `javac` AST 精确高亮下标表达式）。

---

## 直观能力展示

### 1. 三类典型场景

| 场景 | 代表代码（来自 [showcase/src](showcase/src/)） | jbounds 结论 |
|---|---|---|
| **循环步长与倍数关系** | `StereoMixer.split`：`for (int i = 0; i < frames; i++, p += 2)`，`frames <= pcm.length / 2`，读取 `pcm[p]` 与 `pcm[p + 1]` | **Stage 2 证明 `SAFE`**（自动推断 `p = 2i`，无需 SMT） |
| **同一行在不同上下文分化** | `EventJournal.Page.seal`：`words[next] = checksum;` | `command` → **`SAFE`**；`legacyEncode` → **`UNSAFE`（JVM 验证）**；`encode` → **`UNKNOWN`** |
| **32 位整数溢出构造反例** | `TileCodec.legacyLast`：`if (offset < 0 \|\| offset + 3 >= stream.length) return 0; return stream[offset + 3];` | **Stage 3 检出 `UNSAFE`**，自动生成 `TileCodec.legacyLast(new int[2], 2147483645)`（`offset + 3` 回绕为 `-2147483648`，**JVM 验证通过**） |

### 2. 交互式 HTML 报告预览

运行 `./jbounds showcase/src --verify --smt-steps 3000 --smt-loops 48 -o report.html` 可生成单文件交互报告，支持按状态/阶段/类名筛选、展开按调用上下文分组的详情抽屉，以及源码视图中的行内 AST 精确定位：

![交互式 HTML 报告总览与上下文展开抽屉](docs/images/report-overview.png)

![源码视图与行内 AST 精确高亮](docs/images/report-source-view.png)

### 3. 终端诊断输出预览

```text
━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
  Tai-e Bounds · src  (79 array accesses)
  [████████████████████████████████████]  4 UNSAFE  3 UNKNOWN  72 SAFE  0 UNREACHABLE  0 NOT_COVERED
  Stage 2 (Octagon): 63 SAFE  │  Stage 3 (SMT): 9 SAFE, 4 UNSAFE (4/4 JVM verified)
━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

✖ ERRORS · UNSAFE (4)

  [UNSAFE] #1 EventJournal$Page.seal  showcase/src/EventJournal.java:30 (stmt #9) [VERIFIED]
    29 │             words[0] = next - 2;
    30 │             words[next] = checksum; // legacy path can run out of trailer space
       │             ^^^^^^^^^^^ write: index = 3, length = 3 (上界越界 (index >= length))
    Repro:   EventJournal.legacyEncode(3, 0, new int[1]);
    Stack:   EventJournal.legacyEncode:94 -> EventJournal$Page.seal:30
    Contexts: 1 UNSAFE, 1 UNKNOWN, 1 SAFE (3 total)

  [UNSAFE] #4 TileCodec.legacyLast  showcase/src/TileCodec.java:131 (stmt #11) [VERIFIED]
    130 │         if (offset < 0 || offset + HEIGHT - 1 >= stream.length) return 0;
    131 │         return stream[offset + HEIGHT - 1]; // BUG: the guard itself can wrap
        │                ^^^^^^^^^^^^^^^^^^^^^^^^^^^ read: index = -2147483648, length = 2 (负下标越界 (index < 0))
    Repro:   TileCodec.legacyLast(new int[2], 2147483645);

✓ SAFE (72)  [Stage 2 Octagon: 63, Stage 3 SMT: 9]
  Proved by Stage 3 SMT: TileCodec.sample:62, TileCodec.blit:72, TileCodec.blit:73, TileCodec.cycle:87, ...
```

---

## 工作原理

工具采用互补的三阶段流水线：**抽象解释做上近似（快速证明大多数安全访问）+ 有界符号执行做下近似（对剩余未决点搜索精确反例并在完备枚举下补充安全证明）**。

```text
Java 源码 / 字节码 (.java / .class / .jar)
        │
        ▼
Stage 1 · 流敏感、k-CFA 指针分析与带类型异常流
        │
        ▼
Stage 2 · 稀疏扩展 Octagon 数值抽象解释
        ├── SAFE / UNREACHABLE / NOT_COVERED
        └── 剩余 UNKNOWN
                │
                ▼
        Stage 3 · 目标导向 BV32 符号执行 (JavaSMT + Z3)
                ├── SAFE    (全路径完备 UNSAT)
                ├── UNSAFE  (具体越界输入 ──▶ --verify 隔离子 JVM 重放验证)
                └── UNKNOWN (截断 / 外部对象 / 未建模操作)
```

### 结论状态说明

| 状态 | 含义 |
|---|---|
| `SAFE` | 证明全部可达执行路径均满足 `0 <= index < array.length`（由 Stage 2 抽象解释或 Stage 3 完备 BV32 枚举得出） |
| `UNSAFE` | Stage 3 求出具体越界输入模型；开启 `--verify` 时在隔离子 JVM 中校验异常类型、源码行号与调用栈 |
| `UNKNOWN` | 既未证明安全也未找到可复现越界（如抽象域表达力不足、外部对象/未建模调用、循环或步数预算截断） |
| `UNREACHABLE` | 所属方法已被分析，但在所有已分析上下文中均无法到达该语句 |
| `NOT_COVERED` | 所属方法未进入任何分析上下文（例如未从选定 `--entry` 可达），不计入安全证明 |

---

## 快速开始

### 环境要求

- **JDK 17**（源码编译、`javac` AST 定位与运行分析器均需 JDK 17；Linux/macOS 或 Docker 容器环境）
- 若在 Windows 宿主机开发，可使用项目配套的开发镜像 `sa-labs-dev:latest`（或 `start-dev.bat`）进入容器执行构建与分析。

### 构建

```bash
# 构建包含依赖的 Tai-e fat JAR，并自动准备 Z3 原生库目录 Tai-e/build/smt-native
make build

# 已有 Gradle 依赖缓存时可离线快速构建
make build GRADLE_FLAGS="--offline --max-workers=4 --no-daemon"
```

### 运行示例

```bash
# 1. 直接分析单个 .java 文件或整个源码目录（自动编译、自动探测入口、不产生 ./output 残留）
./jbounds examples/BoundsDesign.java --verify

# 2. 分析整个项目目录并导出单文件交互式 HTML 报告
./jbounds showcase/src --verify --smt-steps 3000 --smt-loops 48 -o build/report.html

# 3. 显式指定入口方法（支持多个入口）与已编译类目录
./jbounds build/classes --sources src -e com.example.App.main,com.example.App.handle -o build/report.html

# 4. 仅运行前两阶段（关闭 SMT，毫秒级完成）
./jbounds examples/BoundsDesign.java --no-smt
```

---

## 命令行用法

```text
jbounds <files-or-dirs...> [options]     分析 .java 源码、.class 目录或 .jar 文件
jbounds view <report.tsv> [options]      将已有 TSV 报告重新渲染为终端输出或 HTML
jbounds verify <cp> <witnesses.tsv>      在隔离子 JVM 中重放已有反例 TSV 文件
```

### 常用选项

| 分组 | 选项 | 默认值 | 说明 |
|---|---|---|---|
| **输入与入口** | `-m, --main <Class>` | 自动检测 | 指定程序主类 |
| | `-e, --entry <spec>` | `auto` | 入口策略：`auto`、`all` 或 `Class.method[,Class.method...]`（可重复传 `-e`） |
| | `--classes <C1,C2>` | 全部加载类 | 仅分析类路径中指定的类 |
| | `--cp <classpath>` | 空 | 编译与分析所需的额外依赖类路径 |
| | `--sources <dirs>` | 自动推断 | 分析已编译字节码时，指定源码目录以启用 AST 精准高亮 |
| **分析精度与预算** | `--mode <name>` | `full` | Stage 2 数值域：`interval` / `octagon` / `scales` / `no-stride` / `full` |
| | `-k <n>` | `3` | 调用点上下文敏感深度（`k`-CFA） |
| | `--no-smt` / `--no-inter` / `--no-fields` | 均开启 | 分别关闭 Stage 3 SMT、过程间分析或堆字段数值传播 |
| | `--closed-world` | 关闭 | 闭世界类层次分析（检测到 `invokedynamic` 时自动退回开放世界） |
| | `--max-contexts <n>` | `4096` | 过程间方法上下文预算（超限时保守回退逐方法分析） |
| | `--smt-loops` / `--smt-depth` / `--smt-steps` / `--smt-timeout` | `64` / `12` / `20000` / `3000` | Stage 3 循环回边、调用栈深度、步数预算与单目标 Z3 超时（ms） |
| **验证与输出** | `--verify` | 关闭 | 在 512 MiB 隔离子 JVM 中重放验证全部 SMT 反例 |
| | `-o, --html <file>` | 不输出 | 导出单文件交互式 HTML 报告 |
| | `--tsv <file>` | 临时目录 | 保留原始 TSV 三件套（`.tsv`、`.contexts.tsv`、`.witnesses.tsv`） |
| | `--all` / `--no-terminal` / `--color <auto\|always\|never>` | 关闭 / 开启 / `auto` | 控制终端详略与 ANSI 配色 |
| | `--fail-on-unsafe` / `-v, --verbose` | 关闭 | 发现 `UNSAFE` 时返回退出码 `1`；或打印 `javac`/Tai-e 完整日志 |

### 常用 `make` 目标

```bash
make test       # 编译并运行全量回归测试（数值、过程间、堆/路径、异常、空引用、SMT、边界守卫与 CLI）
make showcase   # 运行 3 组综合库（79 访问点）的 9 配置消融实验 + 跨模块导出应用 LoopStation
make report     # 生成五组核心样例的汇总 HTML 报告 build/report.html
make benchmark  # 在预热 JVM 中测量两阶段与三阶段的求解耗时与堆内存分配
```

---

## 综合效果一览

### 1. 综合场景对照（[showcase/src](showcase/src/)：3 个模块、471 行、79 个数组访问点）

三组可执行程序覆盖双声道音频混音（`StereoMixer`）、带异常回滚的事件日志（`EventJournal`）和 8×4 打包位图编解码（`TileCodec`），刻意保留 4 处旧版越界缺陷。在同一批 79 个访问点上的消融结果如下（详见 [showcase/README.md](showcase/README.md)）：

| 配置 | 音频 / 27 | 日志 / 27 | 图像 / 25 | SAFE | UNSAFE | UNKNOWN |
|---|---:|---:|---:|---:|---:|---:|
| `interval`（区间域） | 0 | 3 | 5 | 8 | 0 | 71 |
| `octagon`（标准 Octagon） | 8 | 23 | 14 | 45 | 0 | 34 |
| `no-stride`（无循环步长推断） | 24 | 23 | 14 | 61 | 0 | 18 |
| `intra`（关闭过程间） | 24 | 17 | 14 | 55 | 0 | 24 |
| `no-fields`（关闭字段追踪） | 26 | 18 | 14 | 58 | 0 | 21 |
| `full`（`K=3`，仅 Stage 1+2） | 26 | 23 | 14 | 63 | 0 | 16 |
| **`full + SMT`（`K=3` + JVM 重放）** | **26** | **23** | **23** | **72** | **4** | **3** |

- 79 个访问点中 **76 个给出确定结论（96.2%）**，4 处预埋缺陷（奇数采样、校验和尾部越界、算术右移负下标、守卫加法 32 位回绕）**全部检出并通过隔离子 JVM 验证**。
- 注：上述样例为项目自编综合程序，用于清晰展示各项技术能力的边际贡献，不直接代表真实大型开源项目的检出比例。

### 2. 对自身分析器源码的自分析

关闭 SMT 直接分析本工具全部 33 个源文件（121 个类、269 个数组访问点）：

```bash
./jbounds src/main/java/bounds --entry bounds.BoundsCli.main,bounds.BoundsAnalysis.analyze --max-contexts 8192 --no-smt
```

- 在 `K=3` 下共展开 **7,768 个数值上下文**，依靠按语句活跃度压缩 DBM 布局，平均峰值维度仅 **3.01**、最大峰值仅 **28**（全程未触及 48 维上限）。
- **231 / 263** 个已覆盖访问点由 Stage 2 直接证明 `SAFE`（6 处为未选入入口的方法标为 `NOT_COVERED`）；仅余的 32 处 `UNKNOWN` **全部集中在 `Octagon.java` 自身**（二维矩阵展平下标 `d[i * n + j]` 的二次乘积项、配对位运算 `i ^ 1` 及跨对象布局等长不变式），其余 32 个源文件中的所有已覆盖数组访问均 100% 证明安全。

---

## 仓库结构与深入文档

```text
.
├── jbounds                  # 单入口 CLI 启动脚本
├── src/main/java/bounds/    # 分析器全部 33 个核心源码（Stage 1/2/3 + AST 定位 + CLI + 报告）
├── src/main/resources/      # 单文件 HTML 交互报告模板
├── showcase/                # 综合工作负载（StereoMixer / EventJournal / TileCodec / LoopStation）
├── examples/                # 数值域、过程间、堆字段、异常、空引用与 SMT 专项用例集
├── tests/                   # 自动化回归脚本、边界守卫测试与断言校验器
├── scripts/                 # 构建、综合演示与性能基准脚本
├── docs/
│   ├── report.md            # 完整项目技术报告（设计原理、推导、可靠性与全量实验）
│   └── images/              # HTML 报告截图
└── Tai-e/                   # 随附的 Tai-e 0.5.5-SNAPSHOT 框架副本
```

### 深入阅读

- **[docs/report.md](docs/report.md)**：完整技术报告——详细阐述扩展 Octagon 数学表示与步长推断、混合堆与稀疏维度管理、BV32 定向符号执行与隔离 JVM 重放、真实 Java 语义可靠性设计、全量消融与性能评测以及局限性分析。
- **[showcase/README.md](showcase/README.md)**：综合样例的复现命令、建议演示路径与 3 处剩余 `UNKNOWN` 的逐点分析。

---

## 框架与参考

- [Tai-e](Tai-e/)：随附的 Tai-e 0.5.5-SNAPSHOT 框架副本，保留上游 [COPYING](Tai-e/COPYING)、[COPYING.LESSER](Tai-e/COPYING.LESSER) 与 [引用信息](Tai-e/CITATION.bib)。
- SMT 求解后端：[JavaSMT 6.0.0](https://github.com/sosy-lab/java-smt) 与 [Z3 4.15.4](https://github.com/Z3Prover/z3)。
- 数值抽象域参考：[The Octagon Abstract Domain](https://perso.lip6.fr/Antoine.Mine/publi/article-mine-HOSC06.pdf) 与 [An Improved Tight Closure Algorithm for Integer Octagonal Constraints](https://arxiv.org/abs/0705.4618)。
