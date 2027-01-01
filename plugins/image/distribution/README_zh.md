# 图像相似度

[English](README.md)

将 JPEG 和 PNG 存为 `IMAGE` 值，并通过 `=~` 比较整张图片的视觉相似度。

## 安装与配置

在 PandaDB 项目目录执行，将 `VERSION` 替换为下载文件名中的实际版本号。

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-image-VERSION.zip'
```

PandaDB 默认加载已安装的插件。如果该插件的 ID 在 `plugins.disabled` 中，先移除该 ID。将以下设置合并到服务端使用的 YAML 文件，再重启 PandaDB。

```yaml
plugins:
  settings:
    image:
      threshold: 0.94
```

## Cypher 示例

直接从官网加载示例照片。

```cypher
RETURN IMAGE.load('https://pandadb.conodata.cn/assets/photo-demo/photo1.jpg') AS photo;
```

若使用本地图片，先将 `photo.jpg` 放入配置的 BLOB 导入目录。

```cypher
WITH IMAGE.load('photo.jpg') AS photo
RETURN photo, photo =~ photo AS similar;
```
