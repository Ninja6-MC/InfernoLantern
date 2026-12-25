# Inferno Lantern

A configurable lantern that unfolds into a defensive tower.

Inferno Lantern is a Minecraft server plugin in development. Players place a compact
1 x 1 x 1 base, restore its health with configured resources, and expand it when
health, space, and cooldown requirements are met.

## Features under development

- Independent lighting and defence controls, with configurable feature availability.
- Beam attacks against supported hostile mobs.
- Resource-based repairs, persistent health, and expansion cooldowns.
- Configurable variants, permissions, world rules, and water/lava behaviour.
- Customizable models and resource packs, with Java and Geyser/Bedrock compatibility
  to be verified during development.

## Development Status

The opt-in native runtime targets Paper 26.3 build 249 and Java 25.
Start with the [operator guide](docs/OPERATOR_GUIDE.md) for direct Java setup,
award delivery, permissions, recovery and current limits. Stock Paper supports
initial awards and compact placement. Paying for repairs requires a compatible
slot service. Bedrock interactions and release readiness remain pending.

## Design

- [Requirements](docs/REQUIREMENTS.md)
- [Technical solution and validation gates](docs/SOLUTION.md)
- [Interface decisions and test targets](docs/INTERFACES_AND_TEST_TARGETS.md)
- [Rendering and interaction feasibility evidence](docs/RENDERING_EVIDENCE.md)

See the [build guide](docs/BUILD.md) to produce and verify a development JAR.

## Runtime references

- [Startup and storage](docs/CORE_RUNTIME.md), [catalog](docs/CONFIGURATION_CATALOG.md)
  and [access checks](docs/NATIVE_ACCESS.md)
- [Resource packs](docs/RESOURCE_PACKS.md), [campaign awards](docs/CAMPAIGN_AWARDS.md)
  and [item lifecycle](docs/ITEM_LIFECYCLE.md)
- [Structure transitions](docs/STRUCTURE_TRANSITIONS.md), [tower health](docs/TOWER_HEALTH.md)
  and [repair](docs/RESOURCE_REPAIR.md)
- [Zombie combat](docs/ZOMBIE_COMBAT.md), [blast damage](docs/BLAST_TRANSACTIONS.md)
  and [fluid policies](docs/FLUID_POLICIES.md)
- [Storage and journal](docs/REPOSITORY_AND_JOURNAL.md),
  [reconciliation](docs/RECONCILIATION.md) and [item test brief](docs/ITEM_LIVE_TEST_BRIEF.md)

## License

GNU General Public License v3.0. See [LICENSE](LICENSE).
