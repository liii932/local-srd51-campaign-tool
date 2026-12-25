package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;

import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.HistorySequence;
import com.dndtool.service.Schema2PreparationIdentity;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2MeleeControlRules;
import com.google.gson.*;
import java.util.*;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import static com.dndtool.service.storage.CampaignDomainData.*;
import com.dndtool.service.storage.CampaignDomainData.Character;

/** Validated application commands. All results remain private until the caller commits the common transaction. */
public final class CampaignDomainCommands {
    private final CampaignDomainEngine engine = new CampaignDomainEngine(CampaignJournal.CHECKPOINTS);
    private final CampaignSpaceCommands spaces = new CampaignSpaceCommands(engine);
    private List<Root> measured;
    private long tailBytes;
    /** Bind actor and intent before receipt lookup. The action stays deferred until all gates pass. */
    record Submission(String intent, Supplier<State> operation) {
        State execute() { return operation.get(); }
    }

    Submission bind(CampaignData.Snapshot snapshot, String action, JsonObject input, UUID operationId, long revision,
            IntUnaryOperator dice, CampaignParticipationData.Actor requested) {
        var actor = requested == null ? CampaignParticipationCommands.actualActor(snapshot.domains(), action, input) : requested;
        if (requested != null) CampaignParticipationCommands.validateActor(snapshot.domains(), action, input, actor);
        var intent = intent(revision, action, input, actor);
        return new Submission(intent.digest(), () -> execute(snapshot, action, input, operationId, revision, intent, dice, actor,
                CampaignDomainValidation.retainedEventOperations(snapshot.domains())));
    }

    private record Intent(String request, String digest) { }

    private static Intent intent(long revision, String action, JsonObject input, CampaignParticipationData.Actor actor) {
        var request = new String(CampaignJson.canonical(input), java.nio.charset.StandardCharsets.UTF_8);
        return new Intent(request, CampaignJson.commandIntent("DOMAIN_COMMAND", revision, action, request,
                CampaignDomainCodec.text(actor)));
    }

    static String domainIntent(long revision, String action, JsonObject input, CampaignParticipationData.Actor actor) {
        return intent(revision, action, input, actor).digest();
    }

