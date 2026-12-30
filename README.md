# PandaDB

[中文](README_zh.md)

PandaDB is a property graph database that derives relationships from original media. A query can combine a stored relationship such as `WORKS_AT` with a derived relationship such as `DEPICTS`. PandaDB reads the original photographs, performs recognition and applies the configured match threshold inside the query. Event photographs and portraits are properties of their event and person nodes.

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

See the [PandaDB website](https://pandadb.conodata.cn/) for the Shell walkthrough and photo query examples.

## Query a meeting photograph

In a second terminal, place a reference portrait and a meeting photograph in the server's import directory:

```sh
mkdir -p blob-import
cp /path/to/portrait.jpg /path/to/meeting.jpg blob-import/
.venv/bin/python examples/meeting.py blob-import/portrait.jpg blob-import/meeting.jpg
```

The example uses the official Neo4j Python driver. It inserts a person and an event with photo properties, along with the person's organization membership. It then runs an existence query and an organization-scoped query.

Start the interactive shell from the project directory:

```sh
./scripts/pandadb-shell
```

The default address is `bolt://127.0.0.1:7687`. An optional URL argument selects a different server. Press Enter to continue a statement on another line, or end it with `;` and press Enter to run it. You can paste several semicolon-separated statements at once. Results appear in bordered tables. Use ↑ and ↓ to recall previous input, including multiline statements, and `:quit` to exit.

The shell displays BLOBs as a short summary such as `BLOB (image/jpeg, 2048 bytes)`. Drivers can still retrieve the original bytes.

To run a script file, redirect it into the shell. Separate statements with `;`. The last statement may end at EOF. The shell exits with a nonzero status on the first error.

~~~sh
./scripts/pandadb-shell < queries.cypher
~~~

For a single command, use:

```sh
sbt 'run shell bolt://127.0.0.1:7687 "RETURN 1 AS connected"'
```

The CLI accepts `name=value` for string parameters, including media URLs. PandaDB creates the BLOB when the query evaluates `blob($url)`. BLOB properties need no prior type declaration.

This query uses the event and person IDs from the BLOB import example.

```cypher
MATCH (a:Event {id: 'M001'}), (p:Person {id: 'P001'})
RETURN EXISTS { MATCH (a)-[:DEPICTS]->(p) } AS appears;
```

The result is a Boolean. The configured SFace cosine threshold determines a match. A portrait with exactly one detected face supplies the reference. An image without a qualifying match returns false. An unreadable image or a failed model invocation produces a query error.

### Try the example photographs

The [project website's photo demo](https://pandadb.conodata.cn/photo-demo.html) serves the five original JPEGs. Start PandaDB with the bundled server configuration. The creation script loads the images from the public website over HTTPS. To run the demo offline, copy the five `examples/photo*.jpg` files into `blob-import/` and remove the `https://pandadb.conodata.cn/assets/photo-demo/` prefix from each image URL in the script.

~~~sh
./scripts/pandadb-shell < examples/photo-demo-create.cypher
./scripts/pandadb-shell < examples/photo-demo-queries.cypher
~~~

`photo3.jpg` and `photo4.jpg` are stored as the `Person.portrait` properties of bluejoe and zihao. Each of the other three photos is stored in `Event.image`. `photo1.jpg` is the NDBC2020 group photo, `photo2.jpg` is from the technical seminar, and `photo5.jpg` is the technical team group photo. Team membership is example data. The queries combine photo recognition with event names and the stored `WORKS_AT` relationship. Under the bundled threshold, zihao matches `photo1.jpg` and `photo5.jpg`. The NDBC2020 and data-team filter returns only `photo1.jpg`.

## Import a BLOB from a path or URL

Use `blob(location)` in a Cypher expression to read an original file into a BLOB. It accepts a local path or a `file://`, `http://` or `https://` URL as a string literal or parameter.

```cypher
CREATE (:Person {
  id: 'P001',
  name: 'Zhang Min',
  portrait: blob('portrait.jpg')
})-[:WORKS_AT]->(:Organization {id: 'ORG001'}),
(:Event {
  id: 'M001',
  title: 'Engineering annual meeting',
  image: blob('file://./meeting.jpg')
});
```

For an HTTP import with the bundled configuration, serve the `blob-import` directory in a second terminal:

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory blob-import
```

```cypher
MATCH (p:Person {id: 'P001'})
SET p.portrait = blob('http://127.0.0.1:8000/portrait.jpg');
```

To demonstrate parameter binding, pass the URL as `$url` and use `blob($url)` in the statement. The PandaDB server reads the content when the function runs. The graph record and its imported bytes commit together. Returning a node shows BLOB metadata. Explicitly returning the property includes its bytes. `RETURN blob($url)` also returns the imported value directly.

Public HTTP(S) URLs work directly. For example, this query returns the XStream logo as a BLOB without any origin configuration.

~~~cypher
RETURN blob("https://xstream.conodata.cn/assets/xstream-mark.svg");
~~~

`blob_sources.import_dir` defaults to `./blob-import` beside the bundled `pandadb.yaml`. Create the directory before importing local files. `blob("abc.jpg")`, `blob("./abc.jpg")` and `blob("file://./abc.jpg")` all resolve inside it. Absolute paths such as `blob("/etc/abc.jpg")` and `blob("file:///etc/abc.jpg")` use the server's filesystem and require a matching allowed path.

`allowed_file_paths` accepts files and directories. An omitted list allows the import directory, an explicit list replaces that default, and `[]` disables local imports. Relative configuration values resolve against the configuration file's directory.

~~~yaml
blob_sources:
  import_dir: blob-import
  allowed_file_paths:
    - blob-import
    - /srv/pandadb/shared-media
    - /etc/abc.jpg
  http_origins:
    - http://127.0.0.1:8000
    - http://127.0.0.1:8890
~~~

After resolving symlinks, the target must be a regular file within an allowed directory or match an allowed file exactly. Relative imports must also stay within `import_dir`. Files under `storage.path`, which defaults to `./data` for RocksDB, are blocked from local imports. Local imports require a filesystem that supports Java's secure directory streams.

Use `http_origins` to explicitly allow private network or loopback origins. For HTTP(S), all resolved addresses must be public unless the origin matches a configured scheme, host and port. The same rule applies to redirects. Restart PandaDB after changing the configuration. HTTPS validates the server certificate and hostname. The function uses the HTTP content type or the local file type when available, with a filename and then `application/octet-stream` as fallbacks. Each import respects `storage.max_blob_bytes`.

## BLOB values in Scala

Use `BlobValue(location)` to import media by path or URL or `BlobValue(mimeType, bytes)` to send an `Array[Byte]` with a MIME type. `PandaDB.query` prepares a standard Neo4j driver query from a Cypher string and its parameters. Use it with a session or transaction.

```scala
import java.nio.file.{Files, Path}
import pandadb.{BlobValue, PandaDB}

val remote = BlobValue("http://127.0.0.1:8000/portrait.jpg")
val local = BlobValue("image/jpeg", Files.readAllBytes(Path.of("portrait.jpg")))
val create = "CREATE (:Person {id: $id, portrait: $portrait})"

session.run(PandaDB.query(create, Map("id" -> "P001", "portrait" -> remote))).consume()
session.run(PandaDB.query(create, Map("id" -> "P002", "portrait" -> local))).consume()
```

Pass each `BlobValue` as an individual query parameter. The path and URL forms follow the same rules as `blob(location)`. The byte form uploads the bytes through the driver. Both forms respect `storage.max_blob_bytes`. Applications using the driver directly can use `blob($url)` or `blob($mimeType, $bytes)` in the query.

## Derived relationships

The shipped configuration registers this rule:

```yaml
schema:
  relationships:
    - name: DEPICTS
      from: Event.image
      to: Person.portrait
      rule: face_match
      threshold: 0.363
```

The rule binds source and target graph properties to a recognizer. BLOB values carry their own type. The planner evaluates stored graph patterns and available predicates before derived matches within a `MATCH` clause. For example:

```cypher
MATCH (a:Event {id: 'M001'})-[:DEPICTS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id: 'ORG001'})
RETURN DISTINCT p.name AS name;
```

PandaDB automatically extracts and stores normalized features keyed by BLOB version and model identity. Its internal features and scores stay outside the query result. `EXPLAIN` shows graph-match and derived-relationship operations.

## Compatibility and verification

The implemented Cypher subset covers directed and undirected single-hop patterns and chains, `CREATE`, property `SET`, `DELETE`, `DETACH DELETE`, `MATCH`, `OPTIONAL MATCH`, `WHERE`, `UNWIND`, `WITH`, `RETURN`, `DISTINCT`, `ORDER BY`, `LIMIT`, `count()` and `EXISTS { MATCH ... }`. Bolt 4.4 and 5.1 support standard client parameters, result paging and explicit transactions. Official Neo4j Java and Python drivers are the compatibility targets. This release provides a single graph with bounded BLOB uploads (32 MiB by default). Replacing a BLOB gives the new value its own version. Removing the last property reference removes the BLOB and its cached features from the current database view. RocksDB snapshots retain the earlier version for readers that already opened that view.

```sh
sbt test
.venv/bin/python examples/verify_meeting.py --size 1000
```

The Scala tests verify BLOB round trips, transaction rollback, Java driver connectivity, durability across reopen and candidate filtering at 1,000 people and 1,000 photos. The second command uses a running PandaDB instance, downloads two public example images into its import directory and constructs a 1,000-record-per-type workload. Use `--imports` to select a different directory allowed by `blob_sources.allowed_file_paths`. It times the first scoped query from original image bytes and verifies positive and negative matches. The images are deliberately reused across records for a scale and workflow check. They are sourced from [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) and [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg).
