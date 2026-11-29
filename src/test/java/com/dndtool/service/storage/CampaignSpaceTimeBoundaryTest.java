package com.dndtool.service.storage;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2CombatState.Kind;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.dndtool.service.storage.CampaignSpaceData.Ref;
import static org.junit.jupiter.api.Assertions.*;

class CampaignSpaceTimeBoundaryTest {
    @TempDir Path temporary;

    @Test void reenteringTheSameWorldNeverReusesAPlacementVersion() {
        var fixture = new Fixture();
        UUID node = fixture.node("营地"); fixture.focus(node);
        fixture.send("manual-create", object("name", "向导", "kind", "NPC", "template", "blank"));
        UUID character = fixture.state().manual().characters().getFirst().id();
        fixture.send("position", object("characterId", character, "nodeId", node));
        fixture.send("space-unplace", object("characterId", character, "version", 0, "adjudication", "离开本次冒险"));
        fixture.send("position", object("characterId", character, "nodeId", node));
        assertEquals(1, CampaignSpaceCommands.position(fixture.state(), character).version());
        var before = fixture.snapshot;
        assertEquals("STALE_POSITION", assertThrows(StorageException.class, () -> fixture.send("space-unplace",
                object("characterId", character, "version", 0, "adjudication", "过期提交"))).code());
        assertEquals(before, fixture.snapshot);
    }

    @Test void stableRecoveryCarriesRemainingTimeAcrossOlderAndNewerClocks() {
        var fixture = new Fixture();
        UUID source = fixture.node("旧营地"), destination = fixture.node("先行营地");
        fixture.focus(destination);
        fixture.time(500);
        fixture.focus(source);
        fixture.send("node-link", object("from", source, "to", destination));
        fixture.send("character-create", object("name", "伤员", "kind", "PC", "classKey", "fighter", "backgroundKey", "acolyte"));
        UUID character = fixture.state().characters().getFirst().id();
        fixture.send("position", object("characterId", character, "nodeId", source));
        fixture.time(100);
        var rules = CampaignRuleFixtures.rules();
        var damage = new HealthInput(rules.rule("adventure.health", "health.srd2014"),
                rules.rule("adventure.vital_effect", "vital_effect.dm_damage"), null, "DM裁定落石伤害");
        fixture.character(character, health("HEALTH_EFFECT_RESOLVED", damage));
        fixture.character(character, health("HEALTH_EFFECT_RESOLVED", damage));
        assertEquals(0, fixture.character().hitPoints());
        var death = new HealthInput(damage.rule(), null, null, "DM确认死亡豁免");
        for (int i = 0; i < 3; i++) fixture.character(character, health("DEATH_SAVE_RESOLVED", death));
        assertTrue(fixture.character().health().stable());
        assertEquals(160, fixture.character().health().stableRecoveryMinute());

        JsonObject travel = object("targetNodeId", destination, "minutes", 10, "adjudication", "同伴护送到先行营地");
        JsonArray selection = new JsonArray(); selection.add(object("id", character, "version", 0)); travel.add("subjects", selection);
        fixture.send("travel", travel);
        assertEquals(110, fixture.character().rest().minute());
        assertEquals(500 * 60, fixture.state().space().clock(CampaignSpaceData.Ref.world(destination)).second());
        assertEquals(160, fixture.character().health().stableRecoveryMinute());
        var saved = new CampaignCodec().encode(new CampaignData.Document(UUID.randomUUID().toString(), fixture.snapshot));
        assertEquals(fixture.snapshot, new CampaignCodec().decode(saved).snapshot());

        fixture.focus(source); fixture.time(20);
        assertEquals(110, fixture.character().rest().minute());
        fixture.focus(destination); fixture.time(49);
        assertEquals(0, fixture.character().hitPoints());
        fixture.time(1);
        assertEquals(1, fixture.character().hitPoints());
        assertFalse(fixture.character().health().stable());
        assertEquals(160, fixture.character().rest().minute());
    }

