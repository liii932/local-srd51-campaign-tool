package com.dndtool.service.storage;

import com.dndtool.service.Schema2PreparationIdentity;

import com.dndtool.service.Schema2CombatHistory;

import com.dndtool.service.Schema2CharacterRuntime;

import com.dndtool.module.composition.ProductionSchema2Projection;
import com.dndtool.module.composition.Schema2CompositionKernel;
import com.dndtool.module.composition.Schema2RulesBinding;
import com.dndtool.service.Schema2CombatState;
import com.dndtool.service.Schema2InitialCharacterPlanService;
import com.dndtool.service.Schema2InitialProficiencyRules;
import com.google.gson.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Closed, typed record documents. No class names, SQL, arbitrary objects or executable types are accepted. */
public final class CampaignDomainCodec {
    private record RecordType(String tag, Class<?> type, RecordComponent[] components, Set<String> keys, Constructor<?> constructor) { }
    private static final Pattern SIGNED_INTEGER = Pattern.compile("0|-?[1-9][0-9]*");
    private static volatile Registry registered;

    private CampaignDomainCodec() { }

    /** Standalone readers need no executor. Only a fully built registry is visible to other threads. */
    private static Registry registry() {
        var current = registered;
        if (current != null) return current;
        prepareTypes(Runnable::run);
        return registered;
    }

    public static synchronized void prepareTypes(Executor loader) {
        if (registered == null) registered = new Registry(loader);
    }

    private static final class Registry {
        private final Map<String, RecordType> byTag = new HashMap<>();
        private final Map<Class<?>, RecordType> byClass = new HashMap<>();

        Registry(Executor loader) {
            // Only load the fixed Java declarations concurrently. Register on this thread in a fixed order.
            var pending = new LinkedHashMap<String, CompletableFuture<Class<?>[]>>();
            discover(pending, loader, "rule", Schema2CompositionKernel.class);
            discover(pending, loader, "material", ProductionSchema2Projection.class);
            discover(pending, loader, "character", Schema2CharacterRuntime.class);
            discover(pending, loader, "battle-history", Schema2CombatHistory.class);
            discover(pending, loader, "scene", Schema2CombatState.class);
            discover(pending, loader, "initial", Schema2InitialCharacterPlanService.class);
            discover(pending, loader, "grants", Schema2InitialProficiencyRules.class);
            discover(pending, loader, "campaign", CampaignDomainData.class);
            discover(pending, loader, "space", CampaignSpaceData.class);
            discover(pending, loader, "participation", CampaignParticipationData.class);
            discover(pending, loader, "participation-command", CampaignParticipationCommands.class);
            discover(pending, loader, "clue", CampaignClues.class);
            discover(pending, loader, "adjudication", CampaignAdjudicationData.class);
            discover(pending, loader, "adjudication-command", CampaignAdjudicationCommands.class);
            discover(pending, loader, "check-effects", CampaignCheckEffects.class);
            discover(pending, loader, CampaignGroupCheck.ACTION, CampaignGroupCheck.class);
            discover(pending, loader, CampaignContestCheck.ACTION, CampaignContestCheck.class);
            discover(pending, loader, "manual", CampaignManualData.class);
            discover(pending, loader, "manual-command", CampaignManualCommands.class);
            type("check.RolledScore", com.dndtool.service.Schema2CharacterCheckRules.RolledScore.class);
            type("rules-binding", Schema2RulesBinding.class);
            type("preparation-identity", Schema2PreparationIdentity.class);
            pending.forEach((prefix, declarations) -> {
                for (var nested : declarations.join())
                    if (nested.isRecord() && Modifier.isPublic(nested.getModifiers()))
                        type(prefix + "." + nested.getSimpleName(), nested);
            });
        }

        private static void discover(Map<String, CompletableFuture<Class<?>[]>> pending, Executor loader,
                                     String prefix, Class<?> container) {
            pending.put(prefix, CompletableFuture.supplyAsync(container::getDeclaredClasses, loader));
        }

