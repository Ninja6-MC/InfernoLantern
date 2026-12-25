# Evidence-Bounded Interrupted-Operation Reconciliation

Task #11 is **partial**. `ReconciliationService` implements explicit, asynchronous recovery calls. `RecoveryEnvelope` records a strict observation recipe, `PaperRecoveryPort` supplies a one-attempt item observation boundary, and `MatchedItemSaves` compares that observation with independently inspected save evidence. The general reconciliation service is still unwired. The opt-in compact Java runtime can roll back narrowly verified pre-effect pickups and unarmed repairs during startup.

The G1 interruption and save-order matrix remains open. Native Java structure evidence covers settled transitions. Independent world and player saves still require their own recovery evidence. Preserve that environment and its scenario evidence; do not install this development candidate there to try to clear quarantine.

## Recipe is not observation or save proof

New item, fixture and structure producers now write a document-version-2 `ILR1` recovery envelope. Its bounded binary/base64 encoding holds action kind, immutable owner anchor, recipe profile, optional actor/slot/exact source bytes and the original version-1 caller evidence. The actor/slot is a transient operation source/destination reference, not permanent ownership or holder tracking. Original receipt evidence remains available so repeated normal service calls cannot acquire another physical-effect owner. Exact legacy terminal item receipts remain idempotent without becoming recovery authority.

The decoder rejects unknown document/wire versions, malformed fields, unsupported kinds, mismatched recipe/source profiles, invalid UTF-8 and trailing bytes. The service additionally checks the actual before/after forms, generation/revision progression, stable identity/HP/preferences/repair timer and location anchor. An envelope claiming an operation kind cannot change the journal's authoritative state. Bounds are the existing payload/component limits, not gameplay count limits. The Paper structure preparation checks the expanded evidence budget before spawning prospective stages.

Current `ItemLifecycle` drop/pickup captures the normal Paper actor/session/slot/source format; intentional loss records its named cause. `FixtureDelivery` captures its exact unavailable inventory bytes and delivery operation. `PaperStructureEffects` supplies typed source metadata to `StructureLifecycle`, which retains the request fingerprint and original physical evidence. Custom/opaque structure preparations produce an ADMIN recipe unless they explicitly supply the supported typed preparation. External removal, fixture activation review and structure activation review stay administrative. [Campaign awards](CAMPAIGN_AWARDS.md) retain their own receipt and slot proof for administrative review on an uncertain outcome. Existing version-1 journals are not rewritten or retroactively promoted into proof.

**An envelope never establishes matched saves.** `WorldPort.inspect` must independently establish exact BEFORE or AFTER physical state and coverage/provenance. `MATCHED_COMPLETE` is an obligation of a trusted observation adapter, not a claim made true by setting an enum or passing an envelope. It requires an actually inspected matching save/observation set covering all relevant source, target, stage and original-component evidence; a database-only copy, clean stop, matching baseline or loaded target chunk alone is insufficient. Unknown locations, unavailable players/chunks, mixed snapshots and unverified provenance remain incomplete or unmatched. No permissive production coverage callback is supplied.

`MatchedItemSaves` consumes an independently verified, preloaded capture. Its SQLite input
must contain the exact pending journal and frozen tower row. The world input must cover the
recipe anchor and all relevant custody, including containers, other slots and chunks where
either generation could have moved. The referenced player slot and ground entity each need
explicit evidence from their respective saves. An inspected absence is represented separately
from a missing capture component. Each input retains its original capture identity and
digest. The consumer rejects mixed captures, different rows and differences in the persisted
fields of the owner observation, allowing forward item age. Known conflicting custody needs
administrative review even when a separate required artifact is unavailable. A ground entity
requires explicit persisted `Spigot.ticksLived`; a missing field must be reported as unknown.
On the pinned Paper build, returning an unlimited stage to finite lifetime uses that counter.
Paper restores mob pickup enabled even when it was disabled before a crash. A staged item
requires a current owner-thread check that mob pickup is disabled before observation and at
revalidation. The integration must reassert that quarantine after load.

