# Tai-e Bounds

基于 Tai-e 的三阶段 Java 数组越界检查器，结合**抽象解释**与**定向符号执行**：

1. **流敏感、上下文敏感指针分析**：解析对象身份、字段别名与调用目标；
2. **扩展 Octagon 数值抽象解释**：为每个方法上下文按需选择维度，用带倍数维度的整数 Octagon 证明安全（尤其是含循环和递归的程序）；
3. **定向 32 位位向量符号执行 + SMT 求解（JavaSMT / Z3）**：只针对前两阶段剩余的 `UNKNOWN` 访问点进行反向可达剪枝与路径敏感求解，构造具体越界反例（`UNSAFE`），并在路径完整枚举且语义建模完备时补充安全证明（`SAFE`）；支持在隔离的子 JVM 中重放验证反例。

```text
Java 程序
    │
    ▼
Stage 1 · 流敏感、上下文敏感指针分析（默认 K=3）
    │
    ▼
Stage 2 · 扩展整数 Octagon 数值抽象解释（上近似）
    │
    ├── SAFE         （已证明 0 <= index < array.length）
    ├── NOT_COVERED  （所属方法没有分析上下文）
    ├── UNREACHABLE  （方法已分析，所有上下文均未到达该语句）
    └── UNKNOWN
            │
            ▼
Stage 3 · 定向 BV32 符号执行 + Z3 SMT（下近似 / 有界完备枚举）
            │
            ├── UNSAFE   找到具体越界输入（可选隔离 JVM 重放验证）
            ├── SAFE     无循环/有界路径完整枚举且全部 UNSAT
            └── UNKNOWN  预算截断、超时或存在未建模操作
```

两类技术形成互补：抽象解释擅长通过循环不变式和过程间摘要快速证明安全；符号执行通过 32 位精确整数语义和路径敏感数组建模寻找真实越界，并消解 Octagon 无法表达的非循环关系（如三变量和、同余、数组元素读写与位运算）。

## 运行

依赖 JDK 17、Bash、GNU Make 和 Gradle Wrapper。首次构建需要下载 Gradle 和依赖（包含 JavaSMT 6.0.0 与 Z3 4.15.4 原生库）。使用 Docker 时可复用 `sa-labs-dev:latest` 和 `sa-labs-gradle` 缓存卷。第一次使用且本机没有该镜像时，在本项目根目录构建。

```sh
docker build -f Dockerfile.dev -t sa-labs-dev:latest .
```

Windows 用户运行 `start-dev.bat` 进入容器。Linux 用户也可以运行以下命令。

```sh
docker run --rm -it -v "$PWD:/workspace/handout" -v sa-labs-gradle:/opt/gradle-cache sa-labs-dev:latest bash
```

首次使用先执行一次 `make build`（静默构建含依赖的 Tai-e JAR 与 `Tai-e/build/smt-native`，加 `VERBOSE=1` 可查看 Gradle 详细输出），随后即可通过统一命令行 **`./jbounds`** 直接分析 `.java` 文件、源码目录或已编译的 `.class`/`.jar`：

```sh
# 像 g++ 一样直接分析源码目录或单个 .java 文件（自动 javac -g、自动找 main、默认静默内部日志）
./jbounds source/
./jbounds source/ -m Main --verify -o build/report.html
./jbounds examples/BoundsDesign.java --verify -o build/smt.html

# 分析已编译目录或 JAR，可选附带 --sources 显示源码片段
./jbounds build/my-app --sources source -m Main --verify

# 复用子命令：渲染已有 TSV 或重放已有反例文件
./jbounds view build/smt.tsv --all
./jbounds verify build/examples build/smt.witnesses.tsv
```

`Makefile` 作为开发与实验快捷脚本，全部演示目标均直接委托给 `./jbounds`（不重复维护分析参数）：

```sh
make demo          # 构建并分析 BoundsDesign，打印彩色终端诊断并生成 build/bounds.html
make smt-demo      # 构建并分析 BoundsDesign（开启 --verify JVM 重放），输出诊断与 build/smt.html
make report        # 运行全部 5 组样例（开启 --verify），合并生成交互式总览报告 build/report.html
make inter-demo    # 分析跨方法样例，输出终端诊断与 build/inter.html
make field-demo    # 分析队列、别名和类初始化样例，输出终端诊断与 build/fields.html
make pointer-demo  # 只分析已初始化的 A.push 调用示例，输出终端诊断与 build/pointer.html
make test          # 数值域、过程间、堆、入口、维度压力测试与 Stage 3 / jbounds 回归测试
make showcase      # 三组综合程序、九种分析配置、跨模块应用和 JVM 反例验证
make benchmark     # 在预热后的 JVM 中重复测量两阶段与三阶段求解性能
make build         # 构建含依赖的 Tai-e JAR 并准备 Tai-e/build/smt-native
```

已有完整缓存时可在 make 命令后追加 `GRADLE_FLAGS="--offline --no-daemon --max-workers=4"`。为减少 Docker Desktop 的文件访问开销，容器内会把构建输入暂存到临时目录，在那里运行 Gradle，再将 JAR 与 `smt-native/` 写回 `Tai-e/build/`。设置 `BOUNDS_STAGE=0` 可直接在挂载目录构建。

### 综合演示

运行 `make showcase`，先打开 `build/showcase/report.html`。三组自编程序覆盖音频处理中的步长关系、日志编码中的字段和上下文，以及图像解码中的位运算与整数回绕。对同一批 79 个访问点，标准 Octagon 证明 45 个安全，完整抽象解释证明 61 个，加入 SMT 后证明 70 个。4 个预埋越界均通过 JVM 回放，5 个访问点保留 UNKNOWN。

`build/showcase/session.html` 单独展示 `LoopStation.export` 如何串联三个模块。该报告限定单一入口，未覆盖的 API 单独标记。详见[实验说明、逐项对照和答辩演示顺序](showcase/README.md)。

### 选项说明

`./jbounds --help` 可查看全部选项。初次构建后可以直接用 `./jbounds` 快速比较多种配置：

```sh
./jbounds examples/InterCases.java -k 3 --no-smt
./jbounds examples/InterCases.java -k 2 --no-smt
./jbounds examples/InterCases.java -k 0
./jbounds examples/InterCases.java --no-inter
./jbounds examples/InterCases.java --entry InterCases.mixed --verify
```

