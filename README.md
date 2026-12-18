# Tai-e Bounds

基于 Tai-e 的两阶段 Java 数组越界检查器。先用流敏感指针分析解析对象、字段与调用目标，再为每个方法上下文选择需要的维度，用带倍数维度的整数 Octagon 跟踪数值关系。两阶段默认使用最近 3 个调用点区分上下文。每个数组访问点分别检查 `index >= 0` 和 `index < array.length`，并给出支撑结论的数值界。

## 运行

依赖 JDK 17、Bash、GNU Make 和 Gradle Wrapper。首次构建需要下载 Gradle 和依赖。使用 Docker 时可复用 `sa-labs-dev:latest` 和 `sa-labs-gradle` 缓存卷。第一次使用且本机没有该镜像时，在本项目根目录构建。

```sh
docker build -f Dockerfile.dev -t sa-labs-dev:latest .
```

Windows 用户运行 `start-dev.bat` 进入容器。Linux 用户也可以运行以下命令。

```sh
docker run --rm -it -v "$PWD:/workspace/handout" -v sa-labs-gradle:/opt/gradle-cache sa-labs-dev:latest bash
```

在项目根目录运行以下任一命令。

```sh
make demo          # 构建、编译样例、分析 BoundsDesign、打印报告
make inter-demo    # 构建并分析跨方法样例，输出 build/inter.tsv
make field-demo    # 构建并打印队列、别名和类初始化的逐上下文报告
make pointer-demo  # 只分析已初始化的 A.push 调用示例，输出 build/pointer.contexts.tsv
make test          # 数值域、过程间、堆、入口、回退和维度压力测试
make benchmark     # 在预热后的 JVM 中重复求解各组样例
make build         # 只构建含依赖的 Tai-e JAR
```

已有完整缓存时可在 make 命令后追加 `GRADLE_FLAGS="--offline --no-daemon --max-workers=4"`。为减少 Docker Desktop 的文件访问开销，容器内会把构建输入暂存到临时目录，在那里运行 Gradle，再将 JAR 写回 `Tai-e/build/`。设置 `BOUNDS_STAGE=0` 可直接在挂载目录构建。

### 分析自己的程序

先执行一次 `make build`。例如将源文件编译到 `build/input`，再按完整类名指定待分析类。无需 main 方法。

```sh
mkdir -p build/input
javac -g -d build/input examples/EdgeCases.java
make analyze CLASSES=build/input INPUT=EdgeCases MODE=full REPORT=build/edges.tsv
```

`make analyze` 直接使用当前 JAR。修改分析器后请重新构建。等价的 Tai-e 命令为

```sh
java -jar Tai-e/build/tai-e-all-0.5.5-SNAPSHOT.jar \
  -cp build/input --input-classes EdgeCases \
  -a bounds=mode:full --output build/edges.tsv
```

### 调用上下文

`make inter-demo` 会加载 [InterCases.java](examples/InterCases.java) 中所有示例类。初次构建后可以用同一 JAR 快速比较多种配置。

```sh
make analyze INPUT=InterCases K=3 REPORT=build/k3.tsv
make analyze INPUT=InterCases K=2 REPORT=build/k2.tsv
make analyze INPUT=InterCases K=0 REPORT=build/k0.tsv
make analyze INPUT=InterCases INTER=false REPORT=build/intra.tsv
make analyze INPUT=InterCases ENTRY=InterCases.mixed REPORT=build/mixed.tsv
```

| Make 变量 | Tai-e 选项 | 默认值 | 含义 |
|---|---|---|---|
| `INTER` | `inter` | true | 设为 false 可单独分析每个方法，忽略入口限制，把调用返回值视为未知 |
| `FIELDS` | `fields` | true | 跟踪 int 字段和数组字段的长度。设为 false 关闭字段数值传播，仍保留调用目标解析 |
| `K` | `k` | 3 | 保留最近 K 个调用位置。0 仍传播参数和返回值，所有调用共享一个方法实例 |
| `ENTRY` | `entry` | auto | 支持 auto、all 或 `包名.类名.方法名`，指定名称时纳入同名重载 |
| `CLOSED_WORLD` | `closed-world` | false | 确认已加载全部可能实现时，可以开启闭世界类层次分析 |
| `MAX_CONTEXTS` | `max-contexts` | 4096 | 整个程序的方法实例总数上限，包含入口实例 |
| `MODE` | `mode` | full | 数值域配置，见下方实验 |