    /** Standalone scenarios continue the current run. Storage binds its own revision, including zero on reopen. */
    public State apply(CampaignData.Snapshot snapshot, String action, JsonObject input, UUID operationId, IntUnaryOperator dice) {
        return apply(snapshot, action, input, operationId, dice, null);
    }
    public State apply(CampaignData.Snapshot snapshot, String action, JsonObject input, UUID operationId,
            IntUnaryOperator dice, CampaignParticipationData.Actor actor) {
        long revision = snapshot.history().isEmpty() ? 0 : snapshot.history().getLast().revision() + 1;
        var after = bind(snapshot, action, input, operationId, revision, dice, actor).execute();
        if (!needsCut(snapshot.history(), after.roots())) return after;
        var result = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), after);
        return CampaignDomainValidation.validate(result, null, this).domains();
    }

    // Standalone rule scenarios have no storage coordinator to roll over their live histories.
    private synchronized boolean needsCut(List<Root> before, List<Root> after) {
        if (measured != before) {
            tailBytes = 0;
            for (Root root : HistorySequence.active(before)) tailBytes += CampaignDomainCodec.encode(root).length + 1;
        }
        tailBytes += CampaignDomainCodec.encode(after.getLast()).length + 1;
        measured = after;
        return CampaignVolumes.full(HistorySequence.active(after).size(), tailBytes);
    }

    /** Only the contiguous replay path can extend an index instead of inspecting a fresh input. */
    final class Replay {
        private final Set<UUID> operations;
        private CampaignData.Snapshot current;

        Replay(CampaignData.Snapshot base) {
            current = base;
            operations = CampaignDomainValidation.retainedEventOperations(base.domains());
        }

        void checkpoint(CampaignData.Snapshot sealed) {
            current = sealed;
        }

        State advance(Root root, JsonObject input, IntUnaryOperator dice) {
            CampaignParticipationCommands.validateActor(current.domains(), root.kind(), input, root.actor());
            if (root.revision() != 0 && (current.history().isEmpty()
                    || root.revision() != current.history().getLast().revision() + 1))
                throw CampaignJson.bad("Discontinuous run revision");
            var intent = intent(root.revision(), root.kind(), input, root.actor());
            if (!intent.digest().equals(root.intent())) throw CampaignJson.bad("Root intent differs from the original request");
            var checked = execute(current, root.kind(), input, root.operationId(), root.revision(), intent, dice, root.actor(), operations);
            if (!checked.roots().getLast().equals(root))
                throw CampaignJson.bad("Root result differs from its exact intent, prefix and original dice");
            // A scene event shares the root ID. All character children are recorded by characterOperations.
            operations.add(root.operationId());
            operations.addAll(root.characterOperations());
            current = new CampaignData.Snapshot(current.campaignId(), current.name(), checked);
            return checked;
        }
    }

    private State execute(CampaignData.Snapshot snapshot, String action, JsonObject supplied, UUID operationId,
            long revision, Intent intent, IntUnaryOperator random, CampaignParticipationData.Actor actor, Set<UUID> retainedOperations) {
        State before = snapshot.domains();
        List<CampaignSpaceData.Die> rolls = new ArrayList<>();
        IntUnaryOperator dice = sides -> { int value = random.applyAsInt(sides); rolls.add(new CampaignSpaceData.Die(sides, value)); return value; };
        CampaignVolumes.requireNextRoot(before);
        if (retainedOperations.contains(operationId)) throw new StorageException("IDEMPOTENCY_CONFLICT", "This business identity already belongs to retained history");
        JsonObject input = CampaignSpaceCommands.input(before, action, supplied);
        CampaignParticipationCommands.requireExecutionPermission(before, action, input, actor);
        var context = before.material().restore();
        var material = context.projection();
        List<Character> characters = new ArrayList<>(before.characters());
        var combats = new ArrayList<>(before.combats()); var nodes = new ArrayList<>(before.nodes());
        var positions = new ArrayList<>(before.positions()); var items = new ArrayList<>(before.items());
        var manual = before.manual(); var participation = before.participation();
        var space = before.space();
        UUID subject = UUID.fromString(snapshot.campaignId()), combatId = null; String oldText = "", newText = "";
        if (CampaignSpaceCommands.ACTIONS.contains(action)) {
            var result = spaces.resolve(snapshot, action, input, operationId, dice, retainedOperations);
            var changed = result.state(); subject = result.subject(); combatId = result.combatId();
            characters = new ArrayList<>(changed.characters()); combats = new ArrayList<>(changed.combats());
            positions = new ArrayList<>(changed.positions()); space = changed.space();
        } else switch (action) {
            case "member-add", "member-update", "control-set", "share-set", "exploration-set" -> {
                var result = CampaignParticipationCommands.resolve(before, action, input, operationId, UUID.fromString(snapshot.campaignId()));
                participation = result.state(); subject = result.subjectId(); newText = CampaignDomainCodec.text(result.audit());
            }
            case CampaignClues.RETELL -> {
                subject = operationId;
                newText = CampaignDomainCodec.text(CampaignClues.retell(before, input));
            }
            case CampaignClues.WITHDRAW -> subject = CampaignClues.withdraw(before, input);
            case "manual-create", "manual-profile", "manual-field", "manual-class", "manual-proficiency", "manual-item", "manual-check" -> {
                var result = CampaignManualCommands.execute(before, CampaignManualCommands.parse(action, input), operationId, dice);
                manual=result.state().manual();positions=new ArrayList<>(result.state().positions());items=new ArrayList<>(result.state().items());
                subject=result.subjectId();newText=CampaignDomainCodec.text(result.audit());
            }
            case "character-create" -> {
                List<String> fields = new ArrayList<>(List.of("name", "kind", "classKey", "backgroundKey"));
                if (input.has("raceKey") || input.has("subraceKey")) fields.add("raceKey");
                if (input.has("subraceKey")) fields.add("subraceKey");
                if (input.has("cantripKeys")) fields.add("cantripKeys");
                if (input.has("fightingStyleKey")) fields.add("fightingStyleKey");
                if (input.has("skillKeys")) fields.add("skillKeys");
                if (input.has("expertiseKeys")) fields.add("expertiseKeys");
                CampaignJson.fields(input, fields.toArray(String[]::new));
                if (characters.size() >= 16) throw new StorageException("CAPACITY", "Campaign roster is full");
                String name = CampaignJson.name(s(input, "name")), kind = s(input, "kind"), classKey = s(input, "classKey");
                if (!Set.of("PC", "NPC").contains(kind)) throw CampaignJson.bad("Unsupported character kind");
                subject = child(operationId, "character");
                Schema2PreparationIdentity identity = characters.isEmpty() ? new Schema2PreparationIdentity(child(operationId, "rule-run"), child(operationId, "rule-snapshot")) : characters.getFirst().initial().character().identity();
                var initial = context.initialPlan(UUID.fromString(snapshot.campaignId()), subject, identity, classKey,
                        s(input, "backgroundKey"), input.has("raceKey") ? s(input, "raceKey") : "human",
                        input.has("subraceKey") ? s(input, "subraceKey") : null);
                Map<String, Integer> abilities = context.initialAbilities(classKey);
                var choices = context.creationChoices(classKey, choiceKeys(input, "cantripKeys", 3, "S2_KNOWN_CANTRIP_CHOICES"),
                        input.has("fightingStyleKey") ? s(input, "fightingStyleKey") : null,
                        choiceKeys(input, "skillKeys", 4, "S2_ROGUE_SKILL_CHOICES"),
                        choiceKeys(input, "expertiseKeys", 2, "S2_ROGUE_EXPERTISE_CHOICES"));
                var history = engine.initial(material, initial, child(operationId, "preparation"), abilities, choices, operationId);
                var character = new Character(name, kind, true, initial, history); characters.add(character);
                oldText = "null"; newText = CampaignDomainCodec.text(new Profile(subject, name, kind, true));
            }
            case "character-profile" -> {
                CampaignJson.fields(input, "characterId", "name", "kind", "active");
                subject = id(input, "characterId"); int index = characterIndex(characters, subject); Character c = characters.get(index);
                if (c.active()) CampaignSpaceCommands.requireCharacter(before, subject);
                else CampaignSpaceCommands.requireNoPending(before);
                boolean active = bool(input, "active"); String name = CampaignJson.name(s(input, "name")), kind = s(input, "kind");
                if (!active && CampaignSpaceCommands.position(before, subject) != null) throw new StorageException("SUBJECT_PLACED", "Leave locatable play before archiving this character");
                oldText = CampaignDomainCodec.text(new Profile(subject, c.name(), c.kind(), c.active()));
                newText = CampaignDomainCodec.text(new Profile(subject, name, kind, active));
                characters.set(index, new Character(name, kind, active, c.initial(), c.history()));
            }
            case "character-command" -> {
                CampaignJson.fields(input, "characterId", "characterVersion", "command");
                subject = id(input, "characterId"); Character target = characters.get(characterIndex(characters, subject));
                if (!target.active()) throw new StorageException("CHARACTER_INACTIVE", "Restore this character first");
                if (target.history().current().version() != CampaignJson.integer(input, "characterVersion")) throw new StorageException("STALE_CHARACTER", "Refresh the character card");
                var command = CampaignDomainCodec.fromJson(input.get("command"), Schema2CharacterRuntime.Command.class);
                CampaignSpaceCommands.requireCharacter(before, subject);
                boolean unplaced = CampaignSpaceCommands.position(before, subject) == null;
                if (unplaced && !Set.of("ITEM_ACQUIRED", "ITEM_REMOVED", "ITEM_EQUIPPED", "ITEM_UNEQUIPPED", "CHARACTER_ADVANCED", "STATISTICS_ADVANCED", "SPELLBOOK_INITIALIZED", "SPELLBOOK_ADVANCED", "SPELLBOOK_PREPARED").contains(command.kind()))
                    throw new StorageException("SUBJECT_UNPLACED", "Place the character before executing game actions");
                if (!unplaced && CampaignSpaceCommands.currentBattle(before) != null
                        && !CampaignAdjudicationCommands.allowsExplorationCheck(before, command))
                    throw new StorageException("RULE_SCENE_OWNER_REQUIRED", "Use the current rule scene for character actions");
                if (command.kind().equals("ITEM_ACQUIRED")) {
                    var e = command.equipmentInput();
                    command = new Schema2CharacterRuntime.Command(command.kind(), null, 0, null, null, null, command.growthChoices(), null, null,
                            new Schema2CharacterRuntime.EquipmentInput(operationId, e.item(), e.location(), e.adjudication()), null);
                }
                var members = unplaced ? List.of(new CampaignDomainEngine.CharacterRecord(target.name(), target.kind(), target.initial(), target.history())) : CampaignSpaceCommands.focusedRecords(before);
                var changed = engine.executeSpaceCharacter(material, members, subject, command, operationId, dice,
                        retainedOperations, CampaignSpaceCommands.recoveryScene(before));
                characters = new ArrayList<>(CampaignSpaceCommands.merge(characters, changed));
                long elapsed = personalSecond(characters.get(characterIndex(characters, subject))) - personalSecond(target);
                if (elapsed > 0) space = CampaignSpaceCommands.advance(before, elapsed);
            }
            case CampaignAdjudicationCommands.EXECUTE -> {
                var result = CampaignAdjudicationCommands.resolve(snapshot, input, operationId, dice, engine, retainedOperations);
                characters = new ArrayList<>(result.state().characters()); positions = new ArrayList<>(result.state().positions()); items = new ArrayList<>(result.state().items());
                subject = result.subjectId(); newText = CampaignDomainCodec.text(result.audit());
            }
            case CampaignAdjudicationCommands.LINK -> {
                var audit = CampaignAdjudicationCommands.link(before, input);
                subject = audit.link().characterId(); newText = CampaignDomainCodec.text(audit);
            }
            case "check-effects" -> {
                var result = CampaignCheckEffects.resolve(before, CampaignCheckEffects.read(input), operationId, dice,
                        engine, retainedOperations, false);
                characters = new ArrayList<>(result.state().characters());
                positions = new ArrayList<>(result.state().positions());
                items = new ArrayList<>(result.state().items());
                subject = result.subjectId();
                newText = CampaignDomainCodec.text(result.audit());
            }
            case CampaignGroupCheck.ACTION -> {
                var result = CampaignGroupCheck.resolve(before, context, input, operationId, retainedOperations, engine, dice);
                characters = new ArrayList<>(result.characters());
                subject = result.subjectId();
                newText = CampaignDomainCodec.text(result.audit());
            }
            case CampaignContestCheck.ACTION -> {
                var audit = CampaignContestCheck.resolve(before, context, input, dice);
                subject = before.space().focus().space().id();
                newText = CampaignDomainCodec.text(audit);
            }
            case "combat-command" -> {
                var command = CampaignDomainCodec.fromJson(input.get("command"), Schema2CombatState.Command.class);
                boolean recovery = command.kind() == Schema2CombatState.Kind.RECOVER_DROPPED_ITEM;
                if (recovery) CampaignJson.fields(input, "combatId", "combatVersion", "characterVersion", "command");
                else CampaignJson.fields(input, "combatId", "combatVersion", "command");
                var existing = CampaignSpaceCommands.currentBattle(before);
                if (existing == null || input.get("combatId").isJsonNull() || !existing.current().combatId().equals(id(input, "combatId"))) throw new StorageException("SPACE_FROZEN", "Only the focused rule scene can execute");
                long version = signed(s(input, "combatVersion"));
                if (existing.current().version() != version) throw new StorageException("STALE_COMBAT", "Refresh scene state");
                if (recovery) {
                    var owner = characters.get(characterIndex(characters, command.actorId()));
                    CampaignSpaceCommands.requirePlaced(before, owner.id());
                    if (owner.history().current().version() != CampaignJson.integer(input, "characterVersion"))
                        throw new StorageException("STALE_CHARACTER", "Refresh the character card");
                }
                if (Set.of("START", "OPEN_SCENE", "SET_SCENE_ROSTER", "CLOSE_SCENE").contains(command.kind().name())) throw CampaignJson.bad("Use the explicit spatial lifecycle command");
                combatId = existing.current().combatId(); subject = combatId;
                preflightGrid(before, command);
                var battle = existing.current();
                if (actor.kind() == CampaignParticipationData.ActorKind.PLAYER && command.kind() == Schema2CombatState.Kind.ATTACK
                        && battle.status() == Schema2CombatState.Status.ACTIVE && battle.activeFlow() == null
                        && actor.characterId().equals(battle.activeActor()) && battle.combatants().stream().noneMatch(combatant ->
                            combatant.characterId().equals(actor.characterId()) && combatant.hasOpenAttackSequence()))
                    throw new IllegalArgumentException("S2_COMBAT_SEQUENCE_UNAVAILABLE");
                var changed = spaces.sceneCommand(snapshot.campaignId(), before, combatId, operationId,
                        command, dice, retainedOperations);
                characters = new ArrayList<>(changed.characters()); combats = new ArrayList<>(changed.combats()); positions = new ArrayList<>(changed.positions()); space = changed.space();
            }
            case "note" -> {
                CampaignJson.fields(input, "text"); newText = s(input, "text"); CampaignJson.validString(newText);
                if (newText.isBlank() || newText.codePointCount(0, newText.length()) > 4096) throw CampaignJson.bad("Note must contain 1–4096 code points");
            }
            case "node-create" -> {
                CampaignJson.fields(input, "name");
                if (nodes.size() >= 10000) throw new StorageException("CAPACITY", "World node capacity reached");
                subject = operationId;
                Node node = new Node(subject, CampaignJson.name(s(input, "name")), List.of()); nodes.add(node); oldText = "null"; newText = CampaignDomainCodec.text(node);
                space = CampaignSpaceCommands.nodeCreated(space, subject);
            }
            case "node-link" -> {
                CampaignJson.fields(input, "from", "to"); subject = id(input, "from"); UUID target = id(input, "to");
                if (!CampaignSpaceCommands.isWorldFocus(before) || !space.focus().space().id().equals(subject)) throw new StorageException("SPACE_FROZEN", "Edit routes at the focused source node");
                Node old = nodes.stream().filter(n -> n.id().equals(id(input, "from"))).findFirst().orElseThrow(() -> CampaignJson.bad("Node not found"));
                if (target.equals(subject) || nodes.stream().noneMatch(n -> n.id().equals(target)) || old.adjacent().contains(target)) throw CampaignJson.bad("Invalid edge");
                List<UUID> adjacent = new ArrayList<>(old.adjacent()); adjacent.add(target); adjacent.sort(Comparator.comparing(UUID::toString));
                Node node = new Node(subject, old.name(), adjacent); nodes.set(nodes.indexOf(old), node); oldText = CampaignDomainCodec.text(old); newText = CampaignDomainCodec.text(node);
            }
            case "item" -> {
                CampaignJson.fields(input, "itemId", "characterId", "name", "quantity");
                UUID owner = id(input, "characterId"); owner(before,owner);
                CampaignSpaceCommands.requireCharacter(before, owner);
                Item old = input.get("itemId").isJsonNull() ? null : items.stream().filter(i -> i.id().equals(id(input, "itemId"))).findFirst().orElseThrow(() -> CampaignJson.bad("Item not found"));
                if (old == null && items.size() >= 10000) throw new StorageException("CAPACITY", "Campaign item capacity reached");
                if (old != null && !old.characterId().equals(owner)) throw CampaignJson.bad("Item owner differs");
                subject = old == null ? operationId : old.id();
                long quantity=CampaignJson.integer(input,"quantity");boolean manualOwner=manual.characters().stream().anyMatch(c->c.id().equals(owner));
                if(manualOwner&&(quantity<1||quantity>999||old!=null&&!old.name().equals(s(input,"name"))))throw CampaignJson.bad("Manual simple item bounds or immutable name differ");
                Item item = old==null?new Item(subject, owner, s(input, "name"), quantity):new Item(subject,owner,s(input,"name"),quantity,old.sourceKey(),old.description(),old.active());
                if (old != null) items.remove(old); items.add(item); oldText = CampaignDomainCodec.text(old); newText = CampaignDomainCodec.text(item);
                manual=CampaignManualData.touch(manual,owner);
            }
            default -> throw new StorageException("UNSUPPORTED_COMMAND", "Unsupported campaign command");
        }
        List<UUID> childOperations = characterOperations(before.characters(), characters, retainedOperations);
        characters.sort(Comparator.comparing(c -> c.id().toString())); combats.sort(Comparator.comparing(c -> c.current().combatId().toString()));
        nodes.sort(Comparator.comparing(n -> n.id().toString())); positions.sort(Comparator.comparing(p -> p.characterId().toString())); items.sort(Comparator.comparing(i -> i.id().toString()));
        var audit = CampaignSpaceData.Audit.between(before.space(), space, before.positions(), positions, intent.request());
        var roots = HistorySequence.append(before.roots(), new Root(before.roots().size() + 1L, revision,
                operationId, action, subject, intent.digest(), oldText, newText, childOperations, combatId, actor, audit, rolls));
        participation = CampaignParticipationCommands.afterSpaceChange(before.space(), space, before.positions(), positions, participation);
        var after = new State(before.material(), characters, combats, nodes, positions, items, roots,manual,participation,space);
        CampaignParticipationCommands.validateCurrent(after);
        return after;
    }

    private static List<String> choiceKeys(JsonObject input, String field, int maximum, String error) {
        if (!input.has(field)) return null;
        JsonArray values = CampaignJson.array(input, field);
        if (values.size() > maximum) throw new IllegalArgumentException(error);
        List<String> keys = new ArrayList<>();
        for (JsonElement value : values) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException(error);
            keys.add(value.getAsString());
        }
        return List.copyOf(keys);
    }

    private static List<UUID> characterOperations(List<Character> before, List<Character> after, Set<UUID> retainedOperations) {
        Map<UUID, Integer> previousLengths = new HashMap<>();
        for (Character character : before) previousLengths.put(character.id(), character.history().events().size());
        Set<UUID> appended = new HashSet<>();
        for (Character character : after) {
            var events = character.history().events();
            int start = previousLengths.getOrDefault(character.id(), 0);
            if (start > events.size()) throw CampaignJson.bad("Command truncated character history");
            for (var event : events.subList(start, events.size())) {
                UUID operation = event.operationId();
                if (retainedOperations.contains(operation) || !appended.add(operation))
                    throw new StorageException("IDEMPOTENCY_CONFLICT", "Character operation already belongs to retained history");
            }
        }
        return appended.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }
    private static int characterIndex(List<Character> characters, UUID id) {
        for (int i = 0; i < characters.size(); i++) if (characters.get(i).id().equals(id)) return i;
        throw new StorageException("CHARACTER_NOT_FOUND", "Character not found in this campaign");
    }
    private static long personalSecond(Character c) { return c.history().current().rest().minute() * 60 + c.history().current().rest().second(); }
    private static UUID child(UUID operation, String purpose) {
        UUID value = UUID.nameUUIDFromBytes(("campaign-space-identity/1/" + operation + "/" + purpose).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return new UUID((value.getMostSignificantBits() & ~0xf000L) | 0x4000L, (value.getLeastSignificantBits() & 0x3fffffffffffffffL) | 0x8000000000000000L);
    }
    static void preflightGrid(State state, Schema2CombatState.Command command) {
        preflightGrid(state, command, true, subject -> true);
    }
    static void preflightGrid(State state, Schema2CombatState.Command command, boolean knownBounds,
            Predicate<UUID> knownOccupant) {
        var ref = state.space().focus().space();
        var scene = knownBounds ? state.space().scene(ref.id()) : null;
        List<Schema2CombatState.Position> path = command.path();
        if (command.kind() == Schema2CombatState.Kind.SET_SCENE_EXIT) {
            if (path.size() != 1) throw CampaignJson.bad("An exit requires one scene cell");
            CampaignSpaceCommands.checkCell(state.space().scene(ref.id()), path.getFirst());
            return;
        }
        if (command.kind() == Schema2CombatState.Kind.READY_MOVE && command.readyInput() != null)
            path = command.readyInput().path();
        if (command.kind() == Schema2CombatState.Kind.RELEASE_READY) {
            var battle = CampaignSpaceCommands.currentBattle(state);
            if (battle != null) path = battle.current().readyPreparations().stream()
                    .filter(ready -> ready.readyKey().equals(command.readyKey()) && ready.actorId().equals(command.actorId()))
                    .map(ready -> ready.input().path()).findFirst().orElse(List.of());
        }
        var movers = new HashSet<UUID>();
        movers.add(command.actorId());
        var drag = command.dragInput();
        if (drag != null) {
            var battle = CampaignSpaceCommands.currentBattle(state).current();
            var relation = Schema2MeleeControlRules.activeGrapple(battle, command.actorId(), drag.grappleKey());
            if (relation != null) movers.add(relation.targetId());
            checkScenePath(state, scene, ref, movers, drag.path(), knownOccupant);
        }
        checkScenePath(state, scene, ref, movers, path, knownOccupant);
        if (command.kind() == Schema2CombatState.Kind.SHOVE_PUSH && command.meleeInput() != null
                && command.meleeInput().destination() != null) {
            checkScenePath(state, scene, ref, Set.of(), List.of(command.meleeInput().destination()), knownOccupant);
        }
        boolean untyped = state.positions().stream().filter(p -> p.space().equals(ref) && knownOccupant.test(p.characterId()))
                .anyMatch(p -> state.manual().characters().stream().anyMatch(c -> c.id().equals(p.characterId())));
        if (untyped && (command.kind() == Schema2CombatState.Kind.MONSTER_BREATH || command.castInput() != null && command.castInput().coneDirection() != null))
            throw new StorageException("SCENE_RULE_FACTS_REQUIRED", "Use DM adjudication for an area action involving untyped scene participants");
        if (scene != null && command.zoneInput() != null) CampaignSpaceCommands.checkCell(scene, command.zoneInput().center());
        if (command.observationCell() != null && scene != null) CampaignSpaceCommands.checkCell(scene, command.observationCell().position());
    }
    private static void checkScenePath(State state, CampaignSpaceData.Scene scene, CampaignSpaceData.Ref ref,
            Set<UUID> movers, List<Schema2CombatState.Position> path, Predicate<UUID> knownOccupant) {
        for (var cell : path) {
            if (scene == null) CampaignSpaceCommands.checkCampaignGridCell(cell);
            else CampaignSpaceCommands.checkCell(scene, cell);
            if (state.positions().stream().anyMatch(p -> p.space().equals(ref)
                    && !movers.contains(p.characterId()) && knownOccupant.test(p.characterId()) && cell.equals(p.grid())))
                throw new StorageException("SCENE_CELL_OCCUPIED", "The complete scene occupancy blocks this path");
        }
    }

    private static void owner(State state,UUID id){
        var manual=state.manual().characters().stream().filter(c->c.id().equals(id)).findFirst();
        if(manual.isPresent()){if(!manual.get().current().active())throw new StorageException("CHARACTER_INACTIVE","Restore the free character card first");return;}
        var character=state.characters().stream().filter(c->c.id().equals(id)).findFirst().orElseThrow(()->new StorageException("CHARACTER_NOT_FOUND","Character not found in this campaign"));
        if(!character.active())throw new StorageException("CHARACTER_INACTIVE","Restore the character first");
    }
    private static String s(JsonObject o, String key) { return CampaignJson.string(o, key); }
    private static UUID id(JsonObject o, String key) { return UUID.fromString(CampaignJson.uuid(s(o, key))); }
    private static boolean bool(JsonObject o, String key) {
        if (!o.get(key).isJsonPrimitive() || !o.getAsJsonPrimitive(key).isBoolean()) throw CampaignJson.bad("Expected boolean"); return o.get(key).getAsBoolean();
    }
    private static long signed(String value) {
        if (!value.matches("-1|0|[1-9][0-9]*")) throw CampaignJson.bad("Invalid version"); return Long.parseLong(value);
    }
}
