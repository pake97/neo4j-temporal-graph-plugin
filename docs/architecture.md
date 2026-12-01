# Architecture (v1)

Community plugin. Not an official Neo4j product. Does not depend on Aion.

## Platform

| Item | Choice | Why |
|---|---|---|
| Neo4j | **5.26.33** | Tested and supported target. Long-term-support line. No other version is claimed until tested. |
| Java | Bytecode `--release 17`; build and test on **JDK 21** | 5.26 supports 17 and 21. JDK 25 is not supported by 5.26: build with `JAVA_HOME=$(/usr/libexec/java_home -v 21)`. |
| Build | Maven, plain JAR (no shading) | No runtime dependencies besides Neo4j itself (`provided`). |

## Property types (verified in `SmokeTest`)

When Cypher writes a list, a plugin reads it back as one of these types:

| Cypher list | Java type seen by the plugin |
|---|---|
| `[22, 0, 31]` | `long[]` |
| `[1.5, 2.0]` | `double[]` |
| `[1, 2.5]` (mixed) | `double[]` (coerced) |
| `[true, false]` | `boolean[]` |
| `[1, null]` | **rejected**, so a mask is needed |

Writes made through the Java API can also store `byte[]`, `short[]`, `int[]` and `float[]`.

- **Statistic vectors:** reads accept `byte[] short[] int[] long[] float[] double[]`. Every other type is reported as an "unsupported type" validation error.
- **Integral vs. floating:** an integral vector returns `Long` values. A floating vector returns `Double` values.
- **Writes preserve the type:** writes keep the vector's existing Java type. Writing a non-integral value into an integral vector is rejected rather than widening the vector.
- **ML extraction:** `snapshot` and `window` return each value in its stored family (INTEGER or FLOAT). The client chooses the tensor dtype.

## Mask

- **Format the plugin writes:** `boolean[]`. Cypher supports it natively, and the record format bit-packs it.
- **Formats the plugin reads:** `boolean[]`, or an integral array containing only `0`/`1`, so the given example dataset `playedMask:[1,0,1,1]` works unchanged.
- **Integer masks:** any other integer is a validation error. A write to an integer mask keeps it integer.
- **The mask is authoritative.** NaN is never used to mean "missing".

## Schema metadata

There is one metadata node per managed label:

```
(:_TimeSeriesSchema {label:'Player', maskProperty:'playedMask', statistics:['points','assists','rebounds']})
```

- **Implementation metadata.** These nodes belong to the plugin. Change them only through `timeseries.schema.*`, never by hand.
- **Which label it governs:** the managed label is the string property `label`. It is not a dynamic label.
- **Statistics order:** statistics keep the order the caller gave. That is the canonical feature order, used by `initialize`. `snapshot` and `window` use the order of their own request instead.
- **Same order, same schema:** two schemas count as identical only if their mask and their ordered statistics are equal. The same statistics in a different order count as a different schema.
- **Uniqueness:** this constraint is created lazily by `timeseries.schema.create`:
  `CREATE CONSTRAINT timeseries_schema_label IF NOT EXISTS FOR (s:_TimeSeriesSchema) REQUIRE s.label IS UNIQUE`.
  - **How it is created:** Neo4j forbids mixing schema and data writes in one transaction. So the procedure creates the constraint in its own short inner transaction, then writes the metadata node in the caller's transaction.
  - **Privileges:** the inner transaction inherits the procedure's mode, so `schema.create` is declared `Mode.SCHEMA`. Callers therefore need schema privileges (for example the `architect` or `admin` role).
  - **What happens on rollback:** if the outer transaction rolls back, the constraint stays, which is harmless.
- **Concurrent creates:** two concurrent `schema.create` calls for the same label are serialized by the constraint, and the loser fails with a constraint violation. Duplicate metadata nodes are impossible.
- **Corrupted metadata:** a metadata node with a missing or wrong-typed property raises `Corrupted time-series schema metadata node …`.
- **Which arrays count:** only properties listed in a schema are time series. The plugin never infers a schema from the properties present on a node.

## Schema resolution for an entity