| `jbounds` 选项 | 对应 Tai-e 选项 | 默认值 | 含义 |
|---|---|---:|---|
| `-m, --main <Class>` | `-m` | 无 | 指定入口主类（例如 `Main` 或 `pkg.Main`） |
| `-e, --entry <spec>` | `entry` | `auto` | `auto`、`all` 或逗号分隔的 `包名.类名.方法名` 列表，可重复指定 `-e` |
| `--classes <C1,C2>` | `--input-classes` | 全部 | 仅分析输入路径中的指定类（默认加载输入目录/源码中的全部类） |
| `-o, --html <file>` | — | 无 | 输出单文件离线交互式 HTML 报告 |
| `--tsv <file>` | `--output` | 临时文件 | 保留原始 TSV 三联文件（`.tsv`、`.contexts.tsv`、`.witnesses.tsv`） |
| `--verify` | `smt-verify:true` | 关闭 | 在隔离的子 JVM 中重放校验所有 SMT 反例；出于安全默认不执行被分析字节码 |
| `--no-smt` | `smt:false` | 开启 SMT | 关闭 Stage 3 符号执行，仅运行前两阶段抽象解释 |
| `-k <n>` | `k` | `3` | 保留最近 K 个调用位置；0 仍传播参数和返回值，所有调用共享一个方法实例 |
| `--mode <name>` | `mode` | `full` | Stage 2 数值域配置（`interval` / `octagon` / `scales` / `no-stride` / `full`） |
| `--no-inter` | `inter:false` | 开启 | 单独分析每个方法，忽略入口限制，把调用返回值视为未知（此时不启用 Stage 3） |
| `--no-fields` | `fields:false` | 开启 | 关闭 `int` 字段和数组字段长度传播，仍保留调用目标解析 |
| `--closed-world` | `closed-world:true` | 关闭 | 仅在加载全部可能实现时使用。检测到 `invokedynamic` 会提示并退回开放世界 |
| `--max-contexts <n>` | `max-contexts` | `4096` | 整个程序的方法实例总数上限，包含入口实例 |
| `--smt-loops <n>` | `smt-loops` | `64` | 单次动态调用允许经过循环回边的最大次数，超限截断并保持 `UNKNOWN` |
| `--smt-depth <n>` | `smt-depth` | `12` | 符号执行最大调用栈深度（不含隐式类初始化与构造参数准备帧） |
| `--smt-steps <n>` | `smt-steps` | `20000` | 单个目标访问点在符号执行中的最大状态步数预算 |
| `--smt-timeout <ms>` | `smt-timeout-ms` | `3000` | 单个目标访问点（含 Z3 求解）的超时毫秒数 |
| `--all` / `--color` / `-v` | — | 仅展开问题 / `auto` / 静默 | `--all` 展开 `SAFE`/`UNREACHABLE`/`NOT_COVERED`；`--color` 取 `auto`/`always`/`never`；`-v` 显示完整 `javac` 与 Tai-e 日志 |
| `--fail-on-unsafe` | — | 关闭 | 检出任意 `UNSAFE` 时返回非零退出码（1），便于 CI / 脚本集成 |

需要直接调用底层 Tai-e 时（例如自动化脚本或回归测试），同样支持：

```sh
java -jar Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar \
  -acp build/my-app -m Main \
  -a "bounds=mode:full;smt:true;smt-verify:true" --output build/out.tsv
```

入口决定报告的适用范围。默认优先选择 `-m` 指定的主类，否则查找标准的 `public static void main(String[])`。没有主方法时，选择应用调用图中没有外部入边的强连通分量，把其中每个方法作为独立入口（涵盖没有其他调用者的递归组）。类初始化器总是额外的入口。分析可被任意外部代码调用的库时，建议使用 `--entry all`，此时每个方法还会接收一份未知参数。

显式指定入口会替换自动选择的主方法，各入口作为独立的根参与同一次过程间分析。每个名称匹配全部同名重载，重复名称会去重。列表中有空项或任何方法不存在时会报错。`auto` 和 `all` 只能单独使用。关闭过程间分析或因预算超限回退到逐方法分析时，各方法独立分析，入口列表不再限定覆盖范围。

自分析时，Tai-e 通过反射调用 `BoundsAnalysis.analyze`。可以把这个方法和 CLI 一起指定为入口。以下命令使用 K=3，将上下文预算提高到 8192，保留 HTML 和 TSV 输出。

```sh
./jbounds src/main/java/bounds \
  --entry bounds.BoundsCli.main,bounds.BoundsAnalysis.analyze \
  --max-contexts 8192 -o build/self-multi.html --tsv build/self-multi.tsv
```

也可以写成 `-e bounds.BoundsCli.main -e bounds.BoundsAnalysis.analyze`。直接调用 Tai-e 时用 `-a "bounds=entry:bounds.BoundsCli.main,bounds.BoundsAnalysis.analyze;max-contexts:8192"`。指定入口只补充方法根，无法重建框架回调时的实际参数和堆状态。

### 有状态的队列

[FieldCases.java](examples/FieldCases.java) 中的队列用三个字段维护状态。新建队列时 `head` 和 `tail` 取 Java 的默认值 0，构造函数设置 `data.length = n`。

```java
class IntQueue {
    int head, tail;
    int[] data;
    IntQueue(int n) { data = new int[n]; }
    void advance() { tail++; }
    void put(int x) { data[tail] = x; advance(); }
    int take() { return data[head++]; }
}
```

先运行 `make field-demo`，再用以下命令单独检查三个调用者。

```sh
./jbounds examples/FieldCases.java --entry FieldCases.session
./jbounds examples/FieldCases.java --entry FieldCases.drain
./jbounds examples/FieldCases.java --entry FieldCases.overflow --verify
```

| 入口 | 调用方式 | 逐上下文结果（三阶段） |
|---|---|---|
| `session` | `n >= 2` 时通过原引用和别名，连续写两次、读两次 | 两次写和两次读的下标依次为 0、1、0、1，全部 `SAFE` |
| `drain` | 由 `tail < data.length` 控制入队，再由 `head < tail` 控制出队 | 两个循环中的访问均由 Stage 2 证明为 `SAFE` |
| `overflow` | 容量为 1 时连续入队两次 | 第一次 `SAFE`，第二次由 Stage 3 判定为 `UNSAFE`（`index=1, length=1`，JVM 重放 `VERIFIED`） |

`advance` 的方法体并未读取数组。分析器保留入口快照，得到 `tail_out = tail_in + 1`，再和调用者的 `tail_in < data.length` 一起推得 `tail_out <= data.length`。这个关系可以传回 `drain`，帮助证明出队安全。`take` 的后置自增则使用旧值访问数组，并把新值传回调用方。

另一个例子是 `factory`。方法 `paired(n)` 分配长度为 `2 * (n + 1)` 的数组并设置 `tail = n`，调用者访问 `q.data[2 * q.tail + 1]`。调用者选择的 `2 * q.tail` 维度也会传给工厂方法，因此能将 `2 * tail - data.length = -2` 带回调用者。在这个访问点，普通 Octagon 得到 `UNKNOWN`，完整模式在 Stage 2 直接得到 `SAFE`。

若只分析 `IntQueue.take` 或使用 `ENTRY=all`，方法还可以在任意对象状态下被调用。此时没有自动假定的类不变式。

### 跨对象调用

[PointerCases.java](examples/PointerCases.java) 中的 `viaField` 通过一个引用字段调用队列方法。

```java
class A {
    IntQueue buffer;
    void push(int x) { buffer.put(x); }
}

class PointerCases {
    static void viaField() {
        A a = new A();
        a.buffer = new IntQueue(10);
        a.push(42);
    }
}
```

从 `viaField` 进入时，指针分析知道 `a` 指向对象 o₁，`o₁.buffer` 指向队列 o₂，`put` 的接收者就是 o₂。数值分析把构造后的 `o₂.tail = 0` 和 `o₂.data.length = 10` 传到 `IntQueue.put`。访问报告记录的是该方法内部的数组写入。可以分别比较如下三个入口。

```sh
make pointer-demo
./jbounds build/examples --classes PointerCases,A,IntQueue --sources examples --entry A.push
./jbounds build/examples --classes PointerCases,A,IntQueue --sources examples --entry PointerCases.overflow --verify
```

| 入口 | `put` 的上下文 | `minIndex` | `maxIndexMinusLength` | 判定（两阶段 / 三阶段） |
|---|---|---:|---:|---|
| `PointerCases.viaField` | 唯一一次入队 | 0 | −10 | `SAFE` / `SAFE` |
| `A.push` | 无外部初始化信息 | −2147483648 | 2147483647 | `UNKNOWN` / `UNKNOWN`（`smt-object-input`） |
| `PointerCases.overflow` | 第一次入队 | 0 | −1 | `SAFE` / `SAFE` |
| `PointerCases.overflow` | 第二次入队 | 1 | 0 | `UNKNOWN` / `UNSAFE`（`smt-sat`，重放 `VERIFIED`） |

### 读报告与可视化

每次分析输出三份面向机器的 TSV（以 `build/bounds.tsv` 为例）：汇总报告 `build/bounds.tsv`、逐上下文明细 `build/bounds.contexts.tsv` 以及反例表 `build/bounds.witnesses.tsv`（每次运行都会覆盖写入，避免残留旧反例）。回归测试报告位于 `build/reports/`。

