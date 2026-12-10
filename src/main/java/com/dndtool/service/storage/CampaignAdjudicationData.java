package com.dndtool.service.storage;

import java.text.Normalizer;
import java.util.UUID;

import static com.dndtool.service.Schema2CharacterRuntime.ROLLED_CHECK;

/** Durable DM decisions, distinct from unaccepted player communication proposals. */
public final class CampaignAdjudicationData {
    private CampaignAdjudicationData() { }
    public enum Type { ABILITY_CHECK, SKILL_CHECK }
    public record Decision(UUID proposalId, UUID memberId, String proposalText, String reason, Type adjudicationType, CampaignCheckEffects.Input check) {
        public Decision {
            if (proposalId == null || memberId == null || adjudicationType == null || check == null) throw CampaignJson.bad("Incomplete adjudication decision");
            CampaignJson.uuid(proposalId.toString()); CampaignJson.uuid(memberId.toString()); text(proposalText, 1000); text(reason, 500);
            var input = check.command().checkInput();
            if (!ROLLED_CHECK.equals(check.command().kind()) || input == null
                    || !adjudicationType.name().equals(input.kind() + "_CHECK") || !reason.equals(input.adjudication()))
                throw CampaignJson.bad("Unsupported adjudication type or reason binding");
        }
    }
    public record Audit(Decision decision, CampaignCheckEffects.Audit result) {
        public Audit { if (decision == null || result == null || !decision.check().equals(result.input())) throw CampaignJson.bad("Adjudication result differs from explicit decision"); }
    }
    public record Link(UUID proposalId, UUID memberId, UUID characterId, String proposalText, String reason,
                       long submittedAfterSequence, long controlVersion, UUID sourceOperationId) {
        public Link {
            for (UUID id : new UUID[]{proposalId, memberId, characterId, sourceOperationId}) {
                if (id == null) throw CampaignJson.bad("Incomplete proposal check link");
                CampaignJson.uuid(id.toString());
            }
            text(proposalText, 1000); text(reason, 500);
            if (submittedAfterSequence < 0 || controlVersion < 1) throw CampaignJson.bad("Invalid proposal cutoff or control version");
        }
    }
    public record LinkAudit(Link link, UUID checkOperationId) {
        public LinkAudit {
            if (link == null || checkOperationId == null) throw CampaignJson.bad("Missing linked check identity");
            CampaignJson.uuid(checkOperationId.toString());
        }
    }
    private static void text(String text, int maximum) {
        if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > maximum || !Normalizer.isNormalized(text, Normalizer.Form.NFC)) throw CampaignJson.bad("Invalid adjudication text");
        CampaignJson.validString(text);
    }
}
