# openCypher compatibility

[中文](opencypher_zh.md)

PandaDB is implementing the openCypher language incrementally. Full openCypher compatibility remains a development goal. The compatibility checks use the official `org.opencypher:tck-api_2.13:1.0.0-M23` artifact and its matching TCK corpus. The version is pinned so that results have a stable denominator.

## Measurement

The corpus contains 3,896 expanded scenarios, comprising 3,201 positive scenarios and 695 expected-error scenarios. Each scenario outline example is counted separately. The positive parsing metric checks the primary queries. Execution also checks setup, parameters, returned columns and values, row ordering where specified, and graph side effects.

The report keeps three separate measurements.

| Measurement | Requirement |
| --- | --- |
| Positive parsing | All primary queries in the scenario parse successfully |
| Positive execution | Every official result and side-effect assertion passes |
| Expected errors | Error type, execution phase and error detail satisfy the official assertions |

Unclassified exceptions retain an explicit `Unclassified` detail and an implementation error type. The adapter does not use wildcard error categories to turn arbitrary failures into passing tests. Unsupported setup statements, unsupported result values and failures in optional features remain in the denominator.

The checked-in [report](opencypher-results/summary.tsv) contains the current category totals. The [initial baseline](opencypher-results/baseline.tsv) uses the same pinned corpus and value normalization. The [comparison](opencypher-results/comparison.tsv) separates parsing from execution. An earlier filesystem-based parsing audit used 3,202 primary queries. Its denominator should not be mixed with this pinned, scenario-based report.

The full run on 2027-01-01 produced the following results. All 67 local regression tests passed. All 624 previously passing positive scenarios remained passing.

| Measurement | Initial baseline | Current result |
| --- | --- | --- |
| Positive parsing | 1,762 / 3,201 · 55.05% | 3,201 / 3,201 · 100.00% |
| Positive execution | 624 / 3,201 · 19.49% | 3,192 / 3,201 · 99.72% |
| Expected errors | 0 / 695 · 0.00% | 695 / 695 · 100.00% |

Overall, 3,887 / 3,896 scenarios pass. All positive scenarios pass for temporal expressions (1,004 / 1,004), `MATCH` (140 / 140), `MERGE` (62 / 62), `CALL` (36 / 36) and `UNION` (8 / 8). These figures measure coverage of this pinned corpus. They do not establish full language conformance.

## Running the checks

```sh
sbt test
sbt 'Test / runMain pandadb.OpenCypherAudit'
sbt 'Test / runMain pandadb.OpenCypherAudit --filter expressions/quantifier --output target/opencypher-quantifiers'
sbt 'Test / runMain pandadb.OpenCypherAudit --check src/test/resources/opencypher-supported.txt'
```

The default destination is `target/opencypher`. `scenarios.tsv` records the outcome, last execution stage and failure details for every scenario. `summary.tsv` aggregates results by category. `passing.txt` lists the identities of all passing scenarios.

On a full run, `--check` also verifies the M23 scenario counts and parsing of every positive primary query. It fails the process if a previously passing scenario fails or is absent from the selected run. The GitHub Actions workflow runs the regression suite and the full TCK, checks this list and preserves the reports. A successful CI run means that the recorded supported scenarios remain supported. The remaining TCK failures are still reported.

To extend the supported list after reviewing a full run, copy `target/opencypher/passing.txt` to `src/test/resources/opencypher-supported.txt`. Review any removed identities before accepting the change. Category counts and the failure report identify the remaining work.

## Execution adapter

Each scenario gets a fresh, uncommitted writable transaction over a temporary RocksDB store. Setup statements and primary queries run through PandaDB's query engine and see preceding changes in that scenario. Closing the transaction discards the scenario's writes. The temporary store is removed when the audit ends.

The adapter reads stored nodes, relationships, labels and properties directly for the TCK's five side-effect measurement queries. The official API explicitly supports separate measurement implementations. Nodes, relationships, collections, nulls and scalar values are converted to TCK values. Temporal values use the ISO text representation expected by the TCK. Result assertions and side-effect differences are evaluated by the official runner.

This audit exercises language behavior within a scenario transaction. Separate regression tests cover transaction commit and rollback, read-only execution optimizations, indexed and unindexed equality, Bolt driver interactions, BLOBs and extensions.

## Implemented additions

- List quantifiers `all`, `any`, `none` and `single`, including nested scopes and three-valued null behavior.
- List comprehensions, dynamic element access, negative indices and list slices.
- Arithmetic precedence, unary signs, `XOR`, comparison chains, label predicates and string predicates.
- Simple and searched `CASE` expressions with conditional branch evaluation.
- `count`, `collect`, `sum`, `avg`, `min`, `max`, `stDev`, `stDevP`, `percentileCont` and `percentileDisc`, with grouping and composition inside expressions. Aggregates support `DISTINCT` arguments.
- Common numeric, string, collection and conversion functions, including `keys`, `properties`, `range`, `substring` and `toInteger`.
- `SKIP`, retained column names for empty results, mixed `*` projections and preservation of unaliased expression spelling.
- Named and variable-length paths, pattern comprehensions, correlated `EXISTS` subqueries and Bolt path results.
- `UNION`, `UNION ALL` and `WITH` scope checks. `CALL` and `YIELD` use read-only procedures registered by the host via `ReadProcedure`. The default server has no preinstalled procedures.
- `MERGE` with `ON CREATE SET` and `ON MATCH SET`, label and property map updates, and `REMOVE`. Failed write statements roll back their own changes while preserving earlier successful statements in the same transaction.
- Zoned temporal values and durations, including `date.truncate`, `duration.between`, `duration.inMonths`, `duration.inDays` and `duration.inSeconds`.
- Pre-execution scope checks, nested aggregate rejection and structured error details for the implemented validations.

The numeric equality checks also cover indexed queries. Positive and negative zero share an index key, while `NaN` does not match itself. The index readiness marker causes existing property indexes to be rebuilt with this key normalization.

## Remaining work

Nine positive scenarios remain unresolved across string sorting (3), nested lists and maps (2), and prefix and suffix matching (4). When reading expected strings, the M23 runner drops leading whitespace and converts some newlines to spaces. In `String8` scenario 4, for example, the feature file and PandaDB both give `' Foo '`, while the runner reports `'Foo '` as expected. A [local regression](../src/test/scala/pandadb/CypherExpressionSuite.scala) checks all nine cases against the original feature tables. The official counts still include all nine failures.
