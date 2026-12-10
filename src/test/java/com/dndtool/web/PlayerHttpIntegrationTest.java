package com.dndtool.web;

import com.dndtool.service.storage.*;
import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.google.gson.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real HTTPS and SQLite, with explicit certificate trust and the unchanged Host connector. */
class PlayerHttpIntegrationTest {
    @TempDir Path temporary;
    private static final String HOST = "http://127.0.0.1:8080", PLAYER = "https://127.0.0.1:8443";
    private static final String HOST_PLAYERS = HOST + "/api/host/storage/players/";
    private final HttpClient dm = HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(5)).build();

    @Test void trustedHttpsApplicationApprovalSingleWriterAndExactReceiptUseTheRealBoundary() throws Exception {
        try (var launcher = PlayerLoopLauncher.start(temporary.resolve("store"))) {
            var storage = launcher.storage(); CampaignRuleFixtures.create(storage, "玩家原型");
            domain(storage,"character-create",json("name","自己的战士","kind","PC","classKey","fighter","backgroundKey","acolyte"));
            UUID pc = storage.accessSnapshot().snapshot().domains().characters().getFirst().id();
            domain(storage,"character-create",json("name","秘密守卫","kind","NPC","classKey","fighter","backgroundKey","acolyte"));
            var equip = new Command("ITEM_ACQUIRED",null,0,null,null,null,GrowthChoices.EMPTY,null,null,
                    new EquipmentInput(UUID.randomUUID(),CampaignRuleFixtures.rules().rule("equipment.item","item.longsword"),"CARRIED","主持准备"),null);
            JsonObject payload=json("characterId",pc.toString(),"characterVersion","0"); payload.add("command",CampaignDomainCodec.toJson(equip)); domain(storage,"character-command",payload);
            UUID node = PlayerSpaceFixture.placeAtWorld(storage, pc);

            HttpClient trusted = client(launcher); HttpClient second = client(launcher);
            assertThrows(SSLException.class,()->HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(PLAYER+"/player")).GET().build(),HttpResponse.BodyHandlers.ofString()));
            assertEquals(200,get(trusted,PLAYER+"/player").statusCode());
            for(String path:List.of("/","/health","/host/storage","/api/host/storage/state","/api/host/storage/rule-library","/api/host/storage/rule-download","/host/assets/host-storage.js","/WEB-INF/player.html"))
                assertEquals(404,get(trusted,PLAYER+path).statusCode(),path);
            assertEquals(404,get(dm,HOST+"/player").statusCode());
            assertEquals(404,get(trusted,PLAYER+"/player?invitation=secret").statusCode());
            var bootstrap = get(trusted,PLAYER+"/api/player/session");
            String cookie=bootstrap.headers().firstValue("Set-Cookie").orElseThrow();
            assertTrue(cookie.contains("DNDPLAYERSESSION=")); assertTrue(cookie.contains("Secure")); assertTrue(cookie.contains("HttpOnly")); assertTrue(cookie.contains("SameSite=Strict"));
            JsonObject first=body(bootstrap); String csrf=csrf(first);
            JsonObject invite=host("invite",Map.of()); String code=invite.get("invitation").getAsString();
            assertEquals(403,post(trusted,"join",csrf,json("invitation",code,"nickname","同名"),null,"https://wrong.invalid").statusCode());
            first=ok(post(trusted,"join",csrf,json("invitation",code,"nickname","同名"),null,PLAYER)); assertFalse(first.has("view"));
            JsonObject other=ok(get(second,PLAYER+"/api/player/session")); other=ok(post(second,"join",csrf(other),json("invitation",code,"nickname","同名"),null,PLAYER));
            assertFalse(other.has("view"));
            JsonObject applications=hostState(); assertEquals(2,applications.getAsJsonArray("applications").size());
            host("approve",Map.of("applicationId",csrf(first),"memberId",""));
            first=ok(get(trusted,PLAYER+"/api/player/state")); assertEquals("APPROVED",first.getAsJsonObject("session").get("status").getAsString());
            assertNotEquals(csrf,csrf(first)); assertFalse(ok(get(second,PLAYER+"/api/player/state")).has("view"));
            String member=first.getAsJsonObject("session").get("playerKey").getAsString();
            host("control",Map.of("payload",json("characterId",pc.toString(),"memberId",member,"controlVersion","0").toString()));
            JsonObject permission=json("characterId",pc.toString(),"permissionVersion","0");permission.addProperty("sceneId",node.toString());permission.addProperty("active",true);JsonArray operations=new JsonArray();operations.add("CHARACTER_COMMAND");permission.add("actions",operations);
            host("exploration",Map.of("payload",permission.toString()));
            first=ok(get(trusted,PLAYER+"/api/player/state")); assertFalse(first.toString().contains("秘密守卫")); assertFalse(first.toString().contains("epoch")); assertFalse(first.toString().contains("preparationOperationId"));
            first=ok(post(trusted,"takeover",csrf(first),new JsonObject(),null,PLAYER)); String oldWriter=first.get("connectionId").getAsString();
            first=ok(post(trusted,"takeover",csrf(first),new JsonObject(),oldWriter,PLAYER)); String writer=first.get("connectionId").getAsString(); assertNotEquals(oldWriter,writer);
            JsonObject option=first.getAsJsonObject("view").getAsJsonArray("candidates").get(0).getAsJsonObject();
            JsonObject command=json("connectionId",oldWriter,"candidateId",option.get("id").getAsString(),"precondition",option.get("precondition").getAsString(),"requestId",UUID.randomUUID().toString());
            long before=storage.current().revision(); assertEquals(409,post(trusted,"command",csrf(first),command,oldWriter,PLAYER).statusCode()); assertEquals(before,storage.current().revision());
            command.addProperty("connectionId",writer); command.addProperty("dice","20");assertEquals(400,post(trusted,"command",csrf(first),command,writer,PLAYER).statusCode()); command.remove("dice");
            JsonObject accepted=ok(post(trusted,"command",csrf(first),command,writer,PLAYER));assertEquals("ACCEPTED",accepted.getAsJsonObject("receipt").get("state").getAsString());assertEquals(before+1,storage.current().revision());
            JsonObject receipt=json("requestId",command.get("requestId").getAsString(),"candidateId",command.get("candidateId").getAsString(),"precondition",command.get("precondition").getAsString());
            JsonObject checked=ok(post(trusted,"receipt",csrf(accepted),receipt,writer,PLAYER));assertEquals(accepted.get("receipt"),checked.get("receipt"));assertEquals(before+1,storage.current().revision());
            receipt.addProperty("requestId",UUID.randomUUID().toString());assertEquals("UNVERIFIED",ok(post(trusted,"receipt",csrf(checked),receipt,writer,PLAYER)).getAsJsonObject("receipt").get("state").getAsString());
            receipt.add("receiptKey", option.get("receiptKey"));
            assertEquals(403, post(trusted, "receipt-close", csrf(checked), receipt, writer, "https://wrong.invalid").statusCode());
            assertEquals("NOT_EXECUTED", ok(post(trusted, "receipt-close", csrf(checked), receipt, writer, PLAYER)).getAsJsonObject("receipt").get("state").getAsString());
            assertEquals(before + 1, storage.current().revision());
            JsonObject beforeClose = hostState();
            assertTrue(beforeClose.get("invitationOpen").getAsBoolean());
            assertFalse(beforeClose.get("csrf").getAsString().isBlank());
            host("close", Map.of(), beforeClose);

            JsonObject afterClose = hostState();
            assertFalse(afterClose.get("invitationOpen").getAsBoolean());
            assertFalse(afterClose.get("paused").getAsBoolean());
            assertFalse(afterClose.get("csrf").getAsString().isBlank());
            assertEquals("APPROVED", ok(get(trusted, PLAYER + "/api/player/state"))
                    .getAsJsonObject("session").get("status").getAsString());

            host("pause", Map.of("paused", "true"), afterClose);
            assertTrue(hostState().get("paused").getAsBoolean());
            assertFalse(ok(get(trusted, PLAYER + "/api/player/state"))
                    .getAsJsonObject("session").get("writeEnabled").getAsBoolean());
        }
    }

    @Test void proposalsUseExactServerChecksAndShowOnlyTheOwnersReceipt() throws Exception {
        try (var launcher = PlayerLoopLauncher.start(temporary.resolve("proposal-store"))) {
            var storage = launcher.storage();
            CampaignRuleFixtures.create(storage, "规则探索提案");
            domain(storage, "character-create", json("name", "调查员", "kind", "PC", "classKey", "fighter", "backgroundKey", "acolyte"));
            UUID pc = storage.accessSnapshot().snapshot().domains().characters().getFirst().id();
            UUID node = PlayerSpaceFixture.placeAtWorld(storage, pc);
            String scene = PlayerSpaceFixture.send(storage, "scene-create", json("name", "狼舍", "nodeId", node.toString(),
                    "width", "10", "height", "10", "resolution", "RULES")).lastCommand().requestId();
            var place = CampaignSpaceCommands.position(storage.accessSnapshot().snapshot().domains(), pc);
            var entry = json("sceneId", scene); var subjects = new JsonArray();
            subjects.add(json("id", pc.toString(), "version", Long.toString(place.version()), "x", "1", "y", "1", "side", "0"));
            entry.add("subjects", subjects);
            domain(storage, "scene-enter", entry);

            var player = client(launcher);
            var observer = client(launcher);
            String invitation = host("invite", Map.of()).get("invitation").getAsString();
            var playerSeat = approve(player, invitation, "调查者");
            approve(observer, invitation, "旁观者");
            host("control", Map.of("payload", json("characterId", pc.toString(), "memberId",
                    playerSeat.getAsJsonObject("session").get("playerKey").getAsString(), "controlVersion", "0").toString()));

            var proposed = ok(post(player, "proposal", csrf(playerSeat), json("characterId", pc.toString(), "text", "我查看木栏上的刮痕。"), null, PLAYER));
            String proposal = proposals(proposed).get(0).getAsJsonObject().get("id").getAsString();
            var before = storage.accessSnapshot();
            assertEquals(0, hostState().getAsJsonArray("proposals").get(0).getAsJsonObject().getAsJsonArray("checkOptions").size());
            String proposalReason = "观察刮痕的结果。";
            for (String command : List.of("adjudicated-check", "proposal-link-check")) {
                var rejected = hostPost(HOST + "/api/host/storage/domain", "domain", Map.of("action", command, "payload", "{}"), hostState(), UUID.randomUUID().toString());
                assertEquals(409, rejected.statusCode());
                assertEquals("PROPOSAL_COMMAND_REQUIRED", body(rejected).get("code").getAsString());
            }
            assertEquals(before.revision(), storage.current().revision());

            var character = before.snapshot().domains().characters().getFirst();
            var rules = before.snapshot().domains().material().restore();
            var command = new Command(Schema2CharacterRuntime.ROLLED_CHECK, null, 0, null, null, null, GrowthChoices.EMPTY, null,
                    new CheckInput(rules.checkRule(), "ABILITY", "ability.wisdom", null, 14, false, false, "内部判定依据"));
            var standalone = json("characterId", pc.toString(), "characterVersion", Long.toString(character.history().current().version()));
            standalone.add("command", CampaignDomainCodec.toJson(command));
            String source = PlayerSpaceFixture.send(storage, "character-command", standalone).lastCommand().requestId();
            var expected = storage.accessSnapshot().snapshot().domains().characters().getFirst().history().events().getLast().checkResult();
            JsonObject fresh = hostState();
            var eligible = fresh.getAsJsonArray("proposals").get(0).getAsJsonObject().getAsJsonArray("checkOptions");
            assertEquals(source, eligible.get(0).getAsJsonObject().get("id").getAsString());
            var fields = Map.of("proposalId", proposal, "sourceOperationId", source, "reason", proposalReason);
            String requestId = UUID.randomUUID().toString();
            ok(hostPost(HOST_PLAYERS + "proposal-link", "players/proposal-link", fields, fresh, requestId));
            var linked = storage.accessSnapshot();
            assertTrue(linked.snapshot().history().getLast().rolls().isEmpty());
            ok(hostPost(HOST_PLAYERS + "proposal-link", "players/proposal-link", fields, fresh, requestId));
            assertEquals(linked.revision(), storage.current().revision());

            JsonObject receipt = proposals(ok(get(player, PLAYER + "/api/player/state"))).get(0).getAsJsonObject().getAsJsonObject("adjudication");
            assertEquals("LINKED", receipt.get("mode").getAsString());
            assertEquals(source, receipt.get("sourceOperationId").getAsString());
            assertEquals(expected.firstD20(), receipt.getAsJsonArray("dice").get(0).getAsInt());
            assertEquals(expected.total(), receipt.get("total").getAsInt());
            assertFalse(receipt.toString().contains("内部判定依据"));
            assertFalse(receipt.has("difficultyClass"));
            assertTrue(proposals(ok(get(observer, PLAYER + "/api/player/state"))).isEmpty());

            var again = ok(post(player, "proposal", csrf(playerSeat), json("characterId", pc.toString(), "text", "我听听隔壁的动静。"), null, PLAYER));
            String secondProposal = proposals(again).get(0).getAsJsonObject().get("id").getAsString();
            var skill = rules.rule("character.proficiency", "proficiency.skill.perception");
            String skillKey = String.join("/", skill.moduleKey(), skill.ruleType(), skill.ruleKey());
            var executed = host("proposal-execute", Map.of("proposalId", secondProposal, "ability", "ability.wisdom", "skill", skillKey,
                    "dc", "12", "reason", "以感知检定判断是否听到动静。"));
            assertEquals("SKILL_CHECK", executed.getAsJsonArray("proposals").get(0).getAsJsonObject().getAsJsonObject("adjudication").get("type").getAsString());
            assertEquals(1, storage.accessSnapshot().snapshot().history().getLast().rolls().size());
        }
    }

    private JsonObject approve(HttpClient player, String invitation, String name) throws Exception {
        var anonymous = ok(get(player, PLAYER + "/api/player/session"));
        var pending = ok(post(player, "join", csrf(anonymous), json("invitation", invitation, "nickname", name), null, PLAYER));
        host("approve", Map.of("applicationId", csrf(pending), "memberId", ""));
        return ok(get(player, PLAYER + "/api/player/state"));
    }

    private static JsonArray proposals(JsonObject response) { return response.getAsJsonObject("view").getAsJsonArray("proposals"); }

    private static HttpClient client(PlayerLoopLauncher launcher) { return HttpClient.newBuilder().sslContext(launcher.clientTrust()).cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(5)).build(); }
    private JsonObject hostState() throws Exception {
        return ok(get(dm, HOST_PLAYERS + "state"));
    }
    private JsonObject host(String action,Map<String,String> fields) throws Exception {
        return host(action, fields, hostState());
    }
    private JsonObject host(String action, Map<String, String> fields, JsonObject state) throws Exception {
        JsonObject reply = ok(hostPost(HOST_PLAYERS + action, "players/" + action, fields, state, UUID.randomUUID().toString()));
        assertFalse(reply.has("csrf"), () -> "Host " + action + " response contains csrf");
        return reply;
    }
    private HttpResponse<String> hostPost(String url, String action, Map<String, String> fields, JsonObject state, String requestId) throws Exception {
        String epoch = state.get("epoch").getAsString();
        String revision = state.get("revision").getAsString();
        Map<String,List<String>> values=new LinkedHashMap<>();fields.forEach((k,v)->values.put(k,List.of(v)));
        String encoded=String.join("&",fields.entrySet().stream().map(e->encode(e.getKey())+"="+encode(e.getValue())).toList());
        var request=HttpRequest.newBuilder(URI.create(url)).header("Content-Type","application/x-www-form-urlencoded; charset=UTF-8")
                .header("Origin",HOST).header("Sec-Fetch-Site","same-origin").header("Sec-Fetch-Mode","cors").header("Sec-Fetch-Dest","empty")
                .header("X-CSRF-Token",state.get("csrf").getAsString()).header("X-Host-State-Epoch",epoch).header("X-Object-Row-Version",revision)
                .header("X-Request-Id",requestId).header("X-Request-Digest",StorageRequestDigest.sha256(action,epoch,revision,values)).POST(HttpRequest.BodyPublishers.ofString(encoded)).build();
        return dm.send(request, HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> post(HttpClient client,String action,String csrf,JsonObject input,String connection,String origin) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(PLAYER+"/api/player/"+action)).header("Content-Type","application/json").header("Origin",origin).header("Sec-Fetch-Site","same-origin").header("Sec-Fetch-Mode","cors").header("Sec-Fetch-Dest","empty").header("X-CSRF-Token",csrf);
        if(connection!=null)request.header("X-Player-Connection",connection);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(input.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
    private static HttpResponse<String> get(HttpClient client,String url) throws Exception { return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),HttpResponse.BodyHandlers.ofString()); }
    private static JsonObject body(HttpResponse<String> response) { return JsonParser.parseString(response.body()).getAsJsonObject(); }
    private static JsonObject ok(HttpResponse<String> response) { assertEquals(200,response.statusCode(),response.body());return body(response); }
    private static String csrf(JsonObject body) { return body.getAsJsonObject("session").get("csrf").getAsString(); }
    private static String encode(String value) { return URLEncoder.encode(value,StandardCharsets.UTF_8); }
    private static JsonObject json(String...values) { JsonObject o=new JsonObject();for(int i=0;i<values.length;i+=2)o.addProperty(values[i],values[i+1]);return o; }
    private static void domain(CampaignStorageService storage,String action,JsonObject input) { PlayerSpaceFixture.send(storage, action, input); }
}
