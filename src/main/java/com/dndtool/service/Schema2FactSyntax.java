package com.dndtool.service;

import com.dndtool.module.composition.Schema2CompositionKernel.RuleIdentity;
import java.util.regex.Pattern;

/** Shared wire syntax for character and scene facts. Callers own the permitted rule types
 * and prefixes, and still resolve each identity against their frozen projection. */
final class Schema2FactSyntax {
    private Schema2FactSyntax() { }

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Pattern RULE_KEY = Pattern.compile("[a-z][a-z0-9_.]{0,127}");
    private static final Pattern QUALIFIED_KEY = Pattern.compile("[a-z][a-z0-9_]*(?:\\.[a-z0-9_]+)*");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

    static boolean digest(String value) { return value != null && DIGEST.matcher(value).matches(); }

    static boolean identifier(String value) { return value != null && IDENTIFIER.matcher(value).matches(); }

    static boolean rule(RuleIdentity identity, String type) {
        return identity != null && type.equals(identity.ruleType()) && identifier(identity.moduleKey())
                && identity.ruleKey() != null && RULE_KEY.matcher(identity.ruleKey()).matches();
    }

    static boolean prefixed(RuleIdentity identity, String type, String prefix) {
        if (!rule(identity, type)) return false;
        String key = identity.ruleKey();
        int dot = prefix.length();
        return key.startsWith(prefix) && key.length() > dot && key.charAt(dot) == '.'
                && QUALIFIED_KEY.matcher(key).region(dot + 1, key.length()).matches();
    }
}
