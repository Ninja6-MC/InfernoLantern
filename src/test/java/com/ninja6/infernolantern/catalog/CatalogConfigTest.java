package com.ninja6.infernolantern.catalog;

import com.ninja6.infernolantern.combat.ZombieCombat;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.ninja6.infernolantern.catalog.CatalogConfig.*;
import static com.ninja6.infernolantern.catalog.CatalogTestSupport.*;

class CatalogConfigTest {
    @Test void defaultsOverridesAndDurableCodecsAreImmutable(){
        var lightOnly=variant();lightOnly.put("capabilities",Map.of("defence",false));var config=config(Map.of("one",lightOnly,"two",variant()));config.put("capabilities",Map.of("light",false));
        Candidate candidate=CatalogConfig.parse(config);assertFalse(candidate.variants().get("one").lightAvailable());assertFalse(candidate.variants().get("one").defenceAvailable());assertTrue(candidate.variants().get("two").defenceAvailable());assertEquals(50,candidate.variants().get("two").expansionPercent());
        assertEquals(candidate,CatalogCodec.candidate(CatalogCodec.candidate(candidate)));for(Definition d:candidate.variants().values())assertEquals(d,CatalogCodec.definition(CatalogCodec.definition(d)));
        assertThrows(UnsupportedOperationException.class,()->candidate.variants().clear());lightOnly.clear();assertEquals(2,candidate.variants().size());
    }
    @Test void selectorContractDistinguishesAbsentEmptyDenyAndIntersection(){
        WorldRef here=world();Selector byId=Selector.parse("uuid:"+here.id()),byName=Selector.parse("name:"+here.name());
        assertTrue(WorldRule.unrestricted().allows(here));assertFalse(new WorldRule(List.of(),List.of(),null).allows(here));
        assertFalse(new WorldRule(List.of(byId),List.of(byName),null).allows(here));assertFalse(new WorldRule(List.of(byId),List.of(),Set.of(Dimension.NETHER)).allows(here));
        assertTrue(new WorldRule(List.of(byId),List.of(),Set.of(Dimension.OVERWORLD)).allows(here));
        var renamed=new WorldRef(here.id(),"renamed-world",Dimension.OVERWORLD,false);assertTrue(byId.matches(renamed));assertFalse(byName.matches(renamed));
        var replacement=new WorldRef(UUID.randomUUID(),here.name(),Dimension.OVERWORLD,false);assertFalse(byId.matches(replacement));assertTrue(byName.matches(replacement));
        assertFalse(new WorldRule(null,List.of(),Set.of(Dimension.CUSTOM)).allows(new WorldRef(here.id(),here.name(),Dimension.CUSTOM,false)));
        assertTrue(new WorldRule(null,List.of(),Set.of(Dimension.CUSTOM)).allows(new WorldRef(here.id(),here.name(),Dimension.CUSTOM,true)));
        assertFalse(new WorldRule(null,List.of(),Set.of(Dimension.OVERWORLD)).allows(new WorldRef(here.id(),here.name(),Dimension.UNKNOWN,false)));
    }
    @Test void parserPreservesExplicitEmptyAndPerActionPolicies(){
        var v=variant();v.put("world-rules",Map.of("place",Map.of("allow-worlds",List.of()),"light",Map.of("allow-worlds",List.of("name:"+world().name()),"deny-worlds",List.of("uuid:"+UUID.randomUUID()),"allow-dimensions",List.of("overworld"))));
        Definition d=CatalogConfig.parse(config(Map.of("test",v))).variants().get("test");assertFalse(d.worlds().get(Action.PLACE).allows(world()));assertTrue(d.worlds().get(Action.EXPAND).allows(world()));assertTrue(d.worlds().get(Action.LIGHT).allows(world()));
        assertEquals(d,CatalogCodec.definition(CatalogCodec.definition(d)));
    }
    @Test void strictInputRejectsUnknownInvalidOrInventedBalance(){
        for(Object bad:List.of(Double.NaN,Double.POSITIVE_INFINITY,0,-1)){var v=variant();v.put("maximum-hp",bad);assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",v))));}
        for(Object bad:List.of(16,-1,1.5,"15")){var v=variant();v.put("light-level",bad);assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",v))));}
        var missing=variant();missing.remove("expansion-cooldown-ms");assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",missing))));
        var unknown=variant();unknown.put("ligth-level",15);assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",unknown))));
        assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("prototype.item-fixture",variant()))));
        assertThrows(IllegalArgumentException.class,()->Selector.parse("uuid:1-1-1-1-1"));assertThrows(IllegalArgumentException.class,()->Selector.parse("name:"));
        var worlds=variant();worlds.put("world-rules",Map.of("defence",Map.of("allow-dimensions",List.of("NORMAL"))));assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",worlds))));
    }
    @Test void strictYamlPreservesNullAndRejectsDuplicateOrObjectTags(){
        assertTrue(CatalogConfig.parse(CatalogYaml.read("schema: 1\nvariants: {}\n")).variants().isEmpty());
        assertThrows(RuntimeException.class,()->CatalogYaml.read("schema: 1\nschema: 1\nvariants: {}\n"));
        assertThrows(RuntimeException.class,()->CatalogYaml.read("!!java.lang.Runtime {}"));
        assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(CatalogYaml.read("schema: 1\nvariants: null\n")));
        var nullPolicy=CatalogYaml.read("schema: 1\nvariants: {}\ncapabilities: null\n");assertTrue(nullPolicy.containsKey("capabilities"));assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(nullPolicy));
        assertThrows(RuntimeException.class,()->CatalogYaml.read("schema: 1\nvariants: &a {}\ncapabilities: *a\n"));
    }
    @Test void fluidsAreIndependentAndLegacyCatalogEncodingsRemainCanonical(){
        var defaults=CatalogConfig.parse(config());
        var dry=defaults.variants().get("test");
        assertEquals(new FluidRule(true,true,false),dry.fluids().water());
        assertEquals(new FluidRule(false,false,false),dry.fluids().lava());
        assertEquals(1,CatalogCodec.definition(dry).version());
        assertEquals(FluidPolicy.DEFAULT,CatalogCodec.candidate(CatalogCodec.candidate(defaults)).variants().get("test").fluids());

        var repaired=variant();
        repaired.put("repair",Map.of("resources",Map.of("minecraft:iron_ingot",2),"cooling-ms",500));
        var legacy=CatalogConfig.parse(config(Map.of("repaired",repaired)));
        assertEquals(2,CatalogCodec.candidate(legacy).version());
        assertEquals(legacy,CatalogCodec.candidate(CatalogCodec.candidate(legacy)));

        var changed=variant();
        changed.put("fluids",Map.of("water",Map.of("place",false,"submerged-defence",true),
                "lava",Map.of("expand",true)));
        var catalog=CatalogConfig.parse(config(Map.of("dry",variant(),"wet",changed,"repaired",repaired)));
        Definition wet=catalog.variants().get("wet");
        assertEquals(new FluidRule(false,true,true),wet.fluids().water());
        assertEquals(new FluidRule(false,true,false),wet.fluids().lava());
        assertTrue(wet.fluids().allowsDefence(HeadFluid.DRY));
        assertTrue(wet.fluids().allowsDefence(HeadFluid.WATER));
        assertFalse(wet.fluids().allowsDefence(HeadFluid.LAVA));
        assertFalse(wet.fluids().allowsDefence(HeadFluid.UNKNOWN));
        assertFalse(FluidPolicy.DEFAULT.allowsDefence(HeadFluid.WATER));
        assertFalse(FluidPolicy.DEFAULT.allowsDefence(HeadFluid.LAVA));
        assertEquals(3,CatalogCodec.definition(wet).version());
        assertEquals(3,CatalogCodec.candidate(catalog).version());
        assertEquals(catalog,CatalogCodec.candidate(CatalogCodec.candidate(catalog)));
        assertEquals(wet,CatalogCodec.definition(CatalogCodec.definition(wet)));
        assertEquals(2,CatalogCodec.definition(catalog.variants().get("repaired")).version());

        changed.put("fluids",Map.of("water",Map.of("place",true,"expand",true,"submerged-defence",false)));
        assertEquals(1,CatalogCodec.candidate(CatalogConfig.parse(config(Map.of("test",changed)))).version());
    }
    @Test void fluidsRejectInvalidValuesAndGroundItemOptions(){
        for(Object invalid:List.of(Map.of("water",Map.of("place","true")),
                Map.of("lava",Map.of("invulnerable",true)),Map.of("unsupported",Map.of()))){
            var changed=variant();changed.put("fluids",invalid);
            assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",changed))));
        }
    }
    @Test void blastPolicyDefaultsAndOverridesRoundTripAlongsideLegacyVariants(){
        var defaultDefinition=CatalogConfig.parse(config()).variants().get("test");
        assertEquals(new BlastPolicy(1,true),defaultDefinition.blast());
        assertEquals(1,CatalogCodec.definition(defaultDefinition).version());

        var configured=variant();
        configured.put("blast",Map.of("damage-multiplier",2.5,"respect-protection",false));
        var mixed=CatalogConfig.parse(config(Map.of("default",variant(),"custom",configured)));
        var definition=mixed.variants().get("custom");
        assertEquals(new BlastPolicy(2.5,false),definition.blast());
        assertEquals(4,CatalogCodec.definition(definition).version());
        assertEquals(definition,CatalogCodec.definition(CatalogCodec.definition(definition)));
        assertEquals(mixed,CatalogCodec.candidate(CatalogCodec.candidate(mixed)));

        for(Object invalid:List.of(-1,Double.POSITIVE_INFINITY,Double.NaN,"1")){
            configured.put("blast",Map.of("damage-multiplier",invalid));
            assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",configured))));
        }
        configured.put("blast",Map.of("damage-multiplier",0));
        assertEquals(new BlastPolicy(0,true),CatalogConfig.parse(config(Map.of("test",configured))).variants().get("test").blast());
        configured.put("blast",Map.of("respect-protection","false"));
        assertThrows(IllegalArgumentException.class,()->CatalogConfig.parse(config(Map.of("test",configured))));
    }

    @Test void zombieCombatPolicyIsExplicitAndLegacyDefinitionsKeepTheirEncoding() {
        var fixture = variant();
        var geometry = new HashMap<String, Object>();
        ((Map<?, ?>) fixture.get("geometry")).forEach((key, value) -> geometry.put((String) key, value));
        geometry.put("height", 3);
        fixture.put("geometry", geometry);
        fixture.put("zombie-combat", Map.of("mode", "retaliation", "range", 9.5, "damage", 1.25,
                "interval-ticks", 30));
        var catalog = CatalogConfig.parse(config(Map.of("legacy", variant(), "combat", fixture)));
        var definition = catalog.variants().get("combat");
        assertEquals(new ZombieCombat.Settings(ZombieCombat.Mode.RETALIATION, 9.5, 1.25, 30),
                definition.zombieCombat());
        assertEquals(5, CatalogCodec.definition(definition).version());
        assertEquals(catalog, CatalogCodec.candidate(CatalogCodec.candidate(catalog)));
        assertEquals(definition, CatalogCodec.definition(CatalogCodec.definition(definition)));
        assertNull(catalog.variants().get("legacy").zombieCombat());
        assertEquals(1, CatalogCodec.definition(catalog.variants().get("legacy")).version());

        for (var invalid : List.of(
                Map.of("mode", "priority", "range", 121, "damage", 1, "interval-ticks", 30),
                Map.of("mode", "normal", "range", 8, "damage", Double.MAX_VALUE, "interval-ticks", 30),
                Map.of("mode", "retaliation", "range", 8, "damage", 1, "interval-ticks", 0),
                Map.of("mode", "boss", "range", 8, "damage", 1, "interval-ticks", 30))) {
            fixture.put("zombie-combat", invalid);
            assertThrows(IllegalArgumentException.class, () -> CatalogConfig.parse(config(Map.of("combat", fixture))));
        }
    }

    @Test void malformedPayloadCannotBecomeAuthority(){
        var candidate=CatalogConfig.parse(config());var doc=CatalogCodec.candidate(candidate);
        assertThrows(IllegalArgumentException.class,()->CatalogCodec.definition(doc));assertThrows(IllegalArgumentException.class,()->CatalogCodec.candidate(new com.ninja6.infernolantern.repository.RepositoryRecords.Document(1,doc.content()+"AA")));
        assertThrows(IllegalArgumentException.class,()->CatalogCodec.candidate(new com.ninja6.infernolantern.repository.RepositoryRecords.Document(99,doc.content())));
    }
}
