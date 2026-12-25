package com.dndtool.service.storage;

import com.dndtool.service.CampaignDomainEngine;
import com.dndtool.service.Schema2CharacterRuntime.Command;
import com.dndtool.service.Schema2CharacterRuntime.Event;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntUnaryOperator;
import java.util.stream.Collectors;
import static com.dndtool.service.Schema2CharacterRuntime.ROLLED_CHECK;
import static com.dndtool.service.Schema2CombatState.Status.EXPLORATION;
import static com.dndtool.service.storage.CampaignAdjudicationData.*;
import static com.dndtool.service.storage.CampaignDomainData.*;

/** An explicit DM click supplies this new command; proposals never execute themselves. */
public final class CampaignAdjudicationCommands {
    static final String EXECUTE = "adjudicated-check", LINK = "proposal-link-check";
    private static final Set<String> SOURCES = Set.of("character-command", "check-effects");
    private static final int RECENT_OUTCOMES = 100;
    private CampaignAdjudicationCommands() { }
    public record Result(State state, UUID subjectId, Audit audit) { }
    record CompletedCheck(Root root, Event event) {
        boolean matches(UUID member, UUID character, long submittedAfterSequence) {
            var actor = root.actor();
            UUID attributedMember = actor.kind() == CampaignParticipationData.ActorKind.DM ? actor.representedMemberId() : actor.memberId();
            return root.sequence() > submittedAfterSequence && actor.characterId().equals(character) && member.equals(attributedMember);
        }
    }
    record Outcome(Root root, UUID proposalId, UUID memberId, UUID characterId, String text, String reason,
                   UUID sourceOperationId, Event event) { }

    public static boolean requiresProposal(String action) { return EXECUTE.equals(action) || LINK.equals(action); }

    public static Result resolve(CampaignData.Snapshot snapshot, JsonObject input, UUID operation, IntUnaryOperator dice) {
        CampaignVolumes.requireNextRoot(snapshot.domains());
        return resolve(snapshot, input, operation, dice, new CampaignDomainEngine(),
                CampaignDomainValidation.retainedEventOperations(snapshot.domains()));
    }

    static Result resolve(CampaignData.Snapshot snapshot, JsonObject input, UUID operation, IntUnaryOperator dice,
            CampaignDomainEngine engine, Set<UUID> retainedOperations) {
        CampaignJson.fields(input, "proposalId", "memberId", "proposalText", "reason", "type", "check");
        Decision decision = new Decision(id(input, "proposalId"), id(input, "memberId"), CampaignJson.string(input, "proposalText"),
                CampaignJson.string(input, "reason"), Type.valueOf(CampaignJson.string(input, "type")),
                CampaignCheckEffects.read(CampaignJson.object(input, "check")));
        State state = snapshot.domains();
        requireUndecided(state.roots(), decision.proposalId());
        requireController(state, decision.memberId(), decision.check().characterId());
        var result = CampaignCheckEffects.resolve(state, decision.check(), operation, dice, engine, retainedOperations, true);
        return new Result(result.state(), result.subjectId(), new Audit(decision, result.audit()));
    }

    static LinkAudit link(State state, JsonObject input) {
        CampaignJson.fields(input, "proposalId", "memberId", "characterId", "proposalText", "reason", "submittedAfterSequence", "controlVersion", "sourceOperationId");
        Link link = new Link(id(input, "proposalId"), id(input, "memberId"), id(input, "characterId"),
                CampaignJson.string(input, "proposalText"), CampaignJson.string(input, "reason"),
                CampaignJson.integer(input, "submittedAfterSequence"), CampaignJson.integer(input, "controlVersion"), id(input, "sourceOperationId"));
        requireUndecided(state.roots(), link.proposalId());
        requireController(state, link.memberId(), link.characterId());
        if (state.participation().control(link.characterId()).version() != link.controlVersion())
            throw new StorageException("ADJUDICATION_CONTROL", "Control changed after this proposal was submitted");
        if (linkedSources(state).contains(link.sourceOperationId()))
            throw new StorageException("CHECK_ALREADY_LINKED", "This check is already linked to a proposal");
        var source = CampaignJournal.newestRoots(state.roots(), h -> h.operationId().equals(link.sourceOperationId())).findFirst()
                .map(root -> completedCheck(root, checkEvents(state, Set.of(link.characterId())))).orElse(null);
        if (source == null || !source.matches(link.memberId(), link.characterId(), link.submittedAfterSequence()))
            throw new StorageException("CHECK_LINK_INELIGIBLE", "Select an eligible completed check for this proposal");
        return new LinkAudit(link, source.event().operationId());
    }

