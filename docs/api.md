# API reference

All functions and procedures live in the `timeseries.*` namespace. Tested and supported target: Neo4j 5.26.33.

## Functions

### `timeseries.version() :: STRING`
Returns the plugin version. Use it to verify the installation.

## Read functions

All read functions are read-only. They resolve the entity's schema with the same rules as `timeseries.validate`:
- **Exactly one schema matches:** it is used.
- **No schema matches:** error, `No time-series schema registered for entity with labels [Person]`.
- **Several schemas match:** error, `Entity matches multiple time-series schemas: Athlete, Player`.
- **Relationships:** a relationship never matches yet, so it fails with `… for relationship of type PLAYED_IN`.

### Raw values and masked values

| Function | Applies the mask? |
|---|---|
| `at` | **yes**: returns `null` when the mask says the entity did not play |
| `played` | it *is* the mask |
| `series`, `range` | **no**: raw stored values, aligned with the mask, including the physical values at unplayed games |

- **Zero is an observation:** `points:[0], playedMask:[true]` makes `at(p,'points',0)` return `0`, not `null`.
- **When `at` returns null:** only when the entity did not play that game.

### `timeseries.at(entity, statistic, gameIndex) :: INTEGER | FLOAT`

```cypher
MATCH (p:Player {playerId:'P1'}) RETURN timeseries.at(p, 'points', 2)   // 31
```

- **Masked game:** returns `null` if the mask is false/0 at `gameIndex`, whatever value is physically stored there.
- **Return type:** an `INTEGER` for integral statistic arrays, or a `FLOAT` for `double[]`/`float[]`.
- **`float[]` values:** they are widened to double exactly, so `0.1f` reads as `0.10000000149011612`.

### `timeseries.played(entity, gameIndex) :: BOOLEAN`

Returns the mask value at `gameIndex`. An index outside the mask is an **error**, not `false`, because "did not play" and "no such game" are different conditions.

### `timeseries.series(entity, statistic) :: LIST<INTEGER> | LIST<FLOAT>`

Returns the whole raw stored vector, without applying the mask.

### `timeseries.range(entity, statistic, start, end) :: LIST<INTEGER> | LIST<FLOAT>`

Returns raw stored values in the **half-open** interval `[start, end)`, without applying the mask.

- **Example:** if `series = [10,20,30,40,50]`, then `range(…, 1, 4)` returns `[20,30,40]`.
- **Allowed bounds:** it requires `0 <= start <= end <= length`. `start == end` returns `[]`.
- **No clamping:** indices are never adjusted to fit.

### Return representation of `series` and `range`

- **What Cypher sees:** the stored primitive array is returned as is. Cypher sees `LIST<INTEGER>` for `long[] int[] short[]`, and `LIST<FLOAT>` for `double[] float[]`.
- **`byte[]`:** it is widened to integers, because Neo4j would otherwise expose it as `BYTES`.
- **What `SHOW FUNCTIONS` shows:** the declared return type is `ANY`, because a single Java return type cannot say "integer list or float list". The runtime value is always a list, as `valueType(...)` reports, for example `LIST<INTEGER NOT NULL> NOT NULL`.
- **Python driver:** it receives an ordinary Python `list`.
- **Embedded Java callers:** they receive the primitive array (`long[]`, `int[]`, `double[]`, …).

### Arguments and errors

- **Supported statistic arrays:** `long[] int[] short[] byte[] double[] float[]`. Cypher writes only `long[]` and `double[]`; the others come from the Java API.

**Argument errors** (`IllegalArgumentException`):

| Condition | Message |
|---|---|
| null entity | `Entity cannot be null` (so `OPTIONAL MATCH` nulls must be filtered first) |
| non-entity | `Expected a node or relationship but got String` |
| null or empty statistic | `Property name cannot be null or empty` |
| null index | `Game index cannot be null`, `Range start cannot be null`, … |
| statistic not in the schema (including the mask property) | `Unknown time-series property 'height' for schema 'Player'` |
| negative index | `Game index -1 must be non-negative`, `Range start -1 must be non-negative` |
| index too large | `Game index 7 is outside time-series length 4`, `Range end 100 is outside time-series length 10` |
| end < start | `Invalid range [4, 2): end is before start` |

