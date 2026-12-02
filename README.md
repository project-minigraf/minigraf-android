# minigraf-android

Use [Minigraf](https://github.com/project-minigraf/minigraf) in an Android app.
Store data in an embedded, single-file graph database and query it with bi-temporal
Datalog.

## Installation

This guide uses the 3.x API. For a working 2.x dependency and imports, follow
the [stable guide](https://github.com/project-minigraf/minigraf-android/blob/v2.x/README.md).

Use the exact version in the snippet below once it is published in
[Maven Central](https://central.sonatype.com/artifact/io.github.project-minigraf/minigraf-android).
Until then, follow the stable guide.

```kotlin
dependencies {
    implementation("io.github.project-minigraf:minigraf-android:3.0.0-alpha")
}
```

Minimum SDK: 24 (Android 7.0). Supports arm64-v8a, armeabi-v7a, x86_64.

## Quick start

```kotlin
import io.github.project_minigraf.minigraf.MiniGrafDb

val db = MiniGrafDb.openInMemory()
val result = db.execute("""(transact [[:alice :name "Alice"]])""")
println(result)  // {"transacted":<tx id>}
```

In 3.x, import classes from `io.github.project_minigraf.minigraf`, the same
package as [minigraf-jvm](https://github.com/project-minigraf/minigraf-java).
In 2.x, import from `uniffi.minigraf_ffi` instead.

## Open options, cursors, the fact log and the log writer

```kotlin
import io.github.project_minigraf.minigraf.*

// Read-only: shared lock, nothing written; writes throw MiniGrafException (API-014).
val src = MiniGrafDb.openWithOptions(path, OpenOptions(readOnly = true, pageCacheSize = 4096))

// A cursor's answer is fixed when it opens. Each batch is a JSON array of rows,
// encoded like execute()'s "results"; null at the end.
src.query("(query [:find ?n :where [?e :name ?n]])").use { cursor ->
    while (true) {
        val batch = cursor.nextBatch(1000) ?: break
        // parse batch
    }
}

// Copy every fact version, keeping tx and valid-time bounds, into a new file.
MiniGrafLogWriter.create(newPath, OpenOptions()).use { out ->
    src.factLog(FactFilter()).use { log ->
        while (true) {
            val records = log.nextBatch(1000) ?: break
            out.appendBatch(records.filter { !it.attribute.startsWith(":secret/") })
        }
    }
    out.advanceTxCount(src.currentTxCount())
    out.finish()
}   // closing without finish() abandons the build and leaves no file
```

UniFFI objects are `AutoCloseable`: `close()` (or `use`) frees the native object.
The binding also provides explicit close methods: `release()` for cursors and
fact logs, and `abandon()` for log writers. A record's value is a `MiniGrafValue`
(`Text`, `Int64`, `Float64`, `Bool`, `Ref`, `Keyword`, `Null`); a `validTo` of
`Long.MAX_VALUE` means forever. `walCheckpointThreshold = Long.MAX_VALUE` turns off automatic
checkpoints and the checkpoint on close. Error messages start with their code, such as `[API-015]`.

`OpenOptions(queryMemoryLimit = bytes)` limits the bytes one query may hold in join build
sides, negation and `or` tables, distinct sets, aggregate groups, window rows, and
rule-derived facts. These operators count memory per entry. A query that exceeds
the limit frees its temporary state and throws `MiniGrafException.Query` with
QRY-012. The default and `Long.MAX_VALUE` mean no limit. Cursor output rows do
not count, so use `query()` to read a large answer.

Query text may override some settings with keywords such as `:max-derived-facts 1000`.
`OpenOptions(allowOverrides = ...)` lists the `Overridable` keywords it may use
(`MAX_DERIVED_FACTS`, `MAX_RESULTS`, `QUERY_MEMORY_LIMIT`, `MAX_ITERATIONS`). Left `null`,
the defaults apply: `OVERRIDABLE_DEFAULTS`, read from the core library (today
`MAX_DERIVED_FACTS`, `MAX_RESULTS` and `MAX_ITERATIONS`). A list replaces the defaults, it
does not add to them, and `emptyList()` refuses every keyword: a query that uses one
throws `MiniGrafException.Api` with `[API-025]` from `execute`, `query` and `prepare`.

```kotlin
val db = MiniGrafDb.openWithOptions(path, OpenOptions(
    allowOverrides = OVERRIDABLE_DEFAULTS + Overridable.QUERY_MEMORY_LIMIT,
    maxIterations = 10_000,          // rounds per stratum of a rule query, else INT-020
    transactionChunkFacts = 16_384,  // facts staged before a large transaction is chunked
))
```

`maxIterations` defaults to 1,000,000 and `Long.MAX_VALUE` is no limit;
`transactionChunkFacts` defaults to 65,536 and is clamped to 1..=1,000,000. A negative
count is `[API-017]`.

## Prepared queries

`db.prepare(text)` parses a query once; run it with its `$slots` bound (names without
the `$`). Each run reads the database as it is then, and a prepared query keeps its
database open until both are closed.

```kotlin
val pq = db.prepare("(query [:find ?n :where [?e :age \$age] [?e :name ?n]])")
val thirty = pq.execute("age" to 30)
pq.query("age" to 40).use { cursor -> /* nextBatch() */ }
```

`Boolean`, `Byte`/`Short`/`Int`/`Long`, `Float`/`Double`, `String`, `null` and
`java.util.UUID` (an entity, which also fits value slots as a ref) bind as they are.
For the other kinds pass a `MiniGrafValue` (`Keyword`, `Ref`, a whole-number `Float64`)
or a `MiniGrafBindValue` (`Entity`, `TxCount` or `Timestamp` for `:as-of`,
`AnyValidTime` for `:valid-at`). Any other type throws `IllegalArgumentException`. A
missing slot is `MiniGrafException.Api` with `[API-022]`, a slot in an attribute
position `[API-023]`, and a value of the wrong kind `[API-024]`.

A `Set` binds a set value, for `in?` and the other set predicates or a set-valued
attribute: `pq.execute("ids" to setOf(1, 2, 3))`. Its elements are the plain values above
or a `MiniGrafValue` (`MiniGrafValue.Keyword(":role/admin")`), and a `UUID` element is a
ref. A set inside a set is `MiniGrafException.Api` with `[API-021]`; another kind of
element, or a `List`, throws `IllegalArgumentException`. Set values come back as JSON
arrays from `execute` and as `MiniGrafValue.Set` in fact records.

Errors are `MiniGrafException.Parse`, `.Query`, `.Storage`, `.Api` (a bad argument, a
closed object, an invalid query binding) or `.Other`.

`withMaxDerivedFacts(n)`, `withQueryMemoryLimit(bytes)` and `withMaxIterations(n)` each
return a new prepared query with that limit; the one they are called on is unchanged.
`allowOverrides` does not restrict these setters. A permitted override in the
query text still takes precedence. `Long.MAX_VALUE` means no limit and a
negative value is `[API-017]`. A derived query keeps its database open, as any prepared
query does.

```kotlin
val reach = db.prepare("(query [:find ?x ?y :where (reach ?x ?y)])")
val small = reach.withMaxDerivedFacts(10_000).withQueryMemoryLimit(16L shl 20)
small.execute()  // INT-020 or QRY-012 past a limit; reach is unchanged
```

## User functions

A predicate implements `MiniGrafPredicate` (`test(value): Boolean`) and is called in
Datalog as `[(name ?v)]`. An aggregate implements `MiniGrafAggregate`; its
`accumulator()` returns a new `MiniGrafAccumulator` (`step(value)`, `finish(count)`) for
each group or window partition, and it is used as `(name ?v)` in `:find` or with
`:over`. Values arrive as `MiniGrafValue` (`Int64`, `Text`, …, with the value in
`value`), and `finish` returns one.

```kotlin
object Adult : MiniGrafPredicate {
    override fun test(value: MiniGrafValue): Boolean = when (value) {
        is MiniGrafValue.Int64 -> value.value >= 18
        else -> throw MiniGrafUdfException.Failed("age is not an integer")
    }
}

object Product : MiniGrafAggregate {
    override fun accumulator(): MiniGrafAccumulator = object : MiniGrafAccumulator {
        private var product = 1L
        override fun step(value: MiniGrafValue) { product *= (value as MiniGrafValue.Int64).value }
        override fun finish(count: Long): MiniGrafValue = MiniGrafValue.Int64(product) // count: values stepped
    }
}

db.registerPredicate("adult?", Adult)
db.registerAggregate("product", Product)
db.execute("(query [:find ?n :where [?e :age ?a] [(adult? ?a)] [?e :name ?n]])")
db.execute("(query [:find ?g (product ?a) :where [?e :group ?g] [?e :age ?a]])")
db.execute("(query [:find ?a (product ?a :over (:order-by ?a)) :where [?e :age ?a]])")
```

- **Failures.** A callback that throws stops the query with `QRY-014`, raised as
  `MiniGrafException.Query`; it is never read as `false` or a missing value. Throw
  `MiniGrafUdfException.Failed(msg)` to choose the message. Any other exception also
  fails the call, with its first line (class and message, such as
  `java.lang.IllegalArgumentException: bad`) as the message. A `MiniGrafValue.Ref` from
  `finish` whose value is not a UUID is a failing call too.
- **Lifecycle.** The database keeps a strong reference to each registered object until
  the database and every cursor and prepared query opened from it are closed. There is
  no unregister. Predicates and aggregates have separate names, and registering a name
  twice in either is an error (`INT-040`). A query sees the functions registered when it
  opened; a prepared query, those registered when each run starts.
- **Threading.** A callback runs on the thread that calls `execute` (of the database or
  a prepared query) or a cursor's `nextBatch`, including a prepared query's cursor.
  Queries on different threads may call the same object at once, so it must be
  thread-safe. One accumulator is used by one query on one thread at a time. Keep
  callbacks short: a query on the main thread blocks it for as long as they run.
- **Cost.** Each call crosses the FFI once: one JNA call per value.
- **Re-entry.** A callback may query the same database, open a cursor or register another
  function. Inside a write transaction, the restrictions in [Write transactions](#write-transactions)
  still apply and the listed calls return `INT-001`.

## Write transactions

A write transaction stages several `transact`, `retract` and `query` statements, with
queries seeing what it staged, and then commits them as one transaction or rolls them
back (minigraf#824). Available in the pinned, unreleased v3 core (commit
`38b10383`), which also provides incoming references.

```kotlin
val db = MiniGrafDb.open("bank.graph")
db.execute("(transact [[:alice :balance 100] [:bob :balance 50]])")

// use { } closes the transaction on exit, which rolls it back unless it was
// committed, also when an exception leaves the block.
db.beginWrite(TxOptions(chunkFacts = 10_000)).use { tx ->
    tx.execute("(transact [[:alice :balance 70] [:bob :balance 80]])")
    tx.execute("(retract [[:alice :balance 100] [:bob :balance 50]])")
    val staged = tx.execute("(query [:find ?b :where [:alice :balance ?b]])")
    if (!staged.contains("-")) tx.commit()
}
```

- `db.beginWrite()` uses the database's options; `db.beginWrite(options)` takes `TxOptions(synchronous = ..., chunkFacts = ...)`. A `null` option uses the database default.
  `synchronous` (`SyncMode.FULL` / `NORMAL`) controls how this transaction syncs
  the WAL. `chunkFacts` sets how many facts a file-backed transaction stages
  before writing in chunks. A negative value throws API-017. Read-only databases throw API-014.
- `tx.execute(datalog)` returns what `db.execute` returns; a staged write returns
  `{"ok":true}`. A statement that fails stages nothing and leaves the transaction open.
  There are no cursors or prepared queries inside a transaction.
- `tx.commit()` applies everything as one transaction; a commit that fails rolls back.
  `tx.rollback()` discards it. Either way it is finished: `execute`, `incomingRefs` and `commit` then
  throw API-018, and `rollback` does nothing.
- Commit is always explicit. `close()` (and `use { }`) frees the transaction
  and rolls it back unless it committed; after `close()` the object cannot be used. The
  garbage collector may never free an abandoned one, so do not rely on it.
- An open transaction holds the database's write lock until it finishes, so end every
  transaction explicitly or through `use { }`. On the thread that began it, database
  calls (`execute`, `query`, `prepare`, `factLog`, `checkpoint`, another `beginWrite`, prepared queries) fail with INT-001, and so do user functions its statements run.
  A callback that calls its own transaction's `execute`, `incomingRefs`, `commit`,
  or `rollback` also gets INT-001.

  On other threads, writes and attempts to begin a transaction wait until the
  open transaction ends. Queries still read committed data. Use the transaction on
  the thread that began it: if another thread uses that handle then writes
  directly to the database, its write waits on the same transaction.
- Rules registered inside a transaction stay registered after a rollback.
- The transaction keeps its database open until it is closed.

### Incoming references (v3)

`tx.incomingRefs(target: String, maxLinks: Long, maxRecords: Long): IncomingRefs`
uses the same Kotlin package, method, and `Complete` and `Exhausted` outcomes
as minigraf-java.

```kotlin
import io.github.project_minigraf.minigraf.*

db.beginWrite().use { tx ->
    when (val result = tx.incomingRefs("82958a33-8334-5ef8-ae38-de39ce3fab69", 100, 10_000)) {
        is IncomingRefs.Complete -> {
            val links = result.links.map { it.source to it.attribute }
            val examined = result.recordsExamined
            // Plan any deletes using the complete set, then stage and commit them.
        }
        is IncomingRefs.Exhausted -> {
            val budget = result.budget // IncomingRefBudget.LINKS or .RECORDS
            val examined = result.recordsExamined
            // Retry with larger budgets or abandon the delete.
        }
    }
}
```

The lookup reads the current write view, including earlier staged statements, and
stages nothing. A complete result contains `IncomingRef` records with canonical
lowercase UUID `source` strings and `attribute` strings; order is unspecified.
A `Complete` result can contain zero links. An `Exhausted` result has **no
partial link list**. Look up references before staging deletes and require
`Complete` before deleting. On `Exhausted`, retry with higher budgets or abandon the deletion.
**Earlier writes stay staged and can still be committed.**

- Both budgets are required. Each is an exact cap, with no unlimited value. The accepted
  range is `0..=min(i64::MAX, usize::MAX)`: `2^63-1` on 64-bit targets and `2^32-1`
  on 32-bit targets (including Android's 32-bit ABIs). A zero budget allows no links or examined records, depending on which budget
  is zero. With both at zero, the lookup returns `Complete` with zero links
  only if no records need inspection. Large budgets do
  not allocate proportional memory up front.
- The links budget caps distinct `(source, attribute)` pairs. The records budget
  caps fact versions examined across all layers, including superseded versions,
  retractions and lookahead. The returned record count never exceeds that budget;
  checkpointing can change the count without changing the links.
- Only stored scalar Ref values count. Keywords (even an alias of the target),
  UUID-looking Strings, refs inside sets and rule-derived facts are excluded.
  Valid time is ignored: future and expired assertions count. The newest assertion
  or retraction decides whether a link is live.
- Invalid UUIDs and negative or unrepresentable budgets give `API-017`. A finished
  transaction gives `API-018` before argument validation. A callback that calls its own transaction gets `INT-001` before locking or
  argument validation. Storage and decoding failures remain errors. A
  `Complete` result, an `Exhausted` result, or invalid arguments (`API-017`)
  leave the transaction open for more statements, retry, commit, or rollback.

## Building from source

Requires Rust stable toolchain, Android NDK, and JDK 17.

```bash
cargo install cargo-ndk --locked
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 build --release
for pair in arm64-v8a:aarch64-linux-android armeabi-v7a:armv7-linux-androideabi x86_64:x86_64-linux-android; do
  mkdir -p "android/jniLibs/${pair%%:*}"
  cp "target/${pair#*:}/release/libminigraf_ffi.so" "android/jniLibs/${pair%%:*}/"
done
cargo run --bin uniffi-bindgen -- generate \
  --library target/aarch64-linux-android/release/libminigraf_ffi.so \
  --language kotlin \
  --out-dir android/src/main/java/
cd android && ./gradlew assembleRelease
```

## Cascade release

After the branch move in core #937, the default branch's release workflow handles
both source lines: a `v3.*` tag builds and fast-forwards `main`; a `v2.*` tag builds
and fast-forwards `v2.x`. A missing branch or unsupported version fails without a
fallback. Production runs must use the default branch's workflow definition.
The core dispatch still supplies only `client_payload.version`, the full tag.

Preparation replaces the core pin with the exact crates.io version, preserves its
features, and verifies the locked graph before building. The README installation
coordinate is stamped with the exact Maven version, including `3.0.0-alpha`.
Coordinates remain `io.github.project-minigraf:minigraf-android`, with JNA 5.14.0
as an AAR dependency. The alpha changes Kotlin imports from `uniffi.minigraf_ffi`
to `io.github.project_minigraf.minigraf`; update imports when moving from 2.x.
The package checks the selected source's namespace and all three ABIs. API 24 and
34 consumers verify Gradle's resolved version and run that source line's contracts.

Recover with `gh workflow run release.yml --ref main -f version=v3.0.0-alpha`
(or the required 2.x tag). Do not delete or move the binding tag. A retry uses its
original prepared commit and authenticated tested artifacts, even if the branch
has advanced. A complete exact public Maven match skips Portal queries, rebuilds
and uploads. For missing or partial publication, matching Central deployments are
recognized without resubmission. Missing publication is rebuilt from the original
native and Kotlin inputs; every unsigned AAR, POM and module byte must match,
including the final signed upload bundle's unsigned files. A conflict or missing
original evidence stops recovery. Every successful reconciliation ends with the
exact-version Maven Central consumer, including when no upload was needed.
Evidence is retained for 90 days; expiration or deletion prevents automatic
recovery. For missing or partial publication, the Portal lookup shares Java and
Android's namespace; unindexed deployments are re-read up to 20 times, 15 seconds
apart (plus request time). Only an identified different
coordinate is ignored. An unresolved deployment, even if it disappears from later reads,
fails closed with its ID after the bound; retry later after checking Central Portal. API errors fail
immediately, never as absence. A user-managed `VALIDATED` deployment may still
need its original manual publish action.
Same-tag runs are serialized; GitHub may replace an older pending run, which then
needs redispatching.

When public files are missing or incomplete, a matching `FAILED` deployment stops
recovery with its ID before downloading deployment files.
Inspect that deployment's validation errors in Central Portal and preserve its
files if requesting Sonatype support. Automation never drops it or resubmits it.
An operator may remove only the confirmed failed, unpublished deployment after
resolving its cause, following [Sonatype's recovery guidance](https://central.sonatype.org/publish/publish-portal-api/#publish-or-drop-the-deployment),
then retry the same tag using the retained tested artifacts. Never remove public
artifacts or change the tested unsigned bytes to force recovery; a required byte
change needs a separately tested release. An identified `FAILED` deployment for
the other artifact is ignored.

Before #937, rehearse the future default workflow with an explicit manual
`rehearsal=true`, `version=v3.0.0-alpha`, `source_alias=v3`, and `candidate=<full core SHA>`.
The 2.x row uses `version=v2.0.12`, `source_alias=main`, and no candidate. After
the move, omit aliases. A rehearsal uses the same preparation, provenance,
packaging and consumer steps, records the actual candidate crate version separately
from the alpha label, and creates no public ref, tag, registry, release or issue
changes. Prepared commits travel in run artifacts as Git bundles, so there are no
throwaway refs to clean up. Its summary records workflow/source/prepared identities,
dependency provenance, artifact digests and consumer results. Core #937 owns the
post-move routing check; #929 owns the production publication.

## License

MIT OR Apache-2.0
