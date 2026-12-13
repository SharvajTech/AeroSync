package com.aerosync.propagation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which aircraft types may replace each other in an aircraft swap
 * ({@code aerosync.propagation.swap-compatible-types}).
 *
 * <p>By default only the same type is accepted. Interchangeable types are
 * declared explicitly as groups, for example {@code A320|A20N, B738|B38M}:
 * AeroSync holds no seat maps, cabin configurations or crew type ratings, so
 * it never infers that two types are interchangeable.</p>
 */
public record SwapRules(List<Set<String>> compatibleTypeGroups) {

    public SwapRules {
        compatibleTypeGroups = compatibleTypeGroups == null ? List.of()
                : compatibleTypeGroups.stream().map(Set::copyOf).toList();
    }

    public static SwapRules sameTypeOnly() {
        return new SwapRules(List.of());
    }

    /** Parses {@code "A320|A20N, B738|B38M"}; blank means same type only. */
    public static SwapRules parse(String spec) {
        if (spec == null || spec.isBlank()) {
            return sameTypeOnly();
        }
        List<Set<String>> groups = new ArrayList<>();
        for (String group : spec.split(",")) {
            Set<String> types = new LinkedHashSet<>();
            for (String type : group.split("\\|")) {
                String code = type.trim().toUpperCase(Locale.ROOT);
                if (!code.isEmpty()) {
                    if (!code.matches("[A-Z0-9]{2,10}")) {
                        throw new IllegalArgumentException("aerosync.propagation.swap-compatible-types: invalid aircraft "
                                + "type '" + type.trim() + "'");
                    }
                    types.add(code);
                }
            }
            if (types.size() > 1) {
                groups.add(types);
            }
        }
        return new SwapRules(groups);
    }

    /** True when an aircraft of type {@code replacement} may operate a flight planned for {@code planned}. */
    public boolean compatible(String planned, String replacement) {
        if (planned == null || replacement == null) {
            return false;
        }
        String a = planned.toUpperCase(Locale.ROOT);
        String b = replacement.toUpperCase(Locale.ROOT);
        if (a.equals(b)) {
            return true;
        }
        return compatibleTypeGroups.stream().anyMatch(g -> g.contains(a) && g.contains(b));
    }

    /** Human-readable reason the types match, or null when they do not. */
    public String compatibilityDetail(String planned, String replacement) {
        if (!compatible(planned, replacement)) {
            return null;
        }
        return planned.equalsIgnoreCase(replacement) ? "Both are " + planned
                : planned + " and " + replacement + " are configured as interchangeable "
                + "(aerosync.propagation.swap-compatible-types)";
    }
}
