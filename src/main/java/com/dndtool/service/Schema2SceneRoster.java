package com.dndtool.service;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2CombatRules.Context;
import com.dndtool.service.Schema2CombatRules.SceneGrid;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Keeps scene dependencies available when all placed creatures are monsters or have withdrawn. */
final class Schema2SceneRoster extends AbstractMap<UUID, Context> {
    private final Map<UUID, Context> characters;
    private final ProductionSchema2Projection material;
    private final long second;
    private final SceneGrid grid;

    Schema2SceneRoster(Map<UUID, Context> characters, ProductionSchema2Projection material, long second, SceneGrid grid) {
        this(characters, material, second, grid, false);
    }

    private Schema2SceneRoster(Map<UUID, Context> characters, ProductionSchema2Projection material, long second,
            SceneGrid grid, boolean mutable) {
        this.characters = mutable ? new HashMap<>(characters) : Map.copyOf(characters);
        this.material = material;
        this.second = second;
        this.grid = grid;
    }

    @Override public Set<Entry<UUID, Context>> entrySet() { return characters.entrySet(); }
    @Override public Context get(Object key) { return characters.get(key); }
    @Override public boolean containsKey(Object key) { return characters.containsKey(key); }
    @Override public Context put(UUID key, Context value) { return characters.put(key, value); }

    static Map<UUID, Context> mutableCopy(Map<UUID, Context> roster) {
        return roster instanceof Schema2SceneRoster scene
                ? new Schema2SceneRoster(roster, scene.material, scene.second, scene.grid, true)
                : new HashMap<>(roster);
    }

    static ProductionSchema2Projection material(Map<UUID, Context> roster) {
        return roster instanceof Schema2SceneRoster scene ? scene.material : first(roster).material();
    }

    static long second(Map<UUID, Context> roster) {
        return roster instanceof Schema2SceneRoster scene ? scene.second : first(roster).sceneSecond();
    }

    static SceneGrid grid(Map<UUID, Context> roster) {
        return roster instanceof Schema2SceneRoster scene ? scene.grid : first(roster).sceneGrid();
    }

    static Map<UUID, Context> advanced(Map<UUID, Context> roster, Map<UUID, Context> characters, int seconds) {
        return roster instanceof Schema2SceneRoster scene
                ? new Schema2SceneRoster(characters, scene.material, scene.second + seconds, scene.grid)
                : Map.copyOf(characters);
    }

    static Map<UUID, Context> without(Map<UUID, Context> roster, UUID id) {
        if (!roster.containsKey(id)) return roster;
        var retained = new HashMap<>(roster);
        retained.remove(id);
        // Scene material is also needed for a surviving monster's imminent turn.
        return new Schema2SceneRoster(retained, material(roster), second(roster), grid(roster));
    }

    private static Context first(Map<UUID, Context> roster) {
        if (roster.isEmpty()) throw Schema2CombatState.invalid("S2_COMBAT_ROSTER");
        return roster.values().iterator().next();
    }
}
