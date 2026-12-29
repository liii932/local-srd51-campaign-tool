package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatState.*;
import com.dndtool.service.storage.CampaignSpaceData.Ref;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** A real storage root and a scripted die source for adventures starting at the road bend. */
final class CampaignAdventureRun implements AutoCloseable {
    private final Path storage;
    CampaignStorageService host;
    final UUID scene, anchor, fighter, cleric, rogue, wizard, north, south, sword;
    final List<UUID> party, enemies;
    UUID escort;
    final List<UUID> packedScenes;
    private final ArrayDeque<Integer> dice = new ArrayDeque<>();

    CampaignAdventureRun(Path storage, Path pack) throws IOException {
        byte[] bytes = Files.readAllBytes(pack);
        this.storage = storage;
        host = startHost();
        host.loadPack(bytes);
        // The loader creates scenes in declaration order. Display names need not be unique.
        packedScenes = state().roots().stream().filter(r -> r.kind().equals("scene-create"))
                .map(CampaignDomainData.Root::subjectId).toList();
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

    private CampaignStorageService startHost() throws IOException {
        return new CampaignStorageService(storage, boundary -> { }, sides -> {
            Integer roll = dice.pollFirst();
            assertNotNull(roll, "Unexpected d" + sides);
            assertTrue(roll >= 1 && roll <= sides, "Scripted result outside d" + sides);
            return roll;
        });
    }

    void interruptAndRecover() throws IOException {
        var before = host.accessSnapshot();
        host.close();
        host = startHost();
        assertEquals(List.of(before.runId()), host.status().residualRunIds());
        host.recover(before.runId());
        var recovered = host.accessSnapshot();
        assertEquals(before.runId(), recovered.runId());
        assertNotEquals(before.epoch(), recovered.epoch());
        assertEquals(before.revision(), recovered.revision());
        assertEquals(before.snapshot(), recovered.snapshot());
    }

    void travel(UUID destination, int minutes) {
        var input = elapsed(minutes);
        input.addProperty("targetNodeId", destination.toString());
        input.add("subjects", transferSubjects());
        send("travel", input);
        assertEquals(Ref.world(destination), state().space().focus().space());
        for (var id : travelers()) assertEquals(Ref.world(destination), place(id).space());
    }

    void advance(int minutes) { send("space-time", elapsed(minutes)); }

    private static JsonObject elapsed(int minutes) {
        return fields("minutes", Integer.toString(minutes), "adjudication", "主持人按当前路况裁定耗时");
    }

    void enter(UUID destination) { enter(destination, 1, 1); }

    void enter(UUID destination, int firstX, int step) { enter(destination, travelers(), firstX, step); }

    void enter(UUID destination, List<UUID> selected, int firstX, int step) {
        var input = fields("sceneId", destination.toString());
        var subjects = transferSubjects(selected);
        for (int i = 0; i < subjects.size(); i++) {
            var row = subjects.get(i).getAsJsonObject();
            row.addProperty("x", Integer.toString(firstX + i * step));
            row.addProperty("y", "4");
            row.addProperty("side", "0");
        }
        input.add("subjects", subjects);
        send("scene-enter", input);
        assertEquals(Ref.scene(destination), state().space().focus().space());
        assertEquals(Status.EXPLORATION, battle().status());
        for (var id : selected) assertEquals(Ref.scene(destination), place(id).space());
    }

    static JsonObject fields(String... pairs) {
        var input = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) input.addProperty(pairs[i], pairs[i + 1]);
        return input;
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
        int turns = battle().initiative().size();
        for (int skipped = 0; skipped < turns && !id.equals(battle().activeActor()); skipped++)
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
    JsonArray transferSubjects() { return transferSubjects(travelers()); }
    private JsonArray transferSubjects(List<UUID> selected) {
        var subjects = new JsonArray();
        for (UUID id : selected) subjects.add(fields("id", id.toString(), "version", Long.toString(place(id).version())));
        return subjects;
    }
    void leave() { leave(travelers()); }
    void leave(List<UUID> selected) {
        var input = new JsonObject(); input.add("subjects", transferSubjects(selected));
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
    @Override public void close() throws IOException { host.close(); }
}
