package com.dndtool.service.storage;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import static com.dndtool.service.storage.CampaignDomainData.*;
import static com.dndtool.service.storage.CampaignJson.bad;

/** Format 5. Independent zlib streams of canonical UTF-8 root documents, each terminated by LF. */
final class CampaignVolumes {
    private CampaignVolumes() { }

    static final int MAX_ROOTS = 100_000;
    static final int ROOTS = 256;
    static final int TARGET_BYTES = 1 << 20;
    // A cut follows the root that reached the target. An individual root is never split.
    static final int MAX_VOLUME_BYTES = TARGET_BYTES + CampaignJson.MAX_BYTES;

    static void requireNextRoot(State before) {
        CampaignLimit.ROOTS.require(before.roots().size() + 1L, MAX_ROOTS);
    }

    static boolean full(int count, long bytes) {
        return count >= ROOTS || bytes >= TARGET_BYTES;
    }

    static int checkManifest(List<Volume> volumes, int tail) {
        int end = 0;
        long minimumExtra = 0;
        for (Volume volume : volumes) {
            int roots = volume.last() - end;
            if (volume.first() != end + 1 || !full(roots, volume.rawBytes()))
                throw bad("Missing, out-of-order or incomplete history volume");
            end = volume.last();
            minimumExtra += Math.max(0, volume.rawBytes() - roots * CampaignReplayBudget.INPUT_PER_ROOT);
            CampaignReplayBudget.requireInput(minimumExtra);
        }
        if (tail >= ROOTS || end + tail > MAX_ROOTS) throw bad("Campaign history tail exceeds budget");
        return end + tail;
    }

    static Volume seal(String campaignId, String name, Material material, Volume prior, List<Root> roots,
            CampaignResultProof proof, Volume supplied) {
        int first = prior == null ? 1 : prior.last() + 1;
        int last = first + roots.size() - 1;
        var bytes = new ByteArrayOutputStream();
        for (Root root : roots) {
            bytes.writeBytes(proof.rootDocument(root));
            bytes.write('\n');
        }
        byte[] raw = bytes.toByteArray();
        String digest = CampaignJson.digest("DND-CAMPAIGN-VOLUME", raw);
        String previous = prior != null ? prior.checkpoint() : CampaignJson.digest("DND-CAMPAIGN-ORIGIN",
                CampaignDomainCodec.encode(List.of(CampaignCodec.APPLICATION_MODEL, campaignId, name, material)));
        String checkpoint = CampaignJson.digest("DND-CAMPAIGN-CHECKPOINT",
                CampaignDomainCodec.encode(List.of(previous, first, last, digest, proof.digest())));
        if (supplied != null) {
            // The supplied stream has already been inflated. Preserve it across zlib implementations.
            if (supplied.first() != first || supplied.last() != last || supplied.rawBytes() != raw.length
                    || !supplied.digest().equals(digest) || !supplied.checkpoint().equals(checkpoint))
                throw bad("History volume differs from replayed checkpoint");
            return supplied;
        }
        return new Volume(first, last, raw.length, digest, checkpoint,
                Base64.getEncoder().encodeToString(compress(raw)));
    }

    static List<Root> open(Volume volume) {
        byte[] packed;
        try {
            packed = Base64.getDecoder().decode(volume.payload());
        } catch (IllegalArgumentException invalid) {
            throw bad("Invalid history payload");
        }
        if (!Base64.getEncoder().encodeToString(packed).equals(volume.payload())) throw bad("Non-canonical history payload");
        byte[] raw = expand(packed, volume.rawBytes());
        if (!CampaignJson.digest("DND-CAMPAIGN-VOLUME", raw).equals(volume.digest())) throw bad("History volume digest differs");
        var roots = new ArrayList<Root>();
        int start = 0;
        for (int i = 0; i < raw.length; i++) if (raw[i] == '\n') {
            if (full(roots.size(), start)) throw bad("Late history volume boundary");
            Root root = CampaignDomainCodec.decode(Arrays.copyOfRange(raw, start, i), Root.class);
            if (root.sequence() != volume.first() + roots.size()) throw bad("Discontinuous history volume");
            roots.add(root);
            start = i + 1;
        }
        if (start != raw.length || roots.size() != volume.last() - volume.first() + 1)
            throw bad("Truncated history volume");
        return List.copyOf(roots);
    }

    static byte[] compress(byte[] raw) {
        Deflater stream = new Deflater(6);
        try {
            stream.setInput(raw);
            stream.finish();
            var bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            while (!stream.finished()) bytes.write(buffer, 0, stream.deflate(buffer));
            return bytes.toByteArray();
        } finally {
            stream.end();
        }
    }

    static byte[] expand(byte[] packed, int length) {
        Inflater stream = new Inflater();
        try {
            stream.setInput(packed);
            byte[] bytes = new byte[length];
            int position = 0;
            while (!stream.finished() && position < length) {
                int count = stream.inflate(bytes, position, length - position);
                if (count == 0) break;
                position += count;
            }
            if (position != length || !stream.finished() || stream.getRemaining() != 0)
                throw bad("Invalid compressed history length or trailing data");
            return bytes;
        } catch (DataFormatException invalid) {
            throw bad("Invalid compressed history");
        } finally {
            stream.end();
        }
    }
}
