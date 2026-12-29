package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.EquipmentItem;
import com.dndtool.service.Schema2CombatState.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.storage.CampaignSpaceData.Ref;
import static org.junit.jupiter.api.Assertions.*;

class CampaignAmbushHandoffIntegrationTest {
    @TempDir Path temporary;

    @Test void victoryRetainsSpentResourcesAndAllowsAnInvestigation() throws Exception { verify("victory"); }
    @Test void enemyWithdrawalPlacesOnlyTheMoverAtTheAnchor() throws Exception { verify("escape"); }
    @Test void reactionStopsTheEnemyBeforeItCanWithdraw() throws Exception { verify("interrupted"); }
    @Test void captiveRecoversAtTheRetainedDeadlineAndTheInvestigationContinues() throws Exception { verify("captive"); }
    @Test void defeatedPartyRecoversItsEquipmentAndResumesTheJourney() throws Exception { verify("defeat"); }
    @Test void defeatLeavesADeadCompanionAtTheOriginalScene() throws Exception { verify("defeat-with-loss"); }

    private void verify(String outcome) throws Exception {
        Path pack = Path.of(System.getProperty("journeyPack", "docs/examples/ambush.json")).toAbsolutePath();
        BundledRuleTestProcess.runPackagedRules(temporary, HandoffProbe.class, temporary.toString(), pack.toString(), outcome);
    }

    public static final class HandoffProbe {
        public static void main(String[] args) throws Exception {
            try (var run = new Run(Path.of(args[0]).resolve(args[2]), Path.of(args[1]))) {
                switch (args[2]) {
                    case "victory" -> victory(run);
                    case "escape" -> escape(run, false);
                    case "interrupted" -> escape(run, true);
                    case "captive" -> captive(run);
                    case "defeat", "defeat-with-loss" -> {
                        defeat(run, args[2].equals("defeat-with-loss"));
                        if (run.lastScene != null) journey(run);
                        if (args[2].equals("defeat-with-loss")) {
                            assertTrue(run.card(run.wizard).health().dead());
                            assertEquals(Ref.scene(run.scene), run.place(run.wizard).space());
                        }
                    }
                    default -> throw new IllegalArgumentException(args[2]);
                }
            }
        }

        static void victory(Run run) throws Exception {
            run.openCombat();
            UUID fighter = run.fighter;
            var startingResources = run.card(fighter).resources();
            run.turn(run.south);
            run.command(Command.monsterAttack(run.south, fighter, run.monsterAction(run.south, "shortbow")), 18, 2);
            long injured = run.card(fighter).hitPoints();
            run.turn(fighter);
            run.command(Command.action(Kind.SECOND_WIND, fighter), 1);
            assertTrue(run.card(fighter).hitPoints() > injured);
            assertNotEquals(startingResources, run.card(fighter).resources());
            var casting = run.rule("character.class_cantrips", "cantrips.wizard");
            var fireBolt = run.rule("adventure.spell", "spell.fire_bolt");
            for (UUID target : run.enemies) {
                run.turn(run.wizard);
                run.command(Command.cast(run.wizard, new CastInput(casting, fireBolt, List.of(target), null, 0, null)), 18, 10);
                assertTrue(run.monster(target).dead());
                if (!target.equals(run.enemies.getLast())) run.command(Command.action(Kind.END_TURN, run.wizard));
            }
            var monsters = run.battle().monsters();
            long hp = run.card(fighter).hitPoints();
            var spent = run.card(fighter).resources();
            run.ceasefire();
            run.investigate();
            run.reopen();
            assertEquals(monsters, run.battle().monsters());
            assertEquals(hp, run.card(fighter).hitPoints());
            assertEquals(spent, run.card(fighter).resources());
            assertEquals(Status.EXPLORATION, run.battle().status());
        }

