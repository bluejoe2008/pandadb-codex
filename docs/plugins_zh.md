# PandaDB 插件

[English](plugins.md)

PandaDB 在服务启动时加载受信任的 Scala 插件。BLOB 是内置类型。下列插件以独立 sbt 模块提供，统一使用公开的[插件 SPI](../plugin-api/src/main/scala/pandadb/spi/Plugins.scala)。

| 插件 ID | 构造函数 | 匹配能力 | 推导规则 ID |
| --- | --- | --- | --- |
| `image` | `IMAGE.load(location)`、`IMAGE.fromBlob(blob)`、`IMAGE.bytes(bytes)` | 使用归一化缩略图特征比较 JPEG 和 PNG 的视觉相似性。`plugins.settings.image.threshold` 默认为 0.94。 | |
| `chemistry` | `CHEM.smiles(text)`、`CHEM.molfile(text)`、`CHEM.molecule(map)` | SMARTS 子结构匹配。Molfile 输入采用 V2000。 | `chem_substructure` |
| `dna` | `DNA.text(text)`、`DNA.ascii(bytes)` | 正向精确片段匹配。A、C、G、T 和 N 字母统一为大写。 | `sequence_motif` |
| `face_match` | | 使用 YuNet 和 SFace 比较活动照片与仅包含一张可检测人脸的参考照。两端接受 IMAGE 或图片 BLOB。 | `face_match` |

公开类型名同时是 Cypher 命名空间。例如 `CHEM.smiles('CCO')` 和 `CHEM.molfile($text)` 都返回 `CHEM`。调用时不区分大小写。`IMAGE.load` 按 BLOB 导入规则接受本地相对路径或 HTTP(S) URL。内置的 `BLOB.load(location)` 从路径或 URL 导入 BLOB，`BLOB.bytes(mimeType, data)` 从已有字节构造 BLOB。

## 注册与部署

1. 以 `pandadb-plugin-api` 模块为编译依赖，使用与服务端相同的 Scala 二进制版本。实现 `PluginProvider`，返回提供属性类型、关系规则或两者的 `Plugin`。
2. 在 `META-INF/services/pandadb.spi.PluginProvider` 中单独一行填写实现类的完整名称。实现类须有公开的无参构造器。
3. 将插件 JAR 和实现依赖打包为 ZIP，用下方命令安装。使用服务端提供的 SPI。在 `plugins.settings` 中填写所需的插件参数，重启后加载。服务端也会发现直接放在 `plugins.directory` 或服务类路径中的 JAR。

## 管理插件包

```bash
sbt 'run plugins list pandadb.yaml'
sbt 'run plugins install pandadb.yaml ./my-plugin.zip'
sbt 'run plugins install pandadb.yaml https://example.org/releases/my-plugin.zip'
sbt 'run plugins uninstall pandadb.yaml my_plugin'
```

使用与 `serve` 相同的配置文件。命令读取 `plugins.directory`，相对路径以配置文件所在目录为基准，默认为同目录下的 `external-plugins/`。`list` 显示由工具管理的 ZIP 插件的 ID、版本和实现类。PandaDB 启动时自动加载发现的所有插件。`plugins` 仅接受 `directory` 和 `settings`。若 `settings` 包含未知插件 ID，启动会失败。同一个插件 ID 有多种来源时，ZIP 包优先于服务类路径中的实现或手动放置的 JAR。ZIP 插件与服务共用 SPI 和 Scala 运行时，从各自的 JAR 加载实现依赖。安装过程只检查插件包及实现类声明，无需运行插件代码。请从可信来源安装插件，因为插件将在服务端进程中运行。

如果服务已加载要卸载的 ZIP 插件，请先停止服务。卸载后若插件已无可用实现，移除对应的参数和推导关系定义。如果还有同 ID 的其他实现，PandaDB 下次启动时会默认加载它。卸载会删除 ZIP 安装的文件，数据库内容保留原样。解码和匹配已卸载类型的属性值时，需要相应的兼容插件。在旧版本仍处于安装状态时，工具会拒绝安装相同 ID 的插件。

ZIP 根目录包含 `pandadb-plugin.yaml`，一个或多个 JAR 直接放在 `lib/` 中。根目录还可选放置最大 512 KiB 的 `logo.png`、各自最大 64 KiB 的 `README.md` 和 `README_zh.md`。

```text
pandadb-plugin.yaml
logo.png
README.md
README_zh.md
lib/my-plugin.jar
lib/dependency.jar
```

```yaml
id: my_plugin
version: '1.0.0'
provider: org.example.MyPluginProvider
```

清单中的 ID 必须与 `PluginProvider.id` 一致，以小写字母开头，后接至多 63 个小写字母、数字、下划线或连字符。版本号是带引号的字符串，以字母或数字开头，最多 64 个字符，可使用字母、数字、点号、下划线、加号或连字符。必须恰好有一个 JAR 在 `META-INF/services/pandadb.spi.PluginProvider` 中声明实现类，并包含该类。依赖放在 `lib/` 下，JAR 清单省略 `Class-Path`。ZIP 最大 256 MiB，最多 512 个条目，解包后最大 512 MiB。YAML 清单最大 8 KiB。

例如，在存有清单和 JAR 的目录中打包。

```bash
zip my-plugin.zip pandadb-plugin.yaml logo.png README.md README_zh.md lib/*.jar
```

运行以下命令可以重新构建 PandaDB 提供的四个插件包，各 ZIP 输出到对应模块的 `target/` 目录。

```bash
sbt 'imagePlugin/pluginZip' 'chemistryPlugin/pluginZip' 'dnaPlugin/pluginZip' 'facePlugin/pluginZip'
```

## 定义推导关系

