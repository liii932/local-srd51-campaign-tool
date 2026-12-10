package com.dndtool.service.storage;

import com.dndtool.service.Schema2CharacterRuntime;
import com.dndtool.service.Schema2CharacterRuntime.*;
import com.google.gson.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PlayerGatewayServiceTest {
    @TempDir Path temporary;
    @Test void eachApplicationRequiresExplicitApprovalAndRotatesCredentialsWithoutExposingPendingData() throws Exception {
        try (CampaignStorageService storage = storage()) {
            PlayerGatewayService gateway = new PlayerGatewayService(storage);
            JsonObject invitation = host(gateway,storage,"invite",object());
            PlayerGatewayService.Reply first = apply(gateway,invitation,"同名");
            PlayerGatewayService.Reply second = apply(gateway,invitation,"同名");
            assertEquals("WAITING",first.body().getAsJsonObject("session").get("status").getAsString());
            assertFalse(first.body().has("view"));
            assertEquals(2,gateway.hostState().getAsJsonArray("applications").size());
            String application = csrf(first);
            host(gateway,storage,"approve",object("applicationId",application,"memberId",""));
            assertEquals("PLAYER_SESSION_EXPIRED",assertThrows(PlayerGatewayException.class,()->gateway.post(first.sessionToken(),csrf(first),null,"takeover",object(),null)).code());
            PlayerGatewayService.Reply approved = gateway.read(first.sessionToken(),null,false);
            assertEquals("APPROVED",approved.body().getAsJsonObject("session").get("status").getAsString());
            assertNotNull(approved.deviceToken()); assertNotEquals(first.sessionToken(),approved.sessionToken());
            assertNotEquals(csrf(first),csrf(approved));
            assertEquals(401,assertThrows(PlayerGatewayException.class,()->gateway.read(first.sessionToken(),null,false)).status());
            assertEquals("WAITING",gateway.read(second.sessionToken(),null,false).body().getAsJsonObject("session").get("status").getAsString());
            host(gateway,storage,"close",object());
            assertEquals("APPROVED",gateway.read(approved.sessionToken(),null,false).body().getAsJsonObject("session").get("status").getAsString());
            assertEquals(1,storage.accessSnapshot().snapshot().domains().participation().members().size());
        }
    }
    @Test void authenticatedTabsAndDevicesHaveOneExplicitWriterAndRecoveryDoesNotRestoreWritePermission() throws Exception {
        try (CampaignStorageService storage = storage()) {
            PlayerGatewayService gateway = new PlayerGatewayService(storage); JsonObject invite=host(gateway,storage,"invite",object());
            var first=approve(gateway,storage,apply(gateway,invite,"甲"),"");
            String member=first.body().getAsJsonObject("session").get("playerKey").getAsString();
            var second=approve(gateway,storage,apply(gateway,invite,"另一个设备"),member);
            var firstWriter=gateway.post(first.sessionToken(),csrf(first),null,"takeover",object(),null);
            String old=firstWriter.body().get("connectionId").getAsString();
            assertTrue(gateway.read(first.sessionToken(),old,false).body().getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            var secondWriter=gateway.post(second.sessionToken(),csrf(second),null,"takeover",object(),null);
            String current=secondWriter.body().get("connectionId").getAsString();
            assertFalse(gateway.read(first.sessionToken(),old,false).body().getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            assertFalse(gateway.read(first.sessionToken(),current,false).body().getAsJsonObject("session").get("writeEnabled").getAsBoolean());
            PlayerGatewayService restarted=new PlayerGatewayService(storage);
            var anonymous=restarted.read(null,null,true);
            assertEquals("PLAYER_HOST_REOPEN_REQUIRED",assertThrows(PlayerGatewayException.class,()->restarted.post(anonymous.sessionToken(),csrf(anonymous),null,"resume",object(),first.deviceToken())).code());
            host(restarted,storage,"pause",object("paused","false"));
            var restored=restarted.post(anonymous.sessionToken(),csrf(anonymous),null,"resume",object(),first.deviceToken());
            assertEquals(member,restored.body().getAsJsonObject("session").get("playerKey").getAsString());
            assertFalse(restored.body().getAsJsonObject("session").get("writeEnabled").getAsBoolean());
        }
    }
    @Test void revokedMemberCannotReadOrVerifyAndSecurityMaterialNeverEntersPortableFile() throws Exception {
        try (CampaignStorageService storage=storage()) {
            PlayerGatewayService gateway=new PlayerGatewayService(storage); JsonObject invite=host(gateway,storage,"invite",object());
            var approved=approve(gateway,storage,apply(gateway,invite,"甲"),"");
            String member=approved.body().getAsJsonObject("session").get("playerKey").getAsString();
            var missing=gateway.post(approved.sessionToken(),csrf(approved),null,"receipt",object("requestId",UUID.randomUUID().toString(),"candidateId","missing","precondition","missing"),null);
            assertEquals("UNVERIFIED",missing.body().getAsJsonObject("receipt").get("state").getAsString());
            var view=storage.current(); String file=storage.save(UUID.randomUUID().toString(),view.epoch(),view.revision()).fileKey();
            String bytes=Files.readString(storage.savedFile(file));
            for(String secret:List.of(approved.sessionToken(),approved.deviceToken(),csrf(approved),invite.get("invitation").getAsString(),"bindings","attempts"))assertFalse(bytes.contains(secret),secret);
            JsonObject revoke=object("memberId",member,"memberVersion","1","name","甲");revoke.addProperty("active",false);
            host(gateway,storage,"member",object("payload",new Gson().toJson(revoke)));
            assertEquals("PLAYER_SESSION_REQUIRED",assertThrows(PlayerGatewayException.class,()->gateway.read(approved.sessionToken(),null,false)).code());
            assertEquals("PLAYER_SESSION_REQUIRED",assertThrows(PlayerGatewayException.class,()->gateway.post(approved.sessionToken(),csrf(approved),null,"receipt",object("requestId",UUID.randomUUID().toString(),"candidateId","missing","precondition","missing"),null)).code());
            revoke.addProperty("memberVersion","2");revoke.addProperty("active",true);var current=storage.current();storage.domainCommand(UUID.randomUUID().toString(),current.epoch(),current.revision(),"member-update",revoke);
            var anonymous=gateway.read(null,null,true);
            assertEquals("PLAYER_DEVICE_REAPPROVAL_REQUIRED",assertThrows(PlayerGatewayException.class,()->gateway.post(anonymous.sessionToken(),csrf(anonymous),null,"resume",object(),approved.deviceToken())).code());
        }
    }
    @Test void malformedJoinAndWrongCsrfDoNotCreateAnApplication() throws Exception {
        try(CampaignStorageService storage=storage()) {
            PlayerGatewayService gateway=new PlayerGatewayService(storage); JsonObject invite=host(gateway,storage,"invite",object());var anonymous=gateway.read(null,null,true);
            JsonObject input=object("invitation",invite.get("invitation").getAsString(),"nickname","甲");
            assertEquals(403,assertThrows(PlayerGatewayException.class,()->gateway.post(anonymous.sessionToken(),"wrong",null,"join",input,null)).status());
            input.addProperty("extra","untrusted");assertEquals(400,assertThrows(PlayerGatewayException.class,()->gateway.post(anonymous.sessionToken(),csrf(anonymous),null,"join",input,null)).status());
            input.remove("extra");input.addProperty("nickname","甲\u0085");
            assertEquals("PLAYER_INVALID_NICKNAME",assertThrows(PlayerGatewayException.class,()->gateway.post(anonymous.sessionToken(),csrf(anonymous),null,"join",input,null)).code());
            assertEquals(0,gateway.hostState().getAsJsonArray("applications").size());
        }
    }
    @Test void malformedPrivateControlFailsClosedAndDirectCoreMemberVersionsInvalidateOldCredentials() throws Exception {
        try(CampaignStorageService storage=storage()) {
            PlayerGatewayService gateway=new PlayerGatewayService(storage);JsonObject invite=host(gateway,storage,"invite",object());var approved=approve(gateway,storage,apply(gateway,invite,"甲"),"");
            String member=approved.body().getAsJsonObject("session").get("playerKey").getAsString();
            JsonObject edit=object("memberId",member,"memberVersion","1","name","甲");edit.addProperty("active",false);var view=storage.current();storage.domainCommand(UUID.randomUUID().toString(),view.epoch(),view.revision(),"member-update",edit);
            edit.addProperty("memberVersion","2");edit.addProperty("active",true);view=storage.current();storage.domainCommand(UUID.randomUUID().toString(),view.epoch(),view.revision(),"member-update",edit);
            assertEquals("PLAYER_DEVICE_REAPPROVAL_REQUIRED",assertThrows(PlayerGatewayException.class,()->gateway.read(approved.sessionToken(),null,false)).code());
            JsonObject local=storage.localPlayerControl();local.addProperty("unexpected","tampered");storage.updateLocalPlayerControl(local);
            assertEquals("PLAYER_SECURITY_UNAVAILABLE",assertThrows(PlayerGatewayException.class,gateway::hostState).code());
        }
    }
    @Test void repeatedInvalidJoinAndPollingConsumeBoundedSessionBudgets() throws Exception {
        try(CampaignStorageService storage=storage()) {
            PlayerGatewayService gateway=new PlayerGatewayService(storage,Clock.fixed(Instant.parse("2026-11-04T00:00:00Z"),ZoneOffset.UTC));host(gateway,storage,"invite",object());
            var session=gateway.read(null,null,true);
            for(int i=0;i<5;i++)assertEquals("PLAYER_INVITATION_INVALID",assertThrows(PlayerGatewayException.class,()->gateway.post(session.sessionToken(),csrf(session),null,"join",object("invitation","wrong","nickname","甲"),null)).code());
            assertEquals(429,assertThrows(PlayerGatewayException.class,()->gateway.post(session.sessionToken(),csrf(session),null,"join",object("invitation","wrong","nickname","甲"),null)).status());
            for(int i=0;i<7;i++)gateway.read(session.sessionToken(),null,false);
            assertEquals(429,assertThrows(PlayerGatewayException.class,()->gateway.read(session.sessionToken(),null,false)).status());assertEquals(0,gateway.hostState().getAsJsonArray("applications").size());
        }
    }

    @Test void proposalCanLinkOneLaterOwnedCheckAndKeepItsResultWhenTheFileReopens() throws Exception {
        try (var storage = storage()) {
            var gateway = new PlayerGatewayService(storage);
            var invite = host(gateway, storage, "invite", object());
            var player = approve(gateway, storage, apply(gateway, invite, "甲"), "");
            var observer = approve(gateway, storage, apply(gateway, invite, "乙"), "");
            String member = member(player);
            UUID character = rulesPc(storage, "学徒", member);
            UUID other = rulesPc(storage, "伙伴", member(observer));
            PlayerSpaceFixture.placeAtWorld(storage, character, other);
            String early = roll(storage, character);
            var first = gateway.post(player.sessionToken(), csrf(player), null, "proposal", object("characterId", character.toString(), "text", "我仔细观察门锁。"), null);
            String id = playerProposals(first).get(0).getAsJsonObject().get("id").getAsString();
            var second = gateway.post(player.sessionToken(), csrf(player), null, "proposal", object("characterId", character.toString(), "text", "我检查门的铰链。"), null);
            String otherProposal = playerProposals(second).get(1).getAsJsonObject().get("id").getAsString();
            var beforeChecks = storage.accessSnapshot();

            String otherRoll = roll(storage, other);
            String source = roll(storage, character);
            var original = storage.accessSnapshot();
            var check = original.snapshot().domains().characters().stream().filter(card -> card.id().equals(character)).findFirst().orElseThrow()
                    .history().events().getLast().checkResult();
            var candidates = gateway.hostState().getAsJsonArray("proposals").get(0).getAsJsonObject().getAsJsonArray("checkOptions");
            assertEquals(1, candidates.size());
            assertEquals(source, candidates.get(0).getAsJsonObject().get("id").getAsString());
            for (String invalid : List.of(early, otherRoll, UUID.randomUUID().toString())) {
                JsonObject bad = object("proposalId", id, "sourceOperationId", invalid, "reason", "观察结果");
                assertEquals("CHECK_LINK_INELIGIBLE", assertThrows(StorageException.class, () -> host(gateway, storage, "proposal-link", bad)).code());
            }
            assertEquals(original.snapshot(), storage.accessSnapshot().snapshot());

            JsonObject link = object("proposalId", id, "sourceOperationId", source, "reason", "观察结果");
            String request = UUID.randomUUID().toString();
            assertEquals("STALE_REVISION", assertThrows(StorageException.class,
                    () -> gateway.hostCommand("proposal-link", link, request, beforeChecks.epoch(), beforeChecks.revision())).code());
            gateway.hostCommand("proposal-link", link, request, original.epoch(), original.revision());
            var linked = storage.accessSnapshot();
            var root = linked.snapshot().history().getLast();
            assertEquals(source, CampaignDomainCodec.decode(root.after().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    CampaignAdjudicationData.LinkAudit.class).link().sourceOperationId().toString());
            assertEquals(original.revision() + 1, linked.revision());
            assertTrue(root.rolls().isEmpty());
            assertTrue(root.characterOperations().isEmpty());
            assertEquals(original.snapshot().domains().characters(), linked.snapshot().domains().characters());
            gateway.hostCommand("proposal-link", link, request, original.epoch(), original.revision());
            assertEquals(linked.snapshot(), storage.accessSnapshot().snapshot());
            JsonObject mismatch = link.deepCopy(); mismatch.addProperty("reason", "不同说明");
            assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(StorageException.class,
                    () -> gateway.hostCommand("proposal-link", mismatch, request, original.epoch(), original.revision())).code());
            JsonObject duplicate = link.deepCopy(); duplicate.addProperty("proposalId", otherProposal);
            assertEquals("CHECK_ALREADY_LINKED", assertThrows(StorageException.class, () -> host(gateway, storage, "proposal-link", duplicate)).code());
            assertTrue(playerProposals(gateway.read(observer.sessionToken(), null, false)).isEmpty());
            var receipt = playerProposals(gateway.read(player.sessionToken(), null, false)).get(1).getAsJsonObject().getAsJsonObject("adjudication");
            assertEquals(check.total(), receipt.get("total").getAsInt());
            assertEquals(check.firstD20(), receipt.getAsJsonArray("dice").get(0).getAsInt());
            assertFalse(receipt.has("dc"));
            assertFalse(receipt.toString().contains("内部备注"));

            CampaignSpaceFixtures.command(storage, "control-set", object("characterId", character.toString(), "memberId", member(observer), "controlVersion", "1"));
            CampaignSpaceFixtures.command(storage, "control-set", object("characterId", character.toString(), "memberId", member, "controlVersion", "2"));
            var reacquired = storage.accessSnapshot();
            JsonObject expired = object("proposalId", otherProposal, "ability", "ability.wisdom", "skill", "", "dc", "12", "reason", "查看铰链");
            assertEquals("PLAYER_PROPOSAL_EXPIRED", assertThrows(PlayerGatewayException.class, () -> host(gateway, storage, "proposal-execute", expired)).code());
            assertEquals(reacquired.snapshot(), storage.accessSnapshot().snapshot());
            assertEquals("EXPIRED", playerProposals(gateway.read(player.sessionToken(), null, false)).get(0).getAsJsonObject().get("state").getAsString());

            var restarted = new PlayerGatewayService(storage);
            host(restarted, storage, "pause", object("paused", "false"));
            var anonymous = restarted.read(null, null, true);
            var resume = restarted.post(anonymous.sessionToken(), csrf(anonymous), null, "resume", object(), player.deviceToken());
            assertEquals(receipt, playerProposals(resume).get(0).getAsJsonObject().get("adjudication"));

            String file = storage.end(UUID.randomUUID().toString(), reacquired.epoch(), reacquired.revision()).fileKey();
            storage.open(file);
            var reopened = new PlayerGatewayService(storage);
            var reopenedInvite = host(reopened, storage, "invite", object());
            var rebound = approve(reopened, storage, apply(reopened, reopenedInvite, "甲"), member);
            assertEquals(receipt, playerProposals(rebound).get(0).getAsJsonObject().get("adjudication"));
            assertEquals(0, storage.current().revision());
        }
    }

    private static UUID rulesPc(CampaignStorageService storage, String name, String member) {
        CampaignSpaceFixtures.command(storage, "character-create", object("name", name, "kind", "PC", "classKey", "fighter", "backgroundKey", "acolyte"));
        UUID id = storage.accessSnapshot().snapshot().history().getLast().subjectId();
        CampaignSpaceFixtures.command(storage, "control-set", object("characterId", id.toString(), "memberId", member, "controlVersion", "0"));
        return id;
    }

    private static String roll(CampaignStorageService storage, UUID id) {
        var state = storage.accessSnapshot().snapshot().domains();
        var character = state.characters().stream().filter(card -> card.id().equals(id)).findFirst().orElseThrow();
        var command = new Command(Schema2CharacterRuntime.ROLLED_CHECK, null, 0, null, null, null, GrowthChoices.EMPTY, null,
                new CheckInput(state.material().restore().checkRule(), "ABILITY", "ability.wisdom", null, 13, false, false, "内部备注"));
        JsonObject input = object("characterId", id.toString(), "characterVersion", Long.toString(character.history().current().version()));
        input.add("command", CampaignDomainCodec.toJson(command));
        return CampaignSpaceFixtures.command(storage, "character-command", input).lastCommand().requestId();
    }

    private static String member(PlayerGatewayService.Reply reply) { return reply.body().getAsJsonObject("session").get("playerKey").getAsString(); }
    private static JsonArray playerProposals(PlayerGatewayService.Reply reply) { return reply.body().getAsJsonObject("view").getAsJsonArray("proposals"); }

    private CampaignStorageService storage() throws Exception {
        CampaignStorageService storage=new CampaignStorageService(temporary.resolve(UUID.randomUUID().toString()));
        CampaignRuleFixtures.create(storage, "玩家安全");return storage;
    }
    private static PlayerGatewayService.Reply apply(PlayerGatewayService gateway,JsonObject invite,String name) {
        var anonymous=gateway.read(null,null,true);
        gateway.post(anonymous.sessionToken(),csrf(anonymous),null,"join",object("invitation",invite.get("invitation").getAsString(),"nickname",name),null);return anonymousWithBody(anonymous,gateway.read(anonymous.sessionToken(),null,false));
    }
    private static PlayerGatewayService.Reply anonymousWithBody(PlayerGatewayService.Reply original,PlayerGatewayService.Reply read) { return new PlayerGatewayService.Reply(read.body(),original.sessionToken(),null); }
    private static PlayerGatewayService.Reply approve(PlayerGatewayService gateway,CampaignStorageService storage,PlayerGatewayService.Reply pending,String member) {
        String app=pending.body().getAsJsonObject("session").get("csrf").getAsString();host(gateway,storage,"approve",object("applicationId",app,"memberId",member));return gateway.read(pending.sessionToken(),null,false);
    }
    private static JsonObject host(PlayerGatewayService gateway,CampaignStorageService storage,String action,JsonObject input) { var view=storage.current();return gateway.hostCommand(action,input,UUID.randomUUID().toString(),view.epoch(),view.revision()); }
    private static String csrf(PlayerGatewayService.Reply reply) { return reply.body().getAsJsonObject("session").get("csrf").getAsString(); }
    private static JsonObject object(String... values) { JsonObject result=new JsonObject();for(int i=0;i<values.length;i+=2)result.addProperty(values[i],values[i+1]);return result; }
}
