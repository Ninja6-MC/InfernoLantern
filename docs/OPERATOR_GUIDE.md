# Operator guide

Use this guide to try a development build on **Paper 26.3 build 249 with Java 25**.
The first run below exercises delivery, placement and pickup on a direct Java
server. Use a disposable world. Custom Bedrock interactions remain gated until
the exact pack stack and mappings can be confirmed for the current connection.

**Repair before testing expansion.** New awards have zero HP. Configure at
least one repair resource. On stock Paper, select an accepted inventory stack
and choose **Deposit and repair**. The menu shows the exact cost and health gain.

## First lantern on stock Paper

1. [Build the plugin](BUILD.md), copy the verified JAR from `build/libs` into
   `plugins/`, start Paper once and stop it. Work in `plugins/InfernoLantern/`.
2. Extract `resource-packs/infernolantern-generic-java.zip` from that same JAR.
   Verify the archive against the bundled `SHA256SUMS` and serve it unchanged
   over HTTPS. Only enable direct Java delivery if the whole connection path
   is free of proxies, Geyser and other bridges.
3. Create `catalog.yml` beside `config.yml`. Copy the complete YAML example
   from [Native catalog startup](CORE_RUNTIME.md#startup-and-reload). It defines
   variant `example` with the bundled Ember models. Keep that ID for this test.
   Under the variant, add `repair: {resources: {"minecraft:iron_ingot": 10}, cooling-ms: 3000}`.
4. Edit the existing `native-catalog` section of `config.yml` to match the
   following settings. Replace the example URL. Keep prototype modes disabled.

```yaml
native-catalog:
  enabled: true
  compact-gameplay:
    enabled: true
    protection-mode: stock-paper
    protection-provider: ""
    campaigns:
      welcome:
        variant: example
        quantity: 1
  java-pack:
    direct-java-only: true
    mode: default
    url: "https://assets.example.invalid/infernolantern-generic-java.zip"
```

5. Restart. Run `/ilantern status` and check both catalog publication and
   gameplay availability. If only the catalog is ready, check the Java URL,
   protection mode and nonempty campaign mapping in the startup configuration.
6. Join, load the pack and leave an empty storage slot. As an administrator,
   run `/ilantern award welcome <player>` with the exact player name.
   Right-click a supported surface with the lantern. Leave air above the base
   for the drop. Break the compact base and walk over the drop to retrieve it.

### When delivery stays pending

A campaign ID and recipient UUID identify one award. A named offline recipient
must already be known locally. For offline, full inventory or missing pack
readiness, correct the condition and repeat the **same command**. Each attempt
can advance one item. Wait for save confirmation before advancing a larger
quantity. A new campaign ID starts a separate award.

The store reserves the entire requested quantity against its **256 registered
units** at registration. Pending, paused and delivered units all count. A retry
uses the original reservation. An independently confirmed initial item can
move into storage or be gifted before first placement. A later pickup can move after its own save acknowledgment. Stock startup
checks the recorded slot for unwitnessed pickups and compensated placement.
See [award custody and the optional location service](CAMPAIGN_AWARDS.md#saved-custody-after-a-move-or-gift).

## Who can act

`/ilantern` is the alias for `/infernolantern`. The parent
`infernolantern.admin` defaults to operators and grants all four admin children
below. Each child defaults to false on its own.

| Command | Permission | Effect |
| --- | --- | --- |
| `status` | `infernolantern.admin.status` | Inspect startup and gameplay readiness |
| `reload` | `infernolantern.admin.reload` | Validate and publish the catalog |
| `award <campaign> <player>` | `infernolantern.admin.award` | Register or resume delivery |
| `override on`, `off` or `status` | `infernolantern.admin.override` | Manage override on this player connection |

For native use, check `infernolantern.use` (default true), the variant's
optional permission and the current world and protection rules. Possession
grants no permissions. Right-click the base with an unmarked item to open
the controls. The [full access matrix](NATIVE_ACCESS.md) covers exceptions.

| State | Action | Who and when |
| --- | --- | --- |
| Portable | Place | Eligible holder with active variant and valid footprint |
| Compact | Break or repair | Eligible player with protection approval and applicable payment checks |
| Compact | Expand | Eligible player with enough HP and clear space inside one loaded chunk after cooldown |
| Expanded | Switch light or Defence, compact or repair | Controller or enabled override, subject to action checks |
| Expanded | Recover directly | Enabled override and recovery authorization |
| Held | Resume a qualifying repair | Original contributor and placer under the restart conditions below |

Expansion makes the expander the controller. Compaction clears the controller
and starts the expansion cooldown. Compact bases retain preferences and stay
inert. Override can bypass the expansion cooldown and controller restriction.
It cannot waive the HP threshold, external protection, payment or repair
cooling. Disconnect clears override.

## Configure features

- **Protection.** Select `stock-paper` with an empty provider for built-in
  checks. For claim-aware decisions use `named` and the exact plugin name
  supplying `PaperNativeAccess.PhysicalAccess`. Missing or ambiguous named
  service registrations block the affected action. Verify claim integrations
  against the deployed versions. See [blast protection](BLAST_TRANSACTIONS.md)
  and [fluid and terrain rules](FLUID_POLICIES.md).
- **Repair.** Configure `repair.resources` and `repair.cooling-ms` per variant.
  On stock Paper use **Deposit and repair** and **Claim repair refund**.
  With named protection, **Confirm repair** requires one `PaperRepairSlotProvider`.
  Select a storage stack, adjust the count and verify the cost and HP gain.
  Reopen stale quotes. See [repair](RESOURCE_REPAIR.md)
  and [health and cooldowns](TOWER_HEALTH.md).
- **Defence.** Ordinary zombies are the supported combat target. Enable
  Defence and specify `mode`, `range`, `damage` and `interval-ticks` under
  `zombie-combat`. Omission disables combat. See [combat settings](ZOMBIE_COMBAT.md).
- **Worlds and retirement.** Apply filters separately to placement, expansion,
  lighting and Defence. Empty allowlists reject all and deny rules win.
  Removing a variant or changing its ID retires the old definition and pauses
  its awards. Restore the original compatible ID to reactivate. An empty
  `variants: {}` retires every variant. Use `/ilantern reload` after editing
  [catalog settings](CONFIGURATION_CATALOG.md). Invalid candidates preserve the
  previous publication. Changes to `config.yml` need a restart.
- **Textures.** For an [operator override](RESOURCE_PACKS.md#override-example),
  select `mode: stacked`, copy the verified generated archive to
  `java-override.zip`, enable `local-override` and host identical bytes at
  `override-url`. Keep the base URL. Both requests must succeed on this
  connection. [Combined delivery](RESOURCE_PACKS.md#enable-server-managed-combined-java-readiness)
  requires a named owner that supplies exact receipts.

## If startup holds a repair or store

Check `/ilantern status` and startup logs before retrying. For a held expanded
repair with matching saved debit and world records, the original contributor
must also be the recorded placer. On authenticated online-mode stock Paper
with direct bundled Java delivery, that player can load the pack and
right-click the affected lantern under current repair permissions. Keep the
payment slot unchanged. Successful recovery applies the recorded HP once
without a second debit. This path recovers an existing recorded debit. For a new stock payment, use
**Deposit and repair**.

If evidence is missing or changed, leave the hold intact. Stop the server
before inspecting a copy. Preserve the entire native directory, including
`native-runtime/lanterns.db`, owner marker and any sidecars, together with the
worlds and player files. Never clear a hold by removing a journal or replacing
one player's file. Use [offline backup verification](RECONCILIATION.md#offline-backup-verification)
and restore the matched stopped-server set together. See [startup limits and
storage](CORE_RUNTIME.md#storage-and-shutdown) for unsupported or ambiguous saves.