为便于人工阅读与演示，[ReportRenderer](src/main/java/bounds/ReportRenderer.java) 基于这三份 TSV 与源码目录生成两种人类友好视图（零外部依赖，不影响 TSV 机器格式）：

- **终端诊断摘要**（[TerminalReport](src/main/java/bounds/TerminalReport.java)）：`./jbounds` 与 `make *-demo` 自动输出类 `rustc` 风格的彩色诊断（默认静默 Tai-e 启动日志），重点突出 **红色 `UNSAFE` 错误** 与 **黄色 `UNKNOWN` 警告**，定位源码行并用 `^^^^` / `~~~~` 标出数组访问表达式，同时将反例 JSON 翻译为可直接阅读的 Java 复现代码（如 `Integer.MAX_VALUE`、对象构造与别名变量）；`SAFE`、`UNREACHABLE` 和 `NOT_COVERED` 默认折叠为紧凑汇总（可加 `--all` 展开）。
- **单文件交互式 HTML 报告**（[HtmlReport](src/main/java/bounds/HtmlReport.java)）：`./jbounds ... -o out.html` 生成单报告，`make report` 合并全部 5 组样例生成 `build/report.html`。纯内联 HTML/CSS/JS，双击即可离线打开，包含：
  - 顶部可点击的 `UNSAFE` / `UNKNOWN` / `SAFE` / `UNREACHABLE` / `NOT_COVERED` 概览卡片与三阶段分流条；
  - 按状态、阶段（Stage 2 / Stage 3）、JVM 验证、样例组、类与关键字的实时筛选；
  - 问题优先（`UNSAFE → UNKNOWN → NOT_COVERED → SAFE → UNREACHABLE`）的两层渐进式抽屉：先展示高亮源码片段与可达调用上下文表格，点击任意上下文行展开具体越界下标、长度、可一键复制的 Java 复现代码与调用栈轨迹；
  - 完整**源码视图**标签页（点击高亮行在源码中原地展开诊断抽屉）与深浅色主题切换。

也可对已有 TSV 报告直接渲染，无需重跑分析：

```sh
./jbounds view build/smt.tsv --sources examples --html build/smt.html --terminal
```

主报告每行对应一条 Tai-e `LoadArray` 或 `StoreArray` 语句。相同源码行可能有多条读写，使用 `method`、`line` 和 `stmt` 定位。数组与下标列使用 IR 变量名，`%v` 常为临时变量。

终端和 HTML 共用 [JavaAccessMap](src/main/java/bounds/JavaAccessMap.java)。它用 JDK 自带的 `JavacTask` 解析源码，按类、方法和 Java 求值顺序匹配数组读写，无需重新编译或解析依赖。链式赋值先执行内层写入，复合赋值和自增、自减则在同一表达式上先读后写。跨行赋值可能让字节码的写入行落在右侧表达式上，报告会定位到左侧的数组并附上原始 IR 行号。TSV 和反例重放仍使用原始行号。

渲染旧报告时请提供与分析输入一致的源码。编译器生成的访问（例如枚举映射表和可变参数数组）通常没有显式的数组下标表达式。没有可用的语法树或无法可靠配对时，保留原始行号并省略列高亮。

- **SAFE**：已证明所有可达上下文均满足 `0 <= index < array.length`（未排除空指针异常）。来自 Stage 2 时 `minIndex >= 0` 且 `maxIndexMinusLength <= -1`；来自 Stage 3 完备枚举时 `note` 标注 `smt-unsat`，同时保留 Stage 2 的数值界作为诊断信息。
- **UNSAFE**：Stage 3 在某条真实符号路径上求得满足 `index < 0 || index >= array.length` 的具体输入模型（`note` 含 `smt-sat`），对应反例写入 `.witnesses.tsv`。若开启 `smt-verify:true` 且重放结果与目标不符，会自动降级回 `UNKNOWN`（`smt-verify-mismatch`）。
- **UNKNOWN**：未能证明安全，也未构造出已确认的越界反例。`note` 给出具体原因，例如 `dimension-cap`、`intra-fallback:*`、`smt-loop-limit`、`smt-depth-limit`、`smt-step-limit`、`smt-timeout`、`smt-object-input`、`smt-opaque-call`、`smt-no-path` 等。
- **UNREACHABLE** 表示所属方法有分析上下文，但在所有已分析上下文中，这条访问语句的入口状态均为 ⊥。
- **NOT_COVERED** 表示所属方法没有数值分析上下文（`note=no-context`），无法判断语句能否执行或是否安全。检查入口配置、反射或外部库回调。这些访问只出现在主表，不生成虚构上下文或 SMT 目标。`jbounds view` 会把旧报告中的 `UNREACHABLE` 加 `no-context` 识别为 `NOT_COVERED`。

`dimensions` 是该数组访问语句执行前的正维度数，主表取各上下文的最大值。`dimension-cap` 表示对应方法上下文内至少有一个程序点发生过截断，也可能是访问之前的语句。详细日志按上下文统计峰值维数（含执行语句时的临时布局）。矩阵预算按方法入口和每条 IR 语句的入口布局累加 `(2 × 维数)²`。每个可达的异常出口摘要也按自身布局计入一次。该估算不计临时矩阵、加宽历史和对象开销。

汇总规则：只要任一可达上下文为 `UNSAFE`，该访问点汇总为 `UNSAFE`；否则若任一上下文为 `UNKNOWN`，汇总为 `UNKNOWN`；仅当至少一个上下文可达且全部可达上下文均为 `SAFE` 时，汇总为 `SAFE`。明细最后一列按从旧到新的顺序列出调用者方法、`@IR编号` 和源码行（`ROOT` 表示入口，`*` 表示 `K=0`，`INTRA` 表示过程内分析）。

`.witnesses.tsv` 包含以下列：`method`、`line`、`stmt`、`access`、`context`、`entry`、`inputs`（JSON 格式的入口接收者与参数，支持数组、大数组稀疏表示 `{"length", "default", "elements"}`、构造函数调用 `{"new", "args"}` 以及对象/数组别名 `{"alias"}`）、`index`、`length`、`stack`（从入口到越界点的完整调用栈）和 `verification`：

- `SMT_ONLY`：未启用 `smt-verify`（默认），由 SMT 模型直接给出；
- `VERIFIED`：在独立子 JVM 与全新类加载器中按 `inputs` 重放，精确抛出 `ArrayIndexOutOfBoundsException` 且异常栈顶与完整调用栈均匹配报告的方法与源码行；
- `SKIPPED:large-array`：反例数组长度超过重放内存上限（默认 `16_000_000`，例如 `EdgeCases.wrap` 的乘法回绕反例至少需要长度 `2^30 + 1` ≈ 4 GiB 的 `int[]`），未在 512 MiB 子 JVM 中尝试分配。

## 设计

分析器位于 [src/main/java/bounds](src/main/java/bounds)。[BoundsAnalysis](src/main/java/bounds/BoundsAnalysis.java) 通过 Tai-e 分析 ID `bounds` 注册，三阶段共享同一方法的 IR、CFG 与上下文标识，不依赖文本 IR 的变量名或指令编号模式。

### 第一阶段 · 指针分析

[PointsTo](src/main/java/bounds/PointsTo.java) 与 [PointerAnalysis](src/main/java/bounds/PointerAnalysis.java) 采用分配点抽象、工作队列、调用时传堆和返回时恢复局部变量的流敏感、上下文敏感指针分析。

