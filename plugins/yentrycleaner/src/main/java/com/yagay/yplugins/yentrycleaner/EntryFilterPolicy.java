package com.yagay.yplugins.yentrycleaner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure filtering and ordering policy ported from the YSuite YEntryCleaner resolver rules:
 * selected packages are hidden (or kept exclusively) per intent kind, and listed packages are
 * ordered first in the configured priority order. No Android types so it can be unit tested.
 */
final class EntryFilterPolicy {
    private EntryFilterPolicy() {}

    static final class Rule {
        final String mode; // hide | only | all
        final Set<String> hidden;
        final Map<String, List<String>> selected;

        Rule(String mode, Set<String> hidden, Map<String, List<String>> selected) {
            this.mode = mode == null ? "hide" : mode;
            this.hidden = hidden == null ? Set.of() : hidden;
            this.selected = selected == null ? Map.of() : selected;
        }
    }

    /** Classifies a resolver query into a rule category; null means no rule applies. */
    static String kindOf(String action, String dataScheme, boolean multiple) {
        if (action == null) return null;
        switch (action) {
            case "android.intent.action.SEND":
                return multiple ? "multiShare" : "share";
            case "android.intent.action.SEND_MULTIPLE":
                return "multiShare";
            case "android.intent.action.VIEW":
                return "http".equalsIgnoreCase(dataScheme) || "https".equalsIgnoreCase(dataScheme) ? "browser" : "open";
            case "android.intent.action.EDIT":
                return "open";
            case "android.intent.action.PROCESS_TEXT":
                return "text";
            default:
                return null;
        }
    }

    /**
     * Returns the indexes of {@code packages} to keep, in their final display order.
     * {@code packages} may contain nulls (unknown items are kept in place).
     */
    static List<Integer> apply(List<String> packages, String kind, Rule rule) {
        List<Integer> kept = new ArrayList<>();
        if (packages == null || packages.isEmpty()) return kept;
        List<String> chosen = kind == null ? List.of() : rule.selected.getOrDefault(kind, List.of());
        boolean hasRule = !chosen.isEmpty() && !"all".equals(rule.mode);
        for (int i = 0; i < packages.size(); i++) {
            String pkg = packages.get(i);
            if (pkg == null) {
                kept.add(i);
                continue;
            }
            if (rule.hidden.contains(pkg)) continue;
            if (!hasRule) {
                kept.add(i);
                continue;
            }
            boolean in = chosen.contains(pkg);
            if ("hide".equals(rule.mode)) {
                if (!in) kept.add(i);
            } else if ("only".equals(rule.mode)) {
                if (in) kept.add(i);
            } else {
                kept.add(i);
            }
        }
        if (hasRule && "only".equals(rule.mode)) {
            List<Integer> prioritized = new ArrayList<>();
            List<Integer> rest = new ArrayList<>();
            for (int index : kept) {
                String pkg = packages.get(index);
                if (pkg != null && chosen.contains(pkg)) prioritized.add(index);
                else rest.add(index);
            }
            prioritized.sort(Comparator.comparingInt(index -> chosen.indexOf(packages.get(index))));
            kept = new ArrayList<>(prioritized);
            kept.addAll(rest);
        }
        return kept;
    }
}
