# Neo4j Time-Series

A community Neo4j plugin for storing and querying **game-indexed time-series properties directly on graph entities**.
It is not an official Neo4j product.

The plugin is designed for datasets where a graph entity has attributes that change over a common sequence of events.

For example, a basketball player may have one value per game for:

- points
- assists
- rebounds
- minutes
- steals
- blocks

Instead of creating one observation node per player/game/statistic, the plugin stores each statistic as a native Neo4j array property.

```text
(:Player {
    playerId: "P1",

    points:     [22, 31, 18, 25],
    assists:    [5,  9,  4,  7],
    rebounds:   [8,  7, 11,  6],

    playedMask: [true, true, true, true]
})
```

All arrays use a shared global game index.

```text
index 0 -> G001
index 1 -> G002
index 2 -> G003
index 3 -> G004
```

Therefore:

```text
points[2] = 18
```

means that the player scored 18 points in game `G003`.

Full reference: [docs/api.md](docs/api.md). Design notes: [docs/architecture.md](docs/architecture.md).

---

# Status

Current implementation includes:

- time-series schema management
- validation
- point reads
- range reads
- aggregations
- last-N played-game aggregations
- writes and corrections
- safe concurrent writes
- global game indexing
- player-vector extension
- ML/GNN snapshot extraction (one game)
- ML/GNN window extraction (a range of games)

Current test status:

```text
132 tests passing
BUILD SUCCESS
```

Tested and supported target:

```text
Neo4j 5.26.33
```

No other Neo4j version is claimed yet.

Build/test environment:

```text
JDK 21
```

The project compiles for Java 17.

---

# Why this plugin?

Neo4j properties can already contain arrays, but working with aligned temporal arrays directly from Cypher becomes cumbersome.

This plugin provides operations such as:

```cypher
RETURN timeseries.at(p, 'points', 12)
```

```cypher
RETURN timeseries.avgLastN(p, 'points', 5)
```

```cypher
CALL timeseries.setGame(
    p,
    12,
    {
        points: 31,
        assists: 9,
        rebounds: 7
    }
)
```

```cypher
CALL timeseries.snapshot(
    'Player',
    12,
    ['points', 'assists', 'rebounds']
)
```

and:

```cypher
CALL timeseries.window(
    'Player',
    0,
    12,
    ['points', 'assists', 'rebounds']
)
```

The goal is to keep temporal features directly attached to graph entities while still providing a convenient API.

---

# Data model

## Players

A managed entity contains one array per statistic.

Example:

```cypher
CREATE (:Player {
    playerId: 'P1',

    points:     [22, 0, 31, 18],
    assists:    [5,  0, 9,  4],
    rebounds:   [8,  0, 7, 11],

    playedMask: [true, false, true, true]
});
```

All statistic arrays must have the same length as `playedMask`.

The mask may be a boolean array or an integer array containing only `0` and `1`.

---

## Missing values

Missingness is represented exclusively by the mask.

For example:

```text
points     = [22, 0, 31]
playedMask = [true, false, true]
```

At index `1`, the player did not play.

A zero remains a valid statistic:

```text
points[1] = 0
playedMask[1] = true
```

means that the player played and scored zero points.

The mask is authoritative.

---

# Global Game Index

Games are represented as normal Neo4j nodes:

```text
(:Game {
    gameId: "G001",
    gameIndex: 0
})
```

The plugin maintains a global dense index:

```text
0, 1, 2, ..., G-1
```

Player arrays do not store game IDs.

Array position `i` corresponds to the `Game` whose:

```text
gameIndex = i
```

---

# Installation

## 1. Build

The project targets Neo4j `5.26.33`.

Neo4j 5.26 does not run on JDK 25. On macOS, if multiple JDK versions are installed:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
```

Then build:

```bash
mvn clean package
```

The plugin JAR is created at:

```text
target/neo4j-timeseries-0.1.0-SNAPSHOT.jar
```

---

## 2. Install into Neo4j

Copy the JAR into Neo4j's plugin directory:

```text
$NEO4J_HOME/plugins/
```

For example:

```bash
cp target/neo4j-timeseries-0.1.0-SNAPSHOT.jar \
   $NEO4J_HOME/plugins/