命令行也可以传 `-a "bounds=mode:full;inter:true;k:3;entry:InterCases.mixed"`。一次分析多个类时，`INPUT` 是逗号分隔的完整类名。仅在 classpath 上的类未必被加载，尤其是没有直接引用的子类。可用 `--app-class-path` 将整个应用目录交给 Tai-e。

入口决定报告的适用范围。默认优先选择 Tai-e 指定的主方法，否则查找标准的 `public static void main(String[])`。没有主方法时，选择应用调用图中没有外部入边的强连通分量，把其中每个方法作为独立入口。这也涵盖没有其他调用者的递归组。类初始化器总是额外的入口。分析可被任意外部代码调用的库时，建议使用 `ENTRY=all`，此时每个方法还会接收一份未知参数。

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

先运行 `make field-demo`，再用以下命令单独检查三个调用者。报告中的 UNKNOWN 表示未能证明安全。

```sh
make analyze INPUT=FieldCases,IntQueue ENTRY=FieldCases.session REPORT=build/session.tsv
make analyze INPUT=FieldCases,IntQueue ENTRY=FieldCases.drain REPORT=build/drain.tsv
make analyze INPUT=FieldCases,IntQueue ENTRY=FieldCases.overflow REPORT=build/overflow.tsv
```

| 入口 | 调用方式 | 逐上下文结果 |
|---|---|---|
| `session` | `n >= 2` 时通过原引用和别名，连续写两次、读两次 | 两次写和两次读的下标依次为 0、1、0、1，全部 SAFE |
| `drain` | 由 `tail < data.length` 控制入队，再由 `head < tail` 控制出队 | 两个循环中的访问均为 SAFE |
| `overflow` | 容量为 1 时连续入队两次 | 第一次 SAFE，第二次下标为 1 且等于长度，报告 UNKNOWN |

`advance` 的方法体并未读取数组。分析器保留入口快照，得到 `tail_out = tail_in + 1`，再和调用者的 `tail_in < data.length` 一起推得 `tail_out <= data.length`。这个关系可以传回 `drain`，帮助证明出队安全。`take` 的后置自增则使用旧值访问数组，并把新值传回调用方。

另一个例子是 `factory`。方法 `paired(n)` 分配长度为 `2 * (n + 1)` 的数组并设置 `tail = n`，调用者访问 `q.data[2 * q.tail + 1]`。调用者选择的 `2 * q.tail` 维度也会传给工厂方法，因此能将 `2 * tail - data.length = -2` 带回调用者。在这个访问点，普通 Octagon 得到 UNKNOWN，完整模式得到 SAFE。

