# Tai-e Bounds

一个基于 Tai-e 的 Java 过程内数组越界检查器。分析器按方法构造 CFG，对每个数组读写点分别检查 `index >= 0` 和 `index < array.length`，并给出支撑结论的数值界。默认在整数 Octagon 上增加按需选择的倍数维度和比例约束传播。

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
make test          # 构建并运行五组端到端回归测试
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

### 读报告

TSV 每行对应一条 Tai-e `LoadArray` 或 `StoreArray` 语句。相同源码行可能有多条读写。使用 `method`、`line` 和 `stmt` 定位。数组与下标列使用 IR 变量名，`%v` 常为临时变量。

- **SAFE** 表示在抽象状态中 `minIndex >= 0` 且 `maxIndexMinusLength <= -1`。这里只检查下标，未排除空指针异常。
- **UNKNOWN** 表示未证明安全。包括可能的真实越界、精度不足和资源限制，不等于已找到反例。
- **UNREACHABLE** 表示入口状态为底。不会用不可达的语句充当安全证明。

`dimensions` 是该方法选取的正维度数。`note` 标明是否遇到维度、矩阵存储或迭代预算。默认报告在 `build/bounds.tsv`，五种配置的测试报告在 `build/reports/`。

## 设计

分析器位于 [src/main/java/bounds](src/main/java/bounds)。[BoundsAnalysis](src/main/java/bounds/BoundsAnalysis.java) 通过 Tai-e 分析 ID `bounds` 注册，按方法独立读取 IR。分析器使用 Tai-e 对象和真实 CFG，不依赖文本 IR 的变量名或指令编号模式。

- [Dimensions](src/main/java/bounds/Dimensions.java) 从数组访问和条件变量沿定义回溯，结合常数乘法、紧邻比较的除法和自然循环里的自增步长选择维度。步长只影响维度选择。每个方法固定一套维度，避免迭代中矩阵变形。
- [Octagon](src/main/java/bounds/Octagon.java) 以正负节点差分约束矩阵维护变量及其整数倍。先计算最短路和整数紧闭包，再按有符号系数的最大公约数将方向归一化，对成比例的界进行至多两轮加强。约分用向下取整，达到轮次上限只影响精度。m 个正维度对应 2m 个节点，单个矩阵空间为 O(m²)，一次完整闭包为 O(m³)。
- [Transfer](src/main/java/bounds/Transfer.java) 处理赋值、算术、数组长度、引用复制、分支和 switch。每条程序算术指令先计算范围。若不能排除 int 溢出，就遗忘赋值目标及其所有倍数关系。辅助维度表示数学量。Java 除法按向零截断处理，仅在符号条件允许时消去正整数除数。
- [BoundsSolver](src/main/java/bounds/BoundsSolver.java) 通过工作队列合并所有普通控制流边。在循环头延迟加宽，分开保存加宽原值及闭包副本。收敛后再做两轮下降迭代，使用每个访问点的入口状态检查下标。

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

## 范围与限制

- 不跨调用传播参数或返回值，不使用 SMT。未知调用、字段及数组元素读取的结果保守处理。数组变量表示其当前引用的长度，重绑会更新该变量，未跟踪堆中各个数组元素。
- 异常处理器从未知入口分析。普通 CFG 上保留可能抛出异常的执行路径，可能降低精度。对普通数组读写进行检查，不检查负长度分配或 `System.arraycopy` 等库调用。
- 只直接表示有限的双变量关系。`threeVars`、`sum` 需要三变量关系，`parity` 需要同余信息，在完整模式中仍为 UNKNOWN。
- 每方法最多 48 个正维度，最大辅助系数为 4096。缺失维度回退到类型范围。矩阵或迭代预算耗尽时，整方法返回 UNKNOWN。

## 框架与参考

[Tai-e](Tai-e/) 是项目内随附的 Tai-e 0.5.5-SNAPSHOT 框架，来自课程提供的框架副本，保留上游 [COPYING](Tai-e/COPYING)、[COPYING.LESSER](Tai-e/COPYING.LESSER) 和 [引用信息](Tai-e/CITATION.bib)。构建脚本加入独立源码目录，注册了 bounds 分析，移除了 Lab 专用任务与求解器依赖。

数值域参考 [The Octagon Abstract Domain](https://perso.lip6.fr/Antoine.Mine/publi/article-mine-HOSC06.pdf) 与 [An Improved Tight Closure Algorithm for Integer Octagonal Constraints](https://arxiv.org/abs/0705.4618)。
