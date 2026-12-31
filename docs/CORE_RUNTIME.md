# Native Catalog Startup

The catalog runtime owns configuration and one SQLite store. It supports
validation, durable publication, and administrator reload for bundled models.
A direct Java-only server can opt in to bundled Java pack delivery with an
optional local texture override in stacked mode.
The default catalog-only mode keeps gameplay unavailable. An explicit compact
mode enables one native Java custody flow.

## Startup and reload

Set `native-catalog.enabled: true` in the plugin's `config.yml` and restart to
select the catalog runtime. It reads a separate `catalog.yml` beside `config.yml`.
The mode defaults to disabled. With the mode disabled, the plugin uses its existing
prototype lifecycle. A failed catalog-mode startup keeps that startup in catalog mode,
with marked items protected and prototype commands unavailable. To return to prototype
mode, set the flag to false and restart.

Catalog mode requires an absent or valid empty rendering cleanup manifest and an absent
manifest staging file. Nonempty, malformed, inaccessible, or oversized evidence blocks
startup before the native database opens. A bounded read of the committed manifest
extracts exact cell coordinates without loading their worlds or chunks. While
startup is blocked, existing block and bucket protection applies to those recorded
cells, including when their chunks load again. A staged file never supplies trusted
coordinates. If the committed manifest cannot be read safely, status reports unknown
cells. Fixture recovery remains in prototype mode.

`/infernolantern status` reports catalog publication and gameplay availability
separately. The existing `infernolantern.admin.reload` permission controls
`/infernolantern reload` and its alias. Reload reads `catalog.yml`, validates it and
publishes a complete catalog atomically. It leaves the mode and prototype settings
as selected at startup. Failed validation leaves the previous durable publication
intact. If startup could not publish, correct the file and reload once storage and
bundled assets are available. A storage failure closes catalog admission for that
startup. A storage or asset failure requires a restart after the cause is resolved.