**Corrupted data** (`IllegalStateException`, the message ends with `(entity <elementId>)`):

- **Mask problems:** a missing mask, a mask of unsupported type, or an invalid integer mask value at the index being read.
- **Statistic problems:** the requested statistic is missing, non-numeric, or a different length from the mask.

**Validation scope of a read:** only the mask and the requested statistic are checked, not every managed property. Use `timeseries.validate` for a full check.

## Aggregation functions

Every aggregation follows these rules:
- **Played games only:** it reads only indices where the mask is true/1. Masked physical values are never data.
- **Zero is valid:** zero is an ordinary observation.
- **Same resolution and checks as reads:** schema resolution, statistic checks and corruption errors are the same as for the read functions. An invalid integer mask value is reported when the scan reaches it.
- **Ranges:** ranges are **half-open `[start, end)`** with the same rules as `timeseries.range` (`0 <= start <= end <= length`, no clamping). `start == end` is an empty range.
- **Empty range vs. no played games:** both give the same result:

| Function | Integer series | Floating series | No observations |
|---|---|---|---|
| `count(entity, stat, start, end)` | INTEGER | INTEGER | `0` |
| `sum(entity, stat, start, end)` | INTEGER | FLOAT | `0` / `0.0` (typed zero) |
| `avg(entity, stat, start, end)` | FLOAT | FLOAT | `null` |
| `min(entity, stat, start, end)` | INTEGER | FLOAT | `null` |
| `max(entity, stat, start, end)` | INTEGER | FLOAT | `null` |
| `stddev(entity, stat, start, end)` | FLOAT | FLOAT | `null` (`0.0` for one observation) |
| `lastN(entity, stat, n)` | LIST<INTEGER> | LIST<FLOAT> | `[]` |
| `avgLastN(entity, stat, n)` | FLOAT | FLOAT | `null` |
| `sumLastN(entity, stat, n)` | INTEGER | FLOAT | `0` / `0.0` |

- **How types are checked:** the types in this table were checked with `valueType(...)` in Harness tests.
- **How `SHOW FUNCTIONS` shows them:**
  - `sum`, `min`, `max` and `sumLastN` are declared `INTEGER | FLOAT`.
  - `lastN` is declared `ANY`; its runtime value is always a list.
  - Integer series are `long[] int[] short[] byte[]`. Floating series are `double[] float[]`.

Example: `points = [0, 5, 0, 10]`, `playedMask = [1, 0, 1, 1]` gives `count = 3`, `sum = 10`, `avg = 10/3`, `min = 0`, `max = 10`.

### Numeric policy

| Input | How it is computed |
|---|---|
| Integer arrays | `count`, `sum`, `min` and `max` use exact `long` arithmetic. |
| Floating arrays | They use `double`. `float[]` elements are widened to double. |
| `avg`, `stddev` | Always computed in double. |

- **Integer overflow:** `sum` and `sumLastN` raise
  `Integer overflow summing 'points' (entity …); the result exceeds the 64-bit integer range` instead of wrapping.
- **No overflow in `avg`:** `avg` accumulates in double, so it never overflows.

### `timeseries.stddev`: population standard deviation

`stddev` is the **population** standard deviation σ = √( Σ(xᵢ − μ)² / n ), **not** the sample (n − 1) version.

- **Examples:** `[2,4,4,4,5,5,7,9]` gives `2.0`. One observation gives `0.0`, and none gives `null`.
- **Algorithm:** it uses Welford's one-pass algorithm, which is numerically stable. The test values near 1e9 are where `Σx²/n − μ²` would lose precision.
- **`avg`:** it is the Welford mean.

### `timeseries.lastN`, `avgLastN`, `sumLastN`

`n` counts **played games**, not global game indices.

- **Example:** with `points = [5,100,8,200,9]` and `playedMask = [1,0,1,0,1]`:
  - `lastN(p,'points',2)` returns `[8, 9]`;
  - `avgLastN(p,'points',2)` returns `8.5`;
  - `sumLastN(p,'points',2)` returns `17`.
