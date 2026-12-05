# Translation and rotation tasks

A craft moves by running a **translation task** and rotates by running a **rotation task**. The craft itself decides
which task is used, so special kinds of crafts (sinking crafts, cruise-on-pilot crafts) can bring their own derived
task instead of adding special cases to the base task.

> This is the legacy async API (`AbstractAsyncTask`). `Craft#createTranslationTask` and `Craft#createRotationTask` are
> `@Deprecated(forRemoval = true)` and will be replaced when the movement is moved to the modern processing API.

* Package: `net.countercraft.movecraft.async.translation` and `net.countercraft.movecraft.async.rotation` (module `Windfarer`)
* Entry point: `Craft#createTranslationTask`, `Craft#createRotationTask` (declared in `api`, implemented in `BaseCraft`)
* Related: [Craft states](craft-state.md), the states a movement holds while it runs

## Which craft uses which task

| Craft class | Translation task | Rotation task |
|---|---|---|
| `BaseCraft` and every subclass that does not override it (`PlayerCraftImpl`, `PilotedCraftImpl`, `SubCraftImpl`, `NullCraft`) | `TranslationTask` | `RotationTask` |
| `CruiseOnPilotCraft`, `CruiseOnPilotSubCraft` | `CruiseOnPilotTranslationTask` | `RotationTask` |
| `SinkingCraftImpl` of a type with `CRUISE_ON_PILOT` | `CruiseOnPilotSinkingTranslationTask` | `SinkingRotationTask` |
| `SinkingCraftImpl`, `USE_ALTERNATIVE_SINKING_PROCESS` off | `SinkingTranslationTask` | `SinkingRotationTask` |
| `SinkingCraftImpl`, `USE_ALTERNATIVE_SINKING_PROCESS` on ("pretty sinking") | `PrettySinkingTranslationTask` | `SinkingRotationTask` |

`BaseCraft#translate` and `BaseCraft#rotate` submit the task through `AsyncManager#submitTask(Supplier, Craft)`. The
supplier calls the factory method **after** the craft's states were reserved, so the task always starts from the
current hitbox.

The task is a calculation only: it works on snapshots (`oldHitBox`), produces `newHitBox`, a fluid list and a list of
`updates`. `AsyncManager#processTranslation` applies the result on the main thread:

* **Task failed:** nothing is applied, the craft keeps its hitbox, all `updates` are dropped. The next movement
  starts from scratch.
* **Task failed with a collision explosion:** hitbox and updates are applied and the craft is released.
* **Otherwise:** hitbox and fluids are set, then the `updates` are sent to the map updater in the order they were
  added (`updates` is an insertion ordered set).

## Flow of `TranslationTask#execute`

The base task does not know any concrete kind of craft. Everything craft specific is an overridable `protected` method,
shown in **bold**.

1. Refresh the snapshots from the craft. Stop if the hitbox is empty.
2. **`beforeMovement()`**: Hook before anything else. Returning `false` ends the task without moving the craft.
   `stayInPlace()` makes the current shape the result of the task.
3. Disabled craft: fails unless **`canMoveWhileDisabled()`**.
4. `CraftPreTranslateEvent`, nether portals, chunk loading.
5. Craft too high; gravity via **`isGravityEnabled()`**; height limits, where reaching the minimum height fails the
   movement if **`isMinHeightLimitFatal()`** (and gravity is not used).
6. Fuel via `checkFuel()`, skipped if **`requiresFuel()`** is false.
7. Check every block of the craft at its destination: **`isObstructedBy(block, id)`** decides what obstructs,
   harvesting only if **`isHarvestingAllowed()`**, and an obstruction fails the movement if **`failsOnObstruction()`**.
   Otherwise the destination is collected as a collision.
8. Fluids, forbidden hover blocks, `CraftTranslateEvent`.
9. **`processCollisions(collisionBox)`**: default is the collision explosion. If it failed the task, it ends here.
10. Update the craft origin, **`onCollisionsProcessed(collisionBox)`**, `CraftCollisionEvent`.
11. Add the `CraftTranslateCommand`, then **`onMovementCalculated()`** (updates added there run after the movement).
12. Move entities if **`shouldMoveEntities()`**, otherwise **`onEntityMovementSkipped()`** (default: release task).
    Finally collect harvested items.

## The differences

| | `TranslationTask` | `SinkingTranslationTask` | `PrettySinkingTranslationTask` | `CruiseOnPilotTranslationTask` |
|---|---|---|---|---|
| Moves while disabled | no | yes | yes | no |
| Needs fuel | per craft type | never | never | per craft type |
| Gravity | per craft type | never | never | per craft type |
| Minimum height | fails (gravity: `dy = 0`) | `dy = 0` (if gravity is configured), never fails | like sinking | like default |
| Obstructed by | everything except air and passthrough blocks | everything except fall through blocks | like sinking | like default |
| Harvesting | yes | no | no | yes |
| On obstruction | fails (unless collision explosion) | never fails, collects collisions | like sinking | like default |
| Collisions | collision explosion | colliding columns collapse (`collapsedHitBox`), optional crash explosions | like sinking | default, afterwards self destruct |
| After collisions | nothing | nothing | nothing | release craft, restore phase blocks, empty hitbox |
| Entities | moves them, otherwise release task | moves them unless `ONLY_MOVE_PLAYERS`, never a release task | like sinking | moves them, never a release task |
| Gentle sinking | n/a | optional | optional | n/a |

