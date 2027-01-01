# Face matching

[中文](README_zh.md)

Compares faces in an event photo with a reference portrait containing exactly one detectable face. Both endpoints accept `IMAGE` or an image BLOB.

## Installation and configuration

Run from the PandaDB project directory, replacing `VERSION` with the version in the downloaded filename.

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-face_match-VERSION.zip'
```

Use Python 3.12 for the sample environment. Install OpenCV and fetch the pinned YuNet and SFace models before starting. The models are downloaded separately.

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
sbt 'run fetch-models'
```

PandaDB loads installed plugins by default. Remove this plugin ID from `plugins.disabled` if it is listed. Merge these settings into the YAML file used by the server, then restart PandaDB.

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

## Cypher example

Before querying, load the event photo into `Event.image` and the reference portrait into `Person.portrait`.

```cypher
MATCH (e:Event)-[:CONTAINS]->(p:Person)
RETURN e, p LIMIT 10;
```
