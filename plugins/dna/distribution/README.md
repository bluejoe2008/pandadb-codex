# DNA sequences

[中文](README_zh.md)

Stores normalized DNA sequences and checks for an exact forward motif.

## Installation and configuration

Run from the PandaDB project directory, replacing `VERSION` with the version in the downloaded filename.

```sh
sbt 'run plugins install pandadb.yaml ./pandadb-dna-VERSION.zip'
```

PandaDB loads installed plugins by default. Remove this plugin ID from `plugins.disabled` if it is listed. Merge these settings into the YAML file used by the server, then restart PandaDB.

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

## Cypher example

The accepted bases are A, C, G, T and N. The relationship definition is needed for graph traversal. The `=~` example works with only the plugin enabled.

```cypher
RETURN DNA.text('ACGTTACG') =~ 'GTT' AS containsMotif;
```