The catalog is a regular UTF-8 file limited to 1 MiB. It uses the
[strict catalog schema](CONFIGURATION_CATALOG.md), including explicit null and
omission semantics. `variants: {}` intentionally retires all active definitions.
The catalog validator checks the embedded pack manifest and digests for the
generic Java and Bedrock archives and Geyser mapping. It accepts only compact and
expanded model pairs from that verified bundled inventory. See
[Enable bundled Java delivery](RESOURCE_PACKS.md#enable-bundled-java-delivery)
for default and stacked Java pack delivery, local texture overrides, and the
optional required policy. [Server-managed combined Java readiness](RESOURCE_PACKS.md#enable-server-managed-combined-java-readiness)
uses an exact receipt from a configured delivery owner. Custom model sets and Geyser session readiness
require their runtime bindings.

This example exercises publication with the bundled Ember models. The values are
synthetic inputs for a catalog check.

```yaml
schema: 1
variants:
  example:
    player-switches: {light: true, defence: false}
    light-level: 12
    maximum-hp: 100
    expansion-cooldown-ms: 0
    geometry:
      compact-model: infernolantern:generic_ember_compact
      expanded-model: infernolantern:generic_ember_expanded
      width: 1
      height: 3
      depth: 1
      light-x: 0
      light-y: 2
      light-z: 0
```

## Storage and shutdown

Catalog mode uses `native-runtime/lanterns.db` inside the plugin data directory.
It has its own SQLite application identity, the pinned schema and an exclusive
owner lock. Existing prototype storage and cleanup evidence remain separate.
Aliases through symbolic links, hard links on supported filesystems, copied
prototype databases and journals without their database are rejected. Preserve
the database and sidecars together if a native startup reports unavailable.

First creation initializes SQLite in a uniquely owned staging directory beside the
database. It closes and syncs the completed candidate before publishing with an atomic
hard link that cannot replace an existing file. Native storage requires filesystem
hard-link support. The owner file records the exact candidate name before the link. An
interruption after linking can safely finish unlinking that candidate. An interruption
before linking leaves the fixed database path absent, and the next startup initializes
a separate candidate. Unrecognized files, journals, and abandoned stages stay preserved.

An existing native store needs its recognized owner marker and exact pinned
SQLite application identity, schema and migration history. Startup holds any
WAL, shared-memory or rollback journal sidecars before opening the database.
A sidecar-free store is inspected through the private driver in immutable,
read-only mode under its owner lock. Integrity is checked before completing
an interrupted publication link. In catalog-only mode, pending journal phases, terminal records,
other gameplay state and unmanaged variants hold publication and reload. A
terminal receipt alone does not establish that the physical saves match.

**Restore the native store, worlds and player files from the same stopped-server
backup.** Keep the owner marker and any SQLite sidecars with the database.
[Verify the offline backup](RECONCILIATION.md#offline-backup-verification)
against an independently retained capture digest before restoring it.
A compact runtime can report ready with an older player file even when that
file reverses a settled charge or refund. If the backup set is uncertain,
keep the server offline and preserve all copies for
[repair recovery review](RESOURCE_REPAIR.md#restoring-backups-after-settlement).

The status command distinguishes pending operations, recorded state and
unexamined sidecars from an unavailable store with unknown evidence. Preserve
the original files, including any sidecars and matching saves, for
[recovery review](RECONCILIATION.md). A hold leaves recorded files in place
and performs no recovery. An empty existing store can still publish, and
each catalog-only transaction rechecks the restriction before commit.

For a recognized native hold, the immutable inspection can verify the
database's current structure reservations against the tower manifests and the
before/after union of each active journal. When a nonempty projection is
published on the Paper owner thread, status reports that the recorded native
cells are guarded against direct player edits. The guard checks world UUID
and exact coordinates for breaking, placement including multi-block placement,
and bucket fill or empty. It also guards those cells against explosions, piston
movement, and entity block changes. It does no file or database I/O and loads no chunks.
The native owner lock stays held until the guard closes. The read inspection
accepts at most 256 MiB of database data, 1,024 towers and pending operations,
and 65,536 current component rows and reserved cells. These are inspection
bounds. A sidecar, invalid or over-budget projection leaves coverage unknown.

Protection starts after asynchronous inspection and owner publication. Status
reports unknown coverage while a held projection is awaiting publication.
This guard covers recorded coordinates and the named Paper event paths.
General physics, entity and save-custody evidence remain outside its scope.
A held startup still refuses reload and gameplay.
Shutdown immediately stops new reload admission and revokes queued publication.
The database worker drains admitted work and closes asynchronously. Shutdown
never waits on the Paper thread for SQL or reload authorization.

## Native Java compact flow

Enable the native catalog and configure a direct Java pack mode. Then add the
following settings under `native-catalog`. The variant must be active in the
published catalog. In the default named protection mode, the enabled plugin must
register exactly one `PaperNativeAccess.PhysicalAccess` service. The runtime
checks the base and drop clearance for placement and break, and the affected
footprint for expansion, compaction and expanded recovery. The provider must
authorize restoration of changed cells. Automatic light changes require
`allowedAutonomous` for the exact `LIGHT` voxel, including restoration.

On a server that does not require claims authorization, explicitly set
`compact-gameplay.protection-mode` to `stock-paper` and leave
`protection-provider` empty. Existing permissions, variant and world rules,
held-item and footprint checks, and session checks still apply. Player placement
honors the interaction, build and block-place vetoes. The runtime dispatches the
block-place veto with the provisional block and its original snapshot, then
restores its exact changes if denied. Stock mode does not establish
compatibility with any particular claims plugin. Keep named mode where claim
decisions are required. A missing, disabled, denied, or ambiguous named
provider cannot select stock mode.
Native health uses separate `DAMAGE` and `DEFEAT` decisions across the
affected footprint, including restoration authority for defeat compensation.
An absent, disabled, duplicate or replaced registration authorizes no effect.

```yaml
compact-gameplay:
  enabled: true
  protection-provider: ExampleProtection
  ground-policy:
    survives-fire-lava: true
    despawns: true
  campaigns:
    first-lantern:
      variant: example
      quantity: 1
```

This opt-in mode supports configured campaign quantities and distinct recipients
within the [native capacity](CAMPAIGN_AWARDS.md#schema-and-runtime-boundary).
Each lantern can go through repeated compact place, break, and pickup cycles.
The award command records a pending receipt for a known offline recipient.
Delivery requires the recipient to connect and load the verified Java pack. The award stays fenced until an independent read
of the saved player slot matches the journaled active item. Right-click a
supported surface with the selected lantern. The runtime guards the compact
base and checks the air cell above it so the break drop can stage clear of the base.
Break the compact base and walk over its drop. The same tower identity advances
from portable to compact to ground and back to portable. The retrieved item
can be placed again, including after a clean restart.

Right-click a placed base with an unmarked hand item to open its controls.
New awards start at zero HP. Select an accepted stack, set the offered
quantity and use **Confirm repair** to pay the quoted cost. Compact payment
requires configured repair rates and the protection plugin's
[exclusive slot lease service](RESOURCE_REPAIR.md#resource-repair-and-confirmation).
The **Expand lantern** button requires the configured HP threshold, expired
cooldown or approved session override, current permissions and available
clearance. The declared variant geometry defines the full clearance in the
placement orientation, including air cells. For this runtime it must fit
inside one loaded chunk. A successful expansion replaces the visual and
assigns the player as controller. The **Compact lantern** button returns the
tower to its base, clears the controller and starts the expansion cooldown.
The controls bind to the tower revision shown when the menu opens.
Direct breaking of an expanded base requires the existing explicit admin
session override and delivers one ground item.

Ground lanterns survive fire and lava and expire normally by default. Set
`survives-fire-lava: false` to allow lethal heat damage, or `despawns: false`
to keep ground lanterns from expiring. The settings are independent. Choose
them before awarding the lantern. Startup checks the policy associated with
existing custody and holds when the configuration differs.

Clean restart admission covers settled compact or expanded placement, a
settled structure-break, blast or expanded recovery drop, and verified portable
custody. An independently acknowledged initial award may move before its first
placement. Stock startup uses its durable delivery receipt and does not require
the original player slot. After a pickup, Paper requests a player save and
independently checks the exact destination slot and item. Once that pickup's
save receipt is recorded, the same generation may move while restart still
checks the restored terrain and absence of old drops and visuals. Older
pickups, unconfirmed saves and later compensated placements still require
the exact recorded slot on stock Paper. For a placed
lantern, startup checks the
reservations, recorded footprint and exact saved visual and helmet. The placer’s saved inventory must have no copy of that lantern. The
startup uses the saved catalog configuration and rechecks the placed evidence
before enabling gameplay. The player can then break and retrieve the same
lantern. Startup checks that each placement consumed the exact item
issued or retrieved before it, and that older visuals and drops are gone.
For a break drop, startup checks the restored footprint, the placer's saved
inventory, and the saved drop's entity identity, operation, and full item stack.
The recorded chunks must have no duplicate lantern. A drop that reaches its
despawn event during startup stays held. Pickup uses the existing drop without
restarting its lifetime, and can return it to verified portable custody.
After gameplay is ready, normal expiry or permitted lethal heat damage
journals a loss and consumes the drop. A later lethal blast can also consume a
settled blast drop. Heat handling checks the current
drop even if it moved into another loaded chunk in the same world. The
award remains delivered. A later restart with that recorded loss stays on
hold for review.
Startup checks restored blocks that older transitions physically wrote and
rejects obsolete tagged entities. Once released, clearance that the tower
never changed may be edited. Where cycles reuse a cell, the newest applicable
record sets the expected block state. A pending award can reopen
for retry if delivery never began or every
attempt was cancelled before writing to inventory. A compensated placement
records the exact slot where the lantern was restored. A structurally matched
interrupted initial award reopens with its item fence intact. Repeating the award
command can settle the exact staged, active, or uncommitted empty slot on the
recipient's current connection. An unproved committed receipt stays held.
For a compensated placement, startup checks the recorded slot
when it is the latest custody record, the restored footprint, and the
absence of the staged visual.

The 20-record physical custody inspection bound includes up to 16 compensated
placements. Proven no-write award cancellations remain in the journal and do
not consume that physical history capacity. The runtime admits a new
placement only if the remaining journal capacity can hold a full cycle.
The separate expansion history budget reserves space for an exit when
admitting an expansion.
Keep a recovered portable item in its recorded slot before stopping unless
a configured provider can verify its current location. Unacknowledged deliveries
remain fenced until the runtime can prove their exact outcome. The compact runtime can
[roll back one interrupted pickup](RECONCILIATION.md#native-compact-pickup-interrupted-before-effects)
when the original drop and empty destination are still independently verified.
It can also release an unarmed repair reservation after verifying the source
checkpoint and placed custody. A [matching saved repair remainder](RECONCILIATION.md#native-repair-recovery-matrix)
alone is diagnostic. See [held repair recovery](OPERATOR_GUIDE.md#if-startup-holds-a-repair-or-store)
for the additional saved evidence and authenticated contributor checks. The native startup writer can settle one observed debit when a trusted
witness retains complete matched save coverage and current authorization for
that exact repair through the commit. It rechecks the proof, reservations, and
repair policy before committing escrow and HP together. On the pinned Paper
build, startup independently reads the terrain and entity records for every
retained repair anchor. It checks restored blocks, obsolete entity absence
and the current saved visual and helmet. The same guarded observation binds
those records to the inspected database fingerprint and exact player saves
for the contributor and the placer, when distinct. Missing or changed
records cannot support settlement. The retained anchors cover the recorded
footprint and its history. Complete custody beyond those anchors, common
capture provenance and current authorization remain required.
Right-click an expanded base to open its controls. Light and defence preferences
are independent and unavailable actions are hidden. Compact bases emit no light.
A variant with lighting enabled must declare a light voxel separate from its solid base.
The runtime reconciles light after expansion, an accepted preference change,
catalog publication, startup, or a chunk and its entities becoming available.
Protection authorization applies to both illumination and cleanup. A refused
cleanup leaves the existing block as observed.

Reload publishes valid catalog policy changes and preserves the previous
catalog on rejection. A placed variant may retire while keeping its exact
deployment and available recovery path. The native custody mode rejects a
change to an existing identity's recorded geometry, maximum HP or original
switch defaults. Completed switch receipts and exact light adjustments are
checked against the state history and matched saves at restart. An interrupted
light write remains on hold for recovery evidence.

## Integration and acceptance

| Route | Current boundary |
| --- | --- |
| Catalog startup, status and reload | Wired through the plugin and validated against bundled assets. |
| Item lifecycle, placement and recovery | Java mode covers compact place and break, expanded controls and recovery, pickup and settled restart. Interrupted transitions require matching save evidence. |
| Switches and lighting | Expanded controls persist both preferences. Light updates require a loaded, protected voxel and current owner authority. See [ordinary zombie combat](ZOMBIE_COMBAT.md) and [piston handling](FLUID_POLICIES.md) for their native checks and limits. Blasts use [stock Paper block evidence or the configured exact provider](BLAST_TRANSACTIONS.md). |
| Repair, health view and campaign awards | Java campaigns support [multiple recipients and quantities](CAMPAIGN_AWARDS.md#schema-and-runtime-boundary). Compact and expanded repair support witnessed payment. Payment requires an exclusive slot lease. Live provider and client acceptance remain pending. |
| Resource packs | Default and stacked Java delivery, local texture overrides, and per-connection readiness are wired for direct Java-only servers. Combined Java can consume exact receipts from a configured external owner. Geyser and full live acceptance remain open. |
| Core release acceptance | Requires exact Paper/Geyser/Java/Bedrock tests, isolated matched saves and load measurements under #27. |

The local suite uses temporary SQLite files and Paper API doubles. Its results
cover the startup selector, token protection, catalog publication, rejected
reload, storage isolation, and shutdown ordering.
