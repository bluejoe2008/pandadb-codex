# 人脸匹配

[English](README.md)

将活动合影中的人脸与恰有一张可检测人脸的参考照比对，两端均接受 `IMAGE` 或图片 BLOB。

## 安装与配置

在 PandaDB 项目目录执行，将 `VERSION` 替换为下载文件名中的实际版本号。

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-face_match-VERSION.zip'
```

样例环境使用 Python 3.12。启动前安装 OpenCV 并下载指定版本的 YuNet 和 SFace 模型，模型文件单独下载。

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
sbt 'run fetch-models'
```

PandaDB 默认加载已安装的插件。如果该插件的 ID 在 `plugins.disabled` 中，先移除该 ID。将以下设置合并到服务端使用的 YAML 文件，再重启 PandaDB。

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
```

## Cypher 示例

查询前，将活动合影存到 `Event.image`，将参考照存到 `Person.portrait`。

```cypher
MATCH (e:Event)-[:CONTAINS]->(p:Person)
RETURN e, p LIMIT 10;
```