若只分析 `IntQueue.take` 或使用 `ENTRY=all`，方法还可以在任意对象状态下被调用。此时没有自动假定的类不变式，`data[head++]` 会得到 UNKNOWN。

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
make analyze INPUT=PointerCases,A,IntQueue ENTRY=A.push REPORT=build/external.tsv
make analyze INPUT=PointerCases,A,IntQueue ENTRY=PointerCases.overflow REPORT=build/overflow.tsv
```

| 入口 | `put` 的上下文 | `minIndex` | `maxIndexMinusLength` | 判定 |
|---|---|---:|---:|---|
| `PointerCases.viaField` | 唯一一次入队 | 0 | −10 | SAFE |
| `A.push` | 无外部初始化信息 | −2147483648 | 2147483647 | UNKNOWN |
| `PointerCases.overflow` | 第一次入队 | 0 | −1 | SAFE |
| `PointerCases.overflow` | 第二次入队 | 1 | 0 | UNKNOWN |

### 读报告

TSV 每行对应一条 Tai-e `LoadArray` 或 `StoreArray` 语句。相同源码行可能有多条读写。使用 `method`、`line` 和 `stmt` 定位。数组与下标列使用 IR 变量名，`%v` 常为临时变量。

- **SAFE** 表示在抽象状态中 `minIndex >= 0` 且 `maxIndexMinusLength <= -1`。这里只检查下标，未排除空指针异常。
- **UNKNOWN** 表示未证明安全。包括可能的真实越界、精度不足和资源限制，不等于已找到反例。
- **UNREACHABLE** 表示在本次选择的入口和调用模型下没有可达状态。`note=no-context` 表示整个方法都没有收到调用。它不排除程序通过其他入口、反射或未建模的回调进入。

明细的 `dimensions` 是该上下文选取的正维度数，汇总行取各上下文的最大值。`note` 标明是否遇到维度、矩阵存储或迭代预算。默认汇总报告在 `build/bounds.tsv`，逐上下文明细在 `build/bounds.contexts.tsv`。指定其他报告名时，明细会使用对应的文件名加 `.contexts.tsv`。回归测试报告在 `build/reports/`。

汇总取所有可达上下文中最小的下标下界、最大的下标减长度上界。只有所有可达上下文都安全，才会报告 SAFE。明细最后一列按从旧到新的顺序列出调用者方法、`@IR编号` 和源码行。ROOT 表示入口，星号表示 K=0，INTRA 表示过程内分析。

例如 `InterCases.mixed` 在数组非空时依次调用 `read(a, 0)` 和 `read(a, a.length)`。K=3 时，`read` 内同一条读语句有两条明细，分别为 SAFE 和 UNKNOWN，汇总为 UNKNOWN。

## 设计

分析器位于 [src/main/java/bounds](src/main/java/bounds)。[BoundsAnalysis](src/main/java/bounds/BoundsAnalysis.java) 通过 Tai-e 分析 ID `bounds` 注册，共享同一方法的 IR 和 CFG。分析器使用 Tai-e 对象和真实 CFG，不依赖文本 IR 的变量名或指令编号模式。

### 第一阶段 · 指针分析

[PointsTo](src/main/java/bounds/PointsTo.java) 与 [PointerAnalysis](src/main/java/bounds/PointerAnalysis.java) 沿用 A5 的分配点抽象、工作队列、调用时传堆和返回时恢复局部变量的做法。独立项目没有对课程仓库的构建依赖。

- 每个普通对象的 `new` 语句对应一个 `Obj`，跨上下文共享身份。外部入口的 `this` 和对象形参有单独的符号对象，不同外部对象可能别名。静态字段按解析出的字段声明区分。
- 每个程序点记录局部引用、实例引用字段和静态引用字段的 points-to 集合。复制和类型转换传播集合，汇合取并集。未建模的来源为未知。对未知对象的字段写入可能影响相同声明的所有对象。
- 每个分配点沿执行路径维护 `ZERO / ONE / MANY`。多次执行同一条 `new` 时，旧引用仍在集合里，但失去“确定指向最近一次分配”的标记。被调方法重用该分配点时，返回后也会撤销调用者旧引用的标记。目标唯一且对象唯一或确定为最新实例时可强更新。旧实例可能仍被读取的字段另保留弱更新的汇总值。对这类数值只读取区间界，避免从同一分配点错误推出两个不同实例的字段值相等。
- [CallGraph](src/main/java/bounds/CallGraph.java) 提供类层次调用图，用于选择入口、识别递归和处理未知接收者。指针分析按实际接收者集合派发虚调用和接口调用，按目标方法分组接收者，并传入相应的实参。保留未知子类和库代码可能产生的影响。返回时只引入调用前已有或这次调用可能创建的对象。
- 第一阶段保守地沿数值分支的所有普通出边传播。第二阶段可排除数值上不可达的路径，不会反过来修改 points-to 集合。因此日志中的指针上下文可能比数值上下文多。

### 第二阶段 · 选择维度与检查下标

[HeapPlan](src/main/java/bounds/HeapPlan.java) 为每个方法上下文选取局部变量和堆位置。先从下标、数组、分支和调用边界沿定义回溯。当某个字段读取影响结果时，继续追溯对该位置写入的右值。再沿调用边向上传播输入依赖和可能写入的字段集合，向下仅传递调用者需要且被调用者可能改变的输出位置。这个过程会迭代到不动点，包含从工厂方法返回的对象及其字段。

只有整数和数组的外层长度进入矩阵。普通引用只在第一阶段参与地址和调用目标解析。数组字段的长度随引用赋值复制，重绑字段不会改变已有局部引用保存的长度。对于只访问自身字段的叶子方法，若每条来边都有确定的单一接收者，同一字段可共用一个数值坐标。投影时仅绑定本条边的接收者。混合接收者、未知来源或存在其他堆访问时放弃该优化。

- [CallBinding](src/main/java/bounds/CallBinding.java) 在入参和出参之间按对应坐标投影约束。对于被改写的形参和共享字段保留入口快照。返回时，在临时矩阵中同时表示调用前后的值，合并约束并做闭包后再投影掉旧值。这也覆盖 `x = f(x)`、字段自增和返回数组长度。方法内重绑形参不影响调用者的变量，修改形参所指对象的字段则对调用者可见。
- [Dimensions](src/main/java/bounds/Dimensions.java) 从数组访问和条件变量沿定义回溯，结合常数乘法、紧邻比较的除法和自然循环里的自增步长选择维度。步长只影响维度选择。在实参与形参、返回值与接收变量、不同上下文的共享堆位置之间先传递需要的系数，让纯转发方法也能保存倍数关系。确定维度后才开始传播状态。
- [Octagon](src/main/java/bounds/Octagon.java) 以正负节点差分约束矩阵维护变量及其整数倍。先计算最短路和整数紧闭包，再按有符号系数的最大公约数将方向归一化，对成比例的界进行至多两轮加强。约分用向下取整，达到轮次上限只影响精度。m 个正维度对应 2m 个节点，单个矩阵空间为 O(m²)，一次完整闭包为 O(m³)。
- [Transfer](src/main/java/bounds/Transfer.java) 处理赋值、算术、数组长度、字段读写、引用复制、分支和 switch。每条程序算术指令先计算范围。若不能排除 int 溢出，就遗忘赋值目标及其所有倍数关系。辅助维度表示数学量。Java 除法按向零截断处理，仅在符号条件允许时消去正整数除数。
- [BoundsSolver](src/main/java/bounds/BoundsSolver.java) 将工作队列的节点定义为方法、调用串和语句。每个克隆有独立的入口、局部状态和返回边。入口变化后继续分析被调函数，出口变化后只重新调度已登记的调用点。到达 K 层后只丢弃最旧的调用位置，仍可进入更深的调用或递归。循环头、递归入口和递归返回边采用延迟加宽，保留原始加宽结果和闭包副本。收敛后沿上下文顺序和逆序各做一次下降迭代。

### 跨方法传递的例子

```java
static int last(int[] a) { return a.length - 1; }

