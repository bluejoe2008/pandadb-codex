# PandaDB

[English](README.md)

PandaDB 是一个能从原始媒体推导关系的属性图数据库。一条查询可以同时使用已经保存的 `WORKS_AT` 关系和由照片推导的 `DEPICTS` 关系。PandaDB 在查询过程中读取原图、执行识别并应用配置中的匹配阈值。应用操作的是人员、照片和关系。

当前原型采用 Scala 3、嵌入式 RocksDB 和单机 Bolt 服务，支持照片中的精确人脸匹配。

## 快速开始

安装 JDK 17、sbt 和 Python 3.12。在项目目录执行：

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python scripts/fetch_models.py
sbt "run serve pandadb.yaml"
```

模型下载脚本会校验指定版本的 OpenCV Zoo YuNet 和 SFace 模型文件。安装完成后，识别在本机 CPU 上运行。模型的许可条款分别见上游 [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) 和 [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) 目录。

示例配置监听 `bolt://127.0.0.1:7687`，标准驱动连接所用的数据库名为 `neo4j`。数据目录和模型路径相对于配置文件解析。服务通过回环地址提供访问。如需启用本机认证，在配置里设置 `bolt.user` 和 `bolt.password_env`。后者指定服务读取密码的环境变量名。项目提供的客户端使用 `PANDADB_USER` 和 `PANDADB_PASSWORD`。

## 查询会议合影

在另一个终端中提交一张人员参考照和一张会议合影：

```sh
.venv/bin/python examples/meeting.py /path/to/portrait.jpg /path/to/meeting.jpg
```

示例使用 Neo4j 官方 Python 驱动。它先录入人员、照片和单位归属关系，再分别执行存在性查询和按单位筛选的查询。

也可以用内置命令行提交语句：

```sh
sbt 'run shell bolt://127.0.0.1:7687 "RETURN 1 AS connected"'
```

命令行中的 `name=value` 对应字符串参数，`name=@file` 对应 BLOB 参数。通过 Neo4j 驱动传入 BLOB 时，使用恰好包含 `$type: "BLOB"`、`content`（原始字节）和 `mimeType`（MIME 类型字符串）的 Map。类型标记决定参数值的类型。普通图数据可动态写入，BLOB 写入也无需预先声明属性类型。

```cypher
CREATE (:Person {id:$personId, name:$name, portrait:$portrait}),
       (:Photo {id:$photoId, image:$image})
```

这里的 `$portrait` 和 `$image` 是带类型标记的 BLOB 参数。`SET` 使用相同表示。图数据和媒体原始字节一起提交。返回节点时显示 BLOB 元数据，显式返回 BLOB 属性时也返回原始字节。

```cypher
MATCH (a:Photo {id:$photoId}), (p:Person {id:$personId})
RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears
```

查询返回布尔值。达到配置中的 SFace 余弦阈值时判为匹配。参考照应恰好检测到一张人脸。图片中没有符合条件的匹配时返回 `false`。图片无法解码或模型调用失败时，查询返回错误。

## 可推导关系

示例配置注册了以下规则：

```yaml
schema:
  relationships:
    - name: DEPICTS
      from: Photo.image
      to: Person.portrait
      rule: face_match
      threshold: 0.363
```

规则把图的起点、终点属性与识别模型关联。BLOB 值携带自己的类型。在同一个 `MATCH` 子句里，规划器可以先处理已存储的图模式和可计算的过滤条件，再推导媒体关系，例如：

```cypher
MATCH (a:Photo {id:$photoId})-[:DEPICTS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id:$organizationId})
RETURN DISTINCT p.name AS name
```

PandaDB 自动生成归一化特征，按 BLOB 版本和模型标识保存。内部特征和分数不会作为查询结果返回。`EXPLAIN` 展示图匹配和关系推导操作。

## 兼容范围与验证

当前 Cypher 子集覆盖有向和无向的单跳关系与链式图模式，以及 `CREATE`、属性 `SET`、`DELETE`、`DETACH DELETE`、`MATCH`、`OPTIONAL MATCH`、`WHERE`、`UNWIND`、`WITH`、`RETURN`、`DISTINCT`、`ORDER BY`、`LIMIT`、`count()` 和 `EXISTS { MATCH ... }`。Bolt 4.4 和 5.1 支持标准客户端传参、结果分页和显式事务。兼容目标是 Neo4j 官方 Java 和 Python 驱动。当前版本提供单图数据库，单个 BLOB 上传上限默认是 32 MiB。替换 BLOB 会生成新的版本。删除最后一个属性引用时，当前数据库视图会移除该 BLOB 和它缓存的特征。RocksDB 快照为已打开早期视图的读事务保留旧版本。

```sh
sbt test
.venv/bin/python examples/verify_meeting.py --size 1000
```

Scala 测试验证了 BLOB 写入与读取、事务回滚、Java 驱动连接、重开数据库后的持久性，以及一千名人员和一千张照片时的候选筛选。第二条命令连接正在运行的 PandaDB，下载两张公开示例图，构建每种记录各一千条的负载。从原始图片开始计量第一次带范围约束的查询，并验证匹配与不匹配两种结果。数据中的图片刻意重复使用，以验证规模和执行流程。示例图来自 [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) 和 [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg)。