        private void type(String tag, Class<?> type) {
            RecordComponent[] components = type.getRecordComponents();
            Set<String> keys = new HashSet<>(Set.of("type"));
            Class<?>[] parameters = new Class<?>[components.length];
            for (int i = 0; i < components.length; i++) {
                keys.add(components[i].getName());
                parameters[i] = components[i].getType();
            }
            try {
                var record = new RecordType(tag, type, components, Set.copyOf(keys), type.getConstructor(parameters));
                byTag.put(tag, record);
                byClass.put(type, record);
            } catch (NoSuchMethodException failure) {
                throw new IllegalStateException("Unsupported record constructor for " + tag, failure);
            }
        }
    }

    // Only the typed writer populates this single entry. A binding or a digest alone is not a key.
    private static final int MAX_CACHED_RULE_BYTES = 4 * 1024 * 1024;
    record FrozenRules(CampaignDomainData.Material material, CampaignJson.Frozen json, boolean verified) { }
    private static volatile FrozenRules lastRules;

    static CampaignJson.Frozen cachedRules(CampaignDomainData.Material material) {
        var retained = lastRules;
        return retained != null && retained.material().equals(material) ? retained.json() : null;
    }

    static CampaignJson.Frozen frozenRules(CampaignDomainData.Material material) {
        var cached = cachedRules(material);
        if (cached != null) return cached;
        var json = new CampaignJson.Frozen(toJson(material));
        if (json.byteSize() <= MAX_CACHED_RULE_BYTES) lastRules = new FrozenRules(material, json, false);
        return json;
    }

    /** Encoding a caller-supplied record alone cannot authorize a typed read. */
    static void rememberVerifiedRules(CampaignDomainData.Material material) {
        var json = frozenRules(material);
        if (json.byteSize() <= MAX_CACHED_RULE_BYTES) lastRules = new FrozenRules(material, json, true);
    }

    static FrozenRules verifiedRules() {
        var cached = lastRules;
        return cached != null && cached.verified() ? cached : null;
    }

    public static byte[] encode(Object value) {
        if (value instanceof CampaignDomainData.Material material) return frozenRules(material).bytes();
        return CampaignJson.canonical(toJson(value));
    }
    public static String text(Object value) { return new String(encode(value), StandardCharsets.UTF_8); }
    public static <T> T decode(byte[] bytes, Class<T> expected) { return fromJson(CampaignJson.read(bytes), expected); }
    public static <T> T fromJson(JsonElement json, Class<T> expected) {
        return fromJson(json, expected, Map.of());
    }
    /** Event rows can bind exact JSON nodes to already decoded, immutable predecessor states. */
    static <T> T fromJson(JsonElement json, Class<T> expected, Map<JsonElement, Object> bindings) {
        try { return expected.cast(read(json, expected, 0, bindings)); }
        catch (ReflectiveOperationException | IllegalArgumentException failure) {
            throw new StorageException("INVALID_DOMAIN_DOCUMENT", "Typed campaign document does not match the supported model", failure);
        }
    }
    public static JsonElement toJson(Object value) {
        return toJson(value, null);
    }

    /** File writers can supply a previously encoded subtree or account for its exact size separately. */
    static JsonElement toJson(Object value, Function<Object, JsonElement> substitute) {
        if (value == null) return JsonNull.INSTANCE;
        if (substitute != null) {
            JsonElement replacement = substitute.apply(value);
            if (replacement != null) return replacement;
        }
        return body(value, substitute);
    }

