# PandaDB

[English](README.md)

PandaDB 是一个能从原始媒体推导关系的属性图数据库。一条查询可以同时使用已经保存的 `WORKS_AT` 关系和由照片推导的 `CONTAINS` 关系。PandaDB 在查询过程中读取原图、执行识别并应用配置中的匹配阈值。活动合影和人物参考照作为对应节点的属性保存。

当前原型采用 Scala 3、嵌入式 RocksDB 和单机 Bolt 服务，支持照片中的精确人脸匹配。

## 快速开始

安装 JDK 17、sbt 和 Python 3.12。在项目目录执行：

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
sbt 'run fetch-models'
sbt "run serve pandadb.yaml"
```

Scala 命令 `fetch-models` 校验指定版本的 OpenCV Zoo YuNet 和 SFace 模型的 SHA-256 摘要，并复用 `models/` 中已通过校验的文件。如需指定其他目录，运行 `sbt 'run fetch-models --directory /path/to/models'`。服务端 `face_match` 插件通过 Python 和 OpenCV 在本机 CPU 上执行识别。模型的许可条款分别见上游 [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) 和 [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) 目录。

示例配置监听 `bolt://127.0.0.1:7687`，标准驱动连接所用的数据库名为 `neo4j`。数据目录和模型路径相对于配置文件解析。Bolt 只监听回环地址。如需启用认证，在配置里设置 `bolt.user` 和 `bolt.password_env`。后者指定服务读取密码的环境变量名。项目提供的客户端使用 `PANDADB_USER` 和 `PANDADB_PASSWORD`。