static void write(int[] a) {
    if (a.length > 0) a[last(a)] = 42;
}
```

调用者先传入长度至少为 1 的事实。出口保留 `ret - a.length = -1` 并映射回调用者，因此即使长度不确定也能证明下标合法。若调用直接给紧随其后的分支提供条件，且该分支只有这一条入边，求解器会在合并不同返回路径之前分别检验条件。这使 `if (valid(a, i)) a[i] = 42` 能利用 `valid` 返回真时的约束。

数组读写本身用执行前的状态检查，正常后继才能假设这次下标合法。例如 `checkedLoad(a, i)` 首次读可能越界，所以仍是 UNKNOWN。若它正常返回，再次使用 `a[i]` 可以证明安全。把后一次访问换成 `b[i]` 就没有这项保证。

### 为什么需要比例传播

在 [twoHops](examples/BoundsDesign.java) 中，循环条件里没有出现 `2*i`。

```java
if (x >= 0 && x <= a.length / 2) {
    int j = 0;
    for (int i = 0; i < x; i++, j += 2) a[j + 1] = 7;
}
```

表达式提示跟踪 `2*x`，循环步长提示跟踪 `2*i`。循环头能保持 `j = 2*i`。将 `i - x <= -1` 传播为 `2*i - 2*x <= -2`，再结合 `2*x <= a.length`，得到 `j + 1 < a.length`。

## 回归实验

[BoundsDesign.java](examples/BoundsDesign.java) 有 25 个方法，含 16 个安全方法和 9 个带具体越界输入的方法。仅当一个方法的所有读写都被证明安全时才算证明该方法。样例刻意使用动态长度与变量关系，表中数字只描述这组测试。

| MODE | 分析能力 | 证明安全的方法数 |
|---|---|---:|
| interval | 每步投影到独立区间 | 0 / 16 |
| octagon | 普通整数 Octagon | 5 / 16 |
| scales | 表达式和步长选择倍数维度，同步一元界 | 11 / 16 |
| no-stride | 只从表达式选择维度，开启比例传播 | 12 / 16 |
| full | 表达式、步长、比例传播全部开启 | 13 / 16 |

[EdgeCases.java](examples/EdgeCases.java) 另测数组重绑、别名、嵌套循环、负数溢出、异常处理等。共检查 47 个访问点。[Regression.java](tests/Regression.java) 会在 JVM 上重放 9 组越界输入，并保证没有一个模式将对应方法判为安全。

[InterCases.java](examples/InterCases.java) 与 [EntryCases.java](examples/EntryCases.java) 增加了 37 个访问点。[InterRegression.java](tests/InterRegression.java) 对照 K=0 到 3、过程内基线、显式入口、动态派发和资源回退，并重放 11 个具体越界输入。下表只统计 InterCases 及其配套类的 35 个访问点，使用默认开放类层次。

| 调用配置 | SAFE | UNKNOWN | UNREACHABLE |
|---|---:|---:|---:|
| INTER=false | 1 | 34 | 0 |
| K=0 | 15 | 16 | 4 |
| K=1 | 17 | 14 | 4 |
| K=2 | 17 | 14 | 4 |
| K=3 | 18 | 13 | 4 |

在 `depth` 中，两处调用经过 `path → middle → half`。K=2 时，`half` 合并来自 0 和 10 的输入，第一处下标范围为 [0, 5]。K=3 时能分开两次调用，长度为 1 的数组只会使用下标 0。在这组样例中明确启用闭世界后，还能证明 `dispatch` 的两个已知实现均安全。不可达不计作安全。

[FieldCases.java](examples/FieldCases.java) 和 [InitChecks.java](examples/InitChecks.java) 另有 25 个访问点。[FieldRegression.java](tests/FieldRegression.java) 对比不同入口和字段配置，检查每个队列调用点的上下界，并在 JVM 上重放 13 个越界反例。所有反例在默认分析中均为 UNKNOWN，另一个 UNKNOWN 对应可能改写字段的 native 调用。

| 字段样例配置 | SAFE | UNKNOWN | UNREACHABLE |
|---|---:|---:|---:|
| FIELDS=false | 0 | 25 | 0 |
| INTER=false | 2 | 23 | 0 |
| K=0，ENTRY=auto | 9 | 16 | 0 |
| K=3，MODE=octagon | 10 | 15 | 0 |
| K=3，ENTRY=auto，MODE=full | 11 | 14 | 0 |
| K=3，ENTRY=all | 9 | 16 | 0 |

[PointerCases.java](examples/PointerCases.java) 与 [PointerRegression.java](tests/PointerRegression.java) 对比跨对象调用、引用字段替换、工厂返回、静态引用、类型派发、别名和同一分配点的多个实例。还会在 JVM 上重放 10 个越界反例。该组包含 `IntQueue` 中复用的访问点，按测试组独立计数。

| 版本 | 按访问点计 SAFE | 按上下文计 SAFE | 经 `A.push` 进入 `put` 的安全上下文 |
|---|---:|---:|---:|
| 旧提交 `08473df` | 3 / 17 | 3 / 29 | 0 / 13 |
| 两阶段，K=3 | 8 / 17 | 17 / 29 | 9 / 13 |

旧测试的 109 个访问点保持原有判定。新组中 `put` 有 13 个来自 `A.push` 的上下文，其中 9 个 SAFE，另外 4 个分别涉及确实越界的第二次入队、两种可能的别名写入和未知的 native 调用。汇总该语句时仍为 UNKNOWN。

[回归脚本](tests/regression.sh) 动态生成 64 个不同分配点调用同一个 `use` 方法的压力测试。K=3 时每个 `use` 上下文有 4 维，分别证明下标为 0、长度为 1 到 64 的访问安全。K=0 时 `use` 合并所有实参对象，达到维度上限并报告 UNKNOWN。各调用者返回后的独立访问仍可证明安全。另一个方法创建 64 个无关队列，活跃的数组访问只需要 4 维。

### 性能

运行 `make benchmark` 可复现当前实现的单轮测量。可以用 `WARMUP=15 SAMPLES=31 make benchmark` 调整预热和采样次数。[基准脚本](scripts/benchmark.sh) 会将各组日志写到 `build/bench/`。[基准程序](scripts/Benchmark.java) 复用已经加载的 Tai-e World，每次重新构造调用图和求解器，计入两个阶段及内存报告的生成，排除 JVM 启动、类加载和 TSV 写盘。每次重复都校验报告一致。

下表比较 `08473df` 和当前实现。两版均在同一 Docker 开发镜像中使用 JDK 17、512 MiB Java 堆、4 个 JVM 可见处理器和同一批样例，采用默认 K=3。每版每组启动 3 个独立 JVM，交替运行，每个进程预热 15 次、测量 31 次，表中取三轮对应统计量的中位数。分配量统计求解线程单次求解所分配的字节数，取中位数，不代表峰值内存。[各轮测量数据](docs/benchmark.tsv) 保留了每组的样本量及安全点数。

| 样例组 | 旧版中位数 ms | 两阶段中位数 ms | 旧版 P90 ms | 两阶段 P90 ms | 旧版分配 MiB | 两阶段分配 MiB |
|---|---:|---:|---:|---:|---:|---:|
| 数值域 | 11.207 | 10.651 | 12.609 | 11.775 | 10.18 | 8.88 |
| 过程间 | 5.656 | 5.163 | 6.983 | 6.013 | 4.25 | 3.10 |
| 入口 | 0.575 | 0.490 | 0.711 | 0.582 | 0.12 | 0.05 |
| 字段 | 8.150 | 7.888 | 9.284 | 8.855 | 6.46 | 5.00 |
| 引用链与别名 | 6.796 | 6.933 | 7.359 | 10.562 | 4.89 | 5.28 |

原有四组样例的中位耗时均略有下降。新增的引用链样例上，两阶段分析多证明了 14 个安全上下文，中位耗时增加约 0.14 ms，P90 增加约 3.2 ms。这些小程序的测量受 JVM 即时编译和运行环境影响，不据此推断大型项目的速度。

## 范围与限制

- 可以沿已解析的对象引用字段链传播数值，精度受分配点和调用上下文合并影响。数值字段只支持 `int` 和数组外层长度。忽略数组元素内容，从对象数组取出的引用按未知处理。未推断空值安全、任意类不变式，也未使用 SMT。
- 对确定的目标直接更新，对可能别名的其他字段合并写前和写后的值。无法确定来源时，读取按未知处理，写入会影响所有可能别名。调用返回时，未能对应到被调方输出值的潜在受影响字段会被遗忘。未知调用及异常处理器会保守地使可变字段信息失效。
- [类初始化处理](src/main/java/bounds/ClassInitialization.java) 将外部入口的静态字段视为未知。可以利用显式初始化和后续写入。类初始化器作为独立入口分析，不推断全程序的类初始化顺序。首次主动使用其他类时，若可能执行隐式初始化器，会先遗忘字段值。方法内所有路径上已完成的类初始化无需重复处理。
- 仅沿已解析的普通应用调用边传播。未知调用允许正常返回任意值。没有展开库实现、反射、动态调用、框架回调和多线程调度。输入类不完整时不要开启闭世界。
- 异常处理器从未知入口分析。对必然越界的访问不传播正常后继，其他可能抛异常的语句仍可能保留多余的正常路径。对普通数组读写进行检查，不检查负长度分配或 `System.arraycopy` 等库调用。
- 只直接表示有限的双变量关系。`threeVars`、`sum` 需要三变量关系，`parity` 需要同余信息，在完整模式中仍为 UNKNOWN。
- 每个方法上下文最多 48 个正维度，最大辅助系数为 4096。缺失维度回退到类型范围。若上下文总数、矩阵存储估算或迭代次数超限，将丢弃本次未完成的过程间结果，重新独立分析所有方法，并在 note 中注明 `intra-fallback`。单方法仍超限时该方法返回 UNKNOWN。

## 框架与参考

[Tai-e](Tai-e/) 是项目内随附的 Tai-e 0.5.5-SNAPSHOT 框架，来自课程提供的框架副本，保留上游 [COPYING](Tai-e/COPYING)、[COPYING.LESSER](Tai-e/COPYING.LESSER) 和 [引用信息](Tai-e/CITATION.bib)。构建脚本加入独立源码目录，注册了 bounds 分析，移除了 Lab 专用任务与求解器依赖。

数值域参考 [The Octagon Abstract Domain](https://perso.lip6.fr/Antoine.Mine/publi/article-mine-HOSC06.pdf) 与 [An Improved Tight Closure Algorithm for Integer Octagonal Constraints](https://arxiv.org/abs/0705.4618)。
