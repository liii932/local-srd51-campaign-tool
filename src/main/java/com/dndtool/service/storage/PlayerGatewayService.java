package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CombatState.Command;
import com.dndtool.service.Schema2CombatState.HealingAllocation;
import com.dndtool.service.Schema2CombatState.Position;
import com.dndtool.module.composition.Schema2CompositionKernel.FinalProficiency;
import com.dndtool.module.composition.Schema2CompositionKernel.ProficiencyCategory;
import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;

import com.dndtool.service.CharacterNamePolicy;
import com.dndtool.service.storage.CampaignAdjudicationCommands.CompletedCheck;
import com.dndtool.service.storage.CampaignAdjudicationCommands.Outcome;
import com.dndtool.service.storage.CampaignParticipationData.*;
import com.dndtool.service.storage.CampaignStorageService.AccessSnapshot;
import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static com.dndtool.service.Schema2ChannelDivinityRules.MAX_HEALING_POOL;
import static com.dndtool.service.Schema2CombatState.MAX_SCULPT_TARGETS;

/** Run-scoped transport authority. Every access and Host mutation shares the storage monitor. */
public final class PlayerGatewayService {
    public record Reply(JsonObject body, String sessionToken, String deviceToken) { }
    private static final long SESSION_MILLIS = 30 * 60_000L, DEVICE_MILLIS = 7 * 24 * 60 * 60_000L;
    private static final int MAX_SESSIONS = 256, MAX_ATTEMPTS = 512, MAX_PROPOSALS = 100, RECENT_CHECK_OPTIONS = 12;
    private final CampaignStorageService storage;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Budget bootstrapBudget = new Budget(128,2);
    private final Map<String, Session> sessions = new HashMap<>();
    private record Writer(String sessionToken, String connection) { }
    private record IssuedCandidate(PlayerCandidateFactory.Candidate candidate, String receiptKey,
                                   Map<String, PlayerCandidateFactory.HealingTarget> healingTargets,
                                   Map<String, PlayerCandidateFactory.SculptTarget> sculptTargets) { }
    private final Map<UUID, Writer> writers = new HashMap<>();
    private final List<Proposal> proposals = new ArrayList<>();
    private String run = "", invitation;
    private long epoch, invitationExpires;
    private boolean opened;

    private static final class Session {
        String token, csrf, status = "ANONYMOUS", nickname, run, bindingId, deviceToken;
        UUID member;
        long epoch, expires, candidateRevision = -1;
        String precondition;
        Map<String, IssuedCandidate> candidates = Map.of();
        final Budget reads = new Budget(8,1), posts = new Budget(12,1), identityAttempts = new Budget(5,1.0/60), receipts = new Budget(8,0.5);
        Session(String token, String csrf, long expires) { this.token = token; this.csrf = csrf; this.expires = expires; }
    }
    private record Proposal(UUID id, UUID memberId, UUID characterId, String text, long submittedAfterSequence,
                            long controlVersion, String state, String response) {
        boolean pending() { return "WAITING_DM".equals(state); }
        Proposal respond(String state, String response) {
            return new Proposal(id, memberId, characterId, text, submittedAfterSequence, controlVersion, state, response);
        }
    }
    /** Bounded memory and no background timer: refill is measured only on the current request. */
    private static final class Budget {
        final double capacity,perSecond;double tokens;long last=-1;
        Budget(double capacity,double perSecond){this.capacity=capacity;this.perSecond=perSecond;tokens=capacity;}
        void take(long now){if(last>=0)tokens=Math.min(capacity,tokens+Math.max(0,now-last)*perSecond/1000);last=now;if(tokens<1)throw denied(429,"PLAYER_RATE_LIMITED");tokens-=1;}
    }

    public PlayerGatewayService(CampaignStorageService storage) { this(storage, Clock.systemUTC()); }
    public PlayerGatewayService(CampaignStorageService storage, Clock clock) { this.storage = Objects.requireNonNull(storage); this.clock = Objects.requireNonNull(clock); }

    public Reply read(String credential, String connection, boolean bootstrap) {
        return locked(() -> {
            refreshRun(); expire();
            Session session = credential == null ? null : sessions.get(credential);
            if (session == null) {
                if (!bootstrap) throw denied(401, "PLAYER_SESSION_REQUIRED");
                bootstrapBudget.take(now());
                session = newSession();
            }
            session.reads.take(now());
            String newToken = null, device = null;
            AccessSnapshot authorized = null;
            if (session.status.equals("APPROVED_READY")) {
                session.status="APPROVED";
                try { authorized = authorize(session, false); } catch(RuntimeException invalid) { session.status="APPROVED_READY";throw invalid; }
                sessions.remove(session.token);
                session.token = token(); session.csrf = token(); session.status = "APPROVED";
                sessions.put(session.token, session); newToken = session.token;
                device = session.deviceToken; session.deviceToken = null;
            }
            JsonObject body = envelope(session, connection, authorized);
            if (newToken == null && (credential == null || !session.token.equals(credential))) newToken = session.token;
            return new Reply(body, newToken, device);
        });
    }