The trusted capture source must assign the capture identity at a common quiescent boundary,
verify each artifact and inspect its contents before handing them to the comparator. It must
keep the relevant custody fenced through reconciliation and withdraw evidence when that scope
changes. Loading a set of filenames or hashing unrelated files does not establish this
boundary. The comparator performs no file I/O on the owner thread and includes an opaque
capture fingerprint in the observation. A replaced or withdrawn capture invalidates the
current attempt. A production capture producer and readiness coordinator are still pending.

The [native catalog startup check](CORE_RUNTIME.md#storage-and-shutdown)
inspects a sidecar-free store under its existing owner lock. It leaves any
unexamined SQLite sidecars in place. Status identifies a hold without reporting
operation or player identifiers.

## Native compact pickup interrupted before effects

In opt-in compact Java gameplay, startup can roll back one pending
`item-pickup` with its original pre-effects marker when the custody record
and independent saved evidence match. Pickup durably marks the intent as
armed before writing the inventory or removing the drop. Earlier intents
without the marker and armed intents stay on hold. The original break drop
must still be present with its exact UUID, operation tag, and item stack. The player named
in the pickup intent must have an empty recorded destination slot, and
neither the placer nor the intended picker may have a saved copy of that
lantern. The relevant chunks must match the restored footprint and show no
duplicate ground item. Startup keeps the players offline during verification.

The rollback clears the pending operation in SQLite and retains the original
ground generation. The player can then attempt a new pickup through the normal
route. A bounded award cohort can contain more than one recoverable pickup
or unarmed repair. All towers and held awards must pass startup verification.
Startup retains their player and chunk fences and rechecks every original
save and the complete reservation set before writing any rollback. All
rollbacks commit together. Startup allows one pickup rollback per ground
generation. A second
interruption in that generation, or missing, altered, duplicate, or
post-effect evidence, stays on hold. A store with SQLite sidecars also stays
on hold with those files intact.

## Native compact placement effect admission

Compact placement prepares its visual off-world. Native runtime records
the detached visual identity, source slot and target reservations before
arming the operation. Only the successful arm admits the visual to the
world or allows terrain and slot changes.

Startup can roll back a first placement of a confirmed initial award when
the intent still has its unarmed marker. The exact item must remain in the
saved source slot, the target terrain must match the original snapshot, and
the staged visual and any local tower-tagged entity must be absent. Startup
retains the holder and target fences, then rechecks the same save and world
before releasing only the placement reservation. The award stays portable
and can still move or be gifted. A legacy intent, durable arm, or missing
or conflicting evidence holds the cohort for review.

## Native repair recovery matrix

Paper can save a debit before the owner rechecks the menu, permissions, protection, combat and slot lease. Closing the menu during that interval can leave exactly the same player file and journal as an outstanding confirmation. A matching remainder therefore cannot authorize HP, a second charge or a refund.

| Last durable evidence | Startup action |
| --- | --- |
| SQLite sidecars present | Hold before examining payment evidence. Preserve the database and sidecars together. |
| Version 4, `INTENT` row 0, unarmed marker, reserved escrow, exact original player checkpoint and placed custody | Recheck under the writer transaction and release the reservation once. Record a rollback without an inventory write or HP change. |
| Version 4, `INTENT` row 1, armed | Hold. The debit may already have run in memory even if the saved source still matches. |
| Version 4, `EFFECTS_APPLIED` row 2, exact observed debit marker, reserved escrow and verified custody, saved slot matches the expected remainder | Report the matching remainder and unconfirmed settlement. Keep gameplay on hold and retain the reservation. |
| Version 4, `EFFECTS_APPLIED` row 3, exact durable debit save checkpoint, reserved escrow | Require the same exact player save before reporting a matching remainder. This checkpoint records the pre-crash slot proof; settlement also requires complete matched world coverage and current repair authorization. |
| Version 4, `COMPLETE` row 4 after the durable debit checkpoint | Verify the terminal escrow and HP receipt. Do not repeat the payment. |
| Version 4, `RECONCILING` row 3 after an observed debit, saved slot still contains the remainder | Hold the reservation. The inventory may have been restored in memory before Paper saved the change. |
| Same restoration phase, saved slot contains the original stack | Hold the reservation. The restored save can precede the refund receipt. Repeating the refund risks duplication. |
| Missing or mismatched evidence, earlier pending formats, or other `RECONCILING` cases | Keep the hold. A missing match report cannot establish whether payment occurred. |
| Verified version-4 `COMPLETE` row 3 with `COMMITTED / APPLIED` escrow and matching custody | Keep the committed HP even if the caller never received the result. Do not charge again. |
| Verified version-4 `ROLLED_BACK` row 4 after a saved debit and restoration, with `REFUNDED / NOT_APPLIED` escrow and matching custody | Keep the original HP. The source was already restored. Do not issue a second refund. |
| Other supported terminal receipts with matching escrow and custody | Retain the recorded outcome without repeating inventory actions. |

For the supported single-tower stationary repair, the live runtime can also
retain an anchor digest alongside the debit checkpoint. It independently
checks and syncs already-written Paper region records off the owner thread
before and after the debit. Only already-loaded, ticketed current and historical
chunks participate. Conflicting Paper events invalidate the passive witness
without vetoing the events. Missing or changed anchor proof leaves normal
live settlement available. On restart, an operation with an anchor digest
requires that exact anchor set together with the player save. Captured
artifacts still require matched custody and current recovery authorization.

For an exact anchored debit whose contributor is also the recorded placer,
the native startup owner can wait for a recovery witness to obtain current
repair authority. This wait retains the same storage owner and keeps normal
startup unpublished. The witness can request the actor only after the held
reservations are installed. The writer rechecks the original database,
receipt and owner permit before settlement, and closure revokes the attempt.
An authenticated direct Java connection can complete this one repair with
stock Paper protection and the bundled Java pack. After the guard is installed,
the original contributor can join, load the pack and right-click the affected
lantern from normal interaction range. Current REPAIR permissions, the
controller or authorized override, and stock spawn protection still apply.
Startup fences that contributor’s inventory until the attempt ends. The
writer applies HP using the existing debit and never charges for it again.
A changed save, lost authority or unsupported delivery mode leaves startup
on hold. Named protection, combined or override packs, proxied connections
and Bedrock remain outside this recovery route.

An otherwise verified award cohort can resume after rolling back unarmed
repairs and recoverable pickups together. Startup retains the contributors’
and holders’ login fences and the chunk tickets. A refused recheck holds
the whole cohort and retains all current tower reservations.

The SQLite sidecar hold takes precedence over every receipt. On a store eligible for inspection, startup verifies the [terminal repair receipt](RESOURCE_REPAIR.md#recovery-scope-and-acceptance) against its journal and escrow. A lost callback does not reopen a settled payment. Later legitimate movement of the remaining items does not invalidate a terminal receipt.

For a pending payment, stop the server and preserve the original database, sidecars, player files and world together. Review the [repair journal and checkpoint requirements](RESOURCE_REPAIR.md#recovery-scope-and-acceptance) on an isolated copy. An empty slot is only the expected remainder when the payment exhausted the source stack. Even an exact match cannot prove that these files belong to the same save set. Never edit escrow rows, reissue resources or grant HP based on this status.

## Native expanded recovery across restart

Expanded recovery stages one tagged ground item, removes the owned structure,
commits the exit and publishes the item. These steps cross Paper entity,
chunk and SQLite saves. Use the saved operation and exact entity identity
when comparing copies.

| Journal state | Startup behavior |
| --- | --- |
| `INTENT` | Admit no recovery action. Keep the full recorded reservation and preserve the original tower and any staged drop for review. |
| `EFFECTS_APPLIED` or `RECONCILING` | Keep the reservation and do not publish a staged item or restore the tower. Each observed save needs its own provenance. |
| `COMPLETE` with unproved publication | Keep gameplay on hold. The receipt can record GROUND and the exit cooldown before the old visual is removed or the item becomes available. |
| `COMPLETE` with matching published drop and custody | Resume the existing entity and its saved lifetime. Normal pickup or expiry can advance the same tower. |

The sidecar hold takes precedence over journal inspection. A terminal database
row does not prove that Paper persisted publication. Preserve both the
database and the world and player saves before investigating a hold.

On disposable Paper 26.3 build 249, an isolated copy of a published expanded
recovery drop reopened with the same tagged entity at a saved age close to
expiry. It expired once and recorded one loss. The original award, HP and exit
cooldown were preserved. The next restart held the loss receipt for review.

Separate abrupt stops before callback delivery captured two pending phases.
At `INTENT`, the original base and equipped visual were present with one
unavailable staged drop. At `EFFECTS_APPLIED`, the base had been restored and
the old visual was still present with its equipment removed. The same kind
of unavailable drop was already staged. Raw and separately checkpointed
copies stayed held and kept the exact entities and their respective saved
player and database bytes.

A stop after the terminal commit but before publication recorded GROUND and
the exit deadline. Paper still saved the quiesced visual and the unavailable
drop. A terminal receipt therefore provides no fresh authority to publish
the item. In this terminal case the current row records no reserved
structure cells.

### Owner-thread structure verification

`PaperStructureRecoveryVerifier` checks the typed pending expanded
administrator recovery used by the native Java runtime. It reads the loaded
owner chunk and compares the exact frozen row, recorded blocks, prior visual
and named staged item. It checks the original visual's operation and helmet,
the complete item stack and its operation tag, the pickup and physics flags,
and competing representations in that chunk. The expected visual and stack
must come from independently established evidence, as must the staged item's
saved entity tick count. The initial reading and later recheck reject an age
below their respective baselines. Its public observation and recheck methods
read loaded state without changing any blocks, entities or receipts.

On Paper 26.3 build 249, Paper re-enabled mob pickup on the staged drop after
loading it. The public verifier holds this state. The coordinator can
quarantine the exact otherwise eligible entity on the owner thread and then
recheck it.

An intact expanded tower and its unavailable stage are evidence of the
before representation. Rolling back SQLite alone would leave that stage in
the world. An applied exit with restored terrain, the quiesced visual and the
exact staged drop can be a candidate only at `EFFECTS_APPLIED`, with matched
complete save coverage and current authorization. A recheck requires the same
trusted evidence and owner observation. A terminal receipt, unknown chunk,
mixed representation or changed proof cannot qualify.

`PaperStructureRecoveryCoordinator` uses this observation for an explicit
recovery attempt on an already-owned repository. It requires a trusted
evidence provider and a revocable authorization lease covering the current
catalog, explicit override, protection and custody. It holds an exact stage
against mob pickup, rechecks the observation, and commits the exact
`EFFECTS_APPLIED` operation under that lease. It then rechecks the settled
row, lease and physical evidence before publishing the named drop. A failed
publication keeps a recovery review only when the committed row still owns
the representation. A terminal retry never acquires publication authority.

Ordinary startup holds interrupted native exits. There is no startup
registration for this coordinator. A startup integration needs a scoped
writer handoff for the held store, independently matched complete evidence
and current authorization while gameplay remains unavailable. Inspecting
the recorded chunk alone cannot exclude other custody in unexamined
inventories, containers or worlds.

## Offline backup verification

A settled database can pass startup checks with an older player save. Use the
read-only Python 3 tool on Linux to check a compact Paper backup before restore.

1. Stop Paper and all other writers. Keep the source frozen through fingerprinting
   and copying. Capture the native store, owner marker, sidecars and saves together.
   Run this on the trusted source, with the server directory as the root.

   ```sh
   python3 scripts/verify_native_capture.py fingerprint /srv/paper
   ```

2. Record the printed SHA-256 with the server identity and capture time in a
   separately protected backup catalog. Retain that record outside the backup.
   Never establish the expected digest from the candidate restore.
3. Set `EXPECTED` from the trusted record for that capture. Check an isolated,
   frozen copy before using it, keeping the original intact.

   ```sh
   python3 scripts/verify_native_capture.py verify /restore/paper --expected-sha256 "$EXPECTED"
   ```

| Verify exit | Meaning |
| --- | --- |
| 0 | Covered files match and no recognized sidecar is present. Continue recovery review. |
| 1 | The digest differs. Keep the set offline. |
| 2 | Invalid input or a capture that could not be safely checked. Keep the set offline. |
| 3 | Bytes match but SQLite sidecars require a hold. Preserve them with the database. |

Fingerprinting includes `lanterns.db-wal`, `lanterns.db-shm` and
`lanterns.db-journal` when present. Never remove them to clear a hold. If the
trusted record is missing, the backup remains unverified. A match cannot prove
the source was quiescent, consistent or valid. This check neither opens SQLite
nor parses player data, and it never authorizes startup or compensation.

Coverage includes every regular file under `world/` and
`plugins/InfernoLantern/native-runtime/`. Other trees, file metadata and empty
directories are outside the digest. Check separately for any external saves.
The tool requires nonempty `lanterns.db`, `lanterns.db.owner`, `world/level.dat`,
a UUID-named `.dat` in `world/players/data/` and at least one nonempty region
file in each of `world/dimensions/minecraft/overworld/{region,entities}/`.
Symlinks, hardlinked files, special files and detected changes fail the check.
Limits are 100,000 entries including directories, 256 GiB total file content,
64 path components and 4,096 bytes per relative path.

For independent verification, start SHA-256 with the ASCII bytes of
`InfernoLantern/native-capture/v1` followed by one zero byte. In ascending
raw Linux path byte order, append each root-relative path's byte length as a
four-byte big-endian integer, the path bytes (slash separators, no leading
`./`) and the raw 32-byte SHA-256 of that file. Use the resulting digest as
64 lowercase hexadecimal digits.

## Offline journal inspection

Run the developer tool on an isolated copy of a stopped server's native store
directory. The directory must contain `lanterns.db` and its original
`lanterns.db.owner` marker. Preserve any sidecars with the capture. A copy with
sidecars is unavailable to this tool, so do not remove them to make it pass.

```sh
./gradlew -q offlineRecoveryInspection --args='"/path/to/copy/native-runtime" 00000000-0000-0000-0000-000000000001'
```

The inspector checks the native header, pinned schema, and SQLite integrity
through the private read-only driver. It uses the existing owner marker for
a read lock, accepts databases up to 256 MiB, and creates no files in the
capture. It reports a missing operation, the selected operation's phase, and
whether a pending operation still owns the exact frozen tower row. Append
`--locators` inside the quoted arguments to display recorded identifiers for
a supported pending recipe. Keep that output local.

- Item drop locators include the player UUID and inventory slot, the world
  UUID and chunk coordinates, and the ground entity UUID.
- Expanded administrator recovery locators include the recorded chunk, changed
  block positions, prior visual UUID and staged drop UUID. These identify where
  to look in the saved world.

The locators describe the journal's expected scope. Minecraft saves and other
custody remain unexamined. The command performs no recovery, and its output
does not establish when the copy was captured or whether the saves match.

## Recovery decision and durable phase matrix

`reconcile(operationId, port)` returns a future with a bounded generic diagnostic. Repository reads/writes run asynchronously. All inspection, revalidation and publication callbacks run through `WorldScheduler`; no world thread joins a database future. Callers keep gameplay unavailable until journals **and** unresolved physical staging/marker evidence have been assessed. Resolving one operation or receiving a terminal receipt does not grant global readiness.

| Journal/observation | Decision | Effects and durability boundary |
| :--- | :--- | :--- |
| COMPLETE or ROLLED_BACK receipt | TERMINAL, read-only | No world inspection/publication, activation, refund or replay. This is a receipt classification, not proof the current saves are consistent. |
| Unknown/legacy recipe, external removal, administrative review or unsupported state shape | ADMIN_REQUIRED | Preserve the operation and representation; do not infer a loss, adopt an archive or rewrite evidence. |
| World/chunk/player unavailable, incomplete coverage or UNKNOWN observation | WAIT | No force loading, source mutation or LOST transition. Retry requires a new observation, not replay of effects. |
| Unmatched save set, MIXED/ABSENT/unsupported physical evidence | ADMIN_REQUIRED | Absence alone is never proof of destruction. Keep journal and reservations inactive. |
| Exact BEFORE, independently matched complete scope, same owner evidence revalidated | ROLLED_BACK | Transition to RECONCILING if needed, then fresh-only guarded database rollback. Physical source must already be restored/proved; this service does not manufacture a refund or redo compensation. |
| Exact AFTER, independently matched complete scope, same owner evidence revalidated | COMPLETED | Advance INTENT/RECONCILING to EFFECTS_APPLIED if needed, then fresh-only guarded completion. Never replay the original apply callback. |
| Another journal/version/row wins | STALE | No publication or overwrite of the newer representation. Re-observe only through a new explicit call. |
| Database failure or unknown I/O outcome | UNAVAILABLE | Preserve evidence; do not retry effects or publish from an uncertain commit result. |
| Winning commit followed by failed owner publication | ADMIN_REQUIRED or STALE | Create an exact-row `reconciliation-review` intent only if that row is still current. Preserve its originating operation reference and existing stage; never overwrite a newer state. |

Every decision checks the exact operation snapshot, active-operation ownership, tower row version, generation, deployment revision and before state. A separate owner callback revalidates the physical observation and provenance before database finalization. Fresh-only `finalizeReconciliation` preserves the repository's existing completion/rollback guards but rejects terminal receipts; two coordinators cannot both interpret an old idempotent receipt as permission to publish. Existing low-level idempotent receipt methods remain available to their original callers.

The typed timed-exit recipe durably records the admitted cooldown duration. An AFTER observer proves the world effects and matching saves, and the fresh finalizer stamps the full duration from the recovery commit. A pending recipe with absent or opaque timing data remains administrative. BEFORE retains the original deadline, and terminal receipts retain their stamped deadline without replay.

Pending structure reservations retain the full before/after union through WAIT, ADMIN and failure. Verified finalization replaces it with the committed or rolled-back footprint in the same SQLite transaction. Successful database finalization is followed by an exact resolved-row read and owner publication check. Publication may only activate an already found exact stage; a failure freezes a new review without reissuing it. Compensation, completion and publication still do not form a shared transaction with independent Minecraft saves.

## Current producer and Paper support matrix

The built-in Paper port is one-shot per attempt, owner-thread-only and requires explicit coverage/provenance, authorization, effective ground-policy and existing-item admission callbacks. It reads only referenced loaded worlds/chunks, an online referenced player slot and exact ground entity identity. It never enumerates all saves, forces a chunk load, spawns an item, removes an entity, restores blocks or runs a generic old apply callback. Its bounded captured snapshot includes source bytes and current entity identity, item bytes, operation marker, position, staging/protection flags and nondecreasing ticks-lived. Provenance is rechecked with the physical snapshot and retained in the final operation evidence.

| Newly emitted recipe | Paper BEFORE evidence | Paper AFTER evidence | Remaining boundary |
| :--- | :--- | :--- | :--- |
| `item-drop` | Exact current source token/bytes in referenced slot and no target entity | Source slot empty, exact next-generation ground UUID/token/delivery operation, valid existing unavailable stage or already active representation | Source plus staged target is mixed; no automatic stage pruning. Moved/unloaded/uninspected source/target scope cannot become complete coverage by assertion. |
| `item-pickup` | Exact current ground UUID/token and empty destination slot | Ground source absent and exact resulting portable token in the referenced slot | No item is inserted or source removed by recovery. Unknown/mixed destinations require review. |
| Intentional `item-loss` | Exact original ground entity/token still present | Source absent only from an already EFFECTS_APPLIED intentional-loss operation with independently complete matched coverage | INTENT/RECONCILING absence alone remains administrative; external-removal evidence is ADMIN regardless of observed absence. |
| `fixture-item-delivery` | Proved pre-delivery empty slot | Existing exact delivery-marked bytes, or exact activated counterpart, in the referenced slot | Rollback retains the allocated generation-0 bootstrap row; no new item/identity is issued. Delivery marker is removed only from that existing item after winning completion. |
| Typed `structure-place/expand/compact/break/admin_recover` | A future full structure observation port must prove the actual original representation | A future full structure observation port must prove all named after effects | The built-in item port reports unsupported. Manifests alone do not prove old visual properties, sources, service shutdown or matched saves. Service tests use an explicit synthetic full observation. |
| Typed timed deployed exits in [Tower Health](TOWER_HEALTH.md) | A trusted full structure port proves the exact original representation and matched saves | A trusted full structure port proves the named after-effects and matched saves | BEFORE restores the original row. AFTER stamps the original admitted duration from the recovery commit and publishes once from the resulting receipt. The built-in Paper item port reports unsupported. |
| Typed compact and expanded [blast transactions](BLAST_TRANSACTIONS.md) | Trusted full structure port proves the exact original tower and no published replacement | Trusted full structure port proves original-component removal and the exact existing staged drop | Verify the explosion identity, affected manifest, HP and repair lock in the staged transition. Expanded AFTER stamps the admitted cooldown. The built-in Paper item port reports unsupported. |
| Legacy `item-place`, opaque source recipes, activation/reconciliation reviews | Not automatically supported | Not automatically supported | ADMIN; no metadata-based adoption or inferred replay permission. |

The authorization callback must compose current configuration/retirement/access/protection and recovery scope. It may not perform database I/O on the owner thread or bypass gameplay policy. A new coverage provenance value or changed physical evidence invalidates revalidation. Item lifetimes are not restarted: no `setTicksLived`, zero-age setter or replacement spawn is used. For an exact existing stage, normal lifetime/pickup policy is restored and the existing `PaperGroundItems` adapter is asked to validate/track that same entity. Native lifetime behavior across unload and independent saves remains a live gate. See [Paper's item implementation](https://github.com/PaperMC/Paper/blob/main/paper-server/src/main/java/org/bukkit/craftbukkit/entity/CraftItem.java); that online source rolls, while compilation uses this repository's pinned API.

## Completed-but-unactivated and audited cases

A crash after database completion but before activation can leave an unavailable stage with a terminal receipt. Repeating `reconcile` on that receipt intentionally does nothing. The existing loaded-item guard keeps such stages unavailable. A separately reviewed coordinator must preserve the stage and establish a new explicit review/disposition; it must not clear markers or repeatedly grant activation from the old receipt. If this service itself detects failed publication, its new review intent freezes the exact current row. Unknown or newer rows are never pulled back into the old operation.

The previously audited shared-world/database-swap evidence cannot satisfy this service's matched-save obligation. The active missing-entity loss quarantines remain administrative. Ground items belonging to archived scenario stores cannot be adopted into the active store or automatically pruned. The archived PORTABLE row whose item was cleared is not a journaled loss or proof of cleanup. The archived effect-denial pending pickup is a separate history and must not be merged with active loss operations. Four terminal LOST rows remain lifecycle history, not pending quarantine. Uninspected containers/dimensions remain UNKNOWN. A new snapshot can preserve the present inconsistency but cannot reconstruct an uncaptured consistent past. No live administrative recovery plan is approved or executed here.

## Verification and remaining integration

The [disposable item-drop fixture](ITEM_RECOVERY_ACCEPTANCE.md) is an opt-in
Paper integration check. It pairs a real saved player slot and selected
entity record with the exact journal and exercises the recovery service on
copies. Its capture and custody scope are specific to the synthetic case.

Local verification uses real temporary SQLite databases, fault-injection triggers that share the private driver, a controllable owner scheduler and strict API doubles executing the Paper port. It covers each pending phase, independent-save order models, incomplete/unmatched/missing states, exact operation/version checks, multiple coordinators, fresh finalization, SQL failure/reopen, source change, unload, close, terminal no-replay, post-completion review, newer-row preservation, reservation retention/release, strict envelopes, actual producer emission and existing stage age/marker behavior. These tests are not a Paper process, save scanner or live compatibility result.

Before #11/G1 acceptance, integrate an independently reviewed source/save coverage provider and readiness coordinator. Prove each automatic case with matched independent database, world, entity, player and container save sets. Extend the interruption and observation coverage across the supported structure, inventory and service operations. Unknown legacy and actual audited cases need a separately reviewed evidence-based administrative plan. Do not publish private identifiers, coordinates, host paths, raw databases, full logs or unsanitized save dumps in the evidence.
