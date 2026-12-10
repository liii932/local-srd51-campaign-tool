package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.Schema2CombatState;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CampaignPackTest {
    private static final String BUNDLED = "phandelver-kennel";
    @TempDir Path temporary;

    @Test void packagedStartingFactsAndPublicationBoundaries() throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, PackProbe.class, temporary.toString());
    }

    public static final class PackProbe {
        public static void main(String[] args) throws Exception {
            var root = Path.of(args[0]);
            startingFactsOpenAsAnIndependentCampaignAndCanStartRuleCombat(root.resolve("playable"));
            rejectsUntrustedDataAndUnsupportedRulesBeforeWritingARunOrSave(root.resolve("rejected"));
            anInterruptedFirstSaveRemainsHiddenUntilTheWholePackIsRecovered(root.resolve("recovered"));
        }
    }

    private static void startingFactsOpenAsAnIndependentCampaignAndCanStartRuleCombat(Path root) throws Exception {
        var draws = new AtomicInteger();
        var resolvingAttack = new AtomicBoolean();
        try (var host = new CampaignStorageService(root, boundary -> { }, sides -> {
            draws.incrementAndGet();
            if (!resolvingAttack.get()) return sides;
            return sides == 20 ? 17 : 2;
        })) {
            var first = host.loadBundledPack(BUNDLED);
            assertEquals(0, first.revision());
            assertEquals(0, draws.get());
            var snapshot = host.accessSnapshot().snapshot();
            var state = snapshot.domains();
            assertStartingFacts(state);
            assertEquals(snapshot, new CampaignCodec().decode(Files.readAllBytes(host.savedFile(host.savedCampaigns().getFirst().fileKey()))).snapshot());
            assertCode("RUN_EXISTS", () -> host.loadPack(CampaignPack.bundled(BUNDLED)));
            assertEquals(snapshot, host.accessSnapshot().snapshot());

            var ties = state.positions().stream().map(CampaignDomainData.Position::characterId).toList();
            var active = combat(host, first, Schema2CombatState.Command.reenter(state.characters().getFirst().id(), ties));
            var battle = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            assertEquals(Schema2CombatState.Status.ACTIVE, battle.status());
            assertEquals(5, battle.initiative().size());
            assertEquals(5, draws.get());

            var wolf = state.space().monsters().getFirst();
            for (int i = 0; i < battle.initiative().size() && !wolf.id().equals(battle.activeActor()); i++) {
                assertTrue(attackChoices(active).isEmpty());
                active = combat(host, active, Schema2CombatState.Command.action(Schema2CombatState.Kind.END_TURN, battle.activeActor()));
                battle = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            }
            assertEquals(wolf.id(), battle.activeActor());
            var fighter = state.characters().stream().filter(character -> character.name().equals("石盾")).findFirst().orElseThrow();
            var distant = state.characters().stream().filter(character -> character.name().equals("苔影")).findFirst().orElseThrow();
            var choices = attackChoices(active);
            assertEquals(1, choices.size());
            var choice = choices.get(0).getAsJsonObject();
            var bite = new EntryIdentity(wolf.rule(), "actions", wolf.rule().moduleKey(), "bite");
            var json = new Gson();
            assertEquals(bite, json.fromJson(choice.get("action"), EntryIdentity.class));
            assertEquals(json.toJsonTree(List.of(fighter.id())), choice.get("targets"));

            var beforeAttack = active;
            var rejected = assertThrows(StorageException.class, () -> combat(host, beforeAttack,
                    Schema2CombatState.Command.monsterAttack(wolf.id(), distant.id(), bite)));
            assertEquals("DOMAIN_REJECTED", rejected.code());
            assertEquals("S2_COMBAT_OUT_OF_REACH", rejected.getMessage());
            assertEquals(beforeAttack.history(), host.current().history());
            assertEquals(5, draws.get());

            resolvingAttack.set(true);
            active = combat(host, active, Schema2CombatState.Command.monsterAttack(wolf.id(), fighter.id(), bite));
            var afterAttack = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains()).current();
            var shot = afterAttack.flows().getLast().attacks().getFirst();
            assertEquals(fighter.id(), shot.targetId());
            assertEquals(bite, shot.monsterAttack().action());
            assertTrue(shot.hit());
            assertEquals(6, shot.damageAmount());
            assertTrue(attackChoices(active).get(0).getAsJsonObject().getAsJsonArray("targets").isEmpty());
            assertEquals(9, draws.get());

            String finalKey = host.end(id(), active.epoch(), active.revision()).fileKey();
            var second = host.loadPack(CampaignPack.bundled(BUNDLED));
            var secondState = host.accessSnapshot().snapshot().domains();
            assertStartingFacts(secondState);
            assertEquals(first.name(), second.name());
            assertNotEquals(first.campaignId(), second.campaignId());
            Set<UUID> firstIds = subjects(state);
            assertTrue(subjects(secondState).stream().noneMatch(firstIds::contains));
            assertEquals(9, draws.get());
            host.end(id(), second.epoch(), second.revision());
            var reopened = host.open(finalKey);
            assertEquals(active.history(), reopened.history());
            assertEquals(active.domain(), reopened.domain());
        }
    }

    private static CampaignStorageService.CampaignView combat(CampaignStorageService host,
            CampaignStorageService.CampaignView view, Schema2CombatState.Command command) {
        var state = host.accessSnapshot().snapshot().domains();
        var battle = CampaignSpaceCommands.currentBattle(state).current();
        var input = new JsonObject();
        input.addProperty("combatId", battle.combatId().toString());
        input.addProperty("combatVersion", Long.toString(battle.version()));
        input.add("focus", CampaignSpaceCommands.focusPayload(state));
        input.add("command", CampaignDomainCodec.toJson(command));
        return host.domainCommand(id(), view.epoch(), view.revision(), "combat-command", input);
    }

    private static JsonArray attackChoices(CampaignStorageService.CampaignView view) {
        return view.domain().getAsJsonArray("combats").get(0).getAsJsonObject().getAsJsonArray("monsterAttackChoices");
    }

    private static void rejectsUntrustedDataAndUnsupportedRulesBeforeWritingARunOrSave(Path root) throws Exception {
        try (var host = new CampaignStorageService(root, boundary -> fail("Rejected package began persistent initialization"))) {
            assertCode("CAMPAIGN_PACK_UNAVAILABLE", () -> host.loadBundledPack("../phandelver-kennel"));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(new byte[CampaignPack.MAX_BYTES + 1]));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(new byte[] {(byte) 0xc0, (byte) 0xaf}));
            assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(bytes("{\"format\":1,\"format\":1}")));
            var valid = CampaignJson.read(CampaignPack.bundled(BUNDLED));
            var wrongRule = valid.deepCopy();
            wrongRule.getAsJsonArray("monsters").get(0).getAsJsonObject().addProperty("ruleKey", "monster.missing");
            var cellOverlap = valid.deepCopy();
            var pc = cellOverlap.getAsJsonArray("characters").get(0).getAsJsonObject();
            var monster = cellOverlap.getAsJsonArray("monsters").get(0).getAsJsonObject();
            monster.add("x", pc.get("x")); monster.add("y", pc.get("y"));
            var path = valid.deepCopy();
            path.getAsJsonObject("scene").addProperty("path", "../../run.db");
            var existingIdentity = valid.deepCopy();
            existingIdentity.addProperty("campaignId", id());
            for (var malformed : Set.of(wrongRule, cellOverlap, path, existingIdentity))
                assertCode("INVALID_CAMPAIGN_PACK", () -> host.loadPack(CampaignJson.canonical(malformed)));
            assertEquals("IDLE", host.status().state());
            try (var runs = Files.list(root.resolve("runs")); var saves = Files.list(root.resolve("saves"))) {
                assertEquals(0, runs.count());
                assertEquals(0, saves.count());
            }
        }
    }

    private static void anInterruptedFirstSaveRemainsHiddenUntilTheWholePackIsRecovered(Path root) throws Exception {
        var interrupted = new AtomicBoolean();
        String run;
        try (var host = new CampaignStorageService(root, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_P2 && interrupted.compareAndSet(false, true))
                throw new IllegalStateException("Test interruption before first save acceptance");
        })) {
            assertThrows(IllegalStateException.class, () -> host.loadBundledPack(BUNDLED));
            assertTrue(interrupted.get());
            assertEquals("BLOCKED", host.status().state());
            assertTrue(host.savedCampaigns().isEmpty());
            run = host.status().runId();
        }
        try (var host = new CampaignStorageService(root)) {
            assertEquals("RESIDUAL", host.status().state());
            assertTrue(host.savedCampaigns().isEmpty());
            assertCode("RESIDUAL_RUN", () -> host.loadBundledPack(BUNDLED));
            assertEquals(0, host.recover(run).revision());
            assertStartingFacts(host.accessSnapshot().snapshot().domains());
            assertEquals(1, host.savedCampaigns().size());
        }
    }

    private static void assertStartingFacts(CampaignDomainData.State state) {
        assertEquals(2, state.nodes().size());
        assertEquals(Set.of("三猪小径", "克拉格莫藏身处"),
                state.nodes().stream().map(CampaignDomainData.Node::name).collect(Collectors.toSet()));
        assertEquals(state.nodes().get(1).id(), state.nodes().getFirst().adjacent().getFirst());
        assertEquals(state.nodes().getFirst().id(), state.nodes().get(1).adjacent().getFirst());
        assertEquals(1, state.space().scenes().size());
        assertEquals("RULES", state.space().scenes().getFirst().resolution());
        assertEquals("SCENE", state.space().focus().space().kind());
        assertEquals(5, state.positions().size());
        assertEquals(1, state.space().monsters().size());
        assertEquals("monster.wolf", state.space().monsters().getFirst().rule().ruleKey());
        assertEquals(11, state.space().monsters().getFirst().hitPoints());
        assertEquals(4, state.characters().size());
        assertEquals(Set.of("class.rogue", "class.cleric", "class.wizard", "class.fighter"), state.characters().stream()
                .map(c -> c.history().current().characterClass().ruleKey()).collect(Collectors.toSet()));
        for (var character : state.characters()) {
            assertEquals("PC", character.kind());
            var current = character.history().current();
            assertEquals(1, current.level());
            assertEquals(current.maximumHitPoints(), current.hitPoints());
            assertTrue(current.equipment().stream().anyMatch(item -> item.location().equals("MAIN_HAND")));
            if (current.characterClass().ruleKey().equals("class.cleric")) assertEquals(3, current.knownCantrips().size());
            if (current.characterClass().ruleKey().equals("class.wizard")) {
                assertEquals(3, current.knownCantrips().size());
                assertEquals(2, current.spellbook().prepared().size());
            }
        }
    }

    private static Set<UUID> subjects(CampaignDomainData.State state) {
        Set<UUID> ids = new HashSet<>();
        state.positions().forEach(position -> ids.add(position.characterId()));
        state.nodes().forEach(node -> ids.add(node.id()));
        state.space().scenes().forEach(scene -> ids.add(scene.id()));
        return ids;
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String id() { return UUID.randomUUID().toString(); }

    private static void assertCode(String code, Runnable action) {
        assertEquals(code, assertThrows(StorageException.class, action::run).code());
    }
}