    @Test void stableMonsterRecoveryUsesOnlyElapsedTimeInItsCurrentSpace() throws IOException {
        var fixture = knockoutFixture();
        Ref source = Ref.world(fixture.node("渡口")), destination = Ref.world(fixture.node("高地营地"));
        fixture.focus(destination);
        fixture.time(50);
        fixture.focus(source);
        fixture.time(100);
        fixture.send("node-link", object("from", source.id(), "to", destination.id()));

        fixture.send("character-create", object("name", "护送战士", "kind", "PC", "classKey", "fighter", "backgroundKey", "acolyte"));
        UUID fighter = fixture.character().characterId();
        fixture.send("position", object("characterId", fighter, "nodeId", source.id()));
        var rules = CampaignRuleFixtures.rules();
        fixture.character(fighter, equipment("ITEM_ACQUIRED", new EquipmentInput(UUID.randomUUID(),
                rules.rule("equipment.item", "item.longsword"), "CARRIED", "取得长剑")));
        UUID sword = fixture.state().roots().getLast().operationId();
        fixture.character(fighter, equipment("ITEM_EQUIPPED", new EquipmentInput(sword, null, "MAIN_HAND", "持长剑")));
        var monsterRequest = object("name", "受伤地精");
        monsterRequest.add("monster", CampaignDomainCodec.toJson(rules.rule("adventure.monster", "monster.goblin")));
        fixture.send("monster-create", monsterRequest);
        UUID monster = fixture.monster().id();
        fixture.send("scene-create", object("nodeId", source.id(), "name", "渡口遭遇", "resolution", "RULES", "width", 4, "height", 4));
        Ref scene = Ref.scene(fixture.state().roots().getLast().subjectId());
        var admission = object("sceneId", scene.id());
        var deployments = new JsonArray();
        deployments.add(object("id", fighter, "version", 0, "x", 0, "y", 0, "side", 0));
        deployments.add(object("id", monster, "version", 0, "x", 1, "y", 0, "side", 1));
        admission.add("subjects", deployments);
        fixture.send("scene-enter", admission);

        fixture.combat(Schema2CombatState.Command.reenter(fighter, List.of(fighter, monster)), 20, 1);
        fixture.combat(Schema2CombatState.Command.action(Kind.BEGIN_ATTACK, fighter));
        fixture.combat(Schema2CombatState.Command.attack(fighter, monster, sword), 18, 8);
        var pending = CampaignSpaceCommands.currentBattle(fixture.state()).current().activeFlow();
        assertNotNull(pending, "Lethal melee damage should offer the knockout choice");
        fixture.combat(Schema2CombatState.Command.knockout(Kind.KNOCK_OUT, fighter, pending.flowKey(), pending.leafFrameKey()), 1);
        assertEquals(3600L, fixture.monster().stableRecoverySecond());
        assertTrue(fixture.monster().prone());

        fixture.combat(Schema2CombatState.Command.action(Kind.CONFIRM_CEASEFIRE, null));
        fixture.combat(Schema2CombatState.Command.advanceTime(monster, 54));
        assertEquals(60, fixture.state().space().clock(scene).second());
        var departure = new JsonObject();
        departure.add("subjects", fixture.select(monster));
        fixture.send("scene-leave", departure);
        assertEquals(source, CampaignSpaceCommands.position(fixture.state(), monster).space());
        assertEquals(159 * 60L, fixture.monster().stableRecoverySecond());

        var travel = object("targetNodeId", destination.id(), "minutes", 10, "adjudication", "同伴护送怪物");
        travel.add("subjects", fixture.select(monster));
        fixture.send("travel", travel);
        var recovering = fixture.monster();
        assertEquals(destination, CampaignSpaceCommands.position(fixture.state(), monster).space());
        assertEquals(110 * 60L, fixture.state().space().clock(source).second());
        assertEquals(50 * 60L, fixture.state().space().clock(destination).second());
        assertEquals(99 * 60L, recovering.stableRecoverySecond());
        assertEquals(0, recovering.hitPoints());
        assertFalse(recovering.dead());
        assertTrue(recovering.prone());

        fixture.focus(source);
        fixture.time(500);
        assertEquals(610 * 60L, fixture.state().space().clock(source).second());
        assertEquals(50 * 60L, fixture.state().space().clock(destination).second());
        assertEquals(recovering, fixture.monster());

        fixture.focus(destination);
        fixture.time(48);
        assertEquals(recovering, fixture.monster());
        fixture.time(1);
        var recovered = fixture.monster();
        assertEquals(99 * 60L, fixture.state().space().clock(destination).second());
        assertEquals(recovering.version() + 1, recovered.version());
        assertEquals(1, recovered.hitPoints());
        assertFalse(recovered.dead());
        assertNull(recovered.stableRecoverySecond());
        assertTrue(recovered.prone());
        assertEquals(recovering.actions(), recovered.actions());

        fixture.time(1);
        assertEquals(recovered, fixture.monster());
    }