- **Order:** `lastN` returns values **chronologically**, oldest first. It returns integers for integer series and floats for floating series.
- **`n = 0`:** returns `[]`, `null` and `0`/`0.0` respectively.
- **Fewer than `n` played games:** all played games are used. This is not an error.
- **Bad `n`:** negative `n` raises `n must be non-negative, got -1`, and null raises `n cannot be null`.
- **Cost:** the scan runs backwards from the newest game and stops after `n` played games, so it is proportional to the tail it covers. `avgLastN` and `sumLastN` aggregate in place without building a list. `lastN` builds only the selected values.

## Write procedures

All write procedures run in the caller's transaction and `YIELD elementId`.

- **Locking:** each one takes the entity's **write lock before reading** any managed array. Writes to the same entity serialize and never lose updates; writes to different entities proceed independently. See [architecture.md](architecture.md#transactions-and-locking).
- **All or nothing:** a procedure either applies every change it was asked for, or fails and changes nothing. Changes commit or roll back with the caller's transaction.
- **Schema resolution:** the same rules as the reads. A missing schema or an ambiguous one is an error.
- **No repairs:** writes never repair corrupted data. A length mismatch, a missing array or an invalid mask value fails the call; nothing is resized or created, except by `initialize`.
- **Cost:** a write copies the whole primitive array and replaces the property, so it is **O(number of games)** per written property even when only one element changes.

| Procedure | Statistics | Mask |
|---|---|---|
| `initialize` | creates all, `long[length]` zeros | creates `boolean[length]` false |
| `set` | one value | **unchanged** |
| `setPlayed` | unchanged | one value |
| `setGame` | supplied values | `true` at the index |
| `clearGame` | unchanged (physical values kept) | `false` at the index |

### `timeseries.initialize(entity, statistics, length) YIELD elementId`

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.initialize(p, ['points','assists','rebounds'], 100) YIELD elementId
RETURN elementId
```

- **`statistics` must match the schema exactly:** the same names in the same order, because schema order is the feature order. Reordered, missing or extra names are rejected.
- **What it creates:** every statistic as `long[length]` of `0`, and the mask as `boolean[length]` of `false`.
  - **Integer only:** schemas don't record per-statistic types yet, so `initialize` always creates integer series. A floating statistic such as `minutes` must currently be imported as a float list (for example `SET p.minutes = [0.0, …]`). Typed schemas are a possible later enhancement.
- **`length` is the number of games:** it must be `>= 0`. `0` creates real empty `long[]` and `boolean[]` arrays; a Cypher `[]` would be stored as `String[]`.
- **Uninitialized entities only:** if any managed statistic or the mask already exists, it fails with `Time-series property 'points' already exists on entity …`, and nothing is created.

### `timeseries.set(entity, statistic, gameIndex, value) YIELD elementId`

- **What it changes:** it replaces one statistic value. It does **not** change the mask, so writing a value to an unplayed game keeps it unplayed.
- **Coercion is strict, and the array's primitive type is always kept:**

| Stored array | Accepted value |
|---|---|
| `long[]` | any INTEGER |
| `int[] short[] byte[]` | INTEGER within the type's range, otherwise `value 3000000000 is outside the range of int[]` |
| integer arrays | **no FLOAT**, not even `31.0`: `FLOAT value 31.5 cannot be stored in integer array long[]` |
| `double[]` | finite FLOAT; INTEGER only if exactly representable (|v| ≤ 2⁵³ always is) |
| `float[]` | finite FLOAT, rounded to the nearest float (`0.1` stores `0.1f`); out-of-range values are rejected; INTEGER only if exactly representable |

- **Other values:** NaN, ±Infinity, strings, booleans and `null` are rejected.
- **Type is never widened:** a `long[]` never turns into a `double[]` because of one value.

### `timeseries.setPlayed(entity, gameIndex, played) YIELD elementId`

- **What it changes:** it sets one mask value and leaves the statistics alone. Setting the same value again is fine.
- **Mask representation is kept:** a `boolean[]` mask stays `boolean[]`. A legacy integer mask (`[1,0,1]`) stays an integer array of 0/1, so one call never silently changes its type. Only `initialize` creates the canonical `boolean[]`.
- **Invalid mask values:** if the mask contains any value other than 0/1, every mask-writing procedure fails, so corruption is never copied forward.

### `timeseries.setGame(entity, gameIndex, values) YIELD elementId`

This is the main ingestion and correction call.

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(p, 12, {points: 31, assists: 9, rebounds: 7}) YIELD elementId
RETURN elementId
```