```

Restart Neo4j.

---

## 3. Procedure permissions

The plugin only uses Neo4j's public procedure API, so it does not need `dbms.security.procedures.unrestricted`.

If your `neo4j.conf` restricts allowed procedures, allow:

```text
timeseries.*
```

For example:

```properties
dbms.security.procedures.allowlist=timeseries.*
```

`timeseries.game.setup()` and `timeseries.schema.create(...)` perform schema operations and therefore require schema privileges.

Ordinary ingestion procedures such as:

```text
timeseries.game.register
timeseries.setGame
timeseries.extendCurrent
```

do not require schema privileges beyond normal data-write permissions.

---

# Verify installation

Check the functions:

```cypher
SHOW FUNCTIONS
YIELD name
WHERE name STARTS WITH 'timeseries.'
RETURN name
ORDER BY name;
```

Check the procedures:

```cypher
SHOW PROCEDURES
YIELD name
WHERE name STARTS WITH 'timeseries.'
RETURN name
ORDER BY name;
```

You can also verify the plugin version:

```cypher
RETURN timeseries.version();
```

---

# A note on `CALL` syntax

A procedure called on its own needs nothing extra:

```cypher
CALL timeseries.game.register('G001');
```

A procedure called inside a larger query (for example after `MATCH`) must name its output with `YIELD` and the query must end with `RETURN`:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.clearGame(p, 4)
YIELD elementId
RETURN elementId;
```

Neo4j rejects both `MATCH ... CALL proc(p)` without `YIELD` and `MATCH ... CALL proc(p) YIELD x` without `RETURN`.

---

# Initial setup

There are two pieces of setup:

1. configure the global Game index;
2. create a time-series schema for your entity type.

---

# 1. Set up the Game index

Run once:

```cypher
CALL timeseries.game.setup();
```

This creates:

- a uniqueness constraint for `Game.gameId`
- a uniqueness constraint for `Game.gameIndex`
- an internal lock node used for concurrent index assignment

The procedure is safe to call repeatedly.

This operation requires Neo4j schema privileges.

After setup, ordinary game registration does not require schema privileges.

---

# 2. Create a time-series schema

Register the properties managed by the plugin:

```cypher
CALL timeseries.schema.create(
    'Player',
    'playedMask',
    ['points', 'assists', 'rebounds']
);
```

The first call creates a uniqueness constraint for the schema metadata, so it requires schema privileges.

The order of statistics is preserved.

This order can later be used as a canonical feature ordering.

Retrieve the schema:

```cypher
CALL timeseries.schema.get('Player');
```

List all schemas:

```cypher
CALL timeseries.schema.get();
```

Drop a schema:

```cypher
CALL timeseries.schema.drop('Player');
```

Dropping the schema does **not** delete Player nodes or their properties.

---

# Register games

Register a new game:

```cypher
CALL timeseries.game.register('G001')
YIELD gameId, gameIndex
RETURN gameId, gameIndex;
```

The first game receives:

```text
gameIndex = 0
```

The next one receives:

```text
gameIndex = 1
```

and so on.

Registration is idempotent.

Calling:

```cypher
CALL timeseries.game.register('G001');
```

again returns the existing index rather than creating another Game.

---

# Look up games

Game ID to index:

```cypher
RETURN timeseries.gameIndex('G003');
```

Example result:

```text
2
```

Index to game ID:

```cypher
RETURN timeseries.gameId(2);
```

Example result:

```text
G003
```

Get the number of registered games:

```cypher
RETURN timeseries.gameCount();
```

---

# Validate the Game index

Run:

```cypher
CALL timeseries.game.validate()
YIELD valid, errors
RETURN valid, errors;
```

The global Game index must be dense:

```text
0, 1, 2, ..., G-1
```

A sequence such as:

```text
0, 1, 2, 4
```

is invalid.

---

# Initializing a Player

Suppose four games are already registered.

Create a player:

```cypher
CREATE (:Player {
    playerId: 'P1',
    name: 'Alice'
});
```

