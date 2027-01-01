# PandaDB plugins

[中文](plugins_zh.md)

PandaDB loads trusted Scala plugins when the server starts. BLOB is built in. The following providers ship as separate sbt modules and use the public [plugin SPI](../plugin-api/src/main/scala/pandadb/spi/Plugins.scala).

| Plugin ID | Constructors | Matching | Derived rule ID |
| --- | --- | --- | --- |
| `image` | `IMAGE.load(location)`, `IMAGE.fromBlob(blob)`, `IMAGE.bytes(bytes)` | JPEG and PNG visual similarity using normalized thumbnail features. `plugins.settings.image.threshold` defaults to 0.94. | |
| `chemistry` | `CHEM.smiles(text)`, `CHEM.molfile(text)`, `CHEM.molecule(map)` | SMARTS substructure matching. Molfile input uses V2000. | `chem_substructure` |
| `dna` | `DNA.text(text)`, `DNA.ascii(bytes)` | Exact forward substring matching. Letters A, C, G, T and N are normalized to uppercase. | `sequence_motif` |
| `face_match` | | YuNet and SFace compare an event photo with a portrait that has exactly one detectable face. Both ends accept IMAGE or an image BLOB. | `face_match` |

The public type name is also its Cypher namespace. For example, `CHEM.smiles('CCO')` and `CHEM.molfile($text)` both return `CHEM`. Namespaced calls are case-insensitive. `IMAGE.load` accepts a local relative path or an HTTP(S) URL under the BLOB import rules. The built-in `BLOB.load(location)` imports a path or URL, and `BLOB.bytes(mimeType, data)` constructs a BLOB from bytes.

## Register and deploy

1. Compile against the `pandadb-plugin-api` module with the Scala binary version used by the server. Implement `PluginProvider`, returning a `Plugin` that contributes property types, relationship providers or both.
2. Put the fully qualified implementation class name on its own line in `META-INF/services/pandadb.spi.PluginProvider`. The class needs a public no-argument constructor.
3. Package the plugin JAR and its implementation dependencies as a ZIP and install it with the commands below. Use the server's copy of the SPI. Add any needed settings under `plugins.settings` and restart to load it. The server also discovers JARs placed directly in `plugins.directory` or on its classpath.

## Manage plugin packages

```bash
sbt 'run plugins list pandadb.yaml'
sbt 'run plugins install pandadb.yaml ./my-plugin.zip'
sbt 'run plugins install pandadb.yaml https://example.org/releases/my-plugin.zip'
sbt 'run plugins uninstall pandadb.yaml my_plugin'
```

Use the same configuration file as `serve`. The commands read `plugins.directory`, relative to that file, and default to `external-plugins/` beside it. `list` shows the ID, version and provider for each managed ZIP package. PandaDB automatically loads all discovered plugins at startup. The `plugins` section accepts only `directory` and `settings`. Unknown plugin IDs in `settings` cause startup to fail. A managed ZIP takes precedence over a classpath or loose-JAR provider of the same ID. Managed packages share the server's SPI and Scala runtime and load their implementation dependencies from their own JARs. Installation checks the package and its provider declaration without running plugin code. Only install packages from sources you trust, since plugins run in the server process.

To uninstall a ZIP, stop the server before removing a package it has loaded. Remove settings and derived relationship definitions for plugins that are no longer available. If another provider with the same ID is present, PandaDB will load it by default at the next startup. Uninstall removes the ZIP's installed files and leaves database contents in place. Property values of the removed type require the corresponding compatible provider for decoding and matching. An installation with the same ID is rejected while the previous version is installed.

The ZIP contains a root `pandadb-plugin.yaml` and one or more JARs directly under `lib/`. It can also include a root `logo.png` up to 512 KiB and `README.md` and `README_zh.md` up to 64 KiB each.

```text
pandadb-plugin.yaml
logo.png
README.md
README_zh.md
lib/my-plugin.jar
lib/dependency.jar
```

```yaml
id: my_plugin
version: '1.0.0'
provider: org.example.MyPluginProvider
```

The manifest ID must match `PluginProvider.id` and start with a lowercase letter, followed by up to 63 lowercase letters, digits, underscores or hyphens. The version is a quoted string of up to 64 letters, digits, periods, underscores, plus signs or hyphens, beginning with a letter or digit. Exactly one JAR must declare the provider in `META-INF/services/pandadb.spi.PluginProvider` and contain the provider class. Put dependencies under `lib/` and omit JAR manifest `Class-Path` entries. The installer accepts ZIPs up to 256 MiB with at most 512 entries and 512 MiB of unpacked data. The YAML manifest is limited to 8 KiB.

For example, build the ZIP from a directory containing the manifest and JARs.

```bash
zip my-plugin.zip pandadb-plugin.yaml logo.png README.md README_zh.md lib/*.jar
```

To rebuild the four packages provided by PandaDB, run the following command. Each ZIP is written to its module's `target/` directory.

```bash
sbt 'imagePlugin/pluginZip' 'chemistryPlugin/pluginZip' 'dnaPlugin/pluginZip' 'facePlugin/pluginZip'
```

## Define relationships

This example uses the chemistry and sequence plugins and assigns the same public relationship name to both predicate IDs.