        static void escape(Run run, boolean interrupted) throws Exception {
            run.openCombat();
            UUID fleeing = run.south;
            Position stop = new Position(5, 6), exit = interrupted ? new Position(6, 6) : new Position(6, 7);
            run.command(Command.setSceneExit(exit));
            run.turn(fleeing);
            run.command(Command.move(fleeing, interrupted ? List.of(stop, exit) : List.of(exit)));
            if (interrupted) {
                assertEquals(stop, run.place(fleeing).grid());
                var flow = run.battle().activeFlow();
                var window = flow.windows().getLast();
                var reaction = window.opportunities().stream().filter(it -> it.actorId().equals(run.fighter)).findFirst().orElseThrow();
                run.command(Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, run.fighter, run.sword, flow.flowKey(),
                        flow.leafFrameKey(), window.windowKey(), reaction.opportunityKey()), 18, 8);
                run.knockout(run.fighter, 1);
                flow = run.battle().activeFlow();
                run.command(Command.continuation(fleeing, flow.flowKey(), flow.leafFrameKey(), flow.windows().getLast().windowKey()));
                assertEquals(stop, run.place(fleeing).grid());
                assertTrue(run.battle().handoff().withdrawals().isEmpty());
            } else {
                assertEquals(exit, run.place(fleeing).grid());
                var before = run.state();
                run.command(Command.action(Kind.WITHDRAW, fleeing));
                var after = run.state();
                assertEquals(before.roots().size() + 1, after.roots().size());
                assertEquals(before.characters().size(), after.characters().size());
                for (int i = 0; i < before.characters().size(); i++)
                    assertTrue(before.characters().get(i) == after.characters().get(i), "Withdrawal changed a bystander's card");
                var withdrawal = run.battle().handoff().withdrawals().getFirst();
                assertEquals(fleeing, withdrawal.actorId());
                assertEquals(after.roots().getLast().operationId(), withdrawal.operationId());
                assertEquals(exit, withdrawal.position());
            }
            run.ceasefire();
            run.reopen();
            assertEquals(interrupted ? Ref.scene(run.scene) : Ref.world(run.anchor), run.place(fleeing).space());
            assertEquals(interrupted ? stop : null, run.place(fleeing).grid());
            assertEquals(interrupted ? 0 : 1, run.battle().handoff().withdrawals().size());
            for (UUID enemy : run.enemies) if (!enemy.equals(fleeing)) assertEquals(Ref.scene(run.scene), run.place(enemy).space());
            for (UUID owner : run.party) assertEquals(Ref.scene(run.scene), run.place(owner).space());
        }

        static void captive(Run run) throws Exception {
            captureAndRecover(run);
            String note = "主持裁定：看押并问询已恢复意识的俘虏，对方拒绝提供路线。";
            run.note(note);
            run.investigate();
            run.reopen();
            assertTrue(run.state().roots().stream().anyMatch(root -> root.kind().equals("note") && root.after().equals(note)));
        }