    public Reply post(String credential, String csrf, String connection, String action, JsonObject input, String deviceCredential) {
        return locked(() -> {
            refreshRun(); expire(); Session session = requireSession(credential);
            session.posts.take(now());
            if(Set.of("join","resume").contains(action))session.identityAttempts.take(now());
            if (action.equals("receipt") || action.equals("receipt-close")) session.receipts.take(now());
            if (!same(session.csrf, csrf)) throw denied(403, "PLAYER_CSRF_REQUIRED");
            switch (action) {
                case "join" -> {
                    fields(input, "invitation", "nickname");
                    if (!session.status.equals("ANONYMOUS") && !session.status.equals("REJECTED")) throw denied(409, "PLAYER_JOIN_UNAVAILABLE");
                    String supplied = text(input, "invitation"), nickname;
                    try { nickname = CharacterNamePolicy.normalize(text(input, "nickname")); }
                    catch (RuntimeException invalid) { throw denied(400, "PLAYER_INVALID_NICKNAME"); }
                    if (!opened || invitation == null || now() >= invitationExpires || !same(invitation, supplied)) throw denied(409, "PLAYER_INVITATION_INVALID");
                    access(); session.nickname = nickname; session.status = "WAITING"; session.run = run; session.epoch = epoch;
                }
                case "resume" -> {
                    fields(input); if (!opened) throw denied(409, "PLAYER_HOST_REOPEN_REQUIRED");
                    AccessSnapshot access = access(); JsonObject binding = findBinding(deviceCredential, access.localControl());
                    UUID member = UUID.fromString(text(binding, "memberId")); requireMember(access, member);
                    requireBindingVersion(access,binding,member);
                    session.member = member; session.bindingId = text(binding, "id"); session.run = run; session.epoch = epoch;
                    invalidateCandidates(session);
                    session.nickname = access.snapshot().domains().participation().member(member).name();
                    session.status = "APPROVED"; session.csrf = token();
                    sessions.remove(session.token); session.token = token(); sessions.put(session.token, session);
                    // Restoring identity never assigns the active write connection.
                    return new Reply(envelope(session, null, access), session.token, null);
                }
                case "takeover" -> {
                    fields(input); AccessSnapshot access = authorize(session, true);
                    String writer = token(); writers.put(session.member, new Writer(session.token,writer));
                    JsonObject body = envelope(session, writer, access); body.addProperty("connectionId", writer);
                    return new Reply(body, null, null);
                }
                case "command" -> {
                    if (input.has("route")) fields(input, "connectionId", "candidateId", "precondition", "requestId", "route");
                    else if (input.has("allocations")) fields(input, "connectionId", "candidateId", "precondition", "requestId", "allocations");
                    else if (input.has("sculptedTargets")) fields(input, "connectionId", "candidateId", "precondition", "requestId", "sculptedTargets");
                    else fields(input, "connectionId", "candidateId", "precondition", "requestId");
                    AccessSnapshot access = authorize(session, true);
                    String writer = text(input, "connectionId"), candidateId = text(input, "candidateId"), precondition = text(input, "precondition"), requestId = uuid(input, "requestId");
                    requireWriter(session, writer);
                    if (!same(session.precondition, precondition) || session.candidateRevision != access.revision()) throw denied(409, "PLAYER_VIEW_EXPIRED");
                    IssuedCandidate issued = session.candidates.get(candidateId);
                    if (issued == null) throw denied(409, "PLAYER_VIEW_EXPIRED");
                    PlayerCandidateFactory.Candidate candidate = issued.candidate();
                    requireCandidateFocus(access, candidate);
                    UUID character = UUID.fromString(candidate.characterId());
                    if (!session.member.equals(access.snapshot().domains().participation().controller(character))) throw denied(403, "PLAYER_CONTROL_REQUIRED");
                    JsonObject command = commandInput(issued, character, input);
                    JsonObject local = access.localControl(); JsonArray attempts = array(local, "attempts");
                    if (attempts.size() >= MAX_ATTEMPTS) throw denied(409, "PLAYER_RECEIPT_CAPACITY");
                    for (JsonElement element : attempts) if (text(element.getAsJsonObject(), "requestId").equals(requestId)) throw denied(409, "PLAYER_REQUEST_ALREADY_SENT");
                    JsonObject attempt = new JsonObject(); attempt.addProperty("bindingId", session.bindingId); attempt.addProperty("requestId", requestId);
                    attempt.addProperty("candidateId", candidateId); attempt.addProperty("precondition", precondition); attempt.addProperty("revision", Long.toString(access.revision()));
                    attempt.addProperty("action", candidate.action()); attempt.add("input", command); attempt.addProperty("characterId", candidate.characterId());
                    attempts.add(attempt); local.add("attempts", attempts); storage.updateLocalPlayerControl(local);
                    try {
                        storage.domainCommand(requestId, access.epoch(), access.revision(), candidate.action(), command, Actor.player(session.member, character),
                                current -> {
                                    validateCurrent(session, writer, precondition, current);
                                    requireCandidateFocus(current, candidate);
                                });
                    } catch (StorageException rejected) {
                        if (Set.of("COMMIT_UNKNOWN", "RUN_BLOCKED").contains(rejected.code())) throw denied(503, "PLAYER_RESULT_UNVERIFIED");
                        throw denied(409, "PLAYER_COMMAND_REJECTED");
                    }
                    return receipt(session, writer, requestId, candidateId, precondition, null);
                }
                case "receipt", "receipt-close" -> {
                    return checkReceipt(session, connection, input, action.equals("receipt-close"));
                }
                case "proposal" -> {
                    fields(input, "characterId", "text"); AccessSnapshot access = authorize(session, false);
                    UUID character = UUID.fromString(uuid(input, "characterId"));
                    var control = access.snapshot().domains().participation().control(character);
                    if (control == null || !session.member.equals(control.memberId())) throw denied(403, "PLAYER_CONTROL_REQUIRED");
                    String message = text(input, "text");
                    try { CampaignManualData.text(message, 1, 1000); } catch (RuntimeException invalid) { throw denied(400, "PLAYER_INVALID_PROPOSAL"); }
                    if (proposals.size() >= MAX_PROPOSALS) {
                        var processed = proposals.stream().filter(proposal -> !proposal.pending()).findFirst()
                                .orElseThrow(() -> denied(409, "PLAYER_PROPOSAL_CAPACITY"));
                        proposals.remove(processed);
                    }
                    proposals.add(new Proposal(UUID.randomUUID(), session.member, character, message,
                            access.snapshot().history().size(), control.version(), "WAITING_DM", null));
                    return new Reply(envelope(session, connection, access), null, null);
                }
                default -> throw denied(404, "PLAYER_REQUEST_DENIED");
            }
            return new Reply(envelope(session, connection, null), null, null);
        });
    }

    private static JsonObject commandInput(IssuedCandidate issued, UUID character, JsonObject request) {
        var candidate = issued.candidate();
        JsonObject input = candidate.input();
        var route = candidate.route();
        if (!issued.healingTargets().isEmpty()) {
            input.add("command", CampaignDomainCodec.toJson(healingCommand(issued.healingTargets(), character, request.get("allocations"))));
        } else if (route != null) {
            input.add("command", CampaignDomainCodec.toJson(routeCommand(route, character, request.get("route"))));
        } else if (request.has("sculptedTargets") && !issued.sculptTargets().isEmpty()) {
            input.getAsJsonObject("command").getAsJsonObject("castInput")
                    .add("sculptedTargets", sculptSelection(issued.sculptTargets(), request.get("sculptedTargets")));
        } else if (request.has("route") || request.has("allocations") || request.has("sculptedTargets")) {
            throw denied(400, "PLAYER_INVALID_REQUEST");
        }
        return input;
    }

