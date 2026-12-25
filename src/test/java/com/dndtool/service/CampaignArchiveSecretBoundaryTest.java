package com.dndtool.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.dndtool.service.storage.BundledCampaignRules;
import com.dndtool.service.storage.CampaignCodec;
import com.dndtool.service.storage.CampaignData;
import com.dndtool.service.storage.CampaignDomainData;
import com.dndtool.service.storage.CampaignJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Protects the portable campaign file from request and machine data. */
final class CampaignArchiveSecretBoundaryTest {
    private static final List<Path> CODEC_SOURCES = List.of(
            Path.of("src/main/java/com/dndtool/service/storage/CampaignCodec.java"),
            Path.of("src/main/java/com/dndtool/service/storage/CampaignVolumes.java"),
            Path.of("src/main/java/com/dndtool/service/storage/CampaignJournal.java"),
            Path.of("src/main/java/com/dndtool/service/storage/CampaignResultProof.java"),
            Path.of("src/main/java/com/dndtool/service/storage/CampaignDomainCodec.java"));

    @Test
    void portableFileProjectsOnlyStableCampaignAndParticipationFields() {
        var snapshot = new CampaignData.Snapshot("11111111-1111-4111-8111-111111111111", "便携战役",
                CampaignDomainData.State.initial(BundledCampaignRules.projection()));
        var document = new CampaignData.Document("22222222-2222-4222-8222-222222222222", snapshot);
        var file = CampaignJson.read(new CampaignCodec().encode(document));
        assertEquals(Set.of("applicationModel", "campaign", "domains", "fileKey", "fileKind",
                "formatVersion", "integrity"), file.keySet());
        assertEquals(Set.of("campaignKey", "eventTail", "name"), file.getAsJsonObject("campaign").keySet());
        var domains = file.getAsJsonObject("domains");
        assertEquals(Set.of("type", "material", "volumes", "roots", "resultDigest"), domains.keySet());
        assertEquals(0, domains.getAsJsonArray("volumes").size());
        assertEquals(0, domains.getAsJsonArray("roots").size());
        assertEquals("campaign.Archive", domains.get("type").getAsString());
    }

    @Test
    void codecsCannotReadRequestsEnvironmentJndiOrLocalFiles() throws Exception {
        for (Path path : CODEC_SOURCES) {
            String source = Files.readString(path, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            for (String forbiddenCode : List.of(
                    "jakarta.servlet", "javax.servlet", "httpsession", ".getsession(",
                    ".getheader(", ".getparameter(", "system.getenv(",
                    "system.getproperty(", "java.nio.file", "java.io.file",
                    "fileinputstream", "filereader", "initialcontext", "javax.naming",
                    "jakarta.naming", ".lookup(", "dnd_db_password", "catalina_",
                    "server.xml", "context.xml", "setenv", "defaults-extra-file",
                    "begin private key", "begin rsa private key", "d:\\")) {
                assertFalse(source.contains(forbiddenCode), path + " contains " + forbiddenCode);
            }
        }
    }
}
