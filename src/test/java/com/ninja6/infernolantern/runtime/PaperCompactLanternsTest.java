package com.ninja6.infernolantern.runtime;

import com.ninja6.infernolantern.catalog.CatalogConfig.Geometry;
import com.ninja6.infernolantern.structure.PaperStructureEffects.Voxel;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PaperCompactLanternsTest {
    private static final Geometry GEOMETRY = new Geometry("test:compact", "test:expanded", 2, 2, 3, 0, 0, 0);

    @Test void nonSquareClearanceRotatesAroundTheUnchangedBase() {
        var farCorners = Map.of(
                "NORTH", new Voxel(1, 1, 2, null),
                "east", new Voxel(-2, 1, 1, null),
                "SOUTH", new Voxel(-1, 1, -2, null),
                "WEST", new Voxel(2, 1, -1, null));
        farCorners.forEach((heading, corner) -> {
            var voxels = PaperCompactLanterns.expandedVoxels(heading, GEOMETRY);
            assertEquals(new Voxel(0, 0, 0, "minecraft:iron_block"), voxels.getFirst());
            assertEquals(corner, voxels.getLast());
            assertEquals(12, voxels.stream().distinct().count());
            assertEquals(1, voxels.stream().filter(voxel -> voxel.replacement() != null).count());
        });
        assertThrows(IllegalArgumentException.class, () -> PaperCompactLanterns.expandedVoxels("UP", GEOMETRY));
    }
}
