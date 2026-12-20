# 综合样例和对照实验

三组可执行的 Java 库共 471 行。另有 127 行的双音轨导出应用串联三个库。这里用自编程序展示具体分析能力，保留有意引入的旧版缺陷和求解器仍无法判定的情况。这些结果不能直接用来估计真实项目的检出率。

## 复现

在项目根目录的开发容器中执行 `make showcase`。已有依赖缓存时可用以下命令。

```sh
make showcase GRADLE_FLAGS="--offline --max-workers=4 --no-daemon"
```

Make 会重建 JAR，再由[演示脚本](../scripts/showcase.sh)编译样例、运行功能测试，生成九组库分析结果和单入口应用报告。[功能测试](tests/WorkloadTests.java) 使用固定随机种子，每组执行 128 轮，另含边界检查和 4 个手写越界输入。测试驱动单独编译，防止固定输入影响被分析的程序。[结果检查](tests/ShowcaseCheck.java) 对齐各配置的访问点，检查关键安全证明和反例的 JVM 重放结果。

构建后也可以单独运行以下命令。

```sh
./jbounds showcase/src --no-smt --mode octagon
./jbounds showcase/src --no-smt --mode full
./jbounds showcase/src --verify --smt-steps 3000 --smt-loops 48 -o build/showcase/report.html
./jbounds showcase/src showcase/app -e LoopStation.export --no-smt -o build/showcase/session.html
```

输出在 `build/showcase/`。先打开 `report.html` 查看三组库样例的源码、调用上下文和反例。再看 `comparison.tsv` 逐点比较配置，`summary.tsv` 汇总各程序的 SAFE 数和全部状态计数。各配置保留 TSV、上下文、见证以及日志。单入口应用结果单列在 `session.html`。

## 在同一批 79 个访问点上比较

前三个程序列统计 SAFE 数。每个 IR 数组读写算一个访问点，同一行的读取和写入分开计数，多个调用上下文只计一次。除逐方法模式外，库分析使用自动入口。在有调用关系的库中，自动入口不等于所有公开 API 都接收任意参数。逐方法模式独立分析每个方法，起始条件也会改变。

| 配置 | 音频 / 27 | 日志 / 27 | 图像 / 25 | SAFE | UNSAFE | UNKNOWN |
|---|---:|---:|---:|---:|---:|---:|
| interval | 0 | 3 | 5 | 8 | 0 | 71 |
| octagon | 8 | 23 | 14 | 45 | 0 | 34 |
| no-stride | 24 | 23 | 14 | 61 | 0 | 18 |
| intra（逐方法） | 24 | 17 | 14 | 55 | 0 | 24 |
| no-fields | 26 | 18 | 14 | 58 | 0 | 21 |
| K=0 | 26 | 22 | 14 | 62 | 0 | 17 |
| K=1 | 26 | 23 | 14 | 63 | 0 | 16 |
| full，K=3 | 26 | 23 | 14 | 63 | 0 | 16 |
| full + SMT，K=3 | 26 | 23 | 23 | 72 | 4 | 3 |

前八组关闭 SMT，每次只相对 full 改变表中所列选项。最后一组对剩余目标启用 SMT，限制为 3000 个状态步、每次调用 48 次回边，使用默认超时并开启 JVM 重放。全部库配置的 NOT_COVERED 和 UNREACHABLE 都是 0。求解器耗时和截断原因可能随环境变化。

## 建议演示顺序

1. **循环步长与倍数关系**。打开 [StereoMixer.split](src/StereoMixer.java#L49)。循环中 `i` 每步前进 1，`p` 前进 2。由 `p = 2i`、`i < frames` 和 `frames <= pcm.length / 2`，可推出 `p + 1 < pcm.length`。在 no-stride 模式下两次读取均为 UNKNOWN，full 下上界分别为 −2、−1。对比 `preview` 中同时变化的三个计数器，以及 `render` 调到 `writeFrame` 后的两次写入。
2. **上下文敏感和动态派发**。[EventJournal.readRecords](src/EventJournal.java#L121) 通过同一个接口选取记录起点。紧凑版从下标 1 起，带校验和的版本从 2 起。K=0 时合并调用者，读取上界为 0。K=1 已能将两种布局与各自的长度检查配对。观察 `mask`、`sameTrailer`，还可比较关闭字段分析前后，副本的长度和返回的末尾下标能否与原对象关联。
3. **同一条写入的三种结论**。在 `report.html` 中展开 [Page.seal](src/EventJournal.java#L30) 的 `words[next]`。固定长度的 `command` 为 SAFE，`legacyEncode` 的反例为 UNSAFE，含异常回滚的 `encode` 仍为 UNKNOWN。聚合报告中一个可复现的越界就足以将该点标为 UNSAFE。
4. **嵌套循环的加宽位置**。对比 [TileCodec.pack](src/TileCodec.java#L22) 和 [unpack](src/TileCodec.java#L38)。内层回边带来列号 x 的增长，下一行的行号 y 来自普通入口。只在回边上加宽后，进入内层循环的行号仍满足 `0 <= y <= 3`。第 28、32、42、44 行的四个访问点在标准 Octagon 下就能证明安全。
5. **SMT 与真实反例**。[TileCodec](src/TileCodec.java) 处理每行打包在一个 int 中的 8 个像素。对 `sample` 中的 `palette[extract(bits, x)]`，掩码 `& 15` 保证下标落在 0 到 15。SMT 在整个图像程序中额外证明 9 处安全，同时发现有符号右移和偏移回绕两类错误。可从 `smt.witnesses.tsv` 查看本次实际生成的输入。

| 预埋缺陷 | 可手算的触发输入 | 实际越界 |
|---|---|---|
| StereoMixer.legacyPeak | 单个采样值，缺少右声道 | 长度 1，读下标 1 |
| EventJournal.legacyEncode → Page.seal | 容量 3，写入一条记录 | 长度 3，写下标 3 |
| TileCodec.legacyRight | 第一行为 0x80000000，取第 0 行 | 有符号右移 28 位得到 −8，调色板长 16 |
| TileCodec.legacyLast | 长度 2，offset 为 2147483645 | 加 3 后回绕到 −2147483648 |

[StereoMixer.peaks](src/StereoMixer.java#L92-L100) 和 `scanPeaks` 的两次采样读取都可以在关闭 SMT 时证明安全。`peaks` 先用 `pcm.length / 2` 分配数组，再用 `i < peaks.length` 控制循环。由 `2 * peaks.length <= pcm.length` 可推出两个下标与 `pcm.length` 的差分别至多为 −2 和 −1。

剩余 3 个 UNKNOWN 分别位于日志批处理中的 `append`、`rollback` 和 `seal`。三处都达到了本次符号执行的步数上限。

## 单独验证跨模块流程

[LoopStation.export](app/LoopStation.java#L112) 调整左右声道和音量，混合双音轨，按八段提取峰值，输出打包缩略图、着色像素和削波标记日志。功能测试独立计算音频、每段峰值和事件记录，检查奇数采样、空轨道、饱和以及标记容量。

此实验只选择一个入口，关闭 SMT。四份源码共 89 个访问点，其中 25 个 SAFE，7 个 UNKNOWN，57 个 NOT_COVERED。旧版缺陷所在的入口没有被导出流程调用。不要把未覆盖点算入安全证明，也不要把这组结果与库分析重复相加。
