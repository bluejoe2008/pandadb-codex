# 中国车牌识别

[English](README.md)

可选的 `plate_recognition` 插件在本地运行 HyperLPR3。使用 Linux 和 Python 3.12，在 PandaDB 源码根目录执行以下命令，在启动前准备独立环境和三个经过校验的 ONNX 模型。安装脚本使用 pip、curl 和 sha256sum。

```sh
sh plugins/plate/prepare.sh
sbt 'platePlugin/pluginZip'
sbt 'run plugins install pandadb.yaml plugins/plate/target/pandadb-plate_recognition-0.1.0-SNAPSHOT.zip'
```

将以下配置合并到已有 YAML 对应的段落，再重启 PandaDB。以下两个路径是默认值，均相对于配置文件。识别进程在启动时加载本地模型，图片不会离开服务器。

```yaml
plugins:
  settings:
    plate_recognition:
      python: models/plate/venv/bin/python
      home: models/plate
schema:
  extracted_properties:
    - name: plates
      from: TrafficEvent.photo
      extractor: plate_recognition
      options: {threshold: 0.8}
```

将照片放入 `blob-import/traffic.jpg`，逐条执行以下语句。

```cypher
CREATE (:TrafficEvent {photo: IMAGE.load('traffic.jpg')});
MATCH (e:TrafficEvent) RETURN e.plates;
MATCH (e:TrafficEvent), (v:Vehicle)
WHERE v.plate IN e.plates RETURN v.plate;
```

最后一条查询需要已有车辆节点。输入 IMAGE 或图像 BLOB，按检测顺序返回去重后的号码字符串列表。最低识别分数默认为 0.8（范围 0–1）。没有符合条件的车牌时返回空列表，缺少源属性或输入类型不匹配时返回 null，推理故障会报错。OCR 可能误识别，应结合原图核实。
