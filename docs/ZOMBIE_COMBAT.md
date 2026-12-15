# Ordinary Zombie Combat

Native catalog gameplay registers the ordinary-zombie combat service for loaded,
expanded deployments with an explicit per-variant `zombie-combat` policy. The separate
prototype retains its own opt-in path. The recorded
[zombie feasibility run](ZOMBIE_PROTOTYPE.md) applies to its original fixture.

## Eligibility and target ownership

Configure all four `zombie-combat` fields on a Defence-capable variant. Set `mode` to
`normal`, `retaliation`, or `priority`, `range` to a finite positive distance of at
most 120 blocks, `damage` to a positive value representable as a native float, and
`interval-ticks` to a positive integer. The expanded geometry needs at least three
vertical voxels. The proxy occupies the two manifested cells above its base, with the
second cell used for the attack-head fluid check. Omitting the section leaves combat
disabled with no implicit balance settings.

Use `native-catalog.compact-gameplay.protection-mode: stock-paper` on servers that
explicitly select built-in authorization. It checks the current loaded world, border,
footprint, components, and native Paper targeting and damage vetoes. Named protection
uses the configured `PhysicalAccess` service with current autonomous `DEFENCE` at the
tower and mob cells, `DAMAGE` for incoming melee, and `DEFEAT` for physical compaction.
Unavailable or ambiguous named authority blocks the action. Paper's event decisions
still apply. Verify named-provider behavior against the exact deployed build.

Defence can continue while a controller is offline. A known eligibility loss suspends
Defence while preserving deployment, the controller and both saved switches. The access
binding distinguishes offline status from a known denial and reports unknown eligibility
as unknown. The service treats an unknown decision as unavailable. Catalog publication,
retirement, the saved Defence switch, fluid, integrity, positive HP, and world restrictions
must still permit the action.

Initial candidates are ordinary adult zombies. Retain a reachable current target. When
acquiring, sort by squared distance and then zombie UUID within the complete loaded set.
Attack admission requires range, loaded line of sight and explicit protection permission.
Each tower owns at most one lease and each zombie at most one tower lease. Leases bind the
tower's item generation, deployment revision and exact proxy and zombie identities.
Processing checks a bounded number of tracked deployments, candidates and asynchronous
operations per tick. A candidate query over budget is unavailable for that pass. The
adapter conservatively checks the loaded chunk rectangle along the ray, with a fixed
work budget of 256 chunk checks. It loads no chunks.

| Mode | Native targeting |
| --- | --- |
| Normal | The zombie retains its ordinary target behavior. Acquisition of the combat proxy is denied. |
| Retaliation | Permit native `TARGET_ATTACKED_ENTITY` following positive, uncancelled beam damage under the exact lease and current target permission. |
| Priority | Dispatch a Paper target request before assigning the selected zombie's target. Honor cancellation and replacement, recheck current authority, and own the target only after the native setter confirms it. |

Release an owned retaliation or priority target after 200 ticks without a valid native
melee event. Repeated outgoing beam hits do not postpone that timeout. The released
zombie is excluded while still reachable, until the next timeout replaces that exclusion
or a fresh deployment registration begins. Release clears only the exact owned target.
The owner loop rechecks current target permission and releases the owned target if it is
lost. If another target is selected, that event revokes the lease while leaving the
external target alone. The installed guard must be the last enabled mutating listener
for target events. When a later mutator makes the order ambiguous, InfernoLantern makes
its owned proxies untargetable before that listener runs and retires them. The monitor
also checks the final target against the exact admitted proxy. If a listener in Paper's
dispatch snapshot supplies a different owned proxy, InfernoLantern retires that proxy
without editing the event. Unrelated targets remain available, and combat can retry
the same deployment when the guard is last again.

## Damage and repair

The Paper adapter stages a nonpersistent, silent, invisible adult villager inside the
confirmed deployed geometry. It protects the proxy from damage, potion, fire, knockback,
conversion, teleport and interaction effects. Unload and shutdown release exact owned
targets and proxies, and entity-load cleanup removes stale combat-tagged proxies. No
terrain changes are needed to spawn or release a combat proxy.

The beam uses an explicit native `MOB_ATTACK` damage source with the proxy as both the
direct and causing entity. The plugin supplies no player attacker, kill attribution,
ignition or damage-over-time. Existing vanilla credit for an independent real player hit
is unaffected. After the exact uncancelled positive outgoing damage event, the adapter
attempts a twelve-point particle beam. A visual failure does not change the attack result.

Incoming melee requires a direct native zombie attack, an exact current lease, owned
target, current targeting and melee permissions, and a positive pre-shield final damage
value.
The shield captures the exact lease after enabled damage mutators at HIGHEST and zeros
native proxy damage. MONITOR requires an unchanged handler order, an uncancelled event,
and a still-zero native result. If another mutating listener runs after the shield,
the native mode cannot prove the pre-shield melee result and leaves tower HP unchanged. The exact event can deliver
one melee observation. A bounded deployment queue serializes accepted observations.
An unrelated target replacement closes the native lease to new hits. A hit already
accepted against the same deployment can settle after fresh protection checks. Deployment
changes, source-zombie removal or unload, and permission denial revoke pending damage. A damaged tower uses
the existing authoritative health, repair cooling and defeat compaction path.
Provider-native modifications after the proxy shield and external direct entity/health
edits require independent compatibility tests.

Repair uses a revocable idle permit. Acquiring a lease revokes the previous idle permit,
and a successful beam records existing attack cooling through the repository. An
uncertain cooling write suspends combat and keeps deployed repair closed for that identity
in the current service, including after re-registration. The native route restores
completed cooling receipts on restart. An abrupt stop after confirmed outgoing damage
and before the cooling write can leave the prior repair deadline. Recovery does not
replay the world attack. This interval is part of #27 recovery validation.

## Acceptance boundary

Local tests exercise real temporary SQLite state and Paper API doubles. Native Paper event
ordering, protection-provider cancellation and modifications, proxy reach/collision, target
priority and external replacement, sustained damage and cooling, world/chunk lifecycle,
and Java/Bedrock visuals still need live evidence on a separately authorized environment.
Skeletons, witches, bosses, PvP and explosion handling are outside this implementation.