Initialize the time series to the current global number of games:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.initializeCurrent(
    p,
    ['points', 'assists', 'rebounds']
)
YIELD elementId
RETURN elementId;
```

This creates arrays like:

```text
points      = [0, 0, 0, 0]
assists     = [0, 0, 0, 0]
rebounds    = [0, 0, 0, 0]
playedMask  = [false, false, false, false]
```

`initializeCurrent` creates statistic arrays as integer arrays.

---

## Explicit-length initialization

You can also specify the length directly:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.initialize(
    p,
    ['points', 'assists', 'rebounds'],
    100
)
YIELD elementId
RETURN elementId;
```

Initialization refuses to overwrite existing managed time-series properties.

---

# Adding a new game

When another game arrives:

```cypher
CALL timeseries.game.register('G005')
YIELD gameId, gameIndex
RETURN gameId, gameIndex;
```

Suppose:

```text
gameIndex = 4
```

Registering a game does **not** resize every Player.

This is intentional: otherwise adding one Game could require rewriting the entire Player population.

---

# Extend Player time series

Extend one player to the current game count:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.extendCurrent(p)
YIELD elementId
RETURN elementId;
```

For example:

Before:

```text
points     = [22, 31, 18, 25]
playedMask = [true, true, true, true]
```

After registering a fifth game and calling `extendCurrent`:

```text
points     = [22, 31, 18, 25, 0]
playedMask = [true, true, true, true, false]
```

Existing values are preserved.

---

## Extend to an explicit length

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.extend(p, 10)
YIELD elementId
RETURN elementId;
```

`extend` can only grow arrays.

It never truncates data.

---

# Write statistics for a game

The primary write API is:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    4,
    {
        points: 29,
        assists: 8,
        rebounds: 11
    }
)
YIELD elementId
RETURN elementId;
```

This:

- updates all supplied statistic values;
- sets `playedMask[4] = true`;
- applies all changes atomically.

If any supplied value is invalid, nothing is changed.

---

# Partial game updates

You do not need to provide every registered statistic.

For example:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    4,
    {
        points: 29,
        assists: 8
    }
)
YIELD elementId
RETURN elementId;
```

Only those two statistics are updated.

Other statistic arrays remain unchanged.

---

# Correct a game

Calling `setGame` again for the same player/game overwrites the supplied values.

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    4,
    {
        points: 27
    }
)
YIELD elementId
RETURN elementId;
```

The previous points value is replaced.

---

# Set one statistic directly

You can update one value without changing the participation mask:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.set(
    p,
    'points',
    4,
    27
)
YIELD elementId
RETURN elementId;
```

Important:

```text
timeseries.set(...)
```

does **not** mark the game as played.

Use `setGame` for normal ingestion.

---

# Mark played / not played

Set the mask directly:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setPlayed(
    p,
    4,
    true
)
YIELD elementId
RETURN elementId;
```

Clear a game:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.clearGame(
    p,
    4
)
YIELD elementId
RETURN elementId;
```

`clearGame` changes only the mask.

It does not erase stored statistic values.

---

# Recommended ingestion workflow

For a newly arriving game:

```text
1. Register the game
2. Extend the relevant players
3. Write their statistics
```

Example:

```cypher
CALL timeseries.game.register('G005')
YIELD gameIndex
RETURN gameIndex;
```

Then:

```cypher
MATCH (p:Player)
CALL timeseries.extendCurrent(p)
YIELD elementId
RETURN count(*);
```

Then write participating players:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    4,
    {
        points: 29,
        assists: 8,
        rebounds: 11
    }
)
YIELD elementId
RETURN elementId;
```

Players that did not play simply remain:

```text
playedMask[4] = false
```

---

# Important note about extending many players

`timeseries.gameCount()` validates the Game index.

If extending many players, compute it once:

```cypher
WITH timeseries.gameCount() AS g
MATCH (p:Player)
CALL timeseries.extend(p, g)
YIELD elementId
RETURN count(*);
```

Prefer this over:

```cypher
MATCH (p:Player)
CALL timeseries.extendCurrent(p)
...
```

for very large populations, because `extendCurrent` computes the current game count for each invocation.

---

# Reading values

## Read one statistic

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.at(
    p,
    'points',
    2
) AS points;
```

If the player played:

```text
31
```

If the player did not play:

```text
null
```

---

# Check participation

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.played(p, 2);
```

Returns:

```text
true
```

or:

```text
false
```

---

# Read the raw series

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.series(
    p,
    'points'
);
```

