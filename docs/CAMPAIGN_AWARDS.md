# Administrative Campaign Awards

The administrative interface is `/infernolantern award <campaign> <player>`, also available
through `/ilantern`. It uses the existing `infernolantern.admin.award` permission. Recipient
lookup accepts an exact online or locally cached player name and records the resolved UUID.
It does not query a remote service or route an award to a partial name match. An uncached
offline recipient can become known by joining before the administrator submits the award.

## Definition and retries

The shared runtime supplies an explicit mapping of campaign IDs to variant and quantity.
Set the mapping under `native-catalog.compact-gameplay.campaigns` for the native
Paper runtime.

```yaml
welcome:
  variant: ember
  quantity: 2
```

A campaign ID and recipient UUID identify one award. The first committed registration
captures variant and quantity. Revising or removing the campaign does not replace that
receipt. Repeat the same command for a pending receipt; use a new campaign ID for an
additional award. Missing or unknown managed variants cannot supply new items.

An offline recipient or a full inventory stays pending without allocating a tower.
A removed catalog variant places its awards on a durable catalog-owned hold. Restoring
the same managed variant lifts that hold. Delivery remains bound to current catalog and
item readiness even for a previously registered award. Bounded pending queries also let
a future shared runtime resume a known recipient on a fresh inventory opportunity.
Initial delivery uses empty storage slots only. It does not spill to the ground.
Existing ground recovery, gifting, and permission assignments use their own policies.
Awarding or receiving the item confers no permissions.

## Delivery and interruption

Each award allocates and journals at most one current tower at a time. The fresh
transaction links a dormant zero-HP, generation-zero identity, captures the exact
recipient connection and slot proof, and reserves the attempt. A proved no-write outcome
rolls back the attempt and retains the dormant identity for a retry. A retry never creates
a second identity for that position in the award.

The Paper inventory port writes a single unavailable item with its operation marker and
checks the exact stored bytes. Only the winning current-catalog transaction can commit
generation one and authorize a fresh activation. The owner rechecks the connection,
readiness, exact slot bytes and durable tower observation before replacing the stage with
the prepared active item. Every new tower has zero HP and no controller. The existing
item identity codec supplies one non-stackable representation.

Live activation leaves the receipt pending. It does not acknowledge a save or allocate the
next item. A runtime binding must prove that its native fence protects each exact stage
and active delivery from use, slot movement, transfer, death loss and dropping while the
receipt remains unresolved. The binding must restore that protection from outstanding
receipts before admitting interactions after reconnect or restart. A missing fence prevents
stage and activation. An empty or changed slot cannot serve as proof of delivery. The
repository also prevents ordinary item mutations and tower writes while the outstanding
delivery owns the tower.

An explicit owner binding can register `PaperAwardSaveFence` and await its complete
outstanding-delivery projection before admitting new deliveries. This includes paused,
in-progress and completed receipts awaiting acknowledgment. A failed, stale or oversized
projection keeps marked-item interactions held during bootstrap. Once installed, the Paper
listener holds staged items and the identities of outstanding deliveries through ordinary
inventory actions, hand swaps, transfer, use, pickup and dropping. It blocks recipe-book
autofill that might move a held ingredient and excludes held items from ammunition selection.
Unrelated ordinary items remain usable. A delivery write still requires the exact recipient connection and
slot evidence. The runtime can refresh this projection after a durable disposition to
release its pin.

During death processing, the listener asks Paper to keep a held item when the drop matches
a unique inventory stack. It leaves the world's existing inventory rule in place. Only
an observed exact item in the same slot can qualify as continuation. If that cannot be
observed, the receipt stays held for inspection. The fence leaves all item movement and
reissue decisions to their existing guarded paths. Direct inventory edits by other plugins are outside these event hooks.

A SQLite commit and a Minecraft player save are independent. The Paper inventory adapter
supplies no durable witness. A live slot read, an operation receipt or a return from
`Player.saveData` cannot prove that the exact item survived the save boundary. If the process
stops after live activation, startup reinstalls the fence for the same outstanding
item. Repeat the award command while the recipient is connected and pack-ready.
The runtime can acknowledge the exact active item after matching its saved slot,
or recover the exact staged item in place. Before commit, a verified empty saved
slot and absence of the award identity let the next attempt reuse the dormant
identity. A missing or mismatched committed item stays held for inspection.

A trusted reconciliation binding can read the exact completed receipt and submit fresh
matched evidence from an independently inspected durable player checkpoint. The
checkpoint must cover the recipient's exact active item in the recorded slot and match
the current operation and tower versions. The binding supplies the checkpoint hash and
must revoke the proof if its coverage ceases to be current before commit. Setting the
coverage value alone establishes no evidence. Acknowledgment changes only the durable
receipt. It never activates or replays an item, does not lift a retirement hold, and
does not automatically issue the next item. After acknowledgment, a new explicit
opportunity may resume the remaining quantity.

## Schema and runtime boundary

Schema 5 adds the campaign progress table when a repository opens, including the existing
item harness. It does not adopt historical award rows, modify their quantities or issue
items. Older builds reject the future schema. Preserve the evidence before considering
migration and do not open preserved test data with this candidate for live acceptance.

The [native Java compact mode](CORE_RUNTIME.md#native-java-compact-flow) binds the
command to its configured campaigns. It uses the published catalog,
Java pack readiness, the Paper inventory fence, and an independent player-save
reader on the pinned Paper build. Catalog-only and prototype modes leave campaign
awards unavailable.

For stores with multiple award items, startup verifies the award ledger alongside
any player-slot or world custody that still requires separate evidence. It
retains required recipient login fences and verified world chunks until the
gameplay owner registers all matched placements and drops. When towers reused a cell, the last verified release supplies its
exact restored terrain. Conflicting historical releases without an authoritative
order hold the store for inspection. Structurally verified unresolved deliveries
stay pinned while settled custody resumes.

Native startup and the award fence cover at most 256 registered units in one
store. Each new campaign/recipient registration reserves its full quantity
against that capacity in SQLite before any inventory change. Pending, paused,
and delivered receipts all count. Retrying an existing receipt uses its original
quantity and requires no additional capacity. After each exact save
acknowledgment, repeat the command to resume any remaining quantity.

### Saved custody after a move or gift

On stock Paper, after an initial award is independently acknowledged, it can
move between inventories or into a container before its first placement. The
confirmed delivery stays recorded across restart without requiring the original
slot. Placing the lantern still requires the current tower identity and
generation, an authorized player, and the exact held stack. At most one
placement can advance that generation. The receipt never reissues the item if
it is missing or destroyed.

Interrupted deliveries still need exact save evidence. After a tower has been
placed and retrieved, or a placement has been compensated, the stock startup
check still requires the recorded portable slot and matching world evidence.

Servers that require complete whereabouts evidence can set
`native-catalog.compact-gameplay.portable-award-provider` to the name of the enabled
Paper plugin that registers the `PaperPortableAwardProvider` service. The provider must
have its capture ready by the native startup check. When configured, the service is required
for settled portable awards, including awards still in their original slots.

The service matches the exact native database digest and current tower rows to a single
independently captured view of player inventories, ender storage, world containers, and
world entities. Capture coverage includes offline players, unloaded regions and nested
storage. It reports every occurrence by tower identity, including stale generations and
conflicting item bytes. The provider retains a custody lease through gameplay handoff and
withdraws it if storage changes, evidence is incomplete, or the scope cannot stay fenced.

A complete capture can verify a gift in a different player's slot or a transferred item in
a container. Missing, stale, and ambiguous provider evidence keeps startup held.
