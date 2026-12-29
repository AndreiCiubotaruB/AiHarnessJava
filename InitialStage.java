import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class InitialStage extends AbstractWorkflowStage<String, String> {

    private static final Pattern AMBIGUITY_BLOCK_HEADER_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?AMBIGUITY(?:[_\\s]*\\d+)?\\s*:\\s*(.*)$"
    );
    private static final Pattern OPTION_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?OPTION\\s*\\d+\\s*[:.)\\-]\\s*(.+)$"
    );

    private int initialSplitDepth = 0;
    private StageCheckpointManager checkpointManager;

    public void setCheckpointManager(StageCheckpointManager checkpointManager) {
        this.checkpointManager = checkpointManager;
    }

    public InitialStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
    }

    @Override
    public int getStageNumber() {
        return 1;
    }

    @Override
    public String getStageName() {
        return "Initial Stage";
    }

    private record AmbiguityCheckResult(
            String rawText,
            List<InteractionController.AmbiguityOptionItem> items) {}

    private record UnderstandingOutput(
            String ambiguities,
            List<InteractionController.AmbiguityOptionItem> ambiguityItems,
            String understanding) {}

    @Override
    protected String runStageLogic(String rawInitialPrompt) throws IOException {
        String latestUnderstanding = rawInitialPrompt.trim();
        String retryBaselineUnderstanding = latestUnderstanding;
        String latestGuidance = "";
        int iteration = 1;
        boolean atGate = false;
        String proposedUnderstanding = "";
        String ambiguities = "";
        List<InteractionController.AmbiguityOptionItem> ambiguityItems = Collections.emptyList();
        boolean fellBackToNoThink = false;

        if (checkpointManager != null) {
            Optional<StageCheckpointManager.CheckpointData> resumed =
                    checkpointManager.consumePendingResumeForStage(getStageNumber());
            if (resumed.isPresent()) {
                Map<String, String> st = resumed.get().state();
                latestUnderstanding = st.getOrDefault("latestUnderstanding", latestUnderstanding);
                retryBaselineUnderstanding = st.getOrDefault("retryBaselineUnderstanding", latestUnderstanding);
                latestGuidance = st.getOrDefault("latestGuidance", "");
                iteration = StageCheckpointManager.parseIntOrDefault(st.get("iteration"), 1);
                initialSplitDepth = StageCheckpointManager.parseIntOrDefault(st.get("initialSplitDepth"), 0);
                atGate = StageCheckpointManager.parseBoolOrDefault(st.get("atGate"), false);
                proposedUnderstanding = st.getOrDefault("proposedUnderstanding", "");
                ambiguities = st.getOrDefault("ambiguities", "");
                ambiguityItems = decodeAmbiguityItems(st.get("ambiguityItems"));
                fellBackToNoThink = StageCheckpointManager.parseBoolOrDefault(st.get("fellBackToNoThink"), false);
                System.out.printf("[Resume] Restored Stage 1 at Iteration %d (%s).%n",
                        iteration, atGate ? "awaiting user approval" : "generating understanding");
            }
        }

        while (true) {
            if (!atGate) {
                resetThinkFallbackFlag();
                System.out.printf("%n--- STAGE 1: INITIAL UNDERSTANDING (Iteration %d) ---%n", iteration);
                publishCheckpoint("Generating understanding (Iteration " + iteration + ")",
                        latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration,
                        false, "", "", Collections.emptyList(), false);

                UnderstandingOutput result = generateUnderstandingWithRecovery(
                        latestUnderstanding, latestGuidance, initialSplitDepth);

                proposedUnderstanding = result.understanding().isBlank()
                        ? latestUnderstanding
                        : result.understanding();
                ambiguities = result.ambiguities();
                ambiguityItems = result.ambiguityItems();
                fellBackToNoThink = didTurnFallbackToNoThink();
                atGate = true;
            }

            publishCheckpoint("Awaiting user approval at Stage 1 Gate (Iteration " + iteration + ")",
                    latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration, true,
                    proposedUnderstanding, ambiguities, ambiguityItems, fellBackToNoThink);

            if (fellBackToNoThink) {
                System.out.println("\n[Notice] Stage 1 hit maxReasoningChunks and fell back to no-think mode on one or more thinking calls.");
                System.out.println("         Review the proposed understanding/ambiguities carefully, press 'r' to retry, or increase maxReasoningChunks.");
            }

            InteractionController.InitialDecision decision = interaction.awaitInitialStageGate(
                    iteration,
                    latestUnderstanding,
                    ambiguities,
                    ambiguityItems,
                    proposedUnderstanding
            );

            switch (decision.type()) {
                case YES -> {
                    return proposedUnderstanding;
                }
                case RETRY -> {
                    latestUnderstanding = retryBaselineUnderstanding;
                    iteration++;
                    atGate = false;
                    proposedUnderstanding = "";
                    ambiguities = "";
                    ambiguityItems = Collections.emptyList();
                    fellBackToNoThink = false;
                    publishCheckpoint("Retrying understanding from baseline (Iteration " + iteration + ")",
                            latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration,
                            false, "", "", Collections.emptyList(), false);
                }
                case RESOLVE_AMBIGUITIES -> {
                    // 0-LLM deterministic replacement in proposedUnderstanding, then re-run Pass 1B ambiguity check only
                    String updated = applyAmbiguityChoicesDeterministic(
                            proposedUnderstanding, ambiguityItems, decision.selectedAmbiguityOptions());
                    System.out.println("\n  [Stage 1] Applied selected option(s) deterministically (0 LLM calls). Re-checking for remaining ambiguities (thinking)...");
                    resetThinkFallbackFlag();
                    AmbiguityCheckResult recheck = runAmbiguityCheckSafe(latestUnderstanding, updated);
                    proposedUnderstanding = updated;
                    ambiguities = recheck.rawText();
                    ambiguityItems = recheck.items();
                    fellBackToNoThink = didTurnFallbackToNoThink();
                    iteration++;
                    atGate = true;
                    publishCheckpoint("Re-checked ambiguities after user option selection (Iteration " + iteration + ")",
                            latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration,
                            true, proposedUnderstanding, ambiguities, ambiguityItems, fellBackToNoThink);
                }
                case GUIDANCE -> {
                    if (!latestGuidance.isBlank()) {
                        retryBaselineUnderstanding = proposedUnderstanding;
                    }
                    latestUnderstanding = proposedUnderstanding;
                    latestGuidance = decision.guidanceText();
                    iteration++;
                    atGate = false;
                    proposedUnderstanding = "";
                    ambiguities = "";
                    ambiguityItems = Collections.emptyList();
                    fellBackToNoThink = false;
                    publishCheckpoint("Applying user guidance (Iteration " + iteration + ")",
                            latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration,
                            false, "", "", Collections.emptyList(), false);
                }
            }
        }
    }

    private void publishCheckpoint(
            String spotSummary,
            String latestUnderstanding,
            String retryBaselineUnderstanding,
            String latestGuidance,
            int iteration,
            boolean atGate,
            String proposedUnderstanding,
            String ambiguities,
            List<InteractionController.AmbiguityOptionItem> ambiguityItems,
            boolean fellBackToNoThink) {
        if (checkpointManager == null) return;

        Map<String, String> st = new LinkedHashMap<>();
        st.put("latestUnderstanding", latestUnderstanding == null ? "" : latestUnderstanding);
        st.put("retryBaselineUnderstanding", retryBaselineUnderstanding == null ? "" : retryBaselineUnderstanding);
        st.put("latestGuidance", latestGuidance == null ? "" : latestGuidance);
        st.put("iteration", String.valueOf(iteration));
        st.put("initialSplitDepth", String.valueOf(initialSplitDepth));
        st.put("atGate", String.valueOf(atGate));
        st.put("proposedUnderstanding", proposedUnderstanding == null ? "" : proposedUnderstanding);
        st.put("ambiguities", ambiguities == null ? "" : ambiguities);
        st.put("ambiguityItems", encodeAmbiguityItems(ambiguityItems));
        st.put("fellBackToNoThink", String.valueOf(fellBackToNoThink));
        checkpointManager.updateLiveSnapshot(getStageNumber(), getStageName(), spotSummary, st);
    }

    @Override
    protected String handleContextLimitExceeded(
            String rawInitialPrompt,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.initialSplitDepth = splitDepth;
        return runStageLogic(rawInitialPrompt);
    }

    private UnderstandingOutput generateUnderstandingWithRecovery(
            String latestUnderstanding,
            String latestGuidance,
            int splitDepth) {

        if (splitDepth == 0) {
            try {
                return callUnderstandingDirect(latestUnderstanding, latestGuidance);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                System.out.println("  [Stage 1 Split Recovery] Prompt exceeded context limit. Splitting input losslessly...");
                return generateUnderstandingSplit(latestUnderstanding, latestGuidance, 1);
            }
        }
        return generateUnderstandingSplit(latestUnderstanding, latestGuidance, splitDepth);
    }

    private UnderstandingOutput callUnderstandingDirect(String latestUnderstanding, String latestGuidance) {
        if (latestGuidance == null || latestGuidance.isBlank()) {
            // Pass 1A (NoThink): Structure the raw prompt into the 3 sections verbatim
            String specSysPrompt = """
                You are a Technical Understanding Assistant for a C# coding agent.
                Translate the USER PROMPT into a clear, concise, structured technical specification partitioned into three downstream sections.
                Rules:
                - Translate colloquialisms or imprecise terms (such as calling a child control a window) into accurate C# terminology.
                - Always preserve exact full .cs filenames including multi-dot names (e.g., distinguish Form1.cs from Form1.Designer.cs; never collapse them to just Form1).
                - Preserve EVERY explicit user requirement, naming rule, calculation, formatting/reorganization request, and target file without summarizing away details.
                - Write behavioral rules in concrete Trigger -> Affected Target(s) -> Effect form whenever stated by the user (explicitly noting whether an action affects only the triggering instance or all paired/related instances, and whether existing functions should be modified in-place vs. new functions created).
                - Keep each numbered item concise, concrete, and self-contained (avoid verbose narrative paragraphs).
                - Every distinct operation, layout/logic rule, and file responsibility MUST appear under REQUIREMENTS_AND_RULES.
                - Every strict invariant, naming constraint, no-regression rule, and verification condition MUST appear under CONSTRAINTS_AND_ACCEPTANCE.
                Output strictly in this plain-text format (no Markdown headings or bold on section headers):
                UNDERSTANDING:
                SCOPE_AND_FILES:
                - Goal: <1-sentence goal>
                - Target Files / Symbols: <exact .cs file names, classes, or controls mentioned, or "Determine from workspace summaries">
                REQUIREMENTS_AND_RULES:
                1. <Step/Aspect Title>: <concise technical requirement naming responsible file(s)>
                2. <Step/Aspect Title>: <concise technical requirement naming responsible file(s)>
                CONSTRAINTS_AND_ACCEPTANCE:
                - <strict constraint, edge case, naming requirement, or acceptance check>
                """;

            System.out.println("  [Stage 1] Pass 1/2: Structuring specification (no-think)...");
            String specResponse = llamaClient.chatCompletionNoThink(
                    specSysPrompt,
                    "USER PROMPT:\n" + latestUnderstanding
            );
            String normalizedSpec = stripMarkdownLabels(specResponse);
            String understanding = extractBlockAfter(normalizedSpec, "UNDERSTANDING:");
            if (understanding.isBlank()) {
                understanding = normalizedSpec.trim();
            }

            System.out.println("  [Stage 1] Pass 2/2: Checking for ambiguities (thinking)...");
            AmbiguityCheckResult ambResult = runAmbiguityCheck(latestUnderstanding, understanding);
            return new UnderstandingOutput(ambResult.rawText(), ambResult.items(), understanding);
        }

        // Guided iteration: update understanding in think mode, then run structured ambiguity check
        String guidedSysPrompt = """
            You are a Technical Understanding Assistant for a C# coding agent.
            Update the PREVIOUS UNDERSTANDING using the LATEST GUIDANCE PROMPT.
            Rules:
            - Keep all unaffected items across SCOPE_AND_FILES, REQUIREMENTS_AND_RULES, and CONSTRAINTS_AND_ACCEPTANCE intact.
            - Apply the LATEST GUIDANCE PROMPT accurately (including any requested formatting/structural changes or overrides to prior rules) without dropping or summarizing away any requirement.
            - Always preserve exact full .cs filenames including multi-dot names (e.g., distinguish Form1.cs from Form1.Designer.cs; never collapse them to just Form1).
            - Write behavioral rules in concrete Trigger -> Affected Target(s) -> Effect form (explicitly noting whether an action affects only the triggering instance or all paired/related instances, and whether existing functions should be modified in-place vs. new functions created).
            - Maintain the exact three-section format (avoid verbose narrative paragraphs).
            Output strictly in this plain-text format (no Markdown headings or bold on section headers):
            UNDERSTANDING:
            SCOPE_AND_FILES:
            - Goal: <1-sentence goal>
            - Target Files / Symbols: <exact .cs file names, classes, or controls mentioned, or "Determine from workspace summaries">
            REQUIREMENTS_AND_RULES:
            1. <Step/Aspect Title>: <concise technical requirement naming responsible file(s)>
            2. <Step/Aspect Title>: <concise technical requirement naming responsible file(s)>
            CONSTRAINTS_AND_ACCEPTANCE:
            - <strict constraint, edge case, naming requirement, or acceptance check>
            """;

        String userPayload = "PREVIOUS UNDERSTANDING:\n" + latestUnderstanding + "\n\n"
                + "LATEST GUIDANCE PROMPT:\n" + latestGuidance;
        System.out.println("  [Stage 1] Pass 1/2: Updating understanding with guidance (thinking)...");
        String response = callThinkTracked(guidedSysPrompt, userPayload);
        String normalizedGuided = stripMarkdownLabels(response);

        String understanding = extractBlockAfter(normalizedGuided, "UNDERSTANDING:");
        if (understanding.isBlank()) {
            understanding = normalizedGuided.trim();
        }
        int trailingAmbIdx = understanding.indexOf("\nAMBIGUITIES:");
        if (trailingAmbIdx != -1) {
            understanding = understanding.substring(0, trailingAmbIdx).trim();
        }

        System.out.println("  [Stage 1] Pass 2/2: Checking updated understanding for ambiguities (thinking)...");
        AmbiguityCheckResult ambResult = runAmbiguityCheck(
                latestUnderstanding + "\n\nLATEST GUIDANCE:\n" + latestGuidance,
                understanding);
        return new UnderstandingOutput(ambResult.rawText(), ambResult.items(), understanding);
    }

    private AmbiguityCheckResult runAmbiguityCheckSafe(String referencePrompt, String understanding) {
        try {
            return runAmbiguityCheck(referencePrompt, understanding);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return new AmbiguityCheckResult("NONE", Collections.emptyList());
        }
    }

    private AmbiguityCheckResult runAmbiguityCheck(String referencePrompt, String understanding) {
        String ambiguitySysPrompt = """
            You are a Technical Ambiguity Reviewer for a C# coding agent.
            Evaluate ONLY the 4 checklist items below by comparing REFERENCE PROMPT against STRUCTURED SPECIFICATION.
            Rules:
            - Evaluate each of the 4 checks once and stop. Do NOT invent extra categories.
            - Do NOT rewrite the specification.
            - Do NOT flag missing source-code details (line numbers, class internals, exact existing method names) — later stages inspect the codebase.
            - Mark a check OK unless a genuine ambiguity blocks planning or could cause wrong C# behavior.
            - Under CHECK_3_BEHAVIOR_COUPLING_AND_STRATEGY, explicitly check for under-specified runtime behavior or edit strategy, including:
              * Effect coupling: whether an event/operation affects ONLY the triggering item (`sender`) vs. ALL paired/related items together (e.g., original + clone synchronized).
              * Edit strategy: whether to MODIFY existing functions/handlers in-place vs. CREATE separate/cloned functions/handlers.
              * Behavior semantics: replacing vs. extending existing behavior, shared vs. independent state, static vs. dynamic values/calculations, or missing thresholds/naming rules.
            - For EVERY non-OK ambiguity, emit a structured `AMBIGUITY_N:` block with 2-4 concrete, self-contained `OPTION` choices so the user can resolve it with a single number (0 LLM calls).
              * `TARGET_PHRASE:` must be an EXACT verbatim phrase copied from STRUCTURED SPECIFICATION to replace, OR `NONE` if it is a missing rule to append under `SECTION:`.
              * Each `OPTION k:` must be a complete, ready-to-insert replacement phrase/rule (not a vague label).
            Output strictly in this plain-text format (no Markdown bold/headings):
            CHECK_1_SCOPE_AND_FILES: <OK, or 1 concise sentence>
            CHECK_2_TERMINOLOGY: <OK, or 1 concise sentence>
            CHECK_3_BEHAVIOR_COUPLING_AND_STRATEGY: <OK, or 1 concise sentence>
            CHECK_4_CONTRADICTIONS: <OK, or 1 concise sentence>
            AMBIGUITIES:
            NONE
            (OR, if any check is non-OK, replace NONE with one or more blocks:)
            AMBIGUITY_1:
            QUESTION: <1 concise question describing the ambiguity>
            TARGET_PHRASE: <exact verbatim phrase from STRUCTURED SPECIFICATION to replace, or NONE>
            SECTION: <SCOPE_AND_FILES | REQUIREMENTS_AND_RULES | CONSTRAINTS_AND_ACCEPTANCE>
            OPTION 1: <concrete self-contained replacement phrase or rule>
            OPTION 2: <concrete self-contained replacement phrase or rule>
            """;

        String ambiguityPayload = "REFERENCE PROMPT:\n" + referencePrompt
                + "\n\nSTRUCTURED SPECIFICATION:\n" + understanding;
        String ambiguityResponse = callThinkTracked(ambiguitySysPrompt, ambiguityPayload);
        String normalizedAmb = stripMarkdownLabels(ambiguityResponse);
        String ambiguitiesBlock = extractBlockAfter(normalizedAmb, "AMBIGUITIES:");
        if (ambiguitiesBlock.isBlank() || ambiguitiesBlock.trim().equalsIgnoreCase("NONE")) {
            return new AmbiguityCheckResult("NONE", Collections.emptyList());
        }
        List<InteractionController.AmbiguityOptionItem> parsedItems = parseAmbiguityItems(ambiguitiesBlock);
        return new AmbiguityCheckResult(ambiguitiesBlock.trim(), parsedItems);
    }

    private List<InteractionController.AmbiguityOptionItem> parseAmbiguityItems(String block) {
        List<InteractionController.AmbiguityOptionItem> items = new ArrayList<>();
        if (block == null || block.isBlank() || block.trim().equalsIgnoreCase("NONE")) {
            return items;
        }

        String curQuestion = "";
        String curTargetPhrase = "";
        String curSection = "CONSTRAINTS_AND_ACCEPTANCE";
        List<String> curOptions = new ArrayList<>();
        boolean inItem = false;

        for (String rawLine : block.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.equalsIgnoreCase("NONE")) continue;

            Matcher hdr = AMBIGUITY_BLOCK_HEADER_PATTERN.matcher(line);
            if (hdr.matches()) {
                flushAmbiguityItem(items, curQuestion, curTargetPhrase, curSection, curOptions);
                curQuestion = hdr.group(1) == null ? "" : hdr.group(1).trim();
                curTargetPhrase = "";
                curSection = "CONSTRAINTS_AND_ACCEPTANCE";
                curOptions = new ArrayList<>();
                inItem = true;
                continue;
            }

            String upper = line.toUpperCase(Locale.ROOT);
            if (upper.startsWith("QUESTION:")) {
                if (inItem && !curOptions.isEmpty()) {
                    flushAmbiguityItem(items, curQuestion, curTargetPhrase, curSection, curOptions);
                    curTargetPhrase = "";
                    curSection = "CONSTRAINTS_AND_ACCEPTANCE";
                    curOptions = new ArrayList<>();
                }
                curQuestion = line.substring("QUESTION:".length()).trim();
                inItem = true;
            } else if (upper.startsWith("TARGET_PHRASE:")) {
                String val = stripSurroundingQuotes(line.substring("TARGET_PHRASE:".length()).trim());
                curTargetPhrase = val.equalsIgnoreCase("NONE") ? "" : val;
            } else if (upper.startsWith("SECTION:")) {
                curSection = normalizeTargetSection(line.substring("SECTION:".length()).trim());
            } else {
                Matcher om = OPTION_LINE_PATTERN.matcher(line);
                if (om.matches()) {
                    String optText = om.group(1).trim();
                    if (!optText.isEmpty() && !optText.equalsIgnoreCase("NONE")) {
                        curOptions.add(optText);
                        inItem = true;
                    }
                }
            }
        }

        flushAmbiguityItem(items, curQuestion, curTargetPhrase, curSection, curOptions);
        return items;
    }

    private void flushAmbiguityItem(
            List<InteractionController.AmbiguityOptionItem> out,
            String question,
            String targetPhrase,
            String section,
            List<String> options) {
        if (options == null || options.size() < 2) {
            return;
        }
        String q = (question == null || question.isBlank()) ? "Clarify ambiguous requirement:" : question.trim();
        out.add(new InteractionController.AmbiguityOptionItem(
                q,
                targetPhrase == null ? "" : targetPhrase.trim(),
                normalizeTargetSection(section),
                List.copyOf(options)));
    }

    private String normalizeTargetSection(String raw) {
        if (raw == null || raw.isBlank()) return "CONSTRAINTS_AND_ACCEPTANCE";
        String u = raw.trim().toUpperCase(Locale.ROOT).replace(":", "");
        if (u.contains("SCOPE")) return "SCOPE_AND_FILES";
        if (u.contains("REQUIREMENT") || u.contains("RULE")) return "REQUIREMENTS_AND_RULES";
        return "CONSTRAINTS_AND_ACCEPTANCE";
    }

    private String stripSurroundingQuotes(String s) {
        if (s == null || s.length() < 2) return s == null ? "" : s;
        if ((s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'"))
                || (s.startsWith("`") && s.endsWith("`"))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * Deterministically applies user-selected ambiguity options to {@code understanding}
     * with ZERO LLM calls: replaces exact verbatim {@code targetPhrase} if present,
     * otherwise appends the chosen rule cleanly under {@code targetSection}.
     */
    private String applyAmbiguityChoicesDeterministic(
            String understanding,
            List<InteractionController.AmbiguityOptionItem> items,
            Map<Integer, Integer> selections) {
        if (understanding == null || items == null || selections == null || selections.isEmpty()) {
            return understanding == null ? "" : understanding;
        }
        String updated = understanding;

        for (var entry : selections.entrySet()) {
            int itemIdx = entry.getKey();
            int optIdx = entry.getValue();
            if (itemIdx < 0 || itemIdx >= items.size()) continue;
            InteractionController.AmbiguityOptionItem item = items.get(itemIdx);
            if (optIdx < 0 || optIdx >= item.options().size()) continue;

            String chosenText = item.options().get(optIdx).trim();
            if (chosenText.isEmpty()) continue;

            boolean replaced = false;
            String targetPhrase = item.targetPhrase();
            if (targetPhrase != null && !targetPhrase.isBlank()) {
                int exactIdx = updated.indexOf(targetPhrase);
                if (exactIdx != -1) {
                    updated = updated.substring(0, exactIdx)
                            + chosenText
                            + updated.substring(exactIdx + targetPhrase.length());
                    replaced = true;
                } else {
                    Pattern ciPat = Pattern.compile(Pattern.quote(targetPhrase), Pattern.CASE_INSENSITIVE);
                    Matcher m = ciPat.matcher(updated);
                    if (m.find()) {
                        updated = m.replaceFirst(Matcher.quoteReplacement(chosenText));
                        replaced = true;
                    }
                }
            }

            if (!replaced) {
                String sectionHeader = switch (normalizeTargetSection(item.targetSection())) {
                    case "SCOPE_AND_FILES" -> PromptLedger.SECTION_SCOPE;
                    case "REQUIREMENTS_AND_RULES" -> PromptLedger.SECTION_REQUIREMENTS;
                    default -> PromptLedger.SECTION_CONSTRAINTS;
                };
                updated = appendRuleToSection(updated, sectionHeader, chosenText);
            }
        }
        return updated.trim();
    }

    private String appendRuleToSection(String understanding, String sectionHeader, String ruleText) {
        String bulletLine = ruleText.startsWith("-") ? ruleText : ("- " + ruleText);
        List<String> allHeaders = List.of(
                PromptLedger.SECTION_SCOPE,
                PromptLedger.SECTION_REQUIREMENTS,
                PromptLedger.SECTION_CONSTRAINTS);

        String[] lines = understanding.split("\\r?\\n", -1);
        int sectionLineIdx = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().toUpperCase(Locale.ROOT).startsWith(sectionHeader)) {
                sectionLineIdx = i;
                break;
            }
        }
        if (sectionLineIdx == -1) {
            return understanding.trim() + "\n\n" + sectionHeader + "\n" + bulletLine;
        }

        int nextSectionIdx = lines.length;
        for (int i = sectionLineIdx + 1; i < lines.length; i++) {
            String u = lines[i].trim().toUpperCase(Locale.ROOT);
            for (String h : allHeaders) {
                if (!h.equals(sectionHeader) && u.startsWith(h)) {
                    nextSectionIdx = i;
                    break;
                }
            }
            if (nextSectionIdx != lines.length) break;
        }

        int insertAfterIdx = nextSectionIdx - 1;
        while (insertAfterIdx > sectionLineIdx && lines[insertAfterIdx].isBlank()) {
            insertAfterIdx--;
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            sb.append(lines[i]);
            if (i == insertAfterIdx) {
                sb.append('\n').append(bulletLine);
            }
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private String encodeAmbiguityItems(List<InteractionController.AmbiguityOptionItem> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (InteractionController.AmbiguityOptionItem item : items) {
            sb.append(StageCheckpointManager.encodeString(item.question())).append('|')
              .append(StageCheckpointManager.encodeString(item.targetPhrase())).append('|')
              .append(StageCheckpointManager.encodeString(item.targetSection())).append('|')
              .append(StageCheckpointManager.encodeString(
                      StageCheckpointManager.encodeStringCollection(item.options())))
              .append('\n');
        }
        return sb.toString();
    }

    private List<InteractionController.AmbiguityOptionItem> decodeAmbiguityItems(String raw) {
        List<InteractionController.AmbiguityOptionItem> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\|", -1);
            if (parts.length != 4) continue;
            String q = StageCheckpointManager.decodeString(parts[0]);
            String tp = StageCheckpointManager.decodeString(parts[1]);
            String sec = StageCheckpointManager.decodeString(parts[2]);
            List<String> opts = StageCheckpointManager.decodeStringList(
                    StageCheckpointManager.decodeString(parts[3]));
            if (!opts.isEmpty()) {
                out.add(new InteractionController.AmbiguityOptionItem(
                        q == null ? "" : q,
                        tp == null ? "" : tp,
                        sec == null ? "CONSTRAINTS_AND_ACCEPTANCE" : sec,
                        List.copyOf(opts)));
            }
        }
        return out;
    }

    private UnderstandingOutput generateUnderstandingSplit(
            String latestUnderstanding,
            String latestGuidance,
            int depth) {

        if (depth > getActiveMaxContextSplitDepth()) {
            throw new LlamaClient.ContextLimitExceededException(
                    "Stage 1 exceeded max context split depth (" + getActiveMaxContextSplitDepth() + ").");
        }

        if (latestGuidance == null || latestGuidance.isBlank()) {
            List<String> halves = splitTextInHalfLossless(latestUnderstanding);
            if (halves.size() < 2) {
                throw new LlamaClient.ContextLimitExceededException("Stage 1 prompt cannot be split further.");
            }
            System.out.printf("  [Stage 1 Split Recovery] Processing prompt in 2 sequential halves (depth %d)...%n", depth);
            UnderstandingOutput first = processPromptChunk(halves.get(0), depth);
            return integrateChunk(first, halves.get(1), depth);
        } else {
            if (latestGuidance.length() >= latestUnderstanding.length()) {
                List<String> guidanceHalves = splitTextInHalfLossless(latestGuidance);
                if (guidanceHalves.size() < 2) {
                    throw new LlamaClient.ContextLimitExceededException("Stage 1 guidance cannot be split further.");
                }
                System.out.printf("  [Stage 1 Split Recovery] Applying guidance in 2 sequential halves (depth %d)...%n", depth);
                UnderstandingOutput afterFirst = applyGuidanceSafely(latestUnderstanding, guidanceHalves.get(0), depth);
                return applyGuidanceSafely(afterFirst.understanding(), guidanceHalves.get(1), depth);
            } else {
                List<String> understandingHalves = splitTextInHalfLossless(latestUnderstanding);
                if (understandingHalves.size() < 2) {
                    throw new LlamaClient.ContextLimitExceededException("Stage 1 understanding cannot be split further.");
                }
                System.out.printf("  [Stage 1 Split Recovery] Updating split understanding halves with guidance (depth %d)...%n", depth);
                UnderstandingOutput left = applyGuidanceSafely(understandingHalves.get(0), latestGuidance, depth);
                UnderstandingOutput right = applyGuidanceSafely(understandingHalves.get(1), latestGuidance, depth);
                return mergeUnderstandings(left, right);
            }
        }
    }

    private UnderstandingOutput processPromptChunk(String chunk, int depth) {
        try {
            return callUnderstandingDirect(chunk, "");
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return generateUnderstandingSplit(chunk, "", depth + 1);
        }
    }

    private UnderstandingOutput applyGuidanceSafely(String understanding, String guidance, int depth) {
        try {
            return callUnderstandingDirect(understanding, guidance);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return generateUnderstandingSplit(understanding, guidance, depth + 1);
        }
    }

    private UnderstandingOutput integrateChunk(UnderstandingOutput existing, String nextChunk, int depth) {
        String integrateGuidance = "Also incorporate ALL requirements from this continuation of the user prompt into SCOPE_AND_FILES, REQUIREMENTS_AND_RULES, and CONSTRAINTS_AND_ACCEPTANCE without dropping any earlier detail:\n" + nextChunk;
        try {
            UnderstandingOutput merged = callUnderstandingDirect(existing.understanding(), integrateGuidance);
            String combinedAmb = combineAmbiguities(existing.ambiguities(), merged.ambiguities());
            List<InteractionController.AmbiguityOptionItem> combinedItems = combineAmbiguityItems(existing.ambiguityItems(), merged.ambiguityItems());
            return new UnderstandingOutput(combinedAmb, combinedItems, merged.understanding());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            UnderstandingOutput nextOut = processPromptChunk(nextChunk, depth + 1);
            return mergeUnderstandings(existing, nextOut);
        }
    }

    private UnderstandingOutput mergeUnderstandings(UnderstandingOutput first, UnderstandingOutput second) {
        String combinedAmb = combineAmbiguities(first.ambiguities(), second.ambiguities());
        List<InteractionController.AmbiguityOptionItem> combinedItems = combineAmbiguityItems(first.ambiguityItems(), second.ambiguityItems());
        Map<String, String> m1 = PromptLedger.parseStructuredUnderstanding(first.understanding());
        Map<String, String> m2 = PromptLedger.parseStructuredUnderstanding(second.understanding());

        boolean hasSections = !m1.get(PromptLedger.SECTION_SCOPE).isBlank()
                || !m1.get(PromptLedger.SECTION_REQUIREMENTS).isBlank()
                || !m2.get(PromptLedger.SECTION_SCOPE).isBlank()
                || !m2.get(PromptLedger.SECTION_REQUIREMENTS).isBlank();

        if (!hasSections) {
            String combinedUnderstanding = (first.understanding().trim() + "\n\n" + second.understanding().trim()).trim();
            return new UnderstandingOutput(combinedAmb, combinedItems, combinedUnderstanding);
        }

        StringBuilder sb = new StringBuilder();
        String p1 = m1.getOrDefault(PromptLedger.SECTION_PREAMBLE, "").trim();
        String p2 = m2.getOrDefault(PromptLedger.SECTION_PREAMBLE, "").trim();
        String chosenPreamble = !p1.isEmpty() ? p1 : p2;
        if (!chosenPreamble.isEmpty()) {
            sb.append(chosenPreamble).append("\n\n");
        }
        appendMergedSection(sb, PromptLedger.SECTION_SCOPE, m1.get(PromptLedger.SECTION_SCOPE), m2.get(PromptLedger.SECTION_SCOPE));
        appendMergedSection(sb, PromptLedger.SECTION_REQUIREMENTS, m1.get(PromptLedger.SECTION_REQUIREMENTS), m2.get(PromptLedger.SECTION_REQUIREMENTS));
        appendMergedSection(sb, PromptLedger.SECTION_CONSTRAINTS, m1.get(PromptLedger.SECTION_CONSTRAINTS), m2.get(PromptLedger.SECTION_CONSTRAINTS));
        return new UnderstandingOutput(combinedAmb, combinedItems, sb.toString().trim());
    }

    private List<InteractionController.AmbiguityOptionItem> combineAmbiguityItems(
            List<InteractionController.AmbiguityOptionItem> a,
            List<InteractionController.AmbiguityOptionItem> b) {
        List<InteractionController.AmbiguityOptionItem> out = new ArrayList<>();
        if (a != null) out.addAll(a);
        if (b != null) out.addAll(b);
        return out;
    }

    private void appendMergedSection(StringBuilder sb, String header, String firstPart, String secondPart) {
        String a = firstPart == null ? "" : firstPart.trim();
        String b = secondPart == null ? "" : secondPart.trim();
        if (a.isEmpty() && b.isEmpty()) return;
        sb.append(header).append("\n");
        if (!a.isEmpty()) sb.append(a).append("\n");
        if (!b.isEmpty() && !b.equals(a)) sb.append(b).append("\n");
        sb.append("\n");
    }

    private String combineAmbiguities(String a, String b) {
        boolean aEmpty = (a == null || a.isBlank() || a.equalsIgnoreCase("NONE"));
        boolean bEmpty = (b == null || b.isBlank() || b.equalsIgnoreCase("NONE"));
        if (aEmpty && bEmpty) return "NONE";
        if (aEmpty) return b.trim();
        if (bEmpty) return a.trim();
        return a.trim() + "; " + b.trim();
    }
}