- **What it changes:** it writes every supplied statistic at `gameIndex` (with the same coercion as `set`) and sets the mask to `true` there.
- **Partial maps are allowed:** statistics that are left out are untouched.
- **Corrections:** calling it again for the same game overwrites only the supplied values. `{points: 29}` corrects `points` and leaves the rest alone.
- **Errors, which change nothing:**
  - an empty map: `setGame requires at least one statistic` (the game is **not** marked played);
  - a `null` map;
  - an unknown statistic;
  - the mask property itself: `Mask property 'playedMask' cannot be set through setGame; …`;
  - a `null` value or a value of the wrong type;
  - a bad index;
  - any length mismatch.
- **Atomic:** every value is validated and every replacement array is built before anything is written, so one bad value means nothing changes.

### `timeseries.clearGame(entity, gameIndex) YIELD elementId`

- **What it changes:** it sets the mask to `false` at `gameIndex`. Statistic values are kept physically.
- **Afterwards:** `at` returns `null` there, and `series` and `range` still show the stored value. Clearing an already unplayed game is fine.

### Null arguments

| Argument | Error |
|---|---|
| entity | `Entity cannot be null` |
| statistic | `Property name cannot be null or empty` |
| game index | `Game index cannot be null` |
| value | `Value cannot be null` (or `Value for 'points' cannot be null` inside `setGame`) |
| statistics list | `Statistics list cannot be null` |
| values map | `Statistics map cannot be null` |
| length | `Length cannot be null` |
| played | `played cannot be null` |

## Global game coordinates

Position `i` of every time-series array means the `(:Game {gameId, gameIndex: i})`.

- **The index lives on Game nodes:** players never store a game-index array.
- **Unique and contiguous:** `gameId` (a string) and `gameIndex` (an integer) are each unique. Indices must be contiguous `0..G-1`, so `G = max(gameIndex) + 1`, or `0` with no games.

### `timeseries.game.setup() YIELD constraint`

Run once per database, by a user with schema privileges such as `architect` or `admin`. It is idempotent. It creates:

```
timeseries_game_id          (:Game) gameId UNIQUE
timeseries_game_index       (:Game) gameIndex UNIQUE
timeseries_game_index_lock  (:_TimeSeriesGameIndex) key UNIQUE
```

plus the singleton internal node `(:_TimeSeriesGameIndex {key:'global'})`, which is used only as a lock for index assignment.

- **Existing equivalent constraints are reused:** if a uniqueness or node-key constraint on the same label and property already exists under any name, it is reused and no duplicate is created.
- **Why setup is a separate step:** I first created these constraints lazily inside `register`. Under concurrent first-time registrations, that deadlocked on the `Game` label's schema lock, and Neo4j's deadlock detector caught it. One explicit setup is reliable, and it means `register` needs only write privileges.

### `timeseries.game.register(gameId) YIELD gameId, gameIndex`

```cypher
CALL timeseries.game.register('G005') YIELD gameIndex
```

- **New gameId:** creates `(:Game {gameId, gameIndex: max(gameIndex) + 1})`. The first game gets `0`.
- **Existing gameId:** returns its index and creates nothing.
- **Concurrency-safe:** the next index is computed under an exclusive lock on the singleton lock node, re-checking the gameId after the lock is taken. Concurrent registrations therefore serialize, and they never share or skip an index. Tested with 20 concurrent distinct ids, which got exactly `0..19`, and 20 concurrent copies of one id, which created one Game.
- **Requires setup:** without `timeseries.game.setup()` it fails with `Game index is not set up: …`.
- **Players are untouched:** registering a game does **not** resize any player arrays. It is O(G) in the number of games, never O(players).
- **Manually created Games:** they are allowed if they follow the rules, and the next registration continues after the highest index. Pre-existing Game nodes **without** a `gameIndex` are not indexed automatically: the plugin will not guess temporal order. Give them indices yourself, then check with `timeseries.game.validate()`.

