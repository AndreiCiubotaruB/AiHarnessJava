import java.util.*;

public class PromptLedger {

    public static final String SECTION_PREAMBLE = "__PREAMBLE__";
    public static final String SECTION_SCOPE = "SCOPE_AND_FILES:";
    public static final String SECTION_REQUIREMENTS = "REQUIREMENTS_AND_RULES:";
    public static final String SECTION_CONSTRAINTS = "CONSTRAINTS_AND_ACCEPTANCE:";

    private final String approvedUnderstanding;
    private final String preamble;
    private final String scopeAndFiles;
    private final String requirementsAndRules;
    private final String constraintsAndAcceptance;
    private String mergedPrepareGuidance = "";

    public PromptLedger(String approvedUnderstanding) {
        this.approvedUnderstanding = approvedUnderstanding == null ? "" : approvedUnderstanding.trim();
        Map<String, String> parsed = parseStructuredUnderstanding(this.approvedUnderstanding);
        this.preamble = parsed.getOrDefault(SECTION_PREAMBLE, "");
        this.scopeAndFiles = parsed.getOrDefault(SECTION_SCOPE, "");
        this.requirementsAndRules = parsed.getOrDefault(SECTION_REQUIREMENTS, "");
        this.constraintsAndAcceptance = parsed.getOrDefault(SECTION_CONSTRAINTS, "");
    }

    public PromptLedger(
            String approvedUnderstanding,
            String scopeAndFiles,
            String requirementsAndRules,
            String constraintsAndAcceptance) {
        this.approvedUnderstanding = approvedUnderstanding == null ? "" : approvedUnderstanding.trim();
        Map<String, String> fallback = parseStructuredUnderstanding(this.approvedUnderstanding);
        this.preamble = fallback.getOrDefault(SECTION_PREAMBLE, "");
        this.scopeAndFiles = (scopeAndFiles != null && !scopeAndFiles.isBlank())
                ? scopeAndFiles.trim()
                : fallback.getOrDefault(SECTION_SCOPE, "");
        this.requirementsAndRules = (requirementsAndRules != null && !requirementsAndRules.isBlank())
                ? requirementsAndRules.trim()
                : fallback.getOrDefault(SECTION_REQUIREMENTS, "");
        this.constraintsAndAcceptance = (constraintsAndAcceptance != null && !constraintsAndAcceptance.isBlank())
                ? constraintsAndAcceptance.trim()
                : fallback.getOrDefault(SECTION_CONSTRAINTS, "");
    }

    public static Map<String, String> parseStructuredUnderstanding(String rawUnderstanding) {
        Map<String, String> sections = new LinkedHashMap<>();
        sections.put(SECTION_PREAMBLE, "");
        sections.put(SECTION_SCOPE, "");
        sections.put(SECTION_REQUIREMENTS, "");
        sections.put(SECTION_CONSTRAINTS, "");
        if (rawUnderstanding == null || rawUnderstanding.isBlank()) {
            return sections;
        }

        String currentKey = null;
        Map<String, StringBuilder> builders = new LinkedHashMap<>();
        builders.put(SECTION_PREAMBLE, new StringBuilder());
        builders.put(SECTION_SCOPE, new StringBuilder());
        builders.put(SECTION_REQUIREMENTS, new StringBuilder());
        builders.put(SECTION_CONSTRAINTS, new StringBuilder());

        for (String line : rawUnderstanding.split("\\r?\\n")) {
            String trimmed = line.trim();
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (upper.startsWith(SECTION_SCOPE)) {
                currentKey = SECTION_SCOPE;
                String rest = trimmed.substring(SECTION_SCOPE.length()).trim();
                if (!rest.isEmpty()) builders.get(currentKey).append(rest).append("\n");
            } else if (upper.startsWith(SECTION_REQUIREMENTS)) {
                currentKey = SECTION_REQUIREMENTS;
                String rest = trimmed.substring(SECTION_REQUIREMENTS.length()).trim();
                if (!rest.isEmpty()) builders.get(currentKey).append(rest).append("\n");
            } else if (upper.startsWith(SECTION_CONSTRAINTS)) {
                currentKey = SECTION_CONSTRAINTS;
                String rest = trimmed.substring(SECTION_CONSTRAINTS.length()).trim();
                if (!rest.isEmpty()) builders.get(currentKey).append(rest).append("\n");
            } else if (currentKey != null) {
                builders.get(currentKey).append(line).append("\n");
            } else {
                builders.get(SECTION_PREAMBLE).append(line).append("\n");
            }
        }

        for (var entry : builders.entrySet()) {
            sections.put(entry.getKey(), entry.getValue().toString().trim());
        }
        return sections;
    }

    public String getApprovedUnderstanding() {
        return approvedUnderstanding;
    }

    public String getPreamble() {
        return preamble;
    }

    public String getScopeAndFiles() {
        return scopeAndFiles;
    }

    public String getRequirementsAndRules() {
        return requirementsAndRules;
    }

    public String getConstraintsAndAcceptance() {
        return constraintsAndAcceptance;
    }

    public String getPrepareUnderstandingSlice() {
        if (scopeAndFiles.isBlank() && requirementsAndRules.isBlank()) {
            return approvedUnderstanding;
        }
        StringBuilder sb = new StringBuilder();
        if (!preamble.isBlank()) {
            sb.append(preamble).append("\n\n");
        }
        if (!scopeAndFiles.isBlank()) {
            sb.append(SECTION_SCOPE).append("\n").append(scopeAndFiles).append("\n\n");
        }
        if (!requirementsAndRules.isBlank()) {
            sb.append(SECTION_REQUIREMENTS).append("\n").append(requirementsAndRules).append("\n\n");
        }
        return sb.toString().trim();
    }

    public String getMergedPrepareGuidance() {
        return mergedPrepareGuidance;
    }

    public void setMergedPrepareGuidance(String mergedPrepareGuidance) {
        this.mergedPrepareGuidance = (mergedPrepareGuidance == null) ? "" : mergedPrepareGuidance.trim();
    }

    public String buildPrepareContext(String currentRelevantItems, String guidance) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== APPROVED UNDERSTANDING (SCOPE & REQUIREMENTS) ===\n")
          .append(getPrepareUnderstandingSlice()).append("\n\n");

        if (currentRelevantItems != null && !currentRelevantItems.isBlank()) {
            sb.append("=== CURRENT RELEVANT ITEMS LIST ===\n").append(currentRelevantItems).append("\n\n");
        }

        if (guidance != null && !guidance.isBlank()) {
            sb.append("=== GUIDANCE FOR RELEVANT ITEMS LIST ===\n").append(guidance).append("\n\n");
        }

        return sb.toString().trim();
    }
}