- **One match:** a node uses the single registered schema whose `label` is one of its labels. For example, `:Player:Athlete` with only `Player` registered uses the `Player` schema.
- **No match:** validation returns invalid with `No time-series schema registered for entity with labels [Person]`.
- **Several matches:** validation returns invalid with `Entity matches multiple time-series schemas: Athlete, Player`. The plugin never guesses.
- **Relationships:** no relationship matches yet.
- **Shared code:** resolution lives in `TimeSeriesSchemaRegistry.matching/resolve`.
  - Validation turns a resolution failure into `valid=false`. Read functions throw instead.
  - Lookup is one index seek on `_TimeSeriesSchema(label)` per label of the entity, repeated on every function call (no cache).

## Validation

All rules live in `TimeSeriesValidator`. It accumulates every error it finds and never throws for invalid data.

Exceptions are reserved for:
- bad procedure arguments;
- corrupted metadata;
- internal failures.

| Check | Error |
|---|---|
| mask absent | `Missing mask property 'playedMask'` |
| mask not `boolean[]`/integral array (incl. floating, scalar) | `Mask 'playedMask' has unsupported type double[]; expected boolean[] or an integer array of 0/1` |
| integral mask value ∉ {0,1} (first offender) | `Mask 'playedMask' has invalid value 2 at index 1; expected 0 or 1` |
| statistic absent | `Missing time-series property 'rebounds'` |
| statistic scalar or non-numeric array | `Property 'points' has unsupported type Long; expected a numeric array` |
| length ≠ mask length | `Property 'points' has length 81 but mask 'playedMask' has length 82` |

- **Mixed numeric types:** statistics may mix numeric primitive types (`long[]` points, `double[]` minutes).
- **Lengths:** a statistic's length is compared only when the mask itself is usable.
- **Game index:** an invalid game index is an argument error of the read and write APIs (Steps 3 and 5). It is not a property of stored data.

## Game coordinate system

- **Game nodes:** `(:Game {gameId: STRING, gameIndex: INTEGER})`. Index `i` of every vector means the Game with `gameIndex = i`. Indices are contiguous `0..G-1`.
- **One owner:** `GameIndexResolver` owns all Game lookups, counting, validation, registration and setup.
- **Constraints:** `timeseries.game.setup()` (Mode.SCHEMA, run once) creates three uniqueness constraints. An equivalent constraint with any name is reused.
  - `timeseries_game_id` on Game.gameId
  - `timeseries_game_index` on Game.gameIndex
  - `timeseries_game_index_lock` on the lock node
- **No lazy constraints here:** unlike `schema.create`, constraint creation is **not** lazy. Creating them inside concurrent first-time `register` calls deadlocked: Neo4j's detector found a cycle between the constraint-creating transaction, which needs an exclusive lock on the `Game` label, and the other registrations, which hold shared label locks while waiting for the index-counter lock.
  - **Separate check:** the existence check also runs in the separate short transaction. Reading the schema in the caller's transaction first had made the same-thread constraint transaction wait forever.
- **Registration:** `register` (Mode.WRITE) works like this:
  1. find the gameId; if it exists, return it;
  2. take an exclusive lock on `(:_TimeSeriesGameIndex {key:'global'})`;
  3. re-check the gameId;
  4. use `max(gameIndex) + 1`, recomputed under the lock rather than a stored counter, so manually added Games stay consistent;
  5. create the Game.

  It never touches players.
- **Game count:** `gameCount` runs the full validation, which is O(G), so a gap can never produce a wrong length.

## Index semantics

- **Valid index:** `gameIndex` is valid iff `0 <= gameIndex < length(that entity's vectors)`. All managed vectors of one entity have the same length.
- **Lengths across entities:** different entities may temporarily differ in length, because registering a Game never resizes players and `extend`/`extendCurrent` grow them explicitly.
- **No Game lookup on reads:** reads and writes take numeric indices and never look up `:Game` nodes. Translate with `timeseries.gameIndex(gameId)`.
- **Ranges:** ranges are half-open `[from, to)`.

## Read path cost

- **One element:** `at` and `played` read a single element from the Java array, without converting or boxing the vector.
- **But the whole array is loaded:** Neo4j's `getProperty` materialises the **whole** stored array. So every read is O(T) in I/O and allocation for the mask plus the requested statistic, even for `at`. This is inherent to native array properties, and Step 10 will measure it.
- **`range`:** it copies only `[start, end)` with `Arrays.copyOfRange`.
- **Aggregations:** they loop over the primitive arrays without boxing anything except the single result.
- **Last-N tail:** the `lastN` family first scans backwards to find where the last `n` played games start, then reuses the range aggregation on `[start, length)`. That reads only the tail of the mask twice.
- **Empty lists:** a Cypher empty list literal `[]` is stored as `String[]`, which validation rejects as non-numeric. A zero-length series can only be created through the Java API, for example `new long[0]`.

