# Tai-e Bounds

基于 Tai-e 的 Java 数组越界检查器。默认使用最近 3 个调用点区分方法上下文，在带倍数维度的整数 Octagon 上跟踪局部变量、对象字段、静态字段、数组长度和返回值之间的关系。每个数组访问点分别检查 `index >= 0` 和 `index < array.length`，并给出支撑结论的数值界。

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
make test          # 构建并运行数值域、过程间、字段、入口与回退测试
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
| `FIELDS` | `fields` | true | 跟踪直接的 int 字段和数组字段的长度。设为 false 可关闭字段跟踪及其接收者来源分析 |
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

### 读报告

TSV 每行对应一条 Tai-e `LoadArray` 或 `StoreArray` 语句。相同源码行可能有多条读写。使用 `method`、`line` 和 `stmt` 定位。数组与下标列使用 IR 变量名，`%v` 常为临时变量。

- **SAFE** 表示在抽象状态中 `minIndex >= 0` 且 `maxIndexMinusLength <= -1`。这里只检查下标，未排除空指针异常。
- **UNKNOWN** 表示未证明安全。包括可能的真实越界、精度不足和资源限制，不等于已找到反例。
- **UNREACHABLE** 表示在本次选择的入口和调用模型下没有可达状态。`note=no-context` 表示整个方法都没有收到调用。它不排除程序通过其他入口、反射或未建模的回调进入。

`dimensions` 是该方法选取的正维度数。`note` 标明是否遇到维度、矩阵存储或迭代预算。默认汇总报告在 `build/bounds.tsv`，逐上下文明细在 `build/bounds.contexts.tsv`。指定其他报告名时，明细会使用对应的文件名加 `.contexts.tsv`。回归测试报告在 `build/reports/`。

汇总取所有可达上下文中最小的下标下界、最大的下标减长度上界。只有所有可达上下文都安全，才会报告 SAFE。明细最后一列按从旧到新的顺序列出调用者方法、`@IR编号` 和源码行。ROOT 表示入口，星号表示 K=0，INTRA 表示过程内分析。

例如 `InterCases.mixed` 在数组非空时依次调用 `read(a, 0)` 和 `read(a, a.length)`。K=3 时，`read` 内同一条读语句有两条明细，分别为 SAFE 和 UNKNOWN，汇总为 UNKNOWN。

## 设计

分析器位于 [src/main/java/bounds](src/main/java/bounds)。[BoundsAnalysis](src/main/java/bounds/BoundsAnalysis.java) 通过 Tai-e 分析 ID `bounds` 注册，共享同一方法的 IR 和 CFG。分析器使用 Tai-e 对象和真实 CFG，不依赖文本 IR 的变量名或指令编号模式。

- [CallGraph](src/main/java/bounds/CallGraph.java) 解析静态、特殊调用及类层次上的虚调用与接口调用。对来源全部可追溯到局部 new 的接收者，只考虑可能的分配类型。开启字段跟踪时，求解器还能沿当前调用串回溯 this 和对象实参，从确定的分配类型解析虚调用。默认对可被未知子类重写的方法保留未知返回分支。即使开启闭世界，已知的 native 或库实现仍按未知返回处理。
- [Fields](src/main/java/bounds/Fields.java) 在 CFG 上跟踪确定的引用来源。实例字段按对象来源和解析后的字段声明区分，静态字段按声明区分。直接复制和类型转换保留来源。循环再次执行同一分配点时，旧引用不再代表这次的新对象。分支汇合处只保留一致的来源。方法间先计算需要传递的字段及可能写入的字段，也会把使用返回对象时所需的字段传回工厂方法。
- [CallBinding](src/main/java/bounds/CallBinding.java) 在入参和出参之间按对应坐标投影约束。对于被改写的形参和共享字段保留入口快照。返回时，在临时矩阵中同时表示调用前后的值，合并约束并做闭包后再投影掉旧值。这也覆盖 `x = f(x)`、字段自增和返回数组长度。方法内重绑形参不影响调用者的变量，修改形参所指对象的字段则对调用者可见。
- [Dimensions](src/main/java/bounds/Dimensions.java) 从数组访问和条件变量沿定义回溯，结合常数乘法、紧邻比较的除法和自然循环里的自增步长选择维度。步长只影响维度选择。在实参与形参、返回值与接收变量之间先传递需要的系数，让纯转发方法也能保存倍数关系。确定维度后才开始传播状态。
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

## 范围与限制

- 字段支持限于直接的 `int` 值和数组的外层长度。可跟踪 this、对象参数、局部新对象和方法返回对象。数组字段重绑不会改变已有局部变量所指数组的长度。暂不跟踪数组元素、对象引用字段组成的访问链、空值性或任意类不变式。没有引入 SMT 或完整的指针分析。
- 对确定的目标直接更新，对可能别名的其他字段合并写前和写后的值。无法确定来源时，读取按未知处理，写入会影响所有可能别名。调用返回时，未能对应到被调方输出值的潜在受影响字段会被遗忘。未知调用及异常处理器会保守地使可变字段信息失效。
- 外部入口的静态字段初始未知。可以利用显式初始化和后续写入。类初始化器作为独立入口分析，不推断全程序的类初始化顺序。首次主动使用其他类时，若可能执行隐式初始化器，会先遗忘字段值。方法内所有路径上已完成的类初始化无需重复处理。
- 仅沿已解析的普通应用调用边传播。未知调用允许正常返回任意值。没有展开库实现、反射、动态调用、框架回调和多线程调度。输入类不完整时不要开启闭世界。
- 异常处理器从未知入口分析。对必然越界的访问不传播正常后继，其他可能抛异常的语句仍可能保留多余的正常路径。对普通数组读写进行检查，不检查负长度分配或 `System.arraycopy` 等库调用。
- 只直接表示有限的双变量关系。`threeVars`、`sum` 需要三变量关系，`parity` 需要同余信息，在完整模式中仍为 UNKNOWN。
- 每方法最多 48 个正维度，最大辅助系数为 4096。缺失维度回退到类型范围。若上下文总数、矩阵存储估算或迭代次数超限，将丢弃本次未完成的过程间结果，重新独立分析所有方法，并在 note 中注明 `intra-fallback`。单方法仍超限时该方法返回 UNKNOWN。

## 框架与参考

[Tai-e](Tai-e/) 是项目内随附的 Tai-e 0.5.5-SNAPSHOT 框架，来自课程提供的框架副本，保留上游 [COPYING](Tai-e/COPYING)、[COPYING.LESSER](Tai-e/COPYING.LESSER) 和 [引用信息](Tai-e/CITATION.bib)。构建脚本加入独立源码目录，注册了 bounds 分析，移除了 Lab 专用任务与求解器依赖。

数值域参考 [The Octagon Abstract Domain](https://perso.lip6.fr/Antoine.Mine/publi/article-mine-HOSC06.pdf) 与 [An Improved Tight Closure Algorithm for Integer Octagonal Constraints](https://arxiv.org/abs/0705.4618)。
