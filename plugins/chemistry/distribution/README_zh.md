# 化学结构

[English](README.md)

将化学结构存为 `CHEM` 值，在 Browser 中显示二维分子结构图，并支持 SMARTS 子结构匹配。

## 安装与配置

在 PandaDB 项目目录执行，将 `VERSION` 替换为下载文件名中的实际版本号。

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-chemistry-VERSION.zip'
```

PandaDB 默认加载已安装的插件。如果该插件的 ID 在 `plugins.disabled` 中，先移除该 ID。将以下设置合并到服务端使用的 YAML 文件，再重启 PandaDB。

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
```

## Cypher 示例

ZIP 包含 Chemistry Development Kit（CDK）及其运行时依赖。图关系遍历需要定义推导关系，运行 `=~` 示例只需启用插件。

```cypher
RETURN CHEM.smiles('CCO') =~ 'CO' AS containsFragment;
```
