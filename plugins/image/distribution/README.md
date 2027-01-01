# Image similarity

[中文](README_zh.md)

Stores JPEG and PNG images as `IMAGE` values and compares whole-image visual similarity with `=~`.

## Installation and configuration

Run from the PandaDB project directory, replacing `VERSION` with the version in the downloaded filename.

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-image-VERSION.zip'
```

PandaDB loads installed plugins by default. Remove this plugin ID from `plugins.disabled` if it is listed. Merge these settings into the YAML file used by the server, then restart PandaDB.

```yaml
plugins:
  settings:
    image:
      threshold: 0.94
```

## Cypher example

Load the example photo from the PandaDB website.

```cypher
RETURN IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo1.jpg') AS photo;
```

For the local-file example, first put `photo.jpg` in the configured BLOB import directory.

```cypher
WITH IMAGE.load('photo.jpg') AS photo
RETURN photo, photo =~ photo AS similar;
```
