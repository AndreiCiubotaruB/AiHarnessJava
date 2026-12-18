import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Utils {

    public record ManifestEntry(
            String file,
            String type,
            String name,
            String bareName,
            int startLine,
            int endLine,
            String summary,
            String extraInfo,
            String codeSnippet,
            String fullLine) {}

    public static final Pattern MANIFEST_ITEM_PATTERN = Pattern.compile(
            "(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?"
    );

    public static final Pattern MANIFEST_FIELD_SPLIT_PATTERN = Pattern.compile(
            "\\|(?=\\s*(?:FILE|TYPE|NAME|LINES|SUMMARY|SUMMARY_EXCERPT|EXTRA_INFO|CODE_SNIPPET)\\s*:)",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern POSITIVE_INT_PATTERN = Pattern.compile("(\\d+)");

    private Utils() {}

    // =========================================================================
    // STRING, COLLECTION & FILE KEY HELPERS
    // =========================================================================

    public static String collapseWhitespace(String text) {
        if (text == null || text.isBlank()) return "";
        return text.replaceAll("\\s+", " ").trim();
    }

    public static boolean containsIgnoreCase(Collection<String> items, String target) {
        if (items == null || target == null) return false;
        for (String item : items) {
            if (item != null && item.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    public static String ensureCsExtension(String fileName) {
        if (fileName == null || fileName.isBlank()) return "";
        String cleaned = fileName.trim();
        return cleaned.toLowerCase(Locale.ROOT).endsWith(".cs") ? cleaned : cleaned + ".cs";
    }

    public static boolean isSummaryPath(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".summary") || lower.contains("summarizedcs");
    }

    public static String normalizeFileKey(String pathOrName) {
        if (pathOrName == null) return "";
        String cleaned = pathOrName.trim().replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        int slash = cleaned.lastIndexOf('/');
        String base = (slash >= 0) ? cleaned.substring(slash + 1) : cleaned;
        return base.toLowerCase(Locale.ROOT);
    }

    // =========================================================================
    // C# IDENTIFIER & WHOLE-WORD MATCHING HELPERS
    // =========================================================================

    public static String extractBareIdentifier(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren != -1) s = s.substring(0, paren).trim();
        int eq = s.indexOf('=');
        if (eq != -1) s = s.substring(0, eq).trim();
        int brace = s.indexOf('{');
        if (brace != -1) s = s.substring(0, brace).trim();
        int comma = s.indexOf(',');
        if (comma != -1) s = s.substring(0, comma).trim();
        int lastSpace = s.lastIndexOf(' ');
        if (lastSpace != -1) s = s.substring(lastSpace + 1).trim();
        int lastDot = s.lastIndexOf('.');
        if (lastDot != -1) s = s.substring(lastDot + 1).trim();
        return s;
    }

    public static void addIdentifierCandidate(Set<String> out, String raw) {
        if (out == null || raw == null || raw.isBlank()) return;
        String s = extractBareIdentifier(raw);
        if (s.matches("[A-Za-z_][A-Za-z0-9_]*") && s.length() >= 3) {
            out.add(s);
        }
    }

    public static Pattern wholeIdentifierPattern(String identifier, boolean ignoreCase) {
        String regex = "(?<![A-Za-z0-9_])" + Pattern.quote(identifier) + "(?![A-Za-z0-9_])";
        return ignoreCase ? Pattern.compile(regex, Pattern.CASE_INSENSITIVE) : Pattern.compile(regex);
    }

    public static boolean containsWholeIdentifier(String text, String identifier) {
        return containsWholeIdentifier(text, identifier, false);
    }

    public static boolean containsWholeIdentifier(String text, String identifier, boolean ignoreCase) {
        if (text == null || text.isBlank() || identifier == null || identifier.isBlank()) return false;
        return wholeIdentifierPattern(identifier, ignoreCase).matcher(text).find();
    }

    // =========================================================================
    // CSV, INTEGER SET & BOUNDED SECTION PARSING
    // =========================================================================

    public static Set<String> splitCsvTokens(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("NONE")) return set;
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty() && !t.equalsIgnoreCase("NONE")) {
                set.add(t);
            }
        }
        return set;
    }

    public static Set<String> parseExactNameTokens(String exactNames) {
        Set<String> set = new LinkedHashSet<>();
        for (String tok : splitCsvTokens(exactNames)) {
            String bare = extractBareIdentifier(tok);
            if (!bare.isEmpty() && !bare.equalsIgnoreCase("NONE")) {
                set.add(bare);
            }
        }
        return set;
    }

    public static String mergeCsvTokens(String existing, String added) {
        Set<String> merged = new LinkedHashSet<>();
        merged.addAll(splitCsvTokens(existing));
        merged.addAll(splitCsvTokens(added));
        return merged.isEmpty() ? "NONE" : String.join(", ", merged);
    }

    public static Set<String> splitLineOrCsvNames(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("NONE") || raw.equalsIgnoreCase("ALL")) {
            return out;
        }
        for (String tok : raw.split("[,\\r\\n]+")) {
            String t = tok.trim().replaceFirst("^[-*•]\\s*", "");
            if (!t.isEmpty() && !t.equalsIgnoreCase("NONE") && !t.equalsIgnoreCase("ALL")) {
                out.add(t);
            }
        }
        return out;
    }

    public static Set<Integer> parseIntSet(String raw) {
        Set<Integer> result = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("NONE")) return result;
        Matcher m = POSITIVE_INT_PATTERN.matcher(raw);
        while (m.find()) {
            try {
                int val = Integer.parseInt(m.group(1));
                if (val > 0) result.add(val);
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    public static Set<Integer> parseIntSet(String raw, Set<Integer> allowed) {
        Set<Integer> result = parseIntSet(raw);
        if (allowed != null) {
            result.retainAll(allowed);
        }
        return result;
    }

    public static String extractSectionBounded(String text, String header, List<String> stopHeaders) {
        return extractSectionBounded(text, header, stopHeaders, false);
    }

    public static String extractSectionBounded(
            String text,
            String header,
            List<String> stopHeaders,
            boolean treatNoneAsEmpty) {
        if (text == null || text.isBlank() || header == null || header.isBlank()) {
            return "";
        }
        Matcher startMatcher = Pattern.compile(
                "(?i)(?<![A-Za-z0-9_])" + Pattern.quote(header)).matcher(text);
        if (!startMatcher.find()) {
            return "";
        }
        String block = text.substring(startMatcher.end()).trim();
        if (block.isEmpty()) {
            return "";
        }
        int cut = block.length();
        if (stopHeaders != null) {
            for (String stop : stopHeaders) {
                if (stop == null || stop.isEmpty()) continue;
                Matcher stopMatcher = Pattern.compile(
                        "(?i)(?<![A-Za-z0-9_])" + Pattern.quote(stop)).matcher(block);
                if (stopMatcher.find() && stopMatcher.start() < cut) {
                    cut = stopMatcher.start();
                }
            }
        }
        String sliced = block.substring(0, cut).trim();
        return (treatNoneAsEmpty && sliced.equalsIgnoreCase("NONE")) ? "" : sliced;
    }

    // =========================================================================
    // MANIFEST PARSING, FIELD EXTRACTION & COMPACT INDEXING
    // =========================================================================

    public static String normalizeItemType(String raw) {
        if (raw == null || raw.isBlank()) return "FUNCTION";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (u.contains("VAR") || u.contains("FIELD")) return "VARIABLE";
        if (u.contains("ENUM")) return "ENUM";
        if (u.equals("STRUCT")) return "STRUCT";
        if (u.equals("INTERFACE")) return "INTERFACE";
        if (u.equals("RECORD")) return "RECORD";
        if (u.contains("CLASS")) return "CLASS";
        return "FUNCTION";
    }

    public static String extractManifestField(String manifestLine, String fieldName) {
        if (manifestLine == null || manifestLine.isBlank() || fieldName == null || fieldName.isBlank()) {
            return "";
        }
        String cleaned = manifestLine.trim().replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "");
        for (String part : MANIFEST_FIELD_SPLIT_PATTERN.split(cleaned)) {
            String p = part.trim();
            int colon = p.indexOf(':');
            if (colon <= 0) continue;
            if (p.substring(0, colon).trim().equalsIgnoreCase(fieldName)) {
                String val = p.substring(colon + 1).trim();
                return val.equalsIgnoreCase("NONE") ? "" : val;
            }
        }
        return "";
    }

    public static List<ManifestEntry> parseManifestItems(String manifest) {
        List<ManifestEntry> items = new ArrayList<>();
        if (manifest == null || manifest.isBlank()) return items;

        for (String rawLine : manifest.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            Matcher m = MANIFEST_ITEM_PATTERN.matcher(line);
            if (!m.find()) continue;

            String file = ensureCsExtension(m.group(1).trim());
            if (isSummaryPath(file)) continue;
            String type = normalizeItemType(m.group(2));
            String name = m.group(3).trim();
            int s = Integer.parseInt(m.group(4));
            int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;

            String summary = extractManifestField(line, "SUMMARY");
            if (summary.isEmpty()) {
                summary = extractManifestField(line, "SUMMARY_EXCERPT");
            }
            String extraInfo = extractManifestField(line, "EXTRA_INFO");
            String snippet = extractManifestField(line, "CODE_SNIPPET");

            items.add(new ManifestEntry(
                    file, type, name, extractBareIdentifier(name),
                    Math.min(s, e), Math.max(s, e),
                    summary, extraInfo, snippet, line));
        }
        return items;
    }

    public static String buildCompactManifestIndex(String manifest) {
        return buildCompactManifestIndex(parseManifestItems(manifest));
    }

    public static String buildCompactManifestIndex(List<ManifestEntry> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (ManifestEntry item : items) {
            sb.append("- FILE: ").append(item.file())
              .append(" | TYPE: ").append(item.type())
              .append(" | NAME: ").append(item.name())
              .append(" | LINES: ").append(item.startLine()).append("-").append(item.endLine());
            if (!item.extraInfo().isBlank()) {
                sb.append(" | EXTRA_INFO: ").append(item.extraInfo());
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    public static ManifestEntry findManifestEntryByName(List<ManifestEntry> items, String queryName) {
        if (items == null || queryName == null || queryName.isBlank()) return null;
        String bareQuery = extractBareIdentifier(queryName);
        for (ManifestEntry item : items) {
            if (item.name().equalsIgnoreCase(queryName.trim()) || item.bareName().equalsIgnoreCase(bareQuery)) {
                return item;
            }
        }
        String bareLower = bareQuery.toLowerCase(Locale.ROOT);
        for (ManifestEntry item : items) {
            if (item.name().toLowerCase(Locale.ROOT).contains(bareLower)) {
                return item;
            }
        }
        return null;
    }

    public static ManifestEntry findManifestEntryInFile(String manifest, String fileName, String targetName) {
        if (manifest == null || manifest.isBlank() || fileName == null || targetName == null) return null;
        String fileKey = normalizeFileKey(ensureCsExtension(fileName));
        String targetLower = targetName.trim().toLowerCase(Locale.ROOT);
        for (ManifestEntry item : parseManifestItems(manifest)) {
            if (!normalizeFileKey(item.file()).equals(fileKey)) continue;
            String nameLower = item.name().toLowerCase(Locale.ROOT);
            if (nameLower.equals(targetLower) || nameLower.contains(targetLower) || targetLower.contains(nameLower)) {
                return item;
            }
        }
        return null;
    }

    // =========================================================================
    // SHARED PLAN TASK COMPARISON & DIFF BUILDING BLOCKS
    // =========================================================================

    public static boolean tasksContentEqual(PlanStage.PlannedTask a, PlanStage.PlannedTask b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.suggestedAction() == b.suggestedAction()
                && Objects.equals(a.file(), b.file())
                && Objects.equals(a.targetType(), b.targetType())
                && Objects.equals(a.targetName(), b.targetName())
                && Objects.equals(a.anchor(), b.anchor())
                && Objects.equals(a.dependencies(), b.dependencies())
                && Objects.equals(a.goal(), b.goal());
    }

    public static void appendFieldDiff(StringBuilder sb, String fieldName, String oldVal, String newVal) {
        String a = oldVal == null ? "" : oldVal.trim();
        String b = newVal == null ? "" : newVal.trim();
        if (a.equals(b)) return;
        sb.append("  ").append(fieldName).append(":\n");
        sb.append("    - ").append(a).append("\n");
        sb.append("    + ").append(b).append("\n");
    }

    public static boolean appendExactNamesAndSummaryDiff(
            StringBuilder sb,
            String oldExactNames,
            String newExactNames,
            String oldSummary,
            String newSummary,
            boolean useBareNameTokens) {
        boolean anyDiff = false;

        Set<String> oldNames = useBareNameTokens
                ? parseExactNameTokens(oldExactNames)
                : splitCsvTokens(oldExactNames);
        Set<String> newNames = useBareNameTokens
                ? parseExactNameTokens(newExactNames)
                : splitCsvTokens(newExactNames);

        Set<String> removedNames = new LinkedHashSet<>(oldNames);
        removedNames.removeAll(newNames);
        Set<String> addedNames = new LinkedHashSet<>(newNames);
        addedNames.removeAll(oldNames);

        if (!removedNames.isEmpty() || !addedNames.isEmpty()) {
            anyDiff = true;
            sb.append("EXACT_NAMES:\n");
            if (!removedNames.isEmpty()) sb.append("  - Removed: ").append(String.join(", ", removedNames)).append("\n");
            if (!addedNames.isEmpty()) sb.append("  + Added:   ").append(String.join(", ", addedNames)).append("\n");
        }

        String oldSum = oldSummary == null ? "" : oldSummary.trim();
        String newSum = newSummary == null ? "" : newSummary.trim();
        if (!oldSum.equals(newSum)) {
            anyDiff = true;
            sb.append("CONTRACT_SUMMARY:\n");
            sb.append("  - OLD: ").append(oldSum.isEmpty() ? "(empty)" : oldSum).append("\n");
            sb.append("  + NEW: ").append(newSum.isEmpty() ? "(empty)" : newSum).append("\n");
        }

        return anyDiff;
    }
}