### `timeseries.gameIndex(gameId) :: INTEGER`

Returns the index for a gameId, or `null` if no such Game exists. A null argument raises `Game id cannot be null`.

### `timeseries.gameId(gameIndex) :: STRING`

Returns the gameId at an index, or `null` if no Game has that index. A negative index or a null argument is an error.

### `timeseries.gameCount() :: INTEGER`

Returns `G`. It first validates the whole Game index in one pass over all Game nodes, and fails with `Game index is invalid: …` rather than returning a wrong length.

- **Cost:** it is O(G) per call. When processing many players, compute it once, for example `WITH timeseries.gameCount() AS g MATCH (p:Player) CALL timeseries.extend(p, g) …`.

### `timeseries.game.validate() YIELD valid, errors`

It reports:
- a Game missing `gameId` or `gameIndex`;
- a non-string `gameId`;
- a non-integer `gameIndex` (including `2.0`);
- a negative `gameIndex`;
- duplicate ids or indices, which matter if the constraints were dropped;
- the first gap, for example `gameIndex 3 is missing (1 missing in 0..4)`.

### `timeseries.initializeCurrent(entity, statistics) YIELD elementId`

This is `timeseries.initialize(entity, statistics, timeseries.gameCount())`. With zero games it creates real empty arrays.

### `timeseries.extend(entity, length) YIELD elementId`

Grows every managed statistic and the mask to `length`, under the entity write lock and all-or-nothing.

- **Existing values and array types are kept.**
- **New positions:** `0` for integer arrays, `0.0` for floating arrays, and `false` or `0` for the mask (the mask keeps its representation).
- **Same length:** it is a validated no-op.
- **Shorter length:** it is rejected (`Cannot shrink time series … extend never truncates`). A negative length is rejected too.
- **Corrupted data:** a length mismatch or a missing array fails the call, and nothing is grown.

### `timeseries.extendCurrent(entity) YIELD elementId`

This is `timeseries.extend(entity, timeseries.gameCount())`.

### Ingestion lifecycle

```cypher
CALL timeseries.game.setup();                                  // once, as an admin
CALL timeseries.game.register('G005') YIELD gameIndex;          // per new game → 4

// grow the players that need the new game (compute G once)
WITH timeseries.gameCount() AS g
MATCH (p:Player)-[:PLAYED_IN]->(:Game {gameId:'G005'})
CALL timeseries.extend(p, g) YIELD elementId
RETURN count(*);

MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(p, timeseries.gameIndex('G005'), {points:31, assists:9}) YIELD elementId
RETURN elementId;
```

- **Players are not grown automatically:** registering a Game never resizes Player arrays. Until a player is extended, the new index is out of range for that player.
- **Extend only what you need:** extend the players that need the new game. Extending every player on every game is only necessary if the application wants it.
- **Lengths may differ:** each read or write requires `index < that entity's own vector length`. During ingestion, players may temporarily have different lengths. How unequal lengths are handled by snapshot and window extraction will be defined in those steps.

## Extraction

Both extraction procedures stream one row per node carrying the label. They resolve the schema, the statistics and the game range once per call, never per node.

### `timeseries.snapshot(label, gameIndex, statistics) YIELD elementId, values, played`

This extracts one game's node-feature matrix `X_t [N, F]` and participation vector `M_t [N]`. It returns one row per node carrying `label`.

```cypher
CALL timeseries.snapshot('Player', timeseries.gameIndex('G003'), ['points','assists','rebounds'])
YIELD elementId, values, played
RETURN elementId, values, played;
```

A function call such as `timeseries.gameIndex('G003')` works directly as an argument; this is tested in Harness.