The raw array is returned.

The mask is **not** applied.

For example:

```text
points     = [22, 999, 31]
playedMask = [true, false, true]
```

returns:

```text
[22, 999, 31]
```

The physical `999` remains present even though that game is marked as not played.

---

# Read a range

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.range(
    p,
    'points',
    10,
    20
);
```

Ranges are half-open:

```text
[10, 20)
```

Meaning index `10` is included and `20` is excluded.

---

# Aggregations

All aggregations ignore games where the mask is false.

---

## Count

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.count(
    p,
    'points',
    0,
    20
);
```

---

## Sum

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.sum(
    p,
    'points',
    0,
    20
);
```

---

## Average

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.avg(
    p,
    'points',
    0,
    20
);
```

---

## Minimum / maximum

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN
    timeseries.min(p,'points',0,20),
    timeseries.max(p,'points',0,20);
```

---

## Standard deviation

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.stddev(
    p,
    'points',
    0,
    20
);
```

The plugin uses **population standard deviation**.

---

# Last N played games

`lastN` counts games actually played, not the last N global game indices.

Example:

```text
points     = [5, 0, 8, 0, 9]
playedMask = [true, false, true, false, true]
```

Then:

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.lastN(
    p,
    'points',
    2
);
```

returns:

```text
[8, 9]
```

---

## Average over last N played games

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.avgLastN(
    p,
    'points',
    5
);
```

---

## Sum over last N played games

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.sumLastN(
    p,
    'assists',
    5
);
```

---

# Example graph query

Time-series functions can be mixed with normal graph traversal.

```cypher
MATCH (p:Player)-[:PLAYS_FOR]->(t:Team)
WHERE timeseries.avgLastN(
    p,
    'points',
    5
) > 20
RETURN p, t;
```

---

# Validate a Player

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.validate(p)
YIELD valid, errors
RETURN valid, errors;
```

Example result:

```text
valid = true
errors = []
```

Validation checks include:

- registered schema
- mask existence
- statistic existence
- supported array types
- array lengths
- mask validity

---

# Validate every Player

```cypher
CALL timeseries.validateLabel('Player')
YIELD elementId, valid, errors
RETURN elementId, valid, errors;
```

This streams results rather than loading the entire Player population first.

---

# ML / GNN snapshot extraction

The plugin can extract all Player features for one game.

Example:

```cypher
CALL timeseries.snapshot(
    'Player',
    2,
    ['points', 'assists', 'rebounds']
)
YIELD elementId, values, played
RETURN elementId, values, played;
```

Example rows:

```text
elementId | values       | played
----------------------------------
...       | [31, 9, 7]   | true
...       | [18, 3, 10]  | true
...       | [0, 0, 0]    | false
```

The feature order matches the requested order exactly.

Row order is unspecified: key rows by `elementId`.

---

## Use a Game ID

You can combine it directly with `timeseries.gameIndex`:

```cypher
CALL timeseries.snapshot(
    'Player',
    timeseries.gameIndex('G003'),
    ['points', 'assists', 'rebounds']
)
YIELD elementId, values, played
RETURN elementId, values, played;
```

---

# Snapshot semantics

Snapshot returns one row per Player.

Conceptually:

```text
X_t.shape = [N, F]
mask.shape = [N]
```

where:

```text
N = number of players
F = number of requested statistics
```

The values are raw physical values.

If:

```text
points[2] = 999
playedMask[2] = false
```

snapshot returns:

```text
values = [999, ...]
played = false
```

The mask remains the only missing-data indicator.

Players whose arrays are too short for the requested game fail the query rather than being silently padded. Extend them first.

---

# ML / GNN window extraction

The plugin can extract a range of games for every Player, for temporal models.

Example:

```cypher
CALL timeseries.window(
    'Player',
    0,
    timeseries.gameCount(),
    ['points', 'assists', 'rebounds']
)
YIELD elementId, values, mask
RETURN elementId, values, mask;
```

---

# Window semantics

The range is half-open:

```text
[start, end)
T = end - start
```

with:

```text
0 <= start <= end <= gameCount
```

The range is never clamped: an out-of-range window fails the query.

Each row contains:

```text
values: length T × F, flat and game-major
mask:   length T
```

Game-major means:

```text
values[t*F + f] = statistic f at game start + t
```

For example, with `['points', 'assists']` over three games:

```text
values = [10, 1,  20, 2,  30, 3]
          game 0  game 1  game 2
```

Within each game, features follow the requested order. For `['points', 'assists', 'rebounds']`:

```text
[
    points[t0], assists[t0], rebounds[t0],
    points[t1], assists[t1], rebounds[t1],
    points[t2], assists[t2], rebounds[t2],
    ...
]
```

so each Player's row reshapes directly into its temporal feature matrix:

```python
X_player = np.asarray(record["values"], dtype=np.float32).reshape(T, F)
mask = np.asarray(record["mask"], dtype=bool)
```

Raw values stay present when a Player did not take part. If `points[t] = 999` and `playedMask[t] = false`, the window still returns `999`, with `mask[t] = false` marking it as not a valid observation.

Like snapshot:

- values are raw; masked games stay in place and are never dropped;
- the mask is the only missing-data indicator;
- integer and floating-point statistics can be mixed, and each value keeps its own type;
- players shorter than `end` fail the query;
- row order is unspecified.

An empty window such as `[2, 2)` returns `values = []` and `mask = []`.

Conceptually, across all players:

```text
X.shape    = [N, T, F]
mask.shape = [N, T]
```

---

# Python / NumPy

Examples are provided in:

```text
examples/python/snapshot.py
examples/python/window.py
```

Typical snapshot usage:

```python
records = session.run(
    """
    CALL timeseries.snapshot(
        'Player',
        $gameIndex,
        $statistics
    )
    YIELD elementId, values, played
    RETURN elementId, values, played
    """,
    gameIndex=2,
    statistics=["points", "assists", "rebounds"],
)
```

Build arrays:

```python
rows = list(records)

rows.sort(key=lambda r: r["elementId"])

node_ids = [r["elementId"] for r in rows]

X = np.asarray(
    [r["values"] for r in rows],
    dtype=np.float32,
)

mask = np.asarray(
    [r["played"] for r in rows],
    dtype=bool,
)
```

Shapes:

```text
X.shape    = [N, F]
mask.shape = [N]
```

For a window, reshape each row's flat `values` to `(T, F)` before stacking:

```python
T, F = end - start, len(statistics)

X = np.stack([
    np.asarray(r["values"], dtype=np.float32).reshape(T, F)
    for r in rows
])

M = np.asarray(
    [r["mask"] for r in rows],
    dtype=bool,
)
```

Shapes:

```text
X.shape = [N, T, F]
M.shape = [N, T]
```

---

# PyTorch

The arrays can be converted directly:

```python
X_tensor = torch.tensor(
    X,
    dtype=torch.float32,
)

mask_tensor = torch.tensor(
    mask,
    dtype=torch.bool,
)
```

The Neo4j plugin itself has no NumPy or PyTorch dependency.

---

# Concurrency

All Player write procedures acquire a Neo4j write lock on the entity before reading and modifying its arrays.

Therefore:

```text
same player -> writes serialize
different players -> writes can proceed independently
```

This prevents lost updates such as:

```text
transaction A -> points[50]
transaction B -> points[51]
```

both reading the same old array and overwriting one another.

The concurrency implementation has been tested with:

- same player / different game indices
- same player / same game index
- different players
- 8 threads writing 200 total updates

Concurrent game registration is also safe: each new game receives a distinct, contiguous index.

---

# Atomicity

Writes are transactional.

For example:

```cypher
CALL timeseries.setGame(
    p,
    12,
    {
        points: 20,
        assists: 'invalid'
    }
)
```

does not leave:

```text
points changed
assists unchanged
```

The entire operation fails and the entity remains unchanged.

---

# Supported numeric arrays

The implementation can read:

```text
byte[]
short[]
int[]
long[]
float[]
double[]
```

Normal Cypher input generally produces:

```text
integer list -> long[]
floating list -> double[]
boolean list -> boolean[]
```

Mixed integer/floating Cypher lists become floating-point arrays.

---

# Numeric writes

The plugin preserves the existing primitive type.

For example:

```text
long[] remains long[]
double[] remains double[]
float[] remains float[]
```

No automatic widening occurs because of one write.