    private static JsonElement body(Object value, Function<Object, JsonElement> substitute) {
        if (value instanceof String s) { validText(s); return new JsonPrimitive(s); }
        if (value instanceof UUID id) return new JsonPrimitive(CampaignJson.requireUuid(id).toString());
        if (value instanceof Integer || value instanceof Long) return new JsonPrimitive(value.toString());
        if (value instanceof Boolean b) return new JsonPrimitive(b);
        if (value instanceof Enum<?> e) return new JsonPrimitive(e.name());
        if (value instanceof Collection<?> list) {
            JsonArray array = new JsonArray(); list.forEach(item -> array.add(toJson(item, substitute))); return array;
        }
        if (value instanceof Map<?, ?> map) {
            List<JsonArray> rows = new ArrayList<>();
            for (var e : map.entrySet()) {
                JsonArray row = new JsonArray();
                row.add(toJson(e.getKey(), substitute));
                row.add(toJson(e.getValue(), substitute));
                rows.add(row);
            }
            rows.sort(Comparator.comparing(row -> new String(CampaignJson.canonical(row.get(0)), StandardCharsets.UTF_8)));
            JsonArray array = new JsonArray(); rows.forEach(array::add); return array;
        }
        RecordType record = registry().byClass.get(value.getClass());
        if (record == null) throw CampaignJson.bad("Unsupported domain type");
        JsonObject object = new JsonObject(); object.addProperty("type", record.tag());
        try {
            for (RecordComponent field : record.components())
                object.add(field.getName(), toJson(field.getAccessor().invoke(value), substitute));
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
        return object;
    }

    /** Event and projection facts share immutable states between consecutive versions and across owners.
     * The same typed writer and canonical JSON still cover every field of every occurrence. */
    static final class FactEncoder {
        private final IdentityHashMap<Object, JsonElement> trees = new IdentityHashMap<>();
        private final CampaignJson.Fragments fragments = new CampaignJson.Fragments();

        byte[] encode(Object event) {
            if (!(event instanceof Schema2CharacterRuntime.Event || event instanceof Schema2CombatHistory.Event))
                throw new IllegalArgumentException("Expected a character or scene event");
            if (fragments.full()) clear();
            return fragments.encode(toJson(event, this::shared));
        }

        /** History signatures belong to the current step. Only self-contained state can cross steps. */
        byte[] projection(CampaignDomainData.State state, Map<Object, JsonElement> substitutions) {
            if (fragments.full()) clear();
            return fragments.encode(toJson(state, value -> selfContained(value) ? shared(value) : substitutions.get(value)));
        }

        private static boolean selfContained(Object value) {
            return value instanceof Schema2InitialCharacterPlanService.InitialPlan
                    || value instanceof Schema2CharacterRuntime.State || value instanceof Schema2CombatState.Battle;
        }

        private JsonElement shared(Object value) {
            if (!(selfContained(value)
                    || value instanceof Collection<?> rows && !rows.isEmpty()
                    || value instanceof Map<?, ?> map && !map.isEmpty())) return null;
            var previous = trees.get(value);
            if (previous != null) return previous;
            var tree = body(value, this::shared);
            if (!fragments.full()) {
                trees.put(value, tree);
                fragments.retain(tree);
            }
            return tree;
        }

        void clear() {
            trees.clear();
            fragments.clear();
        }
    }

    static JsonObject changedFields(Object before, Object after, Function<Object, JsonElement> encode) {
        var type = registry().byClass.get(after.getClass());
        var changes = new JsonObject();
        try {
            for (var field : type.components()) {
                Object value = field.getAccessor().invoke(after);
                if (before == null || field.getName().equals("version") || field.getName().equals("characterId")
                        || field.getName().equals("combatId") || !Objects.equals(value, field.getAccessor().invoke(before)))
                    changes.add(field.getName(), encode.apply(value));
            }
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
        return changes;
    }

    /** Complete the closed record with the predecessor's fields, preserving explicit nulls. */
    static Object applyChanges(JsonObject changes, Class<?> target, Object before, Map<JsonElement, Object> bindings) {
        var type = registry().byClass.get(target);
        if (changes.has("type") || !type.keys().containsAll(changes.keySet())) throw CampaignJson.bad("Unknown change field");
        Object[] values = new Object[type.components().length];
        try {
            for (int i = 0; i < values.length; i++) {
                var field = type.components()[i];
                values[i] = before != null && !changes.has(field.getName()) ? field.getAccessor().invoke(before)
                        : read(changes.get(field.getName()), field.getGenericType(), 0, bindings);
            }
            return type.constructor().newInstance(values);
        } catch (ReflectiveOperationException | IllegalArgumentException failure) {
            throw new StorageException("INVALID_DOMAIN_DOCUMENT", "Invalid event changes", failure);
        }
    }

    private static Object read(JsonElement value, Type expected, int depth, Map<JsonElement, Object> bindings) throws ReflectiveOperationException {
        if (depth > 32 || value == null) throw CampaignJson.bad("Domain nesting budget or missing field");
        if (!bindings.isEmpty()) {
            Object bound = bindings.get(value);
            if (bound != null) {
                if (bound.getClass() != expected) throw CampaignJson.bad("Mismatched event reference");
                return bound;
            }
        }
        if (value.isJsonNull()) {
            if (expected instanceof Class<?> c && c.isPrimitive()) throw CampaignJson.bad("Null primitive");
            return null;
        }
        if (expected instanceof ParameterizedType parameterized) {
            Class<?> raw = (Class<?>) parameterized.getRawType();
            Type[] args = parameterized.getActualTypeArguments();
            if (!value.isJsonArray() || value.getAsJsonArray().size() > 100000) throw CampaignJson.bad("Expected bounded typed collection");
            if (raw == List.class || raw == Set.class) {
                List<Object> items = new ArrayList<>();
                for (JsonElement item : value.getAsJsonArray()) items.add(read(item, args[0], depth + 1, bindings));
                if (items.contains(null)) throw CampaignJson.bad("Null collection member");
                if (raw == Set.class) {
                    Set<Object> unique = new LinkedHashSet<>(items);
                    if (unique.size() != items.size()) throw CampaignJson.bad("Duplicate set member");
                    return Collections.unmodifiableSet(unique);
                }
                return List.copyOf(items);
            }
            if (raw == Map.class) {
                Map<Object, Object> map = new LinkedHashMap<>(); String previous = null;
                for (JsonElement item : value.getAsJsonArray()) {
                    if (!item.isJsonArray() || item.getAsJsonArray().size() != 2) throw CampaignJson.bad("Expected typed map pair");
                    JsonArray pair = item.getAsJsonArray();
                    String keyText = new String(CampaignJson.canonical(pair.get(0)), StandardCharsets.UTF_8);
                    if (previous != null && previous.compareTo(keyText) >= 0) throw CampaignJson.bad("Map keys must be unique and canonical");
                    previous = keyText;
                    Object key = read(pair.get(0), args[0], depth + 1, bindings), entry = read(pair.get(1), args[1], depth + 1, bindings);
                    if (key == null || entry == null || map.putIfAbsent(key, entry) != null) throw CampaignJson.bad("Invalid map member");
                }
                return Collections.unmodifiableMap(map);
            }
            throw CampaignJson.bad("Unsupported collection type");
        }
        if (!(expected instanceof Class<?> target)) throw CampaignJson.bad("Unsupported generic type");
        if (target == String.class) { String text = string(value); validText(text); return text; }
        if (target == UUID.class) return UUID.fromString(CampaignJson.uuid(string(value)));
        if (target == long.class || target == Long.class || target == int.class || target == Integer.class) {
            String text = string(value);
            if (!SIGNED_INTEGER.matcher(text).matches()) throw CampaignJson.bad("Expected canonical signed integer string");
            long number = Long.parseLong(text);
            if (target == int.class || target == Integer.class) return Math.toIntExact(number);
            return number;
        }
        if (target == boolean.class || target == Boolean.class) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw CampaignJson.bad("Expected boolean");
            return value.getAsBoolean();
        }
        if (target.isEnum()) {
            String name = string(value);
            return Arrays.stream(target.getEnumConstants()).filter(e -> ((Enum<?>) e).name().equals(name)).findFirst().orElseThrow(() -> CampaignJson.bad("Unknown enum value"));
        }
        if (!value.isJsonObject()) throw CampaignJson.bad("Expected typed record");
        JsonObject object = value.getAsJsonObject(); RecordType actual = registry().byTag.get(CampaignJson.string(object, "type"));
        if (actual == null || !target.isAssignableFrom(actual.type())) throw CampaignJson.bad("Unexpected record discriminator");
        if (!object.keySet().equals(actual.keys())) throw CampaignJson.bad("Unknown or missing record fields");
        RecordComponent[] components = actual.components();
        Object[] arguments = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            arguments[i] = read(object.get(components[i].getName()), components[i].getGenericType(), depth + 1, bindings);
        }
        return actual.constructor().newInstance(arguments);
    }
    private static String string(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw CampaignJson.bad("Expected string");
        return value.getAsString();
    }
    private static void validText(String value) {
        CampaignJson.validString(value);
        if (!Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw CampaignJson.bad("Domain text must be NFC");
    }
}
