package com.dndtool.web;

import com.dndtool.module.composition.ProductionRuleArtifact;
import com.dndtool.module.composition.ProductionSchema2Projection.StoredMember;
import com.dndtool.module.composition.Schema2CompositionKernel;
import com.dndtool.module.composition.Schema2CompositionKernel.Diagnostic;
import com.dndtool.module.composition.Schema2CompositionKernel.Role;
import com.dndtool.module.composition.Schema2CompositionKernel.Schema2Exception;
import com.dndtool.security.HostRequestSecurityFilter;
import com.dndtool.service.storage.CampaignAdjudicationCommands;
import com.dndtool.service.storage.CampaignLimit;
import com.dndtool.service.storage.CampaignPack;
import com.dndtool.service.storage.CampaignStorageService;
import com.dndtool.service.storage.BundledCampaignRules;
import com.dndtool.service.storage.CampaignJson;
import com.dndtool.service.storage.LocalRuleLibrary;
import com.dndtool.service.storage.LocalRuleLibraryException;
import com.dndtool.service.storage.StorageException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Protected Web interface for the rule-selected local campaign and its managed files. */
public final class HostStorageServlet extends HttpServlet {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final int MAX_COMMAND_BYTES = 16 * 1024;
    private static final int MAX_DOMAIN_BYTES = 256 * 1024;
    private static final Set<String> RULE_READS = Set.of("/rule-library", "/rule-review", "/rule-download", "/rule-operation");
    private static final Set<String> RULE_COMMANDS = Set.of("/rule-import", "/rule-import-bundled", "/rule-accept", "/rule-preview", "/rule-recover");
    private static final Set<String> CAMPAIGN_COMMANDS = Set.of("/create", "/open", "/recover", "/save", "/end", "/import",
            "/delete", "/discard", "/domain", "/pack-load", "/pack-upload");
    private static final Set<String> IDENTITY_FIELDS = Set.of("moduleKey", "releaseVersion");
    private static final Set<String> CAPACITY_REASONS = Set.of("S2_CHARACTER_CAPACITY", "S2_COMBAT_CAPACITY", "S2_COMBAT_TIME_CAPACITY");
    private static final Set<String> WEAPON_ATTACK_REJECTION_REASONS = Set.of(
            "ACTION_FLOW_BUSY", "ACTION_FLOW_LIMIT_EXCEEDED", "ACTION_FLOW_RESERVATION_INSUFFICIENT",
            "S2_COMBAT_ACTION_UNAVAILABLE", "S2_COMBAT_ACTOR_INACTIVE", "S2_COMBAT_AMMUNITION_UNAVAILABLE",
            "S2_COMBAT_CHARACTER_NOT_FOUND", "S2_COMBAT_NOT_CURRENT_TURN", "S2_COMBAT_OUT_OF_RANGE",
            "S2_COMBAT_OUT_OF_REACH", "S2_COMBAT_REQUIRED", "S2_COMBAT_TARGET", "S2_COMBAT_TARGET_UNKNOWN",
            "S2_COMBAT_TOTAL_COVER", "S2_COMBAT_WEAPON_NOT_PREPARED", "S2_HEALTH_DEAD", "S2_MONSTER_ACTION_UNSUPPORTED");
    private record StateResponse(CampaignStorageService.HostState host,
            CampaignStorageService.CampaignView campaign, Object result) { }

