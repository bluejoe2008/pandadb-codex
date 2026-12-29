# PandaDB

[中文](README_zh.md)

PandaDB is a property graph database that derives relationships from original media. A query can combine a stored relationship such as `WORKS_AT` with a derived relationship such as `DEPICTS`. PandaDB reads the original photographs, performs recognition and applies the configured match threshold inside the query. Applications work with people, photographs and relationships.

This prototype uses Scala 3, embedded RocksDB and a single local Bolt service. It includes exact face matching for photographs.

## Quick start

Install JDK 17, sbt and Python 3.12. From the project directory, run:

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/python scripts/fetch_models.py
sbt "run serve pandadb.yaml"
```

The model download script verifies the pinned OpenCV Zoo YuNet and SFace files. Once installed, recognition runs on the local CPU. See the upstream [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) and [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) model directories for their respective license terms.

The sample configuration listens on `bolt://127.0.0.1:7687` and uses the database name `neo4j` for standard driver connections. Storage and model paths are relative to the configuration file. The bundled server is loopback-only. To require credentials locally, set `bolt.user` and `bolt.password_env` in the configuration. The latter names the server environment variable containing the password. For the bundled clients, use `PANDADB_USER` and `PANDADB_PASSWORD`.

## Query a meeting photograph

In a second terminal, supply a reference portrait and a meeting photograph:

```sh
.venv/bin/python examples/meeting.py /path/to/portrait.jpg /path/to/meeting.jpg
```

The example uses the official Neo4j Python driver. It inserts the person, photograph and organization membership, then runs both an existence query and an organization-scoped query.

You can also submit commands with the bundled CLI:

```sh
sbt 'run shell bolt://127.0.0.1:7687 "RETURN 1 AS connected"'
```

The CLI accepts `name=value` for string parameters and `name=@file` for BLOB parameters. With a Neo4j driver, bind a BLOB as a map containing exactly `$type: "BLOB"`, `content` (original bytes) and `mimeType` (a MIME type string). The marker determines the value type. Property declarations are optional for ordinary graph data and unnecessary for BLOB writes.

```cypher
CREATE (:Person {id:$personId, name:$name, portrait:$portrait}),
       (:Photo {id:$photoId, image:$image})
```

Here, `$portrait` and `$image` are tagged BLOB parameters. `SET` accepts the same representation. The graph and original media bytes are committed together. Returning a node shows BLOB metadata, while explicitly returning a BLOB property also includes its bytes.

```cypher
MATCH (a:Photo {id:$photoId}), (p:Person {id:$personId})
RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears
```

The result is a Boolean. The configured SFace cosine threshold determines a match. A portrait with exactly one detected face supplies the reference. An image without a qualifying match returns false. An unreadable image or a failed model invocation produces a query error.

## Derived relationships

The shipped configuration registers this rule:

```yaml
schema:
  relationships:
    - name: DEPICTS
      from: Photo.image
      to: Person.portrait
      rule: face_match
      threshold: 0.363
```

The rule binds source and target graph properties to a recognizer. BLOB values carry their own type. The planner evaluates stored graph patterns and available predicates before derived matches within a `MATCH` clause. For example:

```cypher
MATCH (a:Photo {id:$photoId})-[:DEPICTS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id:$organizationId})
RETURN DISTINCT p.name AS name
```

PandaDB automatically extracts and stores normalized features keyed by BLOB version and model identity. Its internal features and scores stay outside the query result. `EXPLAIN` shows graph-match and derived-relationship operations.

## Compatibility and verification

The implemented Cypher subset covers directed and undirected single-hop patterns and chains, `CREATE`, property `SET`, `DELETE`, `DETACH DELETE`, `MATCH`, `OPTIONAL MATCH`, `WHERE`, `UNWIND`, `WITH`, `RETURN`, `DISTINCT`, `ORDER BY`, `LIMIT`, `count()` and `EXISTS { MATCH ... }`. Bolt 4.4 and 5.1 support standard client parameters, result paging and explicit transactions. Official Neo4j Java and Python drivers are the compatibility targets. This release provides a single graph with bounded BLOB uploads (32 MiB by default). Replacing a BLOB gives the new value its own version. Removing the last property reference removes the BLOB and its cached features from the current database view. RocksDB snapshots retain the earlier version for readers that already opened that view.

```sh
sbt test
.venv/bin/python examples/verify_meeting.py --size 1000
```

The Scala tests verify BLOB round trips, transaction rollback, Java driver connectivity, durability across reopen and candidate filtering at 1,000 people and 1,000 photos. The second command uses a running PandaDB instance, downloads two public example images and constructs a 1,000-record-per-type workload. It times the first scoped query from original image bytes and verifies positive and negative matches. The images are deliberately reused across records for a scale and workflow check. They are sourced from [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) and [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg).