- 每个普通对象的 `new` 语句对应一个 `Obj`，跨上下文共享身份。外部入口的 `this` 和对象形参有单独的符号对象，不同外部对象可能别名。静态字段按解析出的字段声明区分。
- 每个程序点记录局部引用、实例引用字段和静态引用字段的 points-to 集合。复制和类型转换传播集合，汇合取并集。引用的非空候选集合与 `nullable` 位共同表示确定为空、确定非空和两者皆可能。未知来源的非空引用保留一个未知对象，区别于确定为空的空集合。未建模的来源为未知。对未知对象的字段写入可能影响相同声明的所有对象。
- 每个分配点沿执行路径维护 `ZERO / ONE / MANY`。多次执行同一条 `new` 时，旧引用仍在集合里，但失去“确定指向最近一次分配”的标记。被调方法重用该分配点时，返回后也会撤销调用者旧引用的标记。目标唯一且对象唯一或确定为最新实例时可强更新。旧实例可能仍被读取的字段另保留弱更新的汇总值，避免从同一分配点错误推出两个不同实例的字段值相等。
- [CallGraph](src/main/java/bounds/CallGraph.java) 提供类层次调用图，用于选择入口、识别递归和处理未知接收者。指针分析按实际接收者集合派发虚调用和接口调用，按目标方法分组接收者，并传入相应的实参，同时保留未知子类和库代码可能产生的影响。
- 第一阶段保守地沿数值分支的所有普通出边传播；第二阶段可排除数值上不可达的路径，不会反过来修改 points-to 集合。

#### null 条件与数组复制

- 对 `x == null` 和 `x != null` 分别收紧两条控制流边上的引用状态。比较两个引用时，若一侧确定为空，也能收紧另一侧。相等分支还可以传递确定非空的信息。成功解引用意味着基址非空，因基址为空而抛出 `NullPointerException` 的分支则保留基址为空的状态。若循环或其他前驱引入新候选，之前被排除的边可以重新开放。
- [BoundsSolver](src/main/java/bounds/BoundsSolver.java) 在上升和下降迭代中均使用指针分析收敛后排除的分支。确定为空的解引用没有正常后继。报告仍按数组访问语句的入口判断可达性，因此语句本身可达、但空指针异常先于下标检查发生的情况可能显示为 `UNKNOWN`。汇合时不分开保存空与非空路径的数值状态。
- [JavaModel](src/main/java/bounds/JavaModel.java) 仅识别数组接收者上的无参 `Object.clone()`。正常返回的数组非空，其外层长度等于复制时的原数组长度，原有字段约束继续有效。Tai-e IR 常先把返回值放入 `Object` 临时变量再强转。对单一定义的临时变量及其局部复制，按需保留长度维度。普通类自定义的 `clone()` 沿原调用规则处理。

### 两阶段共用的异常控制流

[ExceptionFlow](src/main/java/bounds/ExceptionFlow.java) 从 Tai-e IR 的异常表读取保护区间和处理器顺序。指针分析在可能抛出异常的语句建立异常边，数值分析复用这些边。类型确定时只进入第一个匹配的处理器。只有类型上界时保留可能匹配的处理器和可能向外传播的分支。`finally` 按编译器生成的普通代码、捕获和重抛处理。

- 本地指令失败时沿用写入前的状态。例如 `x = 8 / n` 除零时保留旧的 `x`，并在异常边加入 `n == 0`。数组越界分支合并 `i < 0` 和 `i >= a.length` 两种情况，负长度分配考虑每一个显式长度。合并后可能丢失析取信息。
- 每个上下文分别维护正常返回和按异常类型区分的异常出口。只为调用链上可能捕获的类型传递出口摘要。异常返回保留被调方抛出前的堆写和分配记录，恢复调用者局部变量，不写调用结果。进入 `catch` 不会清空整个堆，也不会让后续分配永久失去强更新能力。
- 活跃变量分析把异常后继的需求加回到赋值前。异常处理器参与加宽，下降迭代保留处理器入口和异常出口的上升迭代结果。
- 建模显式抛出、空指针、整数除零、数组访问与分配、引用类型转换等常见异常。未知调用可能先改写堆再抛出未知类型的异常。类型转换、数组写入类型检查和部分空指针分支可能保留多余路径。这里没有穷举 JVM 链接错误、资源耗尽和异步异常。

### 第二阶段 · 维度选择与扩展 Octagon 抽象解释

[HeapPlan](src/main/java/bounds/HeapPlan.java) 为每个方法上下文按需选取局部变量和堆位置，从下标、数组、分支和调用边界沿定义回溯，并在调用边上传播输入/输出依赖至不动点。只有整数和数组外层长度进入矩阵。普通引用由指针分析解析，数值分析用它们标识访问路径。

- 对直接经由 `this` 或未重新赋值的引用形参读取的堆位置，记录所有可能的形参来源。沿调用边将形参替换为实参。只有全部来源都确定指向其他应用内分配点，才能省去这条边上的输入需求。自递归调用也会传播来源，因为实参顺序可能变化。
- 不能确定来源、经过间接字段、涉及外部对象或汇总位置时，继续沿用原有的保守传播。被调方可能写入或重新分配的位置也保留原有需求。写集合、异常返回和调用者要求的输出不参与此剪枝。
- 当不同调用者只提供各自需要的堆字段时，在被调方汇合前把相应字段的约束投影到 `p.f`。若形参继续传给其他方法，沿这条传参链补上所需的访问路径，包括 `final` 字段。未提供的堆字段在该调用边上仍按未知值处理。

[AccessPaths](src/main/java/bounds/AccessPaths.java) 在对象字段 `(Obj, Field)` 之外按需跟踪一层访问路径 `(Var, Field)`。例如 `p.data` 对应数组外层长度。堆位置负责跨多层引用传递对象状态，访问路径则在接收者指向多个对象、汇总对象或未知对象时，仍能关联同一个引用上的重复读取。每次读取将堆信息与当前路径的约束相交。汇总位置可能代表多个值，不能直接和访问路径建立等式。

- 直接写 `p.f` 会强更新该路径，对其他确定别名也强更新，对可能别名弱更新。改写引用会清除原路径，引用复制与类型转换可传递已有路径。
- [FieldFlow](src/main/java/bounds/FieldFlow.java) 针对每条调用边建立双向绑定。调用 `f(x)` 时，若实参确定指向非汇总对象 `o`，就把 `x.f` 和 `(o, f)` 的已有约束同时投影到被调方的对应维度。返回时用入口快照和出口约束还原写入后的字段。若形参被重绑，不能将它的新路径写回原实参。若被调方法在相同分配点创建了新对象，也不能把旧对象的路径写回最新实例。
- 对 `v = f(x)`，从 `v` 的路径需求回溯到各条 `return r`，逐个出口绑定 `r` 的路径和可用的堆信息，再合并到调用者。遇到多个候选对象或汇总位置，只从堆读取候选范围的并集外包区间，缺失的位置按未知处理。返回引用本身不会产生堆写。
- [ReturnLiveness](src/main/java/bounds/ReturnLiveness.java) 从调用后仍然活跃的字段反向传播需求。例如 `t = get(x)` 之后还要读取 `x.n`，而 `get(p)` 返回 `p.n`，则在被调方的正常 `return` 处把 `p.n` 标为使用，和返回值一起投影，保留 `t == x.n`。同样的规则适用于 `this` 和数组字段的长度。工作队列跨上下文迭代，能沿递归调用继续传播需求。
- 只读投影复用已有路径，不需要旧值快照。为支持 `return g(p)` 这类转发，若调用结果在当前方法的返回变量集合中，还会为未重绑的形参或 `this` 补充对应的 `final` 字段候选。这个条件只用于选择维度。形参重绑、调用结果覆盖实参或可能写入字段时，不能沿用原来的只读关系。异常出口只传递可能已发生的写入，不使用正常返回投影。
- 对没有嵌套业务调用、普通对象分配、异常处理和类初始化屏障的非入口方法，按 `(形参, 字段)` 尝试共享堆维度，`this` 和普通对象形参使用同一规则。形参必须保持不变，每条入边分别能确定一个非汇总的应用内对象，且没有其他可能别名的基址访问同一字段。不同调用边可以传入不同对象。某字段有别名冲突时，其他字段仍可独立共享。
- 被调方的传递写集合使可能受影响的路径失效。未知调用使可变路径失效。在普通单线程 Java 语义下，构造后的 `final` 实例字段还可以保留，例如调用前后同一数组引用的长度。这里不考虑反射、特殊内存操作或本地代码强行改写 `final` 字段。
- [PathCases](examples/PathCases.java) 和 [PathRegression](tests/PathRegression.java) 覆盖未知接收者、分配点汇总、别名写、形参重绑、跨调用传值以及 64 条生存期互不重叠的访问路径。

