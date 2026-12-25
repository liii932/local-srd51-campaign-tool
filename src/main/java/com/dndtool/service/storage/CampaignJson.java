package com.dndtool.service.storage;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Strict portable JSON, shared by the finite codec and allocation markers. */
public final class CampaignJson {
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DEPTH = 32;
    static final int MAX_NODES = 1_000_000;
    private static final Pattern NONNEGATIVE_INTEGER = Pattern.compile("0|[1-9][0-9]*");
    private static final Pattern UUID_V4 = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private CampaignJson() { }

    public static JsonObject read(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw bad("JSON size is outside the supported budget");
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (text.charAt(0) == '\ufeff') throw bad("UTF-8 BOM is forbidden");
            JsonReader reader = new JsonReader(new StringReader(text));
            reader.setStrictness(Strictness.STRICT);
            JsonElement result = readValue(reader, 0, new int[]{0});
            if (reader.peek() != JsonToken.END_DOCUMENT || !result.isJsonObject()) throw bad("Expected one JSON object");
            return result.getAsJsonObject();
        } catch (IOException | IllegalStateException | IllegalArgumentException e) {
            throw new StorageException("INVALID_FILE", "Malformed strict UTF-8 JSON", e);
        }
    }

    /** Read one top-level object from a bounded prefix for scheduling only. This is never validation. */
    static JsonObject peekObject(byte[] prefix, String field) throws IOException {
        try (var reader = new JsonReader(new StringReader(new String(prefix, StandardCharsets.UTF_8)))) {
            reader.setStrictness(Strictness.STRICT);
            reader.beginObject();
            while (reader.hasNext()) {
                if (reader.nextName().equals(field))
                    return readValue(reader, 1, new int[1]).getAsJsonObject();
                reader.skipValue();
            }
            throw bad("Missing header");
        }
    }

    private static JsonElement readValue(JsonReader r, int depth, int[] nodes) throws IOException {
        count(depth, nodes);
        return switch (r.peek()) {
            case BEGIN_OBJECT -> {
                r.beginObject(); JsonObject o = new JsonObject();
                while (r.hasNext()) {
                    String key = r.nextName(); validString(key);
                    if (o.has(key)) throw bad("Duplicate JSON field");
                    o.add(key, readValue(r, depth + 1, nodes));
                }
                r.endObject(); yield o;
            }
            case BEGIN_ARRAY -> {
                r.beginArray(); JsonArray a = new JsonArray();
                while (r.hasNext()) a.add(readValue(r, depth + 1, nodes));
                r.endArray(); yield a;
            }
            case STRING -> { String s = r.nextString(); validString(s); yield new JsonPrimitive(s); }
            case NUMBER -> {
                String s = r.nextString();
                if (!NONNEGATIVE_INTEGER.matcher(s).matches()) throw bad("Only bounded nonnegative protocol integers may be JSON numbers");
                try { yield new JsonPrimitive(Integer.parseInt(s)); }
                catch (NumberFormatException e) { throw bad("Protocol integer overflow"); }
            }
            case BOOLEAN -> new JsonPrimitive(r.nextBoolean());
            case NULL -> { r.nextNull(); yield JsonNull.INSTANCE; }
            default -> throw bad("Unexpected JSON token");
        };
    }

    public static byte[] canonical(JsonElement value) {
        return canonical(value, null);
    }

    /** Local to one encoder of immutable facts. Only this writer can populate a fragment.
     * Reuse still charges the original subtree's byte length, node count and nesting depth. */
    static final class Fragments {
        private static final int MAX_CHARACTERS = 1 << 20;
        private record Fragment(String text, int nodes, int depth) { }
        private final Map<JsonElement, Fragment> entries = new IdentityHashMap<>();
        private StringBuilder buffer = new StringBuilder();
        private int characters;

        void retain(JsonElement element) { entries.put(element, null); }
        boolean full() { return characters >= MAX_CHARACTERS || entries.size() >= 1024; }
        byte[] encode(JsonElement element) { return canonical(element, this); }
        void clear() {
            entries.clear();
            characters = 0;
            if (buffer.capacity() > MAX_CHARACTERS) buffer = new StringBuilder();
        }

        private void capture(JsonElement value, int start, int nodes, int depth) {
            int length = buffer.length() - start;
            if (length > MAX_CHARACTERS - characters) {
                // Discard the backing tree along with the fragments before the next event.
                characters = MAX_CHARACTERS;
                return;
            }
            characters += length;
            entries.put(value, new Fragment(buffer.substring(start), nodes, depth));
        }
    }

    private static byte[] canonical(JsonElement value, Fragments fragments) {
        StringBuilder b = fragments == null ? new StringBuilder() : fragments.buffer;
        b.setLength(0);
        append(b, value, 0, new int[1], fragments);
        byte[] bytes = b.toString().getBytes(StandardCharsets.UTF_8);
        requireByteBudget(bytes.length);
        return bytes;
    }

    static void requireByteBudget(long bytes) {
        if (bytes > MAX_BYTES) throw bad("JSON size exceeds budget");
    }

    /** Object ordering has no effect on canonical UTF-8 size. */
    static long canonicalSize(JsonElement value) {
        if (value.isJsonNull()) return 4;
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            long bytes = 2L + Math.max(0, object.size() - 1);
            for (var field : object.entrySet()) {
                bytes += stringSize(field.getKey()) + 1 + canonicalSize(field.getValue());
            }
            return bytes;
        }
        if (value.isJsonArray()) {
            JsonArray array = value.getAsJsonArray();
            long bytes = 2L + Math.max(0, array.size() - 1);
            for (JsonElement element : array) bytes += canonicalSize(element);
            return bytes;
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (primitive.isString()) return stringSize(primitive.getAsString());
        if (primitive.isBoolean()) return primitive.getAsBoolean() ? 4 : 5;
        return primitive.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static void count(int depth, int[] nodes) {
        if (depth > MAX_DEPTH || ++nodes[0] > MAX_NODES) throw bad("JSON nesting or node budget exceeded");
    }

    static int countNodes(JsonElement value, int depth) {
        int[] nodes = new int[1];
        countNodes(value, depth, nodes);
        return nodes[0];
    }
    private static void countNodes(JsonElement value, int depth, int[] nodes) {
        count(depth, nodes);
        if (value.isJsonObject()) {
            for (var field : value.getAsJsonObject().entrySet()) countNodes(field.getValue(), depth + 1, nodes);
        } else if (value.isJsonArray()) {
            for (var child : value.getAsJsonArray()) countNodes(child, depth + 1, nodes);
        }
    }

    private static int append(StringBuilder b, JsonElement value, int depth, int[] nodes, Fragments fragments) {
        int start = b.length(), prior = nodes[0];
        boolean retained = fragments != null && fragments.entries.containsKey(value);
        if (retained) {
            var saved = fragments.entries.get(value);
            if (saved != null) {
                nodes[0] += saved.nodes() - 1;
                count(depth + saved.depth(), nodes);
                b.append(saved.text());
                return depth + saved.depth();
            }
        }
        count(depth, nodes);
        int deepest = depth;
        if (value.isJsonNull()) { b.append("null"); return depth; }
        if (value.isJsonObject()) {
            var object = value.getAsJsonObject();
            String[] keys = object.keySet().toArray(String[]::new);
            Arrays.sort(keys);
            b.append('{');
            for (int i = 0; i < keys.length; i++) {
                if (i > 0) b.append(',');
                string(b, keys[i]);
                b.append(':');
                deepest = Math.max(deepest, append(b, object.get(keys[i]), depth + 1, nodes, fragments));
            }
            b.append('}');
        } else if (value.isJsonArray()) {
            b.append('['); boolean first = true;
            for (JsonElement element : value.getAsJsonArray()) {
                if (!first) b.append(',');
                first = false;
                deepest = Math.max(deepest, append(b, element, depth + 1, nodes, fragments));
            }
            b.append(']');
        } else {
            JsonPrimitive p = value.getAsJsonPrimitive();
            if (p.isString()) string(b, p.getAsString()); else b.append(p);
        }
        if (retained && !fragments.full()) fragments.capture(value, start, nodes[0] - prior, deepest - depth);
        return deepest;
    }

    private static void string(StringBuilder b, String s) {
        validString(s); b.append('"');
        if (s.indexOf('"') < 0 && s.indexOf('\\') < 0) b.append(s);
        else for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped(c)) b.append('\\');
            b.append(c);
        }
        b.append('"');
    }

    private static boolean escaped(int codePoint) { return codePoint == '"' || codePoint == '\\'; }

    private static long stringSize(String value) {
        long bytes = 2;
        for (int i = 0; i < value.length();) {
            int codePoint = validCodePoint(value, i);
            if (codePoint <= 0x7f) bytes += escaped(codePoint) ? 2 : 1;
            else if (codePoint <= 0x7ff) bytes += 2;
            else if (codePoint <= 0xffff) bytes += 3;
            else bytes += 4;
            i += Character.charCount(codePoint);
        }
        return bytes;
    }

    public static void fields(JsonObject o, String... names) {
        if (!o.keySet().equals(Set.of(names))) throw bad("Unknown or missing fields");
    }
    public static JsonObject object(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonObject()) throw bad("Expected object: " + key);
        return o.getAsJsonObject(key);
    }
    public static JsonArray array(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonArray()) throw bad("Expected array: " + key);
        return o.getAsJsonArray(key);
    }
    public static String string(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive() || !o.getAsJsonPrimitive(key).isString()) throw bad("Expected string: " + key);
        return o.get(key).getAsString();
    }
    public static long integer(JsonObject o, String key) {
        String s = string(o, key);
        if (!NONNEGATIVE_INTEGER.matcher(s).matches()) throw bad("Expected canonical nonnegative integer: " + key);
        try { return Long.parseLong(s); } catch (NumberFormatException e) { throw bad("Integer overflow: " + key); }
    }
    public static int protocol(JsonObject o, String key, int... supported) {
        JsonElement e = o.get(key);
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            String token = e.getAsString();
            for (int version : supported) if (token.equals(Integer.toString(version))) return version;
        }
        throw bad("Unsupported protocol: " + key);
    }
    public static String uuid(String value) {
        if (value == null || !UUID_V4.matcher(value).matches()) throw bad("Expected canonical UUIDv4");
        return value;
    }
    static UUID requireUuid(UUID id) {
        if (id == null || id.version() != 4 || id.variant() != 2) throw bad("Expected canonical UUIDv4");
        return id;
    }
    public static String name(String value) {
        if (value == null) throw bad("Name is required");
        validString(value);
        int n = value.codePointCount(0, value.length());
        if (n < 1 || n > 80 || value.isBlank() || !Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw bad("Name must be NFC and contain 1–80 nonblank code points");
        return value;
    }
    public static void validString(String value) {
        for (int i = 0; i < value.length();) {
            i += Character.charCount(validCodePoint(value, i));
        }
    }
    private static int validCodePoint(String value, int index) {
        char c = value.charAt(index);
        int codePoint = value.codePointAt(index);
        if (Character.isSurrogate(c) && codePoint < 0x10000) throw bad("Unpaired surrogate");
        if (codePoint < 32 || (codePoint >= 127 && codePoint <= 159)) throw bad("Control code points are forbidden");
        return codePoint;
    }
    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    /** Receipt wire format: command kind, decimal revision, then ordered text fields. */
    public static String commandIntent(String kind, long revision, String... fields) {
        JsonArray values = new JsonArray();
        values.add(kind);
        values.add(Long.toString(revision));
        for (String field : fields) values.add(Objects.requireNonNull(field));
        return digest("DND-VITALITY-COMMAND", canonical(values));
    }

    public static String digest(String domain, byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((domain + "\0" + "1" + "\0").getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    public static StorageException bad(String message) { return new StorageException("INVALID_FILE", message); }
}