Integer arrays reject fractional values.

NaN and infinity are rejected by write procedures.

---

# Current limitations

## Array rewrite cost

Neo4j property arrays are not updated in place.

Changing one value requires:

```text
read whole array
copy whole array
replace property
```

Therefore an individual update is proportional to the array length.

This will be measured in the performance-validation stage.

---

## Whole-array reads

Even:

```cypher
timeseries.at(p,'points',10)
```

causes Neo4j to load the full `points` property array.

Similarly, snapshot and window load every requested statistic array in full for each Player, however narrow the requested range.

---

## Player lengths can differ

Registering a Game does not automatically resize every Player.

Players must be extended using:

```text
timeseries.extend
```

or:

```text
timeseries.extendCurrent
```

before accessing newly created game positions.

Snapshot and window fail rather than silently padding short Players.

---

## `initialize` creates integer statistics

Schemas currently contain statistic names, not statistic types.

Therefore:

```text
timeseries.initialize
timeseries.initializeCurrent
```

create statistic arrays as:

```text
long[]
```

Floating-point statistics can still exist if imported or created as floating-point arrays.

Typed schemas may be added in a future version.

---

## Game index validation

`timeseries.gameCount()` validates the global Game index and therefore currently costs O(number of games).

When processing many Players, calculate it once and reuse it.

---

## No automatic Game indexing for existing nodes

Existing:

```text
(:Game {gameId:'G001'})
```

nodes without a `gameIndex` are not automatically assigned one.

The plugin does not guess temporal order.

Use:

```cypher
CALL timeseries.game.validate();
```

to detect invalid Game metadata.

---

# Development

Run the test suite with JDK 21:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn test
```

Package:

```bash
mvn package
```

Current result:

```text
Tests run: 132
Failures: 0
Errors: 0
BUILD SUCCESS
```

---

# Optional Python integration test

The Python snapshot and window examples have an opt-in integration test.

It is skipped during normal builds because it requires:

```text
python3
neo4j Python package
numpy
```

PyTorch is optional; the examples skip the tensor conversion if it is not installed.

Run it explicitly:

```bash
mvn test -Dtest=PythonExamplesIT -Dpython.examples=true
```

---

# Example end-to-end workflow

## Setup

```cypher
CALL timeseries.game.setup();

CALL timeseries.schema.create(
    'Player',
    'playedMask',
    ['points','assists','rebounds']
);
```

## Add games

```cypher
CALL timeseries.game.register('G001');
CALL timeseries.game.register('G002');
CALL timeseries.game.register('G003');
```

## Create Player

```cypher
CREATE (:Player {
    playerId:'P1',
    name:'Alice'
});
```

## Initialize

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.initializeCurrent(
    p,
    ['points','assists','rebounds']
)
YIELD elementId
RETURN elementId;
```

## Add statistics

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    0,
    {
        points:22,
        assists:5,
        rebounds:8
    }
)
YIELD elementId
RETURN elementId;
```

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    1,
    {
        points:31,
        assists:9,
        rebounds:7
    }
)
YIELD elementId
RETURN elementId;
```

## Query

```cypher
MATCH (p:Player {playerId:'P1'})
RETURN timeseries.avgLastN(
    p,
    'points',
    2
) AS avgPoints;
```

Result:

```text
26.5
```

## Add another game later

```cypher
CALL timeseries.game.register('G004')
YIELD gameIndex
RETURN gameIndex;
```

Extend the Player:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.extendCurrent(p)
YIELD elementId
RETURN elementId;
```

Add statistics:

```cypher
MATCH (p:Player {playerId:'P1'})
CALL timeseries.setGame(
    p,
    3,
    {
        points:27,
        assists:6,
        rebounds:10
    }
)
YIELD elementId
RETURN elementId;
```

The Player's time series now contains the new game.

---

# Design principle

The core representation is intentionally simple:

```text
graph topology
+
aligned native property arrays
+
global application-time index
+
explicit validity mask
```

For ML applications this corresponds naturally to:

```text
G
X_V(t)
```

or, across a sequence of games:

```text
X ∈ R^(N × T × F)
```

while keeping graph topology and temporal features inside Neo4j.

---

# License

Licensed under the [Apache License, Version 2.0](LICENSE).
