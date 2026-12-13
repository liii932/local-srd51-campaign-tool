package com.dndtool.service.storage;

import com.dndtool.module.composition.Schema2CompositionKernel.EntryIdentity;
import com.dndtool.service.Schema2CharacterRuntime;

import com.dndtool.service.Schema2CombatState;
import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.dndtool.service.storage.CampaignParticipationData.*;
import static com.dndtool.service.Schema2CombatState.*;
import static org.junit.jupiter.api.Assertions.*;

/** Current player acceptance boundaries on disposable SQLite; no listener or browser is started. */
class PlayerParticipationAcceptanceTest {
    private static final String REVEALED_WOLF = "林间灰狼";
    private static final String HIDDEN_WOLF = "密伏黑狼";
    private static final String OUTSIDE_WOLF = "营地外的白狼";
    private static final String FIGHTER = "持剑战士";
    private static final String SCENE = "林中战场";
    private static final Position WOLF_START = new Position(1, 1);
    private static final Position FIGHTER_START = new Position(2, 2);
    private static final List<Position> WOLF_ROUTE = List.of(new Position(2, 1), new Position(3, 0), new Position(4, 0));
    @TempDir Path temporary;

    @Test void invitationRotationExactExpiryAndClosureDoNotRevokeAlreadyApprovedPlayers() throws Exception {
        try (Fixture f = new Fixture("invitations")) {
            String initial = f.invitation;
            Seat approved = f.approve("已核对玩家");
            var business = f.storage.accessSnapshot();
            JsonObject rotated = f.host("invite", object());
            f.invitation = rotated.get("invitation").getAsString();
            assertNotEquals(initial, f.invitation);
            assertEquals("PLAYER_INVITATION_INVALID", f.rejectedJoin(initial).code());
            assertEquals(business, f.storage.accessSnapshot());

            f.clock.setMillis(Long.parseLong(rotated.get("invitationExpires").getAsString()));
            assertEquals("PLAYER_INVITATION_INVALID", f.rejectedJoin(f.invitation).code());
            assertFalse(f.gateway.hostState().get("invitationOpen").getAsBoolean());
            assertEquals("APPROVED", f.read(approved).getAsJsonObject("session").get("status").getAsString());
            assertEquals(business, f.storage.accessSnapshot());

            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            f.host("close", object());
            assertEquals("PLAYER_INVITATION_INVALID", f.rejectedJoin(f.invitation).code());
            assertEquals("APPROVED", f.read(approved).getAsJsonObject("session").get("status").getAsString());
            f.takeover(approved);
            assertTrue(f.read(approved).getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            assertEquals(0, f.gateway.hostState().getAsJsonArray("applications").size());
            assertEquals(business, f.storage.accessSnapshot(), "invalid joins must not create members, consume game dice or append roots");
        }
    }

    @Test void endAndFileReopenRequireFreshApprovalAndNeverReinterpretAnOldReceipt() throws Exception {
        try (Fixture f = new Fixture("new-run")) {
            UUID pc = f.character("战士", "PC");
            f.acquire(pc, false);
            Seat old = f.approve("玩家"); f.assign(pc, old.member); f.permit(pc); f.takeover(old);
            JsonObject option = f.option(old, "装备 ");
            JsonObject original = f.command(old, option);
            JsonObject accepted = f.post(old, "command", original).body();
            assertEquals("ACCEPTED", accepted.getAsJsonObject("receipt").get("state").getAsString());
            JsonObject exact = receiptIdentity(original);
            assertEquals(accepted.get("receipt"), f.post(old, "receipt", exact).body().get("receipt"));
            var previous = f.storage.accessSnapshot();
            var current = f.storage.current(); String file = f.storage.end(uuid(), current.epoch(), current.revision()).fileKey();
            assertEquals("IDLE", f.storage.status().state());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(old)).code());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.post(old, "receipt", exact)).code());

            f.storage.open(file);
            var reopened = f.storage.accessSnapshot();
            assertNotEquals(previous.runId(), reopened.runId());
            assertEquals(previous.snapshot(), reopened.snapshot(), "portable participation and accepted business facts remain intact");
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            var anonymous = f.gateway.read(null, null, true);
            assertEquals("PLAYER_DEVICE_REAPPROVAL_REQUIRED", assertThrows(PlayerGatewayException.class,
                    () -> f.gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "resume", object(), old.device)).code());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.post(old, "receipt", exact)).code());
            Seat newlyApproved = f.approve("重新现场核对", old.member);
            var beforeLookup = f.storage.accessSnapshot();
            JsonObject result = f.post(newlyApproved, "receipt", exact).body();
            assertEquals("UNVERIFIED", result.getAsJsonObject("receipt").get("state").getAsString());
            JsonObject closed = f.post(newlyApproved, "receipt-close", closureIdentity(original, option)).body();
            assertEquals("UNVERIFIED", closed.getAsJsonObject("receipt").get("state").getAsString());
            assertFalse(result.getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            assertEquals(beforeLookup, f.storage.accessSnapshot(), "old acceptance is neither a login credential nor a new-run replay task");
        }
    }

    @Test void sameDeviceMayCloseUndeliveredRequestAndFenceItsOldSessionWithoutTakingOver() throws Exception {
        try (Fixture f = new Fixture("receipt-close")) {
            UUID pc = f.character("战士", "PC");
            f.acquire(pc, false);
            Seat original = f.approve("玩家"); f.assign(pc, original.member); f.permit(pc); f.takeover(original);
            JsonObject option = f.option(original, "装备 "), delayed = f.command(original, option);
            JsonObject close = closureIdentity(delayed, option);
            Seat otherDevice = f.approve("同席位的另一台设备", original.member);
            var before = f.storage.accessSnapshot();
            assertReceipt("UNVERIFIED", f.post(original, "receipt", receiptIdentity(delayed)));
            assertReceipt("UNVERIFIED", f.post(otherDevice, "receipt-close", close));
            JsonObject forged = close.deepCopy();
            forged.addProperty("receiptKey", "forged");
            assertReceipt("UNVERIFIED", f.post(original, "receipt-close", forged));

            var anonymous = f.gateway.read(null, null, true);
            Seat resumed = new Seat(f.gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "resume", object(), original.device));
            assertReceipt("NOT_EXECUTED", f.post(resumed, "receipt-close", close));
            assertReceipt("NOT_EXECUTED", f.post(resumed, "receipt-close", close));
            assertFalse(f.read(resumed).getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class, () -> f.post(original, "command", delayed)).code());
            assertEquals(before, f.storage.accessSnapshot(), "closure and late delivery must write no business or attempt rows");

            f.takeover(resumed);
            JsonObject fresh = f.option(resumed, "装备 "), next = f.command(resumed, fresh);
            var accepted = f.post(resumed, "command", next);
            assertReceipt("ACCEPTED", accepted);
            assertEquals(accepted.body().get("receipt"), f.post(resumed, "receipt-close", closureIdentity(next, fresh)).body().get("receipt"));
            assertEquals(before.revision() + 1, f.storage.accessSnapshot().revision());
        }
    }

    @Test void hiddenOccupancyRejectsTheWholeExplorationRouteAndAllowsReceiptClosure() throws Exception {
        try (Fixture f = new Fixture("rejected-route")) {
            UUID pc = f.character("战士", "PC"), hidden = f.character("秘密守卫", "NPC");
            Seat player = f.approve("玩家"); f.assign(pc, player.member); f.takeover(player);
            PlayerSpaceFixture.beginBattle(f.storage, pc, hidden);
            f.combat(f.battle(), Command.action(Kind.END_COMBAT, f.battle().activeActor()));
            f.share(ShareKind.SCENE, f.battle().combatId(), true, player.member);
            var permission = object("characterId", pc.toString(), "permissionVersion", "0", "sceneId", f.battle().combatId().toString());
            permission.addProperty("active", true);
            JsonArray actions = new JsonArray(); actions.add("EXPLORATION_MOVE"); permission.add("actions", actions);
            f.host("exploration", object("payload", permission.toString()));

            JsonObject option = f.option(player, "规划探索移动路线");
            assertFalse(option.toString().contains(hidden.toString()));
            var route = JsonParser.parseString("[{\"x\":1,\"y\":1},{\"x\":2,\"y\":0},{\"x\":3,\"y\":1}]");
            JsonObject command = f.command(player, option); command.add("route", route);
            var before = f.storage.accessSnapshot();
            assertEquals("PLAYER_COMMAND_REJECTED", assertThrows(PlayerGatewayException.class, () -> f.post(player, "command", command)).code());
            assertEquals(before.snapshot(), f.storage.accessSnapshot().snapshot(), "a free prefix before a hidden blocker cannot change position, clock or roots");
            assertEquals(before.revision(), f.storage.accessSnapshot().revision());
            assertReceipt("UNVERIFIED", f.post(player, "receipt", receiptIdentity(command)));
            assertReceipt("NOT_EXECUTED", f.post(player, "receipt-close", closureIdentity(command, option)));
            assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class, () -> f.post(player, "command", command)).code());
            assertEquals(before.snapshot(), f.storage.accessSnapshot().snapshot());
        }
    }

    @Test void preplacedFutureScenesStayPrivateThroughTravelAndPortableReopen() throws Exception {
        BundledRuleTestProcess.runPackagedRules(temporary, PreplacedSceneProbe.class, temporary.toString());
    }

    public static final class PreplacedSceneProbe {
        public static void main(String[] args) throws Exception {
            var test = new PlayerParticipationAcceptanceTest();
            test.temporary = Path.of(args[0]);
            var valley = test.exercisePreplacedScenes("valley", "Private valley", "Red watcher", new Position(3, 2), true);
            var ridge = test.exercisePreplacedScenes("ridge", "Private ridge", "Blue guardian", new Position(7, 6), false);
            assertEquals(valley, ridge);
        }
    }

    private List<JsonObject> exercisePreplacedScenes(String store, String futureName, String wolfName, Position wolfCell,
            boolean travel) throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture(new CampaignStorageService(temporary.resolve(store), boundary -> { }, dice),
                preplacedPack(futureName, wolfName, wolfCell))) {
            assertTrue(f.state().participation().members().isEmpty());
            assertTrue(f.state().participation().shares().isEmpty());
            var characters = f.state().characters();
            UUID firstPc = characters.stream().filter(card -> card.name().equals("First fighter")).findFirst().orElseThrow().id();
            UUID secondPc = characters.stream().filter(card -> card.name().equals("Second fighter")).findFirst().orElseThrow().id();
            UUID start = f.focusedBattle().combatId();
            var future = f.state().space().scenes().stream().filter(scene -> scene.name().equals(futureName)).findFirst().orElseThrow();
            UUID wolf = f.state().space().monsters().getFirst().id();
            Seat first = f.approve("甲"), second = f.approve("乙");
            f.assign(firstPc, first.member);
            f.assign(secondPc, second.member);
            f.share(ShareKind.SCENE, start, true, first.member, second.member);
            f.allowExplorationMove(firstPc, start);
            f.allowExplorationMove(secondPc, start);
            f.takeover(first);
            f.takeover(second);
            var firstView = f.view(first);
            var secondView = f.view(second);
            var firstRoute = option(firstView, "规划探索移动路线");
            var staleOpening = f.command(first, firstRoute);
            var hiddenScene = staleOpening.deepCopy();
            hiddenScene.addProperty("candidateId", future.id().toString());
            assertStale(f, first, hiddenScene);
            var hiddenMonster = f.command(second, option(secondView, "规划探索移动路线"));
            hiddenMonster.addProperty("candidateId", wolf.toString());
            var beforeRejection = f.storage.accessSnapshot();
            var privateError = assertThrows(PlayerGatewayException.class, () -> f.post(second, "command", hiddenMonster));
            assertEquals(409, privateError.status());
            assertEquals("PLAYER_VIEW_EXPIRED", privateError.getMessage());
            assertEquals(beforeRejection, f.storage.accessSnapshot());
            for (var scopedView : List.of(firstView, secondView))
                assertAbsent(scopedView, future.id(), futureName, wolf, wolfName, "Closed vault", wolfCell.x() + ", " + wolfCell.y());
            var beforeTravel = List.of(comparableSceneView(firstView), comparableSceneView(secondView));
            if (!travel) return beforeTravel;

            var leave = object();
            leave.add("subjects", selectors(f.state(), firstPc, secondPc));
            f.send("scene-leave", leave);
            var route = object("targetNodeId", future.nodeId().toString(), "minutes", "10", "adjudication", "沿小径转场");
            route.add("subjects", selectors(f.state(), firstPc, secondPc));
            f.send("travel", route);
            f.enterScene(future.id(), List.of(new Deployment(firstPc, new Position(2, 2), 0),
                    new Deployment(secondPc, new Position(2, 3), 0)));
            assertStale(f, first, staleOpening);
            assertEquals(first.member, f.state().participation().controller(firstPc));
            assertEquals(second.member, f.state().participation().controller(secondPc));
            assertFalse(CampaignParticipationCommands.permitted(f.state(), firstPc, "EXPLORATION_MOVE"));
            assertFalse(CampaignParticipationCommands.permitted(f.state(), secondPc, "EXPLORATION_MOVE"));
            f.allowExplorationMove(firstPc, future.id());
            firstView = f.view(first);
            assertAbsent(firstView, future.id(), futureName, wolf, wolfName, "2, 2", "规划探索移动路线");
            assertEquals(List.of("Shared trail"), sharedSceneNames(firstView));
            assertFalse(firstView.getAsJsonObject("shared").getAsJsonArray("scenes").get(0).getAsJsonObject()
                    .get("focused").getAsBoolean());
            assertForbiddenUnsharedRoute(f, first, firstPc);

            f.share(ShareKind.SCENE, future.id(), true, first.member, second.member);
            firstView = f.view(first);
            secondView = f.view(second);
            assertEquals(Set.of("Shared trail", futureName), Set.copyOf(sharedSceneNames(firstView)));
            assertAbsent(firstView, wolf, wolfName);
            assertAbsent(secondView, wolf, wolfName);
            var previouslyShared = f.command(first, option(firstView, "规划探索移动路线"));
            f.share(ShareKind.SCENE, future.id(), false, first.member, second.member);
            assertStale(f, first, previouslyShared);
            assertAbsent(f.view(first), futureName, wolfName, "规划探索移动路线");
            f.share(ShareKind.SCENE, future.id(), true, first.member, second.member);
            f.share(ShareKind.MONSTER, wolf, true, first.member);
            assertMonsterPosition(f.view(first), futureName, wolfName, wolfCell, false);
            assertAbsent(f.view(second), wolf, wolfName);

            var freshMove = f.command(first, option(f.view(first), "规划探索移动路线"));
            freshMove.add("route", JsonParser.parseString("[{\"x\":2,\"y\":1}]"));
            assertReceipt("ACCEPTED", f.post(first, "command", freshMove));
            assertEquals(new Position(2, 1), CampaignSpaceCommands.position(f.state(), firstPc).grid());
            f.clock.advanceSeconds(10);
            dice.add(20, 20, 20);
            f.combat(f.focusedBattle(), Command.reenter(firstPc, List.of(firstPc, secondPc, wolf)));
            assertFalse(CampaignParticipationCommands.permitted(f.state(), firstPc, "EXPLORATION_MOVE"));
            advanceFocusedTo(f, firstPc);
            f.combat(f.focusedBattle(), Command.action(Kind.BEGIN_ATTACK, firstPc));
            assertTrue(attackLabels(f.view(first)).stream().anyMatch(label -> label.contains(wolfName)));
            advanceFocusedTo(f, secondPc);
            f.combat(f.focusedBattle(), Command.action(Kind.BEGIN_ATTACK, secondPc));
            assertAbsent(f.view(second), wolf, wolfName);
            f.combat(f.focusedBattle(), Command.action(Kind.CONFIRM_CEASEFIRE, null));
            assertFalse(CampaignParticipationCommands.permitted(f.state(), firstPc, "EXPLORATION_MOVE"));
            assertFalse(labels(f.view(first)).contains("规划探索移动路线"));
            f.allowExplorationMove(firstPc, future.id());
            f.option(first, "规划探索移动路线");
            f.combat(f.focusedBattle(), Command.setObservationCell(new ObservationCellInput(wolfCell, true, true, Cover.HALF)));
            assertMonsterPosition(f.view(first), futureName, wolfName, wolfCell, true);
            assertAbsent(f.view(second), wolf, wolfName);
            var firstBeforeSave = comparableSceneView(f.view(first));
            var secondBeforeSave = comparableSceneView(f.view(second));
            var before = f.storage.accessSnapshot();
            String file = f.storage.end(uuid(), before.epoch(), before.revision()).fileKey();
            f.storage.open(file);
            assertEquals(before.snapshot(), f.storage.accessSnapshot().snapshot());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(first)).code());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(second)).code());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            var anonymous = f.gateway.read(null, null, true);
            assertEquals("PLAYER_DEVICE_REAPPROVAL_REQUIRED", assertThrows(PlayerGatewayException.class,
                    () -> f.gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "resume", object(), first.device)).code());
            var reopenedFirst = f.approve("核对甲", first.member);
            var reopenedSecond = f.approve("核对乙", second.member);
            assertEquals(firstBeforeSave, comparableSceneView(f.view(reopenedFirst)));
            assertEquals(secondBeforeSave, comparableSceneView(f.view(reopenedSecond)));
            assertAbsent(f.view(reopenedFirst), "Closed vault");
            assertAbsent(f.view(reopenedSecond), "Closed vault");
            assertTrue(dice.isEmpty());
            return beforeTravel;
        }
    }

    @Test void departureObservationsAndRetellingsRespectEachMomentAndSave() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("departure-clues", dice)) {
            UUID scout = f.character("先离开的斥候", "PC"), watcher = f.character("留下的观察者", "PC");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, scout, watcher);
            UUID wolf = f.wolf("离场前的狼"), scene = f.createScene(world);
            Seat first = f.approve("斥候席"), second = f.approve("守望席"), late = f.approve("迟到席");
            f.assign(scout, first.member); f.assign(watcher, second.member);
            f.share(ShareKind.SCENE, scene, true, first.member, second.member, late.member);
            f.share(ShareKind.MONSTER, wolf, true, first.member, second.member);
            f.enterScene(scene, List.of(new Deployment(scout, new Position(1, 1), 0),
                    new Deployment(watcher, new Position(1, 3), 0), new Deployment(wolf, new Position(4, 2), 1)));
            f.send("note", object("text", "只给主持人的调查难度"));
            var checkpoint = f.storage.accessSnapshot();
            String earlyFile = f.storage.save(uuid(), checkpoint.epoch(), checkpoint.revision()).fileKey();

            leaveExploration(f, scout);
            UUID departure = lastRoot(f).operationId();
            var firstClues = sceneClues(f.view(first), "observations");
            assertEquals(1, firstClues.size());
            assertEquals("4, 2", firstClues.get(0).getAsJsonObject().get("position").getAsString());
            assertNull(sceneClues(f.view(second), "observations"));
            assertFalse(sharedScene(f.view(first)).get("focused").getAsBoolean());
            assertTrue(labels(f.view(first)).isEmpty());

            PlayerSpaceFixture.focus(f.storage, CampaignSpaceData.Ref.scene(scene));
            dice.add(20, 1);
            f.combat(f.battle(), Command.reenter(watcher, List.of(watcher, wolf)));
            advanceFocusedTo(f, wolf);
            f.combat(f.battle(), Command.move(wolf, List.of(new Position(5, 2))));
            assertTrue(com.dndtool.service.Schema2ObservationRules.visible(f.battle(), watcher, wolf));
            setObservationCell(f, new Position(5, 2), true, true, Cover.TOTAL);
            assertFalse(com.dndtool.service.Schema2ObservationRules.visible(f.battle(), watcher, wolf));
            f.share(ShareKind.MONSTER, wolf, true, first.member, second.member, late.member);
            f.assign(watcher, late.member);
            f.combat(f.battle(), Command.action(Kind.CONFIRM_CEASEFIRE, null));
            leaveExploration(f, wolf);
            assertEquals(firstClues, sceneClues(f.view(first), "observations"));
            assertEquals("5, 2", sceneClues(f.view(second), "observations").get(0).getAsJsonObject().get("position").getAsString());
            assertNull(sceneClues(f.view(late), "observations"));
            assertAbsent(f.view(late), wolf, "离场前的狼", "4, 2", "5, 2", "只给主持人的调查难度");

            var payload = object("departureId", uuid(), "monsterId", wolf.toString(), "text", "曾看到一匹狼守在旧路口。");
            var recipients = new JsonArray(); recipients.add(late.member.toString());
            payload.add("memberIds", recipients);
            var beforeRetelling = f.storage.accessSnapshot();
            assertEquals("CLUE_SOURCE_INVALID", assertThrows(StorageException.class,
                    () -> f.host("retell-clue", object("payload", payload.toString()))).code());
            assertEquals(beforeRetelling, f.storage.accessSnapshot());
            payload.addProperty("departureId", departure.toString());
            f.host("retell-clue", object("payload", payload.toString()));
            UUID clueId = lastRoot(f).operationId();
            assertEquals(beforeRetelling.snapshot().history().size() + 1, f.state().roots().size());
            assertEquals(beforeRetelling.snapshot().domains().positions(), f.state().positions());
            assertNull(sceneClues(f.view(first), "retellings"));
            assertNull(sceneClues(f.view(second), "retellings"));
            assertEquals(payload.get("text"), sceneClues(f.view(late), "retellings").get(0));
            f.share(ShareKind.LOG, clueId, true, first.member);
            assertAbsent(f.view(first), payload.get("text").getAsString(), "只给主持人的调查难度");
            assertAbsent(f.view(late), "4, 2", "5, 2", "只给主持人的调查难度", departure, wolf);
            var afterReads = f.storage.accessSnapshot();
            finishAndOpen(f);
            assertEquals(afterReads.snapshot(), f.storage.accessSnapshot().snapshot());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            Seat freshFirst = f.approve("重新核对斥候", first.member), freshLate = f.approve("重新核对迟到者", late.member);
            assertEquals(firstClues, sceneClues(f.view(freshFirst), "observations"));
            assertEquals(payload.get("text"), sceneClues(f.view(freshLate), "retellings").get(0));

            f.share(ShareKind.MONSTER, wolf, false, first.member, second.member, late.member);
            assertNull(sceneClues(f.view(freshFirst), "observations"));
            assertNull(sceneClues(f.view(freshLate), "retellings"));
            f.share(ShareKind.MONSTER, wolf, true, first.member, second.member, late.member);
            f.host("withdraw-clue", object("payload", object("clueId", clueId.toString()).toString()));
            assertNull(sceneClues(f.view(freshLate), "retellings"));
            f.share(ShareKind.SCENE, scene, false, first.member, second.member, late.member);
            assertTrue(sharedSceneNames(f.view(freshFirst)).isEmpty());
            var current = f.storage.accessSnapshot();
            f.storage.end(uuid(), current.epoch(), current.revision());
            f.storage.open(earlyFile);
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            Seat restoredFirst = f.approve("旧检查点斥候", first.member);
            assertNull(sceneClues(f.view(restoredFirst), "observations"));
            assertNull(sceneClues(f.view(f.approve("旧检查点迟到者", late.member)), "retellings"));
            leaveExploration(f, scout);
            PlayerSpaceFixture.focus(f.storage, CampaignSpaceData.Ref.scene(scene));
            leaveExploration(f, wolf);
            f.enterScene(scene, List.of(new Deployment(scout, new Position(1, 1), 0), new Deployment(wolf, new Position(6, 2), 1)));
            assertEquals(firstClues, sceneClues(f.view(restoredFirst), "observations"));
            leaveExploration(f, scout);
            var revisited = sceneClues(f.view(restoredFirst), "observations");
            assertEquals(List.of("6, 2", "4, 2"), revisited.asList().stream()
                    .map(row -> row.getAsJsonObject().get("position").getAsString()).toList());
            PlayerSpaceFixture.focus(f.storage, CampaignSpaceData.Ref.scene(scene));
            setObservationCell(f, new Position(6, 2), true, true, Cover.TOTAL);
            PlayerSpaceFixture.focus(f.storage, CampaignSpaceData.Ref.world(world));
            f.enterScene(scene, List.of(new Deployment(scout, new Position(1, 1), 0)));
            assertFalse(com.dndtool.service.Schema2ObservationRules.visible(f.battle(), scout, wolf));
            var obscuredView = f.view(restoredFirst);
            assertEquals(revisited, sceneClues(obscuredView, "observations"));
            assertTrue(sharedScene(obscuredView).getAsJsonArray("participants").asList().stream()
                    .map(JsonElement::getAsJsonObject).noneMatch(row -> row.get("name").getAsString().equals("离场前的狼")));
            leaveExploration(f, scout);
            assertEquals(revisited, sceneClues(f.view(restoredFirst), "observations"));
            assertTrue(dice.isEmpty());
        }
    }

    private static void leaveExploration(Fixture f, UUID... subjects) {
        var input = object();
        input.add("subjects", selectors(f.state(), subjects));
        f.send("scene-leave", input);
    }

    @Test void departureKeepsTheAuthorizedConditionAndCaptureAfterNaturalRecovery() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("captive-clues", dice)) {
            UUID fighter = f.character("离场的战士", "PC"), watcher = f.character("看押的盟友", "PC");
            UUID sword = f.acquire(fighter, "item.longsword");
            f.equip(fighter, sword, "MAIN_HAND");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, watcher);
            UUID captive = f.monster("地精俘虏", "monster.goblin"), scene = f.createScene(world);
            Seat first = f.approve("离场观察席"), second = f.approve("看押观察席");
            f.assign(fighter, first.member); f.assign(watcher, second.member);
            f.share(ShareKind.SCENE, scene, true, first.member, second.member);
            f.share(ShareKind.MONSTER, captive, true, first.member, second.member);
            dice.add(20, 1, 1);
            f.enterBattle(scene, List.of(new Deployment(fighter, new Position(2, 2), 0),
                    new Deployment(watcher, new Position(5, 5), 0), new Deployment(captive, new Position(2, 1), 1)));
            f.combat(f.battle(), Command.action(Kind.BEGIN_ATTACK, fighter));
            dice.add(18, 8);
            f.combat(f.battle(), Command.attack(fighter, captive, sword));
            var pending = f.battle().activeFlow();
            dice.add(2);
            f.combat(f.battle(), Command.knockout(Kind.KNOCK_OUT, fighter, pending.flowKey(), pending.leafFrameKey()));
            f.combat(f.battle(), Command.action(Kind.CONFIRM_CEASEFIRE, null));
            f.combat(f.battle(), Command.action(Kind.EXPLORATION_CAPTURE_MONSTER, captive));
            assertTrue(dice.isEmpty());
            assertTrue(f.monster(captive).captured());
            assertEquals(0, f.monster(captive).hitPoints());
            var sceneRef = CampaignSpaceData.Ref.scene(scene);
            long recovery = f.monster(captive).stableRecoverySecond();
            leaveExploration(f, fighter);
            var observation = sceneClues(f.view(first), "observations").get(0).getAsJsonObject();
            assertEquals("STABLE", observation.get("condition").getAsString());
            assertTrue(observation.get("captured").getAsBoolean());
            assertEquals("2, 1", observation.get("position").getAsString());

            PlayerSpaceFixture.focus(f.storage, sceneRef);
            f.combat(f.battle(), Command.advanceTime(watcher, Math.toIntExact(recovery - f.state().space().clock(sceneRef).second())));
            var awake = participants(f.view(second)).asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(row -> row.get("name").getAsString().equals("地精俘虏")).findFirst().orElseThrow();
            assertTrue(awake.get("captured").getAsBoolean());
            assertFalse(awake.has("condition"));
            assertEquals(observation, sceneClues(f.view(first), "observations").get(0));
            finishAndOpen(f);
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            assertEquals(observation, sceneClues(f.view(f.approve("重开观察席", first.member)), "observations").get(0));
        }
    }

    private static JsonObject sharedScene(JsonObject view) {
        return view.getAsJsonObject("shared").getAsJsonArray("scenes").get(0).getAsJsonObject();
    }

    private static JsonArray sceneClues(JsonObject view, String key) {
        return sharedScene(view).getAsJsonArray(key);
    }

    private static byte[] preplacedPack(String futureName, String wolfName, Position wolfCell) {
        return """
                {"format":2,"name":"Travel test",
                 "nodes":[{"key":"west","name":"West edge"},{"key":"east","name":"East edge"}],
                 "links":[{"from":"west","to":"east"}],
                 "openingScene":"start",
                 "scenes":[{"key":"start","name":"Shared trail","node":"west","width":8,"height":8},
                           {"key":"future","name":"%s","node":"east","width":9,"height":9},
                           {"key":"vault","name":"Closed vault","node":"east","width":4,"height":4}],
                 "characters":[{"name":"First fighter","classKey":"fighter","backgroundKey":"acolyte","scene":"start","x":1,"y":2},
                               {"name":"Second fighter","classKey":"fighter","backgroundKey":"acolyte","scene":"start","x":1,"y":4}],
                 "monsters":[{"name":"%s","ruleKey":"monster.wolf","scene":"future","x":%d,"y":%d}]}
                """.formatted(futureName, wolfName, wolfCell.x(), wolfCell.y()).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonArray selectors(CampaignDomainData.State state, UUID... selected) {
        var subjects = new JsonArray();
        for (UUID id : selected) subjects.add(object("id", id.toString(),
                "version", Long.toString(CampaignSpaceCommands.position(state, id).version())));
        return subjects;
    }

    private static void advanceFocusedTo(Fixture f, UUID actor) {
        int remaining = f.focusedBattle().initiative().size();
        while (!actor.equals(f.focusedBattle().activeActor()) && remaining-- > 0) {
            var battle = f.focusedBattle();
            f.combat(battle, Command.action(Kind.END_TURN, battle.activeActor()));
        }
        assertEquals(actor, f.focusedBattle().activeActor());
    }

    private static void assertForbiddenUnsharedRoute(Fixture f, Seat seat, UUID pc) {
        var before = f.storage.accessSnapshot();
        var command = Command.exploreMove(pc, List.of(new Position(2, 1)));
        assertEquals("PLAYER_COMMAND_FORBIDDEN", assertThrows(StorageException.class, () ->
                f.storage.domainCommand(uuid(), before.epoch(), before.revision(), "combat-command",
                        combatInput(before, command), Actor.player(seat.member, pc), current -> { })).code());
        assertEquals(before, f.storage.accessSnapshot());
    }

    private static JsonObject comparableSceneView(JsonObject view) {
        var comparable = view.deepCopy();
        comparable.getAsJsonArray("cards").forEach(value -> {
            var card = value.getAsJsonObject();
            card.remove("id");
            // Instance IDs determine the archive's equipment order and differ between new campaigns.
            card.getAsJsonArray("equipment").asList().sort(Comparator.comparing(JsonElement::toString));
        });
        comparable.getAsJsonArray("candidates").forEach(value -> {
            var candidate = value.getAsJsonObject();
            for (String token : List.of("id", "characterId", "precondition", "receiptKey")) candidate.remove(token);
        });
        return comparable;
    }

    private static List<String> sharedSceneNames(JsonObject view) {
        return view.getAsJsonObject("shared").getAsJsonArray("scenes").asList().stream()
                .map(scene -> scene.getAsJsonObject().get("name").getAsString()).toList();
    }

    private static void assertMonsterPosition(JsonObject view, String sceneName, String monsterName, Position cell,
            boolean lastKnown) {
        var shared = view.getAsJsonObject("shared").getAsJsonArray("scenes").asList().stream()
                .map(JsonElement::getAsJsonObject).filter(scene -> scene.get("name").getAsString().equals(sceneName))
                .findFirst().orElseThrow();
        var monster = shared.getAsJsonArray("participants").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(subject -> subject.get("name").getAsString().equals(monsterName)).findFirst().orElseThrow();
        assertEquals(cell.x() + ", " + cell.y(), monster.get("position").getAsString());
        assertEquals(lastKnown, monster.has("lastKnown") && monster.get("lastKnown").getAsBoolean());
    }

    @Test void receiptClosureCannotClearAnUnknownCommit() throws Exception {
        var interrupt = new AtomicBoolean();
        try (Fixture f = new Fixture("unknown-receipt", boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_BUSINESS_COMMIT && interrupt.getAndSet(false))
                throw new IllegalStateException("Simulated lost commit result");
        })) {
            UUID pc = f.character("战士", "PC");
            f.acquire(pc, false);
            Seat player = f.approve("玩家"); f.assign(pc, player.member); f.permit(pc); f.takeover(player);
            JsonObject option = f.option(player, "装备 "), command = f.command(player, option);
            interrupt.set(true);
            assertEquals("PLAYER_RESULT_UNVERIFIED", assertThrows(PlayerGatewayException.class, () -> f.post(player, "command", command)).code());
            assertEquals("BLOCKED", f.storage.status().state());
            assertEquals("PLAYER_RUN_UNAVAILABLE", assertThrows(PlayerGatewayException.class,
                    () -> f.post(player, "receipt-close", closureIdentity(command, option))).code());
            assertEquals("BLOCKED", f.storage.status().state());
        }
    }

    @Test void allAudienceIncludesLaterApprovedMembersAndPreviouslyAuthorizedLogsUntilWithdrawal() throws Exception {
        try (Fixture f = new Fixture("audiences")) {
            UUID sharedNpc = f.manual("公开使者", "NPC"); f.manual("仍然隐藏的守卫", "NPC");
            Seat first = f.approve("先加入者");
            f.send("note", object("text", "获准的先前记录"));
            UUID campaign = UUID.fromString(f.storage.accessSnapshot().snapshot().campaignId());
            f.share(ShareKind.CHARACTER, sharedNpc, true);
            f.share(ShareKind.LOG, campaign, true);
            Seat later = f.approve("后来加入者"); assertNotEquals(first.member, later.member);
            JsonObject view = f.read(later).getAsJsonObject("view");
            assertEquals(0, view.getAsJsonArray("cards").size());
            assertTrue(view.getAsJsonObject("shared").toString().contains("公开使者"));
            assertTrue(view.getAsJsonObject("shared").toString().contains("获准的先前记录"));
            assertFalse(view.toString().contains("仍然隐藏的守卫"));
            f.send("note", object("text", "政策持续覆盖的后续记录"));
            assertTrue(f.read(later).getAsJsonObject("view").getAsJsonObject("shared").toString().contains("政策持续覆盖的后续记录"));
            f.share(ShareKind.CHARACTER, sharedNpc, false); f.share(ShareKind.LOG, campaign, false);
            var beforeReads = f.storage.accessSnapshot();
            for (Seat seat : List.of(first, later)) {
                JsonObject shared = f.read(seat).getAsJsonObject("view").getAsJsonObject("shared");
                assertEquals(0, shared.getAsJsonArray("cards").size()); assertEquals(0, shared.getAsJsonArray("logs").size());
            }
            assertEquals(beforeReads, f.storage.accessSnapshot());
        }
    }

    @Test void defenseAndSurgeUseTheControlledCardAndRecheckAuthorityBeforeSpending() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("fighter-surge", dice)) {
            var before = f.storage.accessSnapshot();
            for (var invalid : List.of(object("classKey", "fighter"), object("classKey", "fighter", "fightingStyleKey", "unknown"),
                    object("classKey", "wizard", "fightingStyleKey", "feature.fighter_defense"))) {
                invalid.addProperty("name", "无效选择");
                invalid.addProperty("kind", "PC");
                invalid.addProperty("backgroundKey", "acolyte");
                assertThrows(StorageException.class, () -> f.send("character-create", invalid));
                assertEquals(before, f.storage.accessSnapshot());
            }
            UUID fighter = f.character("守卫", "PC");
            Seat owner = f.approve("原玩家"), successor = f.approve("接手玩家");
            f.assign(fighter, owner.member);
            f.takeover(owner);
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter);
            UUID plate = f.acquire(fighter, "item.plate");
            f.equip(fighter, plate, "WORN");
            assertEquals(19, f.storage.current().domain().getAsJsonArray("characters").get(0).getAsJsonObject().get("armorClass").getAsInt());
            assertEquals(19, f.view(owner).getAsJsonArray("cards").get(0).getAsJsonObject().get("armorClass").getAsInt());
            f.characterCommand(fighter, new Schema2CharacterRuntime.Command("CHARACTER_ADVANCED", null, 0, null,
                    "FIXED_AVERAGE", f.rules.rule("character.class", "class.fighter"), Schema2CharacterRuntime.GrowthChoices.EMPTY));
            f.permit(fighter);
            var surge = f.rules.rule("character.resource", "resource.fighter.action_surge");
            var resource = f.rules.metadata().catalog().stream().filter(entry -> entry.key().equals(surge.ruleKey())).findFirst().orElseThrow();
            assertFalse(resource.directResourceSpend());
            assertFalse(labels(f.view(owner)).contains("使用 1 次 " + resource.name()));
            var beforeResource = f.storage.accessSnapshot();
            var forbidden = assertThrows(StorageException.class, () -> f.characterCommand(fighter,
                    new Schema2CharacterRuntime.Command("RESOURCE_SPENT", surge, 1, null, null)));
            assertEquals("S2_RESOURCE_FEATURE_OWNER_REQUIRED", forbidden.getMessage());
            assertEquals(beforeResource, f.storage.accessSnapshot());
            UUID wolf = f.wolf("对手"), scene = f.createScene(world);
            dice.add(20, 1);
            f.enterBattle(scene, List.of(new Deployment(fighter, new Position(2, 2), 0),
                    new Deployment(wolf, new Position(2, 1), 1)));
            f.share(ShareKind.SCENE, scene, true, owner.member, successor.member);
            JsonObject stale = f.command(owner, f.option(owner, "动作如潮"));
            f.assign(fighter, successor.member);
            assertStale(f, owner, stale);
            f.takeover(successor);
            var request = f.command(successor, f.option(successor, "动作如潮"));
            var accepted = f.post(successor, "command", request);
            assertReceipt("ACCEPTED", accepted);
            assertEquals(2, f.actor(fighter).actionsRemaining());
            assertTrue(f.state().roots().getLast().rolls().isEmpty());
            var after = f.storage.accessSnapshot();
            assertStale(f, successor, request);
            assertEquals(accepted.body().get("receipt"), f.post(successor, "receipt", receiptIdentity(request)).body().get("receipt"));
            assertEquals(after, f.storage.accessSnapshot());
            assertFalse(labels(f.view(successor)).contains("动作如潮"));
            assertTrue(dice.isEmpty());
        }
    }

    @Test void serializedControlTransferRejectsAQueuedOldCommandBeforeAnyPartialWriteOrDie() throws Exception {
        try (Fixture f = new Fixture("transfer")) {
            UUID pc = f.character("被交接的战士", "PC"); f.acquire(pc, false);
            Seat old = f.approve("原控制者"), next = f.approve("新控制者");
            f.assign(pc, old.member); f.permit(pc); f.takeover(old);
            JsonObject stale = f.command(old, f.option(old, "装备 "));
            CountDownLatch submitted = new CountDownLatch(1);
            ExecutorService executor = Executors.newSingleThreadExecutor(task -> { Thread thread = new Thread(task, "late-player-command"); thread.setDaemon(true); return thread; });
            try {
                Future<PlayerGatewayService.Reply> late;
                CampaignStorageService.AccessSnapshot afterTransfer;
                synchronized (f.storage) {
                    late = executor.submit(() -> { submitted.countDown(); return f.post(old, "command", stale); });
                    assertTrue(submitted.await(5, TimeUnit.SECONDS));
                    f.assign(pc, next.member);
                    afterTransfer = f.storage.accessSnapshot();
                }
                ExecutionException rejected = assertThrows(ExecutionException.class, () -> late.get(30, TimeUnit.SECONDS));
                assertEquals("PLAYER_VIEW_EXPIRED", assertInstanceOf(PlayerGatewayException.class, rejected.getCause()).code());
                assertEquals(afterTransfer, f.storage.accessSnapshot(), "the queued command must not even retain a new attempt or partially alter equipment/history");
                assertEquals(0, f.read(old).getAsJsonObject("view").getAsJsonArray("cards").size());

                // A supported random command would draw a die for an authorized actor. The same
                // former controller must fail in the common pure command boundary before that draw.
                int[] draws = {0}; JsonObject check = f.check(pc);
                assertEquals("PLAYER_CONTROL_REQUIRED", assertThrows(StorageException.class, () -> new CampaignDomainCommands().apply(
                        afterTransfer.snapshot(), "character-command", check, UUID.randomUUID(), "0".repeat(64), sides -> { draws[0]++; return 10; }, Actor.player(old.member, pc))).code());
                assertEquals(0, draws[0]); assertEquals(afterTransfer, f.storage.accessSnapshot());
                f.permit(pc); f.takeover(next);
                var beforeAccepted = f.storage.accessSnapshot();
                assertEquals("ACCEPTED", f.post(next, "command", f.command(next, f.option(next, "装备 "))).body().getAsJsonObject("receipt").get("state").getAsString());
                var accepted = f.storage.accessSnapshot(); assertEquals(beforeAccepted.revision() + 1, accepted.revision());
                assertEquals(Actor.player(next.member, pc), accepted.snapshot().domains().roots().getLast().actor());
            } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }

    @Test void pausingAtARealReactionWindowPreservesTheLeafTurnAndOriginalWaitingReceipt() throws Exception {
        try (Fixture f = new Fixture("pending-pause")) {
            UUID pc = f.character("移动的战士", "PC"), npc = f.character("隐藏借机攻击者", "NPC");
            f.acquire(pc, true); f.acquire(npc, true);
            Seat player = f.approve("玩家"); f.assign(pc, player.member);
            PlayerSpaceFixture.beginBattle(f.storage, pc, npc);
            Battle battle = f.battle(); if (battle.activeActor().equals(npc)) f.combat(battle, Command.action(Kind.END_TURN, npc));
            f.share(ShareKind.SCENE, battle.combatId(), true, player.member);
            f.takeover(player);
            JsonObject movement = f.command(player, f.option(player, "向西移动一格"));
            JsonObject accepted = f.post(player, "command", movement).body();
            assertEquals("WAITING", accepted.getAsJsonObject("receipt").get("outcome").getAsString());
            var waiting = f.storage.accessSnapshot(); assertNotNull(f.battle().activeFlow());
            assertTrue(f.battle().activeFlow().windows().stream().flatMap(window -> window.opportunities().stream()).anyMatch(opportunity -> opportunity.actorId().equals(npc) && opportunity.status() == OpportunityStatus.PENDING));

            f.host("pause", object("paused", "true"));
            assertEquals(waiting.snapshot(), f.storage.accessSnapshot().snapshot()); assertEquals(waiting.revision(), f.storage.accessSnapshot().revision());
            JsonObject paused = f.read(player); assertTrue(paused.getAsJsonObject("session").get("paused").getAsBoolean()); assertFalse(paused.getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            var pausedFacts = f.storage.accessSnapshot(); JsonObject whilePaused = movement.deepCopy(); whilePaused.addProperty("requestId", uuid());
            assertEquals("PLAYER_OPERATIONS_PAUSED", assertThrows(PlayerGatewayException.class, () -> f.post(player, "command", whilePaused)).code());
            assertEquals(pausedFacts, f.storage.accessSnapshot());
            JsonObject receipt = f.post(player, "receipt", receiptIdentity(movement)).body().getAsJsonObject("receipt");
            assertEquals(accepted.getAsJsonObject("receipt"), receipt); assertEquals("WAITING", receipt.get("outcome").getAsString());
            assertEquals(pausedFacts, f.storage.accessSnapshot(), "read-only verification must not PASS the other actor's reaction");
            f.host("pause", object("paused", "false"));
            assertEquals(waiting.snapshot(), f.storage.accessSnapshot().snapshot()); assertEquals(waiting.revision(), f.storage.accessSnapshot().revision());
            assertNotNull(f.battle().activeFlow());
        }
    }

    @Test void aSharedWolfTakesPlayerWeaponDamageAndKeepsTheOriginalPrivateReceipts() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("shared-wolf", dice)) {
            UUID fighter = f.character(FIGHTER, "PC"), observer = f.character("哨兵", "PC");
            f.acquire(fighter, true);
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, observer);
            UUID wolf = f.wolf(REVEALED_WOLF), hidden = f.wolf(HIDDEN_WOLF);
            UUID namesake = f.wolf(REVEALED_WOLF);
            UUID scene = f.createScene(world);
            var deployments = List.of(new Deployment(fighter, new Position(2, 2), 0),
                    new Deployment(observer, new Position(5, 5), 0), new Deployment(wolf, new Position(2, 1), 1),
                    new Deployment(hidden, new Position(7, 7), 1), new Deployment(namesake, new Position(1, 2), 1));
            dice.add(20, 6, 12, 16, 1);
            f.enterBattle(scene, deployments);
            assertTrue(dice.isEmpty());
            assertEquals(11, f.monster(wolf).hitPoints());

            Seat first = f.approve("持剑玩家"), second = f.approve("观察玩家");
            assertNotEquals(first.member, second.member);
            assertNotEquals(first.token, second.token);
            f.assign(fighter, first.member);
            f.assign(observer, second.member);
            f.share(ShareKind.SCENE, scene, true, first.member, second.member);
            f.share(ShareKind.MONSTER, wolf, true, first.member);
            f.share(ShareKind.MONSTER, namesake, true, first.member);
            f.takeover(first);
            f.takeover(second);
            var firstView = f.view(first);
            var secondView = f.view(second);
            assertCardOwner(firstView, fighter);
            assertCardOwner(secondView, observer);
            assertWolfParticipant(firstView, "2, 1", false);
            assertWolfParticipant(firstView, "1, 2", false);
            assertAbsent(firstView, wolf, hidden, HIDDEN_WOLF, namesake, observer, "哨兵", "monster.wolf");
            assertAbsent(secondView, wolf, REVEALED_WOLF, hidden, HIDDEN_WOLF, namesake, fighter, FIGHTER);

            dice.add(1);
            var miss = strike(f, first, fighter, wolf, false, 0, 11, AttackStatus.RESOLVED);
            assertTrue(dice.isEmpty());
            f.endTurn();
            assertEquals(hidden, f.battle().activeActor());
            var hiddenTurn = f.view(first);
            assertAbsent(hiddenTurn, hidden, HIDDEN_WOLF);
            assertTrue(participants(hiddenTurn).asList().stream()
                    .noneMatch(row -> row.getAsJsonObject().get("current").getAsBoolean()));
            f.endTurn();
            assertEquals(wolf, f.battle().activeActor());
            var revealedTurn = f.view(first);
            assertWolfParticipant(revealedTurn, "2, 1", true);
            assertTrue(publicScene(revealedTurn).get("turnLabel").getAsString().contains(REVEALED_WOLF));
            assertAbsent(f.view(second), wolf, REVEALED_WOLF);
            f.advanceTo(fighter);

            dice.add(12, 3);
            var hit = strike(f, first, fighter, wolf, true, 5, 6, AttackStatus.RESOLVED);
            assertTrue(dice.isEmpty());
            f.endTurn();
            f.advanceTo(fighter);

            f.clock.advanceSeconds(10);
            dice.add(12, 8);
            var waitingStrike = strike(f, first, fighter, wolf, true, 10, 6, AttackStatus.DAMAGE_PENDING_OUTCOME);
            assertTrue(dice.isEmpty());
            var pending = f.latestAttack();
            assertEquals(new KnockoutEvidence(KnockoutDisposition.PENDING, null), pending.knockout());
            assertEquals(List.of(new CampaignSpaceData.Die(20, 12), new CampaignSpaceData.Die(8, 8)),
                    f.state().roots().getLast().rolls());
            assertEquals(waitingStrike.receipt(), f.post(first, "receipt", receiptIdentity(waitingStrike.command())).body().get("receipt"));
            assertStale(f, first, waitingStrike.command());
            var waitingView = f.view(first);
            assertTrue(labels(waitingView).contains("击昏并使目标稳定"));
            assertAbsent(f.view(second), REVEALED_WOLF, HIDDEN_WOLF, "击昏并使目标稳定", "按通常伤害结算");

            var choice = f.command(first, option(waitingView, "按通常伤害结算"));
            var beforeChoice = f.storage.accessSnapshot();
            var response = f.post(first, "command", choice).body();
            var choiceReceipt = response.getAsJsonObject("receipt");
            assertEquals(Set.of("state", "outcome", "requestId", "label", "knockoutResult"), choiceReceipt.keySet());
            assertEquals("ACCEPTED", choiceReceipt.get("state").getAsString());
            assertEquals("COMPLETED", choiceReceipt.get("outcome").getAsString());
            var outcome = choiceReceipt.getAsJsonObject("knockoutResult");
            assertEquals(Set.of("disposition", "target", "damage"), outcome.keySet());
            assertEquals("DECLINED", outcome.get("disposition").getAsString());
            assertEquals(REVEALED_WOLF, outcome.get("target").getAsString());
            assertEquals(10, outcome.get("damage").getAsInt());
            assertAbsent(choiceReceipt, wolf, namesake, hidden, HIDDEN_WOLF, "armorClass", "hitPoints");
            assertWolfParticipant(response.getAsJsonObject("view"), "2, 1", false, "DEAD");
            assertWolfParticipant(response.getAsJsonObject("view"), "1, 2", false);
            var observerAfterChoice = f.view(second);
            assertAbsent(observerAfterChoice, REVEALED_WOLF, HIDDEN_WOLF);
            assertTrue(participants(observerAfterChoice).asList().stream()
                    .noneMatch(row -> row.getAsJsonObject().has("condition")));

            var root = assertOnePlayerCombatRoot(f, first, fighter, choice, beforeChoice);
            assertTrue(root.rolls().isEmpty());
            assertTrue(dice.isEmpty());
            var resolved = f.latestAttack();
            assertEquals(AttackStatus.RESOLVED, resolved.status());
            assertEquals(new KnockoutEvidence(KnockoutDisposition.DECLINED, null), resolved.knockout());
            assertEquals(pending.frameKey(), resolved.frameKey());
            assertEquals(pending.targetId(), resolved.targetId());
            assertEquals(pending.firstD20(), resolved.firstD20());
            assertEquals(pending.damageDice(), resolved.damageDice());
            assertEquals(pending.damageAmount(), resolved.damageAmount());
            assertEquals(0, f.monster(wolf).hitPoints());
            assertTrue(f.monster(wolf).dead());
            assertStale(f, first, choice);
            var drop = new Strike(choice, choiceReceipt);

            var anonymous = f.gateway.read(null, null, true);
            var resumed = new Seat(f.gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "resume", object(), first.device));
            var beforeLookup = f.storage.accessSnapshot();
            for (var strike : List.of(miss, hit, waitingStrike, drop)) {
                JsonObject query = receiptIdentity(strike.command());
                assertEquals(strike.receipt(), f.post(resumed, "receipt", query).body().get("receipt"));
                JsonObject otherReceipt = f.post(second, "receipt", query).body().getAsJsonObject("receipt");
                assertEquals(Set.of("state"), otherReceipt.keySet());
                assertEquals("UNVERIFIED", otherReceipt.get("state").getAsString());
            }
            assertEquals(beforeLookup, f.storage.accessSnapshot());

            String file = f.storage.end(uuid(), beforeLookup.epoch(), beforeLookup.revision()).fileKey();
            f.storage.open(file);
            assertEquals(beforeLookup.snapshot(), f.storage.accessSnapshot().snapshot());
            assertEquals(0, f.monster(wolf).hitPoints());
            assertTrue(f.monster(wolf).dead());
            assertEquals(11, f.monster(hidden).hitPoints());
            assertEquals(11, f.monster(namesake).hitPoints());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(first)).code());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            Seat firstRestored = f.approve("重新核对持剑玩家", first.member);
            Seat secondRestored = f.approve("重新核对观察玩家", second.member);
            var restoredView = f.view(firstRestored);
            var otherRestoredView = f.view(secondRestored);
            assertCardOwner(restoredView, fighter);
            assertCardOwner(otherRestoredView, observer);
            assertWolfParticipant(restoredView, "2, 1", false, "DEAD");
            assertWolfParticipant(restoredView, "1, 2", false);
            assertAbsent(restoredView, wolf, hidden, HIDDEN_WOLF, namesake, observer, "哨兵", "monster.wolf");
            assertAbsent(otherRestoredView, wolf, REVEALED_WOLF, hidden, HIDDEN_WOLF, namesake, fighter, FIGHTER);
            assertReceipt("UNVERIFIED", f.post(firstRestored, "receipt", receiptIdentity(waitingStrike.command())));
            assertReceipt("UNVERIFIED", f.post(firstRestored, "receipt", receiptIdentity(drop.command())));
            f.combat(f.battle(), Command.action(Kind.CONFIRM_CEASEFIRE, null));
            leaveExploration(f, fighter);
            var rememberedWolf = sceneClues(f.view(firstRestored), "observations").asList().stream()
                    .map(JsonElement::getAsJsonObject).filter(row -> row.get("position").getAsString().equals("2, 1"))
                    .findFirst().orElseThrow();
            assertEquals("DEAD", rememberedWolf.get("condition").getAsString());
            assertAbsent(f.view(secondRestored), REVEALED_WOLF, "DEAD");
        }
    }

    @Test void approvedArcherPaysBeforeShieldAndReceivesOnlyPublicMonsterOutcomes() throws Exception {
        var dice = new ScriptedDice();
        var failAfterUpdate = new AtomicBoolean();
        try (Fixture f = new Fixture("ranged-weapon", dice, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE && failAfterUpdate.getAndSet(false))
                throw new IllegalStateException("ranged transaction failure");
        })) {
            UUID archer = f.character("弓手", "PC");
            UUID wizard = f.character("护盾法师", "PC", "wizard");
            UUID bow = f.acquire(archer, "item.shortbow");
            UUID firstArrow = f.acquire(archer, "item.arrow");
            UUID secondArrow = f.acquire(archer, "item.arrow");
            UUID thirdArrow = f.acquire(archer, "item.arrow");
            UUID otherOwnerArrow = f.acquire(wizard, "item.arrow");
            var unequipped = f.storage.accessSnapshot();
            var wrongHand = assertThrows(StorageException.class, () -> f.equip(archer, bow, "MAIN_HAND"));
            assertEquals("DOMAIN_REJECTED", wrongHand.code());
            assertEquals("S2_EQUIPMENT_HANDS", wrongHand.getMessage());
            assertEquals(unequipped, f.storage.accessSnapshot());
            f.equip(archer, bow, "BOTH_HANDS");
            var casting = f.rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
            f.characterCommand(wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new Schema2CharacterRuntime.SpellbookInput(casting, f.rules.initialWizardBook(), f.rules.initialWizardPrepared())));

            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, archer, wizard);
            UUID skeleton = f.monster("可见骷髅", "monster.skeleton");
            UUID distant = f.monster("越界骷髅", "monster.skeleton");
            UUID hidden = f.monster("未揭示骷髅", "monster.skeleton");
            UUID scene = f.createScene(world, "70", "10");
            dice.add(20, 12, 10, 5, 1);
            f.enterBattle(scene, List.of(new Deployment(archer, new Position(2, 2), 0),
                    new Deployment(wizard, new Position(18, 2), 1), new Deployment(skeleton, new Position(19, 2), 1),
                    new Deployment(distant, new Position(67, 2), 1),
                    new Deployment(hidden, new Position(19, 3), 1)));
            assertTrue(dice.isEmpty());

            Seat shooter = f.approve("弓手玩家"), defender = f.approve("法师玩家");
            f.assign(archer, shooter.member);
            f.assign(wizard, defender.member);
            f.share(ShareKind.CHARACTER, wizard, true, shooter.member);
            f.takeover(shooter);
            f.takeover(defender);
            assertReceipt("ACCEPTED", f.post(shooter, "command", f.command(shooter, f.option(shooter, "开始攻击动作"))));
            assertTrue(shotLabels(f.view(shooter)).isEmpty());
            rejectCombat(f, Command.attack(archer, wizard, bow), Actor.player(shooter.member, archer),
                    "PLAYER_COMMAND_FORBIDDEN", null);
            f.share(ShareKind.SCENE, scene, true, shooter.member, defender.member);
            f.share(ShareKind.MONSTER, skeleton, true, shooter.member);
            f.share(ShareKind.MONSTER, distant, true, shooter.member);
            var view = f.view(shooter);
            assertEquals(2, shotLabels(view).size());
            assertTrue(shotLabels(view).stream().anyMatch(label -> label.contains("80 尺（正常射程）")));
            assertTrue(shotLabels(view).stream().anyMatch(label -> label.contains("85 尺（长射程）")));
            assertAbsent(view, "未揭示骷髅", skeleton, hidden, "monster.skeleton", "finalArmorClass");
            var sharedCards = view.getAsJsonObject("shared").getAsJsonArray("cards");
            assertEquals(1, sharedCards.size());
            assertEquals("护盾法师", sharedCards.get(0).getAsJsonObject().get("name").getAsString());
            rejectCombat(f, Command.attack(archer, distant, bow), null, "DOMAIN_REJECTED", "S2_COMBAT_OUT_OF_RANGE");
            rejectCombat(f, Command.attack(archer, hidden, bow), Actor.player(shooter.member, archer),
                    "PLAYER_COMMAND_FORBIDDEN", null);

            var before = f.storage.accessSnapshot();
            var request = f.command(shooter, f.option(shooter, "射击 护盾法师"));
            var damageBefore = f.card(wizard).hitPoints();
            var slotsBefore = f.wizardSlots(wizard);
            var hostStrike = combatInput(before, Command.attack(archer, wizard, bow));
            String faultRequest = uuid();
            failAfterUpdate.set(true);
            dice.add(10);
            assertEquals("ranged transaction failure", assertThrows(IllegalStateException.class, () -> f.storage.domainCommand(
                    faultRequest, before.epoch(), before.revision(), "combat-command", hostStrike)).getMessage());
            assertTrue(dice.isEmpty());
            assertEquals(before, f.storage.accessSnapshot());
            assertTrue(f.storage.exactDomainReceipt(faultRequest, before.runId(), before.revision(), "combat-command", hostStrike,
                    Actor.dm(archer, shooter.member), access -> {}).isEmpty());
            assertEquals(0, f.actor(archer).sequence().performed());

            dice.add(10);
            var declared = f.post(shooter, "command", request);
            var receipt = declared.body().getAsJsonObject("receipt");
            assertEquals("WAITING", receipt.get("outcome").getAsString());
            assertFalse(receipt.has("attackResult"));
            var pending = f.latestAttack();
            assertEquals(AttackStatus.HIT_PENDING_DAMAGE, pending.status());
            assertTrue(pending.initialHit());
            assertFalse(pending.disadvantage());
            assertEquals(10, pending.firstD20());
            assertNull(pending.secondD20());
            assertEquals(1, pending.abilityModifier());
            assertEquals(2, pending.proficiencyBonus());
            assertEquals(1, f.actor(archer).sequence().performed());
            assertArrowPayment(f, pending, Set.of(firstArrow, secondArrow, thirdArrow));
            var root = f.state().roots().getLast();
            assertEquals(Actor.player(shooter.member, archer), root.actor());
            assertEquals(request.get("requestId").getAsString(), root.operationId().toString());
            assertEquals(List.of(new CampaignSpaceData.Die(20, 10)), root.rolls());
            assertEquals(damageBefore, f.card(wizard).hitPoints());
            assertEquals(slotsBefore, f.wizardSlots(wizard));
            var waiting = f.storage.accessSnapshot();
            assertEquals(receipt, f.post(shooter, "receipt", receiptIdentity(request)).body().get("receipt"));
            assertStale(f, shooter, request);
            assertEquals(waiting, f.storage.accessSnapshot());
            assertForgedArrowsRejected(f);

            UUID shooterMember = shooter.member;
            UUID defenderMember = defender.member;
            finishAndOpen(f);
            assertEquals(pending, f.latestAttack());
            assertEquals(2, f.arrowIds(archer).size());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            shooter = f.approve("重新核对弓手", shooterMember);
            defender = f.approve("重新核对法师", defenderMember);
            f.takeover(shooter);
            f.takeover(defender);
            assertReceipt("ACCEPTED", f.post(defender, "command", f.command(defender, f.option(defender, "护盾术"))));
            assertEquals(slotsBefore - 1, f.wizardSlots(wizard));
            assertEquals(pending, f.latestAttack());
            assertReceipt("ACCEPTED", f.post(shooter, "command", f.command(shooter, f.option(shooter, "继续结算当前行动"))));
            var shielded = f.latestAttack();
            assertEquals(AttackStatus.RESOLVED, shielded.status());
            assertEquals(pending.frameKey(), shielded.frameKey());
            assertEquals(pending.firstD20(), shielded.firstD20());
            assertEquals(pending.rangedAttack(), shielded.rangedAttack());
            assertEquals(pending.armorClass() + 5, shielded.finalArmorClass());
            assertFalse(shielded.hit());
            assertEquals(damageBefore, f.card(wizard).hitPoints());
            assertTrue(f.state().roots().getLast().rolls().isEmpty());
            assertEquals(2, f.arrowIds(archer).size());
            assertEquals(1, f.actor(archer).sequence().performed());

            f.endTurn();
            f.advanceTo(archer);
            assertPlayerShot(f, shooter, archer, skeleton, dice, 6, 7, false, 6);
            f.endTurn();
            f.advanceTo(archer);
            assertPlayerShot(f, shooter, archer, skeleton, dice, 5, 6, true, 0);
            var defenderView = f.view(defender);
            assertAbsent(defenderView, skeleton, "可见骷髅", "未揭示骷髅", "越界骷髅");
            assertTrue(participants(defenderView).asList().stream()
                    .noneMatch(row -> row.getAsJsonObject().has("condition")));
            assertTrue(f.arrowIds(archer).isEmpty());
            f.endTurn();
            f.advanceTo(archer);
            f.combat(f.battle(), Command.action(Kind.BEGIN_ATTACK, archer));
            rejectCombat(f, Command.attack(archer, wizard, bow), null, "DOMAIN_REJECTED", "S2_COMBAT_AMMUNITION_UNAVAILABLE");
            assertTrue(shotLabels(f.view(shooter)).isEmpty());
            assertTrue(dice.isEmpty());
            finishAndOpen(f);
            assertTrue(f.arrowIds(archer).isEmpty());
            assertEquals(Set.of(otherOwnerArrow), f.arrowIds(wizard));
            assertTrue(f.monster(skeleton).dead());
        }
    }

    @Test void knownCantripsRemainPlayableAtZeroSlotsAndRestoreTheOwnersTurnAndResults() throws Exception {
        var dice = new ScriptedDice();
        var failAfterUpdate = new AtomicBoolean();
        try (Fixture f = new Fixture("cantrip-battle", dice, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE && failAfterUpdate.getAndSet(false))
                throw new IllegalStateException("cantrip transaction failure");
        })) {
            UUID wizard = f.character("火焰法师", "PC", "wizard");
            UUID cleric = f.character("圣火牧师", "PC", "cleric");
            f.characterCommand(wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new Schema2CharacterRuntime.SpellbookInput(f.rules.rule("character.wizard_spellcasting", "spellcasting.wizard"),
                            f.rules.initialWizardBook(), f.rules.initialWizardPrepared())));
            UUID arrow = f.acquire(wizard, "item.arrow");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, wizard, cleric);
            for (var member : Map.of(wizard, "wizard", cleric, "cleric").entrySet()) {
                var slot = f.rules.rule("character.resource", "resource." + member.getValue() + ".slot1");
                long current = f.card(member.getKey()).resources().stream().filter(r -> r.identity().equals(slot))
                        .findFirst().orElseThrow().current();
                assertTrue(current > 0);
                f.characterCommand(member.getKey(), new Schema2CharacterRuntime.Command("RESOURCE_SPENT", slot, current, null, null));
            }
            var wizardState = f.card(wizard);
            var clericState = f.card(cleric);
            assertEquals(0, f.wizardSlots(wizard));
            assertEquals(3, wizardState.knownCantrips().size());
            assertEquals(3, clericState.knownCantrips().size());
            UUID wolf = f.wolf(REVEALED_WOLF);
            UUID scene = f.createScene(world, "30", "8");
            dice.add(20, 14, 1);
            f.enterBattle(scene, List.of(new Deployment(wizard, new Position(1, 2), 0),
                    new Deployment(cleric, new Position(13, 2), 0), new Deployment(wolf, new Position(25, 2), 1)));
            Seat mage = f.approve("法师玩家"), priest = f.approve("牧师玩家");
            f.assign(wizard, mage.member);
            f.assign(cleric, priest.member);
            f.share(ShareKind.SCENE, scene, true, mage.member, priest.member);
            f.share(ShareKind.MONSTER, wolf, true, mage.member);
            f.takeover(mage);
            f.takeover(priest);
            String fire = "火焰箭 · " + REVEALED_WOLF, sacred = "圣火术 · " + REVEALED_WOLF;
            var mageCard = f.view(mage).getAsJsonArray("cards").get(0).getAsJsonObject();
            assertTrue(mageCard.getAsJsonArray("knownCantrips").asList().stream()
                    .anyMatch(spell -> spell.getAsJsonObject().get("name").getAsString().equals("火焰箭")));
            assertTrue(mageCard.getAsJsonArray("equipment").asList().stream()
                    .anyMatch(item -> item.getAsJsonObject().get("name").getAsString().equals("箭矢")));
            assertAbsent(f.view(priest), REVEALED_WOLF, wolf, "火焰箭", "Fire Bolt", arrow);
            var before = f.storage.accessSnapshot();
            var cast = f.command(mage, f.option(mage, fire));
            var hostCommand = Command.cast(wizard, new CastInput(wizardState.knownCantrips().getFirst().cantripProfile(),
                    f.rules.rule("adventure.spell", "spell.fire_bolt"), List.of(wolf), null, 0, null));
            failAfterUpdate.set(true);
            dice.add(17, 6);
            var error = assertThrows(IllegalStateException.class, () -> f.storage.domainCommand(uuid(), before.epoch(),
                    before.revision(), "combat-command", combatInput(before, hostCommand)));
            assertEquals("cantrip transaction failure", error.getMessage());
            assertEquals(before, f.storage.accessSnapshot());
            assertTrue(dice.isEmpty());
            dice.add(17, 6);
            var receipt = f.post(mage, "command", cast).body().getAsJsonObject("receipt");
            var hit = object("spell", "火焰箭", "outcome", "HIT");
            hit.addProperty("damage", 6);
            hit.addProperty("dropped", false);
            assertEquals(hit, receipt.get("cantripResult"));
            assertEquals(hit, f.view(mage).getAsJsonArray("cards").get(0).getAsJsonObject().get("lastCantrip"));
            assertEquals(receipt, f.post(mage, "receipt", receiptIdentity(cast)).body().get("receipt"));
            assertReceipt("UNVERIFIED", f.post(priest, "receipt", receiptIdentity(cast)));
            assertAbsent(receipt, wolf, "armorClass", "hitPoints", "finalArmorClass", "d20");
            assertEquals(List.of(new CampaignSpaceData.Die(20, 17), new CampaignSpaceData.Die(10, 6)), lastRoot(f).rolls());
            assertFalse(f.actor(wizard).actionAvailable());
            assertStale(f, mage, cast);
            assertEquals(wizardState, f.card(wizard));
            assertEquals(Set.of(arrow), f.arrowIds(wizard));
            assertPlayerBudget(f.view(mage), f.actor(wizard));
            f.endTurn();
            assertTrue(labels(f.view(priest)).stream().noneMatch(l -> l.equals(sacred)));
            f.share(ShareKind.MONSTER, wolf, true, mage.member, priest.member);
            setObservationCell(f, new Position(20, 2), false, false, Cover.THREE_QUARTERS);
            var options = labels(f.view(priest));
            assertTrue(options.contains(sacred));
            finishAndOpen(f);
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            var restored = f.approve("重新核对牧师", priest.member);
            f.takeover(restored);
            assertEquals(options, labels(f.view(restored)));
            assertPlayerBudget(f.view(restored), f.actor(cleric));
            assertEquals(wizardState, f.card(wizard));
            assertEquals(clericState, f.card(cleric));
            int hp = f.monster(wolf).hitPoints();
            dice.add(2, 8);
            var sacredCast = f.command(restored, f.option(restored, sacred));
            var sacredReceipt = f.post(restored, "command", sacredCast).body().getAsJsonObject("receipt");
            var failed = object("spell", "圣火术", "outcome", "FAILED_SAVE");
            failed.addProperty("damage", 8);
            failed.addProperty("dropped", true);
            assertEquals(failed, sacredReceipt.get("cantripResult"));
            assertTrue(hp > 0 && hp <= 8);
            assertEquals(0, f.monster(wolf).hitPoints());
            assertEquals(List.of(new CampaignSpaceData.Die(20, 2), new CampaignSpaceData.Die(8, 8)), lastRoot(f).rolls());
            assertFalse(f.actor(cleric).actionAvailable());
            assertEquals(clericState, f.card(cleric));
            assertTrue(dice.isEmpty());
            finishAndOpen(f);
            assertFalse(f.actor(cleric).actionAvailable());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            var last = f.approve("核对已用动作", priest.member);
            f.takeover(last);
            assertEquals(failed, f.view(last).getAsJsonArray("cards").get(0).getAsJsonObject().get("lastCantrip"));
            assertFalse(labels(f.view(last)).contains(sacred));
        }
    }

    @Test void aDelayedFireBoltShowsTheCasterTheShieldResultAndKeepsTheOriginalReceipt() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("cantrip-shield", dice)) {
            UUID caster = f.character("火焰法师", "PC", "wizard"), defender = f.character("护盾法师", "PC", "wizard");
            f.characterCommand(defender, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new Schema2CharacterRuntime.SpellbookInput(f.rules.rule("character.wizard_spellcasting", "spellcasting.wizard"),
                            f.rules.initialWizardBook(), f.rules.initialWizardPrepared())));
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, caster, defender);
            UUID scene = f.createScene(world);
            dice.add(20, 1);
            f.enterBattle(scene, List.of(new Deployment(caster, new Position(1, 2), 0),
                    new Deployment(defender, new Position(3, 2), 1)));
            var mage = f.approve("火焰玩家");
            var guard = f.approve("护盾玩家");
            f.assign(caster, mage.member);
            f.assign(defender, guard.member);
            f.share(ShareKind.SCENE, scene, true, mage.member, guard.member);
            f.share(ShareKind.CHARACTER, defender, true, mage.member);
            f.takeover(mage);
            f.takeover(guard);
            var request = f.command(mage, f.option(mage, "火焰箭 · 护盾法师"));
            dice.add(9);
            var receipt = f.post(mage, "command", request).body().getAsJsonObject("receipt");
            assertEquals("WAITING", receipt.get("outcome").getAsString());
            assertFalse(receipt.has("cantripResult"));
            assertFalse(f.actor(caster).actionAvailable());
            assertTrue(dice.isEmpty());
            assertReceipt("ACCEPTED", f.post(guard, "command", f.command(guard, f.option(guard, "护盾术"))));
            assertReceipt("ACCEPTED", f.post(mage, "command", f.command(mage, f.option(mage, "继续结算当前行动"))));
            var miss = object("spell", "火焰箭", "outcome", "MISS");
            miss.addProperty("damage", 0);
            miss.addProperty("dropped", false);
            assertEquals(miss, f.view(mage).getAsJsonArray("cards").get(0).getAsJsonObject().get("lastCantrip"));
            assertFalse(f.view(guard).getAsJsonArray("cards").get(0).getAsJsonObject().has("lastCantrip"));
            assertEquals(receipt, f.post(mage, "receipt", receiptIdentity(request)).body().get("receipt"));
            assertReceipt("UNVERIFIED", f.post(guard, "receipt", receiptIdentity(request)));
            f.share(ShareKind.CHARACTER, defender, false, mage.member);
            assertFalse(f.view(mage).getAsJsonArray("cards").get(0).getAsJsonObject().has("lastCantrip"));
        }
    }

    @Test void goblinHideAndSearchKeepIndependentPlayerViewsThroughReopenAndRollback() throws Exception {
        var dice = new ScriptedDice();
        var failAfterUpdate = new AtomicBoolean();
        try (Fixture f = new Fixture("observer-battle", dice, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE && failAfterUpdate.getAndSet(false))
                throw new IllegalStateException("observation transaction failure");
        })) {
            String goblinName = "掩体地精";
            UUID fighter = f.character("警戒战士", "PC"), wizard = f.character("察觉法师", "PC", "wizard");
            UUID bow = f.acquire(wizard, "item.shortbow");
            UUID arrow = f.acquire(wizard, "item.arrow");
            f.equip(wizard, bow, "BOTH_HANDS");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, wizard);
            UUID goblin = f.monster(goblinName, "monster.goblin");
            UUID scene = f.createScene(world);
            Position origin = new Position(4, 2), second = new Position(4, 3), third = new Position(5, 3);
            Position intervening = new Position(3, 2);
            dice.add(20, 16, 14);
            f.enterBattle(scene, fighter, List.of(new Deployment(goblin, origin, 1),
                    new Deployment(fighter, new Position(1, 2), 0), new Deployment(wizard, new Position(2, 2), 0)));

            Seat fighterSeat = f.approve("战士玩家"), wizardSeat = f.approve("法师玩家");
            f.assign(fighter, fighterSeat.member);
            f.assign(wizard, wizardSeat.member);
            f.share(ShareKind.SCENE, scene, true, fighterSeat.member, wizardSeat.member);
            f.share(ShareKind.MONSTER, goblin, true, fighterSeat.member, wizardSeat.member);
            f.takeover(fighterSeat);
            f.takeover(wizardSeat);
            setObservationCell(f, origin, true, false, Cover.NONE);
            setObservationCell(f, second, true, false, Cover.NONE);
            setObservationCell(f, intervening, false, false, Cover.HALF);
            assertObserverRow(f.view(fighterSeat), goblinName, origin, false, true);
            assertObserverRow(f.view(wizardSeat), goblinName, origin, false, true);
            rejectCombat(f, Command.setObservationCell(new ObservationCellInput(origin, false, false, Cover.NONE)),
                    Actor.player(wizardSeat.member, wizard), "ACTOR_MISMATCH", null);

            var before = f.storage.accessSnapshot();
            String hideId = uuid();
            Command hide = Command.action(Kind.NIMBLE_HIDE, goblin);
            var hideInput = combatInput(before, hide);
            failAfterUpdate.set(true);
            dice.add(6);
            assertEquals("observation transaction failure", assertThrows(IllegalStateException.class, () ->
                    f.storage.domainCommand(hideId, before.epoch(), before.revision(), "combat-command", hideInput)).getMessage());
            assertTrue(dice.isEmpty());
            assertEquals(before, f.storage.accessSnapshot());
            Actor hideActor = CampaignParticipationCommands.actualActor(before.snapshot().domains(), "combat-command", hideInput);
            assertTrue(f.storage.exactDomainReceipt(hideId, before.runId(), before.revision(), "combat-command",
                    hideInput, hideActor, access -> {}).isEmpty());
            dice.add(6);
            var accepted = f.storage.domainCommand(hideId, before.epoch(), before.revision(), "combat-command", hideInput);
            var afterHide = f.storage.accessSnapshot();
            assertEquals(before.revision() + 1, afterHide.revision());
            assertFalse(accepted.lastCommand().replayed());
            assertTrue(f.storage.domainCommand(hideId, before.epoch(), before.revision(), "combat-command",
                    hideInput).lastCommand().replayed());
            assertEquals(afterHide, f.storage.accessSnapshot());
            assertEquals(List.of(new CampaignSpaceData.Die(20, 6)), lastRoot(f).rolls());
            var check = f.battle().observation().checks().getLast();
            assertEquals(12, check.roll().total());
            assertEquals(Map.of(fighter, 13, wizard, 11), check.contests().stream().collect(
                    java.util.stream.Collectors.toMap(ObservationContest::counterpartId, ObservationContest::opposingScore)));
            assertEquals(1, f.actor(goblin).actionsRemaining());
            assertEquals(0, f.actor(goblin).bonusActionsRemaining());
            rejectCombat(f, Command.action(Kind.NIMBLE_DISENGAGE, goblin), null, "DOMAIN_REJECTED",
                    "S2_COMBAT_BONUS_ACTION_UNAVAILABLE");
            assertObserverRow(f.view(fighterSeat), goblinName, origin, false, true);
            var wizardView = f.view(wizardSeat);
            assertObserverRow(wizardView, goblinName, origin, true, false);
            assertEquals("等待其他行动者", publicScene(wizardView).get("turnLabel").getAsString());
            f.combat(f.battle(), Command.move(goblin, List.of(second)));
            assertObserverRow(f.view(fighterSeat), goblinName, second, false, true);
            wizardView = f.view(wizardSeat);
            assertObserverRow(wizardView, goblinName, origin, true, false);
            assertAbsent(wizardView, "4, 3", goblin, "hideOperationId", "OBSERVATION_STEALTH");

            UUID fighterMember = fighterSeat.member, wizardMember = wizardSeat.member;
            finishAndOpen(f);
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            fighterSeat = f.approve("重开后的战士", fighterMember);
            wizardSeat = f.approve("重开后的法师", wizardMember);
            f.takeover(fighterSeat);
            f.takeover(wizardSeat);
            assertObserverRow(f.view(fighterSeat), goblinName, second, false, true);
            assertObserverRow(f.view(wizardSeat), goblinName, origin, true, false);

            f.clock.advanceSeconds(10);
            f.advanceTo(wizard);
            assertReceipt("ACCEPTED", f.post(wizardSeat, "command",
                    f.command(wizardSeat, f.option(wizardSeat, "开始攻击动作"))));
            setObservationCell(f, intervening, false, false, Cover.TOTAL);
            assertTrue(shotLabels(f.view(wizardSeat)).isEmpty());
            rejectCombat(f, Command.attack(wizard, goblin, bow), null, "DOMAIN_REJECTED", "S2_COMBAT_TOTAL_COVER");
            setObservationCell(f, intervening, false, false, Cover.HALF);
            var sightless = f.view(wizardSeat);
            assertEquals(1, shotLabels(sightless).size());
            assertTrue(shotLabels(sightless).getFirst().contains("最后已知 4, 2"));
            assertAbsent(sightless, "4, 3", goblin);
            dice.add(20, 20);
            var staleShot = f.post(wizardSeat, "command",
                    f.command(wizardSeat, option(sightless, "射击 " + goblinName)));
            assertReceipt("ACCEPTED", staleShot);
            var shot = f.latestAttack();
            assertEquals(origin, shot.aimedPosition());
            assertEquals(Cover.HALF, shot.targetCover());
            assertFalse(shot.targetAtAimedPosition());
            assertFalse(shot.hit());
            assertFalse(shot.critical());
            assertEquals(arrow, shot.rangedAttack().ammunitionItemId());
            assertTrue(f.arrowIds(wizard).isEmpty());
            assertObserverRow(f.view(wizardSeat), goblinName, origin, true, false);

            f.clock.advanceSeconds(10);
            f.advanceTo(goblin);
            var shortbow = new EntryIdentity(f.rules.rule("adventure.monster", "monster.goblin"),
                    "actions", "srd51_magic", "shortbow");
            dice.add(1, 2);
            f.combat(f.battle(), Command.monsterAttack(goblin, wizard, shortbow));
            var reveal = f.latestAttack();
            assertFalse(reveal.targetSeesAttacker());
            assertTrue(reveal.advantage());
            assertFalse(reveal.hit());
            assertObserverRow(f.view(wizardSeat), goblinName, second, false, true);

            f.endTurn();
            f.advanceTo(goblin);
            dice.add(6);
            f.combat(f.battle(), hide);
            setObservationCell(f, second, true, true, Cover.NONE);
            setObservationCell(f, third, true, true, Cover.NONE);
            f.combat(f.battle(), Command.move(goblin, List.of(third)));
            assertObserverRow(f.view(fighterSeat), goblinName, second, true, false);
            wizardView = f.view(wizardSeat);
            assertObserverRow(wizardView, goblinName, second, true, false);
            assertAbsent(wizardView, "5, 3");
            f.advanceTo(wizard);
            var search = f.command(wizardSeat, f.option(wizardSeat, "搜索（动作）"));
            dice.add(12);
            var searched = f.post(wizardSeat, "command", search);
            assertReceipt("ACCEPTED", searched);
            assertEquals(searched.body().get("receipt"), f.post(wizardSeat, "receipt", receiptIdentity(search)).body().get("receipt"));
            assertStale(f, wizardSeat, search);
            var searchCheck = f.battle().observation().checks().getLast();
            assertEquals(Kind.SEARCH, searchCheck.kind());
            assertEquals(List.of(goblin), searchCheck.contests().stream().map(ObservationContest::counterpartId).toList());
            assertFalse(searchCheck.contests().getFirst().hiddenAfter());
            assertObserverRow(f.view(wizardSeat), goblinName, third, true, false);
            var fighterView = f.view(fighterSeat);
            assertObserverRow(fighterView, goblinName, second, true, false);
            assertAbsent(fighterView, "5, 3");
            assertForgedObservationRejected(f);
            f.advanceTo(goblin);
            f.combat(f.battle(), Command.action(Kind.NIMBLE_DISENGAGE, goblin));
            assertTrue(f.actor(goblin).disengaged());
            assertEquals(1, f.actor(goblin).actionsRemaining());
            assertEquals(0, f.actor(goblin).bonusActionsRemaining());
            assertTrue(lastRoot(f).rolls().isEmpty());
            assertTrue(dice.isEmpty());
            finishAndOpen(f);
            var attached = f.storage.accessSnapshot();
            f.storage.close();
            try (var restarted = new CampaignStorageService(temporary.resolve("observer-battle"))) {
                var recovered = restarted.recover(attached.runId());
                assertNotEquals(attached.epoch(), recovered.epoch());
                assertEquals(attached.snapshot(), restarted.accessSnapshot().snapshot());
            }
        }
    }

    @Test void ceasefireEndsPlayerDodgeAndDexteritySaveAdvantageAcrossReopen() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("ceasefire-dodge", dice)) {
            UUID fighter = f.character("闪避的战士", "PC");
            UUID wizard = f.character("验证豁免的法师", "NPC", "wizard");
            var casting = f.rules.rule("character.wizard_spellcasting", "spellcasting.wizard");
            var burningHands = f.rules.rule("adventure.spell", "spell.burning_hands");
            f.characterCommand(wizard, Schema2CharacterRuntime.Command.spellbook("SPELLBOOK_INITIALIZED",
                    new Schema2CharacterRuntime.SpellbookInput(casting, f.rules.initialWizardBook(), f.rules.initialWizardPrepared())));
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, wizard);
            UUID scene = f.createScene(world);
            dice.add(20, 1);
            f.enterBattle(scene, List.of(new Deployment(fighter, new Position(2, 2), 0),
                    new Deployment(wizard, new Position(1, 2), 1)));
            Seat owner = f.approve("战士玩家");
            f.assign(fighter, owner.member);
            f.share(ShareKind.SCENE, scene, true, owner.member);
            f.takeover(owner);
            assertReceipt("ACCEPTED", f.post(owner, "command", f.command(owner, f.option(owner, "闪避"))));
            f.endTurn();
            assertEquals(wizard, f.battle().activeActor());
            assertTrue(f.actor(fighter).dodging());
            assertTrue(hasDodgeEffect(f.view(owner)));

            var cast = Command.cast(wizard, new CastInput(casting, burningHands, List.of(), null, 1, null, 0));
            var dodgedSave = burningHandsSave(f, dice, cast, wizard, 1, 20);
            assertTrue(dodgedSave.advantage());
            assertEquals(1, dodgedSave.firstD20());
            assertEquals(20, dodgedSave.secondD20());
            assertTrue(dodgedSave.success());
            long before = f.state().space().clock(CampaignSpaceData.Ref.scene(scene)).second();
            f.combat(f.battle(), Command.action(Kind.CONFIRM_CEASEFIRE, null));
            assertEquals(Status.EXPLORATION, f.battle().status());
            assertTrue(f.battle().combatants().stream().noneMatch(Combatant::dodging));
            assertFalse(hasDodgeEffect(f.view(owner)));
            rejectCombat(f, cast, null, "DOMAIN_REJECTED", "S2_SPELL_AREA_SCENE");
            f.combat(f.battle(), Command.advanceTime(fighter, 6));
            assertEquals(before + 12, f.state().space().clock(CampaignSpaceData.Ref.scene(scene)).second());
            assertFalse(hasDodgeEffect(f.view(owner)));

            finishAndOpen(f);
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            var restored = f.approve("重开的战士玩家", owner.member);
            assertEquals(Status.EXPLORATION, f.battle().status());
            assertTrue(f.battle().combatants().stream().noneMatch(Combatant::dodging));
            assertFalse(hasDodgeEffect(f.view(restored)));

            dice.add(1, 20);
            f.combat(f.battle(), Command.reenter(fighter, List.of(fighter, wizard)));
            assertEquals(wizard, f.battle().activeActor());
            assertFalse(hasDodgeEffect(f.view(restored)));
            var freshSave = burningHandsSave(f, dice, cast, wizard, 20);
            assertFalse(freshSave.advantage());
            assertEquals(20, freshSave.firstD20());
            assertNull(freshSave.secondD20());
            assertTrue(freshSave.success());
            assertTrue(dice.isEmpty());
        }
    }

    private static boolean hasDodgeEffect(JsonObject view) {
        return view.getAsJsonArray("cards").get(0).getAsJsonObject().getAsJsonArray("effects").asList().stream()
                .anyMatch(effect -> effect.getAsJsonObject().get("label").getAsString().equals("闪避"));
    }

    private static BatchCheck burningHandsSave(Fixture fixture, ScriptedDice dice, Command cast, UUID wizard,
            Integer... saves) {
        dice.add(1, 1, 1);
        fixture.combat(fixture.battle(), cast);
        var pending = fixture.battle().activeFlow();
        dice.add(saves);
        fixture.combat(fixture.battle(), Command.continueBreath(wizard, pending.flowKey(), pending.leafFrameKey()));
        return fixture.battle().saveDamageBatches().getLast().checks().getFirst();
    }

    @Test void openingSurpriseSurvivesReopenAndAllowsSameRoundPlayerReactionAfterOwnTurn() throws Exception {
        var dice = new ScriptedDice();
        var failAfterUpdate = new AtomicBoolean();
        try (Fixture f = new Fixture("opening-surprise", dice, boundary -> {
            if (boundary == CampaignStorageService.Boundary.AFTER_CHARACTER_UPDATE && failAfterUpdate.getAndSet(false))
                throw new IllegalStateException("opening transaction failure");
        })) {
            UUID lower = f.character("察觉十三的战士", "PC"), higher = f.character("察觉十四的战士", "PC");
            f.acquire(lower, true);
            for (int level = 2; level <= 4; level++) {
                var subclass = level == 3 ? f.rules.rule("character.subclass", "subclass.champion") : null;
                var increases = level == 4 ? Map.of("ability.wisdom", 2) : Map.<String, Integer>of();
                f.characterCommand(higher, new Schema2CharacterRuntime.Command("CHARACTER_ADVANCED", null, 0, null,
                        "FIXED_AVERAGE", f.rules.rule("character.class", "class.fighter"),
                        new Schema2CharacterRuntime.GrowthChoices(subclass, increases, null, Map.of())));
            }
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, lower, higher);
            String scoutName = "开场斥候", guardName = "只向观察玩家共享的伏兵";
            UUID scout = f.monster(scoutName, "monster.goblin"), guard = f.monster(guardName, "monster.goblin");
            UUID scene = f.createScene(world);
            Position scoutStart = new Position(2, 1), guardStart = new Position(2, 3);
            f.enterScene(scene, List.of(new Deployment(scout, scoutStart, 1), new Deployment(lower, new Position(2, 2), 0),
                    new Deployment(guard, guardStart, 1), new Deployment(higher, new Position(8, 8), 0)));
            Seat owner = f.approve("首轮错愕的玩家"), witness = f.approve("发现伏兵的玩家");
            f.assign(lower, owner.member);
            f.assign(higher, witness.member);
            f.share(ShareKind.SCENE, scene, true, owner.member, witness.member);
            f.share(ShareKind.MONSTER, scout, true, owner.member, witness.member);
            f.share(ShareKind.MONSTER, guard, true, witness.member);
            f.takeover(owner);
            f.takeover(witness);

            var ties = List.of(scout, lower, guard, higher);
            var opener = Command.reenter(lower, ties).withOpening(new OpeningInput(
                    List.of(new OpeningGroup(List.of(scout, guard))), List.of(new OpeningGroup(List.of(guard, scout)))));
            var before = f.storage.accessSnapshot();
            JsonObject openingInput = combatInput(before, opener);
            String request = uuid();
            var badGroup = opener.withOpening(new OpeningInput(List.of(new OpeningGroup(List.of(scout, higher))), List.of()));
            rejectCombat(f, badGroup, null, "DOMAIN_REJECTED", "S2_COMBAT_OPENING_GROUP");
            rejectCombat(f, opener, Actor.player(owner.member, lower), "PLAYER_COMMAND_FORBIDDEN", null);
            assertEquals("STALE_REVISION", assertThrows(StorageException.class, () -> f.storage.domainCommand(
                    uuid(), before.epoch(), before.revision() - 1, "combat-command", openingInput)).code());
            assertEquals(before, f.storage.accessSnapshot());

            failAfterUpdate.set(true);
            dice.add(8, 15, 16, 6);
            assertEquals("opening transaction failure", assertThrows(IllegalStateException.class, () ->
                    f.storage.domainCommand(request, before.epoch(), before.revision(), "combat-command", openingInput)).getMessage());
            assertTrue(dice.isEmpty());
            assertEquals(before, f.storage.accessSnapshot());
            Actor openerActor = CampaignParticipationCommands.actualActor(before.snapshot().domains(), "combat-command", openingInput);
            assertTrue(f.storage.exactDomainReceipt(request, before.runId(), before.revision(), "combat-command",
                    openingInput, openerActor, access -> {}).isEmpty());
            dice.add(8, 15, 16, 6);
            var accepted = f.storage.domainCommand(request, before.epoch(), before.revision(), "combat-command", openingInput);
            assertFalse(accepted.lastCommand().replayed());
            assertTrue(dice.isEmpty());
            var committed = f.storage.accessSnapshot();
            var openingRoot = lastRoot(f);
            var openingEvent = f.state().combats().getFirst().events().getLast();
            var replay = f.storage.domainCommand(request, before.epoch(), before.revision(), "combat-command", openingInput);
            assertTrue(replay.lastCommand().replayed());
            assertEquals(openingRoot, f.storage.exactDomainReceipt(request, before.runId(), before.revision(), "combat-command",
                    openingInput, openerActor, access -> {}).orElseThrow());
            assertEquals(committed, f.storage.accessSnapshot());
            assertEquals(List.of(new Roll("OPENING_STEALTH", scout, 20, 8), new Roll("INITIATIVE", guard, 20, 15),
                    new Roll("INITIATIVE", lower, 20, 16), new Roll("INITIATIVE", higher, 20, 6)), openingEvent.resolution().rolls());
            assertEquals(List.of(8, 15, 16, 6), openingRoot.rolls().stream().map(CampaignSpaceData.Die::value).toList());
            assertEquals(ties, f.battle().initiative().stream().map(Initiative::characterId).toList());
            assertEquals(List.of(guard, lower, guard, higher), f.battle().initiative().stream().map(Initiative::rollSource).toList());
            assertTrue(f.battle().surprised(lower));
            assertFalse(f.battle().surprised(higher));
            assertFalse(f.actor(lower).reactionAvailable());
            var checks = f.battle().observation().checks();
            assertEquals(List.of(scout, guard), checks.stream().map(ObservationCheck::actorId).toList());
            for (var check : checks) {
                assertEquals(scout, check.rollSource());
                assertEquals(openingRoot.operationId(), check.openingOperationId());
                assertEquals(14, check.roll().total());
                assertTrue(check.contests().contains(new ObservationContest(lower, 13, null, true)));
                assertTrue(check.contests().contains(new ObservationContest(higher, 14, null, false)));
            }
            var ownerView = f.view(owner);
            assertObserverRow(ownerView, scoutName, scoutStart, true, false);
            assertAbsent(ownerView, guardName, guard, "2, 3", "rollSource", "openingOperationId", "OPENING_STEALTH", "initiativeGroups");
            var witnessView = f.view(witness);
            assertObserverRow(witnessView, scoutName, scoutStart, false, true);
            assertObserverRow(witnessView, guardName, guardStart, false, false);
            assertAbsent(witnessView, "\"surprised\":true", "rollSource", "openingOperationId");
            var forgedOpenings = forgedOpeningFiles(f, lower, guard);

            Position revealed = new Position(4, 1);
            f.combat(f.battle(), Command.move(scout, List.of(new Position(3, 1), revealed)));
            assertNull(f.battle().activeFlow(), "the visible scout leaves reach before the surprised fighter has reacted");
            assertObserverRow(f.view(owner), scoutName, revealed, false, true);
            assertTrue(f.battle().surprised(lower), "visibility and the opening restriction advance independently");
            f.endTurn();
            assertEquals(lower, f.battle().activeActor());
            assertTrue(f.battle().surprised(lower));
            var budget = f.view(owner).getAsJsonArray("cards").get(0).getAsJsonObject().getAsJsonObject("turnBudget");
            assertEquals(0, budget.get("actionsRemaining").getAsInt());
            assertEquals(0, budget.get("bonusActionsRemaining").getAsInt());
            assertFalse(budget.get("reactionAvailable").getAsBoolean());
            assertEquals(0, budget.get("movementRemainingHalfFeet").getAsInt());
            assertTrue(budget.get("surprised").getAsBoolean());
            rejectCombat(f, Command.action(Kind.BEGIN_ATTACK, lower), null, "DOMAIN_REJECTED", "S2_COMBAT_ACTION_UNAVAILABLE");
            rejectCombat(f, Command.action(Kind.SECOND_WIND, lower), null, "DOMAIN_REJECTED", "S2_COMBAT_BONUS_ACTION_UNAVAILABLE");
            rejectCombat(f, Command.move(lower, List.of(new Position(1, 2))), null, "DOMAIN_REJECTED", "S2_COMBAT_MOVEMENT_ALLOWANCE");
            rejectCombat(f, Command.action(Kind.DROP_PRONE, lower), null, "DOMAIN_REJECTED", "S2_COMBAT_ACTOR_SURPRISED");
            assertTrue(labels(f.view(owner)).contains("结束我的回合"));
            assertTrue(labels(f.view(owner)).stream().noneMatch(label -> label.startsWith("移动")
                    || label.startsWith("开始攻击动作") || label.contains("回气") || label.contains("借机攻击")));

            finishAndOpen(f, forgedOpenings);
            assertTrue(f.battle().surprised(lower));
            assertEquals(openingEvent, f.state().combats().getFirst().events().stream()
                    .filter(event -> event.operationId().equals(openingEvent.operationId())).findFirst().orElseThrow());
            f.endTurn();
            assertEquals(1, f.battle().round());
            assertEquals(guard, f.battle().activeActor());
            assertFalse(f.battle().surprised(lower));
            assertTrue(f.actor(lower).reactionAvailable());

            finishAndOpen(f);
            assertFalse(f.battle().surprised(lower));
            assertTrue(f.actor(lower).reactionAvailable());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            Seat restoredOwner = f.approve("重开后核对持剑玩家", owner.member);
            Seat restoredWitness = f.approve("重开后核对观察玩家", witness.member);
            f.takeover(restoredOwner);
            f.takeover(restoredWitness);
            f.share(ShareKind.MONSTER, guard, true, restoredOwner.member, restoredWitness.member);
            f.combat(f.battle(), Command.move(guard, List.of(new Position(3, 3), new Position(4, 3))));
            var reaction = f.battle().activeFlow().windows().getFirst().opportunities().getFirst();
            assertEquals(lower, reaction.actorId());
            var candidate = f.option(restoredOwner, "借机攻击");
            assertTrue(labels(f.view(restoredWitness)).stream().noneMatch(label -> label.startsWith("借机攻击")));
            var reactionRequest = f.command(restoredOwner, candidate);
            dice.add(1);
            var response = f.post(restoredOwner, "command", reactionRequest);
            assertReceipt("ACCEPTED", response);
            assertEquals(Actor.player(restoredOwner.member, lower), lastRoot(f).actor());
            assertEquals(List.of(new CampaignSpaceData.Die(20, 1)), lastRoot(f).rolls());
            assertFalse(f.actor(lower).reactionAvailable());
            assertEquals(response.body().get("receipt"), f.post(restoredOwner, "receipt", receiptIdentity(reactionRequest)).body().get("receipt"));
            assertAbsent(response.body(), guard, "openingOperationId", "OPENING_STEALTH", "rollSource");
            var decided = f.battle().activeFlow();
            f.combat(f.battle(), Command.continuation(guard, decided.flowKey(), decided.leafFrameKey(),
                    decided.windows().getFirst().windowKey()));
            f.combat(f.battle(), Command.action(Kind.END_COMBAT, guard));
            dice.add(12, 13, 14, 15);
            f.combat(f.battle(), Command.reenter(lower, ties));
            assertTrue(f.battle().initiative().stream().noneMatch(Initiative::surprised));
            assertTrue(f.battle().initiative().stream().allMatch(entry -> entry.characterId().equals(entry.rollSource())));
            assertEquals(checks, f.battle().observation().checks());
            assertTrue(dice.isEmpty());
        }
    }

    private static List<byte[]> forgedOpeningFiles(Fixture f, UUID surprised, UUID leader) {
        byte[] original = new CampaignCodec().encode(new CampaignData.Document(uuid(), f.storage.accessSnapshot().snapshot()));
        List<byte[]> files = new ArrayList<>();
        for (String field : List.of("surprised", "rollSource", "opposingScore", "rootRoll")) {
            var forged = CampaignJson.read(original);
            var domains = forged.getAsJsonObject("domains");
            var history = domains.getAsJsonArray("combats").get(0).getAsJsonObject();
            var after = history.getAsJsonArray("events").asList().getLast().getAsJsonObject()
                    .getAsJsonObject("resolution").getAsJsonObject("after");
            if (field.equals("rootRoll")) {
                domains.getAsJsonArray("roots").asList().getLast().getAsJsonObject()
                        .getAsJsonArray("rolls").get(0).getAsJsonObject().addProperty("value", "7");
            } else {
                for (var battle : List.of(history.getAsJsonObject("current"), after))
                    forgeOpeningField(battle, field, surprised, leader);
            }
            var integrity = forged.remove("integrity").getAsJsonObject();
            forged.addProperty("fileKey", uuid());
            integrity.addProperty("digest", CampaignJson.digest(CampaignCodec.FILE_DIGEST_DOMAIN, CampaignJson.canonical(forged)));
            forged.add("integrity", integrity);
            files.add(CampaignJson.canonical(forged));
        }
        return files;
    }

    private static void forgeOpeningField(JsonObject battle, String field, UUID surprised, UUID leader) {
        if (field.equals("opposingScore")) {
            var checks = battle.getAsJsonObject("observation").getAsJsonArray("checks");
            for (var check : checks.asList()) for (var contest : check.getAsJsonObject().getAsJsonArray("contests").asList()) {
                var row = contest.getAsJsonObject();
                if (row.get("counterpartId").getAsString().equals(surprised.toString())) row.addProperty(field, "12");
            }
        } else {
            UUID subject = field.equals("surprised") ? surprised : leader;
            var entry = battle.getAsJsonArray("initiative").asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(row -> row.get("characterId").getAsString().equals(subject.toString())).findFirst().orElseThrow();
            if (field.equals("surprised")) entry.addProperty(field, false);
            else entry.addProperty(field, surprised.toString());
        }
    }

    @Test void sharedClericTargetMustBeSeenAndAnUnseenMoverDoesNotOpenAnOpportunity() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("observer-spell", dice)) {
            String targetName = "受遮蔽目标";
            UUID cleric = f.character("施法牧师", "PC", "cleric"), target = f.character(targetName, "PC");
            UUID sword = f.acquire(cleric, "item.longsword");
            f.equip(cleric, sword, "MAIN_HAND");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, cleric, target);
            UUID scene = f.createScene(world);
            Position targetCell = new Position(2, 1);
            dice.add(20, 10);
            f.enterBattle(scene, List.of(new Deployment(cleric, new Position(1, 1), 0), new Deployment(target, targetCell, 1)));
            Seat seat = f.approve("牧师玩家");
            f.assign(cleric, seat.member);
            f.share(ShareKind.SCENE, scene, true, seat.member);
            f.share(ShareKind.CHARACTER, target, true, seat.member);
            f.takeover(seat);
            String heal = "疗伤术：" + targetName;
            assertTrue(labels(f.view(seat)).contains(heal));
            var spell = Command.cast(cleric, new CastInput(f.rules.rule("character.spellcasting", "spellcasting.life_domain"),
                    f.rules.rule("adventure.spell", "spell.cure_wounds"), List.of(target), null));
            for (Cover cover : List.of(Cover.HALF, Cover.TOTAL)) {
                setObservationCell(f, targetCell, false, cover == Cover.HALF, cover);
                var view = f.view(seat);
                assertObserverRow(view, targetName, targetCell, true, false);
                assertFalse(labels(view).contains(heal));
                rejectCombat(f, spell, Actor.player(seat.member, cleric), "PLAYER_COMMAND_FORBIDDEN", null);
                rejectCombat(f, spell, null, "DOMAIN_REJECTED", "S2_SPELL_TARGET");
            }
            setObservationCell(f, targetCell, false, false, Cover.NONE);
            dice.add(3);
            assertReceipt("ACCEPTED", f.post(seat, "command", f.command(seat, f.option(seat, heal))));
            assertEquals(cleric, lastRoot(f).actor().characterId());
            assertEquals(List.of(new CampaignSpaceData.Die(8, 3)), lastRoot(f).rolls());
            setObservationCell(f, targetCell, false, true, Cover.NONE);
            f.endTurn();
            Position destination = new Position(3, 1);
            f.combat(f.battle(), Command.move(target, List.of(destination)));
            assertNull(f.battle().activeFlow());
            assertTrue(f.actor(cleric).reactionAvailable());
            assertObserverRow(f.view(seat), targetName, targetCell, true, false);
            assertTrue(dice.isEmpty());
        }
    }

    private static void setObservationCell(Fixture f, Position at, boolean hide, boolean blocks, Cover cover) {
        f.combat(f.battle(), Command.setObservationCell(new ObservationCellInput(at, hide, blocks, cover)));
    }

    private static void assertObserverRow(JsonObject view, String name, Position at, boolean lastKnown, boolean current) {
        var row = participants(view).asList().stream().map(JsonElement::getAsJsonObject)
                .filter(participant -> name.equals(participant.get("name").getAsString())).findFirst().orElseThrow();
        assertEquals(at.x() + ", " + at.y(), row.get("position").getAsString());
        assertEquals(current, row.get("current").getAsBoolean());
        assertEquals(lastKnown, row.has("lastKnown"));
        if (lastKnown) assertTrue(row.get("lastKnown").getAsBoolean());
    }

    private static void assertForgedObservationRejected(Fixture f) {
        var codec = new CampaignCodec();
        byte[] original = codec.encode(new CampaignData.Document(uuid(), f.storage.accessSnapshot().snapshot()));
        for (String field : List.of("cells", "pairs")) {
            var forged = CampaignJson.read(original);
            var history = forged.getAsJsonObject("domains").getAsJsonArray("combats").get(0).getAsJsonObject();
            var after = history.getAsJsonArray("events").asList().getLast().getAsJsonObject()
                    .getAsJsonObject("resolution").getAsJsonObject("after");
            for (var battle : List.of(history.getAsJsonObject("current"), after)) {
                var row = battle.getAsJsonObject("observation").getAsJsonArray(field).get(0).getAsJsonObject();
                if (field.equals("cells")) row.addProperty("cover", Cover.THREE_QUARTERS.name());
                else row.add("lastKnownPosition", CampaignDomainCodec.toJson(new Position(9, 9)));
            }
            var integrity = forged.remove("integrity").getAsJsonObject();
            integrity.addProperty("digest", CampaignJson.digest(CampaignCodec.FILE_DIGEST_DOMAIN, CampaignJson.canonical(forged)));
            forged.add("integrity", integrity);
            assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                    () -> codec.decode(CampaignJson.canonical(forged))).code());
        }
    }

    @Test void monsterShortbowUsesCloseEnemyDisadvantageAndNeitherBowProvidesOpportunityAttacks() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("ranged-monster", dice)) {
            UUID guard = f.character("守卫", "PC"), archer = f.character("近身弓手", "PC");
            UUID bow = f.acquire(archer, "item.shortbow");
            f.acquire(archer, "item.arrow");
            f.equip(archer, bow, "BOTH_HANDS");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, guard, archer);
            UUID skeleton = f.monster("骷髅弓手", "monster.skeleton");
            var rule = f.rules.rule("adventure.monster", "monster.skeleton");
            var shortbow = new EntryIdentity(rule, "actions", rule.moduleKey(), "shortbow");
            var shortsword = new EntryIdentity(rule, "actions", rule.moduleKey(), "shortsword");
            UUID scene = f.createScene(world, "20", "10");
            var origin = new Position(2, 2);
            var adjacent = new Position(3, 2);
            dice.add(20, 12, 5);
            f.enterBattle(scene, archer, List.of(new Deployment(skeleton, origin, 0),
                    new Deployment(archer, adjacent, 1), new Deployment(guard, new Position(18, 2), 1)));
            assertTrue(dice.isEmpty());

            long hitPoints = f.card(guard).hitPoints();
            dice.add(20, 10, 6);
            f.combat(f.battle(), Command.monsterAttack(skeleton, guard, shortbow));
            var attack = f.latestAttack();
            assertEquals(AttackStatus.RESOLVED, attack.status());
            assertEquals(new RangedAttackEvidence(80, 80, 320, true, null), attack.rangedAttack());
            assertEquals(shortbow, attack.monsterAttack().action());
            assertEquals(4, attack.monsterAttack().hitBonus());
            assertEquals(10, attack.selectedD20());
            assertTrue(attack.disadvantage());
            assertFalse(attack.critical());
            assertTrue(attack.hit());
            assertEquals(8, attack.damageAmount());
            assertEquals(hitPoints - 8, f.card(guard).hitPoints());
            assertFalse(f.actor(skeleton).actionAvailable());
            assertTrue(f.state().combats().getFirst().events().getLast().resolution().ammunitionUses().isEmpty());

            f.combat(f.battle(), Command.move(skeleton, List.of(new Position(1, 2))));
            assertNull(f.battle().activeFlow());
            assertTrue(f.actor(archer).reactionAvailable());
            f.endTurn();
            assertEquals(archer, f.battle().activeActor());
            f.combat(f.battle(), Command.move(archer, List.of(origin, adjacent)));
            var flow = f.battle().activeFlow();
            var window = flow.windows().getLast();
            var opportunity = window.opportunities().stream().filter(o -> o.status() == OpportunityStatus.PENDING)
                    .findFirst().orElseThrow();
            assertEquals(skeleton, opportunity.actorId());
            assertEquals(List.of(shortsword), opportunity.options().stream().map(ReactionOption::monsterAttack).toList());
            rejectCombat(f, Command.monsterOpportunityAttack(skeleton, shortbow, flow.flowKey(), flow.leafFrameKey(),
                    window.windowKey(), opportunity.opportunityKey()), null, "DOMAIN_REJECTED", null);
            assertTrue(dice.isEmpty());
            finishAndOpen(f);
            assertEquals(flow, f.battle().activeFlow());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRevealedWolfResumesItsPaidRouteAfterTheRightPlayerAttacksOrPasses(boolean attacks) throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("wolf-route-" + attacks, dice)) {
            var encounter = wolfMovement(f, dice);
            UUID wolf = encounter.wolf(), fighter = encounter.fighter();
            Seat owner = encounter.owner(), observer = encounter.observer();
            f.share(ShareKind.MONSTER, wolf, true, owner.member, observer.member);
            for (Seat seat : List.of(owner, observer)) {
                var view = f.view(seat);
                assertWolfParticipant(view, "1, 1", true);
                assertEquals(List.of(), labels(view));
            }
            var move = Command.move(wolf, WOLF_ROUTE);
            rejectCombat(f, move, Actor.player(owner.member, wolf), "PLAYER_CONTROL_REQUIRED", null);

            Combatant wolfBefore = combatant(f, wolf), fighterBefore = combatant(f, fighter);
            long wolfPositionBefore = placement(f, wolf).version();
            var initiative = f.battle().initiative();
            f.combat(f.battle(), move);
            var pausedFlow = f.battle().activeFlow();
            var waiting = wolfWindow(f, wolf, fighter);
            assertEquals(List.of(), lastRoot(f).rolls());
            assertEquals(Actor.dm(wolf, null), lastRoot(f).actor());
            assertEquals(1, pausedFlow.movement().cursor());
            assertEquals(10, pausedFlow.movement().spentHalfFeet());
            assertEquals(WOLF_ROUTE, pausedFlow.movement().path());
            assertEquals(wolfPositionBefore + 1, placement(f, wolf).version());
            assertRouteBudgets(f, wolfBefore, fighterBefore, WOLF_ROUTE.getFirst(), 10, true);
            assertPlayerReaction(f, owner, observer, wolf, fighter);

            finishAndOpen(f);
            assertEquals(pausedFlow, f.battle().activeFlow());
            assertEquals(initiative, f.battle().initiative());
            assertEquals(waiting, wolfWindow(f, wolf, fighter));
            assertRouteBudgets(f, wolfBefore, fighterBefore, WOLF_ROUTE.getFirst(), 10, true);
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(owner)).code());
            assertEquals("PLAYER_SESSION_REQUIRED", assertThrows(PlayerGatewayException.class, () -> f.read(observer)).code());
            f.invitation = f.host("invite", object()).get("invitation").getAsString();
            Seat restoredOwner = f.approve("重新核对持剑玩家", owner.member);
            Seat restoredObserver = f.approve("重新核对观察玩家", observer.member);
            f.takeover(restoredOwner);
            f.takeover(restoredObserver);
            assertPlayerReaction(f, restoredOwner, restoredObserver, wolf, fighter);

            String label = attacks ? "借机攻击" : "放弃本次反应";
            JsonObject option = f.option(restoredOwner, label);
            var beforeReaction = f.storage.accessSnapshot();
            assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class,
                    () -> f.post(restoredObserver, "command", f.command(restoredObserver, option))).code());
            assertEquals(beforeReaction, f.storage.accessSnapshot());
            if (attacks) dice.add(12, 3);
            JsonObject request = f.command(restoredOwner, option);
            var accepted = f.post(restoredOwner, "command", request);
            assertReceipt("ACCEPTED", accepted);
            var receipt = accepted.body().getAsJsonObject("receipt");
            assertEquals("WAITING", receipt.get("outcome").getAsString());
            assertAbsent(receipt, wolf, "armorClass", "hitPoints", "maxHitPoints");
            var closedFlow = f.battle().activeFlow();
            var closedWindow = closedFlow.windows().getFirst();
            assertEquals(waiting.windowKey(), closedWindow.windowKey());
            assertEquals(WindowStatus.CLOSED, closedWindow.status());
            var resolved = closedWindow.opportunities().getFirst();
            assertEquals(waiting.opportunities().getFirst().opportunityKey(), resolved.opportunityKey());
            assertEquals(attacks ? OpportunityStatus.COMPLETED : OpportunityStatus.PASSED, resolved.status());
            assertEquals(Actor.player(restoredOwner.member, fighter), lastRoot(f).actor());
            if (attacks) {
                var result = receipt.getAsJsonObject("attackResult");
                assertEquals(Set.of("hit", "damage", "dropped"), result.keySet());
                assertTrue(result.get("hit").getAsBoolean());
                assertEquals(5, result.get("damage").getAsInt());
                assertFalse(result.get("dropped").getAsBoolean());
                var attack = closedFlow.attacks().getFirst();
                assertTrue(attack.opportunityAttack());
                assertEquals(AttackStatus.RESOLVED, attack.status());
                assertEquals(fighter, attack.actorId());
                assertEquals(wolf, attack.targetId());
                assertEquals(resolved.allowedItems().getFirst(), attack.itemId());
                assertEquals(12, attack.firstD20());
                assertEquals(List.of(3), attack.damageDice());
                assertEquals(13, attack.finalArmorClass());
                assertEquals(List.of(new CampaignSpaceData.Die(20, 12), new CampaignSpaceData.Die(8, 3)), lastRoot(f).rolls());
            } else {
                assertFalse(receipt.has("attackResult"));
                assertTrue(closedFlow.attacks().isEmpty());
                assertEquals(List.of(), lastRoot(f).rolls());
            }
            assertEquals(attacks ? 6 : 11, f.monster(wolf).hitPoints());
            assertEquals(wolfPositionBefore + 1, placement(f, wolf).version());
            assertRouteBudgets(f, wolfBefore, fighterBefore, WOLF_ROUTE.getFirst(), 10, !attacks);
            var decidedView = accepted.body().getAsJsonObject("view");
            assertPlayerBudget(decidedView, combatant(f, fighter));
            assertEquals(List.of(), labels(decidedView));
            assertEquals(List.of(), labels(f.view(restoredObserver)));
            var decided = f.storage.accessSnapshot();
            assertEquals(beforeReaction.revision() + 1, decided.revision());
            assertEquals(receipt, f.post(restoredOwner, "receipt", receiptIdentity(request)).body().get("receipt"));
            assertReceipt("UNVERIFIED", f.post(restoredObserver, "receipt", receiptIdentity(request)));
            assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class,
                    () -> f.post(restoredOwner, "command", request)).code());
            assertEquals(decided, f.storage.accessSnapshot());

            if (attacks) {
                var reactionRolls = lastRoot(f).rolls();
                finishAndOpen(f);
                assertEquals(closedFlow, f.battle().activeFlow());
                assertEquals(reactionRolls, lastRoot(f).rolls());
                assertRouteBudgets(f, wolfBefore, fighterBefore, WOLF_ROUTE.getFirst(), 10, false);
            }

            var pending = f.storage.accessSnapshot();
            var continuation = Command.continuation(wolf, closedFlow.flowKey(), closedFlow.leafFrameKey(), closedWindow.windowKey());
            JsonObject input = combatInput(pending, continuation);
            String continuationId = uuid();
            var continued = f.storage.domainCommand(continuationId, pending.epoch(), pending.revision(), "combat-command", input);
            var completed = f.battle().flows().getLast();
            assertEquals(closedFlow.flowKey(), completed.flowKey());
            assertEquals(MovementStatus.COMPLETED, completed.movement().status());
            assertEquals(WOLF_ROUTE.size(), completed.movement().cursor());
            assertEquals(30, completed.movement().spentHalfFeet());
            assertEquals(closedFlow.attacks(), completed.attacks());
            assertEquals(WindowStatus.CONSUMED, completed.windows().getFirst().status());
            assertNull(f.battle().activeFlow());
            assertEquals(wolfPositionBefore + 2, placement(f, wolf).version());
            assertRouteBudgets(f, wolfBefore, fighterBefore, WOLF_ROUTE.getLast(), 30, !attacks);
            assertEquals(Actor.dm(wolf, null), lastRoot(f).actor());
            assertEquals(List.of(), lastRoot(f).rolls());
            var afterContinue = f.storage.accessSnapshot();
            assertEquals(pending.revision() + 1, afterContinue.revision());
            var replay = f.storage.domainCommand(continuationId, pending.epoch(), pending.revision(), "combat-command", input);
            assertTrue(replay.lastCommand().replayed());
            assertEquals(continued.lastCommand().acceptedRevision(), replay.lastCommand().acceptedRevision());
            assertEquals(afterContinue, f.storage.accessSnapshot());
            assertTrue(dice.isEmpty());
        }
    }

    @Test void aHiddenWolfKeepsItsReactionWindowPrivateAfterMonsterSharingIsWithdrawn() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("hidden-wolf-route", dice)) {
            var encounter = wolfMovement(f, dice);
            UUID wolf = encounter.wolf(), fighter = encounter.fighter();
            Seat owner = encounter.owner();
            f.combat(f.battle(), Command.move(wolf, WOLF_ROUTE));
            var flow = f.battle().activeFlow();
            var window = wolfWindow(f, wolf, fighter);
            assertHiddenWolf(f.view(owner), wolf);
            assertHiddenWolf(f.view(encounter.observer()), wolf);

            f.share(ShareKind.MONSTER, wolf, true, owner.member, encounter.observer().member);
            assertPlayerReaction(f, owner, encounter.observer(), wolf, fighter);
            JsonObject issued = f.command(owner, f.option(owner, "借机攻击"));
            f.share(ShareKind.MONSTER, wolf, true, encounter.observer().member);
            var notShared = f.storage.accessSnapshot();
            assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class,
                    () -> f.post(owner, "command", issued)).code());
            assertHiddenWolf(f.view(owner), wolf);
            assertWolfParticipant(f.view(encounter.observer()), "2, 1", true);

            var offer = window.opportunities().getFirst();
            var attack = Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, fighter, offer.allowedItems().getFirst(),
                    flow.flowKey(), flow.leafFrameKey(), window.windowKey(), offer.opportunityKey());
            var pass = Command.reaction(Kind.PASS_REACTION, fighter, null,
                    flow.flowKey(), flow.leafFrameKey(), window.windowKey(), offer.opportunityKey());
            rejectCombat(f, attack, Actor.player(owner.member, fighter), "PLAYER_COMMAND_FORBIDDEN", null);
            rejectCombat(f, pass, Actor.player(owner.member, fighter), "PLAYER_COMMAND_FORBIDDEN", null);
            assertEquals(notShared, f.storage.accessSnapshot());
            assertEquals(flow, f.battle().activeFlow());
            f.combat(f.battle(), pass);
            assertEquals(Actor.dm(fighter, owner.member), lastRoot(f).actor());
            var cleared = f.battle().activeFlow();
            f.combat(f.battle(), Command.continuation(wolf, flow.flowKey(), cleared.leafFrameKey(), window.windowKey()));
            assertEquals(WOLF_ROUTE.getLast(), placement(f, wolf).grid());
            assertTrue(combatant(f, fighter).reactionAvailable());
            assertTrue(dice.isEmpty());
        }
    }

    @Test void readyAttackRequiresCurrentSharingOfBothTriggerAndTarget() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("ready-attack-audience", dice)) {
            UUID fighter = f.character(FIGHTER, "PC");
            UUID sword = f.acquire(fighter, "item.longsword");
            f.equip(fighter, sword, "MAIN_HAND");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter);
            UUID mover = f.wolf("触发预备动作的狼");
            UUID target = f.wolf("预备攻击的目标");
            UUID scene = f.createScene(world);
            dice.add(20, 12, 1);
            f.enterBattle(scene, List.of(new Deployment(fighter, new Position(2, 2), 0),
                    new Deployment(mover, new Position(3, 2), 1), new Deployment(target, new Position(2, 3), 1)));
            var owner = f.approve("预备攻击席");
            f.assign(fighter, owner.member);
            f.share(ShareKind.SCENE, scene, true, owner.member);
            f.takeover(owner);
            var destination = new Position(3, 3);
            var trigger = new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER, mover, destination);
            f.combat(f.battle(), Command.ready(fighter, new ReadyInput(trigger, ReadyResponseKind.ATTACK, target, sword, List.of(), null)));
            f.advanceTo(mover);
            f.combat(f.battle(), Command.move(mover, List.of(destination)));
            var release = readyRelease(f, fighter);
            var player = Actor.player(owner.member, fighter);

            f.share(ShareKind.MONSTER, target, true, owner.member);
            assertPrivateReaction(f.view(owner));
            rejectCombat(f, release, player, "PLAYER_COMMAND_FORBIDDEN", null);
            f.share(ShareKind.MONSTER, mover, true, owner.member);
            assertTrue(f.view(owner).getAsJsonObject("pending").get("own").getAsBoolean());
            var issued = f.command(owner, f.option(owner, "释放准备动作"));
            f.share(ShareKind.MONSTER, target, false, owner.member);
            assertStale(f, owner, issued);
            assertPrivateReaction(f.view(owner));
            rejectCombat(f, release, player, "PLAYER_COMMAND_FORBIDDEN", null);
            rejectCombat(f, Command.reaction(Kind.PASS_REACTION, fighter, null, release.flowKey(), release.leafKey(),
                    release.windowKey(), release.opportunityKey()), player, "PLAYER_COMMAND_FORBIDDEN", null);

            f.share(ShareKind.MONSTER, target, true, owner.member);
            dice.add(1);
            assertReceipt("ACCEPTED", f.post(owner, "command", f.command(owner, f.option(owner, "释放准备动作"))));
            assertEquals(player, lastRoot(f).actor());
            assertEquals(target, f.latestAttack().targetId());
            assertFalse(f.actor(fighter).reactionAvailable());
            assertTrue(dice.isEmpty());
        }
    }

    @Test void readySpellDropsTheReleaseWhenItsCharacterTargetIsUnshared() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("ready-spell-audience", dice)) {
            UUID cleric = f.character("预备施法者", "PC", "cleric"), target = f.character("治疗目标", "NPC");
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, cleric, target);
            UUID mover = f.wolf("预备施法的触发者"), scene = f.createScene(world);
            dice.add(20, 12, 1);
            f.enterBattle(scene, List.of(new Deployment(cleric, new Position(2, 2), 0),
                    new Deployment(mover, new Position(3, 2), 1), new Deployment(target, new Position(2, 3), 0)));
            var owner = f.approve("预备施法席");
            f.assign(cleric, owner.member);
            f.share(ShareKind.SCENE, scene, true, owner.member);
            f.share(ShareKind.MONSTER, mover, true, owner.member);
            f.share(ShareKind.CHARACTER, target, true, owner.member);
            f.takeover(owner);
            var destination = new Position(3, 3);
            var trigger = new ReadyTrigger(TriggerKind.CREATURE_ENTER_CELL_AFTER, mover, destination);
            var spell = new CastInput(f.rules.rule("character.spellcasting", "spellcasting.life_domain"),
                    f.rules.rule("adventure.spell", "spell.cure_wounds"), List.of(target), null);
            f.combat(f.battle(), Command.ready(cleric, new ReadyInput(trigger, ReadyResponseKind.SPELL, null, null, List.of(), spell)));
            f.advanceTo(mover);
            f.combat(f.battle(), Command.move(mover, List.of(destination)));
            var release = readyRelease(f, cleric);
            var issued = f.command(owner, f.option(owner, "释放准备动作"));
            var paidResources = f.card(cleric).resources();
            f.share(ShareKind.CHARACTER, target, false, owner.member);
            assertStale(f, owner, issued);
            assertPrivateReaction(f.view(owner));
            rejectCombat(f, release, Actor.player(owner.member, cleric), "PLAYER_COMMAND_FORBIDDEN", null);

            dice.add(3);
            f.combat(f.battle(), release);
            assertEquals(Actor.dm(cleric, owner.member), lastRoot(f).actor());
            assertEquals(List.of(new CampaignSpaceData.Die(8, 3)), lastRoot(f).rolls());
            assertEquals(paidResources, f.card(cleric).resources());
            assertFalse(f.actor(cleric).reactionAvailable());
            assertTrue(dice.isEmpty());
        }
    }

    @Test void anUnsharedNpcCannotBeTargetedByAPlayerOpportunityAttack() throws Exception {
        var dice = new ScriptedDice();
        try (var f = new Fixture("npc-opportunity-audience", dice)) {
            UUID fighter = f.character(FIGHTER, "PC"), npc = f.character("未授权守卫", "NPC");
            f.acquire(fighter, true);
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, npc), scene = f.createScene(world);
            dice.add(20, 1);
            f.enterBattle(scene, List.of(new Deployment(fighter, new Position(2, 2), 0), new Deployment(npc, new Position(3, 2), 1)));
            var owner = f.approve("借机攻击席");
            f.assign(fighter, owner.member);
            f.share(ShareKind.SCENE, scene, true, owner.member);
            f.takeover(owner);
            f.advanceTo(npc);
            f.combat(f.battle(), Command.move(npc, List.of(new Position(4, 2))));
            var flow = f.battle().activeFlow();
            var window = flow.windows().getFirst();
            var opportunity = window.opportunities().getFirst();
            var attack = Command.reaction(Kind.DECLARE_OPPORTUNITY_ATTACK, fighter, opportunity.allowedItems().getFirst(),
                    flow.flowKey(), flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
            assertPrivateReaction(f.view(owner));
            assertAbsent(f.view(owner), npc, "未授权守卫");
            rejectCombat(f, attack, Actor.player(owner.member, fighter), "PLAYER_COMMAND_FORBIDDEN", null);

            f.share(ShareKind.CHARACTER, npc, true, owner.member);
            assertTrue(f.view(owner).getAsJsonObject("pending").get("own").getAsBoolean());
            assertTrue(labels(f.view(owner)).stream().anyMatch(label -> label.startsWith("借机攻击")));
            assertReceipt("ACCEPTED", f.post(owner, "command", f.command(owner, f.option(owner, "放弃本次反应"))));
            assertEquals(Actor.player(owner.member, fighter), lastRoot(f).actor());
            assertTrue(f.actor(fighter).reactionAvailable());
            assertTrue(dice.isEmpty());
        }
    }

    private static Command readyRelease(Fixture f, UUID actor) {
        var flow = f.battle().activeFlow();
        var window = flow.windows().getFirst();
        var opportunity = window.opportunities().getFirst();
        var option = opportunity.options().getFirst();
        assertEquals(ReactionKind.READY_RELEASE, option.kind());
        return Command.releaseReady(actor, option.readyKey(), flow.flowKey(), flow.leafFrameKey(), window.windowKey(), opportunity.opportunityKey());
    }

    private static void assertPrivateReaction(JsonObject view) {
        var pending = view.getAsJsonObject("pending");
        assertFalse(pending.get("active").getAsBoolean());
        assertFalse(pending.get("own").getAsBoolean());
        assertEquals(List.of(), labels(view));
    }

    @Test void invalidWolfRoutesWriteNothingAndDisengagingSkipsTheFightersReaction() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("wolf-disengage", dice)) {
            var encounter = wolfMovement(f, dice);
            UUID wolf = encounter.wolf(), fighter = encounter.fighter();
            f.share(ShareKind.MONSTER, wolf, true, encounter.owner().member);
            var overSpeed = new ArrayList<>(WOLF_ROUTE);
            overSpeed.addAll(List.of(new Position(5, 0), new Position(6, 0), new Position(7, 0),
                    new Position(8, 0), new Position(9, 0), new Position(9, 1)));
            rejectCombat(f, Command.move(wolf, overSpeed), null, "DOMAIN_REJECTED", "S2_COMBAT_MOVEMENT_ALLOWANCE");
            var outOfBounds = List.of(WOLF_ROUTE.getFirst(), WOLF_ROUTE.get(1), new Position(4, -1));
            rejectCombat(f, Command.move(wolf, outOfBounds), null, "SCENE_GRID_BOUNDS", null);
            assertEquals(WOLF_START, placement(f, wolf).grid());
            assertNull(f.battle().activeFlow());

            Combatant fighterBefore = combatant(f, fighter), wolfBefore = combatant(f, wolf);
            f.combat(f.battle(), Command.action(Kind.DISENGAGE, wolf));
            Combatant disengaged = combatant(f, wolf);
            assertEquals(wolfBefore.actionsRemaining() - 1, disengaged.actionsRemaining());
            assertEquals(wolfBefore.bonusActionsRemaining(), disengaged.bonusActionsRemaining());
            assertTrue(disengaged.disengaged());
            assertEquals(0, disengaged.movementSpentHalfFeet());
            f.combat(f.battle(), Command.move(wolf, WOLF_ROUTE));
            assertNull(f.battle().activeFlow());
            var completed = f.battle().flows().getLast();
            assertTrue(completed.windows().isEmpty());
            assertEquals(MovementStatus.COMPLETED, completed.movement().status());
            assertEquals(30, completed.movement().spentHalfFeet());
            assertRouteBudgets(f, disengaged, fighterBefore, WOLF_ROUTE.getLast(), 30, true);
            assertEquals(List.of(), lastRoot(f).rolls());
            assertEquals(List.of(), labels(f.view(encounter.owner())));
            assertTrue(dice.isEmpty());
        }
    }

    @Test void swappingHiddenOccupancyPreservesThePlayerViewAndCandidateMeaning() throws Exception {
        var dice = new ScriptedDice();
        try (Fixture f = new Fixture("hidden-wolf", dice)) {
            UUID fighter = f.character(FIGHTER, "PC");
            f.acquire(fighter, true);
            UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter);
            UUID wolf = f.wolf(REVEALED_WOLF), hidden = f.wolf(HIDDEN_WOLF), outside = f.wolf(OUTSIDE_WOLF);
            UUID scene = f.createScene(world);
            var pcAtCenter = new Deployment(fighter, new Position(2, 2), 0);
            var wolfAtNorth = new Deployment(wolf, new Position(2, 1), 1);
            Seat first = f.approve("先控制者"), second = f.approve("后控制者");
            f.assign(fighter, first.member);
            f.share(ShareKind.SCENE, scene, true, first.member);
            f.share(ShareKind.MONSTER, wolf, true, first.member);
            f.share(ShareKind.MONSTER, outside, true, first.member);
            f.takeover(first);
            f.takeover(second);

            dice.add(20, 5, 12);
            f.enterBattle(scene, List.of(pcAtCenter, wolfAtNorth, new Deployment(hidden, new Position(3, 2), 1)));
            f.combat(f.battle(), Command.action(Kind.BEGIN_ATTACK, fighter));
            var east = f.view(first);
            assertEquals(List.of(fighter, hidden, wolf), f.battle().initiative().stream().map(Initiative::characterId).toList());
            assertEquals(List.of(FIGHTER, REVEALED_WOLF), participantNames(east));
            assertWolfParticipant(east, "2, 1", false);
            assertAbsent(east, hidden, HIDDEN_WOLF, outside, OUTSIDE_WOLF);
            assertEquals(1, attackLabels(east).size());
            wolfOption(east, "2, 1");
            assertTrue(labels(east).containsAll(List.of("向东移动一格", "向西移动一格")));
            assertFalse(labels(east).contains("向北移动一格"));
            assertHiddenMoveRejected(f, first, east, "向东移动一格");

            f.leaveBattle(world, fighter, wolf, hidden);
            dice.add(20, 5, 12);
            f.enterBattle(scene, List.of(pcAtCenter, wolfAtNorth, new Deployment(hidden, new Position(1, 2), 1)));
            f.combat(f.battle(), Command.action(Kind.BEGIN_ATTACK, fighter));
            var west = f.view(first);
            assertEquals(labels(east), labels(west), "opaque candidate tokens are allowed to change with the revision");
            var eastVisible = east.deepCopy();
            var westVisible = west.deepCopy();
            eastVisible.remove("candidates");
            westVisible.remove("candidates");
            var departureClues = sharedScene(westVisible).remove("observations").getAsJsonArray();
            assertEquals(List.of(object("observer", FIGHTER, "name", REVEALED_WOLF, "position", "2, 1")), departureClues.asList());
            assertEquals(eastVisible, westVisible, "the scene, visible initiative and positions are unchanged");
            assertAbsent(west, hidden, HIDDEN_WOLF, outside, OUTSIDE_WOLF);
            assertHiddenMoveRejected(f, first, west, "向西移动一格");
            assertTrue(dice.isEmpty());

            var beforeWithdrawal = f.command(first, wolfOption(west, "2, 1"));
            f.share(ShareKind.MONSTER, wolf, false, first.member);
            assertStale(f, first, beforeWithdrawal);
            var withdrawn = f.view(first);
            assertAbsent(withdrawn, wolf, REVEALED_WOLF, hidden, HIDDEN_WOLF);
            assertTrue(attackLabels(withdrawn).isEmpty());
            assertTrue(labels(withdrawn).contains("向北移动一格"));

            f.share(ShareKind.MONSTER, wolf, true, first.member, second.member);
            var beforeTransfer = f.command(first, wolfOption(f.view(first), "2, 1"));
            f.assign(fighter, second.member);
            assertStale(f, first, beforeTransfer);
            var formerController = f.view(first);
            assertEquals(0, formerController.getAsJsonArray("cards").size());
            assertTrue(attackLabels(formerController).isEmpty());
            assertTrue(participants(formerController).isEmpty());
            assertEquals(0, formerController.getAsJsonObject("shared").getAsJsonArray("cards").size());
            assertEquals(departureClues, sharedScene(formerController).remove("observations"));
            assertAbsent(formerController, fighter, FIGHTER, wolf, REVEALED_WOLF, hidden, HIDDEN_WOLF);
            var noSceneShare = f.view(second);
            assertCardOwner(noSceneShare, fighter);
            assertEquals(0, noSceneShare.getAsJsonObject("shared").getAsJsonArray("scenes").size());
            assertTrue(attackLabels(noSceneShare).isEmpty());
            assertAbsent(noSceneShare, wolf, REVEALED_WOLF, hidden, HIDDEN_WOLF);
            f.share(ShareKind.SCENE, scene, true, first.member, second.member);
            var newlyShared = f.view(second);
            assertWolfParticipant(newlyShared, "2, 1", false);
            assertNull(sceneClues(newlyShared, "observations"));
            assertEquals(attackLabels(west), attackLabels(newlyShared));
            assertAbsent(newlyShared, hidden, HIDDEN_WOLF, outside, OUTSIDE_WOLF);
            assertTrue(dice.isEmpty());
        }
    }

    private static WolfMovement wolfMovement(Fixture f, ScriptedDice dice) {
        UUID fighter = f.character(FIGHTER, "PC"), watcher = f.character("观察者", "PC");
        f.acquire(fighter, true);
        UUID world = PlayerSpaceFixture.placeAtWorld(f.storage, fighter, watcher);
        UUID wolf = f.wolf(REVEALED_WOLF);
        UUID scene = f.createScene(world);
        dice.add(20, 12, 1);
        f.enterBattle(scene, List.of(new Deployment(fighter, FIGHTER_START, 0),
                new Deployment(wolf, WOLF_START, 1), new Deployment(watcher, new Position(8, 8), 0)));
        assertTrue(dice.isEmpty());
        f.endTurn();
        assertEquals(wolf, f.battle().activeActor());
        assertEquals(1, combatant(f, wolf).actionsRemaining());
        assertEquals(1, combatant(f, wolf).bonusActionsRemaining());
        assertTrue(combatant(f, wolf).reactionAvailable());
        assertTrue(combatant(f, fighter).reactionAvailable());
        Seat owner = f.approve("持剑玩家"), observer = f.approve("观察玩家");
        assertNotEquals(owner.member, observer.member);
        assertNotEquals(owner.token, observer.token);
        f.assign(fighter, owner.member);
        f.assign(watcher, observer.member);
        f.share(ShareKind.SCENE, scene, true, owner.member, observer.member);
        f.takeover(owner);
        f.takeover(observer);
        return new WolfMovement(wolf, fighter, owner, observer);
    }

    private static Window wolfWindow(Fixture f, UUID wolf, UUID fighter) {
        var flow = f.battle().activeFlow();
        assertNotNull(flow);
        assertEquals(1, flow.windows().size());
        var window = flow.windows().getFirst();
        assertEquals(WindowStatus.OPEN, window.status());
        assertEquals(TriggerKind.MOVEMENT_LEAVE_REACH_BEFORE, window.trigger().kind());
        assertEquals(wolf, window.trigger().subjectId());
        assertEquals(WOLF_ROUTE.get(1), window.trigger().position());
        assertEquals(1, window.boundaryIndex());
        assertEquals(1, window.opportunities().size());
        var opportunity = window.opportunities().getFirst();
        assertEquals(fighter, opportunity.actorId());
        assertEquals(flow.leafFrameKey(), opportunity.selectionFrameKey());
        assertEquals(OpportunityStatus.PENDING, opportunity.status());
        assertEquals(List.of(ReactionKind.OPPORTUNITY_ATTACK), opportunity.options().stream().map(ReactionOption::kind).toList());
        return window;
    }

    private static void assertPlayerReaction(Fixture f, Seat owner, Seat observer, UUID wolf, UUID fighter) {
        var visible = f.view(owner);
        assertWolfParticipant(visible, "2, 1", true);
        assertAbsent(visible, wolf, "monster.wolf", "maxHitPoints");
        assertCardOwner(visible, fighter);
        assertPlayerBudget(visible, combatant(f, fighter));
        var pending = visible.getAsJsonObject("pending");
        assertTrue(pending.get("own").getAsBoolean());
        assertTrue(pending.get("description").getAsString().contains(REVEALED_WOLF));
        assertTrue(pending.get("description").getAsString().contains("2, 1"));
        assertEquals(2, labels(visible).size());
        option(visible, "借机攻击");
        option(visible, "放弃本次反应");
        var observation = f.view(observer);
        assertWolfParticipant(observation, "2, 1", true);
        assertAbsent(observation, wolf, fighter, FIGHTER, "monster.wolf");
        assertFalse(observation.getAsJsonObject("pending").get("own").getAsBoolean());
        assertEquals(List.of(), labels(observation));
    }

    private static void assertPlayerBudget(JsonObject view, Combatant combatant) {
        var card = view.getAsJsonArray("cards").get(0).getAsJsonObject();
        var budget = card.getAsJsonObject("turnBudget");
        assertEquals(combatant.actionsRemaining(), budget.get("actionsRemaining").getAsInt());
        assertEquals(combatant.bonusActionsRemaining(), budget.get("bonusActionsRemaining").getAsInt());
        assertEquals(combatant.reactionAvailable(), budget.get("reactionAvailable").getAsBoolean());
        assertEquals(combatant.remainingMovementHalfFeet(card.get("speed").getAsInt()),
                budget.get("movementRemainingHalfFeet").getAsInt());
    }

    private static void assertHiddenWolf(JsonObject view, UUID wolf) {
        assertAbsent(view, wolf, REVEALED_WOLF, "monster.wolf");
        var pending = view.getAsJsonObject("pending");
        assertFalse(pending.get("own").getAsBoolean());
        assertFalse(pending.get("active").getAsBoolean());
        assertEquals(List.of(), labels(view));
    }

    private static void assertRouteBudgets(Fixture f, Combatant wolf, Combatant fighter, Position wolfCell,
            int spent, boolean fighterReaction) {
        var state = f.storage.accessSnapshot().snapshot().domains();
        var battle = CampaignSpaceCommands.currentBattle(state).current();
        var currentWolf = combatant(battle, wolf.characterId());
        var currentFighter = combatant(battle, fighter.characterId());
        assertEquals(wolfCell, currentWolf.position());
        assertEquals(wolfCell, CampaignSpaceCommands.position(state, wolf.characterId()).grid());
        assertEquals(spent, currentWolf.movementSpentHalfFeet());
        assertEquals(wolf.actionsRemaining(), currentWolf.actionsRemaining());
        assertEquals(wolf.bonusActionsRemaining(), currentWolf.bonusActionsRemaining());
        assertEquals(wolf.reactionAvailable(), currentWolf.reactionAvailable());
        assertEquals(FIGHTER_START, currentFighter.position());
        assertEquals(FIGHTER_START, CampaignSpaceCommands.position(state, fighter.characterId()).grid());
        assertEquals(fighter.movementSpentHalfFeet(), currentFighter.movementSpentHalfFeet());
        assertEquals(fighter.actionsRemaining(), currentFighter.actionsRemaining());
        assertEquals(fighter.bonusActionsRemaining(), currentFighter.bonusActionsRemaining());
        assertEquals(fighterReaction, currentFighter.reactionAvailable());
    }

    private static Combatant combatant(Fixture f, UUID id) {
        return combatant(f.battle(), id);
    }

    private static Combatant combatant(Battle battle, UUID id) {
        return battle.combatants().stream().filter(actor -> actor.characterId().equals(id)).findFirst().orElseThrow();
    }

    private static CampaignDomainData.Position placement(Fixture f, UUID id) {
        return CampaignSpaceCommands.position(f.storage.accessSnapshot().snapshot().domains(), id);
    }

    private static CampaignDomainData.Root lastRoot(Fixture f) {
        return f.storage.accessSnapshot().snapshot().domains().roots().getLast();
    }

    private static void rejectCombat(Fixture f, Command command, Actor actor, String code, String message) {
        var before = f.storage.accessSnapshot();
        String request = uuid();
        var input = combatInput(before, command);
        var failure = assertThrows(StorageException.class, () -> f.storage.domainCommand(request, before.epoch(),
                before.revision(), "combat-command", input, actor, access -> {}));
        assertEquals(code, failure.code());
        if (message != null) assertEquals(message, failure.getMessage());
        assertEquals(before, f.storage.accessSnapshot());
        var submitted = actor == null
                ? CampaignParticipationCommands.actualActor(before.snapshot().domains(), "combat-command", input) : actor;
        assertTrue(f.storage.exactDomainReceipt(request, before.runId(), before.revision(), "combat-command", input,
                submitted, access -> {}).isEmpty());
    }

    private static void assertArrowPayment(Fixture f, AttackAttempt attack, Set<UUID> previousArrows) {
        UUID archer = attack.actorId();
        UUID arrow = attack.rangedAttack().ammunitionItemId();
        assertTrue(previousArrows.contains(arrow));
        var remaining = new HashSet<>(previousArrows);
        remaining.remove(arrow);
        assertEquals(remaining, f.arrowIds(archer));
        var child = f.history(archer).events().getLast();
        var root = f.state().roots().getLast();
        var event = f.state().combats().getFirst().events().getLast();
        assertEquals(List.of(new AmmunitionUse(archer, child.before(), child.after(), attack.frameKey(), arrow)),
                event.resolution().ammunitionUses());
        assertEquals(List.of(child.operationId()), root.characterOperations());
        assertEquals(root.characterOperations(), event.characterOperations());
        assertEquals("COMBAT_AMMUNITION_SPENT", child.kind());
        assertEquals(arrow, child.command().equipmentInput().itemId());
        assertEquals(root.operationId(), child.command().combatInput().combatOperationId());
        assertEquals(child.before().version() + 1, child.after().version());
        assertNull(child.healthResult());
        assertEquals(child.before().health(), child.after().health());
    }

    private static void assertPlayerShot(Fixture f, Seat shooter, UUID archer, UUID skeleton, ScriptedDice dice,
            int damageDie, int damage, boolean dropped, int remaining) {
        assertReceipt("ACCEPTED", f.post(shooter, "command", f.command(shooter, f.option(shooter, "开始攻击动作"))));
        var previousArrows = f.arrowIds(archer);
        var request = f.command(shooter, f.option(shooter, "射击 可见骷髅"));
        dice.add(19, 13, damageDie);
        var body = f.post(shooter, "command", request).body();
        assertTrue(dice.isEmpty());
        var receipt = body.getAsJsonObject("receipt");
        assertEquals(Set.of("state", "outcome", "requestId", "label", "attackResult"), receipt.keySet());
        assertEquals("COMPLETED", receipt.get("outcome").getAsString());
        var result = receipt.getAsJsonObject("attackResult");
        assertEquals(Set.of("hit", "damage", "dropped"), result.keySet());
        assertTrue(result.get("hit").getAsBoolean());
        assertEquals(damage, result.get("damage").getAsInt());
        assertEquals(dropped, result.get("dropped").getAsBoolean());
        assertAbsent(receipt, skeleton, "可见骷髅", "armorClass", "hitPoints", "remaining");
        var monster = participants(body.getAsJsonObject("view")).asList().stream().map(JsonElement::getAsJsonObject)
                .filter(row -> row.get("name").getAsString().equals("可见骷髅")).findFirst().orElseThrow();
        assertMonsterParticipantFields(monster, dropped ? "DEAD" : null);
        var attack = f.latestAttack();
        assertEquals(skeleton, attack.targetId());
        assertEquals(13, attack.armorClass());
        assertTrue(attack.disadvantage());
        assertEquals(13, attack.selectedD20());
        assertEquals(new RangedAttackEvidence(85, 80, 320, false, attack.rangedAttack().ammunitionItemId()), attack.rangedAttack());
        assertEquals(List.of(new CampaignSpaceData.Die(20, 19), new CampaignSpaceData.Die(20, 13),
                new CampaignSpaceData.Die(6, damageDie)), f.state().roots().getLast().rolls());
        assertArrowPayment(f, attack, previousArrows);
        assertEquals(remaining, f.monster(skeleton).hitPoints());
        assertEquals(dropped, f.monster(skeleton).dead());
        var committed = f.storage.accessSnapshot();
        assertEquals(receipt, f.post(shooter, "receipt", receiptIdentity(request)).body().get("receipt"));
        assertStale(f, shooter, request);
        assertEquals(committed, f.storage.accessSnapshot());
    }

    private static void assertForgedArrowsRejected(Fixture f) {
        var before = f.storage.accessSnapshot();
        var codec = new CampaignCodec();
        byte[] original = codec.encode(new CampaignData.Document(uuid(), before.snapshot()));
        var forged = CampaignJson.read(original);
        var history = forged.getAsJsonObject("domains").getAsJsonArray("combats").get(0).getAsJsonObject();
        var resolution = history.getAsJsonArray("events").asList().getLast().getAsJsonObject().getAsJsonObject("resolution");
        var use = resolution.getAsJsonArray("ammunitionUses").get(0).getAsJsonObject();
        use.addProperty("itemId", uuid());
        var integrity = forged.remove("integrity").getAsJsonObject();
        integrity.addProperty("digest", CampaignJson.digest(CampaignCodec.FILE_DIGEST_DOMAIN, CampaignJson.canonical(forged)));
        forged.add("integrity", integrity);
        assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                () -> codec.decode(CampaignJson.canonical(forged))).code());
    }

    private static JsonObject combatInput(CampaignStorageService.AccessSnapshot access, Command command) {
        var state = access.snapshot().domains();
        var current = CampaignSpaceCommands.currentBattle(state).current();
        var input = object("combatId", current.combatId().toString(), "combatVersion", Long.toString(current.version()));
        input.add("focus", CampaignSpaceCommands.focusPayload(state));
        input.add("command", CampaignDomainCodec.toJson(command));
        return input;
    }

    private static void finishAndOpen(Fixture f) throws Exception {
        finishAndOpen(f, List.of());
    }

    private static void finishAndOpen(Fixture f, List<byte[]> forgedFiles) throws Exception {
        var before = f.storage.accessSnapshot();
        String manual = f.storage.save(uuid(), before.epoch(), before.revision()).fileKey();
        String ended = f.storage.end(uuid(), before.epoch(), before.revision()).fileKey();
        assertEquals("IDLE", f.storage.status().state());
        var codec = new CampaignCodec();
        assertEquals(before.snapshot(), codec.decode(Files.readAllBytes(f.storage.savedFile(manual))).snapshot());
        assertEquals(before.snapshot(), codec.decode(Files.readAllBytes(f.storage.savedFile(ended))).snapshot());
        if (!forgedFiles.isEmpty()) {
            var legitimateFiles = f.storage.savedCampaigns();
            for (byte[] forged : forgedFiles) {
                assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> f.storage.importFile(forged)).code());
                assertEquals("IDLE", f.storage.status().state());
                assertEquals(legitimateFiles, f.storage.savedCampaigns());
            }
        }
        f.storage.open(ended);
        var reopened = f.storage.accessSnapshot();
        assertNotEquals(before.runId(), reopened.runId());
        assertEquals(before.snapshot(), reopened.snapshot());
    }

    private static Strike strike(Fixture f, Seat seat, UUID fighter, UUID wolf,
            boolean hit, int damage, int remaining, AttackStatus status) {
        var begun = f.post(seat, "command", f.command(seat, f.option(seat, "开始攻击动作")));
        assertReceipt("ACCEPTED", begun);
        var begunView = begun.body().getAsJsonObject("view");
        assertEquals(2, attackLabels(begunView).size());
        var north = wolfOption(begunView, "2, 1");
        var west = wolfOption(begunView, "1, 2");
        assertNotEquals(north.get("label"), west.get("label"));
        var command = f.command(seat, north);
        var before = f.storage.accessSnapshot();
        var response = f.post(seat, "command", command).body();
        var receipt = response.getAsJsonObject("receipt");
        assertEquals("ACCEPTED", receipt.get("state").getAsString());
        if (status == AttackStatus.DAMAGE_PENDING_OUTCOME) {
            assertEquals(Set.of("state", "outcome", "requestId", "label"), receipt.keySet());
            assertEquals("WAITING", receipt.get("outcome").getAsString());
        } else {
            assertEquals(Set.of("state", "outcome", "requestId", "label", "attackResult"), receipt.keySet());
            assertEquals("COMPLETED", receipt.get("outcome").getAsString());
            var expected = new JsonObject();
            expected.addProperty("hit", hit);
            expected.addProperty("damage", damage);
            expected.addProperty("dropped", false);
            assertEquals(expected, receipt.get("attackResult"));
            assertEquals(Integer.toString(damage), receipt.getAsJsonObject("attackResult").get("damage").toString());
        }
        assertAbsent(receipt, wolf, REVEALED_WOLF, HIDDEN_WOLF, "armorClass", "hitPoints");
        var view = response.getAsJsonObject("view");
        assertWolfParticipant(view, "2, 1", false);
        assertAbsent(view, wolf, HIDDEN_WOLF, "monster.wolf");

        var root = assertOnePlayerCombatRoot(f, seat, fighter, command, before);
        var attack = f.battle().flows().getLast().attacks().getFirst();
        assertEquals(wolf, attack.targetId());
        assertEquals(status, attack.status());
        assertEquals(hit, attack.hit());
        assertEquals(damage, attack.damageAmount());
        assertEquals(13, attack.armorClass());
        assertEquals(hit ? List.of(20, 8) : List.of(20), root.rolls().stream().map(CampaignSpaceData.Die::sides).toList());
        assertEquals(remaining, f.monster(wolf).hitPoints());
        return new Strike(command, receipt);
    }

    private static CampaignDomainData.Root assertOnePlayerCombatRoot(Fixture f, Seat seat, UUID actor,
            JsonObject command, CampaignStorageService.AccessSnapshot before) {
        var after = f.storage.accessSnapshot();
        assertEquals(before.revision() + 1, after.revision());
        var roots = after.snapshot().domains().roots();
        assertEquals(before.snapshot().domains().roots().size() + 1, roots.size());
        var root = roots.getLast();
        assertEquals(command.get("requestId").getAsString(), root.operationId().toString());
        assertEquals(Actor.player(seat.member, actor), root.actor());
        assertEquals(1, roots.stream().filter(event -> event.operationId().equals(root.operationId())).count());
        return root;
    }

    private static void assertHiddenMoveRejected(Fixture f, Seat seat, JsonObject view, String direction) {
        var command = f.command(seat, option(view, direction));
        var before = f.storage.accessSnapshot();
        var failure = assertThrows(PlayerGatewayException.class, () -> f.post(seat, "command", command));
        assertEquals("PLAYER_COMMAND_REJECTED", failure.code());
        assertEquals(409, failure.status());
        assertEquals(failure.code(), failure.getMessage());
        var after = f.storage.accessSnapshot();
        assertEquals(before.revision(), after.revision());
        assertEquals(before.snapshot(), after.snapshot(), "rejection leaves positions, clocks, dice and roots intact");
        assertReceipt("UNVERIFIED", f.post(seat, "receipt", receiptIdentity(command)));
    }

    private static void assertStale(Fixture f, Seat seat, JsonObject command) {
        var before = f.storage.accessSnapshot();
        assertEquals("PLAYER_VIEW_EXPIRED", assertThrows(PlayerGatewayException.class, () -> f.post(seat, "command", command)).code());
        assertEquals(before, f.storage.accessSnapshot());
    }

    private static JsonObject publicScene(JsonObject view) {
        var scenes = view.getAsJsonObject("shared").getAsJsonArray("scenes");
        assertEquals(1, scenes.size());
        var scene = scenes.get(0).getAsJsonObject();
        assertEquals(SCENE, scene.get("name").getAsString());
        return scene;
    }

    private static JsonArray participants(JsonObject view) {
        return publicScene(view).getAsJsonArray("participants");
    }

    private static List<String> participantNames(JsonObject view) {
        return participants(view).asList().stream().map(row -> row.getAsJsonObject().get("name").getAsString()).toList();
    }

    private static void assertWolfParticipant(JsonObject view, String position, boolean current) {
        assertWolfParticipant(view, position, current, null);
    }

    private static void assertWolfParticipant(JsonObject view, String position, boolean current, String condition) {
        var wolf = participants(view).asList().stream().map(JsonElement::getAsJsonObject)
                .filter(row -> REVEALED_WOLF.equals(row.get("name").getAsString()))
                .filter(row -> position.equals(row.get("position").getAsString())).findFirst().orElseThrow();
        assertMonsterParticipantFields(wolf, condition);
        assertEquals(current, wolf.get("current").getAsBoolean());
        assertEquals(0, view.getAsJsonObject("shared").getAsJsonArray("cards").size());
    }

    private static void assertMonsterParticipantFields(JsonObject monster, String condition) {
        assertEquals(condition == null ? Set.of("name", "position", "current")
                : Set.of("name", "position", "current", "condition"), monster.keySet());
        if (condition != null) assertEquals(condition, monster.get("condition").getAsString());
    }

    private static void assertCardOwner(JsonObject view, UUID character) {
        var cards = view.getAsJsonArray("cards");
        assertEquals(1, cards.size());
        assertEquals(character.toString(), cards.get(0).getAsJsonObject().get("id").getAsString());
    }

    private static void assertAbsent(JsonObject result, Object... privateValues) {
        for (Object value : privateValues)
            assertFalse(result.toString().contains(value.toString()), () -> "Player result disclosed " + value);
    }

    private static List<String> labels(JsonObject view) {
        return view.getAsJsonArray("candidates").asList().stream().map(row -> row.getAsJsonObject().get("label").getAsString()).sorted().toList();
    }

    private static List<String> attackLabels(JsonObject view) {
        return labels(view).stream().filter(label -> label.startsWith("攻击 ")).toList();
    }

    private static List<String> shotLabels(JsonObject view) {
        return labels(view).stream().filter(label -> label.startsWith("射击 ")).toList();
    }

    private static JsonObject wolfOption(JsonObject view, String position) {
        var matches = attackLabels(view).stream()
                .filter(label -> label.startsWith("攻击 " + REVEALED_WOLF) && label.contains(position)).toList();
        assertEquals(1, matches.size(), () -> "Expected one attack against the wolf at " + position);
        return option(view, matches.getFirst());
    }

    private static JsonObject option(JsonObject view, String label) {
        return view.getAsJsonArray("candidates").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(option -> option.get("label").getAsString().startsWith(label)).findFirst()
                .orElseThrow(() -> new AssertionError("Expected current legal option: " + label));
    }

    private record WolfMovement(UUID wolf, UUID fighter, Seat owner, Seat observer) { }

    private record Strike(JsonObject command, JsonObject receipt) { }

    private static final class ScriptedDice implements IntUnaryOperator {
        private final Queue<Integer> rolls = new ArrayDeque<>();
        void add(Integer... values) { rolls.addAll(List.of(values)); }
        boolean isEmpty() { return rolls.isEmpty(); }
        @Override public int applyAsInt(int sides) {
            Integer roll = rolls.poll();
            assertNotNull(roll, "Unexpected live d" + sides);
            assertTrue(roll >= 1 && roll <= sides, "Invalid scripted d" + sides);
            return roll;
        }
    }

    private final class Fixture implements AutoCloseable {
        final CampaignStorageService storage;
        final MutableClock clock = new MutableClock();
        final PlayerGatewayService gateway;
        final CampaignRuleContext rules;
        String invitation;
        Fixture(String name) throws Exception {
            this(name, ignored -> { });
        }
        Fixture(String name, CampaignStorageService.FaultInjector faults) throws Exception {
            this(new CampaignStorageService(PlayerParticipationAcceptanceTest.this.temporary.resolve(name), faults), false);
        }
        Fixture(String name, ScriptedDice dice) throws Exception {
            this(name, dice, ignored -> { });
        }
        Fixture(String name, ScriptedDice dice, CampaignStorageService.FaultInjector faults) throws Exception {
            this(new CampaignStorageService(PlayerParticipationAcceptanceTest.this.temporary.resolve(name), faults, dice), true);
        }
        private Fixture(CampaignStorageService storage, boolean deliveredRules) throws Exception {
            this(storage, deliveredRules, null);
        }
        private Fixture(CampaignStorageService storage, byte[] pack) throws Exception {
            this(storage, false, pack);
        }
        private Fixture(CampaignStorageService storage, boolean deliveredRules, byte[] pack) throws Exception {
            this.storage = storage;
            if (pack != null) storage.loadPack(pack);
            else if (deliveredRules) CampaignWolfBiteIntegrationTest.createWithDeliveredRules(storage, "玩家怪物验收");
            else CampaignRuleFixtures.create(storage, "玩家边界验收");
            rules = storage.accessSnapshot().snapshot().domains().material().restore();
            gateway = new PlayerGatewayService(storage, clock); invitation = host("invite", object()).get("invitation").getAsString();
        }
        JsonObject host(String action, JsonObject input) { var current = storage.current(); return gateway.hostCommand(action, input, uuid(), current.epoch(), current.revision()); }
        CampaignStorageService.CampaignView send(String action, JsonObject input) { return PlayerSpaceFixture.send(storage, action, input); }
        Seat approve(String name) { return approve(name, null); }
        Seat approve(String name, UUID existing) {
            var anonymous = gateway.read(null, null, true);
            gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "join", object("invitation", invitation, "nickname", name), null);
            host("approve", object("applicationId", csrf(anonymous), "memberId", existing == null ? "" : existing.toString()));
            var approved = gateway.read(anonymous.sessionToken(), null, false); return new Seat(approved);
        }
        PlayerGatewayException rejectedJoin(String code) {
            var anonymous = gateway.read(null, null, true);
            return assertThrows(PlayerGatewayException.class, () -> gateway.post(anonymous.sessionToken(), csrf(anonymous), null, "join", object("invitation", code, "nickname", "尚未核对"), null));
        }
        JsonObject read(Seat seat) { return gateway.read(seat.token, seat.connection, false).body(); }
        JsonObject view(Seat seat) { return read(seat).getAsJsonObject("view"); }
        PlayerGatewayService.Reply post(Seat seat, String action, JsonObject input) { return gateway.post(seat.token, seat.csrf, seat.connection, action, input, null); }
        void takeover(Seat seat) { seat.connection = post(seat, "takeover", object()).body().get("connectionId").getAsString(); }
        JsonObject option(Seat seat, String label) { return PlayerParticipationAcceptanceTest.option(view(seat), label); }
        JsonObject command(Seat seat, JsonObject option) { return object("connectionId", seat.connection, "candidateId", option.get("id").getAsString(), "precondition", option.get("precondition").getAsString(), "requestId", uuid()); }
        UUID character(String name, String kind) { return character(name, kind, "fighter"); }
        UUID character(String name, String kind, String classKey) {
            var input = object("name", name, "kind", kind, "classKey", classKey, "backgroundKey", "acolyte");
            return UUID.fromString(send("character-create",
                    CampaignRuleFixtures.chooseTemplateStyle(rules, classKey, input)).lastCommand().subjectId());
        }
        UUID manual(String name, String kind) { send("manual-create", object("name", name, "kind", kind, "template", "blank")); return storage.accessSnapshot().snapshot().domains().manual().characters().stream().filter(character -> character.current().name().equals(name)).findFirst().orElseThrow().id(); }
        UUID wolf(String name) { return monster(name, "monster.wolf"); }
        UUID monster(String name, String ruleKey) {
            var input = object("name", name);
            input.add("monster", CampaignDomainCodec.toJson(rules.rule("adventure.monster", ruleKey)));
            return UUID.fromString(send("monster-create", input).lastCommand().subjectId());
        }
        CampaignSpaceData.Monster monster(UUID id) {
            return storage.accessSnapshot().snapshot().domains().space().monsters().stream()
                    .filter(monster -> monster.id().equals(id)).findFirst().orElseThrow();
        }
        UUID createScene(UUID world) { return createScene(world, "10", "10"); }
        UUID createScene(UUID world, String width, String height) {
            return UUID.fromString(send("scene-create", object("name", SCENE, "nodeId", world.toString(), "width", width,
                    "height", height, "resolution", "RULES")).lastCommand().subjectId());
        }
        void enterBattle(UUID scene, List<Deployment> placements) {
            enterBattle(scene, placements.getFirst().characterId(), placements);
        }
        void enterBattle(UUID scene, UUID initiator, List<Deployment> placements) {
            enterScene(scene, placements);
            var roster = placements.stream().map(Deployment::characterId).toList();
            combat(battle(), Command.reenter(initiator, roster));
            assertEquals(roster.getFirst(), battle().activeActor());
        }
        void enterScene(UUID scene, List<Deployment> placements) {
            var state = storage.accessSnapshot().snapshot().domains();
            var subjects = new JsonArray();
            for (var placement : placements) {
                var old = CampaignSpaceCommands.position(state, placement.characterId());
                subjects.add(object("id", placement.characterId().toString(), "version", Long.toString(old.version()),
                        "x", Integer.toString(placement.position().x()), "y", Integer.toString(placement.position().y()),
                        "side", Integer.toString(placement.side())));
            }
            var input = object("sceneId", scene.toString());
            input.add("subjects", subjects);
            send("scene-enter", input);
        }
        void leaveBattle(UUID world, UUID... actors) {
            var battle = battle();
            combat(battle, Command.action(Kind.END_COMBAT, battle.activeActor()));
            var state = storage.accessSnapshot().snapshot().domains();
            var subjects = new JsonArray();
            for (UUID actor : actors) {
                var old = CampaignSpaceCommands.position(state, actor);
                subjects.add(object("id", actor.toString(), "version", Long.toString(old.version())));
            }
            var input = object();
            input.add("subjects", subjects);
            send("scene-leave", input);
            PlayerSpaceFixture.focus(storage, CampaignSpaceData.Ref.world(world));
        }
        void endTurn() {
            var current = battle();
            combat(current, Command.action(Kind.END_TURN, current.activeActor()));
        }
        void advanceTo(UUID actor) {
            int remaining = battle().initiative().size();
            while (!actor.equals(battle().activeActor()) && remaining-- > 0) endTurn();
            assertEquals(actor, battle().activeActor());
        }
        void assign(UUID pc, UUID member) { var control = storage.accessSnapshot().snapshot().domains().participation().control(pc); host("control", object("payload", object("characterId", pc.toString(), "memberId", member.toString(), "controlVersion", control == null ? "0" : Long.toString(control.version())).toString())); }
        void permit(UUID pc) {
            UUID node = PlayerSpaceFixture.placeAtWorld(storage, pc);
            long version = storage.accessSnapshot().snapshot().domains().participation().exploration().stream().filter(permission -> permission.characterId().equals(pc)).mapToLong(Exploration::version).findFirst().orElse(0);
            JsonObject input = object("characterId", pc.toString(), "permissionVersion", Long.toString(version)); input.addProperty("sceneId", node.toString()); input.addProperty("active", true);
            JsonArray actions = new JsonArray(); actions.add("CHARACTER_COMMAND"); input.add("actions", actions); host("exploration", object("payload", input.toString()));
        }
        void allowExplorationMove(UUID pc, UUID scene) {
            long version = state().participation().exploration().stream().filter(permission -> permission.characterId().equals(pc))
                    .mapToLong(Exploration::version).findFirst().orElse(0);
            var input = object("characterId", pc.toString(), "permissionVersion", Long.toString(version), "sceneId", scene.toString());
            input.addProperty("active", true);
            var actions = new JsonArray();
            actions.add("EXPLORATION_MOVE");
            input.add("actions", actions);
            host("exploration", object("payload", input.toString()));
        }
        void share(ShareKind kind, UUID subject, boolean active, UUID... members) {
            var previous = storage.accessSnapshot().snapshot().domains().participation().shares().stream().filter(share -> share.kind() == kind && share.subjectId().equals(subject)).findFirst().orElse(null);
            JsonObject input = object("shareVersion", previous == null ? "0" : Long.toString(previous.version()), "kind", kind.name(), "subjectId", subject.toString());
            input.add("shareId", previous == null ? JsonNull.INSTANCE : new JsonPrimitive(previous.id().toString()));
            var audience = Arrays.stream(members).sorted(Comparator.comparing(UUID::toString)).toList();
            input.add("audience", CampaignDomainCodec.toJson(new Audience(members.length == 0 ? AudienceKind.ALL : AudienceKind.SPECIFIC, audience)));
            input.addProperty("active", active);
            host("share", object("payload", input.toString()));
        }
        void acquire(UUID pc, boolean equip) {
            UUID item = acquire(pc, "item.longsword");
            if (equip) equip(pc, item, "MAIN_HAND");
        }
        UUID acquire(UUID pc, String ruleKey) {
            var input = new Schema2CharacterRuntime.EquipmentInput(UUID.randomUUID(), rules.rule("equipment.item", ruleKey), "CARRIED", "主持准备");
            return UUID.fromString(equipment(pc, "ITEM_ACQUIRED", input).lastCommand().requestId());
        }
        void equip(UUID pc, UUID item, String location) {
            equipment(pc, "ITEM_EQUIPPED", new Schema2CharacterRuntime.EquipmentInput(item, null, location, "主持准备"));
        }
        CampaignStorageService.CampaignView equipment(UUID pc, String kind, Schema2CharacterRuntime.EquipmentInput input) {
            return characterCommand(pc, new Schema2CharacterRuntime.Command(kind, null, 0, null, null, null,
                    Schema2CharacterRuntime.GrowthChoices.EMPTY, null, null, input, null));
        }
        CampaignStorageService.CampaignView characterCommand(UUID pc, Schema2CharacterRuntime.Command command) {
            JsonObject input = characterInput(pc);
            input.add("command", CampaignDomainCodec.toJson(command));
            return send("character-command", input);
        }
        JsonObject characterInput(UUID pc) { return object("characterId", pc.toString(), "characterVersion", Long.toString(card(pc).version())); }
        CampaignDomainData.State state() { return storage.accessSnapshot().snapshot().domains(); }
        Schema2CharacterRuntime.History history(UUID id) {
            return state().characters().stream().filter(character -> character.id().equals(id)).findFirst().orElseThrow().history();
        }
        Schema2CharacterRuntime.State card(UUID id) { return history(id).current(); }
        long wizardSlots(UUID wizard) {
            return card(wizard).resources().stream().filter(resource -> resource.identity().ruleKey().equals("resource.wizard.slot1"))
                    .findFirst().orElseThrow().current();
        }
        Set<UUID> arrowIds(UUID archer) {
            Set<UUID> result = new HashSet<>();
            for (var item : card(archer).equipment()) {
                if (!item.item().ruleKey().equals("item.arrow")) continue;
                assertEquals("CARRIED", item.location());
                result.add(item.itemId());
            }
            return result;
        }
        JsonObject check(UUID pc) {
            JsonObject input = characterInput(pc); input.add("command", CampaignDomainCodec.toJson(new Schema2CharacterRuntime.Command("CHECK_RESOLVED", null, 0, null, null, null, Schema2CharacterRuntime.GrowthChoices.EMPTY, null,
                    new Schema2CharacterRuntime.CheckInput(rules.rule("adventure.check", "check.srd2014"), "ABILITY", "ability.strength", null, 10, false, false, "固定验收检定")))); return input;
        }
        void combat(Battle previous, Command command) { PlayerSpaceFixture.combat(storage, previous, command); }
        Battle battle() { return state().combats().getFirst().current(); }
        Battle focusedBattle() { return CampaignSpaceCommands.currentBattle(state()).current(); }
        Combatant actor(UUID id) {
            return battle().combatants().stream().filter(actor -> actor.characterId().equals(id)).findFirst().orElseThrow();
        }
        AttackAttempt latestAttack() {
            return battle().flows().reversed().stream().flatMap(flow -> flow.attacks().reversed().stream()).findFirst().orElseThrow();
        }
        @Override public void close() throws Exception { storage.close(); }
    }
    private static final class Seat {
        final String token, csrf, device; final UUID member; String connection;
        Seat(PlayerGatewayService.Reply approved) { token = approved.sessionToken(); csrf = csrf(approved); device = approved.deviceToken(); member = UUID.fromString(approved.body().getAsJsonObject("session").get("playerKey").getAsString()); }
    }
    private static final class MutableClock extends Clock {
        private Instant current = Instant.parse("2026-11-04T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { if (!zone.equals(ZoneOffset.UTC)) throw new IllegalArgumentException("Fixture clock uses UTC"); return this; }
        @Override public Instant instant() { return current; }
        void setMillis(long value) { current = Instant.ofEpochMilli(value); }
        void advanceSeconds(long seconds) { current = current.plusSeconds(seconds); }
    }
    private static void assertReceipt(String expected, PlayerGatewayService.Reply reply) {
        assertEquals(expected, reply.body().getAsJsonObject("receipt").get("state").getAsString());
    }
    private static JsonObject closureIdentity(JsonObject command, JsonObject option) {
        JsonObject id = receiptIdentity(command);
        id.add("receiptKey", option.get("receiptKey"));
        return id;
    }
    private static JsonObject receiptIdentity(JsonObject command) { return object("requestId", command.get("requestId").getAsString(), "candidateId", command.get("candidateId").getAsString(), "precondition", command.get("precondition").getAsString()); }
    private static String csrf(PlayerGatewayService.Reply reply) { return reply.body().getAsJsonObject("session").get("csrf").getAsString(); }
    private static String uuid() { return UUID.randomUUID().toString(); }
    private static JsonObject object(String... values) { JsonObject result = new JsonObject(); for (int i = 0; i < values.length; i += 2) result.addProperty(values[i], values[i + 1]); return result; }
}
