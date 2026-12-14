# Lantern Blast Transactions

The native Paper runtime can route exact blast evidence from the configured named
protection plugin into the guarded damage-and-drop transaction. A server without
a compatible evidence provider keeps its existing reserved-block guards.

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

The runtime observes the final Paper block and entity explosion callbacks and passes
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

The public pinned Paper events expose a mutable block list and an optional explosion
source but no invocation identifier shared with damage callbacks or raw tower damage
for a block-only hit. A filtered list cannot prove missing exposure. This integration
does not infer damage from event yield or approximate an explosion from coordinates.
A provider must supply the missing evidence from its pinned integration and its
explicit damage policy. Its absence, duplicate registrations, or incomplete evidence
leave the tower protected. The native guard removes only reserved cells from the
vanilla block list and never changes global cancellation or unrelated effects.

## Transaction and recovery

One deterministic ID binds the explosion, world and tower. The request also binds the
current row version, item generation and deployment revision. Physical effects stage an
unavailable compact item before durable admission. After exact admission, the adapter
restores the original blocks and quiesces the recorded visual components, then verifies
the world effects. A successful commit deducts the finite nonnegative configured
multiplier times the applicable blast damage, clamped to zero. The new ground
representation preserves identity and switch preferences and advances generation and
deployment revision. A permitted blast still drops the lantern when its resulting HP is
positive or the multiplier is zero. The implementation makes no new balance choice.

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

Local tests exercise exact named registration, mixed protection, incomplete
evidence, timer and HP calculation, replay, simultaneous defeat, and compact and
expanded blast custody across compensated attempts, restart and pickup. Paper
effects are tested against strict API doubles. Live evidence still needs an approved
producer on the pinned server. Exercise provider filtering and cancellation,
one loss or item per tower, an independent chained blast, cleanup of the physical
base and visual, and incidental Wither spawn exposure. This path grants no direct
boss combat support.
