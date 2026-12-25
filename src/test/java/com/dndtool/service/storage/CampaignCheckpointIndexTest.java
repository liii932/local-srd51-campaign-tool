package com.dndtool.service.storage;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static com.dndtool.service.storage.CampaignData.Snapshot;
import static org.junit.jupiter.api.Assertions.*;

@Isolated
class CampaignCheckpointIndexTest {
    @Test void sparseDirectoryResumesFromPrecedingCutAndKeepsItsTipAcrossOlderReads() {
        var checkpoint = new CampaignCheckpointIndex();
        var history = new ArrayList<Snapshot>();
        var commands = new CampaignDomainCommands();
        var current = CampaignRuleFixtures.snapshot(UUID.randomUUID().toString(), "跨卷巡逻");
        var note = new JsonObject();
        note.addProperty("text", "巡逻");
        history.add(current);
        int count = CampaignCheckpointIndex.SAMPLES + 1;
        for (int volume = 1; volume <= count; volume++) {
            for (int i = 0; i < CampaignVolumes.ROOTS; i++) {
                var next = commands.apply(current, "note", note, UUID.randomUUID(), sides -> fail("Unexpected die"));
                current = new Snapshot(current.campaignId(), current.name(), next);
            }
            history.add(current);
            checkpoint.add(current);
            assertTrue(checkpoint.size() <= CampaignCheckpointIndex.SAMPLES + 1);
        }
        assertEquals(count / 2 + 1, checkpoint.size());
        var tip = new CampaignReplay.Source(current);
        assertSame(current, checkpoint.match(tip));
        assertNull(checkpoint.match(new CampaignReplay.Source(history.get(1))));
        var older = history.get(count - 2);
        var request = new CampaignReplay.Source(older);
        var prefix = checkpoint.match(request);
        assertSame(history.get(count - 3), prefix);
        var session = new CampaignReplay(request, prefix.domains(), new CampaignDomainCommands(),
                new CampaignResultProof(), null);
        var resumed = session.run();
        assertEquals(1, session.cuts.size());
        assertEquals(CampaignJournal.usage(older.domains()), session.proof.usage());
        assertEquals(CampaignJournal.checkpoint(older.domains()), CampaignJournal.checkpoint(resumed.domains()));
        checkpoint.publish(session.cuts);
        assertSame(current, checkpoint.match(tip));
        assertEquals(0, CampaignJournal.pageLoads(current.domains()));

        // Matching document counts and material never authorize a different campaign name.
        var renamed = new Snapshot(current.campaignId(), "另外一场巡逻", current.domains());
        assertNull(checkpoint.match(new CampaignReplay.Source(renamed)));
    }
}