如果一个调用既没有可分析的目标，也没有已知的库语义，第二阶段将其返回值视为未知。实参和结果仅在其他操作需要时才进入矩阵。若结果是只有一次定义的局部变量，且只在紧随调用的 `if` 中与常量比较（调用是该分支的唯一前驱），则省去这个临时维度，仍按原语义处理分支和调用对堆的影响。只要存在一个已知目标，就保留调用绑定。数组分配的各个显式长度和可能除零的整数除法、取余仍参与分析，因为它们会限制正常后继的可达性。相关用例见 [PruneCases](examples/PruneCases.java)。

- [JavaModel](src/main/java/bounds/JavaModel.java) 对含 N 个常量的枚举 E，将 `E.values()` 的长度设为 N，将 `e.ordinal()` 限制在 [0, N−1]。这两个操作保留已有堆约束，类初始化屏障仍然生效。优先使用 Tai-e 的枚举字段信息。仅当 CLI 以默认类路径编译纯源码输入时，才用 ASM 从相同的编译依赖中补读缺失的枚举元数据。无法确认类型时沿用未知调用语义。`java.lang.System.exit(int)` 没有正常后继。
- [FixedArrays](src/main/java/bounds/FixedArrays.java) 在类初始化器中寻找唯一写入的 `static final` 数组，检查正常返回前是否一定赋值。支持常量长度、数组字面量、`E.values()` 及使用其长度的分配。已知长度的读取无需额外堆维度，初始化器内赋值前的读取仍走普通字段分析。该规则只约束非空数组的长度，不推断引用非空或数组元素为常量。
- [CallBinding](src/main/java/bounds/CallBinding.java) 在入参和出参之间按对应坐标投影约束，为被改写的形参和共享字段保留入口快照，返回时在临时矩阵中做闭包并投影掉旧值。
- [Dimensions](src/main/java/bounds/Dimensions.java) 结合常数乘法、紧邻比较的除法和自然循环步长选择倍数维度，并在实参/形参、返回值、访问路径和共享堆位置间传播所需系数。
- [Liveness](src/main/java/bounds/Liveness.java) 在候选维度确定后，沿 CFG 反向求解活跃变量。普通局部变量保留到最后一次使用，紧跟除法的分支额外使用被除数。访问路径还要与沿 CFG 正向计算的可用范围取交，只在可能已有信息且后续仍有需求的程序点保留。只有至少一条入边能从调用者的访问路径或堆位置传入约束时，才把形参对应的路径标记为入口可用。没有来源时，首次读取或强写建立的新路径按需加入语句执行布局。访问路径的倍数维度与原路径同时生效和退出。数值形参、选中的堆字段、入口快照以及其余带倍数的变量和它们的所有倍数在上下文内常驻。例如 `i = 2 * t` 后仍保留 `t` 与 `2t`，在排除溢出的前提下可证明 `i == 3` 不可达。
- 普通 CFG 中按 DFS 逆后序识别回边，包括不可归约循环中指向较早节点的边和自环。只有目标支配源节点的自然循环参与步长推断。仅通过异常处理器到达的区域不在正常入口的逆后序中，这些区域按 IR 序号不递增的边加宽。
- [Layout](src/main/java/bounds/Layout.java) 给每个程序点的活跃维度分配紧凑的行列编号。执行语句时临时加入写入目标，完成分支约束和闭包后，抽取后继所需的正负节点子矩阵。所有到达同一位置的路径共享布局，循环加宽保留独立的原始矩阵。投影会改变可参与加宽的约束，个别程序的精度可能变化。
- [Octagon](src/main/java/bounds/Octagon.java) 以正负节点差分约束矩阵维护变量及其整数倍，执行最短路、整数紧闭包，并按有符号系数最大公约数归一化方向做至多两轮比例传播。m 个正维度对应 2m 个节点，单矩阵空间 O(m²)，单次完整闭包 O(m³)。
- [Transfer](src/main/java/bounds/Transfer.java) 处理赋值、算术、数组长度、字段读写、引用复制、分支和 `switch`。对无法排除 32 位 `int` 溢出的算术指令保守遗忘目标及其倍数关系；Java 除法按向零截断处理。排除溢出后，加减法还会保留结果与两个操作数的关系。例如 `x = a - b` 时，`x - a` 的界来自 `-b`，`x + b` 的界来自 `a`。原地更新使用赋值前的约束。
- [BoundsSolver](src/main/java/bounds/BoundsSolver.java) 以 `(方法, 调用串, 语句)` 为工作队列节点，普通 CFG 只在回边上传播的状态使循环头增长时计数，第一次增长用 join，之后才加宽。其他入边用 join，同时将新输入合并到已有的原始加宽矩阵中，保留已经放宽到无穷的界。这样，外层循环进入下一行时，内层循环仍能保留行号范围。递归边界和异常处理器继续独立延迟加宽。收敛后正逆序各做一次下降迭代。对于 `if (valid(a, i))` 这类紧跟调用的分支，在合并不同返回路径前分别检验条件。

#### 比例传播示例

在 [twoHops](examples/BoundsDesign.java) 中，循环条件里没有出现 `2*i`：

```java
if (x >= 0 && x <= a.length / 2) {
    int j = 0;
    for (int i = 0; i < x; i++, j += 2) a[j + 1] = 7;
}
```

表达式提示跟踪 `2*x`，循环步长提示跟踪 `2*i`。循环头保持 `j = 2*i`，比例传播将 `i - x <= -1` 推为 `2*i - 2*x <= -2`，结合 `2*x <= a.length` 得 `j + 1 < a.length`。

### 第三阶段 · 定向位向量符号执行与反例重放

前两阶段完成后，若启用 `smt:true` 且仍有 `UNKNOWN` 访问点，Stage 3 逐个针对未解决的 `(方法, 语句, 上下文)` 启动独立 Z3 求解会话。

- [SymbolicProgram](src/main/java/bounds/SymbolicProgram.java) 复用第一阶段的调用边、上下文身份与 CFG，为每个目标访问点计算反向可达的语句与入口集合，搜索期间剪除不可能到达目标的状态。自然循环回边通过支配树识别，异常处理器内的循环通过后向索引边兜底。
- [SymbolicState](src/main/java/bounds/SymbolicState.java) 维护调用栈、路径约束 `pathCondition`、符号堆与字段表。与抽象解释不同，每次执行 `new` 都创建独立的运行时引用身份，可直接强更新；数组同时建模长度与元素内容（原始数组使用 SMT 数组理论 `select`/`store`，引用数组按最近一次写入索引分叉）。数组 `clone()` 为副本建立独立身份，保留复制时的长度、元素内容和元素引用。写入一个数组不会改变另一个数组的槽位。通过副本读取输入数组的元素也会记录到原始输入，供稀疏反例重放。
- [Bitvectors](src/main/java/bounds/Bitvectors.java) 全面采用 32 位位向量（`BV32`）精确建模 JVM `int` 语义，包括二进制补码溢出回绕（如 `Integer.MAX_VALUE + 1` 与 `Integer.MIN_VALUE / -1`）、向零截断的有符号除法与取余、按低 5 位掩码的移位、位运算以及 `boolean`/`byte`/`short`/`char` 的截断与符号/零扩展。
- [SymbolicInputs](src/main/java/bounds/SymbolicInputs.java) 为入口方法生成符号参数状态，对兼容的引用参数按等价类划分别名与 `null` 分支，对类参数尝试已知具体子类的构造器；求得 SAT 模型后将入口状态逆向序列化为 JSON，大数组仅输出长度与被读取过的元素以防内存膨胀。
- [SymbolicQueries](src/main/java/bounds/SymbolicQueries.java) 与 [SymbolicExecutor](src/main/java/bounds/SymbolicExecutor.java) 采用广度优先搜索，按需检验路径可行性。到达目标访问点时先检查 `Φ ∧ (i < 0 ∨ i >= length)`：若 SAT，按输入顺序逐个尝试将数组长度限制为 ≤16，只保留仍可满足的限制。方法内分配的数组不参与缩短，必须很长的输入也不会阻止其他数组缩短；若未越界，则附加 `0 <= i < length` 沿正常路径继续执行，并对前置数组访问、除零、负长度分配、空指针、类型转换和异常捕获按 JVM 异常优先级建模。
- [SmtRefinement](src/main/java/bounds/SmtRefinement.java) 严格区分**反例**与**安全证明**：

