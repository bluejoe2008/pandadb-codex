# DNA 序列

[English](README.md)

保存规范化的 DNA 序列，并查找正向精确匹配的片段。

## 安装与配置

在 PandaDB 项目目录执行，将 `VERSION` 替换为下载文件名中的实际版本号。

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-dna-VERSION.zip'
```

PandaDB 默认加载已安装的插件。如果该插件的 ID 在 `plugins.disabled` 中，先移除该 ID。将以下设置合并到服务端使用的 YAML 文件，再重启 PandaDB。

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

## Cypher 示例

支持 A、C、G、T 和 N。图关系遍历需要定义推导关系，运行 `=~` 示例只需启用插件。

```cypher
RETURN DNA.text('ACGTTACG') =~ 'GTT' AS containsMotif;
```
