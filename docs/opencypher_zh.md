# openCypher 兼容性

[English](opencypher.md)

PandaDB 正在逐步实现 openCypher，完整兼容仍是开发目标。兼容测试采用官方 `org.opencypher:tck-api_2.13:1.0.0-M23` 及其对应的 TCK 语料，固定版本以保持统计分母一致。

## 统计口径

测试集展开后包含 3,896 个场景，其中正向场景 3,201 个，预期错误场景 695 个。场景模板中的每一组示例参数单独计数。正向解析指标检查主查询，执行校验还包括初始化、参数、返回列和值、指定的行顺序以及图数据变更。

报告分别记录三项指标。

| 指标 | 通过条件 |
| --- | --- |
| 正向解析 | 场景中的全部主查询都能解析 |
| 正向执行 | 官方结果断言与副作用断言全部通过 |
| 预期错误 | 错误类型、发生阶段和具体错误类别满足官方断言 |

未分类异常保留明确的 `Unclassified` 详情和实现错误类型。适配器不使用通配错误类别将任意异常计为通过。不支持的初始化语句、结果值类型及可选功能失败也保留在分母中。

仓库中的[分类报告](opencypher-results/summary.tsv)记录当前结果，[初始基线](opencypher-results/baseline.tsv)采用相同版本的测试集与值转换方式，[对比报告](opencypher-results/comparison.tsv)分别展示解析和执行指标。此前基于本地文件的解析审计统计了 3,202 条主查询，不能与本次固定版本、按场景统计的分母混用。

2027-01-01 的完整运行结果如下。67 项本地回归测试全部通过，修改前已通过的 624 个正向场景全部保持通过。

| 指标 | 初始基线 | 当前结果 |
| --- | --- | --- |
| 正向解析 | 1,762 / 3,201 · 55.05% | 3,201 / 3,201 · 100.00% |
| 正向执行 | 624 / 3,201 · 19.49% | 3,192 / 3,201 · 99.72% |
| 预期错误 | 0 / 695 · 0.00% | 695 / 695 · 100.00% |

正向与预期错误场景共通过 3,887 / 3,896。时间表达式（1,004 / 1,004）、`MATCH`（140 / 140）、`MERGE`（62 / 62）、`CALL`（36 / 36）和 `UNION`（8 / 8）的正向场景全部通过。结果仅适用于固定版本的测试集，不能等同于语言规范条款的实现比例。

## 运行测试

```sh
sbt test
sbt 'Test / runMain pandadb.OpenCypherAudit'
sbt 'Test / runMain pandadb.OpenCypherAudit --filter expressions/quantifier --output target/opencypher-quantifiers'
sbt 'Test / runMain pandadb.OpenCypherAudit --check src/test/resources/opencypher-supported.txt'
```

默认输出目录为 `target/opencypher`。`scenarios.tsv` 记录每个场景的结果、最后执行阶段和失败详情，`summary.tsv` 按类别汇总，`passing.txt` 列出全部通过场景的标识。

完整运行 `--check` 时还会检查 M23 场景总数和所有正向场景的主查询解析结果。任何已通过场景发生失败或未被选中执行，都会导致进程失败。GitHub Actions 工作流运行回归测试与完整 TCK，校验已通过清单并保存报告。CI 通过表示清单中的支持能力得到保留，其余 TCK 失败仍会在报告中列出。

审核完整运行结果后，可将 `target/opencypher/passing.txt` 复制到 `src/test/resources/opencypher-supported.txt`，扩大持续校验的范围。接受变更前应检查被移除的场景标识。分类统计和失败报告用于定位后续工作。

## 执行适配器

每个场景在临时 RocksDB 中使用独立、未提交的写事务。初始化与主查询通过 PandaDB 查询引擎执行，并能看到本场景前面步骤的变更。关闭事务会丢弃该场景的写入，审计结束后删除临时数据库。

对于 TCK 的五条副作用测量查询，适配器直接读取实际存储的节点、关系、标签和属性。官方 API 明确允许独立实现测量操作。节点、关系、集合、空值和标量会转换成 TCK 值，时间值转换成 TCK 预期的 ISO 文本。结果断言与副作用差异由官方运行器校验。

本审计验证一个场景事务内的语言行为。事务提交与回滚、只读执行优化、有索引与无索引的等值查询、Bolt 驱动交互、BLOB 和扩展能力由独立回归测试覆盖。

## 新增实现

- 列表量词 `all`、`any`、`none`、`single`，支持嵌套作用域和空值三值逻辑。
- 列表推导、动态元素访问、负下标和列表切片。
- 算术优先级、正负号、`XOR`、连续比较、标签判断和字符串判断。
- 简单 `CASE` 与条件 `CASE`，按条件求值对应分支。
- `count`、`collect`、`sum`、`avg`、`min`、`max`、`stDev`、`stDevP`、`percentileCont`、`percentileDisc`，支持分组、嵌入其他表达式及 `DISTINCT` 参数。
- 常用数值、字符串、集合与类型转换函数，包括 `keys`、`properties`、`range`、`substring`、`toInteger`。
- `SKIP`、空结果保留列名、混合 `*` 投影和未指定别名的表达式原文列名。
- 命名路径、变长路径、模式推导、相关 `EXISTS` 子查询和 Bolt 路径结果。
- `UNION`、`UNION ALL` 和 `WITH` 作用域检查。`CALL` 与 `YIELD` 可调用宿主程序通过 `ReadProcedure` 注册的只读过程。默认服务未预装过程。
- `MERGE` 的 `ON CREATE SET` 和 `ON MATCH SET`、标签和属性映射更新、`REMOVE`。写语句失败时回滚本条语句的修改，保留同一事务内此前成功的写入。
- 带时区的时间、日期时间和时长，支持 `date.truncate`、`duration.between`、`duration.inMonths`、`duration.inDays` 和 `duration.inSeconds`。
- 执行前作用域检查、嵌套聚合检查，以及已实现检查对应的结构化错误详情。

数值等值检查也覆盖有索引查询。正零与负零采用相同的索引键，`NaN` 与自身不匹配。索引就绪标记会使已有属性索引按照新的零值规范化规则重建。

## 待完成范围

剩余 9 个正向场景涉及字符串排序（3 个）、嵌套列表与映射（2 个）以及前缀和后缀匹配（4 个）。M23 运行器读取预期值时丢失了字符串的前导空白，部分换行符也变成了空格。例如 `String8` 场景 4 的原始文件期望值和 PandaDB 的返回值均为 `' Foo '`，运行器报告的预期值却为 `'Foo '`。[本地回归测试](../src/test/scala/pandadb/CypherExpressionSuite.scala)直接按原始测试表逐项核对这 9 个场景，官方结果仍计为失败。
