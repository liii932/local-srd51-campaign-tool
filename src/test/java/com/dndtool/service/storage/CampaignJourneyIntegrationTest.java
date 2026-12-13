package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.GrowthChoices;
import com.dndtool.service.Schema2CharacterRuntime.RestInput;
import com.dndtool.service.Schema2CombatState.*;
import com.dndtool.service.storage.CampaignAmbushHandoffIntegrationTest.HandoffProbe;
import com.dndtool.service.storage.CampaignAmbushHandoffIntegrationTest.HandoffProbe.Run;
import com.dndtool.service.storage.CampaignSpaceData.Ref;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CampaignJourneyIntegrationTest {
    @TempDir Path temporary;

    @Test void investigationRestAndSecondEncounterSurviveReturningToTheFirstScene() throws Exception { verify("track"); }
    @Test void aRecoveredGuideCanBypassBothHazardsAndRevisitTheSameGuards() throws Exception { verify("guide"); }
    @Test void directTravelKeepsTheAbsentEnemyOutOfTheReturnedRoster() throws Exception { verify("direct"); }

    private void verify(String path) throws Exception {
        var pack = Path.of(System.getProperty("journeyPack", "docs/examples/journey.json")).toAbsolutePath();
        BundledRuleTestProcess.runPackagedRules(temporary, JourneyProbe.class, temporary.toString(), pack.toString(), path);
    }

    public static final class JourneyProbe {
        public static void main(String[] args) throws Exception {
            boolean guide = args[2].equals("guide"), rest = args[2].equals("track");
            try (var run = new Run(Path.of(args[0]).resolve(args[2]), Path.of(args[1]))) {
                var initial = run.state();
                assertEquals(3, initial.nodes().size());
                assertEquals(4, initial.nodes().stream().mapToInt(node -> node.adjacent().size()).sum());
                assertEquals(3, initial.space().scenes().size());
                assertEquals(4, run.party.size());
                assertTrue(initial.roots().stream().allMatch(root -> root.rolls().isEmpty()));
                assertTrue(initial.combats().stream().allMatch(h -> h.current().status() == Status.EXPLORATION));
                var last = initial.space().scenes().stream().filter(s -> s.name().equals(run.lastScene)).findFirst().orElseThrow();
                var watch = initial.space().scenes().stream().filter(s -> !s.id().equals(last.id()) && !s.id().equals(run.scene))
                        .findFirst().orElseThrow();
                assertEquals(last.nodeId(), watch.nodeId());
                UUID midway = initial.nodes().stream().filter(n -> n.adjacent().size() == 2).findFirst().orElseThrow().id();
                var guards = initial.positions().stream().filter(p -> p.space().equals(Ref.scene(watch.id()))).toList();
                assertFalse(guards.isEmpty());
                if (guide) {
                    HandoffProbe.captureAndRecover(run);
                    run.escort = run.north;
                    run.note("问询后同意带队，已确认引路人。");
                } else if (rest) {
                    HandoffProbe.victory(run);
                } else {
                    HandoffProbe.escape(run, false);
                }
                var outcome = run.state().space().monsters();
                var firstHistory = CampaignSpaceCommands.currentBattle(run.state()).events();
                run.leave();
                run.note("勘查现场，已发现通向下一处的路。");
                var discovery = run.state().roots().getLast();
                if (!guide) {
                    var details = run.check(run.rogue, "ability.wisdom", "proficiency.skill.survival", 10, "辨认足迹细节", 1);
                    assertFalse(details.success());
                    assertEquals(1, details.selectedD20());
                    assertTrue(run.state().roots().contains(discovery));
                    run.note("足迹数量未明，沿已确认的路线出发。");
                }
                long source = clock(run, run.anchor);
                var resources = run.card(run.fighter).resources();
                if (rest) {
                    restCommand(run, "REST_STARTED", "SHORT_REST", null, 0);
                    var before = run.host.accessSnapshot();
                    assertEquals("SPACE_OBLIGATION_PENDING", assertThrows(StorageException.class,
                            () -> travel(run, midway, 10)).code());
                    assertEquals(before, run.host.accessSnapshot());
                    restCommand(run, "TIME_ADVANCED", null, "LIGHT", 60);
                    restCommand(run, "REST_COMPLETED", null, null, 0);
                    restCommand(run, "REST_ENDED", null, null, 0);
                    assertNotEquals(resources, run.card(run.fighter).resources());
                }
                var inventory = run.card(run.fighter).equipment();
                long hp = run.card(run.fighter).hitPoints();
                var slot = run.rule("character.resource", "resource.cleric.slot1");
                run.characterCommand(run.cleric, new Schema2CharacterRuntime.Command("RESOURCE_SPENT", slot, 1, null, null));
                var slots = run.card(run.cleric).resources();
                var spent = slots.stream().filter(resource -> resource.identity().equals(slot)).findFirst().orElseThrow();
                assertEquals(spent.maximum() - 1, spent.current());
                travel(run, midway, 10);
                assertEquals(source + (rest ? 4200 : 600), clock(run, run.anchor));
                if (!rest) assertEquals(resources, run.card(run.fighter).resources());
                if (!guide) {
                    var passive = new Schema2CharacterRuntime.CheckInput(run.state().material().restore().checkRule(),
                            "SKILL", "ability.wisdom", run.rule("character.proficiency", "proficiency.skill.perception"),
                            12, false, false, "领队留意路况");
                    run.characterCommand(run.cleric, new Schema2CharacterRuntime.Command(Schema2CharacterRuntime.PASSIVE_CHECK,
                            null, 0, null, null, null, GrowthChoices.EMPTY, null, passive));
                    assertTrue(run.state().roots().getLast().rolls().isEmpty());
                }
                run.note(guide ? "第一段随向导绕过，下一步走第二段。" : "第一段已检查，下一步走第二段。");
                run.reopen();
                assertTrue(run.state().roots().getLast().after().contains("下一步走第二段"));
                assertEquals(Ref.world(midway), run.state().space().focus().space());
                advance(run, 10);
                if (!guide) {
                    var check = run.check(run.cleric, "ability.wisdom", "proficiency.skill.perception", 15, "主动搜索第二段", 19);
                    assertTrue(check.success());
                    assertEquals(19, run.state().roots().getLast().rolls().getFirst().value());
                }
                run.note(guide ? "向导带队绕过第二处危险。" : "已发现第二处危险并绕行。");
                travel(run, last.nodeId(), 70);
                assertEquals(4800, clock(run, midway));
                enter(run, watch.id());
                if (guide) {
                    assertTrue(run.monster(run.escort).captured());
                    run.note("守卫警觉，暂退后重新接近。");
                    run.leave();
                    enter(run, watch.id());
                    assertTrue(run.state().positions().containsAll(guards));
                }
                run.note("已通过前哨。");
                run.leave();
                enter(run, last.id());
                assertEquals(0, clock(run, last.nodeId()));
                assertEquals(inventory, run.card(run.fighter).equipment());
                assertEquals(hp, run.card(run.fighter).hitPoints());
                assertEquals(slots, run.card(run.cleric).resources());
                if (guide) {
                    assertFalse(run.check(run.cleric, "ability.wisdom", "proficiency.skill.animal_handling",
                            15, "初次安抚", 1).success());
                    run.note("第一次未能安抚，主持人根据新条件允许再试。");
                    assertTrue(run.check(run.cleric, "ability.wisdom", "proficiency.skill.animal_handling",
                            10, "提供食物后再次尝试", 18).success());
                    assertEquals(Status.EXPLORATION, run.battle().status());
                } else {
                    var order = run.battle().combatants().stream().map(Combatant::characterId).toList();
                    Integer[] fresh = new Integer[order.size()];
                    Arrays.fill(fresh, 11);
                    run.command(Command.reenter(run.fighter, order), fresh);
                    assertEquals(Status.ACTIVE, run.battle().status());
                    assertEquals(order.size(), run.state().roots().getLast().rolls().size());
                    assertTrue(run.battle().initiative().stream().allMatch(i -> i.d20() == 11));
                    run.command(Command.action(Kind.DODGE, run.battle().activeActor()));
                    run.command(Command.action(Kind.CONFIRM_CEASEFIRE, null));
                }
                run.note("已抵达终点，仍可继续探索。");
                run.reopen();
                assertEquals(Ref.scene(last.id()), run.state().space().focus().space());
                assertEquals(slots, run.card(run.cleric).resources());
                if (guide) assertTrue(run.monster(run.escort).captured());
                run.leave();
                travel(run, midway, 70);
                travel(run, run.anchor, 20);
                enter(run, run.scene);
                run.reopen();
                assertEquals(firstHistory, CampaignSpaceCommands.currentBattle(run.state()).events().subList(0, firstHistory.size()));
                assertTrue(run.state().roots().contains(discovery));
                for (var original : outcome) {
                    var current = run.state().space().monsters().stream().filter(m -> m.id().equals(original.id())).findFirst().orElseThrow();
                    assertEquals(original.hitPoints(), current.hitPoints());
                    assertEquals(original.dead(), current.dead());
                }
                if (!rest && !guide) {
                    assertEquals(Ref.world(run.anchor), run.place(run.south).space());
                    assertTrue(run.battle().combatants().stream().noneMatch(c -> c.characterId().equals(run.south)));
                }
                run.investigate();
                run.reopen();
            }
        }

        private static void restCommand(Run run, String kind, String rest, String activity, int minutes) {
            run.characterCommand(run.fighter, new Schema2CharacterRuntime.Command(kind, null, 0, null, null, null,
                    GrowthChoices.EMPTY, new RestInput(rest, activity, minutes, 0, Map.of())));
        }

        private static long clock(Run run, UUID node) { return run.state().space().clock(Ref.world(node)).second(); }

        private static JsonObject elapsed(int minutes) {
            var input = new JsonObject();
            input.addProperty("minutes", Integer.toString(minutes));
            input.addProperty("adjudication", "主持人按当前路况裁定耗时");
            return input;
        }

        private static void advance(Run run, int minutes) { run.send("space-time", elapsed(minutes)); }

        private static void travel(Run run, UUID destination, int minutes) {
            var input = elapsed(minutes);
            input.addProperty("targetNodeId", destination.toString());
            input.add("subjects", run.transferSubjects());
            run.send("travel", input);
            assertEquals(Ref.world(destination), run.state().space().focus().space());
            for (var id : run.travelers()) assertEquals(Ref.world(destination), run.place(id).space());
        }

        private static void enter(Run run, UUID scene) {
            var input = new JsonObject();
            input.addProperty("sceneId", scene.toString());
            var subjects = run.transferSubjects();
            for (int i = 0; i < subjects.size(); i++) {
                var row = subjects.get(i).getAsJsonObject();
                row.addProperty("x", Integer.toString(1 + i));
                row.addProperty("y", "4");
                row.addProperty("side", "0");
            }
            input.add("subjects", subjects);
            run.send("scene-enter", input);
            assertEquals(Ref.scene(scene), run.state().space().focus().space());
            assertEquals(Status.EXPLORATION, run.battle().status());
            for (var id : run.travelers()) assertEquals(Ref.scene(scene), run.place(id).space());
        }
    }
}