在 [PandaDB 官网](https://pandadb.conodata.cn/)可以查看 Shell 使用说明和照片查询示例。打开 [Browser 在线 Demo](https://pandadb.conodata.cn/demo/)可操作预置的照片图数据。

## PandaDB Browser

如需随 PandaDB 一起启动 Browser，将下面的设置加入 `pandadb.yaml`，再运行 `pandadb serve pandadb.yaml`。

```yaml
browser:
  enabled: true
  host: "*"
  port: 8891
```

Browser 默认关闭。启用后，`host` 默认是 `"*"`，表示监听所有网卡，`port` 默认是 `8891`。可指定单个 IP，或用 `127.0.0.1` 只监听回环地址。通过服务器 IP 和 HTTP 端口打开页面，绑定范围包含回环地址时也可打开[本地 Browser](http://127.0.0.1:8891/)。随服务启动的 Browser 使用服务端 Bolt 账号。配置该账号后，HTTP 访问也需要相同的凭证。未配置 Bolt 账号时，Browser 允许匿名读写查询。

预置数据的演示界面可以设置 `browser.read_only: true`。该模式支持只读 Cypher 和已有 BLOB 的预览、下载，关闭文件和 URL 导入。查询模式最多包含四个节点，结果最多返回 25 行。

如需为已运行的 PandaDB 单独启动一个仅监听回环地址的 Browser，可以运行以下命令。

```sh
sbt -Dsbt.override.build.repos=true -Dsbt.repository.config=project/repositories "run browser 8891"
```

独立启动时，通过 `PANDADB_URI`、`PANDADB_USER` 和 `PANDADB_PASSWORD` 设置 Bolt 连接，用法与 Shell 相同。每次运行一条 Cypher 语句，可以点击按钮或按 Ctrl+Enter（macOS 上为 Command+Enter）。结果表格最多显示 100 行，支持展开节点和关系属性。点击扩展属性值可打开对应的预览标签。BLOB 和 IMAGE 支持原文件预览与下载。CHEM 显示二维分子结构图和 SMILES 摘要，DNA 显示序列摘要和长度。从节点或关系打开 BLOB 时，预览读取属性的当前值。预览链接有时效。

随 PandaDB 启动的 Browser 在查询编辑器下方列出 `BLOB` 等内置扩展类型、扩展属性类型、推导属性和推导关系。鼠标悬停或键盘聚焦名称可预览描述和 Cypher 示例。点击或轻触名称可保持说明框打开，按 Escape 可关闭。点击「填入查询框」可将示例放进编辑器，确认后再运行。可以通过 `schema.relationships[].description` 自定义关系说明。

Browser 默认采用浅灰风格，也可以在页眉切换到深色或蓝灰。所选风格保存在当前浏览器中。

## 查询会议合影

在另一个终端中，把人员参考照和会议合影放进服务端的导入目录：

```sh
mkdir -p blob-import
cp /path/to/portrait.jpg /path/to/meeting.jpg blob-import/
.venv/bin/python examples/meeting.py portrait.jpg meeting.jpg
```

示例使用 Neo4j 官方 Python 驱动。它先录入带有参考照的人物、带有合影的活动和人员的单位归属，再分别执行存在性查询和按单位筛选的查询。

在项目目录启动交互式 Shell：

```sh
./scripts/pandadb-shell
```

默认地址为 `bolt://127.0.0.1:7687`，也可传入其他服务地址。按回车可继续输入下一行，以 `;` 结束语句后按回车执行。也可以一次粘贴多条以分号分隔的语句。结果以带边框的表格显示。按 ↑ 或 ↓ 可以召回本次会话的历史输入，包括整段多行语句。输入 `:quit` 退出。

Shell 将 BLOB 显示为 `BLOB (image/jpeg, 2048 bytes)` 这样的简短摘要。驱动仍可读取原始字节。

可以通过标准输入执行脚本文件。用 `;` 分隔各条语句，最后一条可在文件末尾直接结束。遇到首个错误时，Shell 停止并返回非零退出状态。

~~~sh
./scripts/pandadb-shell < queries.cypher
~~~

执行单条命令也可以使用：

```sh
sbt 'run shell bolt://127.0.0.1:7687 "RETURN 1 AS connected"'
```

命令行中的 `name=value` 对应字符串参数，也可以传入媒体 URL。PandaDB 在求值 `BLOB.load($url)` 时构造 BLOB，属性无需预先声明类型。

下面的查询使用 BLOB 导入示例中的活动和人员 ID。

```cypher
MATCH (a:Event {id: 'M001'}), (p:Person {id: 'P001'})
RETURN EXISTS { MATCH (a)-[:CONTAINS]->(p) } AS appears;
```

查询返回布尔值。达到配置中的 SFace 余弦阈值时判为匹配。参考照应恰好检测到一张人脸。图片中没有符合条件的匹配时返回 `false`。图片无法解码或模型调用失败时，查询返回错误。

### 使用仓库中的照片运行示例

[官网合影案例](https://pandadb.conodata.cn/photo-demo.html)发布了五张 JPEG 原图。使用随项目提供的服务端配置启动 PandaDB，建图脚本会通过 HTTPS 从公网官网读取原图。离线运行时，将 `examples/photo*.jpg` 中的五张照片复制到 `blob-import/`，并去掉脚本中各图片 URL 的 `https://pandadb.conodata.cn/assets/photo-demo/` 前缀。

~~~sh
./scripts/pandadb-shell < examples/photo-demo-create.cypher
./scripts/pandadb-shell < examples/photo-demo-queries.cypher
~~~

`photo3.jpg` 和 `photo4.jpg` 分别存入 bluejoe 和 zihao 的 `Person.portrait` 属性。其余三张合影分别存入三个活动的 `Event.image` 属性。`photo1.jpg` 对应「参加NDBC2020」，`photo2.jpg` 对应「技术研讨课」，`photo5.jpg` 对应「技术小组合影」。团队归属是演示数据。查询结合照片识别、活动名称和已存的 `WORKS_AT` 关系。默认阈值下，zihao 匹配 `photo1.jpg` 和 `photo5.jpg`。限定「参加NDBC2020」和数据组后，只返回 `photo1.jpg`。

## 从路径或 URL 导入 BLOB

在 Cypher 表达式中使用 `BLOB.load(location)`，可以从相对于服务端导入目录的文件路径或 HTTP(S) URL 导入 BLOB。位置可写成字符串字面值或通过参数传入。

```cypher
CREATE (:Person {
  id: 'P001',
  name: '张敏',
  portrait: BLOB.load('portrait.jpg')
})-[:WORKS_AT]->(:Organization {id: 'ORG001'}),
(:Event {
  id: 'M001',
  title: '研发年会合影',
  image: BLOB.load('file://./meeting.jpg')
});
```

使用示例配置测试 HTTP 导入时，在另一个终端启动文件服务，提供 `blob-import` 目录中的文件：

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory blob-import
```

```cypher
MATCH (p:Person {id: 'P001'})
SET p.portrait = BLOB.load('http://127.0.0.1:8000/portrait.jpg');
```

应用也可以将 URL 绑定给参数 `$url`，并在语句中写 `BLOB.load($url)`。PandaDB 服务端在函数执行时读取内容。图记录和导入的原始字节一起提交。返回节点时显示 BLOB 元数据，显式返回 BLOB 属性时也返回原始字节。`RETURN BLOB.load($url)` 也可以直接返回导入的值。

将 `logo.png` 放在服务端 BLOB 导入目录中，即可通过相对路径读取。

```cypher
RETURN BLOB.load('logo.png') AS logo;
```

公开的 HTTP(S) URL 可以直接读取。以下查询将一张合影作为 BLOB 返回。

~~~cypher
RETURN BLOB.load('https://pandadb.conodata.cn/assets/photo-demo/photo1.jpg') AS photo;
~~~

`blob_sources.import_dir` 默认为随安装提供的 `pandadb.yaml` 旁边的 `./blob-import`。导入前先创建该目录。`BLOB.load("abc.jpg")`、`BLOB.load("./abc.jpg")` 和 `BLOB.load("file://./abc.jpg")` 都从该目录解析。本地输入必须是指向普通文件的相对路径。绝对路径、`..` 路径段和导入目录内的符号链接都会被拒绝。即使 RocksDB 目录位于导入目录内，`storage.path` 下的文件也禁止读取。本地导入需要文件系统支持 Java 安全目录流。

~~~yaml
blob_sources:
  import_dir: blob-import
  http_origins:
    - http://127.0.0.1:8000
    - http://127.0.0.1:8890
~~~

`http_origins` 用于显式开放内网或回环来源。HTTP(S) 来源解析出的所有地址都必须是公网地址，除非其协议、主机和端口与配置中的来源匹配。重定向应用同一规则。修改配置后需重启 PandaDB。HTTPS 会校验服务器证书和主机名。函数优先使用 HTTP 内容类型或本地检测出的文件类型，其次根据文件名判断，默认使用 `application/octet-stream`。单次导入受 `storage.max_blob_bytes` 限制。

## 在 Scala 中使用 BLOB 值

用 `BlobValue(location)` 从路径或 URL 导入媒体，或用 `BlobValue(mimeType, bytes)` 传入带 MIME 类型的 `Array[Byte]`。`PandaDB.query` 将 Cypher 和参数转换为标准的 Neo4j 驱动查询，可交给会话或者事务执行。

```scala
import java.nio.file.{Files, Path}
import pandadb.{BlobValue, PandaDB}

val remote = BlobValue("http://127.0.0.1:8000/portrait.jpg")
val local = BlobValue("image/jpeg", Files.readAllBytes(Path.of("portrait.jpg")))
val create = "CREATE (:Person {id: $id, portrait: $portrait})"

session.run(PandaDB.query(create, Map("id" -> "P001", "portrait" -> remote))).consume()
session.run(PandaDB.query(create, Map("id" -> "P002", "portrait" -> local))).consume()
```

每个 `BlobValue` 直接作为一个查询参数传入。路径或 URL 方式与 `BLOB.load(location)` 遵循同样的规则，字节数组方式通过驱动上传内容。两种方式都受 `storage.max_blob_bytes` 限制。直接使用驱动的应用，也可以在查询里写 `BLOB.load($url)` 或 `BLOB.bytes($mimeType, $bytes)`。通过驱动将 `$bytes` 绑定为字节数组。填入需要字节参数的 Browser 示例时，Browser 会自动绑定附带的样例数据。

## 时间、时长与空间点属性

`date()`、`localtime()` 和 `localdatetime()` 分别构造原生 `DATE`、`LOCAL TIME` 和 `LOCAL DATETIME` 值，接受 ISO 字符串或由日期、时间分量组成的映射。无参数的写法使用查询开始时的服务端本地时间。本地时间和日期时间保留纳秒精度。可用 `date(datetime)` 和 `localtime(datetime)` 从本地日期时间中提取各自的部分。

`time()` 和 `datetime()` 支持时区偏移，`datetime()` 还支持区域时区。`duration()` 分开保存月、日和经过的秒数，精确到纳秒。下面的示例跨越夏令时切换，增加一个日历日只经过 23 小时。

```cypher
WITH datetime('2024-03-30T12:00+01:00[Europe/Stockholm]') AS t
RETURN duration.inSeconds(t, t + duration('P1D')).hours AS elapsedHours,
       date.truncate('week', t) AS weekStart;
```

```cypher
WITH date({year: 2024, month: 2, day: 29}) AS day,
     localtime('09:15:30.123456789') AS start,
     point({longitude: 116.4, latitude: 39.9}) AS location
RETURN localdatetime({date: day, time: start}) AS observed, location, location.srid AS srid;
```

`point()` 接受二维或三维坐标。笛卡尔点使用 `x`、`y` 和可选的 `z`，WGS 84 地理点使用 `longitude`、`latitude` 和可选的 `height`。二维笛卡尔、三维笛卡尔、二维 WGS 84 和三维 WGS 84 的 SRID 分别为 7203、9157、4326 和 4979。也可以在坐标映射中通过 `crs` 或 `srid` 指定坐标参考系统。空间点支持读取坐标、等值比较和 `ORDER BY`。本地时间类型还支持同类型的先后比较。

这些值可存为节点或关系属性，也可存为同类型列表。空间点列表中的点须使用相同的坐标参考系统。Bolt 4.4 和 5.1 使用 Neo4j 原生类型结构收发参数和结果。在 Java 中可通过 Neo4j 驱动直接传入 `LocalDate`、`LocalTime`、`LocalDateTime` 或 `Values.point(...)`。

## 推导属性

管理员可以将一个已存储的节点属性绑定到提取器。查询直接通过属性名访问计算结果。以车牌识别为例，先按[安装说明](plugins/plate/distribution/README_zh.md)准备模型并安装可选的 `plate_recognition` 包，再将以下内容合并到现有 `schema` 并重启服务。

```yaml
schema:
  extracted_properties:
    - name: plates
      from: TrafficEvent.photo
      extractor: plate_recognition
      options: {threshold: 0.8}
```

```cypher
MATCH (e:TrafficEvent) RETURN e.plates;
MATCH (e:TrafficEvent)
UNWIND e.plates AS number
MATCH (v:Vehicle {plate: number})
RETURN e.location, v.plate;
```

`e.plates` 和 `e['plates']` 只读，访问时才执行提取。`RETURN e`、`keys(e)`、`properties(e)` 仅返回已存属性。车牌列表可用于 `WHERE v.plate IN e.plates`。上面的 `UNWIND` 写法可利用 `Vehicle.plate` 上已有的等值索引，避免逐辆匹配。参见[提取器开发及缓存说明](docs/plugins_zh.md#extractors)。

## 推导关系

插件构造函数使用公开类型名作为命名空间，例如 `CHEM.smiles('CCO')`、`IMAGE.load('photo.jpg')` 和 `DNA.text('ACGT')`。

PandaDB 启动时加载发现的所有插件。`plugins.directory` 指定外部插件目录，`plugins.settings` 提供各插件的参数。每条推导关系绑定判定器 ID 和两个 `Label.property` 端点。

```yaml
plugins:
  settings:
    face_match:
      python: .venv/bin/python
      detector: models/face_detection_yunet_2023mar.onnx
      recognizer: models/face_recognition_sface_2021dec.onnx

schema:
  relationships:
    - name: CONTAINS
      from: Event.image
      to: Person.portrait
      rule: face_match
      options:
        threshold: 0.363
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

同一个关系名可以绑定多条规则。引擎依据两端节点的标签、属性和实际值类型选择规则，有冲突的绑定会报错。人脸规则接受 `IMAGE` 和兼容的图片 BLOB。化学规则的右端是 SMARTS 字符串。序列规则对两个 DNA 值做正向精确片段匹配。规划器优先应用已存图关系和可用的属性约束，再执行关系推导。

```cypher
MATCH (a:Event {id: 'M001'})-[:CONTAINS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id: 'ORG001'})
RETURN DISTINCT p.name AS name;
```

`EXPLAIN` 展示候选规则 ID。人脸和图片插件将提取的特征缓存在 RocksDB 中。关系判断返回布尔值，内部特征和分数不作为 Cypher 查询结果返回。

安装本地或 HTTP(S) ZIP 插件包、列出插件和卸载的命令见[管理插件包](docs/plugins_zh.md#管理插件包)。该指南也包含插件注册、构造函数和完整配置示例。

## 兼容范围与验证

RocksDB 布局、全局属性索引配置和流式等值计数见[存储与查询优化](docs/query-optimization_zh.md)。

当前 Cypher 子集覆盖有向和无向图模式、命名路径、变长路径、模式推导、`UNION`、`UNION ALL`、只读过程的 `CALL` 与 `YIELD`、`REMOVE`，以及 `CREATE`、属性 `SET`、`DELETE`、`DETACH DELETE`、`MATCH`、`OPTIONAL MATCH`、`WHERE`、`UNWIND`、`WITH`、`RETURN`、`DISTINCT`、`ORDER BY`、`SKIP`、`LIMIT`、支持属性赋值的基础 `MERGE`、列表表达式、量词、`CASE`、聚合函数和 `EXISTS { MATCH ... }`。[openCypher 兼容性报告](docs/opencypher_zh.md)介绍固定版本的官方 TCK、实际验证范围、剩余缺口及 CI 校验。Bolt 4.4 和 5.1 支持标准客户端传参、结果分页和显式事务。兼容目标是 Neo4j 官方 Java 和 Python 驱动。当前版本提供单图数据库，单个 BLOB 上传上限默认是 32 MiB。替换 BLOB 会生成新的版本。删除最后一个属性引用时，当前数据库视图会移除该 BLOB 和它缓存的特征。RocksDB 快照为已打开早期视图的读事务保留旧版本。

```sh
sbt test
sbt 'Test / runMain pandadb.OpenCypherAudit --check src/test/resources/opencypher-supported.txt'
sbt 'run verify-meeting --size 1000'
```

Scala 测试验证了 BLOB 写入与读取、事务回滚、Java 驱动连接、重开数据库后的持久性，以及一千名人员和一千张照片时的候选筛选。`verify-meeting` 连接已启用示例人脸匹配规则的 PandaDB 实例。它下载两张公开示例图，在服务端的导入目录准备临时图片，默认载入一千名人员和一千个活动。用 `--uri` 指定 Bolt 地址，用 `--imports` 指定服务端 `blob_sources.import_dir` 对应的目录。启用认证时，客户端读取 `PANDADB_USER` 和 `PANDADB_PASSWORD`。命令从原始图片开始计量第一次带范围约束的查询，验证匹配与不匹配两种结果，随后清理本次创建的记录和文件。数据中的图片刻意重复使用，以验证规模和执行流程。示例图来自 [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) 和 [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg)。