| Field | Meaning |
|---|---|
| `elementId :: STRING` | Row identity. Map `elementId → tensor row` on the client. |
| `values :: LIST<INTEGER \| FLOAT>` | Raw stored value of each requested statistic at `gameIndex`, **in the order requested**. |
| `played :: BOOLEAN` | The mask at `gameIndex`. |

- **The requested label picks the schema:** the label you pass determines the schema; other labels on the node play no role. With no schema registered for the label, it fails before scanning with `No time-series schema registered for label 'Team'`.
- **The request order is the feature order:** `['rebounds','points']` returns `[rebounds[t], points[t]]`, even if the schema order differs.
  - **Allowed statistics:** every name must be a registered statistic of that schema. The mask property is not a statistic.
  - **Rejected lists:** null, empty, null or empty names, and duplicates (`Duplicate statistic 'points' in request`).
- **Game index:** `gameIndex` must be an existing Game.
  - `timeseries.game.setup()` must have run.
  - The Game index must validate, because it reuses `timeseries.gameCount()`.
  - It requires `0 <= gameIndex < gameCount`, otherwise `Game index 2 does not exist: gameCount is 2 (valid indices 0..1)`.
  - Snapshots of future positions are not allowed.
- **Raw values plus a separate mask:** a row with `played = false` is still returned, with its **raw physical values**, for example `[999]`, not zeros or nulls.
  - **Why:** missingness is encoded once, in `played`, which keeps `X_t` aligned with the node set. The semantics match `series` and `range`.
  - **Zero:** zero with `played = true` is a real observation.
- **Mixed numeric types:** `values` contains INTEGERs for integer series and FLOATs for floating series. A `points`/`minutes` row is `[31, 34.5]`, with `valueType` `LIST<INTEGER NOT NULL | FLOAT NOT NULL>`. Nothing is coerced to double. Choosing a tensor dtype is the client's job.
- **Short vectors are strict:** if a node's vectors are not longer than `gameIndex`, the query fails with
  `Entity '<elementId>' has time-series length 1 but snapshot requires game index 1; extend it first (…)`.
  - **Never papered over:** the node is never padded, zero-filled, treated as unplayed, or skipped. "Not initialized" is never confused with "did not play".
  - **Fix:** run `timeseries.extend` / `extendCurrent` first.
- **Corrupted data fails the query:** for example a missing requested statistic, a requested statistic whose length differs from the mask, or an invalid mask value.
  - **Only requested statistics are read:** other statistics are never read, so their problems don't affect a snapshot.
  - **Streamed rows:** rows stream lazily, so a client may already have received rows for earlier nodes when a later corrupt node fails the query. The query and transaction still fail as a whole.
- **Row order is unspecified:** the plugin does not sort, because sorting would mean buffering. If you need a stable row order, establish it on the client, for example by sorting on `elementId`.
- **Read-only:** it is `Mode.READ`, takes no locks, and never repairs data.

#### Python (NumPy / PyTorch)

[`examples/python/snapshot.py`](../examples/python/snapshot.py):

```python
records, _, _ = driver.execute_query("""
    CALL timeseries.snapshot('Player', timeseries.gameIndex($gameId), $statistics)
    YIELD elementId, values, played
    RETURN elementId, values, played""", gameId="G003", statistics=["points", "assists", "rebounds"])
records = sorted(records, key=lambda r: r["elementId"])        # fix a row order
node_ids = [r["elementId"] for r in records]
X = np.asarray([r["values"] for r in records], dtype=np.float32).reshape(len(records), 3)   # [N, F]
mask = np.asarray([r["played"] for r in records], dtype=bool)                               # [N]

X_tensor = torch.tensor(X, dtype=torch.float32)
mask_tensor = torch.tensor(mask, dtype=torch.bool)
```

- **Tensor conversion is the client's job:** for example `float32` for mixed integer and float columns. The plugin has no NumPy or PyTorch dependency.
- **Tested:** the example runs in an opt-in test against a Harness Bolt endpoint, `mvn test -Dtest=PythonExamplesIT -Dpython.examples=true`. It printed `X shape (3, 3), mask shape (3,), played 2/3` and `torch X (3, 3) torch.float32, mask (3,) torch.bool`.

