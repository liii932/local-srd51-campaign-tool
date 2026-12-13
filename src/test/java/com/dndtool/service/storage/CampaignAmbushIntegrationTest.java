package com.dndtool.service.storage;

import com.dndtool.service.Schema2CombatState.*;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CampaignAmbushIntegrationTest {
    @TempDir Path temporary;

    @Test void publicAmbushAllowsAnIndependentAlertOpeningForAllEightParticipants() throws Exception {
        Path pack = Path.of("docs/examples/ambush.json").toAbsolutePath();
        BundledRuleTestProcess.runPackagedRules(temporary, OpeningProbe.class, temporary.toString(), pack.toString());
    }

    public static final class OpeningProbe {
        public static void main(String[] args) throws Exception {
            var draws = new AtomicInteger();
            try (var host = new CampaignStorageService(Path.of(args[0]).resolve("ambush"), boundary -> { }, sides -> {
                assertEquals(20, sides);
                return 20 - draws.getAndIncrement();
            })) {
                var loaded = host.loadPack(Files.readAllBytes(Path.of(args[1])));
                var initial = host.accessSnapshot().snapshot().domains();
                var exploring = CampaignSpaceCommands.currentBattle(initial).current();
                var positions = initial.positions().stream()
                        .filter(placement -> placement.space().equals(initial.space().focus().space())).toList();
                assertEquals(4, initial.characters().size());
                assertTrue(initial.characters().stream().allMatch(card -> card.history().current().level() == 1));
                assertEquals(4, exploring.monsters().size());
                assertTrue(exploring.monsters().stream().allMatch(monster -> monster.monster().ruleKey().equals("monster.goblin")));
                assertEquals(Status.EXPLORATION, exploring.status());
                assertEquals(8, positions.size());
                assertEquals(8, positions.stream().map(CampaignDomainData.Position::grid).distinct().count());
                assertEquals(0, draws.get());

                List<UUID> ties = positions.stream().map(CampaignDomainData.Position::characterId).toList();
                var command = Command.reenter(initial.characters().getFirst().id(), ties);
                var payload = new JsonObject();
                payload.addProperty("combatId", exploring.combatId().toString());
                payload.addProperty("combatVersion", Long.toString(exploring.version()));
                payload.add("focus", CampaignSpaceCommands.focusPayload(initial));
                payload.add("command", CampaignDomainCodec.toJson(command));
                host.domainCommand(UUID.randomUUID().toString(), loaded.epoch(), loaded.revision(), "combat-command", payload);

                var opened = CampaignSpaceCommands.currentBattle(host.accessSnapshot().snapshot().domains());
                assertEquals(Status.ACTIVE, opened.current().status());
                assertEquals(8, draws.get());
                assertEquals(8, opened.current().initiative().size());
                assertEquals(8, opened.current().initiative().stream().map(Initiative::d20).distinct().count());
                assertTrue(opened.current().initiative().stream()
                        .allMatch(row -> row.rollSource().equals(row.characterId()) && !row.surprised()));
                assertEquals(ties, opened.events().getLast().resolution().rolls().stream()
                        .filter(roll -> roll.purpose().equals("INITIATIVE")).map(Roll::subjectId).toList());
                assertTrue(opened.current().observation().checks().isEmpty());
                assertEquals(exploring.monsters(), opened.current().monsters());
            }
        }
    }
}