    @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String action = request.getPathInfo();
        if (action == null && request.getServletPath().equals("/host/storage")) {
            response.setContentType("text/html; charset=UTF-8");
            try (var input = getServletContext().getResourceAsStream("/WEB-INF/storage.html")) {
                if (input == null) { response.sendError(503); return; }
                input.transferTo(response.getOutputStream());
            }
            return;
        }
        if ("/readiness".equals(action)) { readiness(request, response); return; }
        if (action == null || !Set.of("/state", "/download", "/history").contains(action) && !RULE_READS.contains(action)) {
            response.sendError(404); return;
        }
        try {
            if ("/download".equals(action)) { download(request, response); return; }
            CampaignStorageService service = service(request);
            if ("/history".equals(action)) {
                requireQuery(request, Set.of("runId", "epoch", "revision", "before", "filter"));
                String filter = request.getParameter("filter");
                if (!Set.of("all", "notes").contains(filter)) throw new IllegalArgumentException("INVALID_REQUEST");
                var page = service.historyPage(CampaignJson.uuid(request.getParameter("runId")),
                        number(request.getParameter("epoch")), number(request.getParameter("revision")),
                        number(request.getParameter("before")), filter.equals("notes"));
                response.setContentType("application/json; charset=UTF-8");
                response.getWriter().write(JSON.toJson(page));
                return;
            }
            if (RULE_READS.contains(action)) ruleRead(request, response, service.ruleLibrary(), action);
            else writeState(request, response, captureState(service, null, activeSavesOnly(request)));
        }
        catch (LocalRuleLibraryException failure) { ruleError(response, failure); }
        catch (StorageException failure) { error(response, 409, failure.code()); }
        catch (Schema2Exception failure) { compositionError(response, failure); }
        catch (IllegalArgumentException failure) { error(response, 400, "INVALID_REQUEST"); }
        catch (RuntimeException | LinkageError failure) { error(response, 503, StorageApplicationListener.startupError(request.getServletContext())); }
    }

    @Override protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean weaponAttack = false;
        try {
            String action = request.getPathInfo();
            if (action == null || !CAMPAIGN_COMMANDS.contains(action) && !RULE_COMMANDS.contains(action)) {
                response.sendError(404); return;
            }
            boolean ruleCommand = RULE_COMMANDS.contains(action);
            boolean importing = Set.of("/import", "/rule-import", "/pack-upload").contains(action);
            int maximum = switch (action) {
                case "/rule-import" -> ProductionRuleArtifact.MAX_ZIP_BYTES;
                case "/import" -> CampaignJson.MAX_BYTES;
                case "/pack-upload" -> CampaignPack.MAX_BYTES;
                case "/domain" -> MAX_DOMAIN_BYTES * 6 + 1024;
                default -> MAX_COMMAND_BYTES;
            };
            String mediaType = importing ? "application/octet-stream" : "application/x-www-form-urlencoded";
            if (request.getQueryString() != null || request.getContentLengthLong() < 0 || request.getContentLengthLong() > maximum
                    || request.getContentType() == null
                    || !request.getContentType().split(";", 2)[0].equalsIgnoreCase(mediaType)) {
                error(response, 400, "INVALID_REQUEST"); return;
            }
            request.setCharacterEncoding("UTF-8");
            byte[] upload = importing ? request.getInputStream().readNBytes(maximum + 1) : null;
            if (importing && (upload.length == 0 || upload.length != request.getContentLengthLong())) throw new IllegalArgumentException("INVALID_REQUEST");
            Map<String, List<String>> fields = importing ? Map.of("fileSha256", List.of(CampaignJson.sha256(upload))) : fields(request, action);
            String epochText = request.getHeader("X-Host-State-Epoch");
            String revisionText = (String) request.getAttribute(HostRequestSecurityFilter.ROW_VERSION_REQUEST_ATTRIBUTE);
            String requestId = (String) request.getAttribute(HostRequestSecurityFilter.REQUEST_ID_ATTRIBUTE);
            String suppliedDigest = (String) request.getAttribute(HostRequestSecurityFilter.REQUEST_DIGEST_ATTRIBUTE);
            String digest = StorageRequestDigest.sha256(action.substring(1), epochText, revisionText, fields);
            if (suppliedDigest == null || !MessageDigest.isEqual(digest.getBytes(StandardCharsets.US_ASCII), suppliedDigest.getBytes(StandardCharsets.US_ASCII))) {
                error(response, 400, "INVALID_REQUEST_DIGEST"); return;
            }
            long epoch = number(epochText), revision = number(revisionText);
            if ((ruleCommand || Set.of("/create", "/open", "/recover", "/import", "/delete", "/discard", "/pack-load", "/pack-upload").contains(action)) && revision != 0)
                throw new IllegalArgumentException("INVALID_REQUEST");
            CampaignStorageService service = service(request);
            if (ruleCommand) {
                requireEpoch(service, epoch);
                writeRuleResult(response, ruleCommand(service, action, requestId, fields, upload));
                return;
            }
            StateResponse state;
            // Capture the response before a different command can change the run or its revision.
            synchronized (service) {
                // Domain commands check this same epoch in their write transaction, before any effects.
                if (!"/domain".equals(action)) requireEpoch(service, epoch);
                Object result = switch (action) {
                    case "/create" -> fields.containsKey("members")
                            ? service.create(single(fields, "name"), members(fields))
                            : service.create(single(fields, "name"));
                    case "/open" -> service.open(single(fields, "fileKey"));
                    case "/recover" -> service.recover(single(fields, "runId"));
                    case "/import" -> service.importFile(upload);
                    case "/pack-load" -> service.loadBundledPack(single(fields, "packKey"));
                    case "/pack-upload" -> service.loadPack(upload);
                    case "/delete" -> { service.deleteSavedFile(single(fields, "fileKey")); yield null; }
                    case "/discard" -> { service.discardResidual(single(fields, "runId")); yield null; }
                    case "/domain" -> {
                        String domainAction = single(fields, "action");
                        if (CampaignAdjudicationCommands.requiresProposal(domainAction))
                            throw new StorageException("PROPOSAL_COMMAND_REQUIRED", "This command requires the Host proposal endpoint");
                        JsonObject payload = domainPayload(single(fields, "payload"));
                        weaponAttack = "combat-command".equals(domainAction) && payload.get("command") instanceof JsonObject command
                                && new JsonPrimitive("ATTACK").equals(command.get("kind"));
                        yield service.domainCommand(requestId, epoch, revision, domainAction, payload);
                    }
                    case "/save" -> service.save(requestId, epoch, revision);
                    case "/end" -> service.end(requestId, epoch, revision);
                    default -> throw new IllegalArgumentException("INVALID_REQUEST");
                };
                if (Set.of("/open", "/recover", "/pack-load", "/pack-upload").contains(action)
                        && "return=minimal".equalsIgnoreCase(request.getHeader("Prefer"))) {
                    response.setHeader("Preference-Applied", "return=minimal");
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return;
                }
                state = captureState(service, result, activeSavesOnly(request));
            }
            writeState(request, response, state);
        } catch (LocalRuleLibraryException failure) {
            ruleError(response, failure);
        } catch (StorageException failure) {
            String code = failure.code(), message = failure.getMessage();
            String reason = "DOMAIN_REJECTED".equals(code) && message != null
                    && (CAPACITY_REASONS.contains(message) || weaponAttack && WEAPON_ATTACK_REJECTION_REASONS.contains(message))
                    ? message : null;
            error(response, "INVALID_CAMPAIGN_PACK".equals(code) ? 400 : 409, code, reason, failure.excess());
        } catch (Schema2Exception failure) {
            compositionError(response, failure);
        } catch (IllegalArgumentException failure) {
            error(response, 400, "INVALID_REQUEST");
        } catch (Exception | LinkageError failure) {
            error(response, 503, StorageApplicationListener.startupError(request.getServletContext()));
        }
    }

    private static CampaignStorageService service(HttpServletRequest request) {
        return StorageApplicationListener.service(request.getServletContext());
    }

    /** Read-only deployment check; liveness alone does not establish a usable campaign store. */
    private static void readiness(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            CampaignStorageService service = service(request);
            JsonObject body = new JsonObject();
            boolean ready;
            synchronized (service) {
                var status = service.status();
                if ("ACTIVE".equals(status.state())) service.current();
                ready = Set.of("IDLE", "ACTIVE").contains(status.state());
                body.addProperty("status", ready ? "OK" : "ERROR");
                body.addProperty("mode", "SQLITE");
                body.addProperty("ready", ready);
                body.addProperty("state", status.state());
                if (!ready) body.addProperty("code", "BLOCKED".equals(status.state())
                        ? "STORAGE_BLOCKED" : "STORAGE_RECOVERY_REQUIRED");
            }
            response.setStatus(ready ? 200 : 503);
            response.setContentType("application/json; charset=UTF-8");
            response.getWriter().write(JSON.toJson(body));
        } catch (RuntimeException | LinkageError failure) {
            response.setStatus(503);
            response.setContentType("application/json; charset=UTF-8");
            response.getWriter().write("{\"status\":\"ERROR\",\"mode\":\"SQLITE\",\"ready\":false,"
                    + "\"state\":\"UNAVAILABLE\",\"code\":"
                    + JsonSupport.quote(StorageApplicationListener.startupError(request.getServletContext())) + "}");
        }
    }

    private static Map<String, List<String>> fields(HttpServletRequest request, String action) {
        Set<String> submittedKeys = request.getParameterMap().keySet();
        Set<String> expected = switch (action) {
            case "/create" -> submittedKeys.contains("members") ? Set.of("name", "members") : Set.of("name");
            case "/open", "/delete" -> Set.of("fileKey");
            case "/pack-load" -> Set.of("packKey");
            case "/recover", "/discard" -> Set.of("runId");
            case "/domain" -> Set.of("action", "payload");
            case "/rule-import-bundled" -> Set.of("member");
            case "/rule-accept" -> Set.of("member", "reviewProtocol");
            case "/rule-preview" -> Set.of("members");
            case "/rule-recover" -> Set.of("operationId");
            default -> Set.of();
        };
        if (!submittedKeys.equals(expected)) throw new IllegalArgumentException("INVALID_REQUEST");
        Map<String, List<String>> values = new LinkedHashMap<>();
        for (String key : expected) {
            String[] submitted = request.getParameterValues(key);
            int maximum = "members".equals(key) ? Schema2CompositionKernel.MAX_PACKAGES : 1;
            if (submitted == null || submitted.length == 0 || submitted.length > maximum)
                throw new IllegalArgumentException("INVALID_REQUEST");
            values.put(key, List.copyOf(Arrays.asList(submitted)));
        }
        return values;
    }

    private static Object ruleCommand(CampaignStorageService service, String action, String requestId,
            Map<String, List<String>> fields, byte[] upload) {
        if ("/rule-preview".equals(action)) return service.previewRules(members(fields));
        LocalRuleLibrary library = service.ruleLibrary();
        return switch (action) {
            case "/rule-import" -> library.importArtifact(CampaignJson.uuid(requestId), upload);
            case "/rule-import-bundled" -> {
                StoredMember selected = member(single(fields, "member"));
                var artifact = BundledCampaignRules.importCandidate(selected);
                yield library.importArtifact(CampaignJson.uuid(requestId), artifact.originalZip());
            }
            case "/rule-accept" -> library.accept(CampaignJson.uuid(requestId), member(single(fields, "member")),
                    single(fields, "reviewProtocol"), "local-dm");
            case "/rule-recover" -> library.recover(CampaignJson.uuid(single(fields, "operationId")));
            default -> throw new IllegalArgumentException("INVALID_REQUEST");
        };
    }

    private static void ruleRead(HttpServletRequest request, HttpServletResponse response, LocalRuleLibrary library, String action)
            throws IOException {
        if ("/rule-library".equals(action)) {
            requireQuery(request, Set.of());
            writeRuleResult(response, Map.of("inventory", library.inventory(), "bundled", BundledCampaignRules.candidates(),
                    "maxZipBytes", ProductionRuleArtifact.MAX_ZIP_BYTES, "maxMembers", Schema2CompositionKernel.MAX_PACKAGES));
            return;
        }
        if ("/rule-operation".equals(action)) {
            requireQuery(request, Set.of("operationId"));
            writeRuleResult(response, library.inspect(CampaignJson.uuid(request.getParameter("operationId"))));
            return;
        }
        boolean downloading = "/rule-download".equals(action);
        requireQuery(request, downloading ? Set.of("moduleKey", "releaseVersion", "rawZipSha256") : IDENTITY_FIELDS);
        String moduleKey = request.getParameter("moduleKey"), releaseVersion = request.getParameter("releaseVersion");
        validateIdentity(moduleKey, releaseVersion);
        String raw = downloading ? request.getParameter("rawZipSha256") : null;
        if (downloading && !validDigest(raw)) throw new IllegalArgumentException("INVALID_REQUEST");
        var review = library.review(moduleKey, releaseVersion);
        if (downloading) {
            if (!raw.equals(review.imported().member().rawZipSha256())) throw new StorageException("RULE_MEMBER_MISMATCH", "Rule download identity differs");
            byte[] zip = review.artifact().originalZip();
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", "attachment; filename=\"rule-" + raw + ".zip\"");
            response.setHeader("Cache-Control", "no-store");
            response.setContentLength(zip.length);
            response.getOutputStream().write(zip);
            return;
        }
        JsonObject result = new JsonObject();
        result.add("imported", JSON.toJsonTree(review.imported()));
        result.add("acceptance", JSON.toJsonTree(review.acceptance()));
        result.addProperty("reviewProtocol", LocalRuleLibrary.REVIEW_PROTOCOL);
        result.add("declaration", JsonParser.parseString(new String(review.artifact().logicalJson(), StandardCharsets.UTF_8)));
        writeRuleResult(response, result);
    }

    private static void requireQuery(HttpServletRequest request, Set<String> fields) {
        if (!request.getParameterMap().keySet().equals(fields)
                || fields.stream().anyMatch(field -> request.getParameterValues(field).length != 1))
            throw new IllegalArgumentException("INVALID_REQUEST");
    }

    private static List<StoredMember> members(Map<String, List<String>> fields) {
        return fields.get("members").stream().map(HostStorageServlet::member).toList();
    }

    private static StoredMember member(String value) {
        String[] parts = value.split("@", -1);
        if (parts.length != 5 || !validDigest(parts[2]) || !validDigest(parts[3])) throw new IllegalArgumentException("INVALID_REQUEST");
        validateIdentity(parts[0], parts[1]);
        return new StoredMember(parts[0], parts[1], Role.valueOf(parts[4]), parts[2], parts[3]);
    }

    private static void validateIdentity(String moduleKey, String releaseVersion) {
        if (!moduleKey.matches("[a-z][a-z0-9_]{0,63}") || !releaseVersion.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
            throw new IllegalArgumentException("INVALID_REQUEST");
    }

    private static boolean validDigest(String value) { return value.matches("[0-9a-f]{64}"); }

    private static void download(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!request.getParameterMap().keySet().equals(Set.of("fileKey")) || request.getParameterValues("fileKey").length != 1) {
            error(response, 400, "INVALID_REQUEST"); return;
        }
        String fileKey = CampaignJson.uuid(request.getParameter("fileKey"));
        CampaignStorageService managed = service(request);
        synchronized (managed) {
            var file = managed.savedFile(fileKey);
            response.setContentType("application/json; charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"campaign-" + fileKey + ".json\"");
            response.setHeader("Cache-Control", "no-store");
            try (var input = Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                input.transferTo(response.getOutputStream());
            }
        }
    }

    private static String single(Map<String, List<String>> fields, String name) { return fields.get(name).getFirst(); }
    private static JsonObject domainPayload(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DOMAIN_BYTES) throw new IllegalArgumentException("INVALID_REQUEST");
        return CampaignJson.read(bytes);
    }
    private static long number(String value) {
        if (value == null || !value.matches("0|[1-9][0-9]*")) throw new IllegalArgumentException("INVALID_REQUEST");
        return Long.parseLong(value);
    }

    private static void requireEpoch(CampaignStorageService service, long epoch) {
        if (service.currentHostEpoch() != epoch) throw new StorageException("STALE_EPOCH", "Refresh the current Host epoch");
    }

    private static boolean activeSavesOnly(HttpServletRequest request) {
        return "active-saves".equalsIgnoreCase(request.getHeader("Prefer"));
    }

    private static StateResponse captureState(CampaignStorageService service, Object result, boolean activeSavesOnly) {
        // POST retains the monitor through capture. A GET lets the service scope it to live state.
        if (result instanceof CampaignStorageService.CampaignView accepted) {
            var host = service.hostState(activeSavesOnly);
            return new StateResponse(host, "ACTIVE".equals(host.status().state()) ? accepted : null, result);
        }
        var workspace = service.hostWorkspace(activeSavesOnly);
        return new StateResponse(workspace.host(), workspace.campaign(), result);
    }

    private static void writeState(HttpServletRequest request, HttpServletResponse response, StateResponse state) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("status", "OK");
        var host = state.host();
        if (state.campaign() != null && activeSavesOnly(request)) response.setHeader("Preference-Applied", "active-saves");
        JsonObject storage = JSON.toJsonTree(host.status()).getAsJsonObject();
        storage.addProperty("epoch", Long.toString(host.status().epoch()));
        storage.addProperty("lastSavedFileKey", host.lastSavedFileKey());
        storage.addProperty("lastSavedFileAvailable", host.lastSavedFileAvailable());
        storage.addProperty("sourceFileKey", host.sourceFileKey());
        storage.addProperty("sourceEventTail", host.sourceEventTail());
        storage.addProperty("runSavedFileKey", host.runSavedFileKey());
        body.add("storage", storage);
        body.add("savedCampaigns", JSON.toJsonTree(host.savedCampaigns()));
        var current = state.campaign();
        if (current != null) {
            JsonObject campaign = new JsonObject();
            campaign.addProperty("campaignId", current.campaignId());
            campaign.addProperty("name", current.name());
            campaign.addProperty("revision", current.revision());
            campaign.addProperty("epoch", Long.toString(current.epoch()));
            campaign.add("history", JSON.toJsonTree(current.history()));
            campaign.add("lastCommand", JsonNull.INSTANCE);
            campaign.add("domain", current.domain());
            body.add("campaign", campaign);
        } else body.add("campaign", JsonNull.INSTANCE);
        Object csrf = request.getAttribute(HostRequestSecurityFilter.CSRF_TOKEN_REQUEST_ATTRIBUTE);
        if (csrf == null && request.getSession(false) != null)
            csrf = request.getSession(false).getAttribute(HostRequestSecurityFilter.CSRF_TOKEN_SESSION_ATTRIBUTE);
        body.addProperty("csrf", csrf instanceof String token ? token : null);
        if (state.result() instanceof CampaignStorageService.SaveResult saved) body.addProperty("savedFile", saved.fileKey());
        if (state.result() instanceof CampaignStorageService.ImportResult imported) body.addProperty("importedFile", imported.fileKey());
        if (state.result() instanceof CampaignStorageService.CampaignView accepted && accepted.lastCommand() != null)
            body.add("commandResult", JSON.toJsonTree(accepted.lastCommand()));
        response.setContentType("application/json; charset=UTF-8");
        response.setStatus(200);
        response.getWriter().write(JSON.toJson(body));
    }

    private static void error(HttpServletResponse response, int status, String code) throws IOException {
        error(response, status, code, null, null);
    }

    private static void error(HttpServletResponse response, int status, String code, String reason,
            CampaignLimit.Excess excess) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("status", "ERROR");
        body.addProperty("code", code);
        if (reason != null) body.addProperty("reason", reason);
        if (excess != null) body.add("capacityExceeded", JSON.toJsonTree(excess));
        response.setStatus(status);
        response.setContentType("application/json; charset=UTF-8");
        response.getWriter().write(JSON.toJson(body));
    }

    private static void writeRuleResult(HttpServletResponse response, Object result) throws IOException {
        writeRuleJson(response, 200, Map.of("status", "OK", "result", result));
    }

    private static void ruleError(HttpServletResponse response, LocalRuleLibraryException failure) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("status", "ERROR");
        body.addProperty("code", failure.code());
        if (failure.operationId() != null) body.addProperty("operationId", failure.operationId());
        var issues = new JsonArray();
        if (failure.issue() != null) issues.add(JSON.toJsonTree(failure.issue()));
        if ("RULE_PACKAGE_INVALID".equals(failure.code()) && failure.getCause() instanceof Schema2Exception invalid)
            issues.addAll(diagnosticIssues(invalid.diagnostic()));
        body.add("issues", issues);
        writeRuleJson(response, 409, body);
    }

    private static void compositionError(HttpServletResponse response, Schema2Exception failure) throws IOException {
        var diagnostic = failure.diagnostic();
        writeRuleJson(response, 409, Map.of("status", "ERROR", "code", diagnostic.code(), "issues", diagnosticIssues(diagnostic)));
    }

    private static JsonArray diagnosticIssues(Diagnostic diagnostic) {
        var issues = new JsonArray();
        diagnostic.locations().stream().limit(Schema2CompositionKernel.MAX_PACKAGES).forEach(location -> {
            JsonObject issue = new JsonObject();
            issue.addProperty("diagnosticCode", diagnostic.code());
            issue.addProperty("stage", diagnostic.stage().name());
            issue.addProperty("moduleKey", location.moduleKey());
            issue.addProperty("releaseVersion", location.releaseVersion());
            issue.addProperty("expectedRawZipSha256", location.rawZipSha256());
            issue.addProperty("path", diagnosticPath(location.path()));
            String pointer = location.pointer();
            if (pointer != null && pointer.codePointCount(0, pointer.length()) <= 512 && pointer.codePoints().noneMatch(Character::isISOControl))
                issue.addProperty("pointer", pointer);
            issue.addProperty("byteOffset", location.byteOffset());
            issues.add(issue);
        });
        return issues;
    }

    private static String diagnosticPath(String path) {
        if (path == null) return null;
        // Unsafe entry names are reported at their container offset without echoing an absolute or traversal path.
        return path.length() <= 240 && path.matches("(?:\\$[a-z]+|[A-Za-z0-9][A-Za-z0-9._-]*(?:/[A-Za-z0-9][A-Za-z0-9._-]*)*)")
                ? path : "$zip";
    }

    private static void writeRuleJson(HttpServletResponse response, int status, Object body) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json; charset=UTF-8");
        response.setStatus(status);
        response.getWriter().write(JSON.toJson(body));
    }
}
