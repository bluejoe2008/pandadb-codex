# PandaDB

[中文](README_zh.md)

PandaDB is a property graph database that derives relationships from original media. A query can combine a stored relationship such as `WORKS_AT` with a derived relationship such as `CONTAINS`. PandaDB reads the original photographs, performs recognition and applies the configured match threshold inside the query. Event photographs and portraits are properties of their event and person nodes.

This prototype uses Scala 3, embedded RocksDB and a single local Bolt service. It includes exact face matching for photographs.

## Quick start

Install JDK 17, sbt and Python 3.12. From the project directory, run:

```sh
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
sbt 'run fetch-models'
sbt "run serve pandadb.yaml"
```

The Scala `fetch-models` command checks the SHA-256 digests of the pinned OpenCV Zoo YuNet and SFace models. It reuses verified files in `models/`. To choose a different directory, run `sbt 'run fetch-models --directory /path/to/models'`. The `face_match` server plugin uses Python and OpenCV to run recognition on the local CPU. Model licenses are available from the upstream [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) and [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) directories.

The sample configuration listens on `bolt://127.0.0.1:7687` and uses the database name `neo4j` for standard driver connections. Storage and model paths are relative to the configuration file. The Bolt listener is loopback-only. To require credentials, set `bolt.user` and `bolt.password_env` in the configuration. The latter names the server environment variable containing the password. For the bundled clients, use `PANDADB_USER` and `PANDADB_PASSWORD`.