下面使用化学结构和序列插件，为两个判定器 ID 配置相同的关系名。

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

```cypher
CREATE (:Molecule {structure:CHEM.smiles('CCO')}), (:Fragment {pattern:'CO'});
CREATE (:SequenceFragment {sequence:DNA.text('ACGTTACG')}), (:Motif {bases:DNA.text('GTT')});
MATCH (m:Molecule)-[:CONTAINS]->(f:Fragment) RETURN m.structure, f.pattern;
MATCH (s:SequenceFragment)-[:CONTAINS]->(m:Motif) RETURN s.sequence, m.bases;
MATCH (m:Molecule) WHERE m.structure =~ 'CO' RETURN m.structure;
```

`=~` 运算符按左侧值的类型选择匹配方式。字符串使用 Java 正则表达式，`CHEM` 使用 SMARTS 子结构匹配，`IMAGE` 比较视觉相似度，`DNA` 执行正向精确片段匹配。

## 实现属性类型或关系

- `PropertyType` 提供稳定的存储 ID、大写的公开类型名、编解码版本、构造方法、预览和匹配器工厂。每个构造方法声明其名称（如 `smiles`）、参数类型和示例参数。PandaDB 根据类型名和方法名生成完整调用名称及 Browser 示例。示例需要通过 Bolt 传入字节数组时，用 `exampleParameters` 提供样例值。需要准备文件等前提时，用 `examplePrerequisite` 声明。用户填入可运行的示例时，Browser 会自动绑定附带的参数。公开类型名可独立于存储 ID 调整。构造函数返回包含版本化载荷和可选数据库二进制句柄的 `TypedValue`。使用 `ValueContext` 导入或读取内容，或按版本化签名缓存二进制特征。图、导入的原始内容和这些特征都保存在 `storage.path` 下。
- `RelationshipProvider` 声明两端可接受的类型，并在绑定时校验规则选项。回调对两端的值返回布尔结果。公开关系名和节点属性端点由 YAML 配置。关系名可重载，绑定须无歧义。可以用 Cypher 的 `EXPLAIN` 查看某个关系的候选规则。
- 使用 `face_match` 前先准备带 OpenCV 的 Python 环境，再运行 `sbt 'run fetch-models'`。其默认路径为 `.venv/bin/python`、`models/face_detection_yunet_2023mar.onnx` 和 `models/face_recognition_sface_2021dec.onnx`，均相对于配置文件。可通过 `plugins.settings.face_match` 下的 `python`、`detector` 和 `recognizer` 修改。随项目提供的 `pandadb.yaml` 包含完整设置，并通过 `options.threshold` 配置该规则的阈值。
- Browser 按服务端配置展示已加载的类型和关系，并为每种扩展属性类型提供预览标签。独立运行的 Browser 会根据结果中出现的类型添加标签。两种模式均支持类型摘要和 IMAGE 原始字节预览。插件还可通过 `PluginProvider.previewImages` 注册 `PropertyPreviewImage`，选择预览摘要中的一个文本字段作为 PNG 渲染器的输入。Browser 在用户选中值时请求结构图，生成的图片是临时数据，不写入数据库。独立 Browser 从类路径加载这些渲染器。相似度和包含关系目前直接判断候选项，尚未使用向量或序列索引。

运行 `sbt test` 检查 Bolt 和 Browser 接口。如果本机具备随项目配置的 Python 环境和两个模型文件，测试也会执行真实模型用例。

<a id="extractors"></a>
## 推导属性与提取器

在 `PluginProvider.open` 返回的 `Plugin.extractors` 中注册 `PropertyExtractor`。用 `META-INF/services/pandadb.spi.PluginProvider` 声明入口。插件提供唯一的 `id`、`description`、非空的 `sourceTypes` 和 `version`。类型名采用 `ValueKind.of` 的结果，例如 `STRING`、`BLOB` 或 `media.image`。`bind(options)` 在启动时校验选项并返回无副作用的 `(Any, ValueContext) => Any`。结果允许 null、String、Boolean、Long、Double 及由这些值组成的 Vector 或字符串键 Map。

`schema.extracted_properties` 的每项包含 `name`、`from: Label.property`、`extractor`，可选 `options` 和 `description`。标签和目标名称共同确定绑定。源必须是已存节点属性。不能覆盖 `id`、创建推导属性索引、在同一标签上串联提取器或定义同名属性。多个标签匹配同名绑定、已有同名存储值或直接写入推导属性时会报错。源不存在或类型不匹配返回 null。推导关系可读取推导属性作为端点。

只读查询按节点和属性名复用结果。对于 BLOB 以及保留数据库原件的扩展类型，计算结果还会保存在 `storage.path` 内，跨事务和重启复用。缓存键包含原件 ID、提取器 ID、版本和选项，扩展类型还包含编码版本及载荷摘要。更换原件、版本或参数后使用新的缓存键，删除原件的最后一个引用时清理其缓存。改变算法或模型时必须更新 `version`。普通标量源不会持久化提取结果。

参见[完整车牌插件](../plugins/plate/src/main/scala/pandadb/plugins/plate/PlatePlugin.scala)和[安装、配置与查询示例](../plugins/plate/distribution/README_zh.md)。可通过下列命令执行真实模型测试，测试图片来自 HyperLPR 项目，仅保存在本地测试目录。

```sh
sh plugins/plate/prepare.sh target/plate-test
curl -fsSL https://raw.githubusercontent.com/szad670401/HyperLPR/9307450f7b7915be18f23a539ec05b41fe6629f4/resource/images/test_img.jpg -o target/plate-test/test.jpg
PANDADB_PLATE_FIXTURE=target/plate-test sbt 'platePlugin/pluginZip' 'testOnly pandadb.DerivedPropertySuite'
```
