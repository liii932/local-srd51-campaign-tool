package com.dndtool.service.storage;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static com.dndtool.service.storage.CampaignData.Snapshot;
import static com.dndtool.service.storage.CampaignDomainData.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class CampaignVerifiedPrefixTest {
    @Test void usesTheLongestMatchingPrefixWhenHistoryAdvances() throws Exception {
        var earlier = note(initial(1), "Earlier");
        var later = note(earlier, "Later");

        CampaignData.validate(earlier);
        assertPrefix(earlier, later);
        CampaignData.validate(later);
        assertPrefix(later, note(later, "Later still"));
    }

    @Test void earlierSaveRemainsReusableAfterValidatingItsLongerHistory() throws Exception {
        var earlier = note(initial(2), "Earlier");
        var later = note(earlier, "Later");

        CampaignData.validate(later);
        assertPrefix(null, earlier);
        CampaignData.validate(earlier);
        assertPrefix(earlier, earlier);
        assertPrefix(later, later);

        var codec = new CampaignCodec();
        var document = new CampaignData.Document(UUID.randomUUID().toString(), earlier);
        var decoded = codec.decode(codec.encode(document));
        assertNotSame(earlier, decoded.snapshot());
        assertTrue(document.equals(decoded), "The independently decoded save must preserve the complete document");
        assertPrefix(earlier, decoded.snapshot());
        assertPrefix(later, later);
    }

    @Test void skipsDivergentRootsAndScopesReuseToExactCampaignAndRuleMaterial() throws Exception {
        var common = note(initial(3), "Common");
        UUID forkOperation = UUID.randomUUID();
        var left = apply(common, "note", "text", "Left branch", forkOperation);
        var right = apply(common, "note", "text", "Right branch", forkOperation);
        CampaignData.validate(common);
        CampaignData.validate(left);

        assertPrefix(common, right);
        CampaignData.validate(right);
        assertPrefix(right, right);
        assertPrefix(left, left);
        assertPrefix(null, new Snapshot(initial(4).campaignId(), right.name(), right.domains()));
        assertPrefix(null, new Snapshot(right.campaignId(), "Renamed", right.domains()));
        var variant = Material.of(BundledCampaignRules.projection(BundledCampaignRules.CHECK_VARIANT));
        assertPrefix(null, withFacts(right, variant, right.history(), right.domains().nodes()));
    }

    @Test void rejectsTamperedFactsAndRootResultsWithAGenuinePrefixCached() throws Exception {
        var earlier = note(initial(5), "Earlier");
        var valid = apply(earlier, "node-create", "name", "Trail", UUID.randomUUID());
        CampaignData.validate(earlier);
        CampaignData.validate(valid);

        Node node = valid.domains().nodes().getFirst();
        var wrongFacts = withFacts(valid, valid.domains().material(), valid.history(),
                List.of(new Node(node.id(), "Altered trail", node.adjacent())));
        assertPrefix(valid, wrongFacts);
        assertInvalid(wrongFacts);

        var root = valid.history().getLast();
        var roots = new ArrayList<>(valid.history());
        roots.set(roots.size() - 1, new Root(root.sequence(), root.revision(), root.operationId(), root.kind(), root.subjectId(),
                root.intent(), root.before(), "Wrong result", root.characterOperations(), root.combatId(),
                root.actor(), root.space(), root.rolls()));
        var wrongHistory = withFacts(valid, valid.domains().material(), roots, valid.domains().nodes());
        assertPrefix(earlier, wrongHistory);
        assertInvalid(wrongHistory);
        assertPrefix(valid, valid);
        assertPrefix(earlier, wrongHistory);
    }

    @Test void unverifiedCheckpointCannotCertifyItsOwnDerivedFacts() {
        var valid = apply(initial(15), "node-create", "name", "Hill", UUID.randomUUID());
        var node = valid.domains().nodes().getFirst();
        var forged = withFacts(valid, valid.domains().material(), valid.history(),
                List.of(new Node(node.id(), "Changed", node.adjacent())));
        assertNull(CampaignDomainValidation.verifiedPrefix(forged));
        assertEquals("INVALID_FILE", assertThrows(StorageException.class,
                () -> CampaignData.validate(forged, forged)).code());
        assertNull(CampaignDomainValidation.verifiedPrefix(forged));
        assertEquals(valid, CampaignData.validate(valid));
    }

    @Test void retainsOnlyTwoDistinctRecentlyValidatedSnapshotsAcrossCampaigns() throws Exception {
        var first = note(initial(6), "First campaign");
        var second = note(initial(7), "Second campaign");
        var third = note(initial(8), "Third campaign");
        CampaignData.validate(first);
        CampaignData.validate(second);

        var codec = new CampaignCodec();
        var equivalent = codec.decode(codec.encode(new CampaignData.Document(UUID.randomUUID().toString(), first)));
        assertTrue(first.equals(equivalent.snapshot()), "An equivalent decoded save must compare equal");
        assertPrefix(second, second);
        CampaignData.validate(third);
        assertPrefix(first, first);
        assertPrefix(third, third);
        assertPrefix(null, second);
    }

    private static Snapshot initial(int campaign) {
        String key = new UUID(0x4000, 0x8000000000000000L | campaign).toString();
        return new Snapshot(key, "Prefix test", State.initial(BundledCampaignRules.projection()));
    }

    static Snapshot note(Snapshot before, String note) {
        return apply(before, "note", "text", note, UUID.randomUUID());
    }

    private static Snapshot apply(Snapshot before, String kind, String field, String text, UUID operation) {
        var input = new JsonObject();
        input.addProperty(field, text);
        var after = new CampaignDomainCommands().apply(before, kind, input, operation, sides -> { throw new AssertionError("This command does not consume dice"); });
        return new Snapshot(before.campaignId(), before.name(), after);
    }

    private static Snapshot withFacts(Snapshot original, Material material, List<Root> roots, List<Node> nodes) {
        var state = original.domains();
        return new Snapshot(original.campaignId(), original.name(), new State(material, state.characters(), state.combats(),
                nodes, state.positions(), state.items(), roots, state.manual(), state.participation(), state.space()));
    }

    private static void assertInvalid(Snapshot snapshot) {
        assertEquals("INVALID_FILE", assertThrows(StorageException.class, () -> CampaignData.validate(snapshot)).code());
    }

    static void assertPrefix(Snapshot expected, Snapshot snapshot) {
        var actual = CampaignDomainValidation.verifiedPrefix(snapshot);
        var expectedState = expected == null ? null : expected.domains();
        assertTrue(Objects.equals(expectedState, actual), () -> "Expected prefix length " + prefixLength(expectedState)
                + " but selected " + prefixLength(actual) + " for history length " + snapshot.history().size());
    }

    private static String prefixLength(State state) {
        return state == null ? "no prefix" : Integer.toString(state.roots().size());
    }
}