| 求解情况 | 最终判定 | 说明 |
|---|---|---|
| 到达目标并求得 SAT 模型（开启重放时未发生 `MISMATCH`） | `UNSAFE` | 记录具体入口输入、下标、长度与调用栈至 `.witnesses.tsv` |
| 所有可达路径完整检查且全部 UNSAT，且无任何不完备标记 | `SAFE` | `note` 记为 `smt-unsat`，提升 `threeVars`、`sum`、`parity`、有界循环等 |
| 触发循环/递归深度/步数上限、超时、未建模调用或外部对象输入 | `UNKNOWN` | 任一路径被截断即禁止提升为 `SAFE`，避免假安全 |
| 完备枚举后没有任何路径到达目标的越界检查（如先触发 NPE） | `UNKNOWN` | `note` 记为 `smt-no-path`，保守处理 |

- [WitnessReplay](src/main/java/bounds/WitnessReplay.java) 负责隔离的 JVM 反例重放校验：启动独立的 `-Xmx512m` 子 JVM 进程，每个反例都在基于 `ClassLoader.getPlatformClassLoader()` 的全新 `URLClassLoader` 中加载目标类（确保 `InitChecks` 等静态字段与 `<clinit>` 每次均从干净状态触发），反序列化 JSON 中的接收者、数组、构造器与别名图并反射调用入口，检查抛出的 `ArrayIndexOutOfBoundsException`，按类名、方法名和字节码行号核对异常栈顶与反例记录的调用链。支持 `--verify`（`smt-verify:true`）自动运行，也支持 `./jbounds verify` 独立校验。

## 回归实验

[边界回归](tests/boundaries.sh) 随 `make test` 执行。它有意从输入中移除部分依赖类和父接口，用已有的 ASM 生成仅由 `switch` 默认边回跳的循环，并检查构造器、接口与枚举初始化、分配异常、Lambda、多态目标顺序、反例重放与缩短、报告定位和 CLI 临时目录清理。已有最新 JAR 时，可单独运行 `bash tests/boundaries.sh Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar`。

运行 `make test` 时，[JavaRegression](tests/JavaRegression.java) 在关闭 SMT 的条件下检查 [JavaCases](examples/JavaCases.java) 和源码编译依赖，覆盖枚举 switch 映射表、固定长度、同名普通方法、倒序下标和整数回绕，并用 JVM 执行 10 个越界反例。下面汇总原有 5 组测试（前 4 组在 `smt:false` 下保留对抽象解释各配置的独立回归断言，第 5 组 [SmtRegression.java](tests/SmtRegression.java) 在 `smt:true;smt-verify:true` 下验证全量三阶段结果、预算截断、自动加载原生库、互补性及 67/68 个隔离 JVM 反例重放）。

### 1. Stage 2 数值域消融与 Stage 2 / Stage 3 互补性（BoundsDesign）

[BoundsDesign.java](examples/BoundsDesign.java) 包含 25 个方法（16 个安全方法，9 个越界方法）。仅当方法内全部访问均证明安全时计作证明该方法安全。

| 配置 | 证明安全的方法 | 检出越界的方法 | 仍为 UNKNOWN 的方法 | 说明 |
|---|---:|---:|---:|---|
| `MODE=interval, SMT=false` | 0 / 16 | 0 / 9 | 25 | 独立区间基线 |
| `MODE=octagon, SMT=false` | 5 / 16 | 0 / 9 | 20 | 普通整数 Octagon |
| `MODE=scales, SMT=false` | 11 / 16 | 0 / 9 | 14 | 表达式与步长倍数维度 |
| `MODE=no-stride, SMT=false` | 12 / 16 | 0 / 9 | 13 | 表达式维度 + 比例传播 |
| `MODE=full, SMT=false` | 13 / 16 | 0 / 9 | 12 | 证明全部 10 个循环安全方法 + 3 个非循环方法 |
| `MODE=interval, SMT=true` | 6 / 16 | 9 / 9 | 10 | 仅 SMT 无法证明 10 个动态循环（触发 `smt-loop-limit`/`smt-timeout`） |
| **`MODE=full, SMT=true`** | **16 / 16** | **9 / 9** | **0** | **Stage 2 证明循环 + Stage 3 证明 `threeVars`/`sum`/`parity` 并找全 9 个反例（9/9 JVM `VERIFIED`）** |

在 `MODE=interval, SMT=true` 对照实验中，去掉扩展 Octagon 后，全部 10 个带动态循环的安全方法都因有界展开截断退回 `UNKNOWN`；而在完整三阶段配置下，16 个安全方法全部证明为 `SAFE`，9 个越界方法全部检出为 `UNSAFE` 且全部通过 JVM 重放验证。

### 2. 全量五组样例三阶段汇总（默认 K=3, MODE=full）

| 样例组 | 访问点 | Stage 2（SAFE / UNK / UNR） | Stage 3（SAFE / UNSAFE / UNK / UNR） | 上下文反例重放（VERIFIED / SKIPPED） |
|---|---:|---|---|---|
| [BoundsDesign](examples/BoundsDesign.java) + [EdgeCases](examples/EdgeCases.java) | 47 | 24 / 22 / 1 | **27 / 19 / 0 / 1** | 18 / 1（`EdgeCases.wrap` 需 4 GiB 数组） |
| [SmtCases](examples/SmtCases.java) | 32 | 10 / 22 / 0 | **17 / 13 / 2 / 0** | 13 / 0 |
| [InterCases](examples/InterCases.java) 等 | 35 | 18 / 13 / 4 | **18 / 11 / 2 / 4** | 12 / 0 |
| [FieldCases](examples/FieldCases.java) + [InitChecks](examples/InitChecks.java) | 25 | 11 / 14 / 0 | **11 / 13 / 1 / 0** | 13 / 0 |
| [PointerCases](examples/PointerCases.java) + `IntQueue` | 17 | 8 / 9 / 0 | **8 / 9 / 0 / 0** | 11 / 0 |
| **合计** | **156** | **71 / 80 / 5** | **81 / 65 / 5 / 5** | **67 / 1（0 MISMATCH）** |

剩余的 5 个 `UNKNOWN` 均具有明确语义原因：`SmtCases.nullBase`（先触发空指针异常，无到达越界检查的路径，`smt-no-path`）、`SmtCases.unsupported`（`native` 调用，`smt-opaque-call`）、`InterCases.dispatch`（开放世界外部接口实现，`smt-object-input`；开启 `CLOSED_WORLD=true` 时 Stage 2 直接证为 `SAFE`）、`InterCases.mixedTargets`（可能派发到 `native` 实现）以及 `FieldCases.opaque`（经由 `native` 改写对象字段）。

### 3. 符号执行专项样例（SmtCases）