    private static JsonArray sculptSelection(Map<String, PlayerCandidateFactory.SculptTarget> targets, JsonElement selection) {
        if (!selection.isJsonArray()) throw denied(400, "PLAYER_INVALID_REQUEST");
        JsonArray submitted = selection.getAsJsonArray();
        if (submitted.size() > MAX_SCULPT_TARGETS) throw denied(400, "PLAYER_INVALID_REQUEST");
        Set<String> seen = new HashSet<>();
        for (JsonElement element : submitted) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                    || !targets.containsKey(element.getAsString()) || !seen.add(element.getAsString()))
                throw denied(400, "PLAYER_INVALID_REQUEST");
        }
        JsonArray selected = new JsonArray();
        targets.forEach((key, target) -> { if (seen.contains(key)) selected.add(target.id().toString()); });
        return selected;
    }

    private static Command healingCommand(Map<String, PlayerCandidateFactory.HealingTarget> targets,
            UUID character, JsonElement selection) {
        if (selection == null || !selection.isJsonArray()) throw denied(400, "PLAYER_INVALID_REQUEST");
        JsonArray submitted = selection.getAsJsonArray();
        if (submitted.isEmpty() || submitted.size() > Math.min(MAX_HEALING_POOL, targets.size()))
            throw denied(400, "PLAYER_INVALID_REQUEST");
        List<HealingAllocation> allocations = new ArrayList<>(submitted.size());
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (JsonElement element : submitted) {
            if (!element.isJsonObject()) throw denied(400, "PLAYER_INVALID_REQUEST");
            JsonObject allocation = element.getAsJsonObject();
            fields(allocation, "key", "amount");
            String key = text(allocation, "key");
            var target = targets.get(key);
            JsonElement value = allocation.get("amount");
            if (target == null || !seen.add(key) || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                    || !value.toString().matches("[1-9][0-9]?")) throw denied(400, "PLAYER_INVALID_REQUEST");
            int amount = value.getAsInt();
            total += amount;
            if (amount > target.maximum() || total > MAX_HEALING_POOL) throw denied(400, "PLAYER_INVALID_REQUEST");
            allocations.add(new HealingAllocation(target.id(), amount));
        }
        return Command.preserveLife(character, allocations);
    }

    private static Command routeCommand(PlayerCandidateFactory.ExplorationRoute route, UUID character, JsonElement selection) {
        if (selection == null || !selection.isJsonArray()) throw denied(400, "PLAYER_INVALID_REQUEST");
        JsonArray cells = selection.getAsJsonArray();
        if (cells.isEmpty() || cells.size() > route.maxSteps()) throw denied(400, "PLAYER_INVALID_REQUEST");
        List<Position> path = new ArrayList<>(cells.size());
        Position previous = new Position(route.x(), route.y());
        for (JsonElement element : cells) {
            if (!element.isJsonObject()) throw denied(400, "PLAYER_INVALID_REQUEST");
            JsonObject cell = element.getAsJsonObject();
            fields(cell, "x", "y");
            Position next = new Position(coordinate(cell.get("x")), coordinate(cell.get("y")));
            if (previous.distanceFeet(next) != 5) throw denied(400, "PLAYER_INVALID_REQUEST");
            path.add(next);
            previous = next;
        }
        return Command.exploreMove(character, path);
    }

    private static int coordinate(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || !value.toString().matches("0|[1-9][0-9]{0,2}"))
            throw denied(400, "PLAYER_INVALID_REQUEST");
        return value.getAsInt();
    }

    private Reply checkReceipt(Session session, String connection, JsonObject input, boolean close) {
        if (close) fields(input, "requestId", "candidateId", "precondition", "receiptKey");
        else fields(input, "requestId", "candidateId", "precondition");
        return receipt(session, connection, uuid(input, "requestId"), text(input, "candidateId"),
                text(input, "precondition"), close ? text(input, "receiptKey") : null);
    }

    private Reply receipt(Session session, String connection, String requestId, String candidateId,
            String precondition, String closeKey) {
        if (!"ACTIVE".equals(storage.status().state())) throw denied(409, "PLAYER_RUN_UNAVAILABLE");
        var read = storage.readReceipt(requestId, run, current -> authorizeCurrent(session, false, current));
        AccessSnapshot access = read.access();
        if (closeKey != null && !same(receiptKey(session, candidateId, precondition), closeKey))
            return unverified(session, connection, access);
        for (JsonElement element : array(access.localControl(), "attempts")) {
            JsonObject attempt = element.getAsJsonObject();
            if (!text(attempt, "requestId").equals(requestId)) continue;
            if (!text(attempt, "bindingId").equals(session.bindingId)
                    || !same(text(attempt, "candidateId"), candidateId) || !same(text(attempt, "precondition"), precondition))
                return unverified(session, connection, access);
            try {
                UUID character = UUID.fromString(text(attempt, "characterId"));
                var found = read.match(Long.parseLong(text(attempt, "revision")), text(attempt, "action"),
                        attempt.getAsJsonObject("input"), Actor.player(session.member, character));
                if (found.isPresent()) return accepted(session, access, found.get(), requestId, connection);
            } catch (StorageException unavailable) {
                if (unavailable.code().equals("IDEMPOTENCY_CONFLICT")) return unverified(session, connection, access);
                throw unavailable;
            }
            break;
        }
        if (closeKey == null || CampaignJournal.headers(access.snapshot().history()).stream().anyMatch(root -> root.operationId().toString().equals(requestId)))
            return unverified(session, connection, access);
        // The healthy run has no acceptance for this attempt. The storage monitor also
        // serializes command delivery. Invalidate the original view before confirming absence.
        for (Session original : sessions.values()) {
            if (session.bindingId.equals(original.bindingId) && same(original.precondition, precondition))
                invalidateCandidates(original);
        }
        JsonObject result = new JsonObject();
        result.addProperty("state", "NOT_EXECUTED");
        result.addProperty("requestId", requestId);
        return receiptReply(session, connection, result, access);
    }

    private static void invalidateCandidates(Session session) {
        session.precondition = null;
        session.candidates = Map.of();
    }

    private Reply accepted(Session session, AccessSnapshot current, CampaignDomainData.Root root, String requestId, String connection) {
        JsonObject result = PlayerCampaignProjection.receipt(current, session.member, root);
        result.addProperty("requestId", requestId);
        return receiptReply(session, connection, result, current);
    }

    private Reply unverified(Session session, String connection, AccessSnapshot access) {
        JsonObject result = new JsonObject();
        result.addProperty("state", "UNVERIFIED");
        return receiptReply(session, connection, result, access);
    }

    private Reply receiptReply(Session session, String connection, JsonObject result, AccessSnapshot access) {
        JsonObject body = envelope(session, connection, access);
        body.add("receipt", result);
        return new Reply(body, null, null);
    }

    /** A same-run device can prove an issued view even after that session has expired. */
    private String receiptKey(Session session, String candidateId, String precondition) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(session.bindingId.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            String identity = run + ":" + candidateId + ":" + precondition;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HmacSHA256 is unavailable", impossible);
        }
    }

    private JsonObject envelope(Session session, String connection, AccessSnapshot authorizedView) {
        JsonObject body = new JsonObject(), identity = new JsonObject(); body.addProperty("status", "OK");
        identity.addProperty("status", session.status); identity.addProperty("csrf", session.csrf);
        if (session.nickname != null) identity.addProperty("displayName", session.nickname);
        if (session.status.equals("APPROVED")) {
            AccessSnapshot access = authorizedView == null ? authorize(session, false) : authorizedView;
            identity.addProperty("playerKey", session.member.toString());
            Writer writer = writers.get(session.member);
            identity.addProperty("writeEnabled", opened && !paused(access.localControl()) && writer != null && same(writer.sessionToken(),session.token) && same(writer.connection(),connection));
            identity.addProperty("paused", paused(access.localControl()) || !opened);
            JsonObject view = PlayerCampaignProjection.project(access, session.member);
            if (session.candidateRevision != access.revision() || session.precondition == null) {
                session.precondition = token(); session.candidateRevision = access.revision();
                Map<String, IssuedCandidate> choices = new LinkedHashMap<>();
                for (var candidate : PlayerCandidateFactory.candidates(access, session.member)) {
                    if (choices.size() >= 1024) break;
                    String id = token();
                    Map<String, PlayerCandidateFactory.HealingTarget> healingTargets = new LinkedHashMap<>();
                    for (var target : candidate.healingTargets()) healingTargets.put(token(), target);
                    Map<String, PlayerCandidateFactory.SculptTarget> sculptTargets = new LinkedHashMap<>();
                    for (var target : candidate.sculptTargets()) sculptTargets.put(token(), target);
                    choices.put(id, new IssuedCandidate(candidate, receiptKey(session, id, session.precondition),
                            Collections.unmodifiableMap(healingTargets), Collections.unmodifiableMap(sculptTargets)));
                }
                session.candidates = Collections.unmodifiableMap(new LinkedHashMap<>(choices));
            }
            JsonArray candidates = new JsonArray();
            for (var issued : session.candidates.entrySet()) {
                var authorized = issued.getValue();
                var candidate = authorized.candidate();
                JsonObject choice = new JsonObject(); choice.addProperty("id", issued.getKey()); choice.addProperty("label", candidate.label());
                choice.addProperty("characterId", candidate.characterId()); choice.addProperty("precondition", session.precondition);
                choice.addProperty("receiptKey", authorized.receiptKey());
                var route = candidate.route();
                if (route != null) {
                    JsonObject selection = new JsonObject();
                    selection.addProperty("x", route.x());
                    selection.addProperty("y", route.y());
                    selection.addProperty("maxSteps", route.maxSteps());
                    selection.addProperty("stepCostFeet", route.stepCostFeet());
                    selection.addProperty("width", route.width());
                    selection.addProperty("height", route.height());
                    choice.add("route", selection);
                }
                if (!authorized.healingTargets().isEmpty()) {
                    JsonObject selection = new JsonObject();
                    selection.addProperty("limit", MAX_HEALING_POOL);
                    JsonArray targets = new JsonArray();
                    authorized.healingTargets().forEach((key, target) -> {
                        JsonObject row = new JsonObject();
                        row.addProperty("key", key);
                        row.addProperty("name", target.name());
                        if (target.own()) row.addProperty("maximum", target.maximum());
                        targets.add(row);
                    });
                    selection.add("targets", targets);
                    choice.add("preserveLife", selection);
                }
                if (!authorized.sculptTargets().isEmpty()) {
                    JsonObject selection = new JsonObject();
                    selection.addProperty("limit", MAX_SCULPT_TARGETS);
                    JsonArray targets = new JsonArray();
                    authorized.sculptTargets().forEach((key, target) -> {
                        JsonObject row = new JsonObject();
                        row.addProperty("key", key);
                        row.addProperty("name", target.name());
                        targets.add(row);
                    });
                    selection.add("targets", targets);
                    choice.add("sculptSpells", selection);
                }
                candidates.add(choice);
            }
            view.add("candidates", candidates);
            view.add("proposals", proposalRows(access.snapshot().domains(), session.member)); body.add("view", view);
        }
        body.add("session", identity); session.expires = now() + SESSION_MILLIS; return body;
    }

    /** Host-only status; its DTO never enters a player reply. */
    public JsonObject hostState() {
        return locked(() -> {
            refreshRun(); AccessSnapshot access = access(); JsonObject body = new JsonObject(); body.addProperty("status", "OK");
            body.addProperty("revision", Long.toString(access.revision())); body.addProperty("epoch", Long.toString(access.epoch()));
            body.addProperty("paused", paused(access.localControl())); body.addProperty("opened", opened);
            body.addProperty("invitationOpen", invitation != null && now() < invitationExpires);
            if (invitation != null && now() < invitationExpires) { body.addProperty("invitation", invitation); body.addProperty("invitationExpires", Long.toString(invitationExpires)); }
            JsonArray pending = new JsonArray();
            for (Session s : sessions.values()) if (s.status.equals("WAITING") && s.run.equals(run) && s.epoch == epoch && s.expires > now()) {
                JsonObject row = new JsonObject(); row.addProperty("applicationId", s.csrf); row.addProperty("nickname", s.nickname); pending.add(row);
            }
            body.add("applications", pending);
            body.add("proposals", proposalRows(access.snapshot().domains(), null));
            // Portable business facts are safe on the existing protected Host surface.
            var state = access.snapshot().domains();
            Gson gson = new Gson();
            body.add("participation", gson.toJsonTree(state.participation()));
            body.add("clueDepartures", gson.toJsonTree(CampaignClues.departures(state)));
            body.add("retoldClues", gson.toJsonTree(CampaignClues.retellings(state)));
            return body;
        });
    }

    public JsonObject hostCommand(String action, JsonObject input, String requestId, long expectedEpoch, long revision) {
        return locked(() -> {
            refreshRun(); AccessSnapshot access = access();
            if (access.epoch() != expectedEpoch) throw new StorageException("STALE_EPOCH", "Host participation view expired");
            if ("proposal-execute".equals(action) || "proposal-link".equals(action)) {
                adjudicate(action, input, requestId, access, revision);
                return hostState();
            }
            if (access.revision() != revision) throw new StorageException("STALE_REVISION", "Host participation view expired");
            switch (action) {
                case "invite" -> { fields(input); opened = true; invitation = token(); invitationExpires = now() + 10 * 60_000L; }
                case "close" -> { fields(input); invitation = null; }
                case "approve" -> {
                    fields(input, "applicationId", "memberId");
                    Session pending = sessions.values().stream().filter(s -> s.status.equals("WAITING") && s.csrf.equals(text(input, "applicationId")) && s.expires > now()).findFirst().orElseThrow(() -> denied(409, "PLAYER_APPLICATION_EXPIRED"));
                    JsonObject local = access.localControl().deepCopy(); JsonArray bindings = array(local, "bindings");
                    if (bindings.size() >= 128) throw denied(409, "PLAYER_DEVICE_CAPACITY");
                    String selected = text(input, "memberId"); UUID member;
                    if (selected.isEmpty()) {
                        member = UUID.fromString(requestId); JsonObject command = new JsonObject(); command.addProperty("name", pending.nickname);
                        storage.domainCommand(requestId, expectedEpoch, revision, "member-add", command); access = access();
                    } else { member = UUID.fromString(CampaignJson.uuid(selected)); requireMember(access, member); }
                    String recovery = token(), binding = UUID.randomUUID().toString();
                    JsonObject row = new JsonObject(); row.addProperty("id", binding); row.addProperty("memberId", member.toString()); row.addProperty("memberVersion",Long.toString(access.snapshot().domains().participation().member(member).version())); row.addProperty("hash", hash(recovery)); row.addProperty("expires", Long.toString(now() + DEVICE_MILLIS)); bindings.add(row); local.add("bindings", bindings); storage.updateLocalPlayerControl(local);
                    pending.member = member; pending.bindingId = binding; pending.deviceToken = recovery; pending.status = "APPROVED_READY"; opened = true;
                }
                case "reject" -> {
                    fields(input, "applicationId"); Session pending = sessions.values().stream().filter(s -> s.status.equals("WAITING") && s.csrf.equals(text(input, "applicationId"))).findFirst().orElseThrow(() -> denied(409, "PLAYER_APPLICATION_EXPIRED")); pending.status = "REJECTED";
                }
                case "pause" -> { fields(input, "paused"); boolean paused = bool(input, "paused"); JsonObject local = access.localControl().deepCopy(); local.addProperty("paused", paused); storage.updateLocalPlayerControl(local); if (!paused) opened = true; }
                case "proposal-reject" -> { fields(input, "proposalId"); respond(access, input, "REJECTED", null); }
                case "proposal-narrative" -> {
                    fields(input,"proposalId","text");
                    respond(access, input, "NARRATIVE", CampaignManualData.text(text(input,"text"),1,1000));
                }
                case "control", "member", "share", "exploration", CampaignClues.RETELL, CampaignClues.WITHDRAW -> {
                    fields(input, "payload"); JsonObject payload = CampaignJson.read(text(input, "payload").getBytes(StandardCharsets.UTF_8));
                    String command = switch (action) {
                        case "control" -> "control-set";
                        case "member" -> "member-update";
                        case "share" -> "share-set";
                        case "exploration" -> "exploration-set";
                        default -> action;
                    };
                    storage.domainCommand(requestId, expectedEpoch, revision, command, payload);
                    if (action.equals("member") && !payload.get("active").getAsBoolean()) revokeBindings(UUID.fromString(payload.get("memberId").getAsString()));
                }
                default -> throw denied(404, "PLAYER_REQUEST_DENIED");
            }
            return hostState();
        });
    }

    private void respond(AccessSnapshot access, JsonObject input, String state, String response) {
        Proposal proposal = pendingProposal(access, UUID.fromString(uuid(input, "proposalId")));
        proposals.set(proposals.indexOf(proposal), proposal.respond(state, response));
    }

    private Proposal pendingProposal(AccessSnapshot access, UUID id) {
        Proposal proposal = proposals.stream().filter(p -> p.id().equals(id) && p.pending()).findFirst()
                .orElseThrow(() -> denied(409, "PLAYER_PROPOSAL_EXPIRED"));
        CampaignAdjudicationCommands.requireUndecided(access.snapshot().domains().roots(), id);
        return proposal;
    }

    private void adjudicate(String action, JsonObject input, String requestId, AccessSnapshot access, long revision) {
        boolean linking = "proposal-link".equals(action);
        if (linking) fields(input, "proposalId", "sourceOperationId", "reason");
        else fields(input, "proposalId", "ability", "skill", "dc", "reason");
        UUID proposalId = UUID.fromString(uuid(input, "proposalId"));
        UUID operationId = UUID.fromString(CampaignJson.uuid(requestId));
        String reason = CampaignManualData.text(text(input, "reason"), 1, 500);
        String domainAction = linking ? CampaignAdjudicationCommands.LINK : CampaignAdjudicationCommands.EXECUTE;
        var state = access.snapshot().domains();
        var prior = CampaignJournal.newestRoots(state.roots(), h -> h.operationId().equals(operationId)).findFirst().orElse(null);
        if (prior != null) {
            // The history loaded from a file precedes revision zero of the current run.
            long originalRevision = access.revision() - (state.roots().size() - prior.sequence()) - 1;
            if (!prior.kind().equals(domainAction) || originalRevision < 0 || revision != originalRevision
                    || !sameAdjudication(CampaignAdjudicationCommands.outcome(state, prior), proposalId, input, reason, linking))
                throw new StorageException("IDEMPOTENCY_CONFLICT", "The request ID belongs to a different proposal decision");
            return;
        }
        if (access.revision() != revision) throw new StorageException("STALE_REVISION", "Host participation view expired");
        Proposal proposal = pendingProposal(access, proposalId);
        if (!holdsProposalControl(state, proposal)) throw denied(409, "PLAYER_PROPOSAL_EXPIRED");
        var character = state.characters().stream().filter(c -> c.id().equals(proposal.characterId()) && c.active() && "PC".equals(c.kind()))
                .findFirst().orElseThrow(() -> denied(409, "PLAYER_ADJUDICATION_UNSUPPORTED"));
        JsonObject decision = new JsonObject();
        decision.addProperty("proposalId", proposalId.toString());
        decision.addProperty("memberId", proposal.memberId().toString());
        decision.addProperty("proposalText", proposal.text());
        decision.addProperty("reason", reason);
        if (linking) {
            decision.addProperty("characterId", proposal.characterId().toString());
            decision.addProperty("submittedAfterSequence", Long.toString(proposal.submittedAfterSequence()));
            decision.addProperty("controlVersion", Long.toString(proposal.controlVersion()));
            decision.addProperty("sourceOperationId", uuid(input, "sourceOperationId"));
        } else {
            String skill = text(input, "skill");
            decision.addProperty("type", skill.isEmpty() ? "ABILITY_CHECK" : "SKILL_CHECK");
            decision.add("check", proposalCheck(state, character, input, skill, reason));
        }
        decision.add("focus", CampaignSpaceCommands.focusPayload(state));
        storage.domainCommand(requestId, access.epoch(), revision, domainAction, decision);
        proposals.remove(proposal);
    }

    private static boolean sameAdjudication(Outcome prior, UUID proposalId, JsonObject input, String reason, boolean linking) {
        if (!prior.proposalId().equals(proposalId) || !prior.reason().equals(reason)) return false;
        if (linking) return prior.sourceOperationId().toString().equals(uuid(input, "sourceOperationId"));
        var check = prior.event().command().checkInput();
        return check.abilityKey().equals(text(input, "ability")) && Integer.toString(check.difficultyClass()).equals(text(input, "dc"))
                && ruleKey(check.proficiency()).equals(text(input, "skill"));
    }

    private static JsonObject proposalCheck(CampaignDomainData.State state, CampaignDomainData.Character character,
            JsonObject input, String skill, String reason) {
        String ability = text(input, "ability"), dc = text(input, "dc");
        if (!Schema2CharacterRuntime.ABILITIES.contains(ability) || !dc.matches("0|[1-9][0-9]?") || Integer.parseInt(dc) > 30)
            throw denied(400, "PLAYER_INVALID_ADJUDICATION");
        var material = state.material().restore();
        RuleIdentity proficiency = null;
        if (!skill.isEmpty()) {
            var matches = material.projection().projection().rules().stream().filter(FinalProficiency.class::isInstance)
                    .map(FinalProficiency.class::cast).filter(rule -> rule.enabled() && rule.definition().category() == ProficiencyCategory.SKILL
                            && ruleKey(rule.identity()).equals(skill)).toList();
            if (matches.size() != 1) throw denied(400, "PLAYER_INVALID_ADJUDICATION");
            proficiency = matches.getFirst().identity();
        }
        var checkInput = new Schema2CharacterRuntime.CheckInput(material.checkRule(), proficiency == null ? "ABILITY" : "SKILL",
                ability, proficiency, Integer.parseInt(dc), false, false, reason);
        var command = new Schema2CharacterRuntime.Command(Schema2CharacterRuntime.ROLLED_CHECK, null, 0, null, null, null,
                Schema2CharacterRuntime.GrowthChoices.EMPTY, null, checkInput);
        JsonObject check = new JsonObject();
        check.addProperty("characterId", character.id().toString());
        check.addProperty("characterVersion", Long.toString(character.history().current().version()));
        check.add("command", CampaignDomainCodec.toJson(command));
        for (String branch : List.of("success", "failure")) {
            JsonObject effect = new JsonObject();
            effect.addProperty("targetId", character.id().toString());
            effect.add("healthEffect", JsonNull.INSTANCE);
            effect.add("itemId", JsonNull.INSTANCE);
            effect.addProperty("itemDelta", "0");
            effect.addProperty("message", "success".equals(branch) ? "检定成功" : "检定失败");
            check.add(branch, effect);
        }
        return check;
    }

    private static String ruleKey(RuleIdentity rule) {
        return rule == null ? "" : rule.moduleKey() + "/" + rule.ruleType() + "/" + rule.ruleKey();
    }

    private static boolean holdsProposalControl(CampaignDomainData.State state, Proposal proposal) {
        var participation = state.participation();
        var control = participation.control(proposal.characterId());
        return control != null && control.version() == proposal.controlVersion() && proposal.memberId().equals(control.memberId())
                && participation.member(proposal.memberId()).active();
    }
    private void revokeBindings(UUID member) {
        JsonObject local=access().localControl(); Set<String> revoked=new HashSet<>(); JsonArray bindings=new JsonArray();
        for(JsonElement element:array(local,"bindings")) {
            JsonObject row=element.getAsJsonObject(); if(text(row,"memberId").equals(member.toString()))revoked.add(text(row,"id"));else bindings.add(row);
        }
        JsonArray attempts=new JsonArray();for(JsonElement element:array(local,"attempts"))if(!revoked.contains(text(element.getAsJsonObject(),"bindingId")))attempts.add(element);
        local.add("bindings",bindings);local.add("attempts",attempts);storage.updateLocalPlayerControl(local);writers.remove(member);
        sessions.values().removeIf(s->member.equals(s.member));
    }
    private JsonArray proposalRows(CampaignDomainData.State state, UUID member) {
        var outcomes = CampaignAdjudicationCommands.outcomes(state, member);
        Set<UUID> decided = new HashSet<>();
        outcomes.forEach(outcome -> decided.add(outcome.proposalId()));
        var communications = proposals.stream().filter(proposal -> (member == null || member.equals(proposal.memberId()))
                && !decided.contains(proposal.id())).toList();
        Map<UUID, List<CompletedCheck>> checks = Map.of();
        if (member == null) {
            var pending = communications.stream().filter(Proposal::pending).toList();
            var characters = pending.stream().map(Proposal::characterId).collect(Collectors.toSet());
            long cutoff = pending.stream().mapToLong(Proposal::submittedAfterSequence).min().orElse(state.roots().size());
            checks = CampaignAdjudicationCommands.availableChecks(state, cutoff, characters);
        }
        JsonArray rows = new JsonArray();
        for (Proposal proposal : communications) {
            boolean controlled = !proposal.pending() || holdsProposalControl(state, proposal);
            String status = member != null && !controlled ? "EXPIRED" : proposal.state();
            JsonObject row = proposalRow(proposal.id(), proposal.memberId(), proposal.characterId(), proposal.text(), status);
            if (proposal.response() != null) row.addProperty("responseText", proposal.response());
            if (member == null && proposal.pending()) {
                row.addProperty("controlled", controlled);
                JsonArray options = new JsonArray();
                if (controlled) checks.getOrDefault(proposal.characterId(), List.of()).stream()
                        .filter(check -> check.matches(proposal.memberId(), proposal.characterId(), proposal.submittedAfterSequence()))
                        .limit(RECENT_CHECK_OPTIONS).forEach(check -> options.add(checkOption(check)));
                row.add("checkOptions", options);
            }
            rows.add(row);
        }
        for (Outcome outcome : outcomes) {
            JsonObject row = proposalRow(outcome.proposalId(), outcome.memberId(), outcome.characterId(), outcome.text(), "EXECUTED");
            JsonObject receipt = checkSummary(outcome.event());
            receipt.addProperty("requestId", outcome.root().operationId().toString());
            receipt.addProperty("sourceOperationId", outcome.sourceOperationId().toString());
            receipt.addProperty("state", "ACCEPTED");
            receipt.addProperty("mode", outcome.root().kind().equals(CampaignAdjudicationCommands.LINK) ? "LINKED" : "EXECUTED");
            receipt.addProperty("reason", outcome.reason());
            row.add("adjudication", receipt);
            rows.add(row);
        }
        return rows;
    }

    private static JsonObject checkOption(CompletedCheck source) {
        JsonObject option = checkSummary(source.event());
        option.addProperty("id", source.root().operationId().toString());
        option.addProperty("sequence", Long.toString(source.root().sequence()));
        return option;
    }

    private static JsonObject checkSummary(Schema2CharacterRuntime.Event event) {
        var input = event.command().checkInput();
        var result = event.checkResult();
        JsonObject summary = new JsonObject();
        summary.addProperty("type", input.kind() + "_CHECK");
        summary.addProperty("ability", input.abilityKey());
        summary.addProperty("skill", ruleKey(input.proficiency()));
        summary.addProperty("total", result.total());
        summary.addProperty("success", result.success());
        JsonArray dice = new JsonArray();
        dice.add(result.firstD20());
        if (result.secondD20() != null) dice.add(result.secondD20());
        summary.add("dice", dice);
        return summary;
    }

    private static JsonObject proposalRow(UUID id, UUID member, UUID character, String text, String state) {
        JsonObject row = new JsonObject();
        row.addProperty("id", id.toString());
        row.addProperty("memberId", member.toString());
        row.addProperty("characterId", character.toString());
        row.addProperty("text", text);
        row.addProperty("state", state);
        return row;
    }
    private void validateCurrent(Session session, String writer, String precondition, AccessSnapshot current) {
        authorizeCurrent(session, true, current); requireWriter(session, writer);
        if (!same(session.precondition, precondition) || session.candidateRevision != current.revision()) throw denied(409, "PLAYER_VIEW_EXPIRED");
    }
    private static void requireCandidateFocus(AccessSnapshot current, PlayerCandidateFactory.Candidate candidate) {
        var domain = current.snapshot().domains();
        try { CampaignSpaceCommands.requireFocus(domain, candidate.input()); }
        catch (StorageException stale) { throw denied(409, "PLAYER_VIEW_EXPIRED"); }
        if (!CampaignSpaceCommands.focused(domain, UUID.fromString(candidate.characterId())))
            throw denied(409, "PLAYER_VIEW_EXPIRED");
    }
    private void requireWriter(Session session, String connection) {
        Writer writer = writers.get(session.member);
        if (writer == null || !same(writer.sessionToken(),session.token) || !same(writer.connection(), connection)) throw denied(409, "PLAYER_WRITE_CONNECTION_REQUIRED");
    }
    private AccessSnapshot authorize(Session session, boolean writing) {
        AccessSnapshot access = access();
        requireAuthorization(session, writing, access);
        return access;
    }
    private void authorizeCurrent(Session session, boolean writing, AccessSnapshot current) {
        validateLocal(current);
        requireAuthorization(session, writing, current);
    }
    private void requireAuthorization(Session session, boolean writing, AccessSnapshot access) {
        if (session.member == null || !run.equals(session.run) || session.epoch != epoch || !session.status.equals("APPROVED")
                || !run.equals(access.runId()) || epoch != access.epoch()) throw denied(401, "PLAYER_SESSION_EXPIRED");
        requireMember(access, session.member);
        boolean binding = false;
        for (JsonElement e : array(access.localControl(), "bindings")) if (text(e.getAsJsonObject(), "id").equals(session.bindingId) && text(e.getAsJsonObject(),"memberId").equals(session.member.toString()) && Long.parseLong(text(e.getAsJsonObject(), "expires")) > now()) {
            requireBindingVersion(access,e.getAsJsonObject(),session.member); binding = true;
        }
        if (!binding) throw denied(401, "PLAYER_SESSION_EXPIRED");
        if (writing && (!opened || paused(access.localControl()))) throw denied(409, "PLAYER_OPERATIONS_PAUSED");
    }
    private static void requireMember(AccessSnapshot access, UUID member) {
        if (access.snapshot().domains() == null || access.snapshot().domains().participation().members().stream().noneMatch(m -> m.id().equals(member) && m.active())) throw denied(403, "PLAYER_MEMBERSHIP_REVOKED");
    }
    private static void requireBindingVersion(AccessSnapshot access,JsonObject binding,UUID member) {
        if (Long.parseLong(text(binding,"memberVersion")) != access.snapshot().domains().participation().member(member).version()) throw denied(401,"PLAYER_DEVICE_REAPPROVAL_REQUIRED");
    }
    private JsonObject findBinding(String credential, JsonObject local) {
        if (credential != null && credential.matches("[A-Za-z0-9_-]{43}")) for (JsonElement element : array(local, "bindings")) {
            JsonObject row = element.getAsJsonObject(); if (same(text(row, "hash"), hash(credential)) && Long.parseLong(text(row, "expires")) > now()) return row;
        }
        throw denied(401, "PLAYER_DEVICE_REAPPROVAL_REQUIRED");
    }
    private Session newSession() { if (sessions.size() >= MAX_SESSIONS) throw denied(429, "PLAYER_SESSION_CAPACITY"); Session s = new Session(token(), token(), now() + SESSION_MILLIS); sessions.put(s.token, s); return s; }
    private Session requireSession(String token) { Session s = token == null ? null : sessions.get(token); if (s == null) throw denied(401, "PLAYER_SESSION_REQUIRED"); return s; }
    private void expire() { sessions.values().removeIf(s -> s.expires <= now()); }
    private void refreshRun() {
        var status = storage.status();
        if (!run.equals(status.runId()) || epoch != status.epoch()) { sessions.clear(); writers.clear(); proposals.clear(); invitation = null; opened = false; run = status.runId(); epoch = status.epoch(); }
    }
    private AccessSnapshot access() {
        if (!"ACTIVE".equals(storage.status().state())) throw denied(409, "PLAYER_RUN_UNAVAILABLE");
        AccessSnapshot access = storage.accessSnapshot();
        if (access.snapshot().domains() == null) throw denied(409, "PLAYER_RULES_UNAVAILABLE");
        JsonObject local=access.localControl();
        if(local.size()==0) {
            local.addProperty("schemaVersion",1);local.addProperty("runId",access.runId());local.addProperty("paused",false);local.add("bindings",new JsonArray());local.add("attempts",new JsonArray());
            storage.updateLocalPlayerControl(local);access=storage.accessSnapshot();
        }
        validateLocal(access);return access;
    }
    private static void validateLocal(AccessSnapshot access) {
        try {
            JsonObject local=access.localControl();CampaignJson.fields(local,"schemaVersion","runId","paused","bindings","attempts");CampaignJson.protocol(local,"schemaVersion",1);
            if(!CampaignJson.string(local,"runId").equals(access.runId()) || !local.get("paused").isJsonPrimitive() || !local.getAsJsonPrimitive("paused").isBoolean())throw new IllegalArgumentException();
            JsonArray bindings=CampaignJson.array(local,"bindings"),attempts=CampaignJson.array(local,"attempts");
            if(bindings.size()>128 || attempts.size()>MAX_ATTEMPTS)throw new IllegalArgumentException();
            Set<String> ids=new HashSet<>(),hashes=new HashSet<>(),requests=new HashSet<>();
            for(JsonElement element:bindings) {
                JsonObject row=element.getAsJsonObject();CampaignJson.fields(row,"id","memberId","memberVersion","hash","expires");
                String id=CampaignJson.uuid(CampaignJson.string(row,"id")),member=CampaignJson.uuid(CampaignJson.string(row,"memberId"));
                long version=CampaignJson.integer(row,"memberVersion");
                if(!ids.add(id) || version<1 || version>access.snapshot().domains().participation().member(UUID.fromString(member)).version()
                        || !CampaignJson.string(row,"hash").matches("[0-9a-f]{64}") || !hashes.add(CampaignJson.string(row,"hash")) || CampaignJson.integer(row,"expires")<1)throw new IllegalArgumentException();
            }
            for(JsonElement element:attempts) {
                JsonObject row=element.getAsJsonObject();CampaignJson.fields(row,"bindingId","requestId","candidateId","precondition","revision","action","input","characterId");
                if(!ids.contains(CampaignJson.uuid(CampaignJson.string(row,"bindingId"))) || !requests.add(CampaignJson.uuid(CampaignJson.string(row,"requestId")))
                        || !CampaignJson.string(row,"candidateId").matches("[A-Za-z0-9_-]{43}") || !CampaignJson.string(row,"precondition").matches("[A-Za-z0-9_-]{43}")
                        || CampaignJson.integer(row,"revision")>access.revision() || !Set.of("character-command","combat-command").contains(CampaignJson.string(row,"action")))throw new IllegalArgumentException();
                UUID character=UUID.fromString(CampaignJson.uuid(CampaignJson.string(row,"characterId")));
                if(!character.equals(CampaignParticipationCommands.characterFor(CampaignJson.string(row,"action"),CampaignJson.object(row,"input"))))throw new IllegalArgumentException();
            }
        } catch(RuntimeException malformed) { throw denied(503,"PLAYER_SECURITY_UNAVAILABLE"); }
    }
    private <T> T locked(Supplier<T> action) { synchronized (storage) { return action.get(); } }
    private long now() { return clock.millis(); }
    private String token() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static String hash(String value) { return CampaignJson.sha256(value.getBytes(StandardCharsets.US_ASCII)); }
    private static boolean same(String first, String second) { return first != null && second != null && MessageDigest.isEqual(first.getBytes(StandardCharsets.UTF_8), second.getBytes(StandardCharsets.UTF_8)); }
    private static boolean paused(JsonObject local) { return local.has("paused") && local.get("paused").getAsBoolean(); }
    private static JsonArray array(JsonObject object, String key) { return object.has(key) ? object.getAsJsonArray(key).deepCopy() : new JsonArray(); }
    private static String text(JsonObject object, String key) { try { return CampaignJson.string(object, key); } catch (RuntimeException invalid) { throw denied(400, "PLAYER_INVALID_REQUEST"); } }
    private static String uuid(JsonObject object, String key) { try { return CampaignJson.uuid(text(object, key)); } catch (RuntimeException invalid) { throw denied(400, "PLAYER_INVALID_REQUEST"); } }
    private static boolean bool(JsonObject object, String key) { String value = text(object,key); if (!Set.of("true","false").contains(value)) throw denied(400,"PLAYER_INVALID_REQUEST"); return Boolean.parseBoolean(value); }
    private static void fields(JsonObject object, String... keys) { if (!object.keySet().equals(Set.of(keys))) throw denied(400,"PLAYER_INVALID_REQUEST"); }
    private static PlayerGatewayException denied(int status, String code) { return new PlayerGatewayException(status, code); }
}
