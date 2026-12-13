import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlanStage extends AbstractWorkflowStage<PlanStage.Input, PlanStage.SharedContract> {

    public record Input(PromptLedger ledger, String relevantItemsManifest) {}

    public record PlannedTask(
            int stepNumber,
            DiffAndPatchManager.ActionType suggestedAction,
            String file,
            String targetType,
            String targetName,
            String anchor,
            List<String> dependencies,
            String goal) {}

    public record SharedContract(
            String exactNames,
            String summary,
            List<PlannedTask> tasks) {}

    private record PreviousPlanView(
            SharedContract contract,
            Map<Integer, String> resolvedLabels,
            String quickNotes) {}

    private record DeterministicCheckResult(
            SharedContract pinnedContract,
            Map<Integer, String> resolvedLabelsByStep,
            List<String> hardErrors,
            List<String> warnings) {}

    private record ResolvedStepLocation(
            int stepNumber,
            String fileDisplay,
            String fileLower,
            DiffAndPatchManager.ActionType action,
            int startLine,
            int endLine,
            boolean singleLine) {}

    private record OversizedAnchorCatalog(
            String file,
            String symbolName,
            int startLine,
            int endLine,
            List<String> allLandmarks,
            List<String> priorityLandmarks,
            List<String> remainingLandmarks,
            boolean overflowed) {}

    private static final int QUICK_CHECK_MAX_TOKENS = 384;
    private static final int ANCHOR_SEARCH_MAX_TOKENS = 768;

    private static final Pattern TASK_FIELD_SPLIT_PATTERN = Pattern.compile(
            "\\|(?=\\s*(?:ACTION|FILE|TYPE|TARGET|NAME|SYMBOL|ANCHOR|SECTION|MARKER|DEPS|DEPENDENCIES|CONTEXT|GOAL|CHANGE|DESCRIPTION)\\s*:)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ABBREVIATION_PATTERN = Pattern.compile(
            "(?i)(?:\\betc\\.|\\.\\.\\.|…|(?<![\\w*])_[A-Za-z0-9_]*\\*[A-Za-z0-9_]*|\\*_[A-Za-z0-9_]+|[A-Za-z_][A-Za-z0-9_]*\\*[A-Za-z0-9_]+)"
    );
    private static final Pattern OK_ONLY_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]|\\d+[.)])?\\s*(?:ok|none)[.!]?$"
    );
    private static final Pattern TOMBSTONE_GOAL_PATTERN = Pattern.compile(
            "(?i)(?:\\(\\s*step\\s+(?:deleted|removed|omitted|dropped)\\b|^step\\s+(?:deleted|removed|omitted|dropped)\\b|^remove\\s+abandoned\\b)"
    );
    private static final Pattern VAGUE_AUDIT_GOAL_PATTERN = Pattern.compile(
            "(?i)\\b(?:audit\\s+all|find\\s+all\\s+(?:existing\\s+)?(?:functions|methods|places)|scan\\s+all|check\\s+all\\s+(?:existing\\s+)?(?:functions|methods)|inspect\\s+all\\s+(?:existing\\s+)?(?:functions|methods))\\b"
    );
    private static final Pattern INSERTION_INTENT_GOAL_PATTERN = Pattern.compile(
            "(?i)^(?:add|create|declare|insert|define|introduce|append|prepend)\\s+(?:new\\s+|declarations?|fields?|variables?|duplicate|cloned?|clone|methods?|functions?|event\\s+handlers?|code\\s+block)\\b"
    );
    private static final Pattern FIELD_DECLARATION_GOAL_PATTERN = Pattern.compile(
            "(?i)(?:\\bdeclare\\b[^.;\\n]{0,60}\\bfields?\\b|\\bdeclare\\s+(?:a\\s+|new\\s+)?(?:private|public|protected|internal)\\b|\\bdeclare\\s+(?:a\\s+|new\\s+)?(?:class\\s+|member\\s+)?(?:fields?|variables?)\\b|\\bfield\\s+declarations?\\b)"
    );
    private static final Pattern PRODUCER_FUNCTION_GOAL_PATTERN = Pattern.compile(
            "(?i)(?:^(?:add|create|define|implement|declare|introduce|clone|duplicate)\\b|\\b(?:add|create|define|implement|declare|introduce|clone|duplicate)\\b[^.;\\n]{0,60}\\b(?:methods?|functions?|handlers?|propert(?:y|ies)|helpers?|constructors?|overloads?)\\b)"
    );
    private static final Pattern PRODUCER_TYPE_GOAL_PATTERN = Pattern.compile(
            "(?i)\\b(?:add|create|define|declare|introduce)\\b[^.;\\n]{0,50}\\b(?:class|struct|enum|interface|record)\\b"
    );
    private static final Pattern SPLIT_GUIDANCE_CUE_PATTERN = Pattern.compile(
            "(?i)\\b(?:separate|split|bulk)\\b"
    );
    private static final Pattern BULK_INSTANTIATION_GOAL_PATTERN = Pattern.compile(
            "(?i)(?:\\bbulk\\b.*\\binstantiat|\\binstantiat.*\\bbulk\\b|\\binstantiat\\w*\\s+all\\b)"
    );
    private static final Pattern PROPERTY_OR_EVENT_GOAL_PATTERN = Pattern.compile(
            "(?i)\\b(?:size|backcolor|location|offset|color|propert(?:y|ies)|paint|events?|wir(?:e|ing)|handlers?)\\b"
    );
    private static final Pattern PHANTOM_REMOVAL_PATTERN = Pattern.compile(
            "(?i)\\b(?:remove|delete|drop|eliminate|undo|strip)\\s+(?:any\\s+|all\\s+|the\\s+)?(?:existing\\s+|prior\\s+|previous(?:ly\\s+added)?\\s+)?(?:calls?\\s+to\\s+|references?\\s+to\\s+|invocations?\\s+of\\s+|method\\s+|function\\s+|field\\s+|variable\\s+|control\\s+)?([A-Za-z_][A-Za-z0-9_]{2,})\\b"
    );
    private static final Pattern NEGATION_CUE_PATTERN = Pattern.compile(
            "(?i)\\b(?:remove|delete|drop|omit|eliminate|avoid|never|without|do\\s+not|don't|dont|no\\s+longer|no\\s+)\\b"
    );
    private static final Pattern MANIFEST_ITEM_PATTERN = Pattern.compile(
            "(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?"
    );
    private static final Pattern LANDMARK_LINE_NUM_PATTERN = Pattern.compile("(?i)\\bLINE\\s+(\\d+)\\b");
    private static final Set<String> NON_SYMBOL_REMOVAL_WORDS = Set.of(
            "any", "all", "the", "old", "new", "unused", "extra", "duplicate", "redundant",
            "existing", "dynamic", "runtime", "logic", "code", "line", "lines", "block",
            "call", "calls", "method", "methods", "function", "functions", "field", "fields",
            "variable", "variables", "control", "controls", "button", "buttons", "label",
            "labels", "window", "windows", "event", "events", "handler", "handlers",
            "comment", "comments", "import", "imports", "statement", "statements", "sizing",
            "resizing", "cloning", "layout", "bounding", "calculation", "calculations"
    );

    private int forcedManifestSplitDepth = 0;
    private int activeMaxLandmarksPerChunk;
    private int activeMaxSectionAnchorChunkChars;

    public PlanStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.activeMaxLandmarksPerChunk = limits.getMaxLandmarksPerChunk();
        this.activeMaxSectionAnchorChunkChars = limits.getMaxSectionAnchorChunkChars();
    }

    @Override
    public int getStageNumber() {
        return 3;
    }

    @Override
    public String getStageName() {
        return "Plan Stage";
    }

    @Override
    protected SharedContract runStageLogic(Input input) throws IOException {
        String fullUnderstanding = input.ledger().getApprovedUnderstanding();
        String relevantItems = input.relevantItemsManifest() == null ? "" : input.relevantItemsManifest().trim();

        // Extract full lossless landmark catalogs for oversized items already in Stage 2's RELEVANT_ITEMS (0 LLM calls)
        List<OversizedAnchorCatalog> oversizedCatalogs = buildOversizedAnchorCatalogs(relevantItems);
        String cachedAnchorFocusKey = "";
        String oversizedSectionAnchors = "";

        // Guidance is always applied strictly onto the last returned proposal using ONLY the latest guidance.
        // At most ONE previous proposal (before the latest guidance) is retained — never a full version history.
        SharedContract baselineProposal = null;
        String latestGuidance = "";
        PreviousPlanView previousView = null;
        int userIteration = 1;

        while (true) {
            System.out.printf("%n--- STAGE 3: PLAN (Iteration %d) ---%n", userIteration);

            boolean isGuidedFocus = baselineProposal != null && !latestGuidance.isBlank();
            String focusText = isGuidedFocus
                    ? ("=== LATEST USER GUIDANCE ===\n" + latestGuidance
                            + "\n\n=== LAST RETURNED PLAN TASKS ===\n" + formatTasksNumbered(baselineProposal.tasks()))
                    : fullUnderstanding;
            String focusKey = isGuidedFocus
                    ? ("GUIDED::" + latestGuidance + "::" + baselineProposal.tasks().size())
                    : "__INITIAL__";
            if (!focusKey.equals(cachedAnchorFocusKey)) {
                oversizedSectionAnchors = resolveOversizedSectionAnchors(
                        oversizedCatalogs, focusText, isGuidedFocus, activeMaxSectionAnchorChunkChars);
                cachedAnchorFocusKey = focusKey;
            }

            System.out.println("[Stage 3] Generating shared contract & chronological task list (think)...");

            SharedContract candidate = buildSharedContractWithRecovery(
                    fullUnderstanding,
                    relevantItems,
                    oversizedCatalogs,
                    focusText,
                    isGuidedFocus,
                    oversizedSectionAnchors,
                    baselineProposal,
                    latestGuidance,
                    "",
                    forcedManifestSplitDepth);

            DeterministicCheckResult det = runDeterministicChecksAndPin(
                    candidate, baselineProposal, latestGuidance, relevantItems);
            candidate = det.pinnedContract();

            // At most 1 surgical automatic repair for objective C# / on-disk / chronological impossibilities (0 extra validation LLM calls)
            if (!det.hardErrors().isEmpty()) {
                String hardErrorSummary = String.join("\n", det.hardErrors());
                System.out.println("  [Stage 3 Structural Check] Fixing objective structural/chronological issue(s) (1 quick repair pass):\n" + hardErrorSummary);
                SharedContract repaired = buildSharedContractWithRecovery(
                        fullUnderstanding,
                        relevantItems,
                        oversizedCatalogs,
                        focusText,
                        isGuidedFocus,
                        oversizedSectionAnchors,
                        candidate,
                        latestGuidance,
                        hardErrorSummary,
                        forcedManifestSplitDepth);
                DeterministicCheckResult repairedDet = runDeterministicChecksAndPin(
                        repaired, baselineProposal, latestGuidance, relevantItems);

                boolean repairIsUsable = repairedDet.pinnedContract() != null
                        && !repairedDet.pinnedContract().tasks().isEmpty()
                        && repairedDet.hardErrors().size() <= det.hardErrors().size();
                if (repairIsUsable) {
                    candidate = repairedDet.pinnedContract();
                    det = repairedDet;
                } else {
                    System.out.printf("  [Stage 3 Structural Check] Repair pass regressed (%d -> %d hard errors, %d tasks); keeping pre-repair draft for your review.%n",
                            det.hardErrors().size(),
                            repairedDet.hardErrors().size(),
                            repairedDet.pinnedContract() == null ? 0 : repairedDet.pinnedContract().tasks().size());
                }
            }

            if (candidate == null || candidate.tasks().isEmpty()) {
                throw new IllegalStateException("Stage 3 (Plan) produced no executable tasks.");
            }

            List<String> reviewNotes = new ArrayList<>();
            reviewNotes.addAll(det.hardErrors());
            reviewNotes.addAll(det.warnings());

            if (det.hardErrors().isEmpty()) {
                String quickAdvisory = runQuickNoThinkSanityCheck(
                        fullUnderstanding, latestGuidance, baselineProposal, candidate);
                if (!quickAdvisory.isBlank()) {
                    reviewNotes.add(quickAdvisory);
                }
            }

            SharedContract displayedContract = candidate;
            Map<Integer, String> displayedLabels = det.resolvedLabelsByStep();
            String displayedNotes = String.join("\n", reviewNotes);

            gateLoop:
            while (true) {
                printProposedPlan(displayedContract, displayedLabels, displayedNotes);

                InteractionController.PlanGateDecision decision =
                        interaction.awaitPlanStageGate(previousView != null);
                switch (decision.type()) {
                    case YES -> {
                        return displayedContract;
                    }
                    case RETRY -> {
                        userIteration++;
                        break gateLoop;
                    }
                    case PREVIOUS -> {
                        if (previousView != null) {
                            System.out.println("\n[Plan Gate] Restored previous plan (before latest guidance).");
                            displayedContract = previousView.contract();
                            displayedLabels = previousView.resolvedLabels();
                            displayedNotes = previousView.quickNotes();
                            // Consume the single saved previous snapshot so 'p' cannot step further back
                            previousView = null;
                            baselineProposal = null;
                            latestGuidance = "";
                        }
                    }
                    case GUIDANCE -> {
                        previousView = new PreviousPlanView(displayedContract, displayedLabels, displayedNotes);
                        baselineProposal = displayedContract;
                        latestGuidance = decision.guidanceText().trim();
                        userIteration++;
                        break gateLoop;
                    }
                }
            }
        }
    }

    @Override
    protected SharedContract handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.forcedManifestSplitDepth = splitDepth;
        this.activeMaxLandmarksPerChunk = Math.max(8, limits.getMaxLandmarksPerChunk() >> splitDepth);
        this.activeMaxSectionAnchorChunkChars = Math.max(800, limits.getMaxSectionAnchorChunkChars() >> splitDepth);
        System.out.printf("  [Stage 3 Split Recovery] Split depth=%d, maxLandmarksPerChunk=%d, maxSectionAnchorChunkChars=%d.%n",
                splitDepth, activeMaxLandmarksPerChunk, activeMaxSectionAnchorChunkChars);
        return runStageLogic(input);
    }

    private void printProposedPlan(
            SharedContract contract,
            Map<Integer, String> resolvedLabels,
            String quickNotes) {
        InteractionController.printDelimiter();
        System.out.println("[Stage 3: Proposed Plan]");
        System.out.println("EXACT_NAMES: " + (contract.exactNames().isBlank() ? "NONE" : contract.exactNames()));
        System.out.println("\nCHRONOLOGICALLY ORDERED TASKS (" + contract.tasks().size() + "):");
        for (PlannedTask t : contract.tasks()) {
            String anchorInfo = (t.anchor() == null || t.anchor().isBlank()) ? "" : " | ANCHOR: " + t.anchor();
            String depInfo = t.dependencies().isEmpty() ? "" : " | DEPS: " + String.join(", ", t.dependencies());
            String resolvedTag = resolvedLabels.getOrDefault(t.stepNumber(), "");
            String resolvedSuffix = resolvedTag.isBlank() ? "" : " [" + resolvedTag + "]";
            System.out.printf("  %d. [%s] %s (%s: %s)%s%s%s%n     GOAL: %s%n",
                    t.stepNumber(), t.suggestedAction(), t.file(), t.targetType(), t.targetName(),
                    anchorInfo, depInfo, resolvedSuffix, t.goal());
        }
        if (!contract.summary().isBlank()) {
            System.out.println("\nCONTRACT_SUMMARY (Global Constraints Only):\n" + contract.summary());
        }
        if (quickNotes != null && !quickNotes.isBlank()) {
            System.out.println("\n[Quick Check Notes]\n" + quickNotes);
        }
    }

    // =========================================================================
    // LOSSLESS SECTION ANCHOR EXTRACTION & CHUNKED SEARCH (NO BLIND OMISSIONS)
    // =========================================================================

    private List<OversizedAnchorCatalog> buildOversizedAnchorCatalogs(String relevantItemsManifest) {
        List<OversizedAnchorCatalog> catalogs = new ArrayList<>();
        if (relevantItemsManifest == null || relevantItemsManifest.isBlank()) {
            return catalogs;
        }

        Set<String> relevantSymbolNames = new LinkedHashSet<>();
        record ManifestEntry(String file, String type, String name, int start, int end) {}
        List<ManifestEntry> entries = new ArrayList<>();

        for (String line : relevantItemsManifest.split("\\r?\\n")) {
            Matcher m = MANIFEST_ITEM_PATTERN.matcher(line.trim());
            if (!m.find()) continue;
            String file = ensureCsExtension(m.group(1).trim());
            if (isSummaryPath(file)) continue;
            String type = m.group(2).trim().toUpperCase(Locale.ROOT);
            String name = m.group(3).trim();
            int start = Integer.parseInt(m.group(4));
            int end = m.group(5) != null ? Integer.parseInt(m.group(5)) : start;
            entries.add(new ManifestEntry(file, type, name, start, end));

            String bare = normalizeBareName(name);
            if (bare.length() >= 3) {
                relevantSymbolNames.add(bare);
            }
        }

        int maxSlice = limits.getMaxInspectChunkLines();
        for (ManifestEntry e : entries) {
            if ((e.end() - e.start() + 1) <= maxSlice) continue;
            Path csFile = workspaceDir.resolve(e.file()).toAbsolutePath().normalize();
            List<String> allLandmarks = DiffAndPatchManager.extractAllSectionLandmarks(csFile, e.start(), e.end());
            if (allLandmarks.isEmpty()) continue;

            Set<String> prioritySymbols = new LinkedHashSet<>(relevantSymbolNames);
            prioritySymbols.remove(normalizeBareName(e.name()));

            List<String> priority = new ArrayList<>();
            List<String> remaining = new ArrayList<>();
            for (String lm : allLandmarks) {
                if (isBookendLandmark(lm) || landmarkMentionsAnySymbol(lm, prioritySymbols)) {
                    priority.add(lm);
                } else {
                    remaining.add(lm);
                }
            }

            int totalChars = estimateLandmarksChars(allLandmarks);
            boolean overflowed = allLandmarks.size() > activeMaxLandmarksPerChunk
                    || totalChars > activeMaxSectionAnchorChunkChars;
            catalogs.add(new OversizedAnchorCatalog(
                    e.file(), e.name(), e.start(), e.end(),
                    allLandmarks, priority, remaining, overflowed));
        }
        return catalogs;
    }

    private String resolveOversizedSectionAnchors(
            List<OversizedAnchorCatalog> catalogs,
            String focusText,
            boolean isGuidedFocus,
            int totalAnchorCharBudget) {
        if (catalogs == null || catalogs.isEmpty()) {
            return "";
        }

        int effectiveTotalBudget = Math.max(400, totalAnchorCharBudget);
        int perCatalogCharBudget = Math.max(400, effectiveTotalBudget / Math.max(1, catalogs.size()));
        StringBuilder out = new StringBuilder();

        for (OversizedAnchorCatalog cat : catalogs) {
            List<String> selected;
            boolean needsReduction = cat.overflowed()
                    || estimateLandmarksChars(cat.allLandmarks()) > perCatalogCharBudget;

            if (!needsReduction) {
                selected = cat.allLandmarks();
            } else {
                LinkedHashMap<Integer, String> mergedByLine = new LinkedHashMap<>();
                for (String lm : cat.priorityLandmarks()) {
                    mergedByLine.put(extractLandmarkLineNumber(lm), lm);
                }

                if (!cat.remainingLandmarks().isEmpty()) {
                    List<List<String>> chunks = DiffAndPatchManager.chunkLandmarks(
                            cat.remainingLandmarks(), activeMaxLandmarksPerChunk, activeMaxSectionAnchorChunkChars);
                    System.out.printf("  [Stage 3 Anchor Search] %s :: %s has %d landmark(s) (%d relevant/bookend kept; scanning %d remaining across %d chunk(s), no-think)...%n",
                            cat.file(), cat.symbolName(), cat.allLandmarks().size(),
                            cat.priorityLandmarks().size(), cat.remainingLandmarks().size(), chunks.size());

                    List<String> searched = searchRemainingLandmarksLossless(cat, chunks, focusText, isGuidedFocus);
                    for (String lm : searched) {
                        mergedByLine.putIfAbsent(extractLandmarkLineNumber(lm), lm);
                    }
                }

                selected = sortLandmarksByLineNumber(mergedByLine.values());

                if (estimateLandmarksChars(selected) > perCatalogCharBudget
                        || selected.size() > activeMaxLandmarksPerChunk) {
                    selected = reduceLandmarksLossless(cat, selected, focusText, isGuidedFocus, perCatalogCharBudget);
                }
            }

            if (selected.isEmpty()) continue;
            out.append(String.format("[%s :: %s (Lines %d-%d)]%n",
                    cat.file(), cat.symbolName(), cat.startLine(), cat.endLine()));
            for (String lm : selected) {
                out.append("  - ").append(lm).append("\n");
            }
        }

        if (out.isEmpty()) {
            return "";
        }
        return "=== AVAILABLE SECTION ANCHORS FOR OVERSIZED RELEVANT ITEMS ===\n" + out.toString().trim();
    }

    private List<String> searchRemainingLandmarksLossless(
            OversizedAnchorCatalog cat,
            List<List<String>> chunks,
            String focusText,
            boolean isGuidedFocus) {
        String sysPrompt = """
            Select ONLY the landmark lines from LANDMARK CHUNK that could serve as needed insertion or edit anchors for the goal/guidance below.
            Rules:
            - Copy matching lines VERBATIM (preserving exact `LINE <n> :: ...`), one per line.
            - Skip unrelated controls/buttons/labels not needed for the goal.
            - Output ONLY `NONE` if nothing in this chunk is relevant. No explanations.
            """;

        List<String> matches = new ArrayList<>();
        String focusHeader = isGuidedFocus
                ? focusText
                : ("=== APPROVED UNDERSTANDING ===\n" + focusText);

        for (int i = 0; i < chunks.size(); i++) {
            List<String> chunk = chunks.get(i);
            StringBuilder chunkBody = new StringBuilder();
            for (String lm : chunk) {
                chunkBody.append("- ").append(lm).append("\n");
            }
            String userPrompt = focusHeader
                    + "\n\n=== LANDMARK CHUNK " + (i + 1) + "/" + chunks.size()
                    + " (" + cat.file() + " :: " + cat.symbolName() + ") ===\n"
                    + chunkBody;

            if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt, ANCHOR_SEARCH_MAX_TOKENS)) {
                if (chunk.size() >= 2) {
                    int mid = chunk.size() / 2;
                    matches.addAll(searchRemainingLandmarksLossless(
                            cat, List.of(chunk.subList(0, mid), chunk.subList(mid, chunk.size())), focusText, isGuidedFocus));
                }
                continue;
            }

            try {
                String raw = llamaClient.chatCompletionNoThink(
                        sysPrompt, userPrompt, Math.min(ANCHOR_SEARCH_MAX_TOKENS, limits.getMaxTokens()));
                matches.addAll(matchReturnedLandmarksAgainstChunk(raw, chunk));
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (chunk.size() >= 2) {
                    int mid = chunk.size() / 2;
                    matches.addAll(searchRemainingLandmarksLossless(
                            cat, List.of(chunk.subList(0, mid), chunk.subList(mid, chunk.size())), focusText, isGuidedFocus));
                }
            }
        }
        return matches;
    }

    private List<String> reduceLandmarksLossless(
            OversizedAnchorCatalog cat,
            List<String> candidates,
            String focusText,
            boolean isGuidedFocus,
            int targetCharBudget) {
        List<String> current = candidates;
        String focusHeader = isGuidedFocus
                ? focusText
                : ("=== GOAL ===\n" + focusText);

        for (int pass = 1; pass <= 2; pass++) {
            if (estimateLandmarksChars(current) <= targetCharBudget
                    && current.size() <= activeMaxLandmarksPerChunk) {
                return current;
            }
            List<List<String>> chunks = DiffAndPatchManager.chunkLandmarks(
                    current, activeMaxLandmarksPerChunk, targetCharBudget);
            if (chunks.size() <= 1 && current.size() <= activeMaxLandmarksPerChunk
                    && estimateLandmarksChars(current) <= targetCharBudget) {
                return current;
            }
            String sysPrompt = """
                Narrow these candidate landmarks to ONLY the essential insertion/edit anchors needed for the goal (keep key structural bookends like SuspendLayout/ResumeLayout and the start/end of relevant control blocks).
                Copy chosen lines VERBATIM (`LINE <n> :: ...`), one per line. No explanations.
                """;
            LinkedHashMap<Integer, String> reduced = new LinkedHashMap<>();
            for (List<String> chunk : chunks) {
                StringBuilder body = new StringBuilder();
                for (String lm : chunk) body.append("- ").append(lm).append("\n");
                String userPrompt = focusHeader
                        + "\n\n=== CANDIDATE LANDMARKS (" + cat.file() + " :: " + cat.symbolName() + ") ===\n" + body;
                try {
                    String raw = llamaClient.chatCompletionNoThink(
                            sysPrompt, userPrompt, Math.min(ANCHOR_SEARCH_MAX_TOKENS, limits.getMaxTokens()));
                    for (String hit : matchReturnedLandmarksAgainstChunk(raw, chunk)) {
                        reduced.putIfAbsent(extractLandmarkLineNumber(hit), hit);
                    }
                } catch (LlamaClient.ContextLimitExceededException ignored) {
                }
            }
            if (reduced.isEmpty() || reduced.size() >= current.size()) {
                break;
            }
            current = sortLandmarksByLineNumber(reduced.values());
        }
        return current;
    }

    private List<String> matchReturnedLandmarksAgainstChunk(String llmOutput, List<String> chunk) {
        List<String> verified = new ArrayList<>();
        if (llmOutput == null || llmOutput.isBlank()) return verified;
        String cleaned = stripMarkdownLabels(llmOutput).trim();
        if (cleaned.equalsIgnoreCase("NONE") || cleaned.equalsIgnoreCase("OK")) return verified;

        Map<Integer, String> byLine = new LinkedHashMap<>();
        for (String lm : chunk) {
            int ln = extractLandmarkLineNumber(lm);
            if (ln > 0) byLine.put(ln, lm);
        }

        Set<Integer> matchedLines = new LinkedHashSet<>();
        for (String rawLine : cleaned.split("\\r?\\n")) {
            String t = rawLine.trim();
            if (t.isEmpty() || t.equalsIgnoreCase("NONE")) continue;
            Matcher m = LANDMARK_LINE_NUM_PATTERN.matcher(t);
            if (m.find()) {
                try {
                    int ln = Integer.parseInt(m.group(1));
                    if (byLine.containsKey(ln) && matchedLines.add(ln)) {
                        verified.add(byLine.get(ln));
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return verified;
    }

    private boolean isBookendLandmark(String lm) {
        if (lm == null) return false;
        String lower = lm.toLowerCase(Locale.ROOT);
        return lower.contains("#region") || lower.contains("#endregion")
                || lower.contains("suspendlayout(") || lower.contains("resumelayout(")
                || lower.contains("performlayout(")
                || lower.contains("this.size =") || lower.contains("this.clientsize =");
    }

    private boolean landmarkMentionsAnySymbol(String lm, Set<String> symbols) {
        if (lm == null || symbols == null || symbols.isEmpty()) return false;
        for (String sym : symbols) {
            if (Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(sym) + "(?![A-Za-z0-9_])").matcher(lm).find()) {
                return true;
            }
        }
        return false;
    }

    private int extractLandmarkLineNumber(String lm) {
        if (lm == null) return Integer.MAX_VALUE;
        Matcher m = LANDMARK_LINE_NUM_PATTERN.matcher(lm);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
    }

    private List<String> sortLandmarksByLineNumber(Collection<String> landmarks) {
        List<String> list = new ArrayList<>(landmarks);
        list.sort(Comparator.comparingInt(this::extractLandmarkLineNumber));
        return list;
    }

    private int estimateLandmarksChars(List<String> landmarks) {
        int total = 0;
        for (String lm : landmarks) {
            total += lm.length() + 6;
        }
        return total;
    }

    private List<OversizedAnchorCatalog> filterCatalogsForManifest(
            List<OversizedAnchorCatalog> catalogs,
            String manifestSlice) {
        if (catalogs == null || catalogs.isEmpty() || manifestSlice == null || manifestSlice.isBlank()) {
            return Collections.emptyList();
        }
        Set<String> filesInSlice = new HashSet<>();
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : manifestSlice.split("\\r?\\n")) {
            Matcher m = filePat.matcher(line.trim());
            if (m.find()) {
                filesInSlice.add(ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT));
            }
        }
        List<OversizedAnchorCatalog> filtered = new ArrayList<>();
        for (OversizedAnchorCatalog cat : catalogs) {
            if (filesInSlice.contains(cat.file().toLowerCase(Locale.ROOT))) {
                filtered.add(cat);
            }
        }
        return filtered;
    }

    private String filterAnchorsBlockForManifest(String anchorsBlock, String manifestSlice) {
        if (anchorsBlock == null || anchorsBlock.isBlank() || manifestSlice == null || manifestSlice.isBlank()) {
            return "";
        }
        Set<String> filesInSlice = new HashSet<>();
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : manifestSlice.split("\\r?\\n")) {
            Matcher m = filePat.matcher(line.trim());
            if (m.find()) {
                filesInSlice.add(ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT));
            }
        }
        if (filesInSlice.isEmpty()) return "";

        StringBuilder out = new StringBuilder();
        boolean includeCurrent = false;
        Pattern secHeaderPat = Pattern.compile("^\\[([^:]+)::");
        for (String line : anchorsBlock.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("=== AVAILABLE SECTION ANCHORS")) continue;
            Matcher sm = secHeaderPat.matcher(trimmed);
            if (sm.find()) {
                String f = ensureCsExtension(sm.group(1).trim()).toLowerCase(Locale.ROOT);
                includeCurrent = filesInSlice.contains(f);
            }
            if (includeCurrent) {
                out.append(line).append("\n");
            }
        }
        if (out.isEmpty()) return "";
        return "=== AVAILABLE SECTION ANCHORS FOR OVERSIZED RELEVANT ITEMS ===\n" + out.toString().trim();
    }

    // =========================================================================
    // PLAN GENERATION (THINK) + SURGICAL REPAIR MODE + CONTEXT SPLIT RECOVERY
    // =========================================================================

    private SharedContract buildSharedContractWithRecovery(
            String fullUnderstanding,
            String relevantItemsManifest,
            List<OversizedAnchorCatalog> oversizedCatalogs,
            String focusText,
            boolean isGuidedFocus,
            String oversizedSectionAnchors,
            SharedContract currentProposal,
            String latestGuidance,
            String structuralFeedback,
            int depth) {
        try {
            return buildSharedContract(
                    fullUnderstanding, relevantItemsManifest, oversizedCatalogs,
                    focusText, isGuidedFocus, oversizedSectionAnchors,
                    currentProposal, latestGuidance, structuralFeedback);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()
                    || relevantItemsManifest == null
                    || !relevantItemsManifest.contains("\n")) {
                throw cle;
            }
            List<String> halves = splitManifestByFileOrHalf(relevantItemsManifest);
            if (halves.size() < 2) {
                throw cle;
            }
            System.out.printf("  [Stage 3 Split Recovery] Manifest exceeded context budget. Planning in 2 halves (depth %d)...%n",
                    depth + 1);
            String leftAnchors = filterAnchorsBlockForManifest(oversizedSectionAnchors, halves.get(0));
            String rightAnchors = filterAnchorsBlockForManifest(oversizedSectionAnchors, halves.get(1));
            List<OversizedAnchorCatalog> leftCatalogs = filterCatalogsForManifest(oversizedCatalogs, halves.get(0));
            List<OversizedAnchorCatalog> rightCatalogs = filterCatalogsForManifest(oversizedCatalogs, halves.get(1));

            SharedContract left = buildSharedContractWithRecovery(
                    fullUnderstanding, halves.get(0), leftCatalogs, focusText, isGuidedFocus, leftAnchors,
                    currentProposal, latestGuidance, structuralFeedback, depth + 1);
            SharedContract right = buildSharedContractWithRecovery(
                    fullUnderstanding, halves.get(1), rightCatalogs, focusText, isGuidedFocus, rightAnchors,
                    currentProposal, latestGuidance, structuralFeedback, depth + 1);
            return mergeSharedContracts(left, right);
        }
    }

    private SharedContract buildSharedContract(
            String fullUnderstanding,
            String relevantItemsManifest,
            List<OversizedAnchorCatalog> oversizedCatalogs,
            String focusText,
            boolean isGuidedFocus,
            String oversizedSectionAnchors,
            SharedContract currentProposal,
            String latestGuidance,
            String structuralFeedback) {

        boolean isStructuralRepair = structuralFeedback != null && !structuralFeedback.isBlank()
                && currentProposal != null && !currentProposal.tasks().isEmpty();
        boolean isGuidedRevision = !isStructuralRepair
                && currentProposal != null
                && !currentProposal.tasks().isEmpty()
                && latestGuidance != null
                && !latestGuidance.isBlank();

        String sysPrompt;
        if (isStructuralRepair) {
            sysPrompt = """
                Repair ONLY the objective structural or chronological issues listed under STRUCTURAL FIXES REQUIRED in DRAFT PLAN TO REPAIR.
                Rules:
                - PRESERVE all valid tasks, EXACT_NAMES, and CONTRACT_SUMMARY constraints from DRAFT PLAN TO REPAIR. Do NOT abandon valid features or rewrite working tasks into deletion/removal stubs.
                - CHRONOLOGICAL ORDER: Every step that creates a file, declares a field/type, or defines a method/handler MUST appear BEFORE any step that references, wires, or calls it (even across files). Physically reorder tasks and renumber 1..N when fixing ordering issues.
                - Workspace files are completely UNMODIFIED before Step 1. TASKS must remain a complete, self-contained plan of every code change required.
                - Class field declarations MUST target existing `VARIABLE` fields outside methods (NEVER inside `InitializeComponent` or any method body).
                - If a step put a NEW symbol (like a `_Clone` field or new method) in TARGET, KEEP the step — change ACTION to `INSERT_AFTER` and set TARGET to an EXISTING symbol from RELEVANT ITEMS.
                - Only when STRUCTURAL FIXES REQUIRED explicitly says to DELETE a specific step, OMIT that step's line completely from TASKS (NEVER leave a placeholder line saying "(Step deleted)" or "Remove abandoned...").
                - Name every identifier explicitly (no wildcards like `_*_Clone`, no `etc.` or `...`).
                - Output TASKS FIRST (renumbered 1..N), then CONTRACT_SUMMARY containing ONLY global invariants/constraints (not a separate task checklist). No C# code, no Markdown bold/headings.
                Output strictly in this plain-text format:
                THOUGHT: <concise list of the exact structural/chronological repairs made>
                EXACT_NAMES: <comma-separated exact identifier names, or NONE>
                TASKS:
                1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear positive edit description>
                CONTRACT_SUMMARY: <short global constraints/invariants only — NOT pre-executed work>
                """;
        } else if (isGuidedRevision) {
            sysPrompt = """
                Revise LAST RETURNED PLAN by applying LATEST USER GUIDANCE cleanly across all affected steps in ONE pass.
                Rules:
                - GUIDANCE PRIORITY: LATEST USER GUIDANCE overrides any conflicting statement in LAST RETURNED PLAN (including CONTRACT_SUMMARY, EXACT_NAMES, and TASKS) and any soft planning rule. Follow LATEST USER GUIDANCE directly without compromising with an overridden constraint.
                - ZERO CHANGES EXIST ON DISK BEFORE STEP 1: Nothing in LAST RETURNED PLAN or CONTRACT_SUMMARY has been executed yet. TASKS MUST contain EVERY step required to achieve the complete final state starting from the unmodified files on disk.
                - VERBATIM KEEP FOR UNTOUCHED STEPS: In THOUGHT, audit EVERY step from LAST RETURNED PLAN (`Step 1: KEEP (copy verbatim) | Step 6: SPLIT | ...`). For any step NOT affected by LATEST USER GUIDANCE, copy its exact `ACTION | FILE | TYPE | TARGET | ANCHOR | DEPS | GOAL` verbatim without changing its target or anchor.
                - RESPONSIBILITY-SPLIT RULE: When LATEST USER GUIDANCE asks to separate concern A from concern B (e.g., bulk instantiation vs. per-window properties and events), partition the clauses cleanly:
                  1) Remove ALL concern-B clauses (properties, Location, events) from the concern-A (bulk instantiation) step so there is ZERO overlap/duplication.
                  2) Carry EVERY detail from the old steps (including Location offset, Size, BackColor, event wiring, etc.) into the concern-B steps so ZERO details are dropped.
                - CLEAN OMISSION: When LATEST USER GUIDANCE removes or replaces a step/feature, OMIT those step lines completely from TASKS (never emit "(Step deleted)" or "Remove ...", never write negative phrasing like "do not include X").
                - CHRONOLOGICAL ORDER & EXPLICIT REORDERING: Keep producer/declaration steps before consumer/wiring steps (even across files); when guidance asks to move a step, physically move that task and renumber 1..N.
                - FIELD-VS-METHOD PLACEMENT: Class field declarations ALWAYS target existing `VARIABLE` fields outside methods, NEVER `SECTION: InitializeComponent` or any method body.
                - TARGET must ALWAYS be an EXISTING C# symbol on disk from RELEVANT ITEMS (never put a brand-new symbol name in TARGET):
                  * To add new fields or methods: use `ACTION: INSERT_AFTER` or `INSERT_BEFORE` on an existing `VARIABLE` or `FUNCTION` (`ANCHOR: NONE` or its field line).
                  * To insert inside a large method: use `ACTION: INSERT_BEFORE` or `INSERT_AFTER` with `TYPE: SECTION | TARGET: InitializeComponent | ANCHOR: <verbatim line from AVAILABLE SECTION ANCHORS>`.
                - Output TASKS FIRST, then CONTRACT_SUMMARY containing ONLY global invariants/constraints reflecting LATEST USER GUIDANCE — NEVER treat CONTRACT_SUMMARY as work that already happened before Step 1.
                - Name every identifier explicitly (no wildcards like `_*_Clone`, no `etc.` or `...`). Exact full .cs filenames, no C# code, no Markdown bold/headings.
                Output strictly in this plain-text format:
                THOUGHT: <per-step audit (1..N: KEEP verbatim / MODIFY / SPLIT / OMIT) and exact clause partitioning>
                EXACT_NAMES: <comma-separated exact identifier names, or NONE>
                TASKS:
                1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear positive edit description>
                CONTRACT_SUMMARY: <short global constraints/invariants only — NOT pre-executed work>
                """;
        } else {
            sysPrompt = """
                Create a complete, self-contained, chronologically ordered task list and global constraints contract using ONLY APPROVED UNDERSTANDING and RELEVANT ITEMS.
                Rules:
                - ZERO CHANGES EXIST ON DISK BEFORE STEP 1: Nothing in APPROVED UNDERSTANDING or CONTRACT_SUMMARY has happened yet. TASKS MUST include EVERY step necessary to satisfy ALL requirements from scratch. Never assume anything in CONTRACT_SUMMARY is already done.
                - Stay scoped to RELEVANT ITEMS (do not invent tasks for unrelated methods not in RELEVANT ITEMS).
                - STRICT CHRONOLOGICAL IMPLEMENTATION ORDER: Every producer/declaration step (creating a file, declaring a field/type, defining a method/event handler) MUST come BEFORE every consumer/caller/wiring step that references it (even if that interleaves files, e.g., declaring fields in Form1.Designer.cs and defining Paint handlers in Form1.cs BEFORE wiring them in InitializeComponent).
                - Exact full .cs filenames (e.g., Form1.Designer.cs vs Form1.cs). Never target .summary files.
                - FIELD-VS-METHOD PLACEMENT: Class field declarations ALWAYS target existing `VARIABLE` fields outside methods, NEVER `SECTION: InitializeComponent` or any method body.
                - TARGET must ALWAYS be an EXISTING C# symbol on disk from RELEVANT ITEMS (never put a brand-new symbol name in TARGET):
                  * To add new fields: use `ACTION: INSERT_AFTER | TYPE: VARIABLE | TARGET: <existingFieldName> | ANCHOR: NONE`.
                  * To add new methods: use `ACTION: INSERT_AFTER | TYPE: FUNCTION | TARGET: <existingMethodName> | ANCHOR: NONE` (never `MODIFY` on an entire class).
                  * To insert inside a large method (e.g., InitializeComponent): use `ACTION: INSERT_BEFORE` or `INSERT_AFTER` with `TYPE: SECTION | TARGET: InitializeComponent | ANCHOR: <verbatim line from AVAILABLE SECTION ANCHORS>`.
                  * To edit an existing method: use `ACTION: MODIFY | TYPE: FUNCTION | TARGET: <existingMethodName> | ANCHOR: NONE`.
                - Combine multiple edits targeting the same file and same line/anchor into ONE single step (never repeat the same anchor across two steps).
                - List every new or renamed identifier explicitly in EXACT_NAMES (no wildcards like `_*_Clone`, no `etc.` or `...`).
                - Output TASKS FIRST, then write CONTRACT_SUMMARY with ONLY global invariants/constraints (e.g., "original controls stay unmodified; unique _Clone suffix") — NEVER put required work only in CONTRACT_SUMMARY without a step in TASKS.
                - No C# code, no Markdown bold/headings.
                Examples:
                1. ACTION: INSERT_AFTER | FILE: Form1.Designer.cs | TYPE: VARIABLE | TARGET: _trendingStateSurenessWindow | ANCHOR: NONE | DEPS: NONE | GOAL: Declare the 5 cloned PictureBox fields using EXACT_NAMES.
                2. ACTION: INSERT_AFTER | FILE: Form1.cs | TYPE: FUNCTION | TARGET: _trendingStateSurenessWindow_Paint | ANCHOR: NONE | DEPS: Form1.Designer.cs::_tradeBarViewWindow_Clone | GOAL: Add the cloned paint handler methods using EXACT_NAMES.
                3. ACTION: INSERT_BEFORE | FILE: Form1.Designer.cs | TYPE: SECTION | TARGET: InitializeComponent | ANCHOR: LINE 684 :: this.ResumeLayout(false); | DEPS: Form1.cs::_tradeBarViewWindow_Clone_Paint | GOAL: Instantiate, position, configure, wire handlers, and add the 5 cloned PictureBoxes.
                Output strictly in this plain-text format:
                THOUGHT: <concise architectural plan and dependency order>
                EXACT_NAMES: <comma-separated exact identifier names, or NONE>
                TASKS:
                1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear explicit edit description>
                CONTRACT_SUMMARY: <short global constraints/invariants only — NOT pre-executed work>
                """;
        }

        StringBuilder baseUserPrompt = new StringBuilder();
        if (isStructuralRepair) {
            baseUserPrompt.append("=== STRUCTURAL FIXES REQUIRED (FIX ONLY THESE — KEEP ALL OTHER TASKS INTACT) ===\n")
                    .append(structuralFeedback).append("\n\n");
            baseUserPrompt.append("=== DRAFT PLAN TO REPAIR ===\n")
                    .append(formatPlanForPrompt(currentProposal)).append("\n\n");
            if (latestGuidance != null && !latestGuidance.isBlank()) {
                baseUserPrompt.append("=== CONTEXT: USER GUIDANCE ALREADY APPLIED TO THIS DRAFT (FOLLOW GUIDANCE OVER PRIOR RULES) ===\n")
                        .append(latestGuidance).append("\n\n");
            }
            baseUserPrompt.append("=== RELEVANT ITEMS (EXISTING SYMBOLS ON DISK) ===\n")
                    .append(relevantItemsManifest.isBlank() ? "(None)" : relevantItemsManifest).append("\n\n");
        } else if (isGuidedRevision) {
            baseUserPrompt.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES CONFLICTING PRIOR PLAN DETAILS & SOFT RULES) ===\n")
                    .append(latestGuidance).append("\n\n");
            baseUserPrompt.append("=== LAST RETURNED PLAN (UNAPPLIED DRAFT — COPY UNTOUCHED STEPS VERBATIM) ===\n")
                    .append(formatPlanForPrompt(currentProposal)).append("\n\n");
            baseUserPrompt.append("=== RELEVANT ITEMS (EXISTING SYMBOLS ON DISK — READ-ONLY CONTEXT) ===\n")
                    .append(relevantItemsManifest.isBlank() ? "(None)" : relevantItemsManifest).append("\n\n");
        } else {
            baseUserPrompt.append("=== APPROVED UNDERSTANDING ===\n").append(fullUnderstanding).append("\n\n");
            baseUserPrompt.append("=== RELEVANT ITEMS (EXISTING SYMBOLS ON DISK) ===\n")
                    .append(relevantItemsManifest.isBlank() ? "(None)" : relevantItemsManifest).append("\n\n");
            if (currentProposal != null && !currentProposal.tasks().isEmpty()) {
                baseUserPrompt.append("=== PREVIOUS DRAFT PLAN ===\n")
                        .append(formatPlanForPrompt(currentProposal)).append("\n\n");
            }
        }

        if (oversizedSectionAnchors != null && !oversizedSectionAnchors.isBlank()) {
            String anchorsToInclude = oversizedSectionAnchors;
            if (llamaClient.wouldExceedContextBudget(sysPrompt, baseUserPrompt + anchorsToInclude + "\n\n")) {
                int reserveTokens = Math.min(2048, Math.max(512, llamaClient.getContextBudgetTokens() / 4));
                int remainingTokens = llamaClient.getContextBudgetTokens()
                        - llamaClient.estimateTokens(sysPrompt)
                        - llamaClient.estimateTokens(baseUserPrompt.toString())
                        - reserveTokens;
                int availableAnchorChars = (int) Math.floor(remainingTokens * 2.8);

                if (availableAnchorChars >= 400 && oversizedCatalogs != null && !oversizedCatalogs.isEmpty()) {
                    int tightenedBudget = Math.max(400, Math.min(activeMaxSectionAnchorChunkChars / 2, availableAnchorChars));
                    System.out.printf("  [Stage 3 Anchor Budget] Section anchors exceeded prompt budget; tightening anchor budget to %d chars...%n",
                            tightenedBudget);
                    anchorsToInclude = resolveOversizedSectionAnchors(
                            oversizedCatalogs, focusText, isGuidedFocus, tightenedBudget);
                }

                if (anchorsToInclude != null && !anchorsToInclude.isBlank()
                        && llamaClient.wouldExceedContextBudget(sysPrompt, baseUserPrompt + anchorsToInclude + "\n\n")) {
                    throw new LlamaClient.ContextLimitExceededException(
                            "Stage 3 prompt with section anchors exceeds context budget.");
                }
            }
            if (anchorsToInclude != null && !anchorsToInclude.isBlank()) {
                baseUserPrompt.append(anchorsToInclude).append("\n\n");
            }
        }

        String exactNames = "";
        String summary = "";
        List<PlannedTask> tasks = Collections.emptyList();
        int maxAttempts = 2;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String userPrompt = (attempt == 1)
                    ? baseUserPrompt.toString().trim()
                    : baseUserPrompt + "=== FORMATTING ERROR ===\n"
                      + "Your previous response did not contain any parseable task lines under TASKS:. "
                      + "Output plain text ONLY with at least one line matching:\n"
                      + "1. ACTION: MODIFY | FILE: Example.cs | TYPE: FUNCTION | TARGET: MethodName | ANCHOR: NONE | DEPS: NONE | GOAL: What to change";

            String response = llamaClient.chatCompletion(sysPrompt, userPrompt);

            String normalized = stripMarkdownLabels(response);
            exactNames = extractField(normalized, "EXACT_NAMES:");
            summary = extractSectionBounded(normalized, "CONTRACT_SUMMARY:", List.of("TASKS:", "EXACT_NAMES:"));
            String rawTasks = extractSectionBounded(normalized, "TASKS:", List.of("CONTRACT_SUMMARY:"));

            tasks = parsePlannedTasks(rawTasks.isBlank() ? normalized : rawTasks, 1);
            if (!tasks.isEmpty()) {
                break;
            }
            System.out.println("  [Stage 3] Attempt " + attempt + " yielded 0 parseable tasks.");
            if (attempt >= maxAttempts) {
                int extra = interaction.awaitLimitIncreaseGate("Stage 3 Plan Parsing Attempts", maxAttempts);
                if (extra > 0) {
                    maxAttempts += extra;
                }
            }
        }

        return new SharedContract(exactNames.isBlank() ? "NONE" : exactNames, summary, tasks);
    }

    private String extractSectionBounded(String text, String header, List<String> stopHeaders) {
        String block = extractBlockAfter(text, header);
        if (block.isBlank()) return "";
        int cut = block.length();
        for (String stop : stopHeaders) {
            int idx = block.indexOf(stop);
            if (idx != -1 && idx < cut) {
                cut = idx;
            }
        }
        return block.substring(0, cut).trim();
    }

    // =========================================================================
    // LOOP-SAFE DETERMINISTIC DRY-RUN, PINNING & CHRONOLOGICAL VALIDATION (0 LLM)
    // =========================================================================

    private DeterministicCheckResult runDeterministicChecksAndPin(
            SharedContract candidate,
            SharedContract baselineProposal,
            String latestGuidance,
            String relevantItemsManifest) {
        List<String> hardErrors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<Integer, String> resolvedLabels = new LinkedHashMap<>();

        if (candidate == null || candidate.tasks().isEmpty()) {
            hardErrors.add("- Plan contains 0 executable tasks.");
            return new DeterministicCheckResult(candidate, resolvedLabels, hardErrors, warnings);
        }

        boolean isGuidedTurn = baselineProposal != null && latestGuidance != null && !latestGuidance.isBlank();

        if (ABBREVIATION_PATTERN.matcher(candidate.exactNames()).find()) {
            hardErrors.add("- EXACT_NAMES contains shorthand/wildcard ('etc.', '...', or '*'). List every identifier explicitly.");
        }

        Map<String, Map<String, Integer>> manifestVarLinesByFile = extractManifestVariableLines(relevantItemsManifest);
        Set<String> baselineSymbols = collectProposedSymbols(baselineProposal);
        Set<String> candidateExactNamesLower = new HashSet<>();
        for (String sym : parseExactNameTokens(candidate.exactNames())) {
            candidateExactNamesLower.add(sym.toLowerCase(Locale.ROOT));
        }
        Map<Path, String> fileTextCache = new HashMap<>();
        Map<Path, CsStructuralParser.ParsedFile> parsedFileCache = new HashMap<>();

        Set<String> plannedCreatedFiles = new HashSet<>();
        Map<String, Integer> createdFileStepIndex = new HashMap<>();
        for (PlannedTask t : candidate.tasks()) {
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                createdFileStepIndex.putIfAbsent(t.file().toLowerCase(Locale.ROOT), t.stepNumber());
            }
        }

        List<PlannedTask> pinnedTasks = new ArrayList<>(candidate.tasks().size());
        List<ResolvedStepLocation> validResolvedLocations = new ArrayList<>();
        Map<String, List<Integer>> oversizedClassModifyStepsByFile = new LinkedHashMap<>();
        Map<String, List<Integer>> fieldInMethodStepsByFile = new LinkedHashMap<>();
        List<Integer> insertionModifyWarnSteps = new ArrayList<>();
        int maxSlice = limits.getMaxInspectChunkLines();

        for (PlannedTask origTask : candidate.tasks()) {
            PlannedTask t = origTask;
            String fileLower = t.file().toLowerCase(Locale.ROOT);

            if (!"SECTION".equalsIgnoreCase(t.targetType())
                    && t.anchor() != null && !t.anchor().isBlank()
                    && normalizeBareName(t.anchor()).equalsIgnoreCase(normalizeBareName(t.targetName()))) {
                t = new PlannedTask(t.stepNumber(), t.suggestedAction(), t.file(), t.targetType(),
                        t.targetName(), "", t.dependencies(), t.goal());
            }

            if (isSummaryPath(t.file())) {
                hardErrors.add("- Step " + t.stepNumber() + " targets forbidden summary path: " + t.file());
            }
            if (t.goal().isBlank()) {
                hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + " :: " + t.targetName() + ") has an empty GOAL.");
            } else {
                if (ABBREVIATION_PATTERN.matcher(t.goal()).find()) {
                    hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + " :: " + t.targetName()
                            + ") GOAL contains abbreviation or wildcard ('etc.', '...', or '*'). Name every symbol explicitly.");
                }
                if (VAGUE_AUDIT_GOAL_PATTERN.matcher(t.goal()).find()) {
                    hardErrors.add("- Step " + t.stepNumber() + " uses an open-ended audit goal; replace with explicit tasks targeting specific methods from RELEVANT ITEMS.");
                }
            }

            Path filePath = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
            boolean existsOnDisk = Files.exists(filePath);
            boolean isSection = "SECTION".equalsIgnoreCase(t.targetType());

            if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                if (existsOnDisk) {
                    warnings.add("- Step " + t.stepNumber() + " uses CREATE_FILE on already-existing file: " + t.file());
                }
                plannedCreatedFiles.add(fileLower);
                resolvedLabels.put(t.stepNumber(), "NEW FILE");
                pinnedTasks.add(t);
                continue;
            }

            if (!existsOnDisk) {
                Integer createStep = createdFileStepIndex.get(fileLower);
                if (createStep != null && createStep > t.stepNumber()) {
                    hardErrors.add(String.format(
                            "- Chronological order error: Step %d edits %s before Step %d creates it. Move Step %d before Step %d.",
                            t.stepNumber(), t.file(), createStep, createStep, t.stepNumber()));
                    resolvedLabels.put(t.stepNumber(), "CREATED LATER IN STEP " + createStep);
                } else if (!plannedCreatedFiles.contains(fileLower)) {
                    warnings.add("- Step " + t.stepNumber() + " targets non-existent file (not created earlier): " + t.file());
                    resolvedLabels.put(t.stepNumber(), "FILE NOT FOUND");
                } else {
                    resolvedLabels.put(t.stepNumber(), "CREATED BY EARLIER STEP");
                }
                pinnedTasks.add(t);
                continue;
            }

            String fileText = fileTextCache.computeIfAbsent(filePath, p -> {
                try {
                    return Files.readString(p);
                } catch (IOException e) {
                    return "";
                }
            });
            checkPhantomRemovalError(t, fileText, baselineSymbols, hardErrors);

            if (!isSection
                    && t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                    && isBareBraceAnchor(t.anchor())) {
                Optional<DiffAndPatchManager.LiveLineSpan> symCheck =
                        DiffAndPatchManager.resolveLiveSymbolSpan(filePath, t.targetType(), t.targetName(), t.goal());
                if (symCheck.isPresent() && (symCheck.get().endLine() - symCheck.get().startLine() + 1) <= maxSlice) {
                    t = new PlannedTask(t.stepNumber(), t.suggestedAction(), t.file(), t.targetType(),
                            t.targetName(), "", t.dependencies(), t.goal());
                }
            }

            boolean hasAnchor = t.anchor() != null && !t.anchor().isBlank();

            if (isSection && !hasAnchor) {
                hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") has TYPE: SECTION with ANCHOR: NONE. "
                        + "Provide a verified anchor (`LINE <n> :: <code line>`, `#region ...`, or `using`)."
                        + formatValidSymbolsHint(filePath, relevantItemsManifest));
                resolvedLabels.put(t.stepNumber(), "UNRESOLVED: SECTION MISSING ANCHOR");
                pinnedTasks.add(t);
                continue;
            }

            if (hasAnchor && isCommentOnlyAnchor(t.anchor())) {
                hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") anchors on a comment line ('" + t.anchor()
                        + "'). Anchor on an executable C# statement (e.g., the final property/event line of a control block or this.ResumeLayout(false);) or #region instead.");
                resolvedLabels.put(t.stepNumber(), "INVALID COMMENT ANCHOR");
                pinnedTasks.add(t);
                continue;
            }

            if (hasAnchor && isBareBraceAnchor(t.anchor())) {
                hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") uses a bare brace anchor ('" + t.anchor()
                        + "'). Anchor on a concrete code statement instead (or set ANCHOR: NONE for a normal-sized function).");
                resolvedLabels.put(t.stepNumber(), "INVALID BARE-BRACE ANCHOR");
                pinnedTasks.add(t);
                continue;
            }

            DiffAndPatchManager.LiveLineSpan resolvedSpanForChecks = null;

            if (hasAnchor) {
                Optional<DiffAndPatchManager.AnchorResolution> anchorRes =
                        DiffAndPatchManager.resolveStaticSectionAnchorDetailed(
                                filePath, t.targetType(), t.targetName(), t.anchor(), t.suggestedAction(), t.goal());
                if (anchorRes.isEmpty()) {
                    hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") ANCHOR '" + t.anchor()
                            + "' could not be resolved on disk. Use an exact line from AVAILABLE SECTION ANCHORS."
                            + formatValidSymbolsHint(filePath, relevantItemsManifest));
                    resolvedLabels.put(t.stepNumber(), "UNRESOLVED ANCHOR");
                    pinnedTasks.add(t);
                    continue;
                }

                DiffAndPatchManager.AnchorResolution res = anchorRes.get();
                if (res.ambiguous()) {
                    hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") ANCHOR '" + t.anchor()
                            + "' is ambiguous (" + res.detail() + "). Prefix with `LINE <n> :: ...` or set TARGET to the enclosing method.");
                    resolvedLabels.put(t.stepNumber(), "AMBIGUOUS: " + formatSpanLabel(res.span()));
                    pinnedTasks.add(t);
                    continue;
                }

                String pinnedAnchor = res.pinnedAnchorText();
                if (isBareBraceAnchor(pinnedAnchor)) {
                    hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") anchor resolved to a bare brace ('"
                            + pinnedAnchor + "'). Anchor on a concrete code statement instead.");
                    resolvedLabels.put(t.stepNumber(), "INVALID BARE-BRACE ANCHOR");
                    pinnedTasks.add(t);
                    continue;
                }

                if (isCommentOnlyAnchor(pinnedAnchor)) {
                    hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") anchor resolved to a comment line ('"
                            + pinnedAnchor + "'). Anchor on an executable C# statement or #region instead.");
                    resolvedLabels.put(t.stepNumber(), "INVALID COMMENT ANCHOR");
                    pinnedTasks.add(t);
                    continue;
                }

                if (pinnedAnchor != null && !pinnedAnchor.isBlank() && !pinnedAnchor.equals(t.anchor())) {
                    t = new PlannedTask(t.stepNumber(), t.suggestedAction(), t.file(), t.targetType(),
                            t.targetName(), pinnedAnchor, t.dependencies(), t.goal());
                }
                resolvedSpanForChecks = res.span();
                resolvedLabels.put(t.stepNumber(), "Resolved Anchor: " + formatSpanLabel(resolvedSpanForChecks));
                validResolvedLocations.add(new ResolvedStepLocation(
                        t.stepNumber(), t.file(), fileLower, t.suggestedAction(),
                        resolvedSpanForChecks.startLine(), resolvedSpanForChecks.endLine(),
                        resolvedSpanForChecks.startLine() == resolvedSpanForChecks.endLine()));
            } else {
                Optional<DiffAndPatchManager.LiveLineSpan> symSpan =
                        DiffAndPatchManager.resolveLiveSymbolSpan(filePath, t.targetType(), t.targetName(), t.goal());
                if (symSpan.isEmpty()) {
                    String bareTarget = normalizeBareName(t.targetName()).toLowerCase(Locale.ROOT);
                    if (candidateExactNamesLower.contains(bareTarget)) {
                        hardErrors.add(String.format(
                                "- Step %d put NEW symbol '%s' in TARGET. KEEP this step — change ACTION to INSERT_AFTER and set TARGET to an EXISTING symbol in %s%s.",
                                t.stepNumber(), t.targetName(), t.file(), formatValidSymbolsHint(filePath, relevantItemsManifest)));
                    } else {
                        hardErrors.add("- Step " + t.stepNumber() + " (" + t.file() + ") TARGET '" + t.targetName()
                                + "' does not match an existing symbol in " + t.file()
                                + ". Use INSERT_AFTER on an exact existing field/method"
                                + formatValidSymbolsHint(filePath, relevantItemsManifest) + ".");
                    }
                    resolvedLabels.put(t.stepNumber(), "UNRESOLVED TARGET");
                    pinnedTasks.add(t);
                    continue;
                }

                resolvedSpanForChecks = symSpan.get();
                int spanLen = resolvedSpanForChecks.endLine() - resolvedSpanForChecks.startLine() + 1;
                boolean isOversizedClassModify = t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                        && ("CLASS".equalsIgnoreCase(t.targetType()) || "STRUCT".equalsIgnoreCase(t.targetType()))
                        && spanLen > maxSlice;
                if (isOversizedClassModify) {
                    oversizedClassModifyStepsByFile.computeIfAbsent(t.file(), k -> new ArrayList<>()).add(t.stepNumber());
                    resolvedLabels.put(t.stepNumber(), "OVERSIZED CLASS MODIFY: " + formatSpanLabel(resolvedSpanForChecks));
                } else {
                    resolvedLabels.put(t.stepNumber(), "Resolved: " + formatSpanLabel(resolvedSpanForChecks));
                    validResolvedLocations.add(new ResolvedStepLocation(
                            t.stepNumber(), t.file(), fileLower, t.suggestedAction(),
                            resolvedSpanForChecks.startLine(), resolvedSpanForChecks.endLine(),
                            resolvedSpanForChecks.startLine() == resolvedSpanForChecks.endLine()));
                    if (t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                            && INSERTION_INTENT_GOAL_PATTERN.matcher(t.goal().trim()).find()) {
                        insertionModifyWarnSteps.add(t.stepNumber());
                    }
                }
            }

            // Objective C# impossibility: class field declaration placed inside a method body (e.g., InitializeComponent)
            boolean isFieldTargetOrGoal = "VARIABLE".equalsIgnoreCase(t.targetType())
                    || "FIELD".equalsIgnoreCase(t.targetType())
                    || FIELD_DECLARATION_GOAL_PATTERN.matcher(t.goal()).find();
            if (resolvedSpanForChecks != null && isFieldTargetOrGoal) {
                String enclosingMethod = findEnclosingMethodName(filePath, resolvedSpanForChecks.startLine(), parsedFileCache);
                if (enclosingMethod != null) {
                    fieldInMethodStepsByFile.computeIfAbsent(t.file() + "::" + enclosingMethod, k -> new ArrayList<>())
                            .add(t.stepNumber());
                }
            }

            checkScatteredVariablesWarning(t, manifestVarLinesByFile.get(fileLower), warnings);
            pinnedTasks.add(t);
        }

        // Grouped hard error for class field declarations placed inside a method body
        for (var entry : fieldInMethodStepsByFile.entrySet()) {
            String[] parts = entry.getKey().split("::", 2);
            String file = parts[0];
            String methodName = parts[1];
            Path filePath = workspaceDir.resolve(file).toAbsolutePath().normalize();
            hardErrors.add(String.format(
                    "- Steps %s declare class field(s) inside method '%s' in %s (invalid C#). "
                            + "Target existing VARIABLE field(s) outside the method instead%s.",
                    entry.getValue(), methodName, file, formatValidVariablesHint(filePath, relevantItemsManifest)));
        }

        for (var entry : oversizedClassModifyStepsByFile.entrySet()) {
            String file = entry.getKey();
            List<Integer> steps = entry.getValue();
            Path filePath = workspaceDir.resolve(file).toAbsolutePath().normalize();
            hardErrors.add(String.format(
                    "- Steps %s use MODIFY on whole class in %s. Replace with INSERT_AFTER on an existing field or method%s (combine adjacent additions into one step if they go at the same location).",
                    steps, file, formatValidSymbolsHint(filePath, relevantItemsManifest)));
        }

        if (!insertionModifyWarnSteps.isEmpty()) {
            warnings.add("- Step(s) " + insertionModifyWarnSteps + " use ACTION: MODIFY for an insertion-style goal; prefer INSERT_AFTER or INSERT_BEFORE.");
        }

        // On non-guided turns, duplicate target locations are a hard error.
        // On guided turns, defer to guidance as a read-only [Quick Check Notes] conflict notice (never fights guidance).
        checkDuplicateTargetLocations(validResolvedLocations, isGuidedTurn, hardErrors, warnings);

        // Read-only guided warnings (never restore, never trigger auto-repair)
        if (isGuidedTurn) {
            checkUntouchedStepDriftWarnings(baselineProposal, pinnedTasks, warnings);
            checkSplitOverlapWarnings(latestGuidance, pinnedTasks, warnings);
        }

        String prunedExactNames = pruneUnusedExactNames(candidate.exactNames(), pinnedTasks);
        checkDroppedAndForbiddenSymbolCascade(baselineProposal, prunedExactNames, latestGuidance, pinnedTasks, hardErrors);
        checkChronologicalOrdering(prunedExactNames, pinnedTasks, fileTextCache, hardErrors);
        checkSummaryTaskCoverageWarnings(candidate.summary(), relevantItemsManifest, pinnedTasks, warnings);

        SharedContract pinnedContract = new SharedContract(prunedExactNames, candidate.summary(), pinnedTasks);
        return new DeterministicCheckResult(pinnedContract, resolvedLabels, hardErrors, warnings);
    }

    /**
     * Deterministic 0-LLM chronological verification: ensures every producer step (CREATE_FILE,
     * newly declared EXACT_NAMES symbol, or edited targetName) appears before every consumer step
     * referencing it in FILE, TARGET, ANCHOR, DEPS, or GOAL. Violations are emitted as hardErrors
     * so the single regression-guarded repair pass reorders tasks cleanly before Stage 4.
     */
    private void checkChronologicalOrdering(
            String exactNames,
            List<PlannedTask> tasks,
            Map<Path, String> fileTextCache,
            List<String> hardErrors) {
        if (tasks == null || tasks.size() < 2) {
            return;
        }

        Map<String, Integer> createdFileProducerStep = new HashMap<>();
        Map<String, Integer> modifiedTargetStep = new HashMap<>();

        for (PlannedTask t : tasks) {
            String fileLower = t.file().toLowerCase(Locale.ROOT);
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                createdFileProducerStep.putIfAbsent(fileLower, t.stepNumber());
            }
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                    || t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                String bareTarget = normalizeBareName(t.targetName()).toLowerCase(Locale.ROOT);
                if (!bareTarget.isEmpty()) {
                    modifiedTargetStep.putIfAbsent(fileLower + "::" + bareTarget, t.stepNumber());
                }
            }
        }

        // Identify brand-new symbols from EXACT_NAMES (not already present on disk in any referenced file)
        Map<String, Integer> newSymbolProducerStep = new LinkedHashMap<>();
        Map<String, String> lowerToDisplaySymbol = new HashMap<>();
        for (String sym : parseExactNameTokens(exactNames)) {
            if (sym.length() < 3) continue;
            Pattern symPat = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(sym) + "(?![A-Za-z0-9_])");
            boolean existsOnDisk = false;
            for (String text : fileTextCache.values()) {
                if (text != null && !text.isEmpty() && symPat.matcher(text).find()) {
                    existsOnDisk = true;
                    break;
                }
            }
            if (existsOnDisk) continue;

            int bestProducerStep = -1;
            int bestScore = 0;
            for (PlannedTask t : tasks) {
                int score = scoreSymbolProducerStep(t, sym, symPat);
                if (score > bestScore) {
                    bestScore = score;
                    bestProducerStep = t.stepNumber();
                }
            }
            if (bestProducerStep > 0) {
                String lower = sym.toLowerCase(Locale.ROOT);
                newSymbolProducerStep.put(lower, bestProducerStep);
                lowerToDisplaySymbol.put(lower, sym);
            }
        }

        Set<String> reportedOrderPairs = new HashSet<>();

        for (PlannedTask t : tasks) {
            // 1. Explicit DEPS chronological check
            for (String dep : t.dependencies()) {
                String depFile = t.file();
                String depSymRaw = dep;
                if (dep.contains("::")) {
                    String[] parts = dep.split("::", 2);
                    depFile = ensureCsExtension(parts[0].trim());
                    depSymRaw = parts[1].trim();
                } else if (dep.toLowerCase(Locale.ROOT).endsWith(".cs")) {
                    depFile = dep.trim();
                    depSymRaw = stripLastExtension(depFile);
                }
                String depFileLower = depFile.toLowerCase(Locale.ROOT);
                String depBareLower = normalizeBareName(depSymRaw).toLowerCase(Locale.ROOT);

                Integer producerStep = newSymbolProducerStep.get(depBareLower);
                if (producerStep == null) {
                    producerStep = modifiedTargetStep.get(depFileLower + "::" + depBareLower);
                }
                if (producerStep == null) {
                    producerStep = createdFileProducerStep.get(depFileLower);
                }

                if (producerStep != null && producerStep > t.stepNumber()) {
                    String pairKey = t.stepNumber() + "->" + producerStep + "::" + depBareLower;
                    if (reportedOrderPairs.add(pairKey)) {
                        hardErrors.add(String.format(
                                "- Chronological order error: Step %d depends on %s::%s, which is produced/modified later in Step %d. "
                                        + "Reorder tasks so Step %d executes before Step %d.",
                                t.stepNumber(), depFile, depSymRaw, producerStep, producerStep, t.stepNumber()));
                    }
                }
            }

            // 2. Implicit reference to a file created by a later CREATE_FILE step
            String taskSearchText = (t.targetName() == null ? "" : t.targetName()) + " "
                    + (t.anchor() == null ? "" : t.anchor()) + " "
                    + String.join(" ", t.dependencies()) + " "
                    + (t.goal() == null ? "" : t.goal());

            for (var entry : createdFileProducerStep.entrySet()) {
                String createdFileLower = entry.getKey();
                int createStep = entry.getValue();
                if (createStep <= t.stepNumber()) continue;
                String stem = stripLastExtension(createdFileLower);
                boolean mentionsFile = taskSearchText.toLowerCase(Locale.ROOT).contains(createdFileLower)
                        || (stem.length() >= 3
                            && Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(stem) + "(?![A-Za-z0-9_])")
                                    .matcher(taskSearchText).find());
                if (mentionsFile) {
                    String pairKey = t.stepNumber() + "->" + createStep + "::FILE::" + createdFileLower;
                    if (reportedOrderPairs.add(pairKey)) {
                        hardErrors.add(String.format(
                                "- Chronological order error: Step %d references '%s', which is not created until Step %d. "
                                        + "Move Step %d before Step %d.",
                                t.stepNumber(), createdFileLower, createStep, createStep, t.stepNumber()));
                    }
                }
            }

            // 3. Implicit reference to a brand-new EXACT_NAMES symbol produced by a later step
            for (var entry : newSymbolProducerStep.entrySet()) {
                String symLower = entry.getKey();
                int producerStep = entry.getValue();
                if (producerStep <= t.stepNumber()) continue;
                String symDisplay = lowerToDisplaySymbol.getOrDefault(symLower, symLower);
                Pattern symPat = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(symDisplay) + "(?![A-Za-z0-9_])");
                if (symPat.matcher(taskSearchText).find()) {
                    String pairKey = t.stepNumber() + "->" + producerStep + "::" + symLower;
                    if (reportedOrderPairs.add(pairKey)) {
                        hardErrors.add(String.format(
                                "- Chronological order error: Step %d references new symbol '%s', which is declared/defined later in Step %d. "
                                        + "Reorder tasks chronologically so Step %d executes before Step %d.",
                                t.stepNumber(), symDisplay, producerStep, producerStep, t.stepNumber()));
                    }
                }
            }
        }
    }

    private int scoreSymbolProducerStep(PlannedTask t, String sym, Pattern symPat) {
        String goal = t.goal() == null ? "" : t.goal();
        boolean inGoal = symPat.matcher(goal).find();
        boolean inTarget = t.targetName() != null && normalizeBareName(t.targetName()).equalsIgnoreCase(sym);
        if (!inGoal && !inTarget) {
            return 0;
        }
        // If this step lists the symbol in DEPS, it is consuming it rather than producing it
        for (String dep : t.dependencies()) {
            if (symPat.matcher(dep).find()) {
                return 0;
            }
        }

        String typeUpper = t.targetType() == null ? "" : t.targetType().trim().toUpperCase(Locale.ROOT);
        DiffAndPatchManager.ActionType action = t.suggestedAction();

        if (action == DiffAndPatchManager.ActionType.CREATE_FILE) {
            String stem = stripLastExtension(t.file());
            if (stem.equalsIgnoreCase(sym) || inTarget) {
                return 100;
            }
            if (inGoal) {
                return 70;
            }
        }

        if ("VARIABLE".equals(typeUpper) || "FIELD".equals(typeUpper)
                || (action != DiffAndPatchManager.ActionType.MODIFY && FIELD_DECLARATION_GOAL_PATTERN.matcher(goal).find())) {
            return 85;
        }

        if (("CLASS".equals(typeUpper) || "STRUCT".equals(typeUpper) || "ENUM".equals(typeUpper)
                || "INTERFACE".equals(typeUpper) || "RECORD".equals(typeUpper))
                && action != DiffAndPatchManager.ActionType.MODIFY
                && PRODUCER_TYPE_GOAL_PATTERN.matcher(goal).find()) {
            return 75;
        }

        if ("FUNCTION".equals(typeUpper)
                && (action == DiffAndPatchManager.ActionType.INSERT_AFTER
                    || action == DiffAndPatchManager.ActionType.INSERT_BEFORE)
                && PRODUCER_FUNCTION_GOAL_PATTERN.matcher(goal).find()) {
            return 60;
        }

        return 0;
    }

    private String findEnclosingMethodName(
            Path csFile,
            int lineNumber,
            Map<Path, CsStructuralParser.ParsedFile> cache) {
        if (csFile == null || !Files.exists(csFile) || lineNumber < 1) return null;
        CsStructuralParser.ParsedFile parsed = cache.computeIfAbsent(csFile, p -> {
            try {
                return CsStructuralParser.parse(p);
            } catch (Exception e) {
                return null;
            }
        });
        if (parsed == null) return null;
        for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
            String found = findEnclosingMethodInClass(cls, lineNumber);
            if (found != null) return found;
        }
        return null;
    }

    private String findEnclosingMethodInClass(CsStructuralParser.ParsedClass cls, int lineNumber) {
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            if (lineNumber >= fn.startLine() && lineNumber <= fn.endLine()) {
                return normalizeBareName(fn.name());
            }
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            String found = findEnclosingMethodInClass(nested, lineNumber);
            if (found != null) return found;
        }
        return null;
    }

    private void checkUntouchedStepDriftWarnings(
            SharedContract baselineProposal,
            List<PlannedTask> pinnedTasks,
            List<String> warnings) {
        if (baselineProposal == null || baselineProposal.tasks().isEmpty() || pinnedTasks.isEmpty()) {
            return;
        }
        Map<String, List<PlannedTask>> baseByNormGoal = new HashMap<>();
        for (PlannedTask bt : baselineProposal.tasks()) {
            String key = normalizeGoalForDriftCheck(bt.goal());
            if (!key.isEmpty()) {
                baseByNormGoal.computeIfAbsent(key, k -> new ArrayList<>()).add(bt);
            }
        }

        List<Integer> driftedSteps = new ArrayList<>();
        String firstDetail = "";
        for (PlannedTask cur : pinnedTasks) {
            String key = normalizeGoalForDriftCheck(cur.goal());
            List<PlannedTask> matches = baseByNormGoal.get(key);
            if (matches == null || matches.size() != 1) continue;
            PlannedTask prev = matches.get(0);
            if (!cur.file().equalsIgnoreCase(prev.file())) continue;

            boolean typeChanged = !cur.targetType().equalsIgnoreCase(prev.targetType());
            boolean targetChanged = !cur.targetName().equalsIgnoreCase(prev.targetName());
            boolean anchorChanged = !normalizeAnchorForCompare(cur.anchor())
                    .equalsIgnoreCase(normalizeAnchorForCompare(prev.anchor()));
            if (typeChanged || targetChanged || anchorChanged) {
                driftedSteps.add(cur.stepNumber());
                if (firstDetail.isEmpty()) {
                    firstDetail = String.format("e.g., Step %d moved from %s:%s [%s] to %s:%s [%s]",
                            cur.stepNumber(),
                            prev.targetType(), prev.targetName(), prev.anchor().isBlank() ? "NONE" : prev.anchor(),
                            cur.targetType(), cur.targetName(), cur.anchor().isBlank() ? "NONE" : cur.anchor());
                }
            }
        }

        if (!driftedSteps.isEmpty()) {
            warnings.add(String.format(
                    "- Untouched-step drift notice: Step(s) %s kept the same goal as before guidance but changed target/anchor (%s). Verify this move was intended (or press 'p' to view the previous plan).",
                    driftedSteps, firstDetail));
        }
    }

    private void checkSplitOverlapWarnings(
            String latestGuidance,
            List<PlannedTask> pinnedTasks,
            List<String> warnings) {
        if (latestGuidance == null || !SPLIT_GUIDANCE_CUE_PATTERN.matcher(latestGuidance).find()) {
            return;
        }
        for (PlannedTask bulk : pinnedTasks) {
            if (!BULK_INSTANTIATION_GOAL_PATTERN.matcher(bulk.goal()).find()) continue;
            if (!PROPERTY_OR_EVENT_GOAL_PATTERN.matcher(bulk.goal()).find()) continue;

            List<Integer> separatePropSteps = new ArrayList<>();
            for (PlannedTask other : pinnedTasks) {
                if (other.stepNumber() == bulk.stepNumber()) continue;
                if (!other.file().equalsIgnoreCase(bulk.file())) continue;
                if (PROPERTY_OR_EVENT_GOAL_PATTERN.matcher(other.goal()).find()) {
                    separatePropSteps.add(other.stepNumber());
                }
            }
            if (!separatePropSteps.isEmpty()) {
                warnings.add(String.format(
                        "- Split overlap notice: Step %d (bulk instantiation) still appears to set properties/events that are also handled in separate step(s) %s.",
                        bulk.stepNumber(), separatePropSteps));
            }
        }
    }

    private String normalizeGoalForDriftCheck(String goal) {
        if (goal == null) return "";
        return goal.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private String normalizeAnchorForCompare(String anchor) {
        if (anchor == null) return "";
        return anchor.replaceAll("\\s+", " ").trim();
    }

    private void checkSummaryTaskCoverageWarnings(
            String summary,
            String relevantItemsManifest,
            List<PlannedTask> tasks,
            List<String> warnings) {
        if (summary == null || summary.isBlank() || relevantItemsManifest == null || relevantItemsManifest.isBlank()) {
            return;
        }
        StringBuilder taskCorpus = new StringBuilder();
        for (PlannedTask t : tasks) {
            taskCorpus.append(t.targetName()).append(' ')
                      .append(t.anchor() == null ? "" : t.anchor()).append(' ')
                      .append(String.join(" ", t.dependencies())).append(' ')
                      .append(t.goal()).append('\n');
        }
        String corpus = taskCorpus.toString();

        Set<String> checked = new HashSet<>();
        for (String line : relevantItemsManifest.split("\\r?\\n")) {
            Matcher m = MANIFEST_ITEM_PATTERN.matcher(line.trim());
            if (!m.find()) continue;
            String type = m.group(2).trim().toUpperCase(Locale.ROOT);
            if (!type.contains("FUNC") && !type.contains("METHOD")) continue;
            String fnName = normalizeBareName(m.group(3).trim());
            if (fnName.length() < 4 || !checked.add(fnName.toLowerCase(Locale.ROOT))) continue;

            Pattern wholeWord = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(fnName) + "(?![A-Za-z0-9_])");
            Matcher sm = wholeWord.matcher(summary);
            if (!sm.find()) continue;

            int winStart = Math.max(0, sm.start() - 45);
            String before = summary.substring(winStart, sm.start());
            int lastStop = Math.max(before.lastIndexOf('.'), Math.max(before.lastIndexOf(';'), before.lastIndexOf('\n')));
            if (lastStop != -1) before = before.substring(lastStop + 1);
            if (NEGATION_CUE_PATTERN.matcher(before).find()) continue;

            if (!wholeWord.matcher(corpus).find()) {
                warnings.add("- CONTRACT_SUMMARY mentions '" + fnName + "', but no step in TASKS edits or references it.");
            }
        }
    }

    private void checkDuplicateTargetLocations(
            List<ResolvedStepLocation> locations,
            boolean isGuidedTurn,
            List<String> hardErrors,
            List<String> warnings) {
        if (locations.size() < 2) return;

        Map<String, TreeSet<Integer>> collisionGroups = new LinkedHashMap<>();

        for (int i = 0; i < locations.size(); i++) {
            ResolvedStepLocation a = locations.get(i);
            for (int j = i + 1; j < locations.size(); j++) {
                ResolvedStepLocation b = locations.get(j);
                if (!a.fileLower().equals(b.fileLower())) continue;

                String collisionKey = null;
                if (a.singleLine() && b.singleLine() && a.startLine() == b.startLine()) {
                    collisionKey = a.fileDisplay() + " at Line " + a.startLine();
                } else if (a.action() == DiffAndPatchManager.ActionType.INSERT_BEFORE
                        && b.action() == DiffAndPatchManager.ActionType.INSERT_BEFORE
                        && a.startLine() == b.startLine()) {
                    collisionKey = a.fileDisplay() + " (INSERT_BEFORE Line " + a.startLine() + ")";
                } else if (a.action() == DiffAndPatchManager.ActionType.INSERT_AFTER
                        && b.action() == DiffAndPatchManager.ActionType.INSERT_AFTER
                        && a.endLine() == b.endLine()) {
                    collisionKey = a.fileDisplay() + " (INSERT_AFTER Line " + a.endLine() + ")";
                } else if (a.action() == DiffAndPatchManager.ActionType.MODIFY
                        && b.action() == DiffAndPatchManager.ActionType.MODIFY
                        && a.startLine() == b.startLine()
                        && a.endLine() == b.endLine()) {
                    collisionKey = a.fileDisplay() + " (MODIFY Lines " + a.startLine() + "-" + a.endLine() + ")";
                }

                if (collisionKey != null) {
                    TreeSet<Integer> group = collisionGroups.computeIfAbsent(collisionKey, k -> new TreeSet<>());
                    group.add(a.stepNumber());
                    group.add(b.stepNumber());
                }
            }
        }

        for (var entry : collisionGroups.entrySet()) {
            if (isGuidedTurn) {
                warnings.add(String.format(
                        "- Soft-rule notice (deferred to guidance): Steps %s both target %s. Keep separate if intended by guidance, or combine if redundant.",
                        entry.getValue(), entry.getKey()));
            } else {
                hardErrors.add(String.format(
                        "- Duplicate target location in %s: Steps %s target the same line/anchor. "
                                + "Merge them into ONE single step (place any cross-file producer steps before that combined step).",
                        entry.getKey(), entry.getValue()));
            }
        }
    }

    private String pruneUnusedExactNames(String exactNames, List<PlannedTask> tasks) {
        if (exactNames == null || exactNames.isBlank() || exactNames.equalsIgnoreCase("NONE") || tasks.isEmpty()) {
            return (exactNames == null || exactNames.isBlank()) ? "NONE" : exactNames;
        }
        StringBuilder allTaskText = new StringBuilder();
        for (PlannedTask t : tasks) {
            allTaskText.append(t.targetName()).append(' ')
                       .append(t.anchor() == null ? "" : t.anchor()).append(' ')
                       .append(String.join(" ", t.dependencies())).append(' ')
                       .append(t.goal()).append('\n');
        }
        String corpus = allTaskText.toString();

        List<String> kept = new ArrayList<>();
        List<String> pruned = new ArrayList<>();
        for (String token : exactNames.split(",")) {
            String sym = token.trim();
            if (sym.isEmpty() || sym.equalsIgnoreCase("NONE")) continue;
            String bare = normalizeBareName(sym);
            if (bare.length() < 2) {
                kept.add(sym);
                continue;
            }
            Pattern wholeWord = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(bare) + "(?![A-Za-z0-9_])");
            if (wholeWord.matcher(corpus).find()) {
                kept.add(sym);
            } else {
                pruned.add(sym);
            }
        }

        if (!pruned.isEmpty()) {
            System.out.println("  [Stage 3] Pruned unused symbol(s) from EXACT_NAMES: " + String.join(", ", pruned));
        }
        return kept.isEmpty() ? "NONE" : String.join(", ", kept);
    }

    private void checkDroppedAndForbiddenSymbolCascade(
            SharedContract baselineProposal,
            String candidateExactNames,
            String latestGuidance,
            List<PlannedTask> candidateTasks,
            List<String> hardErrors) {
        if (baselineProposal == null || latestGuidance == null || latestGuidance.isBlank()) {
            return;
        }

        Set<String> baselineExact = parseExactNameTokens(baselineProposal.exactNames());
        Set<String> candidateExactLower = new HashSet<>();
        for (String s : parseExactNameTokens(candidateExactNames)) {
            candidateExactLower.add(s.toLowerCase(Locale.ROOT));
        }

        for (String baseSym : baselineExact) {
            if (candidateExactLower.contains(baseSym.toLowerCase(Locale.ROOT))) continue;
            Pattern wholeWord = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(baseSym) + "(?![A-Za-z0-9_])");
            List<Integer> lingeringSteps = new ArrayList<>();
            for (PlannedTask t : candidateTasks) {
                String taskText = t.targetName() + " " + String.join(" ", t.dependencies()) + " " + t.goal();
                if (wholeWord.matcher(taskText).find()) {
                    lingeringSteps.add(t.stepNumber());
                }
            }
            if (!lingeringSteps.isEmpty()) {
                hardErrors.add(String.format(
                        "- Dropped symbol '%s' was removed from EXACT_NAMES, but Steps %s still reference it. "
                                + "OMIT or rewrite Steps %s so '%s' is completely removed in one pass.",
                        baseSym, lingeringSteps, lingeringSteps, baseSym));
            }
        }

        if (NEGATION_CUE_PATTERN.matcher(latestGuidance).find()) {
            for (String baseSym : baselineExact) {
                if (baseSym.length() < 4) continue;
                Pattern symInGuidance = Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(baseSym) + "(?![A-Za-z0-9_])");
                Matcher gm = symInGuidance.matcher(latestGuidance);
                if (!gm.find()) continue;

                int windowStart = Math.max(0, gm.start() - 50);
                String beforeSym = latestGuidance.substring(windowStart, gm.start());
                int lastStop = Math.max(beforeSym.lastIndexOf('.'), Math.max(beforeSym.lastIndexOf(';'), beforeSym.lastIndexOf('\n')));
                if (lastStop != -1) {
                    beforeSym = beforeSym.substring(lastStop + 1);
                }
                if (!NEGATION_CUE_PATTERN.matcher(beforeSym).find()) continue;

                Pattern wholeWord = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(baseSym) + "(?![A-Za-z0-9_])");
                List<Integer> offendingSteps = new ArrayList<>();
                for (PlannedTask t : candidateTasks) {
                    String taskText = t.targetName() + " " + String.join(" ", t.dependencies()) + " " + t.goal();
                    if (wholeWord.matcher(taskText).find()) {
                        offendingSteps.add(t.stepNumber());
                    }
                }
                if (!offendingSteps.isEmpty() || candidateExactLower.contains(baseSym.toLowerCase(Locale.ROOT))) {
                    hardErrors.add(String.format(
                            "- LATEST USER GUIDANCE asked to remove/avoid '%s', yet it still appears in EXACT_NAMES or Steps %s. "
                                    + "Remove '%s' from EXACT_NAMES, CONTRACT_SUMMARY, and OMIT/rewrite those steps.",
                            baseSym, offendingSteps, baseSym));
                }
            }
        }
    }

    private Set<String> parseExactNameTokens(String exactNames) {
        Set<String> set = new LinkedHashSet<>();
        if (exactNames == null || exactNames.isBlank() || exactNames.equalsIgnoreCase("NONE")) {
            return set;
        }
        for (String token : exactNames.split(",")) {
            String bare = normalizeBareName(token);
            if (!bare.isEmpty() && !bare.equalsIgnoreCase("NONE")) {
                set.add(bare);
            }
        }
        return set;
    }

    private void checkPhantomRemovalError(
            PlannedTask task,
            String fileTextOnDisk,
            Set<String> baselineSymbols,
            List<String> hardErrors) {
        if (task.goal() == null || task.goal().isBlank() || fileTextOnDisk == null || fileTextOnDisk.isEmpty()) {
            return;
        }
        Matcher m = PHANTOM_REMOVAL_PATTERN.matcher(task.goal());
        while (m.find()) {
            String candidateSym = m.group(1).trim();
            String lower = candidateSym.toLowerCase(Locale.ROOT);
            if (NON_SYMBOL_REMOVAL_WORDS.contains(lower)) continue;

            boolean looksLikeCodeIdentifier = candidateSym.contains("_")
                    || candidateSym.matches(".*[a-z][A-Z].*")
                    || candidateSym.matches("^[A-Z][A-Za-z0-9_]*[A-Z][a-z].*")
                    || baselineSymbols.contains(lower);
            if (!looksLikeCodeIdentifier) continue;

            Pattern wholeWord = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(candidateSym) + "(?![A-Za-z0-9_])");
            if (!wholeWord.matcher(fileTextOnDisk).find()) {
                hardErrors.add(String.format(
                        "- Step %d tries to remove '%s' from %s, but '%s' does NOT exist on disk (nothing has been written yet). DELETE Step %d by OMITTING its line completely from TASKS.",
                        task.stepNumber(), candidateSym, task.file(), candidateSym, task.stepNumber()));
                return;
            }
        }
    }

    private Set<String> collectProposedSymbols(SharedContract contract) {
        Set<String> syms = new HashSet<>();
        if (contract == null) return syms;
        if (contract.exactNames() != null && !contract.exactNames().isBlank() && !contract.exactNames().equalsIgnoreCase("NONE")) {
            for (String token : contract.exactNames().split(",")) {
                String t = normalizeBareName(token);
                if (t.length() >= 3) syms.add(t.toLowerCase(Locale.ROOT));
            }
        }
        for (PlannedTask t : contract.tasks()) {
            String bare = normalizeBareName(t.targetName());
            if (bare.length() >= 3) syms.add(bare.toLowerCase(Locale.ROOT));
        }
        return syms;
    }

    private boolean isBareBraceAnchor(String anchor) {
        if (anchor == null || anchor.isBlank()) return false;
        String text = anchor.trim();
        int sep = text.indexOf("::");
        if (sep != -1) {
            text = text.substring(sep + 2).trim();
        }
        return text.equals("{") || text.equals("}");
    }

    private boolean isCommentOnlyAnchor(String anchor) {
        if (anchor == null || anchor.isBlank()) return false;
        String text = anchor.trim();
        int sep = text.indexOf("::");
        if (sep != -1) {
            text = text.substring(sep + 2).trim();
        }
        return text.startsWith("//")
                || text.startsWith("/*")
                || text.startsWith("*")
                || text.startsWith("*/");
    }

    private void checkScatteredVariablesWarning(
            PlannedTask task,
            Map<String, Integer> varLines,
            List<String> warnings) {
        if (varLines == null || varLines.size() < 2 || task.goal() == null) return;
        String goalLower = task.goal().toLowerCase(Locale.ROOT);
        boolean mentionsCorresponding = goalLower.contains("corresponding") || goalLower.contains("respective");
        if (!mentionsCorresponding) return;

        int minLine = Integer.MAX_VALUE;
        int maxLine = Integer.MIN_VALUE;
        int matchedCount = 0;
        for (var entry : varLines.entrySet()) {
            if (Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(entry.getKey()) + "(?![A-Za-z0-9_])")
                    .matcher(task.goal()).find()) {
                matchedCount++;
                minLine = Math.min(minLine, entry.getValue());
                maxLine = Math.max(maxLine, entry.getValue());
            }
        }
        if (matchedCount >= 2 && (maxLine - minLine) > 15) {
            warnings.add(String.format("- Step %d references scattered lines (%d-%d) in %s in one step; prefer inserting declarations together after a single anchor or splitting into separate steps.",
                    task.stepNumber(), minLine, maxLine, task.file()));
        }
    }

    private Map<String, Map<String, Integer>> extractManifestVariableLines(String manifest) {
        Map<String, Map<String, Integer>> map = new HashMap<>();
        if (manifest == null || manifest.isBlank()) return map;
        for (String line : manifest.split("\\r?\\n")) {
            Matcher m = MANIFEST_ITEM_PATTERN.matcher(line.trim());
            if (!m.find()) continue;
            String file = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
            String type = m.group(2).trim().toUpperCase(Locale.ROOT);
            if (!type.contains("VAR") && !type.contains("FIELD")) continue;
            String name = normalizeBareName(m.group(3).trim());
            int start = Integer.parseInt(m.group(4));
            map.computeIfAbsent(file, k -> new LinkedHashMap<>()).put(name, start);
        }
        return map;
    }

    private String formatValidVariablesHint(Path csFile, String relevantItemsManifest) {
        if (csFile == null || !Files.exists(csFile)) return "";
        String fileName = csFile.getFileName().toString();
        Set<String> vars = new LinkedHashSet<>();

        if (relevantItemsManifest != null && !relevantItemsManifest.isBlank()) {
            for (String line : relevantItemsManifest.split("\\r?\\n")) {
                Matcher m = MANIFEST_ITEM_PATTERN.matcher(line.trim());
                if (!m.find()) continue;
                String f = ensureCsExtension(m.group(1).trim());
                String type = m.group(2).trim().toUpperCase(Locale.ROOT);
                if (!f.equalsIgnoreCase(fileName) || (!type.contains("VAR") && !type.contains("FIELD"))) continue;
                String name = normalizeBareName(m.group(3).trim());
                if (!name.isBlank()) {
                    vars.add(name);
                    if (vars.size() >= 12) break;
                }
            }
        }

        if (vars.size() < 6) {
            try {
                CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
                for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                    for (CsStructuralParser.ParsedVariable v : cls.variables()) {
                        vars.add(normalizeBareName(v.name()));
                        if (vars.size() >= 12) break;
                    }
                    if (vars.size() >= 12) break;
                }
            } catch (Exception ignored) {
            }
        }

        if (vars.isEmpty()) return formatValidSymbolsHint(csFile, relevantItemsManifest);
        return " (valid VARIABLE targets in " + fileName + ": " + String.join(", ", vars) + ")";
    }

    private String formatValidSymbolsHint(Path csFile, String relevantItemsManifest) {
        if (csFile == null || !Files.exists(csFile)) return "";
        String fileName = csFile.getFileName().toString();
        Set<String> syms = new LinkedHashSet<>();

        if (relevantItemsManifest != null && !relevantItemsManifest.isBlank()) {
            for (String line : relevantItemsManifest.split("\\r?\\n")) {
                Matcher m = MANIFEST_ITEM_PATTERN.matcher(line.trim());
                if (!m.find()) continue;
                String f = ensureCsExtension(m.group(1).trim());
                if (!f.equalsIgnoreCase(fileName)) continue;
                String name = normalizeBareName(m.group(3).trim());
                if (!name.isBlank()) {
                    syms.add(name);
                    if (syms.size() >= 14) break;
                }
            }
        }

        if (syms.size() < 8) {
            try {
                CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
                for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                    for (CsStructuralParser.ParsedVariable v : cls.variables()) {
                        syms.add(normalizeBareName(v.name()));
                        if (syms.size() >= 14) break;
                    }
                    for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
                        syms.add(normalizeBareName(fn.name()));
                        if (syms.size() >= 18) break;
                    }
                    if (syms.size() >= 18) break;
                }
            } catch (Exception ignored) {
            }
        }

        if (syms.isEmpty()) return "";
        return " (valid targets in " + fileName + ": " + String.join(", ", syms) + ")";
    }

    private String formatSpanLabel(DiffAndPatchManager.LiveLineSpan span) {
        return (span.startLine() == span.endLine())
                ? "Line " + span.startLine()
                : "Lines " + span.startLine() + "-" + span.endLine();
    }

    private String normalizeBareName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren != -1) s = s.substring(0, paren).trim();
        int lastSpace = s.lastIndexOf(' ');
        if (lastSpace != -1) s = s.substring(lastSpace + 1).trim();
        int lastDot = s.lastIndexOf('.');
        if (lastDot != -1) s = s.substring(lastDot + 1).trim();
        return s;
    }

    // =========================================================================
    // SINGLE FAST NO-THINK DIFF-AWARE ADVISORY PASS (NO AUTO-REPAIR LOOP)
    // =========================================================================

    private String runQuickNoThinkSanityCheck(
            String fullUnderstanding,
            String latestGuidance,
            SharedContract baselineProposal,
            SharedContract candidate) {

        boolean isGuided = latestGuidance != null && !latestGuidance.isBlank();
        System.out.println("  [Stage 3] Running quick sanity check (no-think)...");

        String sysPrompt = isGuided
                ? """
                  Do a fast diff-aware sanity check of REVISED PLAN against LATEST USER GUIDANCE (and PREVIOUS PLAN TASKS if shown).
                  Use the exact numbered step indices shown in REVISED PLAN.
                  LATEST USER GUIDANCE has highest priority over earlier rules or prior CONTRACT_SUMMARY. Nothing in CONTRACT_SUMMARY is executed before Step 1.
                  Check specifically for:
                  1) Incomplete separation or overlap (e.g., a bulk instantiation step still setting properties/locations that belong in separate steps),
                  2) Dropped details from PREVIOUS PLAN TASKS (e.g., Location offset or event wiring lost during a split),
                  3) Accidental drift on untouched steps (e.g., field declarations moved into a method or changed anchor unexpectedly),
                  4) Chronological order (any producer/declaration scheduled after a consumer/wiring step),
                  5) Guidance override notice (mention concisely if LATEST USER GUIDANCE overrode an earlier rule or prior CONTRACT_SUMMARY constraint, confirming guidance took priority).
                  Output ONLY the word `OK` if none of the above apply, OR up to 4 short one-line `- ...` notes. No thinking, no preamble.
                  """
                : """
                  Do a fast sanity check of PROPOSED PLAN against APPROVED UNDERSTANDING.
                  Use the exact numbered step indices shown in PROPOSED PLAN.
                  Nothing in CONTRACT_SUMMARY is executed before Step 1 — every required change must have an actual step in TASKS.
                  Output ONLY the word `OK` if all major requirements have explicit steps in TASKS and chronological producer-before-consumer order looks valid, OR up to 3 short one-line `- ...` warnings (major requirement missing from TASKS, wrong .cs file, duplicate steps on the same anchor, or producer scheduled after consumer). Ignore minor style details. No thinking, no preamble.
                  """;

        String payload;
        if (isGuided) {
            String basePayload = "=== LATEST USER GUIDANCE ===\n" + latestGuidance
                    + "\n\n=== REVISED PLAN ===\n" + formatPlanForPrompt(candidate);
            if (baselineProposal != null && !baselineProposal.tasks().isEmpty()) {
                String withPrev = "=== LATEST USER GUIDANCE ===\n" + latestGuidance
                        + "\n\n=== PREVIOUS PLAN TASKS (BEFORE GUIDANCE) ===\n"
                        + formatTasksNumbered(baselineProposal.tasks())
                        + "\n\n=== REVISED PLAN ===\n" + formatPlanForPrompt(candidate);
                payload = !llamaClient.wouldExceedContextBudget(sysPrompt, withPrev, QUICK_CHECK_MAX_TOKENS)
                        ? withPrev
                        : basePayload;
            } else {
                payload = basePayload;
            }
        } else {
            payload = "=== APPROVED UNDERSTANDING ===\n" + fullUnderstanding
                    + "\n\n=== PROPOSED PLAN ===\n" + formatPlanForPrompt(candidate);
        }

        if (llamaClient.wouldExceedContextBudget(sysPrompt, payload, QUICK_CHECK_MAX_TOKENS)) {
            return "";
        }

        try {
            String raw = llamaClient.chatCompletionNoThink(
                    sysPrompt, payload, Math.min(QUICK_CHECK_MAX_TOKENS, limits.getMaxTokens()));
            String cleaned = stripMarkdownLabels(raw).trim();
            if (isOkOnlyAdvisory(cleaned)) {
                return "";
            }
            return cleaned;
        } catch (LlamaClient.ContextLimitExceededException ignored) {
            return "";
        }
    }

    private boolean isOkOnlyAdvisory(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        boolean sawNonBlank = false;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            sawNonBlank = true;
            if (!OK_ONLY_LINE_PATTERN.matcher(trimmed).matches()) {
                return false;
            }
        }
        return sawNonBlank;
    }

    // =========================================================================
    // SPLITTING, MERGING, SERIALIZATION & PARSING HELPERS
    // =========================================================================

    private List<String> splitManifestByFileOrHalf(String manifest) {
        Map<String, StringBuilder> byFile = new LinkedHashMap<>();
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = filePat.matcher(trimmed);
            String key = m.find() ? m.group(1).trim().toLowerCase(Locale.ROOT) : "_other";
            byFile.computeIfAbsent(key, k -> new StringBuilder()).append(trimmed).append("\n");
        }
        if (byFile.size() >= 2) {
            List<String> keys = new ArrayList<>(byFile.keySet());
            int mid = keys.size() / 2;
            StringBuilder first = new StringBuilder();
            StringBuilder second = new StringBuilder();
            for (int i = 0; i < keys.size(); i++) {
                (i < mid ? first : second).append(byFile.get(keys.get(i)));
            }
            return List.of(first.toString().trim(), second.toString().trim());
        }
        return splitTextInHalfLossless(manifest);
    }

    private SharedContract mergeSharedContracts(SharedContract first, SharedContract second) {
        String mergedNames = mergeExactNames(first.exactNames(), second.exactNames());
        String mergedSummary = (first.summary() + "\n" + second.summary()).trim();

        List<PlannedTask> mergedTasks = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        int stepNum = 1;
        for (PlannedTask t : first.tasks()) {
            String key = (t.suggestedAction() + "|" + t.file() + "|" + t.targetName() + "|" + t.anchor() + "|" + t.goal()).toLowerCase(Locale.ROOT);
            if (seenKeys.add(key)) {
                mergedTasks.add(new PlannedTask(stepNum++, t.suggestedAction(), t.file(), t.targetType(), t.targetName(), t.anchor(), t.dependencies(), t.goal()));
            }
        }
        for (PlannedTask t : second.tasks()) {
            String key = (t.suggestedAction() + "|" + t.file() + "|" + t.targetName() + "|" + t.anchor() + "|" + t.goal()).toLowerCase(Locale.ROOT);
            if (seenKeys.add(key)) {
                mergedTasks.add(new PlannedTask(stepNum++, t.suggestedAction(), t.file(), t.targetType(), t.targetName(), t.anchor(), t.dependencies(), t.goal()));
            }
        }
        return new SharedContract(mergedNames, mergedSummary, mergedTasks);
    }

    public static String mergeExactNames(String existing, String added) {
        Set<String> names = new LinkedHashSet<>();
        for (String block : List.of(existing == null ? "" : existing, added == null ? "" : added)) {
            if (block.isBlank() || block.equalsIgnoreCase("NONE")) continue;
            for (String token : block.split(",")) {
                String t = token.trim();
                if (!t.isEmpty() && !t.equalsIgnoreCase("NONE")) names.add(t);
            }
        }
        return names.isEmpty() ? "NONE" : String.join(", ", names);
    }

    public static String stripMarkdownLabels(String text) {
        return AbstractWorkflowStage.stripMarkdownLabels(text);
    }

    public static String formatPlanForPrompt(SharedContract contract) {
        StringBuilder sb = new StringBuilder();
        sb.append("EXACT_NAMES: ").append(contract.exactNames()).append("\n");
        sb.append("TASKS:\n").append(formatTasksNumbered(contract.tasks())).append("\n");
        sb.append("CONTRACT_SUMMARY (Global Constraints Only — Not Pre-Executed): ")
          .append(contract.summary());
        return sb.toString().trim();
    }

    public static String formatTasksNumbered(List<PlannedTask> tasks) {
        if (tasks == null || tasks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (PlannedTask t : tasks) {
            String anchor = (t.anchor() == null || t.anchor().isBlank()) ? "NONE" : t.anchor().replaceAll("[\\r\\n]+", " ").trim();
            String deps = (t.dependencies() == null || t.dependencies().isEmpty())
                    ? "NONE"
                    : String.join(", ", t.dependencies());
            String cleanGoal = t.goal() == null ? "" : t.goal().replaceAll("[\\r\\n]+", " ").trim();
            sb.append(String.format("%d. ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                    t.stepNumber(), t.suggestedAction().name(), t.file(), t.targetType(), t.targetName(), anchor, deps, cleanGoal));
        }
        return sb.toString().trim();
    }

    public static String formatTasksForStorage(List<PlannedTask> tasks) {
        if (tasks == null || tasks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (PlannedTask t : tasks) {
            String anchor = (t.anchor() == null || t.anchor().isBlank()) ? "NONE" : t.anchor().replaceAll("[\\r\\n]+", " ").trim();
            String deps = (t.dependencies() == null || t.dependencies().isEmpty())
                    ? "NONE"
                    : String.join(", ", t.dependencies());
            String cleanGoal = t.goal() == null ? "" : t.goal().replaceAll("[\\r\\n]+", " ").trim();
            sb.append(String.format("- ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                    t.suggestedAction().name(), t.file(), t.targetType(), t.targetName(), anchor, deps, cleanGoal));
        }
        return sb.toString().trim();
    }

    public static List<PlannedTask> parsePlannedTasks(String rawTasks, int startStepNumber) {
        List<PlannedTask> tasks = new ArrayList<>();
        if (rawTasks == null || rawTasks.isBlank()) return tasks;
        int stepNum = Math.max(1, startStepNumber);

        for (String rawLine : rawTasks.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || !line.contains("|")) continue;

            line = line.replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "").trim();

            String actionStr = "";
            String file = "";
            String type = "FUNCTION";
            String target = "";
            String anchor = "";
            List<String> deps = new ArrayList<>();
            String goal = "";

            String[] parts = TASK_FIELD_SPLIT_PATTERN.split(line);
            for (String part : parts) {
                String p = part.trim();
                int colon = p.indexOf(':');
                if (colon == -1) {
                    String upper = p.toUpperCase(Locale.ROOT);
                    if (actionStr.isEmpty() && (upper.equals("MODIFY") || upper.equals("INSERT_BEFORE")
                            || upper.equals("INSERT_AFTER") || upper.equals("CREATE_FILE"))) {
                        actionStr = upper;
                    }
                    continue;
                }
                String key = p.substring(0, colon).trim().toUpperCase(Locale.ROOT);
                String val = p.substring(colon + 1).trim();
                switch (key) {
                    case "ACTION" -> actionStr = val.toUpperCase(Locale.ROOT);
                    case "FILE" -> file = val;
                    case "TYPE" -> type = val.toUpperCase(Locale.ROOT);
                    case "TARGET", "NAME", "SYMBOL" -> target = val;
                    case "ANCHOR", "SECTION", "MARKER" -> {
                        if (!val.isBlank() && !val.equalsIgnoreCase("NONE")) {
                            anchor = val;
                        }
                    }
                    case "DEPS", "DEPENDENCIES", "CONTEXT" -> {
                        if (!val.isBlank() && !val.equalsIgnoreCase("NONE")) {
                            for (String d : val.split(",")) {
                                String dt = d.trim();
                                if (!dt.isEmpty() && !dt.equalsIgnoreCase("NONE")) {
                                    deps.add(dt);
                                }
                            }
                        }
                    }
                    case "GOAL", "CHANGE", "DESCRIPTION" -> goal = val;
                    default -> { /* ignore extra fields like LINES */ }
                }
            }

            if (file.isBlank() || goal.isBlank()) continue;
            if (actionStr.contains("REVERT_FILE")) continue;
            if (TOMBSTONE_GOAL_PATTERN.matcher(goal).find()) continue;

            file = ensureCsExtension(file);
            if (isSummaryPath(file)) continue;

            DiffAndPatchManager.ActionType action = DiffAndPatchManager.ActionType.MODIFY;
            for (DiffAndPatchManager.ActionType candidate : DiffAndPatchManager.ActionType.values()) {
                if (actionStr.contains(candidate.name())) {
                    action = candidate;
                    break;
                }
            }
            if (target.isBlank()) {
                target = stripLastExtension(file);
            }

            tasks.add(new PlannedTask(stepNum++, action, file, type, target, anchor, List.copyOf(deps), goal));
        }
        return tasks;
    }
}