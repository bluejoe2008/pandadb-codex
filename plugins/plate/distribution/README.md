# Chinese license plate recognition

[中文](README_zh.md)

The optional `plate_recognition` package uses HyperLPR3 locally. Use Python 3.12 on Linux. From the PandaDB source root, prepare the isolated environment and three verified ONNX models before starting the server. The setup script uses pip, curl and sha256sum.

```sh
sh plugins/plate/prepare.sh
sbt 'platePlugin/pluginZip'
sbt 'run plugins install pandadb.yaml plugins/plate/target/pandadb-plate_recognition-0.1.0-SNAPSHOT.zip'
```

Merge these entries into the existing YAML sections and restart PandaDB. The two paths below are defaults relative to the configuration file. The worker loads local models at startup. No image leaves the server.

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

Put a photo in `blob-import/traffic.jpg`. Run each statement separately.

```cypher
CREATE (:TrafficEvent {photo: IMAGE.load('traffic.jpg')});
MATCH (e:TrafficEvent) RETURN e.plates;
MATCH (e:TrafficEvent), (v:Vehicle)
WHERE v.plate IN e.plates RETURN v.plate;
```

The last query requires existing vehicles. IMAGE and image BLOB inputs produce distinct strings in detection order. The minimum recognition score is 0.8 by default (range 0–1). No accepted detections yield an empty list. A missing or incompatible input yields null. Inference failures raise errors. OCR results can be wrong and should be checked against the original photo.
