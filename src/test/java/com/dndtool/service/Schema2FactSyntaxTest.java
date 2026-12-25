package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class Schema2FactSyntaxTest {
    private static RuleIdentity monster(String key) {
        return new RuleIdentity("srd_51", "adventure.monster", key);
    }

    @Test void identitySyntaxAndMechanismPrefixesRemainSeparate() {
        assertTrue(Schema2FactSyntax.identifier("a".repeat(64)));
        assertFalse(Schema2FactSyntax.identifier("a".repeat(65)));
        assertFalse(Schema2FactSyntax.identifier("first.second"));
        assertFalse(Schema2FactSyntax.identifier(null));
        var key = monster("monster.wolf.2");
        assertTrue(Schema2FactSyntax.prefixed(key, "adventure.monster", "monster"));
        assertFalse(Schema2FactSyntax.prefixed(key, "adventure.spell", "monster"));
        assertFalse(Schema2FactSyntax.prefixed(key, "adventure.monster", "mon"));
        assertTrue(Schema2FactSyntax.rule(monster("custom"), "adventure.monster"));
        assertTrue(Schema2FactSyntax.rule(monster("a".repeat(128)), "adventure.monster"));
        assertFalse(Schema2FactSyntax.rule(monster("a".repeat(129)), "adventure.monster"));
        assertTrue(Schema2FactSyntax.digest("abcd0123".repeat(8)));
        assertFalse(Schema2FactSyntax.digest("ABCD0123".repeat(8)));
        assertFalse(Schema2FactSyntax.digest("a".repeat(63)));
        assertFalse(Schema2FactSyntax.digest(null));
    }

    @Test void commandsRejectMalformedAndCrossFamilyKeys() {
        var id = UUID.randomUUID();
        var position = new Schema2CombatState.Position(1, 2);
        new Schema2CombatState.MonsterDeployment(id, monster("monster.wolf.2"), position, 0);
        for (String key : List.of("wolf", "monster.", "monster..wolf", "monster.2", "monster.wolf.",
                "spell.wolf", "monster.Wolf", "monster.wolf\n", "monster." + "a".repeat(121))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new Schema2CombatState.MonsterDeployment(id, monster(key), position, 0), key);
        }
        var check = new RuleIdentity("srd_51", "adventure.check", "check.ability");
        var tool = new RuleIdentity("srd_51", "character.tool", "tool.forge");
        var wrong = new RuleIdentity("srd_51", "character.tool", "proficiency.forge");
        assertTrue(Schema2CharacterRuntime.validCheckSelection(check, "TOOL", "ability.strength", tool));
        assertFalse(Schema2CharacterRuntime.validCheckSelection(check, "TOOL", "ability.strength", wrong));
    }
}
