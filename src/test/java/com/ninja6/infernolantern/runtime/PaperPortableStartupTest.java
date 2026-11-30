package com.ninja6.infernolantern.runtime;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.persistence.PersistentDataContainer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.ninja6.infernolantern.repository.RepositoryRecords.*;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaperPortableStartupTest {
    @Test
    void restoredFootprintRequiresOriginalTerrainAndAbsentStagedVisual() {
        UUID world = UUID.randomUUID();
        UUID visual = UUID.randomUUID();
        var base = new Position(world, 4, 70, 5, "north");
        var placed = new State(new Tower(UUID.randomUUID(), "test", 0, 100, Form.COMPACT, 2, 1, null,
                base, false, false, 0, 0), null, List.of(
                new Component("base", ComponentKind.BLOCK, world, 4, 70, 5,
                        "minecraft:air", "minecraft:iron_block", null, null),
                new Component("visual", ComponentKind.ENTITY, world, 4, 70, 5,
                        null, null, visual, "minecraft:armor_stand")));

        assertTrue(PaperPortableStartup.restored(placed, null, chunk(world, "minecraft:air")));
        assertFalse(PaperPortableStartup.restored(placed, null, chunk(world, "minecraft:iron_block")));
        assertFalse(PaperPortableStartup.restored(placed, null, chunk(world, "minecraft:air", entity(visual))));
        assertFalse(PaperPortableStartup.restored(placed, null, chunk(UUID.randomUUID(), "minecraft:air")));
    }

    private static Chunk chunk(UUID world, String state, Entity... entities) {
        var blockData = proxy(BlockData.class, method -> switch (method) {
            case "getAsString" -> state;
            default -> throw new AssertionError(method);
        });
        var block = proxy(Block.class, method -> switch (method) {
            case "getBlockData" -> blockData;
            default -> throw new AssertionError(method);
        });
        var bukkitWorld = proxy(World.class, method -> switch (method) {
            case "getUID" -> world;
            default -> throw new AssertionError(method);
        });
        return proxy(Chunk.class, method -> switch (method) {
            case "isLoaded" -> true;
            case "getX", "getZ" -> 0;
            case "getBlock" -> block;
            case "getEntities" -> entities;
            case "getWorld" -> bukkitWorld;
            default -> throw new AssertionError(method);
        });
    }

    private static Entity entity(UUID id) {
        var data = proxy(PersistentDataContainer.class, method -> switch (method) {
            case "get" -> null;
            default -> throw new AssertionError(method);
        });
        return proxy(Entity.class, method -> switch (method) {
            case "getUniqueId" -> id;
            case "getPersistentDataContainer" -> data;
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, Function<String, Object> methods) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> methods.apply(method.getName())));
    }
}