    @Test void spatialMutationRollsBackAndDamagedClockProjectionNeverRepairsItself() throws Exception {
        AtomicBoolean fail = new AtomicBoolean();
        Path root = temporary.resolve("spatial-projection");
        try (var service = new CampaignStorageService(root, boundary -> {
            if (fail.get() && boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE)
                throw new IllegalStateException("injected spatial write failure");
        })) {
            CampaignRuleFixtures.create(service, "空间原子性");
            UUID node = CampaignSpaceFixtures.world(service, "营地");
            var before = service.current(); fail.set(true);
            assertThrows(IllegalStateException.class, () -> CampaignSpaceFixtures.command(service, "space-time",
                    object("minutes", 1, "adjudication", "等待一分钟")));
            fail.set(false);
            assertEquals(before.domain(), service.current().domain());
            assertEquals(before.revision(), service.current().revision());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("runs").resolve(service.status().runId()).resolve("run.db"));
                 var statement = connection.createStatement()) {
                assertEquals(1, statement.executeUpdate("UPDATE scenes_clock SET second=1"));
            }
            assertThrows(StorageException.class, service::current);
            assertEquals("BLOCKED", service.status().state());
        }
    }

    @Test void coherentReplacementFactsStillCannotChangeTheAcceptedRequest() throws Exception {
        Path root = temporary.resolve("receipt-request");
        try (var service = new CampaignStorageService(root)) {
            CampaignRuleFixtures.create(service, "准确请求");
            var initial = service.accessSnapshot().snapshot();
            CampaignSpaceFixtures.command(service, "manual-create", object("name", "原卡", "kind", "NPC", "template", "blank"));
            var accepted = service.accessSnapshot().snapshot().domains().roots().getFirst();
            var replacement = new CampaignDomainCommands().apply(initial, "manual-create",
                    CampaignSpaceFixtures.focused(initial.domains(), object("name", "伪造卡", "kind", "NPC", "template", "blank")),
                    accepted.operationId(), accepted.intent(), sides -> { throw new AssertionError(); }, accepted.actor());
            CampaignData.validate(new CampaignData.Snapshot(initial.campaignId(), initial.name(), replacement));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + root.resolve("runs").resolve(service.status().runId()).resolve("run.db"))) {
                connection.setAutoCommit(false);
                new com.dndtool.persistence.storage.CampaignDomainRepository().write(connection, replacement);
                connection.commit();
            }
            assertEquals("STORAGE_INTEGRITY", assertThrows(StorageException.class, service::current).code());
        }
    }

    private static Fixture knockoutFixture() throws IOException {
        var artifacts = new ArrayList<>(BundledCampaignRules.artifacts(BundledCampaignRules.STANDARD));
        var characters = artifacts.get(1);
        var rows = CampaignRuleSupportTest.authorRows(characters, "rules.json");
        CampaignRuleSupportTest.authorRow(rows, "rule_key", "health.srd2014").addProperty("allow_melee_knockout", true);
        artifacts.set(1, CampaignRuleSupportTest.replaceAuthorRows(characters, Map.of("rules.json", rows)));
        var initial = CampaignDomainData.State.initial(ProductionSchema2Projection.compose(artifacts));
        return new Fixture(new CampaignData.Snapshot(UUID.randomUUID().toString(), "怪物恢复时间", initial));
    }

    private static Command equipment(String kind, EquipmentInput input) {
        return new Command(kind, null, 0, null, null, null, GrowthChoices.EMPTY, null, null, input, null);
    }

    private static Command health(String kind, HealthInput input) {
        return new Command(kind, null, 0, null, null, null, GrowthChoices.EMPTY, null, null, null, input);
    }
    private static JsonObject object(Object... fields) {
        JsonObject input = new JsonObject();
        for (int i = 0; i < fields.length; i += 2) input.addProperty(fields[i].toString(), fields[i + 1].toString());
        return input;
    }
    private static final class Fixture {
        CampaignData.Snapshot snapshot;
        Fixture() { this(CampaignRuleFixtures.snapshot(UUID.randomUUID().toString(), "个人恢复时间")); }
        Fixture(CampaignData.Snapshot snapshot) { this.snapshot = snapshot; }
        CampaignDomainData.State state() { return snapshot.domains(); }
        Schema2CharacterRuntime.State character() { return state().characters().getFirst().history().current(); }
        void send(String action, JsonObject input) { send(action, input, sides -> sides == 20 ? 10 : 1); }
        void send(String action, JsonObject input, IntUnaryOperator dice) {
            var state = new CampaignDomainCommands().apply(snapshot, action, CampaignSpaceFixtures.focused(state(), input),
                    UUID.randomUUID(), "0".repeat(64), dice);
            snapshot = CampaignData.validate(new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state));
        }
        UUID node(String name) { send("node-create", object("name", name)); return state().roots().getLast().subjectId(); }
        void focus(UUID node) { focus(Ref.world(node)); }
        void focus(Ref ref) { send("focus-set", CampaignSpaceFixtures.target(ref)); }
        CampaignSpaceData.Monster monster() { return state().space().monsters().getFirst(); }
        JsonArray select(UUID subject) {
            var rows = new JsonArray();
            rows.add(object("id", subject, "version", CampaignSpaceCommands.position(state(), subject).version()));
            return rows;
        }
        void combat(Schema2CombatState.Command command, int... rolls) {
            var battle = CampaignSpaceCommands.currentBattle(state()).current();
            var input = object("combatId", battle.combatId(), "combatVersion", battle.version());
            input.add("command", CampaignDomainCodec.toJson(command));
            var expectedRolls = Arrays.stream(rolls).iterator();
            send("combat-command", input, sides -> {
                assertTrue(expectedRolls.hasNext(), () -> "Unexpected d" + sides);
                return expectedRolls.nextInt();
            });
            assertFalse(expectedRolls.hasNext(), "Unused scripted rolls");
        }
        void time(int minutes) { send("space-time", object("minutes", minutes, "adjudication", "DM裁定经过时间")); }
        void character(UUID id, Command command) {
            var input = object("characterId", id, "characterVersion", character().version());
            input.add("command", CampaignDomainCodec.toJson(command)); send("character-command", input);
        }
    }
}