```yaml
schema:
  relationships:
    - name: CONTAINS
      from: Molecule.structure
      to: Fragment.pattern
      rule: chem_substructure
    - name: CONTAINS
      from: SequenceFragment.sequence
      to: Motif.bases
      rule: sequence_motif
```

```cypher
CREATE (:Molecule {structure:CHEM.smiles('CCO')}), (:Fragment {pattern:'CO'});
CREATE (:SequenceFragment {sequence:DNA.text('ACGTTACG')}), (:Motif {bases:DNA.text('GTT')});
MATCH (m:Molecule)-[:CONTAINS]->(f:Fragment) RETURN m.structure, f.pattern;
MATCH (s:SequenceFragment)-[:CONTAINS]->(m:Motif) RETURN s.sequence, m.bases;
MATCH (m:Molecule) WHERE m.structure =~ 'CO' RETURN m.structure;
```

The `=~` operator uses the left operand's type. Strings use Java regular expressions, `CHEM` uses SMARTS substructure matching, `IMAGE` compares visual similarity, and `DNA` uses exact forward substring matching.

## Implement a property type or relationship

- A `PropertyType` supplies a stable storage ID, an uppercase public type name, a codec version, constructor methods, a preview and a matcher factory. Each constructor declares its method name (such as `smiles`), accepted argument types and example arguments. PandaDB builds the full name and the Browser example from the type name and method. Declare byte-array bindings with `exampleParameters` if the example uses Bolt parameters. Use `examplePrerequisite` to label examples that need files or other preparation. The Browser binds the bundled parameters when the user inserts the example. The public type name can change independently of the storage ID. Constructors return `TypedValue` with a versioned payload and an optional database-owned binary handle. Use `ValueContext` to import or read that content or cache binary features under a versioned signature. Graph data, copied originals and those features reside under `storage.path`.
- A `RelationshipProvider` advertises accepted endpoint types and validates the options during binding. Its callback returns a Boolean for the two values. The public name and node-property endpoints come from YAML. A name can be overloaded if its bindings are unambiguous. Cypher's `EXPLAIN` shows the candidate rules for a relationship.
- To use `face_match`, prepare Python with OpenCV and run `sbt 'run fetch-models'` before starting. The default paths are `.venv/bin/python`, `models/face_detection_yunet_2023mar.onnx` and `models/face_recognition_sface_2021dec.onnx`, relative to the configuration file. Override them with `python`, `detector` and `recognizer` under `plugins.settings.face_match`. The bundled `pandadb.yaml` shows the complete settings and sets the rule threshold in `options.threshold`.
- Browser lists the loaded types and relationships using the server's configuration and provides a preview tab for each extended property type. A standalone Browser adds tabs for types encountered in results. Both can display summaries and preview the original bytes of an IMAGE. A plugin can additionally register a `PropertyPreviewImage` through `PluginProvider.previewImages`, using one text field from the type's preview summary as input to a PNG renderer. The Browser requests this diagram on selection. The generated image is temporary and is not written to the database. A standalone Browser locates these renderers on its classpath. Similarity and containment currently evaluate candidates without a vector or sequence index.

Run `sbt test` for the Bolt and Browser contract checks. The real-model case additionally runs if the bundled Python environment and both model files are present.

<a id="extractors"></a>
## Derived properties and extractors

Register a `PropertyExtractor` through `Plugin.extractors` in the plugin returned by `PluginProvider.open`. Declare the provider in `META-INF/services/pandadb.spi.PluginProvider`. Supply a unique `id`, a `description`, nonempty `sourceTypes` and a `version`. Use `ValueKind.of` identifiers such as `STRING`, `BLOB` or `media.image`. The `bind(options)` method validates options at startup and returns a side-effect-free `(Any, ValueContext) => Any`. Results may contain null, String, Boolean, Long, Double, Vector or string-keyed Map values.

Each entry in `schema.extracted_properties` has a `name`, `from: Label.property` and `extractor`, with optional `options` and `description`. The label and target name identify a binding. The source must be a stored node property. The name `id` is reserved. Indexes on derived names, chained extractors on one label and duplicate definitions are rejected. Multiple matching labels, conflicting stored values and direct writes to a derived property raise errors. Missing or incompatible sources yield null. Derived relationships may use derived properties as endpoints.

Read-only queries reuse results by node and property name. For BLOBs and extended values with database-owned originals, results also persist under `storage.path` across transactions and restarts. Keys include the original asset ID, extractor ID, version and options, plus the codec version and payload digest for extended values. Replacing the original, version or options selects a new key. Removing the final reference to an original clears its cached entries. Change `version` when the algorithm or model changes. Scalar inputs do not persist computed results.

See the [complete plate plugin](../plugins/plate/src/main/scala/pandadb/plugins/plate/PlatePlugin.scala) and [installation, configuration and query examples](../plugins/plate/distribution/README.md). Run the real-model test with the commands below. The fixture from the HyperLPR project stays in the local test directory.

```sh
sh plugins/plate/prepare.sh target/plate-test
curl -fsSL https://raw.githubusercontent.com/szad670401/HyperLPR/9307450f7b7915be18f23a539ec05b41fe6629f4/resource/images/test_img.jpg -o target/plate-test/test.jpg
PANDADB_PLATE_FIXTURE=target/plate-test sbt 'platePlugin/pluginZip' 'testOnly pandadb.DerivedPropertySuite'
```
