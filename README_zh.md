# PandaDB

[English](README.md)

PandaDB 是一个能从原始媒体推导关系的属性图数据库。一条查询可以同时使用已经保存的 `WORKS_AT` 关系和由照片推导的 `DEPICTS` 关系。PandaDB 在查询过程中读取原图、执行识别并应用配置中的匹配阈值。活动合影和人物参考照作为对应节点的属性保存。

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

在 [PandaDB 官网](https://pandadb.conodata.cn/)可以查看 Shell 使用说明和照片查询示例。

## 查询会议合影

在另一个终端中，把人员参考照和会议合影放进服务端的导入目录：

```sh
mkdir -p blob-import
cp /path/to/portrait.jpg /path/to/meeting.jpg blob-import/
.venv/bin/python examples/meeting.py blob-import/portrait.jpg blob-import/meeting.jpg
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

命令行中的 `name=value` 对应字符串参数，也可以传入媒体 URL。PandaDB 在求值 `blob($url)` 时构造 BLOB，属性无需预先声明类型。

下面的查询使用 BLOB 导入示例中的活动和人员 ID。

```cypher
MATCH (a:Event {id: 'M001'}), (p:Person {id: 'P001'})
RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears;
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

在 Cypher 表达式中使用 `blob(location)`，可以把原始文件读成 BLOB。本地路径以及 `file://`、`http://`、`https://` URL 都可以写成字符串或通过参数传入。

```cypher
CREATE (:Person {
  id: 'P001',
  name: '张敏',
  portrait: blob('portrait.jpg')
})-[:WORKS_AT]->(:Organization {id: 'ORG001'}),
(:Event {
  id: 'M001',
  title: '研发年会合影',
  image: blob('file://./meeting.jpg')
});
```

使用示例配置测试 HTTP 导入时，在另一个终端启动文件服务，提供 `blob-import` 目录中的文件：

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory blob-import
```

```cypher
MATCH (p:Person {id: 'P001'})
SET p.portrait = blob('http://127.0.0.1:8000/portrait.jpg');
```

应用也可以将 URL 绑定给参数 `$url`，并在语句中写 `blob($url)`。PandaDB 服务端在函数执行时读取内容。图记录和导入的原始字节一起提交。返回节点时显示 BLOB 元数据，显式返回 BLOB 属性时也返回原始字节。`RETURN blob($url)` 也可以直接返回导入的值。

公开的 HTTP(S) URL 可以直接读取。以下查询会将 XStream 标志作为 BLOB 返回，无需配置来源。

~~~cypher
RETURN blob("https://xstream.conodata.cn/assets/xstream-mark.svg");
~~~

`blob_sources.import_dir` 默认为随安装提供的 `pandadb.yaml` 旁边的 `./blob-import`。导入前先创建该目录。`blob("abc.jpg")`、`blob("./abc.jpg")` 和 `blob("file://./abc.jpg")` 都从该目录解析。`blob("/etc/abc.jpg")` 和 `blob("file:///etc/abc.jpg")` 等绝对路径指向服务端文件，必须与允许的路径匹配。

`allowed_file_paths` 可配置文件或目录。省略列表时允许访问导入目录，显式列表会替换默认值，`[]` 则禁用本地文件导入。配置中的相对路径以配置文件所在目录为基准。

~~~yaml
blob_sources:
  import_dir: blob-import
  allowed_file_paths:
    - blob-import
    - /srv/pandadb/shared-media
    - /etc/abc.jpg
  http_origins:
    - http://127.0.0.1:8000
    - http://127.0.0.1:8890
~~~

解析符号链接后，目标必须是允许目录下的普通文件，或与单独授权的文件完全匹配。相对导入路径还必须留在 `import_dir` 内。`storage.path` 下的文件禁止通过本地导入读取，RocksDB 默认使用 `./data`。本地导入需要文件系统支持 Java 的安全目录流。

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

每个 `BlobValue` 直接作为一个查询参数传入。路径或 URL 方式与 `blob(location)` 遵循同样的规则，字节数组方式通过驱动上传内容。两种方式都受 `storage.max_blob_bytes` 限制。直接使用驱动的应用，也可以在查询里写 `blob($url)` 或 `blob($mimeType, $bytes)`。

## 可推导关系

示例配置注册了以下规则：

```yaml
schema:
  relationships:
    - name: DEPICTS
      from: Event.image
      to: Person.portrait
      rule: face_match
      threshold: 0.363
```

规则把图的起点、终点属性与识别模型关联。BLOB 值携带自己的类型。在同一个 `MATCH` 子句里，规划器可以先处理已存储的图模式和可计算的过滤条件，再推导媒体关系，例如：

```cypher
MATCH (a:Event {id: 'M001'})-[:DEPICTS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id: 'ORG001'})
RETURN DISTINCT p.name AS name;
```

PandaDB 自动生成归一化特征，按 BLOB 版本和模型标识保存。内部特征和分数不会作为查询结果返回。`EXPLAIN` 展示图匹配和关系推导操作。

## 兼容范围与验证

当前 Cypher 子集覆盖有向和无向的单跳关系与链式图模式，以及 `CREATE`、属性 `SET`、`DELETE`、`DETACH DELETE`、`MATCH`、`OPTIONAL MATCH`、`WHERE`、`UNWIND`、`WITH`、`RETURN`、`DISTINCT`、`ORDER BY`、`LIMIT`、`count()` 和 `EXISTS { MATCH ... }`。Bolt 4.4 和 5.1 支持标准客户端传参、结果分页和显式事务。兼容目标是 Neo4j 官方 Java 和 Python 驱动。当前版本提供单图数据库，单个 BLOB 上传上限默认是 32 MiB。替换 BLOB 会生成新的版本。删除最后一个属性引用时，当前数据库视图会移除该 BLOB 和它缓存的特征。RocksDB 快照为已打开早期视图的读事务保留旧版本。

```sh
sbt test
.venv/bin/python examples/verify_meeting.py --size 1000
```

Scala 测试验证了 BLOB 写入与读取、事务回滚、Java 驱动连接、重开数据库后的持久性，以及一千名人员和一千张照片时的候选筛选。第二条命令连接正在运行的 PandaDB，将两张公开示例图下载到导入目录，构建每种记录各一千条的负载。可以用 `--imports` 选择 `blob_sources.allowed_file_paths` 允许的其他目录。从原始图片开始计量第一次带范围约束的查询，并验证匹配与不匹配两种结果。数据中的图片刻意重复使用，以验证规模和执行流程。示例图来自 [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) 和 [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg)。
