package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2ObservationRules;
import com.dndtool.service.storage.CampaignExtraAttackIntegrationTest.Fixture;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.Schema2CombatState.*;
import static org.junit.jupiter.api.Assertions.*;

class CampaignSculptSpellsIntegrationTest {
    @TempDir Path temporary;

    @Test void selectedCreaturesAndSharedRollSurviveReopenAndEveryCostCommitsOnce() throws Exception {
        try (var game = new Fixture(temporary)) {
            CampaignWolfBiteIntegrationTest.createWithDeliveredRules(game.service, "塑能学派");
            var rules = game.state().material().restore();
            var creation = new JsonObject();
            creation.addProperty("name", "法师");
            creation.addProperty("kind", "PC");
            creation.addProperty("classKey", "wizard");
            creation.addProperty("backgroundKey", "acolyte");
            UUID wizard = UUID.fromString(CampaignSpaceFixtures.command(game.service, "character-create", creation).lastCommand().subjectId());
            PlayerSpaceFixture.placeAtWorld(game.service, wizard);
            var casting = rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
            var feature = rules.rule("character.feature", "feature.sculpt_spells");
            var school = rules.rule("character.subclass", "subclass.evocation");
            var fire = rules.rule("adventure.spell", "spell.burning_hands");
            var slot = rules.rule("character.resource", "resource.wizard.slot1");
            game.characterCommand(id(), wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new Schema2CharacterRuntime.SpellbookInput(casting, rules.initialWizardBook(), rules.initialWizardPrepared())));
            assertTrue(game.card(wizard).features().stream().noneMatch(f -> f.feature().equals(feature)));
            game.characterCommand(id(), wizard, new Schema2CharacterRuntime.Command("RESOURCE_SPENT", slot, 1, null, null));
            game.characterCommand(id(), wizard, new Schema2CharacterRuntime.Command("CHARACTER_ADVANCED", null, 0, null,
                    "FIXED_AVERAGE", game.card(wizard).characterClass(), new Schema2CharacterRuntime.GrowthChoices(school, Map.of(), null, Map.of())));
            game.characterCommand(id(), wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_ADVANCED",
                    new Schema2CharacterRuntime.SpellbookInput(casting, List.of(rules.rule("adventure.spell", "spell.detect_magic"),
                            rules.rule("adventure.spell", "spell.disguise_self")), rules.initialWizardPrepared())));
            assertTrue(game.card(wizard).features().contains(new Schema2CharacterRuntime.FeatureState(feature, school, 2)));
            assertEquals(8, game.card(wizard).spellbook().learned().size());
            assertEquals(new Schema2CharacterRuntime.ResourceState(slot, 2, 3, false), slots(game, wizard, slot));
            game.characterCommand(id(), wizard, new Schema2CharacterRuntime.Command("RESOURCE_SPENT", slot, 1, null, null));
            var arrow = UUID.randomUUID();
            game.equipment(arrow.toString(), wizard, "ITEM_ACQUIRED", new Schema2CharacterRuntime.EquipmentInput(
                    arrow, rules.rule("equipment.item", "item.arrow"), "CARRIED", "一支箭"));

            UUID ally = game.character("同伴", "PC");
            UUID guard = game.character("守卫", "NPC");
            UUID goblin = monster(game, rules.rule("adventure.monster", "monster.goblin"), "地精");
            UUID skeleton = monster(game, rules.rule("adventure.monster", "monster.skeleton"), "骷髅");
            game.startBattle("混合锥形", List.of(new Deployment(wizard, new Position(1, 2), 0),
                    new Deployment(ally, new Position(2, 2), 0), new Deployment(guard, new Position(4, 2), 1),
                    new Deployment(goblin, new Position(3, 3), 1), new Deployment(skeleton, new Position(4, 1), 1)),
                    20, 14, 12, 8, 4);
            game.combat(Command.setObservationCell(new ObservationCellInput(new Position(4, 1), false, true, Cover.NONE)));
            assertFalse(Schema2ObservationRules.visible(game.battle(), wizard, skeleton));
            assertTrue(Schema2ObservationRules.visible(game.battle(), wizard, goblin));
            var selection = List.of(goblin, ally);
            var declare = Command.cast(wizard, new CastInput(casting, fire, List.of(), null, 1, null, 0, selection));
            for (UUID illegal : List.of(wizard, skeleton))
                game.reject(Command.cast(wizard, new CastInput(casting, fire, List.of(), null, 1, null, 0, List.of(illegal))),
                        "S2_SPELL_SCULPT_TARGET");
            game.reject(Command.cast(wizard, new CastInput(casting, fire, List.of(), null, 1, null, 4, List.of(ally))),
                    "S2_SPELL_SCULPT_TARGET");

            var before = game.access();
            String request = id();
            var input = game.combatInput(declare);
            for (var invalid : List.of(List.of(ally, ally), List.of(ally, goblin, guard))) {
                var forged = input.deepCopy();
                forged.getAsJsonObject("command").getAsJsonObject("castInput").add("sculptedTargets", CampaignDomainCodec.toJson(invalid));
                assertThrows(StorageException.class, () -> game.submit(id(), before, forged, null));
                assertEquals(before, game.access());
            }
            List<Integer> shared = List.of(2, 3, 4);
            game.dice.addAll(shared);
            var accepted = game.submit(request, before, input, null);
            var rolled = game.access();
            var pending = game.battle().saveDamageBatches().getLast();
            var cast = game.battle().activeFlow().casts().getFirst();
            assertEquals(feature, cast.sculptSpells().feature());
            assertEquals(Set.copyOf(selection), Set.copyOf(cast.sculptSpells().targets()));
            assertEquals(Set.copyOf(selection), Set.copyOf(pending.spellSource().sculptedTargets()));
            assertEquals(shared, pending.sharedRoll().dice());
            assertEquals(BatchStatus.ROLLED, pending.status());
            assertTrue(pending.checks().isEmpty());
            assertEquals(4, pending.targetProof().targets().size());
            assertEquals(0, game.actor(wizard).actionsRemaining());
            assertEquals(0, slots(game, wizard, slot).current());
            var replay = game.submit(request, before, input, null);
            assertTrue(replay.lastCommand().replayed());
            assertEquals(accepted.lastCommand().acceptedRevision(), replay.lastCommand().acceptedRevision());
            assertEquals(rolled, game.access());

