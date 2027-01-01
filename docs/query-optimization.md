# PandaDB storage and query optimization

[中文](query-optimization_zh.md)

## Graph records and indexes

PandaDB uses one RocksDB database with separate column families. Entity IDs use eight-byte keys. Label, property, and relationship type names resolve to independent 32-bit IDs in a persistent dictionary. Cypher, configuration, and results still use names.

| Column family | Key | Value |
| --- | --- | --- |
| `nodes` | Node ID | Label IDs |
| `edges` | Relationship ID | Source ID, target ID, and relationship type ID |
| `node-properties` | Node ID, property ID | One PackStream-encoded property |
| `edge-properties` | Relationship ID, property ID | One PackStream-encoded property |
| `labels` | Label ID and node ID, with a separate key pattern for business `id` lookups | Empty |
| `adjacency` | Direction, anchor ID, type ID, neighbor ID, relationship ID | Empty |
| `property-index` | Property ID, encoded scalar value, node ID | Empty |

The outgoing adjacency key starts with the source ID after the direction. The incoming key starts with the target ID. The relationship ID distinguishes parallel edges. Traversal reads the neighbor ID, type, and relationship ID directly from the adjacency key. The engine reads relationship properties when the query needs them.

A single property uses one point lookup. Returning a full entity reads its metadata and scans its property prefix in the same transaction snapshot. Small encoded values use a thread-local byte array and common scalars decode directly. A value larger than the buffer uses a sized read. BLOB bytes and derived features use separate column families.

Graph writes, dictionary additions, and index updates share an atomic write batch. Startup converts inline-property databases to the split layout in resumable batches before serving queries. It rebuilds the configured property index from the split node-property records.

## Bloom filters

Point-key lookups use whole-key Bloom filters for node and relationship metadata, label membership, both property columns, and BLOB and feature lookups. Bounded scans use prefix filters where the leading part of the key has a fixed length. This includes entity properties, adjacency, label lookups, the property ID in the global index, and feature cleanup. Each check still uses the same RocksDB snapshot. RocksDB builds filters when it writes SSTs.

## Global property equality indexes

Use `schema.indexes` to select node properties to index. The default is an empty list.

```yaml
schema:
  indexes:
    - property: id
    - property: segment
```

Each indexed property and node contributes one entry regardless of its labels. A label-constrained lookup checks candidate IDs against the label index. A literal or bound parameter in `WHERE p.id = $id` or `(p:Person {id:$id})` can drive a seek, including at the starting node of a relationship pattern. A node pattern can also seek using a variable already bound by `WITH` or `UNWIND`. Write transactions merge pending index and label changes with the snapshot so lookups see their own inserts, updates, and deletes. Supported lookup values include strings, Booleans, integers, and floating-point numbers. `EXPLAIN` with the parameter bound shows `GlobalPropertyIndexSeek` when selected. Inline string and Boolean business IDs can still use the dedicated label-and-ID index. Ranges, lists, and plugin values use the general query path.

Integer and floating-point values share an encoding that preserves mixed numeric equality. Large integer lookups verify the original value because distinct integers can round to the same floating-point index key. Missing and null properties have no index entries.

Changing the configured property list rebuilds the index at startup. A durable marker records the completed configuration. An interrupted rebuild is cleared and retried on the next startup.

## Streaming equality counts

```cypher
MATCH (p:Person)
WHERE p.segment = $segment
RETURN count(p) AS n
```

A read-only count over one node pattern with up to one label and one equality accumulates a count directly. With an exact index match, PandaDB checks label membership and counts index entries. When verification is needed, PandaDB reads the selected property from each candidate. Without a property index, the engine streams the label index and performs a point lookup on the selected property. The unlabeled variant streams node keys.

## Traversal and bounded sorting

Read-only relationship expansion fetches unbound neighbor metadata in batches of up to 128 from the same snapshot. Properties remain independently loaded. For supported projections with `ORDER BY` and a positive literal or parameterized `LIMIT`, PandaDB retains only the best requested rows while it consumes candidates. Safe projections of values such as message content and author names are evaluated for retained rows after sorting. Sort directions, null ordering, and tie order are preserved. Distinct and aggregate projections use the general sorting path.

To collect performance metrics on an isolated instance, add the JVM property `-Dpandadb.queryMetrics=true`. Bolt auto-commit summaries then include `pandadb_metrics` with candidate and retained row counts, storage read counts, and nanosecond timings for write-query matching, commit batch construction, and the synchronous RocksDB write.

## Bolt large results

Result records containing a binary value of at least 256 KiB use a pooled direct Netty buffer and gathering writes over a blocking SocketChannel. The buffer returns to the pool after each synchronous send. Small records use the regular Bolt encoder and buffered output stream.
