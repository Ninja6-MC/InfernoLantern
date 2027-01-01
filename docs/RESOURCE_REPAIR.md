# Resource Repair and Confirmation

Task #17 adds a revision-bound quote, owner-checked payment, durable escrow and
repair cooling. Authorized players can right-click a placed base to open its
private controls. Expanded repair requires the current controller or explicit
admin override. Select a storage stack and adjust the offered count to see the
exact useful cost and health gain. **Confirm repair** pays the displayed quote
through the independently witnessed transaction.

In stock Paper protection mode, **Deposit and repair** saves the exact resource
stack into plugin custody before applying HP. One unsettled deposit can be held
per player. A stale quote or revoked repair permission can leave a funded
deposit. Use **Claim repair refund** with an empty storage slot, or reconnect
to request return. A full inventory leaves the stack in plugin custody.

Paper records each inventory transfer and its receipt in the same player save.
InfernoLantern independently checks that save before spending the deposit or
confirming a refund. An armed refund with missing or conflicting evidence remains
held for inspection. Preserve both the SQLite and player save artifacts, since
issuing it again could duplicate resources. A pending refund that had not armed
can be cancelled and retried. The exact stack retains its item metadata.

For a named protection configuration, the plugin named by `native-catalog.compact-gameplay.protection-provider`
must register exactly one `PaperRepairSlotProvider` service to enable payment.
The provider must protect the exact player storage slot from all writers and
revoke its permit before protection ends. Vanilla event cancellation does not
cover direct inventory writes by other plugins. A provider that cannot establish
exclusive access must refuse the lease. Without this service, the menu shows
quotes and leaves the inventory untouched.

The menu cancels vanilla inventory changes. A plain left click can select a
storage slot, adjust the quote, or confirm payment. Drags, shift-clicks, hotbar
swaps, double-clicks, drops, and creative clone gestures cannot transfer or
confirm items through it. Closing the menu, teleporting, dying, disconnecting,
or taking an authorized tower hit revokes the original payment authority.
A stale tower, deployment, catalog, or source stack requires another quote.

## Configuration and Quote

Each variant may specify `repair.resources`, a map from canonical resource
keys to positive finite HP per item, and `repair.cooling-ms`, a non-negative
whole duration. Both are required when `repair` is present. The native
definition validator must check resource keys against the item registry and
the server's resource policy. Existing variants without `repair` remain
readable and cannot admit payment. The durable catalog codec writes version 2
when repair is configured and reads versions 1 and 2. Existing version-1
payloads are unchanged. An older binary cannot read a version-2 catalog; keep
data backups paired with the corresponding build. There is no SQLite schema
migration or chosen repair material, rate, or duration.

One quote addresses an exact tower row and deployment, catalog revision,
viewer connection, source slot, and serialized stack. The caller supplies the
selected number of whole items. The quote carries current and maximum HP,
expansion threshold and shortfall, configured rates, and the exact cost and
health gain. Decimal arithmetic caps the resulting health at the
authoritative maximum. If fewer items reach the same representable stored HP,
the quote charges only that smaller count. The expansion shortfall uses the
same decimal threshold as expansion eligibility. A quote distinguishes a
partial final item so the caller can show the actual benefit
before confirmation. Explicit confirmation consumes the quoted count once.
Full health, no representable gain, incompatible resource, stale revisions or
a different source stack cannot charge a player. An expanded tower at zero HP
must resolve the defeat transition before any repair.

The inventory port starts from a selected player storage slot. It retains all
unspent items in that slot. The router must protect the exact slot through
confirmation, debit, and any authorized restoration. This requires covering
native transfer, drop, drag, swap, creative, death, disconnect, and external
mutation paths before enabling native payment. The adapter excludes marked
lantern items from resource payment. Closing an undecided quote releases its
slot lease without moving anything. A rejected or closed quote does not need
a separate refund for unspent resources. Exact active-debit restoration does
not need a free inventory slot.

## Transaction and Cooling

1. Owner callbacks validate current viewer and permissions, target, reach,
   protection, slot continuity, and inactive combat. The quote's display and
   confirm callback must be private to the captured viewer. Administrative
   override may waive expanded controller access only.
2. The Paper adapter requests a player save on the owner and independently
   verifies the exact source slot before admission. The reader syncs the
   pinned Paper player file and its directory off-owner, compares the typed
   slot contents, and requires the same viewer, world and lease on the owner
   afterward. SQLite atomically reserves the exact ready tower row and writes
   the repair intent plus RESERVED escrow. The escrow retains the contributor,
   source session and slot, resource key and count, and exact
   source/debit/remainder bytes. A second viewer of the same tower or another
   unsettled repair by that contributor cannot admit payment.
3. Native version-4 intents start at row version 0. After another owner
   authorization, SQLite commits the debit marker at row version 1 before
   dispatching the inventory callback. Only the original unarmed intent can
   acquire this marker once. The owner revalidates and debits the quoted portion
   from the exact source. The operation records an observed debit. Paper
   separately saves and verifies the exact remainder, including an explicitly
   empty slot when the stack was exhausted. The owner rechecks current
   permissions, protection, inactivity and remainder. Session, override,
   slot, idle-combat and menu revocation fence the final SQLite commit even
   when the writer is delayed.
4. SQLite completes the operation, marks payment COMMITTED and HP APPLIED,
   and updates the tower in one transaction. It preserves controller,
   deployment and item generations, switches and both saved timers.
   New repair journal entries bind the operation and exact escrow, including
   contributor, connection, slot and payment bytes. Witnessed version-3 and version-4
   journals also record the source checkpoint hash and require a matching
   settlement checkpoint for the exact operation version and outcome. The
   terminal receipt keeps its checkpoint hash alongside the escrow and HP
   update. Settlement decodes the bounded escrow, revalidates its binding and
   recomputes the useful HP gain before applying it. Generic version-1 and
   version-2 journals still settle with their original canonical escrow and
   quote. Duplicate callbacks cannot authorize another debit.