[SmtCases.java](examples/SmtCases.java) 包含 19 个方法、32 个访问点，覆盖：
- **精确 32 位位向量**：有符号除法/取余（`signed` 求出 `x = -7`）、`Integer.MIN_VALUE / -1`（`minDiv`）、移位低 5 位掩码与无符号右移（`shift`）、`char`/`short`/`byte` 窄化转换（`narrow`）、`byte[]` 与 `long[]` 数组访问（`byteArray`、`longBounds`）；
- **数组内容与别名**：数组参数别名写入后读取（`alias`）、就地修改后反例保留初始元素 `5`（`original`）、百万长度稀疏数组反例（`sparse`）、新分配数组零初始化证明（`zeroes`）；
- **前置异常约束与跨方法异常捕获**：前置数组访问成功后隐含界（`earlier`）、除零/负长度异常剪枝（`divisor`、`allocation`）、空引用优先于下标越界（`nullBase`）、跨方法抛出并捕获 `ArithmeticException`（`caught`）；
- **有界循环、递归与截断完备性**：固定 3 次循环完备证明（`bounded`）、5 次循环与 4 层递归越界检出（`loop`、`descend`），并在紧缩预算（`smt-loops:1;smt-depth:2`、`smt-steps:5`）下验证所有受限目标均退回 `UNKNOWN` 而不误报 `SAFE`。

### 4. 过程间、字段与指针专项消融（Stage 1 + Stage 2，SMT=false）

[InterRegression.java](tests/InterRegression.java) 对照 `InterCases` 的 35 个访问点（开放类层次）：

| 调用配置 | SAFE | UNKNOWN | UNREACHABLE |
|---|---:|---:|---:|
| `INTER=false` | 1 | 34 | 0 |
| `K=0` | 15 | 16 | 4 |
| `K=1` / `K=2` | 17 | 14 | 4 |
| `K=3` | 18 | 13 | 4 |

在 `K=0, SMT=true` 下，Stage 3 可沿具体调用路径补充证明 `depth` 与 `increment` 安全（`smt-unsat`），而 `loop` 因动态循环保持 `UNKNOWN`（`smt-loop-limit`），仍需 `K>=1` 的抽象解释证明。

[FieldRegression.java](tests/FieldRegression.java) 对照 `FieldCases` 与 `InitChecks` 的 25 个访问点：

| 字段样例配置（`SMT=false`） | SAFE | UNKNOWN | UNREACHABLE |
|---|---:|---:|---:|
| `FIELDS=false` | 0 | 25 | 0 |
| `INTER=false` | 2 | 23 | 0 |
| `K=0, ENTRY=auto` | 11 | 14 | 0 |
| `K=3, MODE=octagon` | 10 | 15 | 0 |
| `K=3, ENTRY=auto, MODE=full` | 11 | 14 | 0 |
| `K=3, ENTRY=all` | 9 | 16 | 0 |

[PointerRegression.java](tests/PointerRegression.java) 检验引用链、动态派发与 64 个分配点共享 `use(IntQueue)` 的维度压力测试：两阶段分析在 `PointerCases` 上将按上下文计的安全访问从旧提交 `08473df` 的 `3 / 29` 提升至 `17 / 29`（经 `A.push` 进入 `put` 的 13 个上下文中 9 个 `SAFE`）；启用 Stage 3 后，剩余 4 个上下文中 3 个真实越界（`overflow`、`weakReference`、`externalAlias`）均给出经 JVM 验证的 3 帧反例，仅 `opaque` 保留 `UNKNOWN`。

在 64 个调用者的压力测试中，`K=0` 的直接调用和 `K=1` 经由 `relay` 的间接调用都会合并到一个 `use(IntQueue q)` 上下文。两种情况下，`q.data[q.tail]` 的分析都从触及 48 维上限的 `UNKNOWN` 改进为 4 维的 `SAFE`。若在直接调用组加入一个可能传入零长度队列的混合调用点，共享条件失效，该访问保留 `UNKNOWN`，其他调用者的直接访问仍可证明安全。

[DemandRegression.java](tests/DemandRegression.java) 在 `K=0..3` 下检查 [DemandCases.java](examples/DemandCases.java)。在 `K=0` 时，`left` 和 `right` 各传入一个不同的对象，`relay` 合并两条调用边。测试同时检查 `left` 不保留另一个对象的字段，以及 `read` 仍能证明 `p.i == 0`。另有两个 JVM 越界反例，覆盖递归时交换形参和经间接引用写入后抛出异常。

[LoopRegression.java](tests/LoopRegression.java) 在关闭 SMT 的 full、octagon 和逐方法配置下检查 [LoopCases.java](examples/LoopCases.java)，覆盖嵌套循环、多条回边和异常处理器中的循环。另用 JVM 验证两个越界输入，分别对应后续外层迭代才越界和内层直接改写外层计数器。

[ReturnRegression.java](tests/ReturnRegression.java) 在 `K=0..3` 下关闭 SMT，检查 [ReturnCases.java](examples/ReturnCases.java) 的 26 个访问点。测试覆盖数组复制、只读字段、跨两层转发、递归、类型转换和异常处理。另在 JVM 上触发 5 个真实越界，检查形参重绑、调用结果覆盖原引用、别名写入、调用后覆盖字段和抛异常前的写入。可空引用在合流时仍可能丢失条件性的等长关系。

[BindingRegression.java](tests/BindingRegression.java) 在 `K=0..3` 下检查 [BindingCases.java](examples/BindingCases.java) 的 18 个访问点。下表比较了当前分析器与修改前的 `d6a7a91` 在同一份样例上关闭 SMT 时的结果。剩余 8 个访问点都有能在 JVM 触发越界的输入。启用 `--verify` 后，分析器自动生成并回放了 7 个反例。`fromResult` 的对象数组参数暂时无法自动生成，测试代码直接构造了该输入。

| K | 修改前 SAFE | 加入双向绑定和形参共享后 SAFE | 修改后 UNKNOWN |
|---|---:|---:|---:|
| 0 | 4 | 10 | 8 |
| 1 | 7 | 10 | 8 |
| 2 / 3 | 8 | 10 | 8 |

`small` 与 `large` 分别把 `(i, data.length) = (0, 1)` 和 `(4, 5)` 传给 `write`。在 `K=0` 合并两条调用边后仍有 `0 <= i` 且 `i - data.length <= -1`。`first` 和 `last` 在调用 `use` 前多经过一层 `relay`，所以 `K=1` 也会在 `use` 内遇到相同的合并。运行 `./jbounds examples/BindingCases.java -k 1 --no-smt` 可以复现。

[ExceptionRegression.java](tests/ExceptionRegression.java) 在 `K=0..3`、关闭 SMT 时检查 [ExceptionCases.java](examples/ExceptionCases.java) 中的 28 个访问点，覆盖赋值失败、跨方法堆写、捕获顺序、重抛、递归、循环和 `finally`，并用 JVM 复现 5 个未捕获的越界。用 `./jbounds examples/ExceptionCases.java -k 3 --no-smt` 对比，同一份代码在 `ee67fea` 上有 2 个 `SAFE`、25 个 `UNKNOWN`、1 个 `UNREACHABLE`，加入异常边后分别为 16、6、6。剩下的 6 个访问点还包括 `bounds(1)` 中由程序自己捕获的越界。

[NullRegression.java](tests/NullRegression.java) 在 `K=0..3` 下检查 [NullCases.java](examples/NullCases.java) 的 40 个访问点。运行 `./jbounds examples/NullCases.java -k 3 --no-smt`，与 `6a0caec` 相比，`SAFE` 从 8 个增至 18 个，`UNREACHABLE` 从 1 个增至 10 个，`UNKNOWN` 从 31 个降至 12 个。改用 `--verify` 可验证浅拷贝、连续复制和稀疏输入等用例中的 10 个越界反例。

## 性能

