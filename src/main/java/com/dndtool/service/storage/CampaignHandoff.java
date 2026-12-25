package com.dndtool.service.storage;

import com.dndtool.service.Schema2CombatHistory;
import com.dndtool.service.Schema2CombatState.Command;
import com.dndtool.service.Schema2CombatState.Kind;
import com.dndtool.service.Schema2CombatState.Status;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

import static com.dndtool.service.storage.CampaignData.Snapshot;
import static com.dndtool.service.storage.CampaignDomainData.Position;
import static com.dndtool.service.storage.CampaignSpaceCommands.*;

/** A bounded, roll-free continuation. No submission, receipt, persistence or verified-prefix publication. */
final class CampaignHandoff {
    private final CampaignDomainCommands commands;
    private final Set<UUID> operations;
    private Snapshot current;
    private final CampaignCodec.Allowance allowance;
    private long nextId;

    private CampaignHandoff(Snapshot snapshot, CampaignDomainCommands commands, CampaignCodec.Allowance allowance) {
        this.current = snapshot;
        this.commands = commands;
        this.allowance = allowance;
        this.operations = CampaignDomainValidation.retainedEventOperations(snapshot.domains());
    }

    static void check(CampaignCodec.Prepared candidate, CampaignDomainCommands commands) {
        check(candidate.snapshot(), commands, candidate.allowance());
    }

    static void check(Snapshot snapshot, CampaignDomainCommands commands, CampaignResultProof proof,
            long bytesLeft, long nodesLeft) {
        check(snapshot, commands, CampaignCodec.Allowance.remaining(snapshot, proof, bytesLeft, nodesLeft));
    }

    private static void check(Snapshot snapshot, CampaignDomainCommands commands, CampaignCodec.Allowance allowance) {
        var state = snapshot.domains();
        if (snapshot.history().isEmpty()) return;
        var last = snapshot.history().getLast();
        // These consume the reserve. Never require a new round trip to finish a departure.
        if (last.kind().equals("scene-leave") || last.kind().equals("scene-close")) return;
        var focus = state.space().focus().space();
        if (focus == null || !focus.kind().equals("SCENE")) return;
        var battle = currentBattle(state);
        if (battle != null && battle.current().activeFlow() != null) return;
        Set<UUID> party = new HashSet<>();
        for (var c : state.characters()) if (c.active() && c.kind().equals("PC")
                && !c.history().current().health().dead()) party.add(c.id());
        for (var c : state.manual().characters()) if (c.current().active() && c.current().kind().equals("PC")) party.add(c.id());
        var placed = state.positions().stream().filter(p -> p.space().equals(focus) && party.contains(p.characterId())).toList();
        if (placed.isEmpty()) return;
        var path = new CampaignHandoff(snapshot, commands, allowance);
        try {
            if (battle != null && battle.current().status() == Status.ACTIVE)
                path.combat(Command.action(Kind.CONFIRM_CEASEFIRE, null));
            if (battle != null) path.collect(placed);
            path.transfer(placed, false);
            // Re-entry must still permit departure, but cannot recursively reserve another visit.
            if (settling(last.kind(), battle)) return;
            if (last.kind().equals("scene-enter") && CampaignJournal.headers(snapshot.history()).stream()
                    .anyMatch(r -> r.kind().equals("scene-leave") && focus.id().equals(r.subjectId()))) return;
            path.transfer(placed, true);
            path.transfer(placed, false);
        } catch (StorageException failure) {
            // A currently illegal transfer is not a size failure. The engine reserves unresolved
            // effects, rests, movement and item recovery before it accepts their triggering action.
            if (failure.code().equals("SPACE_OBLIGATION_PENDING") || failure.code().equals("SCENE_MODE_CONFLICT")) return;
            if (failure.code().equals("CAPACITY") || failure.code().equals("SAVE_CAPACITY")
                    || failure.code().equals("REPLAY_CAPACITY"))
                throw capacity(failure);
            throw failure;
        } catch (IllegalArgumentException failure) {
            if ("S2_COMBAT_GRAPPLE_PENDING".equals(failure.getMessage())
                    || "S2_COMBAT_TURN_FACTS_PENDING".equals(failure.getMessage())
                    || "S2_SCENE_OBLIGATIONS_PENDING".equals(failure.getMessage())
                    || "S2_EXPLORATION_UNSTABLE_CHARACTER".equals(failure.getMessage())
                    || "S2_COMBAT_CANNOT_STAND".equals(failure.getMessage())) return;
            if (failure.getMessage() != null && failure.getMessage().endsWith("_CAPACITY")) throw capacity(failure);
            throw failure;
        }
    }

