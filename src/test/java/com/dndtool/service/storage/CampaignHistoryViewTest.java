package com.dndtool.service.storage;

import com.google.gson.JsonObject;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CampaignHistoryViewTest {
    // Place the last operation exactly on the seam without changing the live fixture.
    static CampaignHistoryView.Pages startPageAtLastOperation(CampaignData.Snapshot snapshot) {
        var commands = new CampaignDomainCommands();
        var note = new JsonObject();
        note.addProperty("text", "下一页");
        for (int i = 1; i < CampaignHistoryView.PAGE_SIZE; i++) {
            var state = commands.apply(snapshot, "note", note, UUID.randomUUID(), sides -> fail("Unexpected die"));
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state);
        }
        return new CampaignHistoryView.Pages(CampaignData.validate(snapshot).domains());
    }

    @Test void noteCursorFiltersBeforePagingAndTheWorkspacePinsOnlyItsReceiptAndLabels() {
        var snapshot = CampaignLifecycleFixture.snapshot();
        var commands = new CampaignDomainCommands();
        var card = snapshot.domains().manual().characters().getFirst().current();
        for (int i = 1; i <= 102; i++) {
            var note = new JsonObject();
            note.addProperty("text", "早期便笺 " + i);
            var state = commands.apply(snapshot, "note", note, UUID.randomUUID(), sides -> fail("Unexpected die"));
            snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state);
            if (i == 2 || i == 51) {
                var another = new JsonObject();
                another.addProperty("name", card.name());
                another.addProperty("kind", "NPC");
                another.addProperty("template", "guard");
                state = commands.apply(snapshot, "manual-create", another, UUID.randomUUID(), sides -> fail("Unexpected die"));
                snapshot = new CampaignData.Snapshot(snapshot.campaignId(), snapshot.name(), state);
            }
        }
        var state = CampaignData.validate(snapshot).domains();
        var workspace = new JsonObject();
        CampaignHistoryView.workspace(state, workspace, 3);
        assertEquals(106, workspace.get("eventTail").getAsInt());
        assertEquals(9, workspace.getAsJsonArray("roots").size());
        assertEquals(3, workspace.getAsJsonArray("roots").get(0).getAsJsonObject().get("sequence").getAsInt());
        assertEquals(1, workspace.getAsJsonObject("creationNumbers").get(card.id().toString()).getAsInt());

        var pages = new CampaignHistoryView.Pages(state);
        var recent = pages.read(0, true);
        assertEquals(100, recent.getAsJsonArray("roots").size());
        assertTrue(recent.getAsJsonArray("characters").isEmpty() && recent.getAsJsonArray("combats").isEmpty());
        for (int i = 0; i < 100; i++) assertEquals("早期便笺 " + (i + 3),
                recent.getAsJsonArray("roots").get(i).getAsJsonObject().get("after").getAsString());
        long before = recent.get("olderBefore").getAsLong();
        assertEquals(6, before);
        var oldest = pages.read(before, true);
        assertEquals(0, oldest.get("olderBefore").getAsLong());
        assertEquals(2, oldest.getAsJsonArray("roots").size());
        assertEquals(3, oldest.getAsJsonArray("roots").get(0).getAsJsonObject().get("sequence").getAsInt());
        assertEquals(5, pages.read(before, false).getAsJsonArray("roots").size());
        assertTrue(pages.read(1, false).getAsJsonArray("roots").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> pages.read(Long.MAX_VALUE, false));
    }
}