运行 `make benchmark` 在预热后的 JVM 中分别测量两阶段（`SMT=false`）与三阶段（`SMT=true, SMT_VERIFY=false`）的求解耗时，日志输出至 `build/bench/`。[Benchmark.java](scripts/Benchmark.java) 复用已加载的 Tai-e World，每次迭代重新构建调用图与各阶段求解器，排除 JVM 启动、类加载和 TSV 写盘，并校验每次迭代报告完全一致。

下表数据来自同一 Docker 开发镜像（JDK 17、512 MiB 堆、4 个 JVM 可见处理器、默认 `K=3`），每组启动 3 个独立 JVM，表中取三轮统计量的中位数。两阶段数据见 [docs/benchmark.tsv](docs/benchmark.tsv)（每轮预热 15 次、采样 31 次），三阶段数据见 [docs/benchmark-smt.tsv](docs/benchmark-smt.tsv)（每轮预热 5 次、采样 11 次；分配量为求解线程 Java 堆分配字节数，不含 Z3 原生堆）。

| 样例组 | 两阶段中位数 ms | 三阶段中位数 ms | 三阶段 P90 ms | 三阶段 Java 分配 MiB | 三阶段结果（SAFE / UNSAFE / UNK / UNR） |
|---|---:|---:|---:|---:|---|
| 数值域（`BoundsDesign,EdgeCases`） | 10.651 | 295.303 | 345.001 | 11.30 | 27 / 19 / 0 / 1 |
| 符号执行专项（`SmtCases`） | 7.377* | 160.113 | 195.481 | 3.42 | 17 / 13 / 2 / 0 |
| 过程间（`InterCases` 等） | 5.163 | 146.722 | 181.380 | 4.98 | 18 / 11 / 2 / 4 |
| 入口（`EntryCases`） | 0.490 | 10.502 | 34.810 | 0.05 | 1 / 0 / 0 / 1 |
| 字段与类初始化（`FieldCases,InitChecks`） | 7.888 | 95.201 | 120.851 | 6.59 | 11 / 13 / 1 / 0 |
| 引用链与别名（`PointerCases` 等） | 6.933 | 89.993 | 109.991 | 6.89 | 8 / 9 / 0 / 0 |

*\* `SmtCases` 两阶段数值来自单轮 15 预热 / 31 采样运行；`EntryCases` 在默认入口下没有 `UNKNOWN` 目标，未触发 Z3 查询。*

由于前两阶段在约 5–11 ms 内过滤了大部分安全访问与不可达点，Stage 3 仅需在剩余 `UNKNOWN` 点上运行，在各样例组上中位总耗时控制在 90–300 ms 之间。这些教学与测试样例规模较小，耗时受 JIT 与环境波动影响，不据此推断大型项目的吞吐。

## 范围与限制

分析结果只覆盖选定的入口、已加载的代码和下述模型。缺少上下文的访问标记为 `NOT_COVERED`。超出语言模型时，即使某个访问在当前模型中显示为 `SAFE` 或 `UNREACHABLE`，也不能直接推到完整的运行环境。

- **动态调用与回调**　三个阶段都不解析 `invokedynamic` 的引导方法，包括 `LambdaMetafactory`。Lambda 和方法引用的实现体可能没有调用边。检测到应用 IR 含动态调用时，`--closed-world` 会对本次分析整体退回开放世界，普通字符串拼接也可能触发该保护。显式添加入口只能补充覆盖，无法恢复捕获变量和调用关系。反射、动态加载、任意 native 回调与多线程交错也超出模型。
- **依赖与派发**　请尽量提供完整类路径。Tai-e 对缺失类生成的占位声明（phantom）无法还原继承关系。本工具对涉及的类初始化、字段读写和异常匹配保守处理，无法补全缺失代码。虚调用仍依赖 Tai-e 的 `ClassHierarchyImpl.dispatch`，不保证正确处理菱形接口默认方法、父类私有方法与接口默认方法同名、跨包的包级私有方法同名但不构成覆写等情况。
- **指针与数值抽象（Stage 1 & 2）**　沿已解析的对象引用字段链传播数值，数值字段只跟踪 `int` 和数组外层长度，忽略数组元素内容，从对象数组取出的引用在抽象解释中按未知处理。每个程序点的入口和语句执行布局分别最多 48 个正维度，最大辅助系数 4096。预算超限时丢弃未完成的过程间结果，回退到独立单方法分析（`intra-fallback`）。
- **符号执行建模（Stage 3）**　支持 32 位整型（`boolean`/`byte`/`short`/`char`/`int`）、一维原始类型和引用类型数组、对象字段、静态字段、类初始化、异常抛出与捕获以及 `Math.abs`/`min`/`max`。不支持 `long`/`float`/`double` 算术运算、同时分配多个维度的数组（`NewMultiArray`）、字符串和任意 `native` 方法。外部输入的引用数组可能有不同的运行时类型和任意元素，无法完整枚举。遇到任何未建模操作、有界截断或外部对象输入时，仅允许用于构造反例，禁止将目标提升为 `SAFE`。
- **构造器入口**　形参之间可以别名，形参不能指向尚未初始化的 `this`。以非 `final` 类的构造器为入口时，实际接收者可能是覆盖了方法的子类，Stage 3 不用单一声明类型证明安全。此限制不影响在调用者中分析具体的 `new C(...)`。
- **分配异常**　对对象和数组分配、数组 `clone()`，若当前调用栈可能捕获 `OutOfMemoryError`，Stage 3 保留正常分配路径来寻找反例，禁止仅据该路径证明安全（`smt-oom-handler`）。不预测实际可用堆大小、JVM 数组长度上限或其他资源耗尽行为。
- **类初始化顺序**　[ClassInitialization](src/main/java/bounds/ClassInitialization.java) 将外部入口的静态字段视为未知，不推断全程序类初始化顺序。Stage 3 按新鲜 JVM 的首次主动使用顺序执行 `<clinit>` 以构造可重放反例，同时标记 `class-initializer` 防止误作通用安全证明。Stage 3 递归检查直接和间接父接口。父接口缺失或声明了 `<clinit>` 时停止该路径，已加载且没有初始化器的 JDK 接口可以通过检查。前两阶段为 `E.values()` 保留分配失败和枚举初始化期间底层数组仍为空的异常边。
- **反例重放**　`--verify` 默认关闭。子 JVM 会运行待测代码，请只对可信输入启用。超过 16,000,000 个元素的数组跳过分配（`SKIPPED:large-array`）。目标或待匹配栈帧缺少行号时标为 `SKIPPED:no-line-info`，建议使用 `javac -g`。跳过的反例仍保留 SMT 结论。`VERIFIED` 只能定位到调用链上的类、方法名和行号，无法区分同一行的多次访问或同名重载。
- **检查范围**　仅检查普通数组读写（`LoadArray`/`StoreArray`）的下标合法性，不排除空指针异常，也不检查负长度分配或 `System.arraycopy` 等库方法内部越界。

## 框架与参考

- [Tai-e](Tai-e/)：随附的 Tai-e 0.5.5-SNAPSHOT 框架副本，保留上游 [COPYING](Tai-e/COPYING)、[COPYING.LESSER](Tai-e/COPYING.LESSER) 与 [引用信息](Tai-e/CITATION.bib)。构建脚本加入独立源码目录 [src/main/java/bounds](src/main/java/bounds) 并注册 `bounds` 分析。
- SMT 求解后端：[JavaSMT 6.0.0](https://github.com/sosy-lab/java-smt) 与 [Z3 4.15.4](https://github.com/Z3Prover/z3)。
- 数值抽象域参考：[The Octagon Abstract Domain](https://perso.lip6.fr/Antoine.Mine/publi/article-mine-HOSC06.pdf) 与 [An Improved Tight Closure Algorithm for Integer Octagonal Constraints](https://arxiv.org/abs/0705.4618)。
