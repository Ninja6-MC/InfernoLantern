# Lantern Blast Transactions

The native Paper runtime can route a witnessed stock block explosion or exact
evidence from a named integration into the guarded damage-and-drop transaction.
The reserved-block guards stay active when no usable proof is available.

## Exposure and protection

An authorized caller supplies one complete observation for the same native explosion,
including an exact explosion identity, world, the affected authoritative component IDs
and one applicable raw damage amount for the whole lantern. The component list is an
exposure proof, independent of a protection provider's outcome. Use the physical
representation of each candidate tower to prove which of its components were exposed.
Only owned entities and actual owned block replacements can supply exposure. Clearance
reservations over unchanged terrain or empty cells still protect placement boundaries,
but they are ineligible as affected components.
A missing damage callback, a filtered block list, or nearby explosion coordinates alone
cannot prove complete exposure, damage, or permission. Incorrect owners, unknown
components, incomplete or uncorrelated evidence are ineligible. The service neither
loads chunks nor discovers blasts globally.

The default respects protection. Each affected component needs an explicit current
decision. If any applicable decision denies the effect, the whole lantern stays intact
with its original HP and no item drop. Configured tower-only override may ignore an
explicit denial if physical ownership and mutation authority are independently proved.
Unknown decisions always withhold admission. The owner rechecks current evidence before
staging, applying, verifying and committing. A revocable permit carries the last
authorization to the SQLite commit boundary. Restoration has its own current physical
authority, and compensation can restore only exact changes owned by the operation.

For exact integrations, the runtime observes the final block and entity explosion callbacks and passes
the exact event object and current tower projection to the single enabled
`PaperBlastProvider` registered by the configured protection plugin. The provider
must correlate the native invocation across its observations, name only the exposed
owned blocks and entities, and supply the applicable damage and explicit variant
multiplier and protection policy. A rechecked component decision and a revocable
physical-authority permit are required for transaction admission and settlement.
New registrations, removal, or disabling of the configured blast provider revoke
proofs captured under the previous registration before they can commit. Distinct
invocations wait in capture order for the same deployment. The bounded queue drops
duplicate IDs and expires observations that could not start within five seconds.
A cancelled event contributes a denial. The tower-only override may accept explicit
denials only with independent authority to mutate the owned effects.

## Stock Paper

A block-destroying `BlockExplodeEvent` or `EntityExplodeEvent` can supply one stock
Paper observation per invocation. The runtime reads the initial block list at
`LOWEST` and the list after other mutating handlers at `HIGHEST`, immediately
before its reservation guard removes protected coordinates. The `MONITOR`
handler verifies consistent cancellation and reservation filtering without
editing the event. If listener ordering or registration changes obscure either
boundary, the event supplies no stock proof. The stock path does not join
separate damage callbacks, estimate damage from yield, or use blast proximity.

A surviving final-list entry must match the current placed manifest and its
physical block state. Unchanged terrain, empty clearance, entity-only
exposure, and ambiguous observations leave the lantern unchanged. Filtered
owned blocks count as denials when another owned block supplies a final-list
witness. A cancelled callback contributes an explicit denial. The tower's
override can accept these denials only while independent mutation authority
remains current. The guard removes only reserved coordinates and never
changes global cancellation.

Stock Paper applies 1 base HP per qualifying blast regardless of how many
components were affected. Optional variant settings in the native catalog:

```yaml
blast:
  damage-multiplier: 1.0
  respect-protection: true
```

A zero multiplier still permits the existing damage-and-drop transition with
unchanged HP. Setting `respect-protection` to false enables the lantern-only
override.

A server that does not require claims authorization can explicitly select
`native-catalog.compact-gameplay.protection-mode: stock-paper` and leave
`protection-provider` empty. The built-in mode uses Paper event decisions and
rechecks the current, loaded footprint before applying or committing an exit.
The default named mode requires a provider. For that mode to use stock exposure,
the configured service supplies current component decisions and separate
remove/restore authority with a revocable permit through
`PhysicalAccess.stockBlastAuthority`. Missing authority leaves the lantern
unchanged. When the configured plugin registers exact blast evidence, the
exact path remains authoritative, including when its proof is unavailable or
ambiguous.

The compact and expanded projections both have a physical iron base. The stock
rule applies only if Paper includes a physical owned block in the final list
after protection filters.

## Transaction and recovery

One deterministic ID binds the explosion, world and tower. The request also binds the
current row version, item generation and deployment revision. Physical effects stage an
unavailable compact item before durable admission. After exact admission, the adapter
restores the original blocks and quiesces the recorded visual components, then verifies
the world effects. A successful commit deducts the finite nonnegative configured
multiplier times the applicable blast damage, clamped to zero. The new ground
representation preserves identity and switch preferences and advances generation and
deployment revision. A permitted blast still drops the lantern when its resulting HP is
positive or the multiplier is zero.

Expanded exit clears the controller and starts the full configured cooldown at the
verified durable exit. Compact exit preserves its existing expansion timestamp.
Actual reductions of stored HP extend the existing repair lock to the later of its
current expiry and the configured cooling deadline. Zero applied damage or absent
cooling preserves the lock. Managed definitions supply the validated repair duration.
Receipt lookup never replays a drop or extends the timer. A competing transition can
acquire the row only once. The world-owner adapter
activates the exact staged item only after commit, removes owned visual components and
releases their reserved footprint. External edits are kept intact.

The structured journal evidence preserves same-explosion provenance and the admitted
damage policy. Trusted matched-save structure recovery can restore exact BEFORE or
finalize exact AFTER. For an interrupted expanded exit whose historical time cannot be
proved, the full admitted cooldown starts at the verified recovery commit. Unknown
physical outcomes remain pending. The default Paper recovery port still has no
blast-aware matched-save observation.

The owner stages the drop outside the still-solid base after the native explosion
callback returns. Publication ends staging invulnerability. A later blast can
damage or consume a published drop through the normal ground-item policy. Damage
uses the current loaded chunk of the exact tracked drop for removal and preserves
its original delivery chunk in the journal. Distinct damage callbacks received
during the same custody read apply in order to the exact published item. The
first lethal hit admitted by the exact delivery receipt supplies the loss cause.
A maximum-HP reload preserves that delivery when the native migration records
prove each intervening version and retain the exact ground representation. A
verified blast-loss receipt retains the delivered award and places a subsequent
startup on review hold, consistent with other intentional native ground losses.

## Verification

Local tests exercise the stock exposure and protection rules, catalog
compatibility, exact named registration, mixed protection, incomplete evidence,
timer and HP calculation, replay, simultaneous defeat, and compact and expanded
blast custody across compensated attempts, restart and pickup. Paper effects are
tested against strict API doubles. On the pinned server, exercise final block
filtering and cancellation, unknown authorization, the lantern-only override,
unrelated blast effects, entity-only exposure, both forms, simultaneous lethal
callbacks, chained blasts, and incidental Wither spawn exposure. Verify clean
pickup and restart, including removal of the base and visual with no collision
artifacts. This path grants no direct boss combat support.