            String save = game.service.save(id(), rolled.epoch(), rolled.revision()).fileKey();
            assertEquals(rolled.snapshot(), new CampaignCodec().decode(Files.readAllBytes(game.service.savedFile(save))).snapshot());
            String ended = game.end();
            byte[] file = Files.readAllBytes(game.service.savedFile(ended));
            var forged = CampaignArchiveFixture.expand(file);
            var battle = forged.getAsJsonObject("domains").getAsJsonArray("combats").asList().getLast().getAsJsonObject();
            var event = battle.getAsJsonArray("events").asList().getLast().getAsJsonObject();
            for (var state : List.of(battle.getAsJsonObject("current"), event.getAsJsonObject("resolution").getAsJsonObject("after"))) {
                var source = state.getAsJsonArray("saveDamageBatches").asList().getLast().getAsJsonObject().getAsJsonObject("spellSource");
                source.add("sculptedTargets", CampaignDomainCodec.toJson(List.of(skeleton)));
            }
            assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                    () -> game.service.importFile(CampaignExtraAttackIntegrationTest.resign(forged))).code());
            game.service.open(ended);
            var reopened = game.access();
            assertEquals(rolled.snapshot(), reopened.snapshot());
            assertEquals(pending, game.battle().saveDamageBatches().getLast());

            var flow = game.battle().activeFlow();
            var finish = game.combatInput(Command.continueBreath(wizard, flow.flowKey(), flow.leafFrameKey()));
            assertEquals("STALE_EPOCH", assertThrows(StorageException.class, () -> game.submit(id(), rolled, finish, null)).code());
            String continuation = id();
            game.failure = CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE;
            game.dice.addAll(List.of(19, 1));
            assertThrows(IllegalStateException.class, () -> game.submit(continuation, reopened, finish, null));
            assertTrue(game.dice.isEmpty());
            assertEquals(reopened, game.access());
            game.dice.addAll(List.of(19, 1));
            game.submit(continuation, reopened, finish, null);
            var complete = game.battle().saveDamageBatches().getLast();
            assertEquals(BatchStatus.COMPLETED, complete.status());
            assertEquals(pending.sharedRoll(), complete.sharedRoll());
            assertEquals(pending.targetProof(), complete.targetProof());
            assertEquals(4, complete.checks().size());
            assertEquals(4, complete.packets().size());
            for (var packet : complete.packets()) {
                UUID target = complete.targetProof().targets().get(packet.targetOrdinal()).creatureId();
                var check = complete.checks().get(packet.saveCheckIndex());
                assertEquals(complete.sharedRoll().rollKey(), packet.sharedRollKey());
                if (selection.contains(target)) {
                    assertEquals(CheckMode.AUTO_SUCCESS, check.mode());
                    assertTrue(check.success());
                    assertNull(check.firstD20());
                    assertEquals(0, packet.damageAmount());
                    assertEquals(packet.beforeHitPoints(), packet.afterHitPoints());
                } else {
                    boolean saved = guard.equals(target);
                    assertEquals(CheckMode.ROLL, check.mode());
                    assertEquals(saved, check.success());
                    assertEquals(saved ? 19 : 1, check.firstD20());
                    assertEquals(saved ? 4 : 9, packet.damageAmount());
                }
            }
            assertTrue(game.dice.isEmpty());
            assertTrue(game.submit(continuation, reopened, finish, null).lastCommand().replayed());
            assertEquals(0, slots(game, wizard, slot).current());
            assertNull(game.battle().activeFlow());

            game.combat(Command.action(Kind.END_TURN, wizard));
            for (int i = 0; i < 4 && !wizard.equals(game.battle().activeActor()); i++)
                game.combat(Command.action(Kind.END_TURN, game.battle().activeActor()));
            assertEquals(wizard, game.battle().activeActor());
            var bolt = rules.rule("adventure.spell", "spell.fire_bolt");
            var cantrip = rules.rule("character.class_cantrips", "cantrips.wizard");
            var equipment = game.card(wizard).equipment();
            game.combat(Command.cast(wizard, new CastInput(cantrip, bolt, List.of(goblin), null, 0, null)), 17, 3);
            var strike = game.battle().flows().getLast().attacks().getFirst();
            assertEquals(goblin, strike.targetId());
            assertEquals(17, strike.selectedD20());
            assertEquals(List.of(3), strike.spellAttack().damage().dice());
            assertNull(strike.rangedAttack().ammunitionItemId());
            assertEquals(0, slots(game, wizard, slot).current());
            assertEquals(equipment, game.card(wizard).equipment());
        }
    }

    private static UUID monster(Fixture game, RuleIdentity definition, String name) {
        var input = new JsonObject();
        input.addProperty("name", name);
        input.add("monster", CampaignDomainCodec.toJson(definition));
        return UUID.fromString(CampaignSpaceFixtures.command(game.service, "monster-create", input).lastCommand().subjectId());
    }

    private static Schema2CharacterRuntime.ResourceState slots(Fixture game, UUID wizard, RuleIdentity slot) {
        return game.card(wizard).resources().stream().filter(resource -> resource.identity().equals(slot)).findFirst().orElseThrow();
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