### `timeseries.window(label, start, end, statistics) YIELD elementId, values, mask`

This extracts games `[start, end)` for every node carrying `label`, one row per node. Client side, the rows stack into `X [N, T, F]` and `M [N, T]`, where `T = end − start` and `F = size(statistics)`.

```cypher
CALL timeseries.window('Player', 0, timeseries.gameCount(), ['points','assists','rebounds'])
YIELD elementId, values, mask
RETURN elementId, values, mask;
```

A function call such as `timeseries.gameCount()` works directly as an argument; this is tested in Harness.

| Field | Meaning |
|---|---|
| `elementId :: STRING` | Row identity. |
| `values :: LIST<INTEGER \| FLOAT>` | **Flat, game-major**, length `T × F`: `values[t*F + f]` = statistic `f` at game `start + t`. |
| `mask :: LIST<BOOLEAN>` | Length `T`: `mask[t]` = played at game `start + t`. Given once per game, not per statistic. |

**Layout example:** with `statistics = ['points','assists','rebounds']` and the range `[10, 12)`:

```
values = [points[10], assists[10], rebounds[10],  points[11], assists[11], rebounds[11]]
mask   = [played[10], played[11]]
```

In Python, `np.asarray(values).reshape(T, F)`. Nested lists are deliberately avoided.

- **Fixed shape for every row:** `size(values) = T × F` and `size(mask) = T`, always. Games are never dropped or compacted, and masked positions are never zeroed or nulled: `values` holds **raw** stored values, and `mask` says which are valid. Tested on every returned row.
- **Feature order:** within each game block, features follow the request order, for example `['assists','points']` gives `[a0, p0, a1, p1, …]`. Validation is the same as for `snapshot`: the requested label picks the schema, and duplicates, unknown names, the mask property, null and empty lists are rejected before scanning.
- **Range `[start, end)`:** it requires `0 <= start <= end <= gameCount`, with no clamping.
  - **Empty windows:** `start == end` is valid and gives `values = [], mask = []`. `[G, G)` is valid, but `[G+1, G+1)` fails with `Window end … exceeds gameCount …`.
  - **Game setup:** game setup must have run, and a gapped Game index fails before scanning.
- **Player length is strict:** every node's mask and requested statistics must have length `>= end`, otherwise the query fails with `Entity '<elementId>' has time-series length 2 but window requires end index 3; extend it first (…)`.
  - **Empty windows too:** this also applies to an empty window, so `[4,4)` requires length `>= 4`, consistent with `timeseries.range`.
  - **Never papered over:** nodes are never padded, skipped or truncated.
  - **Corruption:** corrupt nodes fail the query, possibly after earlier rows have already streamed, as with snapshot.
- **Mixed numeric types:** `points` (`long[]`) with `minutes` (`double[]`) gives `[20, 32.5, 18, 29.75]`, keeping INTEGER and FLOAT. Nothing is coerced to double.
- **Row order is unspecified:** sort on the client.
- **Read-only:** it is `Mode.READ`, takes no locks, and never repairs data.
- **Cost:** every requested statistic is loaded **in full** from Neo4j, so a narrow window does not proportionally reduce the property-loading cost. Only the selected `T × F` values are copied into the result.

#### Python: `[N, T, F]` and `[N, T]`

[`examples/python/window.py`](../examples/python/window.py):

```python
records, _, _ = driver.execute_query("""
    CALL timeseries.window('Player', $start, $end, $statistics)
    YIELD elementId, values, mask
    RETURN elementId, values, mask""", start=start, end=end, statistics=statistics)
records = sorted(records, key=lambda r: r["elementId"])         # plugin row order is unspecified
T, F = end - start, len(statistics)
node_ids = [r["elementId"] for r in records]
X = np.stack([np.asarray(r["values"], dtype=np.float32).reshape(T, F) for r in records])   # [N, T, F]
M = np.stack([np.asarray(r["mask"], dtype=bool) for r in records])                         # [N, T]

X_tensor = torch.tensor(X, dtype=torch.float32)
M_tensor = torch.tensor(M, dtype=torch.bool)
```