    static Map<UUID, List<CompletedCheck>> availableChecks(State state, long afterSequence, Set<UUID> characters) {
        if (afterSequence >= state.roots().size() || characters.isEmpty()) return Map.of();
        Set<UUID> consumed = linkedSources(state);
        Map<UUID, Event> events = checkEvents(state, characters);
        return CampaignJournal.newestRoots(state.roots(), h -> h.sequence() > afterSequence && SOURCES.contains(h.kind())
                        && characters.contains(h.subjectId()) && !consumed.contains(h.operationId()))
                .map(root -> completedCheck(root, events)).filter(Objects::nonNull)
                .collect(Collectors.groupingBy(check -> check.root().subjectId()));
    }

    private static CompletedCheck completedCheck(Root root, Map<UUID, Event> events) {
        if (!SOURCES.contains(root.kind()) || !root.subjectId().equals(root.actor().characterId())) return null;
        Event match = null;
        for (UUID operation : root.characterOperations()) {
            var event = events.get(operation);
            if (event == null || !supports(event.command()) || !event.after().characterId().equals(root.subjectId())) continue;
            if (match != null) return null;
            match = event;
        }
        return match == null ? null : new CompletedCheck(root, match);
    }

    static boolean supports(Command command) {
        return ROLLED_CHECK.equals(command.kind()) && command.checkInput() != null
                && Set.of("ABILITY", "SKILL").contains(command.checkInput().kind());
    }

    static boolean allowsExplorationCheck(State state, Command command) {
        var battle = CampaignSpaceCommands.currentBattle(state);
        return battle != null && battle.current().status() == EXPLORATION && supports(command);
    }

    static List<Outcome> outcomes(State state, UUID member) {
        var roots = CampaignJournal.newestRoots(state.roots(), h -> requiresProposal(h.kind()))
                .filter(root -> member == null || member.equals(root.actor().representedMemberId())).limit(RECENT_OUTCOMES).toList();
        if (roots.isEmpty()) return List.of();
        var events = checkEvents(state, roots.stream().map(Root::subjectId).collect(Collectors.toSet()));
        return roots.stream().map(root -> outcome(root, events)).toList();
    }

    static Outcome outcome(State state, Root root) { return outcome(root, checkEvents(state, Set.of(root.subjectId()))); }

    private static Outcome outcome(Root root, Map<UUID, Event> events) {
        if (EXECUTE.equals(root.kind())) {
            var audit = read(root, Audit.class);
            var decision = audit.decision();
            return new Outcome(root, decision.proposalId(), decision.memberId(), root.subjectId(), decision.proposalText(),
                    decision.reason(), root.operationId(), requireEvent(events, audit.result().checkOperationId()));
        }
        var audit = read(root, LinkAudit.class);
        var link = audit.link();
        return new Outcome(root, link.proposalId(), link.memberId(), link.characterId(), link.proposalText(), link.reason(),
                link.sourceOperationId(), requireEvent(events, audit.checkOperationId()));
    }

    private static Event requireEvent(Map<UUID, Event> events, UUID id) {
        var event = events.get(id);
        if (event == null) throw new StorageException("STORAGE_INTEGRITY", "Accepted proposal check is missing");
        return event;
    }

    private static Map<UUID, Event> checkEvents(State state, Set<UUID> characters) {
        Map<UUID, Event> events = new HashMap<>();
        for (var character : state.characters()) if (characters.contains(character.id()))
            CampaignJournal.matching(character.history().events(), CampaignJournal.EventIndex::check)
                    .forEach(event -> events.put(event.operationId(), event));
        return events;
    }

    private static Set<UUID> linkedSources(State state) {
        Set<UUID> consumed = new HashSet<>();
        CampaignJournal.newestRoots(state.roots(), h -> LINK.equals(h.kind()))
                .forEach(root -> consumed.add(read(root, LinkAudit.class).link().sourceOperationId()));
        return consumed;
    }

    static void requireUndecided(List<Root> roots, UUID proposalId) {
        for (var header : CampaignJournal.headers(roots)) {
            if (!requiresProposal(header.kind())) continue;
            Root earlier = CampaignJournal.root(roots, header);
            UUID processed = switch (earlier.kind()) {
                case EXECUTE -> read(earlier, Audit.class).decision().proposalId();
                case LINK -> read(earlier, LinkAudit.class).link().proposalId();
                default -> null;
            };
            if (proposalId.equals(processed)) throw new StorageException("PROPOSAL_ALREADY_DECIDED", "This proposal already has a durable DM decision");
        }
    }

    private static void requireController(State state, UUID member, UUID character) {
        var participation = state.participation();
        if (!participation.member(member).active() || !member.equals(participation.controller(character))
                || state.characters().stream().noneMatch(card -> card.id().equals(character) && card.active() && card.kind().equals("PC")))
            throw new StorageException("ADJUDICATION_CONTROL", "The proposal member must currently control the acting rules PC");
    }

    private static <T> T read(Root root, Class<T> type) { return CampaignDomainCodec.decode(root.after().getBytes(StandardCharsets.UTF_8), type); }
    private static UUID id(JsonObject input, String key) { return UUID.fromString(CampaignJson.uuid(CampaignJson.string(input, key))); }
}
