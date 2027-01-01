# Chemical structures

[中文](README_zh.md)

Stores chemical structures as `CHEM` values, renders 2D molecules in Browser and supports SMARTS substructure matching.

## Installation and configuration

Run from the PandaDB project directory, replacing `VERSION` with the version in the downloaded filename.

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-chemistry-VERSION.zip'
```

PandaDB loads installed plugins by default. Remove this plugin ID from `plugins.disabled` if it is listed. Merge these settings into the YAML file used by the server, then restart PandaDB.

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
```

## Cypher example

The ZIP includes the Chemistry Development Kit (CDK) JARs and their runtime dependencies. The relationship definition is needed for graph traversal. The `=~` example works with only the plugin enabled.

```cypher
RETURN CHEM.smiles('CCO') =~ 'CO' AS containsFragment;
```