### `SinkingTranslationTask`

* **Bottom layer** (`beforeMovement`): When the craft reaches the bottom of the world, its lowest layer falls out of the
  world. Blocks become falling blocks with the chance `FALL_OUT_OF_WORLD_BLOCK_CHANCE` (`FallingBlockUpdateCommand`).
  The layer is removed by a `RemoveBlocksUpdateCommand`, which replaces the blocks by air and adjusts the hitbox of the
  craft. The craft moves in the same tick: the update runs before the movement, and as the world still contains the
  blocks while the movement is calculated, the task remembers the removed locations and does not let them obstruct
  the craft (`isObstructedBy`). The command is told how far the craft moved (`setDisplacement`), because the hitbox
  already is the one after the movement when it runs. If nothing is left, the sinking process releases the empty craft.
* **Gentle sinking** (`processCollisions`): With `GENTLE_SINKING` (`sinking/gentle`) the craft stops sinking as soon as
  any part of it collides with something that is not part of another craft ("no pancaking"). The movement is failed
  and the craft is released with `Reason.SUNK` on the main thread. Collisions with other crafts do not count and are
  handled as usual.

### `PrettySinkingTranslationTask`

Extends `SinkingTranslationTask` and decides in `beforeMovement` whether the craft sinks in this tick:

1. The craft stays afloat for `block count * delay` after it started to sink. Nothing happens meanwhile.
2. Afterwards, with the configured chances, blocks next to air explode (`ExplosionUpdateCommand`) or disintegrate
   (`RemoveBlocksUpdateCommand`, plus a sound as an `UpdateCommand`).
3. The craft sinks only once the share of its remaining (non negligible) blocks falls below
   `ALTERNATIVE_SINKING_SINK_MAX_REMAINING_PERCENTAGE`. Until then the task stays in place, applying only the
   disintegration. If the craft sinks in a tick in which blocks were removed, it moves in that same tick.
4. Then `super.beforeMovement()` takes care of the bottom layer.

### `CruiseOnPilotTranslationTask`

* `onCollisionsProcessed`: if anything was hit, the craft is released (`Reason.EMPTY`), its blocks are replaced by their
  phase blocks and the new hitbox is emptied. The craft vanishes on impact.
* `onEntityMovementSkipped`: no release task, the craft releases itself.
* `onMovementCalculated`: adds a `TravelDistanceUpdateCommand`, which sums up the distance the craft travelled
  (`CruiseOnPilotCraft#TRAVELLED_DISTANCE`) after the movement was applied. Once `MAX_TRAVEL_DISTANCE` is reached the
  craft stops cruising and sinks. This happens at the end of a movement, never in the middle of one. Zero or less means
  unlimited.

### `CruiseOnPilotSinkingTranslationTask`

Used by `SinkingCraftImpl` for crafts of a type with `CRUISE_ON_PILOT`, e.g. a torpedo that reached its maximum travel
distance. It sinks like `SinkingTranslationTask` (pretty sinking is not used), but vanishes on impact like the craft
did before: otherwise it would crumble and leave floating blocks behind. Crash explosions of the sinking craft
(`EXPLODE_ON_CRASH`) still happen first.

## Rotation tasks

`RotationTask` has three overridable methods: `canRotateWhileDisabled()`, `shouldRotateEntities()` and
`isEntityExcluded(entity)`. `SinkingRotationTask` allows rotating while disabled, never needs fuel and does not rotate
any entity if the craft type uses `ONLY_MOVE_PLAYERS`. Cruise-on-pilot crafts use the default `RotationTask`.

## Fuel

`FuelAwareAsyncTask#requiresFuel()` is `true` by default. The sinking tasks return `false`, so they never burn fuel nor
trigger `SINK_WHEN_OUT_OF_FUEL`. `FuelUtil#doesBurnFuel` still contains a `SinkingCraft` check, because passive
burning (`FuelBurnRunnable`) and the status sign rely on it.

## The sinking process

`AsyncManager#processSinking` only schedules: it releases empty sinking crafts, waits for `SINK_RATE_TICKS` and then
calls `craft.translate(dx, -1, dz)`, where `dx` and `dz` come from `KEEP_MOVING_ON_SINK`. Everything else is done by
the translation task of the sinking craft.

## Adding a new kind of craft

1. Create a derived task and override only the methods that differ. Do not add `instanceof` checks to the base task.
2. Override `createTranslationTask` (and `createRotationTask` if needed) in the craft class and return the new task.
3. A new hook that is only needed by one craft belongs to the base task as a `protected` method with the default
   behaviour of a normal craft.