**Tested:** the opt-in `PythonExamplesIT` runs it against a Harness Bolt endpoint. It printed `X shape (3, 4, 3), M shape (3, 4), played 5/12` and `torch X (3, 4, 3) torch.float32, M (3, 4) torch.bool`.

## Schema procedures

### `timeseries.schema.create(label, maskProperty, statistics) YIELD label, maskProperty, statistics`

Registers the time-series schema for one node label.

```cypher
CALL timeseries.schema.create('Player', 'playedMask', ['points', 'assists', 'rebounds'])
```

- **Arguments:**
  - `label` and `maskProperty` must be non-empty strings.
  - `statistics` must be a non-empty list of unique, non-empty names.
  - `maskProperty` must not also appear in `statistics`.
- **Statistics order:** the order you give is kept. It is the feature order used by later extraction procedures.
- **Same schema again:** creating an identical schema (same mask and same ordered statistics) succeeds and creates nothing new.
- **Different schema:** a different schema for an existing label raises
  `A different time-series schema already exists for label 'Player': …`. Drop it first to change it.
- **Constraint:** the first call creates the constraint `timeseries_schema_label` (`:_TimeSeriesSchema(label)` unique), so duplicates are impossible.
- **Mode `SCHEMA`:** the caller needs schema privileges (for example the `architect` or `admin` role).
- **No data changes:** it never touches application data.

### `timeseries.schema.get(label = '') YIELD label, maskProperty, statistics`

- **With a label:** returns the label's schema, or **zero rows** if none is registered.
- **Without an argument (or with `''`):** lists every registered schema.

```cypher
CALL timeseries.schema.get('Player') YIELD label, maskProperty, statistics
CALL timeseries.schema.get() YIELD label
```

### `timeseries.schema.drop(label) YIELD label, dropped`

- **What it deletes:** only the `_TimeSeriesSchema` metadata node. Player nodes, statistic arrays and masks are untouched.
- **Idempotent:** it returns `dropped = false` if there was no schema.

## Validation procedures

Validation is diagnostic. Invalid data produces `valid = false` and a list of every error found, not an exception.

Exceptions are raised only for:
- invalid arguments;
- corrupted metadata (`Corrupted time-series schema metadata node …`);
- internal failures.

### `timeseries.validate(node) YIELD valid, errors`

```cypher
MATCH (p:Player {playerId: 'P1'})
CALL timeseries.validate(p) YIELD valid, errors
RETURN valid, errors
```

The schema is chosen from the node's labels:

- **Exactly one label has a schema:** that schema is used. Other labels are ignored.
- **No label has a schema:** returns `valid = false` with `["No time-series schema registered for entity with labels [Person]"]`.
- **Several labels have schemas:** returns `valid = false` with `["Entity matches multiple time-series schemas: Athlete, Player"]`.

Data checks (full error texts in [architecture.md](architecture.md#validation)):

- **Mask property present:** the mask must exist.
- **Mask type:** it must be `boolean[]`, or an integer array whose values are only 0 and 1. Floating-point arrays and scalars are rejected. For an invalid value, the first offending index is reported.
- **Statistics present and numeric:** every statistic must exist and be a numeric primitive array (`long[] int[] short[] byte[] double[] float[]`). Types may differ between statistics.
- **Lengths:** every statistic must have the same length as the mask.
- **Zero values:** zeros are ordinary values. `points:[0], playedMask:[true]` is valid.

### `timeseries.validateLabel(label) YIELD elementId, valid, errors`

Streams one row per node carrying `label`, applying exactly the same rules as `timeseries.validate`.

```cypher
CALL timeseries.validateLabel('Player') YIELD elementId, valid, errors
WHERE NOT valid
RETURN elementId, errors
```

- **Schema required:** raises an error if the label has no registered schema.
- **Streaming:** rows are streamed lazily from the label scan, so the label is not loaded into memory.
