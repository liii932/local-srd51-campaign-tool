package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.SpellbookInput;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.Schema2CombatState.*;
import static com.dndtool.service.storage.CampaignParticipationData.Actor;
import static org.junit.jupiter.api.Assertions.*;

class PlayerSculptSpellCandidateTest {
    @TempDir Path temporary;

    @Test void anotherControlledCardStillRequiresTheCastingCharactersSightForOptionsAndResults() throws Exception {
        try (var game = new CampaignExtraAttackIntegrationTest.Fixture(temporary)) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "法术塑形与逐角色视野");
            UUID wizard = character(game, "塑能法师", "wizard", null);
            UUID ally = character(game, "墙后的受控角色", "fighter", "feature.fighter_defense");
            PlayerSpaceFixture.placeAtWorld(game.service, wizard, ally);
            UUID member = game.player(wizard);
            var control = new JsonObject();
            control.addProperty("characterId", ally.toString());
            control.addProperty("memberId", member.toString());
            control.addProperty("controlVersion", "0");
            CampaignSpaceFixtures.command(game.service, "control-set", control);

            var rules = game.state().material().restore();
            var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
            var burning = rules.rule("adventure.spell", "spell.burning_hands");
            game.characterCommand(requestId(), wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new SpellbookInput(casting, rules.initialWizardBook(), rules.initialWizardPrepared())));
            game.characterCommand(requestId(), wizard, new Schema2CharacterRuntime.Command("CHARACTER_ADVANCED", null, 0,
                    null, "FIXED_AVERAGE", game.card(wizard).characterClass(), new GrowthChoices(
                            rules.rule("character.subclass", "subclass.evocation"), Map.of(), null, Map.of())));
            game.characterCommand(requestId(), wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_ADVANCED",
                    new SpellbookInput(casting, List.of(rules.rule("adventure.spell", "spell.detect_magic"),
                            rules.rule("adventure.spell", "spell.disguise_self")), game.card(wizard).spellbook().prepared())));
            game.startBattle("隔墙锥形", List.of(new Deployment(wizard, new Position(3, 3), 0),
                    new Deployment(ally, new Position(5, 3), 1)), 20, 1);
            Actor castingPlayer = Actor.player(member, wizard);
            var directional = Command.cast(wizard, new CastInput(casting, burning, List.of(), null, 1, null, 0));
            assertEquals("PLAYER_COMMAND_FORBIDDEN", assertThrows(StorageException.class, () ->
                    CampaignParticipationCommands.requireExecutionPermission(game.state(), "combat-command",
                            game.combatInput(directional), castingPlayer)).code());
            assertTrue(PlayerCandidateFactory.candidates(game.access(), member).stream()
                    .noneMatch(candidate -> candidate.label().contains("燃烧之手")));
            var share = new JsonObject();
            share.add("shareId", com.google.gson.JsonNull.INSTANCE);
            share.addProperty("shareVersion", "0");
            share.addProperty("kind", "SCENE");
            share.addProperty("subjectId", game.battle().combatId().toString());
            share.addProperty("active", true);
            share.add("audience", CampaignDomainCodec.toJson(new CampaignParticipationData.Audience(
                    CampaignParticipationData.AudienceKind.SPECIFIC, List.of(member))));
            CampaignSpaceFixtures.command(game.service, "share-set", share);
            assertEquals(List.of(ally), eastCast(game, member).sculptTargets().stream()
                    .map(PlayerCandidateFactory.SculptTarget::id).toList());

            game.combat(Command.setObservationCell(new ObservationCellInput(new Position(4, 3), false, true, Cover.NONE)));
            var allowed = eastCast(game, member);
            assertTrue(allowed.sculptTargets().isEmpty());
            var protectedCast = Command.cast(wizard, new CastInput(casting, burning, List.of(), null, 1, null, 0, List.of(ally)));
            assertEquals("PLAYER_COMMAND_FORBIDDEN", assertThrows(StorageException.class, () ->
                    CampaignParticipationCommands.requireExecutionPermission(game.state(), "combat-command", game.combatInput(protectedCast), castingPlayer)).code());

            game.dice.addAll(List.of(1, 2, 3));
            game.submit(requestId(), game.access(), allowed.input(), castingPlayer);
            assertTrue(game.dice.isEmpty());
            var followUp = PlayerCandidateFactory.candidates(game.access(), member).stream()
                    .filter(candidate -> candidate.label().equals("继续结算当前行动")).findFirst().orElseThrow();
            game.dice.add(1);
            long health = game.card(ally).hitPoints();
            game.submit(requestId(), game.access(), followUp.input(), castingPlayer);
            assertTrue(game.dice.isEmpty());
            assertEquals(health - 6, game.card(ally).hitPoints());
            var receipt = PlayerCampaignProjection.receipt(game.access(), member, game.state().roots().getLast());
            assertEquals(new JsonArray(), receipt.getAsJsonObject("burningHandsResult").get("targets"));
            var view = PlayerCampaignProjection.project(game.access(), member);
            var wizardCard = view.getAsJsonArray("cards").asList().stream().map(entry -> entry.getAsJsonObject())
                    .filter(card -> card.get("id").getAsString().equals(wizard.toString())).findFirst().orElseThrow();
            assertEquals(new JsonArray(), wizardCard.getAsJsonObject("lastBurningHands").get("targets"));
        }
    }

    private static PlayerCandidateFactory.Candidate eastCast(CampaignExtraAttackIntegrationTest.Fixture game, UUID member) {
        return PlayerCandidateFactory.candidates(game.access(), member).stream()
                .filter(candidate -> candidate.label().equals("燃烧之手 · 东 · 1环")).findFirst().orElseThrow();
    }

    private static UUID character(CampaignExtraAttackIntegrationTest.Fixture game, String name, String classKey, String fightingStyle) {
        var setup = new JsonObject();
        setup.addProperty("name", name);
        setup.addProperty("kind", "PC");
        setup.addProperty("classKey", classKey);
        setup.addProperty("backgroundKey", "acolyte");
        if (fightingStyle != null) setup.addProperty("fightingStyleKey", fightingStyle);
        return UUID.fromString(CampaignSpaceFixtures.command(game.service, "character-create", setup).lastCommand().subjectId());
    }

    private static String requestId() { return UUID.randomUUID().toString(); }
}