        static void captureAndRecover(Run run) throws Exception {
            run.openCombat();
            run.turn(run.fighter);
            run.command(Command.move(run.fighter, List.of(new Position(4, 4), new Position(4, 3))));
            run.command(Command.action(Kind.BEGIN_ATTACK, run.fighter));
            run.command(Command.attack(run.fighter, run.north, run.sword), 18, 8);
            run.knockout(run.fighter, 4);
            run.ceasefire();
            run.command(Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, run.north));
            var unconscious = run.monster(run.north);
            assertTrue(unconscious.captured());
            assertEquals(0, unconscious.hitPoints());
            assertFalse(unconscious.dead());
            long deadline = unconscious.stableRecoverySecond();
            assertTrue(deadline > run.sceneSecond());
            run.reopen();
            assertEquals(unconscious, run.monster(run.north));
            run.command(Command.advanceTime(run.north, Math.toIntExact(deadline - run.sceneSecond() - 1)));
            assertEquals(0, run.monster(run.north).hitPoints());
            run.command(Command.advanceTime(run.north, 1));
            assertEquals(deadline, run.sceneSecond());
            assertEquals(1, run.monster(run.north).hitPoints());
            assertTrue(run.monster(run.north).captured());
            assertNull(run.monster(run.north).stableRecoverySecond());
        }

        static void defeat(Run run, boolean withLoss) throws Exception {
            run.openCombat();
            UUID fighter = run.fighter;
            var original = run.card(fighter).equipment();
            run.turn(run.south);
            run.command(Command.move(run.south, List.of(new Position(5, 6))));
            run.command(Command.monsterAttack(run.south, fighter, run.monsterAction(run.south, "scimitar")), 20, 6, 6);
            run.knockout(run.south, 1);
            run.ceasefire();
            if (withLoss) {
                var damage = new Schema2CharacterRuntime.HealthInput(run.rule("adventure.health", "health.srd2014"),
                        run.rule("adventure.vital_effect", "vital_effect.dm_damage"), null, "落石击中受困的法师");
                for (int i = 0; i < 16 && !run.card(run.wizard).health().dead(); i++)
                    run.command(Command.worldHealth(run.cleric, run.wizard, damage));
                assertTrue(run.card(run.wizard).health().dead());
            }
            var position = run.place(fighter);
            var health = run.card(fighter).health();
            var equipment = run.card(fighter).equipment();
            assertEquals(new Position(4, 5), position.grid());
            assertEquals(0, run.card(fighter).hitPoints());
            assertTrue(health.stable());
            assertNotNull(health.stableRecoveryMinute());
            assertTrue(run.actor(fighter).prone());
            var ground = equipment.stream().filter(item -> item.location().equals("GROUND")).toList();
            assertEquals(2, ground.size());
            for (var item : ground) {
                assertEquals(run.scene, item.groundCombatId());
                assertEquals(position.grid(), new Position(item.groundX(), item.groundY()));
            }
            run.reopen();
            assertEquals(position, run.place(fighter));
            assertEquals(health, run.card(fighter).health());
            assertEquals(equipment, run.card(fighter).equipment());
            assertTrue(run.actor(fighter).prone());
            assertEquals("SPACE_OBLIGATION_PENDING", assertThrows(StorageException.class, run::leave).code());

            var healing = new Schema2CharacterRuntime.HealthInput(run.rule("adventure.health", "health.srd2014"),
                    run.rule("adventure.vital_effect", "vital_effect.dm_healing"), null, "治疗倒地的同行者");
            run.command(Command.worldHealth(run.cleric, fighter, healing));
            run.command(Command.action(Kind.STAND_UP, fighter));
            run.command(Command.recoverDroppedItem(fighter, ground.getFirst().itemId()));
            assertEquals("SPACE_OBLIGATION_PENDING", assertThrows(StorageException.class, run::leave).code());
            run.command(Command.recoverDroppedItem(fighter, ground.getLast().itemId()));
            run.leave();
            run.reopen();
            for (UUID id : run.travelers()) assertEquals(Ref.world(run.anchor), run.place(id).space());
            var expected = original.stream().map(item -> item.location().equals("WORN") ? item
                    : new EquipmentItem(item.itemId(), item.item(), "CARRIED")).toList();
            assertEquals(expected, run.card(fighter).equipment());
        }

        static void journey(Run run) throws Exception {
            var scene = run.state().space().scenes().stream().filter(entry -> entry.name().equals(run.lastScene)).findFirst().orElseThrow();
            assertNotEquals(run.scene, scene.id());
            var recovered = run.card(run.fighter).equipment();
            var priorHistory = run.state().combats().stream().filter(history -> history.current().combatId().equals(run.scene)).findFirst().orElseThrow();
            for (UUID next : route(run.state(), run.anchor, scene.nodeId())) {
                Ref source = run.state().space().focus().space();
                long spent = run.state().space().clock(source).second();
                var travel = fields("targetNodeId", next.toString(), "minutes", "10", "adjudication", "队伍沿已知路线同行");
                travel.add("subjects", run.transferSubjects());
                run.send("travel", travel);
                assertEquals(spent + 600, run.state().space().clock(source).second());
                for (UUID id : run.travelers()) assertEquals(Ref.world(next), run.place(id).space());
            }
            var enter = fields("sceneId", scene.id().toString());
            var subjects = run.transferSubjects();
            var occupied = run.state().positions().stream().filter(position -> position.space().equals(Ref.scene(scene.id())))
                    .map(CampaignDomainData.Position::grid).collect(java.util.stream.Collectors.toCollection(HashSet::new));
            for (var entry : subjects) {
                var row = entry.getAsJsonObject();
                Position free = firstFree(scene, occupied);
                occupied.add(free);
                row.addProperty("x", Integer.toString(free.x()));
                row.addProperty("y", Integer.toString(free.y()));
                row.addProperty("side", "0");
            }
            enter.add("subjects", subjects);
            run.send("scene-enter", enter);
            run.reopen();
            assertEquals(Ref.scene(scene.id()), run.state().space().focus().space());
            assertTrue(run.battle().combatants().stream().map(Combatant::characterId).toList().containsAll(run.travelers()));
            assertEquals(recovered, run.card(run.fighter).equipment());
            assertTrue(run.state().combats().contains(priorHistory));
        }

        private static List<UUID> route(CampaignDomainData.State state, UUID from, UUID to) {
            var nodes = new ArrayDeque<UUID>(); nodes.add(from);
            var previous = new HashMap<UUID, UUID>(); previous.put(from, from);
            while (!nodes.isEmpty() && !previous.containsKey(to)) {
                UUID source = nodes.removeFirst();
                var node = state.nodes().stream().filter(candidate -> candidate.id().equals(source)).findFirst().orElseThrow();
                for (UUID next : node.adjacent()) if (previous.putIfAbsent(next, source) == null) nodes.addLast(next);
            }
            assertTrue(previous.containsKey(to), "Campaign pack must link the opening and final anchors");
            var path = new ArrayList<UUID>();
            for (UUID next = to; !next.equals(from); next = previous.get(next)) path.addFirst(next);
            return path;
        }

        private static Position firstFree(CampaignSpaceData.Scene scene, Set<Position> occupied) {
            for (int y = 0; y < scene.height(); y++) for (int x = 0; x < scene.width(); x++) {
                var position = new Position(x, y);
                if (!occupied.contains(position)) return position;
            }
            throw new AssertionError("The last scene has no landing cell for the original party");
        }

        static final class Run implements AutoCloseable {
            final CampaignStorageService host;
            final UUID scene, anchor, fighter, cleric, rogue, wizard, north, south, sword;
            final List<UUID> party, enemies;
            UUID escort;
            final String lastScene;
            private final ArrayDeque<Integer> dice = new ArrayDeque<>();

            Run(Path storage, Path pack) throws Exception {
                byte[] bytes = Files.readAllBytes(pack);
                var declaredScenes = CampaignJson.read(bytes).getAsJsonArray("scenes");
                lastScene = declaredScenes.size() > 1 ? declaredScenes.asList().getLast().getAsJsonObject().get("name").getAsString() : null;
                host = new CampaignStorageService(storage, boundary -> { }, sides -> {
                    Integer roll = dice.pollFirst();
                    assertNotNull(roll, "Unexpected d" + sides);
                    assertTrue(roll >= 1 && roll <= sides, "Scripted result outside d" + sides);
                    return roll;
                });
                host.loadPack(bytes);
                assertEquals(Status.EXPLORATION, battle().status());
                scene = battle().combatId();
                anchor = state().space().scene(scene).nodeId();
                fighter = character("fighter"); cleric = character("cleric");
                rogue = character("rogue"); wizard = character("wizard");
                party = List.of(fighter, cleric, rogue, wizard);
                north = at(5, 2); south = at(5, 7);
                enemies = List.of(north, south, at(10, 2), at(10, 7));
                assertEquals(Set.copyOf(enemies), Set.copyOf(battle().monsters().stream().map(MonsterInstance::monsterId).toList()));
                sword = card(fighter).equipment().stream().filter(item -> item.location().equals("MAIN_HAND")).findFirst().orElseThrow().itemId();
            }

            private UUID character(String type) {
                return state().characters().stream().filter(card -> card.history().current().characterClass().ruleKey().equals("class." + type)
                        && place(card.id()).space().equals(Ref.scene(scene))).findFirst().orElseThrow().id();
            }
            private UUID at(int x, int y) { return battle().combatants().stream().filter(actor -> actor.position().equals(new Position(x, y))).findFirst().orElseThrow().characterId(); }
            CampaignDomainData.State state() { return host.accessSnapshot().snapshot().domains(); }
            CampaignDomainData.Position place(UUID id) { return CampaignSpaceCommands.position(state(), id); }
            Battle battle() { return CampaignSpaceCommands.currentBattle(state()).current(); }
            Combatant actor(UUID id) { return battle().combatants().stream().filter(actor -> actor.characterId().equals(id)).findFirst().orElseThrow(); }
            MonsterInstance monster(UUID id) { return battle().monsters().stream().filter(monster -> monster.monsterId().equals(id)).findFirst().orElseThrow(); }
            long sceneSecond() { return state().space().clock(Ref.scene(scene)).second(); }
            Schema2CharacterRuntime.State card(UUID id) { return state().characters().stream().filter(card -> card.id().equals(id)).findFirst().orElseThrow().history().current(); }
            RuleIdentity rule(String type, String key) {
                return state().material().restore().rule(type, key);
            }
            EntryIdentity monsterAction(UUID id, String action) {
                var rule = monster(id).monster();
                return new EntryIdentity(rule, "actions", rule.moduleKey(), action);
            }

            void openCombat() {
                List<UUID> order = List.of(wizard, north, south, rogue, cleric, fighter, enemies.get(2), enemies.get(3));
                command(Command.reenter(wizard, order), 20, 17, 15, 12, 9, 6, 3, 1);
                assertEquals(wizard, battle().activeActor());
                assertEquals(8, battle().initiative().size());
            }
            void turn(UUID id) {
                for (int skipped = 0; skipped < 8 && !id.equals(battle().activeActor()); skipped++)
                    command(Command.action(Kind.END_TURN, battle().activeActor()));
                assertEquals(id, battle().activeActor());
            }
            void knockout(UUID attacker, int d4) {
                var flow = battle().activeFlow();
                assertNotNull(flow);
                command(Command.knockout(Kind.KNOCK_OUT, attacker, flow.flowKey(), flow.leafFrameKey()), d4);
            }
            void ceasefire() {
                command(Command.action(Kind.CONFIRM_CEASEFIRE, null));
                assertEquals(Status.EXPLORATION, battle().status());
                assertEquals(Ref.scene(scene), state().space().focus().space());
            }
            void investigate() {
                var result = check(rogue, "ability.intelligence", "proficiency.skill.investigation", 10, "查看伏击地点的线索", 14);
                assertTrue(result.success());
                assertEquals(14, result.selectedD20());
            }
            Schema2CharacterRuntime.CheckResult check(UUID character, String ability, String skill, int dc, String subject, int roll) {
                var check = new Schema2CharacterRuntime.CheckInput(rule("adventure.check", "check.srd2014"), "SKILL",
                        ability, rule("character.proficiency", skill), dc, false, false, subject);
                var command = new Schema2CharacterRuntime.Command("CHECK_RESOLVED", null, 0, null, null, null,
                        Schema2CharacterRuntime.GrowthChoices.EMPTY, null, check);
                characterCommand(character, command, roll);
                return state().characters().stream().filter(card -> card.id().equals(character)).findFirst().orElseThrow()
                        .history().events().getLast().checkResult();
            }
            void characterCommand(UUID character, Schema2CharacterRuntime.Command command, Integer... rolls) {
                var input = fields("characterId", character.toString(), "characterVersion", Long.toString(card(character).version()));
                input.add("command", CampaignDomainCodec.toJson(command));
                assertTrue(dice.isEmpty());
                dice.addAll(List.of(rolls));
                send("character-command", input);
                assertTrue(dice.isEmpty(), "Undrawn dice for " + command.kind());
            }
            void note(String text) { send("note", fields("text", text)); }
            void command(Command command, Integer... rolls) {
                assertTrue(dice.isEmpty());
                dice.addAll(List.of(rolls));
                var before = battle();
                var input = fields("combatId", before.combatId().toString(), "combatVersion", Long.toString(before.version()));
                input.add("command", CampaignDomainCodec.toJson(command));
                if (command.kind() == Kind.RECOVER_DROPPED_ITEM)
                    input.addProperty("characterVersion", Long.toString(card(command.actorId()).version()));
                send("combat-command", input);
                assertTrue(dice.isEmpty(), "Undrawn dice for " + command.kind());
            }
            void send(String action, JsonObject input) { CampaignSpaceFixtures.command(host, action, input); }
            List<UUID> travelers() {
                var traveling = new ArrayList<>(party.stream().filter(id -> !card(id).health().dead()).toList());
                if (escort != null) traveling.add(escort);
                return traveling;
            }
            JsonArray transferSubjects() {
                var subjects = new JsonArray();
                for (UUID id : travelers()) subjects.add(fields("id", id.toString(), "version", Long.toString(place(id).version())));
                return subjects;
            }
            void leave() {
                var input = new JsonObject(); input.add("subjects", transferSubjects());
                send("scene-leave", input);
            }
            void reopen() {
                var before = host.accessSnapshot();
                host.save(UUID.randomUUID().toString(), before.epoch(), before.revision());
                String key = host.end(UUID.randomUUID().toString(), before.epoch(), before.revision()).fileKey();
                host.open(key);
                assertEquals(before.snapshot(), host.accessSnapshot().snapshot());
                assertNotEquals(before.epoch(), host.accessSnapshot().epoch());
            }
            @Override public void close() throws Exception { host.close(); }
        }

        private static JsonObject fields(String... pairs) {
            var input = new JsonObject();
            for (int i = 0; i < pairs.length; i += 2) input.addProperty(pairs[i], pairs[i + 1]);
            return input;
        }
    }
}
