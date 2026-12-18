import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class InitialStage extends AbstractWorkflowStage<String, String> {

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

    private record UnderstandingOutput(String ambiguities, String understanding) {}

    @Override
    protected String runStageLogic(String rawInitialPrompt) throws IOException {
        String latestUnderstanding = rawInitialPrompt.trim();
        String retryBaselineUnderstanding = latestUnderstanding;
        String latestGuidance = "";
        int iteration = 1;
        boolean atGate = false;
        String proposedUnderstanding = "";
        String ambiguities = "";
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
                        latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration, false, "", "", false);

                UnderstandingOutput result = generateUnderstandingWithRecovery(
                        latestUnderstanding, latestGuidance, initialSplitDepth);

                proposedUnderstanding = result.understanding().isBlank()
                        ? latestUnderstanding
                        : result.understanding();
                ambiguities = result.ambiguities();
                fellBackToNoThink = didTurnFallbackToNoThink();
                atGate = true;
            }

            publishCheckpoint("Awaiting user approval at Stage 1 Gate (Iteration " + iteration + ")",
                    latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration, true,
                    proposedUnderstanding, ambiguities, fellBackToNoThink);

            if (fellBackToNoThink) {
                System.out.println("\n[Notice] Stage 1 hit maxReasoningChunks and fell back to no-think mode on one or more thinking calls.");
                System.out.println("         Review the proposed understanding/ambiguities carefully, press 'r' to retry, or increase maxReasoningChunks.");
            }

            InteractionController.InitialDecision decision = interaction.awaitInitialStageGate(
                    iteration,
                    latestUnderstanding,
                    ambiguities,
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
                    fellBackToNoThink = false;
                    publishCheckpoint("Retrying understanding from baseline (Iteration " + iteration + ")",
                            latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration, false, "", "", false);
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
                    fellBackToNoThink = false;
                    publishCheckpoint("Applying user guidance (Iteration " + iteration + ")",
                            latestUnderstanding, retryBaselineUnderstanding, latestGuidance, iteration, false, "", "", false);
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
                - Preserve EVERY explicit user requirement, naming rule, calculation, and target file without summarizing away details.
                - Keep each numbered item concise, concrete, and self-contained (avoid verbose narrative paragraphs).
                - Every distinct operation, layout/logic rule, and file responsibility MUST appear under REQUIREMENTS_AND_RULES.
                - Every strict invariant, naming constraint, no-regression rule, and verification condition MUST appear under CONSTRAINTS_AND_ACCEPTANCE.
                - Start UNDERSTANDING: immediately with SCOPE_AND_FILES: (do not write an introductory paragraph before SCOPE_AND_FILES:).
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

            // Pass 1B (Thinking): Check ONLY for genuine technical ambiguities (do not rewrite the spec)
            String ambiguitySysPrompt = """
                You are a Technical Ambiguity Reviewer for a coding agent.
                Evaluate ONLY the 4 checklist items below by comparing USER PROMPT against STRUCTURED SPECIFICATION.
                Rules:
                - Evaluate each of the 4 checks once and stop. Do NOT invent extra categories.
                - Do NOT rewrite the specification.
                - Do NOT flag missing source-code details (line numbers, class internals, exact existing method names) — later stages inspect the codebase.
                - Mark a check OK unless a genuine ambiguity blocks planning.
                Output strictly in this plain-text format:
                CHECK_1_SCOPE_AND_FILES: <OK, or 1 concise sentence stating what target file/scope is unclear>
                CHECK_2_TERMINOLOGY: <OK, or 1 concise sentence stating any colloquial or ambiguous technical term>
                CHECK_3_MISSING_VALUES_OR_RULES: <OK, or 1 concise sentence stating any missing threshold, naming rule, or behavior>
                CHECK_4_CONTRADICTIONS: <OK, or 1 concise sentence stating any conflicting requirement>
                AMBIGUITIES: <NONE if all 4 checks are OK, otherwise concise bullet list of only the non-OK items>
                """;

            System.out.println("  [Stage 1] Pass 2/2: Checking for ambiguities (thinking)...");
            String ambiguityPayload = "USER PROMPT:\n" + latestUnderstanding
                    + "\n\nSTRUCTURED SPECIFICATION:\n" + understanding;
            String ambiguityResponse = callThinkTracked(ambiguitySysPrompt, ambiguityPayload);
            String normalizedAmb = stripMarkdownLabels(ambiguityResponse);
            String ambiguities = extractBlockAfter(normalizedAmb, "AMBIGUITIES:");
            if (ambiguities.isBlank()) {
                ambiguities = "NONE";
            }

            return new UnderstandingOutput(ambiguities, understanding);
        }

        // Guided iteration: keep thinking mode intact
        String guidedSysPrompt = """
            You are a Technical Understanding Assistant for a C# coding agent.
            Update the PREVIOUS UNDERSTANDING using the LATEST GUIDANCE PROMPT.
            Rules:
            - Keep all unaffected items across SCOPE_AND_FILES, REQUIREMENTS_AND_RULES, and CONSTRAINTS_AND_ACCEPTANCE intact.
            - Apply the LATEST GUIDANCE PROMPT accurately without dropping or summarizing away any requirement.
            - Always preserve exact full .cs filenames including multi-dot names (e.g., distinguish Form1.cs from Form1.Designer.cs; never collapse them to just Form1).
            - Maintain the exact three-section format (avoid verbose narrative paragraphs).
            Output strictly in this plain-text format (no Markdown headings or bold on section headers):
            AMBIGUITIES: <NONE, or any remaining technical ambiguities>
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
        String response = callThinkTracked(guidedSysPrompt, userPayload);
        String normalizedGuided = stripMarkdownLabels(response);

        String ambiguities = extractBlockAfter(normalizedGuided, "AMBIGUITIES:");
        int undInAmbIdx = ambiguities.indexOf("UNDERSTANDING:");
        if (undInAmbIdx != -1) {
            ambiguities = ambiguities.substring(0, undInAmbIdx).trim();
        }
        if (ambiguities.isBlank()) {
            ambiguities = "NONE";
        }

        String understanding = extractBlockAfter(normalizedGuided, "UNDERSTANDING:");
        int trailingAmbIdx = understanding.indexOf("\nAMBIGUITIES:");
        if (trailingAmbIdx != -1) {
            understanding = understanding.substring(0, trailingAmbIdx).trim();
        }
        return new UnderstandingOutput(ambiguities, understanding);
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
            return new UnderstandingOutput(combinedAmb, merged.understanding());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            UnderstandingOutput nextOut = processPromptChunk(nextChunk, depth + 1);
            return mergeUnderstandings(existing, nextOut);
        }
    }

    private UnderstandingOutput mergeUnderstandings(UnderstandingOutput first, UnderstandingOutput second) {
        String combinedAmb = combineAmbiguities(first.ambiguities(), second.ambiguities());
        Map<String, String> m1 = PromptLedger.parseStructuredUnderstanding(first.understanding());
        Map<String, String> m2 = PromptLedger.parseStructuredUnderstanding(second.understanding());

        boolean hasSections = !m1.get(PromptLedger.SECTION_SCOPE).isBlank()
                || !m1.get(PromptLedger.SECTION_REQUIREMENTS).isBlank()
                || !m2.get(PromptLedger.SECTION_SCOPE).isBlank()
                || !m2.get(PromptLedger.SECTION_REQUIREMENTS).isBlank();

        if (!hasSections) {
            String combinedUnderstanding = (first.understanding().trim() + "\n\n" + second.understanding().trim()).trim();
            return new UnderstandingOutput(combinedAmb, combinedUnderstanding);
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
        return new UnderstandingOutput(combinedAmb, sb.toString().trim());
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