    private static boolean settling(String action, Schema2CombatHistory.History battle) {
        if (!action.equals("combat-command") || battle == null) return false;
        return switch (battle.events().getLast().command().kind()) {
            case RECOVER_DROPPED_ITEM, CONFIRM_CEASEFIRE, END_COMBAT, COMPLETE_MONSTER_REST, STAND_UP -> true;
            default -> false;
        };
    }

    private static StorageException capacity(Exception failure) {
        return new StorageException("HANDOFF_CAPACITY", "Insufficient capacity for the scene handoff", failure,
                failure instanceof StorageException storage ? storage.excess() : null);
    }

    private void collect(List<Position> placed) {
        for (var p : placed) {
            var card = current.domains().characters().stream().filter(c -> c.id().equals(p.characterId())).findFirst().orElse(null);
            if (card == null) continue;
            var owner = card.history().current();
            var items = owner.equipment().stream().filter(item -> p.sceneId().equals(item.groundCombatId())).toList();
            boolean prone = currentBattle(current.domains()).current().combatants().stream()
                    .anyMatch(c -> c.characterId().equals(card.id()) && c.prone());
            if (owner.health().dead() || items.isEmpty() && !prone) continue;
            if (owner.hitPoints() == 0) {
                if (!owner.health().stable()) continue;
                long seconds = (owner.health().stableRecoveryMinute() - owner.rest().minute()) * 60L
                        + owner.health().stableRecoverySecond() - owner.rest().second();
                if (seconds <= 0 || seconds > Integer.MAX_VALUE) continue;
                combat(Command.advanceTime(card.id(), (int) seconds));
            }
            if (prone) combat(Command.action(Kind.STAND_UP, card.id()));
            for (var item : items) if (p.grid().x() == item.groundX() && p.grid().y() == item.groundY())
                combat(Command.recoverDroppedItem(card.id(), item.itemId()));
        }
    }

    private void combat(Command command) {
        var battle = currentBattle(current.domains()).current();
        var input = new JsonObject();
        input.addProperty("combatId", battle.combatId().toString());
        input.addProperty("combatVersion", Long.toString(battle.version()));
        input.add("command", CampaignDomainCodec.toJson(command));
        if (command.kind() == Kind.RECOVER_DROPPED_ITEM) {
            var owner = current.domains().characters().stream().filter(c -> c.id().equals(command.actorId())).findFirst().orElseThrow();
            input.addProperty("characterVersion", Long.toString(owner.history().current().version()));
        }
        advance("combat-command", input);
    }

    private void transfer(List<Position> placed, boolean entering) {
        var input = new JsonObject();
        var subjects = new JsonArray();
        for (var p : placed) {
            var row = new JsonObject();
            row.addProperty("id", p.characterId().toString());
            row.addProperty("version", Long.toString(position(current.domains(), p.characterId()).version()));
            if (entering) {
                row.addProperty("x", Integer.toString(p.grid().x()));
                row.addProperty("y", Integer.toString(p.grid().y()));
                row.addProperty("side", Integer.toString(p.side()));
            }
            subjects.add(row);
        }
        input.add("subjects", subjects);
        if (entering) input.addProperty("sceneId", placed.getFirst().sceneId().toString());
        advance(entering ? "scene-enter" : "scene-leave", input);
    }

    private void advance(String action, JsonObject input) {
        input.add("focus", focusPayload(current.domains()));
        UUID operation;
        do { operation = new UUID(0x4000L, Long.MIN_VALUE + nextId++); } while (!operations.add(operation));
        long revision = current.history().getLast().revision() + 1;
        var next = commands.bind(current, action, input, operation, revision, sides -> {
            throw new IllegalStateException("A deterministic handoff requested a die");
        }, null).execute();
        current = allowance.advance(new Snapshot(current.campaignId(), current.name(), next));
    }
}