5. A rejected commit with a proved outcome may restore the original slot
   only with original connection, uninterrupted lease and exact remainder.
   If debit never started, no inventory write is needed. Witnessed restoration
   requires the same independent check of the exact saved source under the
   original lease. Restoration is marked REFUNDED/NOT_APPLIED and leaves HP
   unchanged. If lease or save continuity is uncertain, preserve the pending
   operation and escrow for review. There is no drop, automatic item delivery
   or blind refund.

The native authorizer must report idle combat and provide a revocable idle
permit. A valid attack attempt invalidates that permit as soon as the
inactivity observation is stale, including between attack ticks. The
authoritative cooling update uses the variant's duration and keeps the later
of the saved expiry and the current hit's expiry. A deadline beyond the
representable range saturates at that range's endpoint, so an authorized hit
still settles. Once repair owns the tower,
damage and attack-cooling changes cannot mutate that row until settlement.
When an authorized incoming hit addresses an in-flight repair, the native
router revokes that confirmation and waits for the exact witnessed settlement
or restoration. Damage and cooling use the resulting ready row and the
original hit time. An unproved save or changed deployment keeps the hit
uncommitted. A stale revision or duplicate callback cannot repeat a hit.
The actual damaging-attack router supplies source and provider authorization
and coordinates which hits happened. `recordRepairCooling` is the durable
cooling boundary, not an instruction to refresh cooling for target
acquisition, a toggle, an idle tick, or a canceled attack. Positive incoming
damage through the health service uses the configured cooling duration.
Native startup replays attack cooling receipts with exact row-version continuity.
Compaction, transfer and restart preserve the saved deadline. The native combat
integration must revoke the shared repair authorization when attack activity
starts, before it applies any outgoing effect.

## Recovery Scope and Acceptance

Native custody admits repair only through witnessed admission on a settled
compact or positive-HP expanded tower. A terminal native receipt binds the matched player save
hash, exact version-3 or version-4 escrow journal, both tower snapshots, operation lineage
and terminal outcome. Startup replays the award, structure transitions and
pickups in order. It requires a matching escrow for every repair and
preserves all fields except HP in a committed repair. A witnessed restoration
leaves the original state. Generic repair receipts, mismatches, missing or
extra escrow rows and ambiguous repairs retain the startup hold. Startup
checks repair receipts in order within the native database inspection size
limit. Repair receipts do not consume the journal capacity reserved for
physical custody transitions.

The receipt describes a payment already verified at settlement. A later
catalog publication or lawful inventory movement does not require reading the
old quote from the current catalog or the old payment from the current slot.
The native witness still independently checks the current lantern custody
and its recorded footprints before admitting the store.

Startup can roll back one final version-4 repair still at the exact unarmed
intent with a reserved escrow and unchanged placed tower. It checks the
offline contributor's original slot bytes and full player file hash, the
placer's saved lantern absence and the pinned world footprints. The writer
repeats the journal and custody checks inside the recovery transaction.
The rollback releases the reservation and records REFUNDED / NOT_APPLIED
with a dedicated receipt. It writes no inventory, geometry or HP. A later
startup replays that receipt without repeating the rollback.

A matching source save alone cannot prove whether an authorized debit ran in
memory. Armed intents, earlier pending formats, applied or reconciling
operations, failed custody checks and SQLite sidecars keep gameplay on hold.
Preserve the database, sidecars and matching world and player saves together
for review. Never repeat a debit or refund based on slot appearance alone.

### Restoring backups after settlement

A ready status cannot certify that a restored player file belongs to the
same backup as the database. Players can legitimately move items after
settlement, so startup does not require their current slot to match an old
receipt. In isolated Paper tests, replacing only the player file produced
both of these results with the original compact lantern still present.

| Settled operation | Earlier player file substituted | Result on startup |
| --- | --- | --- |
| Two of five ingots paid for 80 HP | Before the debit | Ready with 80 HP and all five ingots |
| Two ingots restored after rejection | After the debit but before restoration | Ready with zero HP and only three ingots |

Before reopening to players, verify the backup source and capture time for
the whole set. If the files came from different captures, keep the server
offline and recover a complete matched set. Preserve the originals for
review if no such set is available. Do not replay payment, edit HP or issue
another refund to compensate for a suspected mismatch.

### Interrupted restoration

For a version-4 repair rejected after the debit save, the repository records
`RECONCILING` at operation row version 3 before the owner restores the slot.
The escrow stays `RESERVED / NOT_APPLIED` until the refund transaction commits.
For example, a player who offered two of five ingots can have three saved
ingots both before restoration and after the live stack returns to five.
Even a save containing all five can precede the final lease check and receipt.
All three interruptions retain the [pending operation hold](RECONCILIATION.md#native-repair-recovery-matrix).
The saved-remainder diagnostic applies only to the earlier `EFFECTS_APPLIED`
phase. A successful restoration records `ROLLED_BACK` at row version 4
and releases the tower without changing HP.

The local regressions cover decimal and partial quotes, simultaneous
viewers, cross-tower payer contention, revoked queued commits, exact slot
restoration, failed database settlement, interrupted state after reopen,
configured cooling, and use of the Paper adapter and access policy with
strict API doubles. Expanded regressions cover settled and interrupted
payments, repeated restart inspection, and cooling across transfer. Live
acceptance requires Java and Bedrock gesture and close tests, the configured
provider, and matched player-save failure evidence from a disposable server.
Bedrock testing follows mixed-client readiness.