## Feature extraction (snapshot, window)

`FeatureReader` implements both procedures; the procedures only adapt rows. The two share all their checks and their per-node loading.

- **Once per call, before any node is read:**
  1. resolve the schema of the **requested label**;
  2. check the requested statistics;
  3. check that game setup has run, validate the Game index (`gameCount`, O(G)) and bound the game index or range.

  There are no `_TimeSeriesSchema` or Game lookups per node.
- **Node scan:** the graph API `tx.findNodes(label)` provides a label scan, so no Cypher runs inside the procedure.
  - **Lazy rows:** each row is produced lazily via `ResourceIterator.stream().map(...)`. The plugin holds one row's data at a time: O(F) for snapshot, O(T × F) for window, never N × F or N × T × F.
  - **Closing the scan:** in Neo4j 5.26, `ResourceIterator.stream()` registers `close()` with the stream's `onClose` (verified in the bytecode). The label scan is therefore closed when Neo4j closes the procedure stream, including after `LIMIT` (tested on 20,000 nodes for both procedures).
- **Per node:**
  - **Mask:** read and type-checked **once**, with its length required to reach `gameIndex + 1` (snapshot) or `end` (window).
  - **Statistics:** each **requested** statistic is read **once**, kept as its primitive array, and checked against the already-loaded mask. Unrequested statistics are never read.
  - **Output:** the loop is `for t: for f: arrays[f][t]`, so only the T × F selected values are boxed into the result. Properties are never re-read per game.
- **Whole arrays still load:** each `getProperty` still loads the **whole** stored array. Both procedures therefore load `1 + F` full arrays per node, however narrow the window. A snapshot or a 2-game window costs the same property I/O as a full window, O(N × (F + 1) × T_total); only the boxing is proportional to the range. Step 10 measures this.

## Transactions and locking

- **Atomicity:** every write procedure runs inside the caller's transaction. It never opens a transaction of its own; the only exception is the one-time schema constraint created by `schema.create`. If anything throws, the caller's transaction fails and nothing is committed.
  - **Validate first:** the store checks everything and builds every replacement array in memory before the first `setProperty`. So a rejected call leaves no partial in-memory state, even within the transaction.
  - **Tests:** `WriteProceduresTest` covers rejected calls, explicit rollback, and a later failure in the same query.
- **Lost updates:** an array property is an immutable value. Updating index `i` means read array → copy → modify → `setProperty`. Without a lock, two transactions writing games 50 and 51 on the same player would both read the old array, and the second commit would erase the first update.
- **Locking rule (lock before read-modify-write):** every write procedure goes through `TimeSeriesProcedures.lockedEntity`, which calls `tx.acquireWriteLock(entity)` **before** any managed array is read. The lock is exclusive, is held until commit or rollback, and covers that one entity.
  - **Same entity:** writes are serialized. A waiting transaction reads the arrays only after the previous one commits, so it sees the committed result.
  - **Different entities:** writes run in parallel. The plugin has no global lock.
  - **Reads take no lock:** reads see the last committed value.
- **Proof:** `ConcurrentWritesTest` runs real concurrent transactions. A writes and holds the lock; B is started and the test waits, by polling `SHOW TRANSACTIONS` rather than sleeping, until B is reported as blocked; then A commits.
  - **Cases:** same player and different games (no update lost), same game (the later commit wins and the result is valid), different players (no blocking), and 8 threads × 25 games on one player.
  - **Lock removed:** with the `acquireWriteLock` call removed, the tests fail with `A's update lost` and `lost update at game 0`.
- **Deadlocks:** every current procedure locks exactly **one** entity. A caller transaction that writes several players in different orders can still deadlock. Neo4j detects this and throws a transient error, and clients should retry; driver managed transactions (`execute_write`) retry automatically. Any future multi-entity procedure must lock in a deterministic order, for example by elementId.
- **Write cost:** changing one element copies the whole primitive array and replaces the property, so it is O(T) per written property. There are no in-place updates. Step 10 quantifies this.