The [PandaDB website](https://pandadb.conodata.cn/) includes the Shell walkthrough and photo query examples. The [online Browser demo](https://pandadb.conodata.cn/demo/) opens a preloaded photo graph.

## PandaDB Browser

To start the Browser with PandaDB, add the following to `pandadb.yaml` and run `pandadb serve pandadb.yaml`.

```yaml
browser:
  enabled: true
  host: "*"
  port: 8891
```

The Browser is disabled by default. Once enabled, `host` defaults to `"*"` (all interfaces) and `port` to `8891`. Use `127.0.0.1` for loopback or specify a single IP address. Open the Browser through the server IP and HTTP port, or use [the local Browser](http://127.0.0.1:8891/) if the bind includes loopback. The integrated Browser uses the server's Bolt account. If configured, the same credentials are required for HTTP access. Without a configured Bolt account, the Browser allows anonymous read and write queries.

Set `browser.read_only: true` for the preloaded demo interface. It runs read-only Cypher, allows previews and downloads of stored BLOBs, and disables file and URL imports. Queries can contain up to four nodes in graph patterns and return up to 25 rows.

To connect a separate loopback-only Browser to an already running PandaDB, run the following command.

```sh
sbt -Dsbt.override.build.repos=true -Dsbt.repository.config=project/repositories "run browser 8891"
```

The separate Browser uses `PANDADB_URI`, `PANDADB_USER` and `PANDADB_PASSWORD` for Bolt, as the Shell does. Run one Cypher statement at a time with the button or Ctrl+Enter (Command+Enter on macOS). The result table expands node and relationship properties and displays up to 100 rows. Select an extended property value to open its preview tab. BLOB and IMAGE retain original-file previews and downloads. CHEM displays a two-dimensional molecular structure next to its SMILES summary, and DNA displays the sequence summary and length. A BLOB opened from a node or relationship uses the property's current value. Preview links are temporary.

The integrated Browser lists built-in extension types such as `BLOB`, extended property types, derived properties and derived relationships below the query editor. Hover or focus a name to preview its description and Cypher examples. Click or tap the name to keep the panel open, or press Escape to close it. The example button fills the editor for review before running the query. A relationship can supply custom text in `schema.relationships[].description`.

The Browser starts in light gray. The theme selector also offers dark and blue-gray styles and remembers the choice in the browser.

## Query a meeting photograph

In a second terminal, place a reference portrait and a meeting photograph in the server's import directory:

```sh
mkdir -p blob-import
cp /path/to/portrait.jpg /path/to/meeting.jpg blob-import/
.venv/bin/python examples/meeting.py portrait.jpg meeting.jpg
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

The CLI accepts `name=value` for string parameters, including media URLs. PandaDB creates the BLOB when the query evaluates `BLOB.load($url)`. BLOB properties need no prior type declaration.

This query uses the event and person IDs from the BLOB import example.

```cypher
MATCH (a:Event {id: 'M001'}), (p:Person {id: 'P001'})
RETURN EXISTS { MATCH (a)-[:CONTAINS]->(p) } AS appears;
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

Use `BLOB.load(location)` in a Cypher expression to import from a path relative to the server's import directory or an HTTP(S) URL. Pass the location as a string literal or parameter.

```cypher
CREATE (:Person {
  id: 'P001',
  name: 'Zhang Min',
  portrait: BLOB.load('portrait.jpg')
})-[:WORKS_AT]->(:Organization {id: 'ORG001'}),
(:Event {
  id: 'M001',
  title: 'Engineering annual meeting',
  image: BLOB.load('file://./meeting.jpg')
});
```

For an HTTP import with the bundled configuration, serve the `blob-import` directory in a second terminal:

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory blob-import
```

```cypher
MATCH (p:Person {id: 'P001'})
SET p.portrait = BLOB.load('http://127.0.0.1:8000/portrait.jpg');
```

To demonstrate parameter binding, pass the URL as `$url` and use `BLOB.load($url)` in the statement. The PandaDB server reads the content when the function runs. The graph record and its imported bytes commit together. Returning a node shows BLOB metadata. Explicitly returning the property includes its bytes. `RETURN BLOB.load($url)` also returns the imported value directly.

With `logo.png` in the server's BLOB import directory, load it using its relative path.

```cypher
RETURN BLOB.load('logo.png') AS logo;
```

Public HTTP(S) URLs work directly. This query loads a group photo as a BLOB.

~~~cypher
RETURN BLOB.load('https://pandadb.conodata.cn/assets/photo-demo/photo1.jpg') AS photo;
~~~

`blob_sources.import_dir` defaults to `./blob-import` beside the bundled `pandadb.yaml`. Create the directory before importing local files. `BLOB.load("abc.jpg")`, `BLOB.load("./abc.jpg")` and `BLOB.load("file://./abc.jpg")` all use that directory. A local input must be a relative path to a regular file. Absolute paths, `..` segments and symbolic links below the import directory are rejected. Files under `storage.path` are blocked even if the graph directory is inside the import directory. Local imports require a filesystem that supports Java secure directory streams.

~~~yaml
blob_sources:
  import_dir: blob-import
  http_origins:
    - http://127.0.0.1:8000
    - http://127.0.0.1:8890
~~~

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

Pass each `BlobValue` as an individual query parameter. The path and URL forms follow the same rules as `BLOB.load(location)`. The byte form uploads the bytes through the driver. Both forms respect `storage.max_blob_bytes`. Applications using the driver directly can use `BLOB.load($url)` or `BLOB.bytes($mimeType, $bytes)` in the query. Bind `$bytes` as a byte array. Browser examples that require bytes bind the bundled sample data when inserted.

## Temporal, duration and point properties

`date()`, `localtime()` and `localdatetime()` create native `DATE`, `LOCAL TIME` and `LOCAL DATETIME` values. Use ISO strings or maps with calendar and clock components. The zero-argument forms use the server's local time at the start of the query. Local times and datetimes preserve nanoseconds. Use `date(datetime)` and `localtime(datetime)` to extract the two parts of a local datetime.

`time()` and `datetime()` accept offsets. `datetime()` also supports named zones. `duration()` stores months, days and elapsed seconds separately with nanosecond precision. Adding one calendar day across the daylight saving transition in this example takes 23 hours.

```cypher
WITH datetime('2024-03-30T12:00+01:00[Europe/Stockholm]') AS t
RETURN duration.inSeconds(t, t + duration('P1D')).hours AS elapsedHours,
       date.truncate('week', t) AS weekStart;
```

```cypher
WITH date({year: 2024, month: 2, day: 29}) AS day,
     localtime('09:15:30.123456789') AS start,
     point({longitude: 116.4, latitude: 39.9}) AS location
RETURN localdatetime({date: day, time: start}) AS observed, location, location.srid AS srid;
```

`point()` accepts two- or three-dimensional coordinates. Use `x`, `y` and optionally `z` for Cartesian points, or `longitude`, `latitude` and optionally `height` for WGS 84 points. The supported SRIDs are 7203, 9157, 4326 and 4979 respectively for Cartesian 2D, Cartesian 3D, WGS 84 2D and WGS 84 3D. A coordinate map can select the CRS using `crs` or `srid`. Points support coordinate access, equality and `ORDER BY`. The local temporal types also support chronological comparisons between values of the same type.

Store these values on nodes and relationships, including homogeneous lists. All points in a property list must use the same CRS. Bolt 4.4 and 5.1 use the Neo4j native value structures for parameters and results. In Java, bind `LocalDate`, `LocalTime`, `LocalDateTime`, or `Values.point(...)` directly with the Neo4j driver.

## Derived properties

An administrator can bind a stored node property to an extractor. Queries read the result by name. For license plate recognition, [prepare the models and install the optional package](plugins/plate/distribution/README.md) for `plate_recognition`, merge the following entries into the existing `schema` and restart the server.

```yaml
schema:
  extracted_properties:
    - name: plates
      from: TrafficEvent.photo
      extractor: plate_recognition
      options: {threshold: 0.8}
```

```cypher
MATCH (e:TrafficEvent) RETURN e.plates;
MATCH (e:TrafficEvent)
UNWIND e.plates AS number
MATCH (v:Vehicle {plate: number})
RETURN e.location, v.plate;
```

`e.plates` and `e['plates']` are read-only and evaluated on demand. `RETURN e`, `keys(e)` and `properties(e)` expose stored properties only. Use `WHERE v.plate IN e.plates` to test membership. The `UNWIND` form above can use an existing equality index on `Vehicle.plate` to avoid testing each vehicle. See [extractor development and caching](docs/plugins.md#extractors).

## Derived relationships

Plugin constructors use the public type name as their namespace, for example `CHEM.smiles('CCO')`, `IMAGE.load('photo.jpg')` and `DNA.text('ACGT')`.

PandaDB loads all discovered plugins at startup. Use `plugins.directory` to locate external packages and `plugins.settings` for provider-specific options. Bind each derived relationship to a rule ID and two `Label.property` endpoints.

```yaml
plugins:
  settings:
    face_match:
      python: .venv/bin/python
      detector: models/face_detection_yunet_2023mar.onnx
      recognizer: models/face_recognition_sface_2021dec.onnx

schema:
  relationships:
    - name: CONTAINS
      from: Event.image
      to: Person.portrait
      rule: face_match
      options:
        threshold: 0.363
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

The same public name can bind multiple rules. The engine selects by the labels, properties and value types of the two endpoints. Conflicting bindings are rejected. The face rule accepts `IMAGE` and compatible image BLOBs. The chemistry rule uses a SMARTS string on the right. The sequence rule compares two DNA values using exact forward substring matching. The planner evaluates stored graph constraints before deriving relationships.

```cypher
MATCH (a:Event {id: 'M001'})-[:CONTAINS]->(p:Person)
      -[:WORKS_AT]->(:Organization {id: 'ORG001'})
RETURN DISTINCT p.name AS name;
```

`EXPLAIN` lists candidate rule IDs. The face and image plugins cache extracted features in RocksDB. Relationship predicates return a Boolean. Internal features and scores stay outside Cypher query results.

For local and HTTP(S) ZIP installation, listing and removal, see [Manage plugin packages](docs/plugins.md#manage-plugin-packages). The guide also describes plugin registration, constructors and a complete configuration example.

## Compatibility and verification

See [storage and query optimization](docs/query-optimization.md) for the RocksDB layout, global property indexes, and streaming equality counts.

The implemented Cypher subset covers directed and undirected patterns, named and variable-length paths, pattern comprehensions, `UNION`, `UNION ALL`, `CALL` and `YIELD` for read-only procedures, `REMOVE`, `CREATE`, property `SET`, `DELETE`, `DETACH DELETE`, `MATCH`, `OPTIONAL MATCH`, `WHERE`, `UNWIND`, `WITH`, `RETURN`, `DISTINCT`, `ORDER BY`, `SKIP`, `LIMIT`, basic `MERGE` with property actions, list expressions, quantifiers, `CASE`, aggregate functions and `EXISTS { MATCH ... }`. The [openCypher compatibility report](docs/opencypher.md) describes the pinned official TCK, exact tested coverage, remaining gaps and CI checks. Bolt 4.4 and 5.1 support standard client parameters, result paging and explicit transactions. Official Neo4j Java and Python drivers are the compatibility targets. The current implementation provides a single graph with bounded BLOB uploads (32 MiB by default). Replacing a BLOB gives the new value its own version. Removing the last property reference removes the BLOB and its cached features from the current database view. RocksDB snapshots retain the earlier version for readers that already opened that view.

```sh
sbt test
sbt 'Test / runMain pandadb.OpenCypherAudit --check src/test/resources/opencypher-supported.txt'
sbt 'run verify-meeting --size 1000'
```

The Scala tests verify BLOB round trips, transaction rollback, Java driver connectivity, durability across reopen and candidate filtering at 1,000 people and 1,000 photos. `verify-meeting` connects to a running PandaDB instance with the sample face-matching rule. It downloads two public images, prepares temporary fixtures in the server's import directory, and loads 1,000 people and 1,000 events by default. Use `--uri` to select a Bolt URI and `--imports` to point to the directory configured as `blob_sources.import_dir`. The client reads `PANDADB_USER` and `PANDADB_PASSWORD` when authentication is enabled. It times the first scoped query from original image bytes, verifies positive and negative matches, and cleans up the records and files it created. The images are deliberately reused across records for a scale and workflow check. They are sourced from [scikit-image](https://github.com/scikit-image/scikit-image/blob/v0.24.0/skimage/data/astronaut.png) and [Matplotlib](https://github.com/matplotlib/matplotlib/blob/v3.10.0/lib/matplotlib/mpl-data/sample_data/grace_hopper.jpg).