## Classes

```
TimeSeriesFunctions        @UserFunction, thin                                   (step 1, 3, 4)
TimeSeriesProcedures       @Procedure, thin                                      (step 2, 5, 8, 9)
TimeSeriesSchema           immutable record + argument validation                (step 2)
TimeSeriesSchemaRegistry   only code touching _TimeSeriesSchema nodes            (step 2)
TimeSeriesValidator        schema resolution + all data checks; pure core        (step 2)
TimeSeriesArray            primitive-array helpers: isNumeric, length, readNumeric, readMask,
                           copyRange, toCypherList, copyAndSet, copyAndSetMask    (step 2, 3, 5)
TimeSeriesStore            interface over org.neo4j.graphdb.Entity: read/at/played/series/range (step 3, 4)
Neo4jArrayTimeSeriesStore  native-array implementation; targeted validation;
                           writes validate + build all copies before any setProperty  (step 3, 5)
GameIndexResolver          gameId <-> gameIndex, gameCount, validation, register, setup (step 7)
FeatureReader              snapshot + window: shared per-call validation, lazy label scan,
                           per-node load (mask once, each requested statistic once)  (step 8, 9)
TimeSeriesAggregator       mask-aware count/sum/avg/min/max/stddev + lastN family over a
                           TimeSeriesStore.Series (checked values + mask)        (step 4)
```

- **Testing without a database:** the validator's core takes a `Function<String,Object>` property lookup, so it is unit-tested without Neo4j.
- **Entities:** `TimeSeriesStore` takes `Entity`, not `Node`, so relationship series need no API change later.

## Public API (target signatures)

Functions:

```
timeseries.version() :: STRING
timeseries.at(node, stat :: STRING, gameIndex :: INTEGER) :: NUMBER?          -- null if not played
timeseries.played(node, gameIndex :: INTEGER) :: BOOLEAN
timeseries.series(node, stat) :: LIST<NUMBER>                                    -- raw, unmasked
timeseries.range(node, stat, from :: INTEGER, to :: INTEGER) :: LIST<NUMBER>     -- raw, [from,to)
timeseries.sum|avg|min|max|stddev(node, stat) :: NUMBER?                         -- played games only; null if none
timeseries.count(node, stat) :: INTEGER
timeseries.lastN(node, stat, n) :: LIST<NUMBER>                                  -- last n *played*, chronological
timeseries.avgLastN|sumLastN(node, stat, n) :: NUMBER?
```

- **`stddev`:** population or sample is decided in Step 4.
- **`min`, `max`, `sum`:** these keep the vector's type.

Procedures (Step 2 signatures are final, see [api.md](api.md)):

```
timeseries.schema.create(label, maskProperty, statistics :: LIST<STRING>) YIELD label, maskProperty, statistics
timeseries.schema.get(label = '')  YIELD label, maskProperty, statistics
timeseries.schema.drop(label)      YIELD label, dropped :: BOOLEAN
timeseries.validate(node)          YIELD valid :: BOOLEAN, errors :: LIST<STRING>
timeseries.validateLabel(label)    YIELD elementId :: STRING, valid, errors
timeseries.initialize(entity, statistics, length)   YIELD elementId
timeseries.set(entity, stat, gameIndex, value)      YIELD elementId
timeseries.setPlayed(entity, gameIndex, played)     YIELD elementId
timeseries.setGame(entity, gameIndex, values :: MAP) YIELD elementId
timeseries.clearGame(entity, gameIndex)             YIELD elementId
timeseries.snapshot(label, gameIndex, statistics)
    YIELD elementId, values :: LIST<INTEGER | FLOAT>  /* length F, request order, raw */, played :: BOOLEAN
timeseries.window(label, start, end, statistics)
    YIELD elementId, values :: LIST<INTEGER | FLOAT>  /* flat, game-major [T,F]: values[t*F + f], raw */,
          mask :: LIST<BOOLEAN> /* length T */
```

- **Window layout:** `window` returns a flat list, not nested lists. Python consumes it with `np.asarray(values).reshape(T, F)`.
- **Node ids:** procedures yield `elementId`. Numeric ids are deprecated in 5.x.
