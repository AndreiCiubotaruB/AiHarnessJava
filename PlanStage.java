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

    private record SiftedManifest(
            List<Utils.ManifestEntry> editTargets,
            List<Utils.ManifestEntry> readOnlyContext,
            List<Utils.ManifestEntry> deferredItems) {}

    private record PreviousPlanView(
            SharedContract contract,
            Map<Integer, String> resolvedLabels,
            String quickNotes,
            String displayDiff) {}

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

    private record ReorderMove(int stepNumber, boolean before, int referenceStep) {}
    private record SplitPartSpec(String locationHint, String subGoal) {}
    private record SplitOp(int stepNumber, List<SplitPartSpec> parts) {}
    private record ModifyOp(int stepNumber, String locationHint, String guidance) {}

    private record GuidanceRoute(
            boolean fullReplan,
            Set<Integer> keepSteps,
            Set<Integer> removeSteps,
            List<ReorderMove> reorderMoves,
            Map<Integer, SplitOp> splitOps,
            Map<Integer, ModifyOp> modifyOps,
            List<String> inspectSymbols,
            String addGuidance,
            boolean contractChanged,
            String contractGuidance) {}

    private record PlacedAddedTask(
            int anchorStepNumber,
            boolean insertBefore,
            PlannedTask task) {}

    private record InspectAddResult(
            List<PlacedAddedTask> addedTasks,
            String updatedExactNames,
            String updatedSummary) {}

    private record AssemblyResult(
            SharedContract contract,
            Map<Integer, List<Integer>> splitOriginMap) {}

    private static final Pattern TASK_FIELD_SPLIT_PATTERN = Pattern.compile(
            "\\|(?=\\s*(?:ACTION|FILE|TYPE|TARGET|NAME|SYMBOL|ANCHOR|SECTION|MARKER|DEPS|DEPENDENCIES|CONTEXT|GOAL|CHANGE|DESCRIPTION|PLACE)\\s*:)",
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
    private static final Pattern LANDMARK_LINE_NUM_PATTERN = Pattern.compile("(?i)\\bLINE\\s+(\\d+)\\b");
    private static final Pattern REORDER_PATTERN = Pattern.compile(
            "(?i)(?:MOVE\\s+)?STEP\\s*(\\d+)\\s+(BEFORE|AFTER)\\s+(?:STEP\\s*)?(\\d+)|MOVE\\s+(\\d+)\\s+(BEFORE|AFTER)\\s+(\\d+)"
    );
    private static final Pattern HARD_ERROR_STEP_PATTERN = Pattern.compile(
            "(?i)\\bSteps?\\s+\\[?(\\d+(?:\\s*,\\s*\\d+)*)\\]?"
    );
    private static final Set<String> NON_SYMBOL_REMOVAL_WORDS = Set.of(
            "any", "all", "the", "old", "new", "unused", "extra", "duplicate", "redundant",
            "existing", "dynamic", "runtime", "logic", "code", "line", "lines", "block",
            "call", "calls", "method", "methods", "function", "functions", "field", "fields",
            "variable", "variables", "control", "controls", "button", "buttons", "label",
            "labels", "window", "windows", "event", "events", "handler", "handlers",
            "comment", "comments", "import", "imports", "statement", "statements", "sizing",
            "resizing", "cloning", "layout", "bounding", "calculation", "calculations"
    );
    private static final Set<String> STOP_HINT_WORDS = Set.of(
            "the", "and", "for", "with", "from", "into", "that", "this", "before", "after",
            "near", "where", "when", "then", "also", "only", "first", "second", "half", "part",
            "code", "line", "lines", "location", "place", "section", "block", "method", "function",
            "step", "steps", "move", "put", "split", "keep", "change", "edit", "add", "insert"
    );

    private int forcedManifestSplitDepth = 0;
    private int activeMaxLandmarksPerChunk;
    private int activeMaxSectionAnchorChunkChars;
    private StageCheckpointManager checkpointManager;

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

    public void setCheckpointManager(StageCheckpointManager checkpointManager) {
        this.checkpointManager = checkpointManager;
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

        // Keep full manifest and all oversized catalogs in memory (0 LLM calls) so anchor lookups,
        // validation, and guided INSPECT_AND_ADD always have complete visibility across all Stage 2 items.
        List<Utils.ManifestEntry> manifestItems = Utils.parseManifestItems(relevantItems);
        List<OversizedAnchorCatalog> allOversizedCatalogs = buildOversizedAnchorCatalogs(manifestItems);
        String allowedTargetsContext = buildAllowedExistingTargetsContext(manifestItems);

        String cachedSiftFocusKey = "";
        SiftedManifest cachedSifted = null;
        List<OversizedAnchorCatalog> editTargetCatalogs = allOversizedCatalogs;
        String cachedAnchorFocusKey = "";
        String oversizedSectionAnchors = "";

        SharedContract baselineProposal = null;
        String latestGuidance = "";
        PreviousPlanView previousView = null;
        int userIteration = 1;

        boolean atGate = false;
        SharedContract displayedContract = null;
        Map<Integer, String> displayedLabels = new LinkedHashMap<>();
        String displayedNotes = "";
        String displayedDiff = "";

        if (checkpointManager != null) {
            Optional<StageCheckpointManager.CheckpointData> resumed =
                    checkpointManager.consumePendingResumeForStage(getStageNumber());
            if (resumed.isPresent()) {
                Map<String, String> st = resumed.get().state();
                cachedAnchorFocusKey = st.getOrDefault("cachedAnchorFocusKey", "");
                oversizedSectionAnchors = st.getOrDefault("oversizedSectionAnchors", "");
                baselineProposal = decodeContract(st, "baseline_");
                latestGuidance = st.getOrDefault("latestGuidance", "");
                userIteration = StageCheckpointManager.parseIntOrDefault(st.get("userIteration"), 1);
                forcedManifestSplitDepth = StageCheckpointManager.parseIntOrDefault(st.get("forcedManifestSplitDepth"), 0);
                activeMaxLandmarksPerChunk = StageCheckpointManager.parseIntOrDefault(
                        st.get("activeMaxLandmarksPerChunk"), activeMaxLandmarksPerChunk);
                activeMaxSectionAnchorChunkChars = StageCheckpointManager.parseIntOrDefault(
                        st.get("activeMaxSectionAnchorChunkChars"), activeMaxSectionAnchorChunkChars);

                SharedContract prevContract = decodeContract(st, "prev_");
                if (prevContract != null) {
                    previousView = new PreviousPlanView(
                            prevContract,
                            StageCheckpointManager.decodeIntStringMap(st.get("prev_labels")),
                            st.getOrDefault("prev_notes", ""),
                            "");
                }

                atGate = StageCheckpointManager.parseBoolOrDefault(st.get("atGate"), false);
                if (atGate) {
                    displayedContract = decodeContract(st, "disp_");
                    displayedLabels = StageCheckpointManager.decodeIntStringMap(st.get("disp_labels"));
                    displayedNotes = st.getOrDefault("disp_notes", "");
                    if (displayedContract == null) {
                        atGate = false;
                    }
                }
                System.out.printf("[Resume] Restored Stage 3 at Iteration %d (%s).%n",
                        userIteration, atGate ? "awaiting user approval at Plan Gate" : "generating plan");
            }
        }

        while (true) {
            if (!atGate) {
                resetThinkFallbackFlag();
                System.out.printf("%n--- STAGE 3: PLAN (Iteration %d) ---%n", userIteration);

                publishCheckpoint("Generating plan (Iteration " + userIteration + ")",
                        cachedAnchorFocusKey, oversizedSectionAnchors, baselineProposal, latestGuidance,
                        previousView, userIteration, false, null, Collections.emptyMap(), "");

                boolean isGuidedFocus = baselineProposal != null && !latestGuidance.isBlank();
                String siftKey = isGuidedFocus ? ("GUIDED::" + latestGuidance) : "__INITIAL__";
                String siftFocusText = isGuidedFocus
                        ? (fullUnderstanding + "\n\n=== LATEST USER GUIDANCE ===\n" + latestGuidance)
                        : fullUnderstanding;

                if (cachedSifted == null || !siftKey.equals(cachedSiftFocusKey)) {
                    cachedSifted = siftManifestIfNeeded(manifestItems, siftFocusText, isGuidedFocus);
                    cachedSiftFocusKey = siftKey;
                    editTargetCatalogs = filterCatalogsForEntries(allOversizedCatalogs, cachedSifted.editTargets());
                    cachedAnchorFocusKey = "";
                    oversizedSectionAnchors = "";
                }

                String editTargetsManifest = formatEditTargetsForPrompt(cachedSifted.editTargets());
                String readOnlyContextBlock = formatReadOnlyContextForPrompt(cachedSifted.readOnlyContext());
                String deferredIndexBlock = formatDeferredIndexForPrompt(cachedSifted.deferredItems());
                String targetedLiveCodeBlock = buildTargetedLiveCodeExcerpts(
                        cachedSifted.editTargets(), siftFocusText);
                String plannedOnlyContext = buildPlannedOnlySymbolsContext(
                        baselineProposal, baselineProposal == null ? "" : baselineProposal.exactNames());

                SharedContract candidate;
                Map<Integer, List<Integer>> splitOriginMap = Collections.emptyMap();

                if (isGuidedFocus) {
                    AssemblyResult guidedRes = runGuidedRevisionPipeline(
                            fullUnderstanding,
                            manifestItems,
                            editTargetsManifest,
                            readOnlyContextBlock,
                            deferredIndexBlock,
                            targetedLiveCodeBlock,
                            editTargetCatalogs,
                            allOversizedCatalogs,
                            allowedTargetsContext,
                            plannedOnlyContext,
                            baselineProposal,
                            latestGuidance);
                    candidate = guidedRes.contract();
                    splitOriginMap = guidedRes.splitOriginMap();
                } else {
                    String focusKey = "__INITIAL__";
                    if (!focusKey.equals(cachedAnchorFocusKey)) {
                        oversizedSectionAnchors = resolveOversizedSectionAnchors(
                                editTargetCatalogs, fullUnderstanding, false, activeMaxSectionAnchorChunkChars);
                        cachedAnchorFocusKey = focusKey;
                        publishCheckpoint("Anchors resolved; generating plan (Iteration " + userIteration + ")",
                                cachedAnchorFocusKey, oversizedSectionAnchors, baselineProposal, latestGuidance,
                                previousView, userIteration, false, null, Collections.emptyMap(), "");
                    }
                    System.out.println("[Stage 3] Generating shared contract & chronological task list (think)...");
                    candidate = buildSharedContractWithRecovery(
                            fullUnderstanding,
                            editTargetsManifest,
                            readOnlyContextBlock,
                            deferredIndexBlock,
                            targetedLiveCodeBlock,
                            editTargetCatalogs,
                            "",
                            fullUnderstanding,
                            false,
                            oversizedSectionAnchors,
                            baselineProposal,
                            "",
                            "",
                            forcedManifestSplitDepth);
                }

                DeterministicCheckResult det = runDeterministicChecksAndPin(
                        candidate, baselineProposal, latestGuidance, relevantItems);
                candidate = det.pinnedContract();

                // Guarded 1-pass repair for objective C# / on-disk / chronological issues
                if (!det.hardErrors().isEmpty()) {
                    String hardErrorSummary = String.join("\n", det.hardErrors());
                    System.out.println("  [Stage 3 Structural Check] Fixing objective structural/chronological issue(s) (1 repair pass):\n" + hardErrorSummary);

                    SharedContract repaired = null;
                    Set<Integer> localBrokenSteps = extractIsolatedRepairableSteps(det.hardErrors(), candidate.tasks().size());

                    if (!localBrokenSteps.isEmpty() && localBrokenSteps.size() <= 2) {
                        repaired = repairBrokenStepsScoped(
                                candidate, localBrokenSteps, det.hardErrors(),
                                manifestItems, allOversizedCatalogs, allowedTargetsContext,
                                buildPlannedOnlySymbolsContext(candidate, candidate.exactNames()));
                    }

                    DeterministicCheckResult repairedDet = (repaired != null)
                            ? runDeterministicChecksAndPin(repaired, baselineProposal, latestGuidance, relevantItems)
                            : null;

                    if (repairedDet == null || !repairedDet.hardErrors().isEmpty()) {
                        String repairFocus = isGuidedFocus
                                ? ("=== LATEST USER GUIDANCE ===\n" + latestGuidance
                                        + "\n\n=== STRUCTURAL FIXES ===\n" + hardErrorSummary)
                                : fullUnderstanding;
                        String repairAnchors = oversizedSectionAnchors.isBlank()
                                ? resolveOversizedSectionAnchors(editTargetCatalogs, repairFocus, isGuidedFocus, activeMaxSectionAnchorChunkChars)
                                : oversizedSectionAnchors;
                        String repairPlannedOnly = buildPlannedOnlySymbolsContext(candidate, candidate.exactNames());

                        SharedContract fullRepaired = buildSharedContractWithRecovery(
                                fullUnderstanding,
                                editTargetsManifest,
                                readOnlyContextBlock,
                                deferredIndexBlock,
                                targetedLiveCodeBlock,
                                editTargetCatalogs,
                                repairPlannedOnly,
                                repairFocus,
                                isGuidedFocus,
                                repairAnchors,
                                candidate,
                                latestGuidance,
                                hardErrorSummary,
                                forcedManifestSplitDepth);
                        DeterministicCheckResult fullRepairedDet = runDeterministicChecksAndPin(
                                fullRepaired, baselineProposal, latestGuidance, relevantItems);
                        if (repairedDet == null || fullRepairedDet.hardErrors().size() < repairedDet.hardErrors().size()) {
                            repaired = fullRepaired;
                            repairedDet = fullRepairedDet;
                        }
                    }

                    int allowedReduction = countExplicitDeleteErrors(det.hardErrors())
                            + countDuplicateMergeSavings(det.hardErrors());
                    int minAcceptableTasks = Math.max(1, candidate.tasks().size() - Math.max(1, allowedReduction));
                    boolean repairIsUsable = repairedDet.pinnedContract() != null
                            && !repairedDet.pinnedContract().tasks().isEmpty()
                            && repairedDet.pinnedContract().tasks().size() >= minAcceptableTasks
                            && repairedDet.hardErrors().size() <= det.hardErrors().size();
                    if (repairIsUsable) {
                        candidate = repairedDet.pinnedContract();
                        det = repairedDet;
                    } else {
                        System.out.printf("  [Stage 3 Structural Check] Repair pass regressed or dropped tasks (%d -> %d tasks, %d -> %d hard errors); keeping pre-repair draft for your review.%n",
                                candidate.tasks().size(),
                                repairedDet.pinnedContract() == null ? 0 : repairedDet.pinnedContract().tasks().size(),
                                det.hardErrors().size(),
                                repairedDet.hardErrors().size());
                    }
                }

                if (candidate == null || candidate.tasks().isEmpty()) {
                    throw new IllegalStateException("Stage 3 (Plan) produced no executable tasks.");
                }

                List<String> reviewNotes = new ArrayList<>();
                reviewNotes.addAll(det.hardErrors());
                reviewNotes.addAll(det.warnings());

                if (didTurnFallbackToNoThink()) {
                    reviewNotes.add("- [Notice] Plan generation hit maxReasoningChunks and fell back to no-think mode. Review carefully, press 'r' to retry, or increase maxReasoningChunks.");
                    if (det.hardErrors().isEmpty()) {
                        String quickAdvisory = runQuickNoThinkSanityCheck(
                                fullUnderstanding, latestGuidance, baselineProposal, candidate);
                        if (!quickAdvisory.isBlank()) {
                            reviewNotes.add(quickAdvisory);
                        }
                    }
                }

                displayedContract = candidate;
                displayedLabels = det.resolvedLabelsByStep();
                displayedNotes = String.join("\n", reviewNotes);
                displayedDiff = (isGuidedFocus && baselineProposal != null)
                        ? formatDeterministicPlanDiff(baselineProposal, displayedContract, splitOriginMap)
                        : "";
                atGate = true;
            }

            gateLoop:
            while (true) {
                publishCheckpoint("Awaiting user approval at Plan Gate (Iteration " + userIteration + ")",
                        cachedAnchorFocusKey, oversizedSectionAnchors, baselineProposal, latestGuidance,
                        previousView, userIteration, true, displayedContract, displayedLabels, displayedNotes);

                printProposedPlan(displayedContract, displayedLabels, displayedNotes, displayedDiff);

                InteractionController.PlanGateDecision decision =
                        interaction.awaitPlanStageGate(previousView != null);
                switch (decision.type()) {
                    case YES -> {
                        return displayedContract;
                    }
                    case RETRY -> {
                        cachedSiftFocusKey = "";
                        cachedSifted = null;
                        cachedAnchorFocusKey = "";
                        oversizedSectionAnchors = "";
                        userIteration++;
                        atGate = false;
                        displayedDiff = "";
                        publishCheckpoint("Retrying plan (Iteration " + userIteration + ")",
                                cachedAnchorFocusKey, oversizedSectionAnchors, baselineProposal, latestGuidance,
                                previousView, userIteration, false, null, Collections.emptyMap(), "");
                        break gateLoop;
                    }
                    case PREVIOUS -> {
                        if (previousView != null) {
                            System.out.println("\n[Plan Gate] Restored previous plan (before latest guidance).");
                            displayedContract = previousView.contract();
                            displayedLabels = previousView.resolvedLabels();
                            displayedNotes = previousView.quickNotes();
                            displayedDiff = previousView.displayDiff();
                            previousView = null;
                            baselineProposal = null;
                            latestGuidance = "";
                        }
                    }
                    case GUIDANCE -> {
                        previousView = new PreviousPlanView(displayedContract, displayedLabels, displayedNotes, displayedDiff);
                        baselineProposal = displayedContract;
                        latestGuidance = decision.guidanceText().trim();
                        userIteration++;
                        atGate = false;
                        displayedDiff = "";
                        publishCheckpoint("Revising plan with guidance (Iteration " + userIteration + ")",
                                cachedAnchorFocusKey, oversizedSectionAnchors, baselineProposal, latestGuidance,
                                previousView, userIteration, false, null, Collections.emptyMap(), "");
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

    // =========================================================================
    // PHASE 3A & 3B: BUDGET-GATED SIFTING & ON-DEMAND LIVE CODE INSPECTION
    // =========================================================================

    private SiftedManifest siftManifestIfNeeded(
            List<Utils.ManifestEntry> manifestItems,
            String focusText,
            boolean isGuided) {
        if (manifestItems == null || manifestItems.isEmpty()) {
            return new SiftedManifest(Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        String fullFormatted = formatEditTargetsForPrompt(manifestItems);
        if (fullFormatted.length() <= limits.getMaxSummaryChunkChars()) {
            return new SiftedManifest(List.copyOf(manifestItems), Collections.emptyList(), Collections.emptyList());
        }

        Set<String> pinnedKeys = new LinkedHashSet<>();
        for (Utils.ManifestEntry item : manifestItems) {
            if (item.bareName().length() >= 3 && Utils.containsWholeIdentifier(focusText, item.bareName(), true)) {
                pinnedKeys.add(manifestItemKey(item));
            }
        }

        System.out.printf("  [Stage 3 Sift] Manifest (%d chars > %d) has %d item(s); sifting into EDIT_TARGETS vs. READ_ONLY_CONTEXT (no-think)...%n",
                fullFormatted.length(), limits.getMaxSummaryChunkChars(), manifestItems.size());

        List<List<Utils.ManifestEntry>> chunks = chunkManifestEntries(manifestItems, limits.getMaxSummaryChunkChars());
        Set<String> editKeys = new LinkedHashSet<>(pinnedKeys);
        Set<String> readOnlyKeys = new LinkedHashSet<>();

        for (int i = 0; i < chunks.size(); i++) {
            siftManifestChunkRecursive(chunks.get(i), focusText, isGuided, i + 1, chunks.size(), editKeys, readOnlyKeys, 0);
        }

        List<Utils.ManifestEntry> editTargets = new ArrayList<>();
        List<Utils.ManifestEntry> readOnlyContext = new ArrayList<>();
        List<Utils.ManifestEntry> deferredItems = new ArrayList<>();

        for (Utils.ManifestEntry item : manifestItems) {
            String key = manifestItemKey(item);
            if (editKeys.contains(key)) {
                editTargets.add(item);
            } else if (readOnlyKeys.contains(key)) {
                readOnlyContext.add(item);
            } else {
                deferredItems.add(item);
            }
        }

        if (editTargets.isEmpty()) {
            if (!readOnlyContext.isEmpty()) {
                editTargets.addAll(readOnlyContext);
                readOnlyContext.clear();
            } else {
                editTargets.addAll(manifestItems);
                deferredItems.clear();
            }
        }

        System.out.printf("  [Stage 3 Sift] Tiered into %d EDIT_TARGET(s), %d READ_ONLY_CONTEXT item(s), %d DEFERRED item(s).%n",
                editTargets.size(), readOnlyContext.size(), deferredItems.size());
        return new SiftedManifest(editTargets, readOnlyContext, deferredItems);
    }

    private void siftManifestChunkRecursive(
            List<Utils.ManifestEntry> chunk,
            String focusText,
            boolean isGuided,
            int chunkIdx,
            int totalChunks,
            Set<String> editKeys,
            Set<String> readOnlyKeys,
            int depth) {
        if (chunk == null || chunk.isEmpty()) return;

        String sysPrompt = """
            Classify each candidate item into EDIT_TARGETS vs. READ_ONLY_CONTEXT for planning the code changes below.
            Rules:
            - EDIT_TARGETS: Symbols/files that will be modified OR used as insertion anchors (including fields/methods where new declarations or code will be inserted nearby, e.g., InitializeComponent or existing control fields).
            - READ_ONLY_CONTEXT: Supporting symbols, enums, or types needed only for names, signatures, or wiring context.
            - Omit peripheral items not needed to design the plan (they will still be listed in a compact index).
            - Copy exact symbol NAMEs as listed. Output plain text ONLY (no ** bold or ### headings):
            EDIT_TARGETS: <comma-separated exact symbol names, ALL, or NONE>
            READ_ONLY_CONTEXT: <comma-separated exact symbol names, or NONE>
            """;

        StringBuilder itemsBody = new StringBuilder();
        for (Utils.ManifestEntry item : chunk) {
            itemsBody.append("- FILE: ").append(item.file())
                     .append(" | TYPE: ").append(item.type())
                     .append(" | NAME: ").append(item.name())
                     .append(" | LINES: ").append(item.startLine()).append("-").append(item.endLine());
            if (!item.summary().isBlank()) {
                itemsBody.append(" | SUMMARY: ").append(item.summary());
            }
            if (!item.extraInfo().isBlank()) {
                itemsBody.append(" | EXTRA_INFO: ").append(item.extraInfo());
            }
            itemsBody.append('\n');
        }

        String userPrompt = (isGuided ? "=== SPECIFICATION & LATEST USER GUIDANCE ===\n" : "=== APPROVED UNDERSTANDING ===\n")
                + focusText
                + "\n\n=== CANDIDATE ITEMS CHUNK " + chunkIdx + "/" + totalChunks + " ===\n"
                + itemsBody;

        if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt)) {
            if (chunk.size() >= 2 && depth < getActiveMaxContextSplitDepth()) {
                int mid = chunk.size() / 2;
                siftManifestChunkRecursive(chunk.subList(0, mid), focusText, isGuided, chunkIdx, totalChunks, editKeys, readOnlyKeys, depth + 1);
                siftManifestChunkRecursive(chunk.subList(mid, chunk.size()), focusText, isGuided, chunkIdx, totalChunks, editKeys, readOnlyKeys, depth + 1);
            } else {
                for (Utils.ManifestEntry item : chunk) {
                    editKeys.add(manifestItemKey(item));
                }
            }
            return;
        }

        try {
            String raw = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
            String norm = stripMarkdownLabels(raw);
            String editRaw = extractField(norm, "EDIT_TARGETS:");
            String readRaw = extractField(norm, "READ_ONLY_CONTEXT:");

            if (editRaw.equalsIgnoreCase("ALL")) {
                for (Utils.ManifestEntry item : chunk) {
                    editKeys.add(manifestItemKey(item));
                }
                return;
            }

            Set<String> editNames = Utils.splitLineOrCsvNames(editRaw);
            Set<String> readNames = Utils.splitLineOrCsvNames(readRaw);

            for (Utils.ManifestEntry item : chunk) {
                String key = manifestItemKey(item);
                if (matchesAnySymbolToken(item, editNames)) {
                    editKeys.add(key);
                } else if (matchesAnySymbolToken(item, readNames)) {
                    readOnlyKeys.add(key);
                }
            }
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (chunk.size() >= 2 && depth < getActiveMaxContextSplitDepth()) {
                int mid = chunk.size() / 2;
                siftManifestChunkRecursive(chunk.subList(0, mid), focusText, isGuided, chunkIdx, totalChunks, editKeys, readOnlyKeys, depth + 1);
                siftManifestChunkRecursive(chunk.subList(mid, chunk.size()), focusText, isGuided, chunkIdx, totalChunks, editKeys, readOnlyKeys, depth + 1);
            } else {
                for (Utils.ManifestEntry item : chunk) {
                    editKeys.add(manifestItemKey(item));
                }
            }
        }
    }

    private boolean matchesAnySymbolToken(Utils.ManifestEntry item, Set<String> tokens) {
        if (tokens == null || tokens.isEmpty()) return false;
        for (String tok : tokens) {
            String bareTok = Utils.extractBareIdentifier(tok);
            if (item.name().equalsIgnoreCase(tok)
                    || (!bareTok.isEmpty() && item.bareName().equalsIgnoreCase(bareTok))) {
                return true;
            }
        }
        return false;
    }

    private List<List<Utils.ManifestEntry>> chunkManifestEntries(List<Utils.ManifestEntry> items, int maxChars) {
        List<List<Utils.ManifestEntry>> chunks = new ArrayList<>();
        int limit = Math.max(800, maxChars);
        List<Utils.ManifestEntry> current = new ArrayList<>();
        int chars = 0;
        for (Utils.ManifestEntry item : items) {
            int entryLen = item.file().length() + item.name().length() + item.summary().length() + item.extraInfo().length() + 48;
            if (!current.isEmpty() && chars + entryLen > limit) {
                chunks.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(item);
            chars += entryLen;
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    private String manifestItemKey(Utils.ManifestEntry item) {
        return item.file().toLowerCase(Locale.ROOT)
                + "|" + item.type()
                + "|" + item.bareName().toLowerCase(Locale.ROOT)
                + "|" + item.startLine() + "-" + item.endLine();
    }

    private String formatEditTargetsForPrompt(List<Utils.ManifestEntry> editTargets) {
        if (editTargets == null || editTargets.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Utils.ManifestEntry item : editTargets) {
            sb.append("- FILE: ").append(item.file())
              .append(" | TYPE: ").append(item.type())
              .append(" | NAME: ").append(item.name())
              .append(" | LINES: ").append(item.startLine()).append("-").append(item.endLine());
            if (!item.summary().isBlank()) {
                sb.append(" | SUMMARY: ").append(item.summary());
            }
            if (!item.extraInfo().isBlank()) {
                sb.append(" | EXTRA_INFO: ").append(item.extraInfo());
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private String formatReadOnlyContextForPrompt(List<Utils.ManifestEntry> readOnlyContext) {
        if (readOnlyContext == null || readOnlyContext.isEmpty()) return "";
        int budget = limits.getMaxReferenceContextChars();

        StringBuilder withSummaries = new StringBuilder();
        for (Utils.ManifestEntry item : readOnlyContext) {
            withSummaries.append("- FILE: ").append(item.file())
                    .append(" | TYPE: ").append(item.type())
                    .append(" | NAME: ").append(item.name())
                    .append(" | LINES: ").append(item.startLine()).append("-").append(item.endLine());
            if (!item.summary().isBlank()) {
                withSummaries.append(" | SUMMARY: ").append(item.summary());
            }
            withSummaries.append('\n');
        }
        if (withSummaries.length() <= budget) {
            return withSummaries.toString().trim();
        }

        StringBuilder indexOnly = new StringBuilder();
        int omitted = 0;
        for (Utils.ManifestEntry item : readOnlyContext) {
            String line = "- FILE: " + item.file()
                    + " | TYPE: " + item.type()
                    + " | NAME: " + item.name()
                    + " | LINES: " + item.startLine() + "-" + item.endLine() + "\n";
            if (indexOnly.length() + line.length() > budget && !indexOnly.isEmpty()) {
                omitted++;
                continue;
            }
            indexOnly.append(line);
        }
        if (omitted > 0) {
            indexOnly.append("- ... (").append(omitted).append(" additional read-only item(s) omitted to fit maxReferenceContextChars)\n");
        }
        return indexOnly.toString().trim();
    }

    private String formatDeferredIndexForPrompt(List<Utils.ManifestEntry> deferredItems) {
        if (deferredItems == null || deferredItems.isEmpty()) return "";
        Map<String, List<String>> byFile = new LinkedHashMap<>();
        for (Utils.ManifestEntry item : deferredItems) {
            String label = item.name() + " (" + item.type() + ", " + item.startLine() + "-" + item.endLine() + ")";
            List<String> list = byFile.computeIfAbsent(item.file(), k -> new ArrayList<>());
            if (!list.contains(label)) {
                list.add(label);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (var entry : byFile.entrySet()) {
            sb.append("- ").append(entry.getKey()).append(": ")
              .append(String.join(", ", entry.getValue())).append('\n');
        }
        return sb.toString().trim();
    }

    private String buildTargetedLiveCodeExcerpts(
            List<Utils.ManifestEntry> editTargets,
            String focusText) {
        if (editTargets == null || editTargets.isEmpty()) return "";
        int totalCharBudget = limits.getMaxReferenceContextChars();
        int maxLinesPerSlice = Math.min(limits.getMaxInspectChunkLines(), Math.max(12, limits.getMaxDepSnippetLines()));
        StringBuilder sb = new StringBuilder();

        for (Utils.ManifestEntry item : editTargets) {
            if (sb.length() >= totalCharBudget) break;
            int span = item.endLine() - item.startLine() + 1;
            String summaryLower = item.summary().toLowerCase(Locale.ROOT);
            boolean isMultiPartOrOversized = summaryLower.contains("| from parts")
                    || summaryLower.contains("| truncated")
                    || span > limits.getMaxInspectChunkLines();
            boolean isCompactDecl = span >= 1 && span <= Math.min(6, limits.getMaxDepSnippetLines())
                    && ("VARIABLE".equals(item.type()) || "ENUM".equals(item.type())
                        || Utils.containsWholeIdentifier(focusText, item.bareName(), true));
            if (!isMultiPartOrOversized && !isCompactDecl) {
                continue;
            }

            Path csFile = workspaceDir.resolve(item.file()).toAbsolutePath().normalize();
            if (!Files.exists(csFile)) continue;

            try {
                Optional<DiffAndPatchManager.LiveLineSpan> liveSpan =
                        DiffAndPatchManager.resolveLiveSymbolSpan(csFile, item.type(), item.name(), focusText);
                int s = liveSpan.map(DiffAndPatchManager.LiveLineSpan::startLine).orElse(item.startLine());
                int e = liveSpan.map(DiffAndPatchManager.LiveLineSpan::endLine).orElse(item.endLine());
                int boundedEnd = Math.min(e, s + maxLinesPerSlice - 1);
                String numbered = readNumberedLinesSlice(csFile, s, boundedEnd);
                String block = String.format("[%s :: %s (Lines %d-%d%s)]%n%s%n%n",
                        item.file(), item.name(), s, boundedEnd,
                        boundedEnd < e ? " of " + e + " — see section anchors for rest" : "",
                        numbered);
                if (sb.length() + block.length() <= totalCharBudget) {
                    sb.append(block);
                }
            } catch (IOException ignored) {
            }
        }

        if (sb.isEmpty()) return "";
        return "=== TARGETED LIVE C# EXCERPTS (FOR EDIT TARGETS) ===\n" + sb.toString().trim();
    }

    // =========================================================================
    // SCOPED STRUCTURAL REPAIR FOR 1-2 BROKEN STEPS (AVOIDS FULL-PLAN REWRITE)
    // =========================================================================

    private Set<Integer> extractStepsFromErrorLine(String errLine) {
        Set<Integer> steps = new LinkedHashSet<>();
        if (errLine == null || errLine.isBlank()) return steps;
        Matcher m = HARD_ERROR_STEP_PATTERN.matcher(errLine);
        while (m.find()) {
            for (String tok : m.group(1).split(",")) {
                try {
                    int s = Integer.parseInt(tok.trim());
                    if (s > 0) steps.add(s);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return steps;
    }

    private Set<Integer> extractIsolatedRepairableSteps(List<String> hardErrors, int totalTasks) {
        if (hardErrors == null || hardErrors.isEmpty() || totalTasks <= 2) {
            return Collections.emptySet();
        }
        Set<Integer> steps = new LinkedHashSet<>();
        for (String err : hardErrors) {
            String lower = err.toLowerCase(Locale.ROOT);
            if (lower.contains("chronological order error")
                    || lower.contains("duplicate target location")
                    || lower.contains("exact_names contains")
                    || lower.contains("dropped symbol")
                    || lower.contains("latest user guidance asked to remove")) {
                return Collections.emptySet();
            }
            Set<Integer> lineSteps = extractStepsFromErrorLine(err);
            if (lineSteps.isEmpty()) {
                return Collections.emptySet();
            }
            steps.addAll(lineSteps);
        }
        return steps;
    }

    private int countExplicitDeleteErrors(List<String> hardErrors) {
        int count = 0;
        if (hardErrors == null) return 0;
        for (String err : hardErrors) {
            if (err.toUpperCase(Locale.ROOT).contains("DELETE STEP ")) {
                count++;
            }
        }
        return count;
    }

    private int countDuplicateMergeSavings(List<String> hardErrors) {
        int savings = 0;
        if (hardErrors == null) return 0;
        for (String err : hardErrors) {
            if (!err.toLowerCase(Locale.ROOT).contains("duplicate target location")) continue;
            Set<Integer> collidingSteps = extractStepsFromErrorLine(err);
            if (collidingSteps.size() >= 2) {
                savings += (collidingSteps.size() - 1);
            }
        }
        return savings;
    }

    private SharedContract repairBrokenStepsScoped(
            SharedContract candidate,
            Set<Integer> brokenSteps,
            List<String> hardErrors,
            List<Utils.ManifestEntry> manifestItems,
            List<OversizedAnchorCatalog> allOversizedCatalogs,
            String allowedTargetsContext,
            String plannedOnlyContext) {

        Map<Integer, PlannedTask> repairedByStep = new LinkedHashMap<>();
        String sysPrompt = """
            Fix ONLY the structural target/anchor error(s) on this single task.
            Rules:
            - Keep the task's exact intent and step number intact (do NOT drop or gut the task).
            - TARGET must ALWAYS be an EXISTING C# symbol on disk from ALLOWED EXISTING TARGETS (never a symbol from PLANNED-ONLY SYMBOLS).
            - Class field declarations MUST target existing `VARIABLE` fields outside methods (never inside `InitializeComponent` or any method).
            - If adding a new field or method, use `ACTION: INSERT_AFTER` on an existing `VARIABLE` or `FUNCTION` from ALLOWED EXISTING TARGETS.
            - No wildcards (`_*`, `etc.`, `...`), no C# code, no Markdown bold/headings.
            Output EXACTLY ONE task line in this format:
            1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear explicit edit description>
            """;

        for (PlannedTask t : candidate.tasks()) {
            if (!brokenSteps.contains(t.stepNumber())) continue;

            List<String> stepErrors = new ArrayList<>();
            for (String err : hardErrors) {
                if (extractStepsFromErrorLine(err).contains(t.stepNumber())) {
                    stepErrors.add(err);
                }
            }
            List<String> anchors = findTargetedAnchorsForHint(
                    t.file(), t.targetName(), t.goal() + " " + t.anchor(), manifestItems, allOversizedCatalogs);

            StringBuilder prompt = new StringBuilder();
            prompt.append("=== STRUCTURAL ERROR TO FIX ON STEP ").append(t.stepNumber()).append(" ===\n")
                  .append(String.join("\n", stepErrors)).append("\n\n")
                  .append("=== BROKEN TASK ===\n")
                  .append(formatTasksNumbered(List.of(t))).append("\n\n");
            if (!plannedOnlyContext.isBlank()) {
                prompt.append(plannedOnlyContext).append("\n\n");
            }
            if (!allowedTargetsContext.isBlank()) {
                prompt.append(allowedTargetsContext).append("\n\n");
            }
            if (!anchors.isEmpty()) {
                prompt.append("=== CANDIDATE ANCHORS / SYMBOLS ===\n");
                for (String a : anchors) prompt.append("- ").append(a).append("\n");
            }

            String raw = callThinkTracked(sysPrompt, prompt.toString());
            List<PlannedTask> fixed = parsePlannedTasks(stripMarkdownLabels(raw), t.stepNumber());
            if (!fixed.isEmpty()) {
                PlannedTask f = fixed.get(0);
                repairedByStep.put(t.stepNumber(), new PlannedTask(
                        t.stepNumber(), f.suggestedAction(), f.file(), f.targetType(),
                        f.targetName(), f.anchor(), f.dependencies(), f.goal()));
            }
        }

        if (repairedByStep.isEmpty()) {
            return candidate;
        }
        List<PlannedTask> mergedTasks = new ArrayList<>(candidate.tasks().size());
        for (PlannedTask orig : candidate.tasks()) {
            mergedTasks.add(repairedByStep.getOrDefault(orig.stepNumber(), orig));
        }
        return new SharedContract(candidate.exactNames(), candidate.summary(), mergedTasks);
    }

    // =========================================================================
    // SHARED 0-LLM DETERMINISTIC VALIDATION FOR STAGE 4 REVISED PLANS
    // =========================================================================

    public static List<String> validateRevisedTasksDeterministic(
            Path workspaceDir,
            DiffAndPatchManager diffManager,
            String exactNames,
            List<PlannedTask> orderedTasks,
            Set<Integer> focusSteps) {
        return validateRevisedTasksDeterministic(
                workspaceDir, diffManager, exactNames, orderedTasks, focusSteps,
                Collections.emptyMap(), Collections.emptySet());
    }

    public static List<String> validateRevisedTasksDeterministic(
            Path workspaceDir,
            DiffAndPatchManager diffManager,
            String exactNames,
            List<PlannedTask> orderedTasks,
            Set<Integer> focusSteps,
            Map<Path, DiffAndPatchManager.SimulatedFileState> simulatedPostRollbackFiles,
            Set<String> revertedOnlySymbols) {
        List<String> errors = new ArrayList<>();
        if (orderedTasks == null || orderedTasks.isEmpty()) {
            errors.add("- Revised plan contains 0 executable tasks.");
            return errors;
        }
        if (exactNames != null && ABBREVIATION_PATTERN.matcher(exactNames).find()) {
            errors.add("- EXACT_NAMES contains shorthand/wildcard ('etc.', '...', or '*'). List every identifier explicitly.");
        }

        Map<Path, DiffAndPatchManager.SimulatedFileState> simMap =
                (simulatedPostRollbackFiles == null) ? Collections.emptyMap() : simulatedPostRollbackFiles;
        Set<String> revertedSyms =
                (revertedOnlySymbols == null) ? Collections.emptySet() : revertedOnlySymbols;

        Map<Path, Path> tempFileByOrigPath = new HashMap<>();
        Map<Path, String> fileTextCache = new HashMap<>();
        Map<Path, CsStructuralParser.ParsedFile> parsedFileCache = new HashMap<>();
        Set<String> plannedCreatedFiles = new HashSet<>();
        Map<String, Integer> createdFileOrderPos = new HashMap<>();
        Map<String, Integer> createdFileStepNum = new HashMap<>();

        try {
            // Materialize simulated post-rollback files into temporary files for AST/symbol/anchor validation
            for (var entry : simMap.entrySet()) {
                Path origPath = entry.getKey().toAbsolutePath().normalize();
                DiffAndPatchManager.SimulatedFileState sim = entry.getValue();
                if (sim != null && sim.exists()) {
                    String joined = String.join("\n", sim.lines());
                    fileTextCache.put(origPath, joined);
                    try {
                        Path tmp = Files.createTempFile("harness_sim_", ".cs");
                        Files.write(tmp, sim.lines());
                        tempFileByOrigPath.put(origPath, tmp);
                    } catch (IOException ignored) {
                    }
                } else if (sim != null) {
                    fileTextCache.put(origPath, "");
                }
            }

            for (int idx = 0; idx < orderedTasks.size(); idx++) {
                PlannedTask t = orderedTasks.get(idx);
                String fl = t.file().toLowerCase(Locale.ROOT);
                if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                    createdFileOrderPos.putIfAbsent(fl, idx);
                    createdFileStepNum.putIfAbsent(fl, t.stepNumber());
                }
                Path p = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
                if (!simMap.containsKey(p) && Files.exists(p)) {
                    fileTextCache.computeIfAbsent(p, path -> {
                        try {
                            return Files.readString(path);
                        } catch (IOException e) {
                            return "";
                        }
                    });
                }
            }

            // Track which reverted-only symbols are re-produced by an earlier step in orderedTasks
            Map<String, Integer> reproducedByOrderPos = new HashMap<>();
            if (!revertedSyms.isEmpty()) {
                for (String sym : revertedSyms) {
                    if (sym == null || sym.length() < 3) continue;
                    Pattern symPat = Utils.wholeIdentifierPattern(sym, false);
                    for (int idx = 0; idx < orderedTasks.size(); idx++) {
                        if (scoreSymbolProducerStep(orderedTasks.get(idx), sym, symPat) > 0) {
                            reproducedByOrderPos.putIfAbsent(sym.toLowerCase(Locale.ROOT), idx);
                            break;
                        }
                    }
                }
            }

            for (int idx = 0; idx < orderedTasks.size(); idx++) {
                PlannedTask t = orderedTasks.get(idx);
                String fileLower = t.file().toLowerCase(Locale.ROOT);
                if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                    plannedCreatedFiles.add(fileLower);
                }
                if (focusSteps != null && !focusSteps.isEmpty() && !focusSteps.contains(t.stepNumber())) {
                    continue;
                }

                if (isSummaryPath(t.file())) {
                    errors.add("- Step " + t.stepNumber() + " targets forbidden summary path: " + t.file());
                    continue;
                }
                if (t.goal() == null || t.goal().isBlank()) {
                    errors.add("- Step " + t.stepNumber() + " (" + t.file() + " :: " + t.targetName() + ") has an empty GOAL.");
                    continue;
                }
                if (ABBREVIATION_PATTERN.matcher(t.goal()).find()) {
                    errors.add("- Step " + t.stepNumber() + " (" + t.file() + " :: " + t.targetName()
                            + ") GOAL contains shorthand/wildcard ('etc.', '...', or '*').");
                }

                // Fence off symbols that belonged exclusively to reverted/canceled steps
                if (!revertedSyms.isEmpty()) {
                    String bareTarget = Utils.extractBareIdentifier(t.targetName());
                    for (String revSym : revertedSyms) {
                        if (revSym == null || revSym.length() < 3) continue;
                        String revLower = revSym.toLowerCase(Locale.ROOT);
                        Integer reproPos = reproducedByOrderPos.get(revLower);
                        boolean reproducedEarlier = (reproPos != null && reproPos < idx);

                        if (!reproducedEarlier && bareTarget.equalsIgnoreCase(revSym)
                                && t.suggestedAction() != DiffAndPatchManager.ActionType.CREATE_FILE) {
                            errors.add(String.format(
                                    "- Step %d targets '%s', which was introduced by a step being reverted/canceled and will NOT exist on disk after rollback. Target an existing symbol on disk instead.",
                                    t.stepNumber(), revSym));
                        } else if (!reproducedEarlier && t.anchor() != null && !t.anchor().isBlank()
                                && Utils.containsWholeIdentifier(t.anchor(), revSym, false)) {
                            errors.add(String.format(
                                    "- Step %d anchors on '%s', which belongs to a step being reverted/canceled and will NOT exist after rollback.",
                                    t.stepNumber(), revSym));
                        } else if (!reproducedEarlier
                                && t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                                && Utils.containsWholeIdentifier(t.goal(), revSym, false)
                                && (reproPos == null || reproPos != idx)) {
                            errors.add(String.format(
                                    "- Step %d references/modifies '%s', which belongs to a reverted/canceled step and is not produced by any earlier step.",
                                    t.stepNumber(), revSym));
                        }
                    }
                }

                if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                    continue;
                }

                Path origCsFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
                DiffAndPatchManager.SimulatedFileState sim = simMap.get(origCsFile);
                boolean fileExistsPostRollback = (sim != null) ? sim.exists() : Files.exists(origCsFile);
                Path parseTargetFile = tempFileByOrigPath.getOrDefault(origCsFile, origCsFile);

                if (!fileExistsPostRollback) {
                    Integer createPos = createdFileOrderPos.get(fileLower);
                    if (createPos != null && createPos > idx) {
                        errors.add(String.format(
                                "- Chronological order error: Step %d edits %s before Step %d creates it.",
                                t.stepNumber(), t.file(), createdFileStepNum.get(fileLower)));
                    } else if (!plannedCreatedFiles.contains(fileLower)) {
                        errors.add("- Step " + t.stepNumber() + " targets non-existent file (or file removed by rollback): " + t.file());
                    }
                    continue;
                }

                // Phantom-removal check against the post-rollback file text
                String postRollbackText = fileTextCache.getOrDefault(origCsFile, "");
                if (!postRollbackText.isEmpty()) {
                    Matcher pm = PHANTOM_REMOVAL_PATTERN.matcher(t.goal());
                    while (pm.find()) {
                        String candidateSym = pm.group(1).trim();
                        String lower = candidateSym.toLowerCase(Locale.ROOT);
                        if (NON_SYMBOL_REMOVAL_WORDS.contains(lower)) continue;
                        boolean looksLikeCodeIdentifier = candidateSym.contains("_")
                                || candidateSym.matches(".*[a-z][A-Z].*")
                                || candidateSym.matches("^[A-Z][A-Za-z0-9_]*[A-Z][a-z].*");
                        if (!looksLikeCodeIdentifier) continue;
                        Integer reproPos = reproducedByOrderPos.get(lower);
                        boolean existsInPostRollback = Utils.containsWholeIdentifier(postRollbackText, candidateSym, false)
                                || (reproPos != null && reproPos < idx);
                        if (!existsInPostRollback) {
                            errors.add(String.format(
                                    "- Step %d tries to remove '%s' from %s, but '%s' does NOT exist on disk (not implemented or already removed by rollback).",
                                    t.stepNumber(), candidateSym, t.file(), candidateSym));
                            break;
                        }
                    }
                }

                boolean isSection = "SECTION".equalsIgnoreCase(t.targetType());
                boolean hasAnchor = t.anchor() != null && !t.anchor().isBlank();
                if (isSection && !hasAnchor) {
                    errors.add("- Step " + t.stepNumber() + " (" + t.file() + ") has TYPE: SECTION with ANCHOR: NONE.");
                    continue;
                }

                DiffAndPatchManager.LiveLineSpan resolvedSpan = null;
                if (hasAnchor) {
                    if (isCommentOnlyAnchor(t.anchor()) || isBareBraceAnchor(t.anchor())) {
                        errors.add("- Step " + t.stepNumber() + " (" + t.file() + ") uses invalid comment/bare-brace anchor: '" + t.anchor() + "'.");
                        continue;
                    }
                    Optional<DiffAndPatchManager.AnchorResolution> res;
                    if (sim != null && diffManager != null) {
                        res = diffManager.resolveSectionAnchorAgainstSimulatedState(
                                origCsFile, parseTargetFile, sim.lines(), sim.keptHistory(),
                                t.targetType(), t.targetName(), t.anchor(), t.suggestedAction(), t.goal());
                    } else if (diffManager != null) {
                        res = diffManager.resolveLiveSectionAnchorDetailed(
                                origCsFile, t.targetType(), t.targetName(), t.anchor(), t.suggestedAction(), t.goal());
                    } else {
                        res = DiffAndPatchManager.resolveStaticSectionAnchorDetailed(
                                origCsFile, t.targetType(), t.targetName(), t.anchor(), t.suggestedAction(), t.goal());
                    }
                    if (res.isEmpty()) {
                        errors.add("- Step " + t.stepNumber() + " (" + t.file() + ") ANCHOR '" + t.anchor() + "' does not resolve on post-rollback disk state.");
                        continue;
                    }
                    if (res.get().ambiguous()) {
                        errors.add("- Step " + t.stepNumber() + " (" + t.file() + ") ANCHOR '" + t.anchor() + "' is ambiguous (" + res.get().detail() + ").");
                        continue;
                    }
                    resolvedSpan = res.get().span();
                } else {
                    Optional<DiffAndPatchManager.LiveLineSpan> sym =
                            DiffAndPatchManager.resolveLiveSymbolSpan(parseTargetFile, t.targetType(), t.targetName(), t.goal());
                    if (sym.isEmpty()) {
                        errors.add("- Step " + t.stepNumber() + " (" + t.file() + ") TARGET '" + t.targetName() + "' does not match an existing symbol on post-rollback disk state.");
                        continue;
                    }
                    resolvedSpan = sym.get();
                }

                boolean isFieldGoal = "VARIABLE".equalsIgnoreCase(t.targetType())
                        || "FIELD".equalsIgnoreCase(t.targetType())
                        || FIELD_DECLARATION_GOAL_PATTERN.matcher(t.goal()).find();
                if (resolvedSpan != null && isFieldGoal) {
                    String enclosing = findEnclosingMethodName(parseTargetFile, resolvedSpan.startLine(), parsedFileCache);
                    if (enclosing != null) {
                        errors.add(String.format(
                                "- Step %d declares class field(s) inside method '%s' in %s (invalid C#).",
                                t.stepNumber(), enclosing, t.file()));
                    }
                }
            }

            checkChronologicalOrdering(exactNames == null ? "" : exactNames, orderedTasks, fileTextCache, errors);
        } finally {
            for (Path tmp : tempFileByOrigPath.values()) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
        return errors;
    }

    // =========================================================================
    // SCOPED GUIDED-REVISION PIPELINE (ROUTER + CONSERVATIVE KEEP + SCOPED OPS)
    // =========================================================================

    private AssemblyResult runGuidedRevisionPipeline(
            String fullUnderstanding,
            List<Utils.ManifestEntry> manifestItems,
            String editTargetsManifest,
            String readOnlyContextBlock,
            String deferredIndexBlock,
            String targetedLiveCodeBlock,
            List<OversizedAnchorCatalog> editTargetCatalogs,
            List<OversizedAnchorCatalog> allOversizedCatalogs,
            String allowedTargetsContext,
            String plannedOnlyContext,
            SharedContract baselineProposal,
            String latestGuidance) throws IOException {

        System.out.println("[Stage 3 Guided] Step 1/3: Routing guidance (think)...");
        GuidanceRoute route = routeUserGuidance(
                fullUnderstanding, editTargetsManifest, readOnlyContextBlock, deferredIndexBlock,
                baselineProposal, latestGuidance, manifestItems, plannedOnlyContext);

        int totalSteps = baselineProposal.tasks().size();
        int touchedSteps = route.removeSteps().size() + route.splitOps().size() + route.modifyOps().size();
        boolean noConcreteAction = route.removeSteps().isEmpty()
                && route.reorderMoves().isEmpty()
                && route.splitOps().isEmpty()
                && route.modifyOps().isEmpty()
                && route.inspectSymbols().isEmpty()
                && route.addGuidance().isBlank()
                && !route.contractChanged();

        boolean shouldFullReplan = route.fullReplan()
                || noConcreteAction
                || (totalSteps > 0 && touchedSteps * 2 >= totalSteps);

        if (shouldFullReplan) {
            System.out.println("  [Stage 3 Guided] Guidance warrants comprehensive replanning — running full-plan generator (think)...");
            String focusText = "=== LATEST USER GUIDANCE ===\n" + latestGuidance
                    + "\n\n=== PREVIOUS UNEXECUTED PLAN DRAFT ===\n" + formatTasksNumbered(baselineProposal.tasks());
            String guidedAnchors = resolveOversizedSectionAnchors(
                    editTargetCatalogs, focusText, true, activeMaxSectionAnchorChunkChars);
            SharedContract fullRevised = buildSharedContractWithRecovery(
                    fullUnderstanding, editTargetsManifest, readOnlyContextBlock, deferredIndexBlock, targetedLiveCodeBlock,
                    editTargetCatalogs, plannedOnlyContext,
                    focusText, true, guidedAnchors, baselineProposal, latestGuidance, "", forcedManifestSplitDepth);
            return new AssemblyResult(fullRevised, Collections.emptyMap());
        }

        System.out.printf("  [Stage 3 Guided] Route: KEEP=%d locked | REMOVE=%s | REORDER=%d | SPLIT=%s | MODIFY=%s | INSPECT_ADD=%s | CONTRACT_CHANGED=%s%n",
                route.keepSteps().size(), route.removeSteps(), route.reorderMoves().size(),
                route.splitOps().keySet(), route.modifyOps().keySet(),
                route.inspectSymbols().isEmpty() ? (route.addGuidance().isBlank() ? "NONE" : "NEW_STEPS") : route.inspectSymbols(),
                route.contractChanged() ? "YES" : "NO");

        Map<Integer, PlannedTask> baseByStep = new LinkedHashMap<>();
        for (PlannedTask t : baselineProposal.tasks()) {
            baseByStep.put(t.stepNumber(), t);
        }

        String workingExactNames = baselineProposal.exactNames();
        String workingSummary = baselineProposal.summary();

        Map<Integer, List<PlannedTask>> splitResults = new LinkedHashMap<>();
        for (var entry : route.splitOps().entrySet()) {
            int stepNum = entry.getKey();
            PlannedTask orig = baseByStep.get(stepNum);
            if (orig == null) continue;
            List<PlannedTask> splitParts = executeScopedSplitStep(
                    orig, entry.getValue(), baselineProposal, manifestItems,
                    allOversizedCatalogs, allowedTargetsContext, plannedOnlyContext, latestGuidance);
            splitResults.put(stepNum, splitParts);
        }

        Map<Integer, PlannedTask> modifyResults = new LinkedHashMap<>();
        for (var entry : route.modifyOps().entrySet()) {
            int stepNum = entry.getKey();
            PlannedTask orig = baseByStep.get(stepNum);
            if (orig == null) continue;
            PlannedTask modified = executeScopedModifyStep(
                    orig, entry.getValue(), baselineProposal, manifestItems,
                    allOversizedCatalogs, allowedTargetsContext, plannedOnlyContext, latestGuidance);
            modifyResults.put(stepNum, modified);
        }

        List<PlacedAddedTask> placedAdditions = new ArrayList<>();
        boolean contractAlreadyUpdatedByInspectAdd = false;
        if (!route.inspectSymbols().isEmpty() || !route.addGuidance().isBlank()) {
            InspectAddResult addRes = executeInspectAndAdd(
                    fullUnderstanding, baselineProposal, manifestItems, allOversizedCatalogs,
                    allowedTargetsContext, plannedOnlyContext,
                    route.inspectSymbols(), route.addGuidance(), latestGuidance);
            placedAdditions.addAll(addRes.addedTasks());
            if (!addRes.updatedExactNames().isBlank() && !addRes.updatedExactNames().equalsIgnoreCase("UNCHANGED")) {
                workingExactNames = Utils.mergeCsvTokens(workingExactNames, addRes.updatedExactNames());
                contractAlreadyUpdatedByInspectAdd = true;
            }
            if (!addRes.updatedSummary().isBlank() && !addRes.updatedSummary().equalsIgnoreCase("UNCHANGED")) {
                workingSummary = addRes.updatedSummary();
                contractAlreadyUpdatedByInspectAdd = true;
            }
        }

        boolean tasksChanged = !modifyResults.isEmpty() || !splitResults.isEmpty() || !route.removeSteps().isEmpty();
        if ((route.contractChanged() || tasksChanged) && !contractAlreadyUpdatedByInspectAdd) {
            List<PlannedTask> changedTasks = new ArrayList<>();
            changedTasks.addAll(modifyResults.values());
            for (List<PlannedTask> parts : splitResults.values()) {
                changedTasks.addAll(parts);
            }
            for (PlacedAddedTask added : placedAdditions) {
                changedTasks.add(added.task());
            }
            SharedContract contractOnly = executeScopedContractUpdate(
                    workingExactNames,
                    workingSummary,
                    route.contractGuidance().isBlank() ? latestGuidance : route.contractGuidance(),
                    changedTasks,
                    route.removeSteps());
            workingExactNames = contractOnly.exactNames();
            workingSummary = contractOnly.summary();
        }

        return assembleRevisedPlanDeterministic(
                baselineProposal, workingExactNames, workingSummary,
                route.removeSteps(), route.reorderMoves(),
                splitResults, modifyResults, placedAdditions);
    }

    private GuidanceRoute routeUserGuidance(
            String fullUnderstanding,
            String editTargetsManifest,
            String readOnlyContextBlock,
            String deferredIndexBlock,
            SharedContract baselineProposal,
            String latestGuidance,
            List<Utils.ManifestEntry> manifestItems,
            String plannedOnlyContext) {

        String sysPrompt = """
            Analyze LATEST USER GUIDANCE against CURRENT PLAN (an UNEXECUTED draft — ZERO steps have been applied to disk yet) and determine how to revise the plan thoroughly.
            CRITICAL RULES:
            - UNEXECUTED DRAFT RULE: Nothing in CURRENT PLAN exists on disk yet. If LATEST USER GUIDANCE asks to modify, adjust, rename, or replace a calculation, field, control, or method that was introduced by an existing draft step in CURRENT PLAN, route that existing draft step to `MODIFY <step>` so its insertion GOAL is rewritten directly (do NOT create a new `MODIFY` task via ADD_GUIDANCE for a symbol in PLANNED-ONLY SYMBOLS).
            - CONSERVATIVE KEEP LOCKING: Only put a step in `KEEP_STEPS` when it is 100% orthogonal to LATEST USER GUIDANCE (no shared symbols, state, data flow, or ordering dependency). When in doubt, do NOT lock it as KEEP — either route it to MODIFY/SPLIT or set `FULL_REPLAN: YES`.
            - FULL_REPLAN: Set `FULL_REPLAN: YES` whenever LATEST USER GUIDANCE changes overall behavior/design, spans multiple steps, alters cross-step data flow, or cannot be cleanly isolated to 1-2 steps.
            - REMOVE: Step numbers explicitly dropped/deleted by LATEST USER GUIDANCE.
            - REORDER: Explicit moves in format `MOVE <step> BEFORE <otherStep>` or `MOVE <step> AFTER <otherStep>`.
            - SPLIT: When a step should be divided into 2+ steps:
              `SPLIT <step> | PART 1: <location hint> => <sub-goal> || PART 2: <location hint> => <sub-goal>`
            - MODIFY: When an existing draft step needs updating to satisfy LATEST USER GUIDANCE:
              `MODIFY <step> | LOCATION: <new location hint or SAME> | GUIDANCE: <full guidance affecting this step>`
            - INSPECT_SYMBOLS: Comma-separated exact existing symbol names from PRIMARY EDIT TARGETS / READ-ONLY CONTEXT / OTHER AVAILABLE SYMBOLS that need inspection for new steps, or NONE.
            - ADD_GUIDANCE: Guidance ONLY for genuinely brand-new steps targeting existing on-disk symbols, or NONE.
            - CONTRACT_CHANGED: YES if EXACT_NAMES or CONTRACT_SUMMARY needs updating to reflect LATEST USER GUIDANCE; otherwise NO.
            - Output plain text ONLY (no ** bold or ### headings):
            THOUGHT: <step-by-step analysis of how LATEST USER GUIDANCE affects each draft step and the overall design>
            FULL_REPLAN: <YES | NO>
            KEEP_STEPS: <comma-separated strictly orthogonal step numbers, or NONE>
            REMOVE_STEPS: <comma-separated step numbers, or NONE>
            REORDER: <semicolon-separated `MOVE <a> BEFORE|AFTER <b>`, or NONE>
            SPLIT_OPS:
            - SPLIT <step> | PART 1: <location hint> => <sub-goal> || PART 2: <location hint> => <sub-goal>
            (or NONE)
            MODIFY_OPS:
            - MODIFY <step> | LOCATION: <location hint or SAME> | GUIDANCE: <guidance for this step>
            (or NONE)
            INSPECT_SYMBOLS: <comma-separated existing symbol names, or NONE>
            ADD_GUIDANCE: <new-step / inspection guidance, or NONE>
            CONTRACT_CHANGED: <YES | NO>
            CONTRACT_GUIDANCE: <what changed in EXACT_NAMES or CONTRACT_SUMMARY, or NONE>
            """;

        String compactIndex = Utils.buildCompactManifestIndex(manifestItems);
        StringBuilder promptSb = new StringBuilder();
        promptSb.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY) ===\n").append(latestGuidance).append("\n\n");
        promptSb.append("=== APPROVED UNDERSTANDING ===\n").append(fullUnderstanding).append("\n\n");
        promptSb.append("=== CURRENT PLAN (UNEXECUTED DRAFT — NUMBERED 1..").append(baselineProposal.tasks().size()).append(") ===\n")
                .append("EXACT_NAMES: ").append(baselineProposal.exactNames()).append("\n")
                .append("CONTRACT_SUMMARY: ").append(baselineProposal.summary()).append("\n")
                .append(formatTasksNumbered(baselineProposal.tasks())).append("\n\n");
        if (!plannedOnlyContext.isBlank()) {
            promptSb.append(plannedOnlyContext).append("\n\n");
        }

        StringBuilder withSiftedItems = new StringBuilder(promptSb);
        withSiftedItems.append("=== PRIMARY EDIT TARGETS (EXISTING SYMBOLS ON DISK — FULL SUMMARIES) ===\n")
                       .append(editTargetsManifest.isBlank() ? "(None)" : editTargetsManifest).append("\n\n");
        if (!readOnlyContextBlock.isBlank()) {
            withSiftedItems.append("=== READ-ONLY CONTEXT ITEMS ===\n").append(readOnlyContextBlock).append("\n\n");
        }
        if (!deferredIndexBlock.isBlank()) {
            withSiftedItems.append("=== OTHER AVAILABLE SYMBOLS ON DISK (COMPACT INDEX) ===\n").append(deferredIndexBlock).append("\n");
        }

        String withCompactManifest = promptSb + "=== RELEVANT ITEMS INDEX ===\n"
                + (compactIndex.isBlank() ? "(None)" : compactIndex);

        String userPrompt = !llamaClient.wouldExceedContextBudget(sysPrompt, withSiftedItems.toString())
                ? withSiftedItems.toString()
                : withCompactManifest;

        try {
            String raw = callThinkTracked(sysPrompt, userPrompt);
            return parseGuidanceRoute(raw, baselineProposal, manifestItems, latestGuidance);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return new GuidanceRoute(true, Collections.emptySet(), Collections.emptySet(),
                    Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap(),
                    Collections.emptyList(), "", false, "");
        }
    }

    private GuidanceRoute parseGuidanceRoute(
            String raw,
            SharedContract baselineProposal,
            List<Utils.ManifestEntry> manifestItems,
            String latestGuidance) {

        String norm = stripMarkdownLabels(raw);
        Set<Integer> validSteps = new LinkedHashSet<>();
        for (PlannedTask t : baselineProposal.tasks()) validSteps.add(t.stepNumber());

        boolean fullReplan = extractField(norm, "FULL_REPLAN:").toUpperCase(Locale.ROOT).startsWith("YES");
        String keepRaw = extractField(norm, "KEEP_STEPS:");
        Set<Integer> removeSteps = Utils.parseIntSet(extractField(norm, "REMOVE_STEPS:"), validSteps);

        List<ReorderMove> reorderMoves = new ArrayList<>();
        String reorderRaw = extractField(norm, "REORDER:");
        if (!reorderRaw.isBlank() && !reorderRaw.equalsIgnoreCase("NONE")) {
            Matcher rm = REORDER_PATTERN.matcher(reorderRaw);
            while (rm.find()) {
                int step = Integer.parseInt(rm.group(1) != null ? rm.group(1) : rm.group(4));
                String dir = rm.group(2) != null ? rm.group(2) : rm.group(5);
                int ref = Integer.parseInt(rm.group(3) != null ? rm.group(3) : rm.group(6));
                if (validSteps.contains(step) && validSteps.contains(ref) && step != ref) {
                    reorderMoves.add(new ReorderMove(step, "BEFORE".equalsIgnoreCase(dir), ref));
                }
            }
        }

        Map<Integer, SplitOp> splitOps = new LinkedHashMap<>();
        String splitBlock = Utils.extractSectionBounded(norm, "SPLIT_OPS:",
                List.of("MODIFY_OPS:", "INSPECT_SYMBOLS:", "ADD_GUIDANCE:", "CONTRACT_CHANGED:"));
        for (String line : splitBlock.split("\\r?\\n")) {
            String t = line.trim().replaceFirst("^[-*•]\\s*", "");
            if (t.isEmpty() || t.equalsIgnoreCase("NONE")) continue;
            Matcher sm = Pattern.compile("(?i)^SPLIT\\s+(?:STEP\\s*)?(\\d+)\\s*\\|(.+)$").matcher(t);
            if (!sm.find()) continue;
            int step = Integer.parseInt(sm.group(1));
            if (!validSteps.contains(step)) continue;
            String partsBody = sm.group(2).trim()
                    .replaceFirst("(?i)^COMPLEX\\s*:\\s*(?:YES|NO)\\s*\\|\\s*", "").trim();

            List<SplitPartSpec> parts = new ArrayList<>();
            for (String seg : partsBody.split("\\|\\|")) {
                String s = seg.trim().replaceFirst("(?i)^PART\\s*\\d+\\s*:\\s*", "").trim();
                if (s.isEmpty()) continue;
                int arrow = s.indexOf("=>");
                if (arrow != -1) {
                    parts.add(new SplitPartSpec(s.substring(0, arrow).trim(), s.substring(arrow + 2).trim()));
                } else {
                    parts.add(new SplitPartSpec("", s));
                }
            }
            if (parts.size() >= 2) {
                splitOps.put(step, new SplitOp(step, parts));
            }
        }

        Map<Integer, ModifyOp> modifyOps = new LinkedHashMap<>();
        String modifyBlock = Utils.extractSectionBounded(norm, "MODIFY_OPS:",
                List.of("INSPECT_SYMBOLS:", "ADD_GUIDANCE:", "CONTRACT_CHANGED:"));
        for (String line : modifyBlock.split("\\r?\\n")) {
            String t = line.trim().replaceFirst("^[-*•]\\s*", "");
            if (t.isEmpty() || t.equalsIgnoreCase("NONE")) continue;
            Matcher mm = Pattern.compile("(?i)^MODIFY\\s+(?:STEP\\s*)?(\\d+)\\s*\\|(.+)$").matcher(t);
            if (!mm.find()) continue;
            int step = Integer.parseInt(mm.group(1));
            if (!validSteps.contains(step) || splitOps.containsKey(step) || removeSteps.contains(step)) continue;
            String rest = mm.group(2).trim();

            String locHint = "";
            Matcher lm = Pattern.compile("(?i)LOCATION\\s*:\\s*([^|]+)").matcher(rest);
            if (lm.find()) {
                String lv = lm.group(1).trim();
                if (!lv.equalsIgnoreCase("SAME") && !lv.equalsIgnoreCase("NONE")) {
                    locHint = lv;
                }
            }
            String guid = "";
            Matcher gm = Pattern.compile("(?i)GUIDANCE\\s*:\\s*(.+)$").matcher(rest);
            if (gm.find()) {
                guid = gm.group(1).trim();
            }
            if (guid.isBlank()) guid = latestGuidance;
            modifyOps.put(step, new ModifyOp(step, locHint, guid));
        }

        List<String> inspectSymbols = new ArrayList<>();
        String inspectRaw = extractField(norm, "INSPECT_SYMBOLS:");
        if (!inspectRaw.isBlank() && !inspectRaw.equalsIgnoreCase("NONE")) {
            for (String tok : inspectRaw.split(",")) {
                String s = tok.trim();
                if (!s.isEmpty() && !s.equalsIgnoreCase("NONE")) inspectSymbols.add(s);
            }
        }

        Set<String> currentPlanTargetsLower = new HashSet<>();
        for (PlannedTask t : baselineProposal.tasks()) {
            currentPlanTargetsLower.add(Utils.extractBareIdentifier(t.targetName()).toLowerCase(Locale.ROOT));
        }
        for (Utils.ManifestEntry item : manifestItems) {
            if (item.bareName().length() < 4) continue;
            if (currentPlanTargetsLower.contains(item.bareName().toLowerCase(Locale.ROOT))) continue;
            if (Utils.containsWholeIdentifier(latestGuidance, item.bareName(), true)
                    && !Utils.containsIgnoreCase(inspectSymbols, item.bareName())) {
                inspectSymbols.add(item.name());
            }
        }

        String addGuidance = Utils.extractSectionBounded(norm, "ADD_GUIDANCE:",
                List.of("CONTRACT_CHANGED:", "CONTRACT_GUIDANCE:"));
        if (addGuidance.equalsIgnoreCase("NONE")) addGuidance = "";
        if (!inspectSymbols.isEmpty() && addGuidance.isBlank()) {
            addGuidance = latestGuidance;
        }

        boolean contractChanged = extractField(norm, "CONTRACT_CHANGED:").toUpperCase(Locale.ROOT).startsWith("YES");
        String contractGuidance = extractBlockAfter(norm, "CONTRACT_GUIDANCE:");
        if (contractGuidance.equalsIgnoreCase("NONE")) contractGuidance = "";

        if (!fullReplan && !keepRaw.isBlank()) {
            Set<Integer> routerKeep;
            if (keepRaw.equalsIgnoreCase("ALL")) {
                routerKeep = new LinkedHashSet<>(validSteps);
            } else if (keepRaw.equalsIgnoreCase("NONE")) {
                routerKeep = Collections.emptySet();
            } else {
                routerKeep = Utils.parseIntSet(keepRaw, validSteps);
            }
            Set<Integer> uncovered = new LinkedHashSet<>(validSteps);
            uncovered.removeAll(routerKeep);
            uncovered.removeAll(removeSteps);
            uncovered.removeAll(splitOps.keySet());
            uncovered.removeAll(modifyOps.keySet());
            if (!uncovered.isEmpty()) {
                fullReplan = true;
            }
        }

        Set<Integer> keepSteps = new LinkedHashSet<>(validSteps);
        keepSteps.removeAll(removeSteps);
        keepSteps.removeAll(splitOps.keySet());
        keepSteps.removeAll(modifyOps.keySet());

        return new GuidanceRoute(
                fullReplan, keepSteps, removeSteps, reorderMoves,
                splitOps, modifyOps, inspectSymbols, addGuidance,
                contractChanged, contractGuidance);
    }

    // =========================================================================
    // SCOPED PER-STEP SPLIT & MODIFY (INDEPENDENT ANCHORS + THINK REASONING)
    // =========================================================================

    private List<PlannedTask> executeScopedSplitStep(
            PlannedTask origTask,
            SplitOp splitOp,
            SharedContract baseline,
            List<Utils.ManifestEntry> manifestItems,
            List<OversizedAnchorCatalog> allOversizedCatalogs,
            String allowedTargetsContext,
            String plannedOnlyContext,
            String overallGuidance) {

        StringBuilder candidateAnchorsPerPart = new StringBuilder();
        for (int i = 0; i < splitOp.parts().size(); i++) {
            SplitPartSpec part = splitOp.parts().get(i);
            String query = (part.locationHint() + " " + part.subGoal()).trim();
            List<String> anchors = findTargetedAnchorsForHint(
                    origTask.file(), origTask.targetName(), query, manifestItems, allOversizedCatalogs);
            candidateAnchorsPerPart.append(String.format("PART %d (Location Hint: %s | Sub-Goal: %s):%n",
                    i + 1, part.locationHint().isBlank() ? "(same/unspecified)" : part.locationHint(), part.subGoal()));
            if (anchors.isEmpty()) {
                candidateAnchorsPerPart.append("  (No specific oversized anchor matched — use an existing symbol from ALLOWED EXISTING TARGETS or exact statement anchor)\n");
            } else {
                for (String a : anchors) {
                    candidateAnchorsPerPart.append("  - ").append(a).append("\n");
                }
            }
        }

        String fullSummaryCtx = collectFullManifestContextForSymbols(
                manifestItems, origTask.file(), Set.of(origTask.targetName()), overallGuidance);

        String sysPrompt = """
            Split ONE unexecuted draft task into the requested sequential parts cleanly, placing each part at its requested code location.
            CRITICAL RULES:
            - PRECEDENCE ORDER: USER GUIDANCE > ORIGINAL STEP > existing file conventions (allow any explicit formatting/reorganization requested by USER GUIDANCE).
            - UNEXECUTED DRAFT RULE: ORIGINAL STEP has NOT been executed on disk yet — workspace files are completely unmodified. Write every split part so it applies directly to the unmodified file on disk.
            - PARTITION CLEANLY: Apply USER GUIDANCE completely and move every relevant clause from ORIGINAL STEP into the appropriate part with ZERO overlap/duplication and ZERO dropped details.
            - CONCRETE BEHAVIOR & EDIT STRATEGY: For any `FUNCTION` part, state explicit Trigger -> Affected Target(s) -> Effect behavior and whether to modify an existing function in-place (`MODIFY`) vs. create a new one (`INSERT_AFTER`).
            - DISTINCT LOCATIONS: When the parts target different code locations, pick the exact matching `LINE <n> :: ...` anchor (or existing symbol TARGET) for EACH part from CANDIDATE ANCHORS PER PART.
            - TARGET MUST BE ON DISK: Choose TARGET strictly from ALLOWED EXISTING TARGETS (never invent a symbol or pick one from PLANNED-ONLY SYMBOLS).
            - Class field declarations MUST target existing `VARIABLE` fields outside methods (never inside `InitializeComponent` or any method).
            - No wildcards (`_*`, `etc.`, `...`), no C# code, no Markdown bold/headings.
            Output strictly in this plain-text format:
            THOUGHT: <concise clause partitioning and anchor choice for each part>
            1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear explicit edit description>
            """;

        StringBuilder promptSb = new StringBuilder();
        promptSb.append("=== GLOBAL CONSTRAINTS (REFERENCE) ===\n")
                .append("EXACT_NAMES: ").append(baseline.exactNames()).append("\n")
                .append("CONTRACT_SUMMARY: ").append(baseline.summary()).append("\n\n")
                .append("=== ORIGINAL UNEXECUTED DRAFT STEP ").append(origTask.stepNumber()).append(" TO SPLIT ===\n")
                .append(formatTasksNumbered(List.of(origTask))).append("\n\n")
                .append("=== USER GUIDANCE FOR THIS SPLIT ===\n").append(overallGuidance).append("\n\n");
        if (plannedOnlyContext != null && !plannedOnlyContext.isBlank()) {
            promptSb.append(plannedOnlyContext).append("\n\n");
        }
        if (allowedTargetsContext != null && !allowedTargetsContext.isBlank()) {
            promptSb.append(allowedTargetsContext).append("\n\n");
        }
        promptSb.append("=== CANDIDATE ANCHORS PER PART ===\n").append(candidateAnchorsPerPart).append("\n");
        if (!fullSummaryCtx.isBlank()) {
            promptSb.append("=== RELEVANT VERBATIM ITEM SUMMARIES ===\n").append(fullSummaryCtx).append("\n");
        }

        String basePrompt = promptSb.toString();
        System.out.printf("  [Stage 3 Split Step %d] Splitting into %d part(s) (think)...%n",
                origTask.stepNumber(), splitOp.parts().size());

        String raw = callThinkTracked(sysPrompt, basePrompt);
        List<PlannedTask> produced = parsePlannedTasks(stripMarkdownLabels(raw), origTask.stepNumber());
        String validationErr = validateScopedOperationResult(produced, true, splitOp.parts().size());

        if (!validationErr.isBlank()) {
            System.out.printf("  [Stage 3 Split Step %d] 0-LLM check flagged (%s) — retrying once with fix hint (think)...%n",
                    origTask.stepNumber(), validationErr);
            String retryPrompt = basePrompt + "\n=== DETERMINISTIC CHECK ERROR (FIX THIS) ===\n" + validationErr;
            String retryRaw = callThinkTracked(sysPrompt, retryPrompt);
            List<PlannedTask> retryProduced = parsePlannedTasks(stripMarkdownLabels(retryRaw), origTask.stepNumber());
            if (!retryProduced.isEmpty()) {
                produced = retryProduced;
            }
        }

        if (produced.isEmpty()) {
            return List.of(origTask);
        }
        return produced;
    }

    private PlannedTask executeScopedModifyStep(
            PlannedTask origTask,
            ModifyOp modOp,
            SharedContract baseline,
            List<Utils.ManifestEntry> manifestItems,
            List<OversizedAnchorCatalog> allOversizedCatalogs,
            String allowedTargetsContext,
            String plannedOnlyContext,
            String overallGuidance) {

        String locQuery = modOp.locationHint().isBlank() ? modOp.guidance() : (modOp.locationHint() + " " + modOp.guidance());
        List<String> candidateAnchors = modOp.locationHint().isBlank()
                ? Collections.emptyList()
                : findTargetedAnchorsForHint(origTask.file(), origTask.targetName(), locQuery, manifestItems, allOversizedCatalogs);

        String fullSummaryCtx = collectFullManifestContextForSymbols(
                manifestItems, origTask.file(), Set.of(origTask.targetName()), modOp.guidance());

        String sysPrompt = """
            Rewrite this draft task to thoroughly apply USER GUIDANCE.
            CRITICAL RULES:
            - PRECEDENCE ORDER: USER GUIDANCE > ORIGINAL STEP > existing file conventions (fully apply any requested formatting/structural changes or overrides to prior rules).
            - UNEXECUTED DRAFT RULE: ORIGINAL STEP has NOT been executed on disk yet — workspace files are completely unmodified.
              * If USER GUIDANCE asks to modify, adjust, or replace a calculation, field, control, or method that ORIGINAL STEP was adding/inserting, keep ORIGINAL STEP's insertion action (`INSERT_AFTER` / `INSERT_BEFORE` on its existing on-disk TARGET) and rewrite GOAL so it inserts the updated version directly. NEVER switch ACTION to `MODIFY` targeting a symbol that does not exist on disk yet.
            - CONCRETE BEHAVIOR & EDIT STRATEGY: For `FUNCTION` tasks, state concrete Trigger -> Affected Target(s) -> Effect behavior (e.g., whether an action affects only `sender` vs. all paired/related targets) and explicitly specify modifying the existing function in-place (`MODIFY`) vs. creating a new function (`INSERT_AFTER`). Never create cloned/duplicate functions unless requested.
            - FULL GUIDANCE AUTHORITY: Apply USER GUIDANCE completely, replacing any contradicted clauses in ORIGINAL STEP. You MAY update ACTION, TYPE, TARGET, ANCHOR, DEPS, and GOAL whenever USER GUIDANCE changes how or where the edit should occur.
            - TARGET MUST BE ON DISK: TARGET must ALWAYS be an existing C# symbol on disk from ALLOWED EXISTING TARGETS (never a symbol from PLANNED-ONLY SYMBOLS).
            - Class field declarations MUST target existing `VARIABLE` fields outside methods (never inside `InitializeComponent` or any method).
            - No wildcards (`_*`, `etc.`, `...`), no C# code, no Markdown bold/headings.
            Output strictly in this plain-text format:
            THOUGHT: <concise reasoning on how USER GUIDANCE reshapes this unexecuted draft step>
            1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete updated edit description>
            """;

        StringBuilder prompt = new StringBuilder();
        prompt.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY) ===\n").append(overallGuidance).append("\n\n")
              .append("=== SPECIFIC GUIDANCE FOR THIS STEP ===\n").append(modOp.guidance()).append("\n\n")
              .append("=== GLOBAL CONSTRAINTS (REFERENCE) ===\n")
              .append("EXACT_NAMES: ").append(baseline.exactNames()).append("\n")
              .append("CONTRACT_SUMMARY: ").append(baseline.summary()).append("\n\n")
              .append("=== ORIGINAL UNEXECUTED DRAFT STEP ").append(origTask.stepNumber()).append(" ===\n")
              .append(formatTasksNumbered(List.of(origTask))).append("\n\n");
        if (plannedOnlyContext != null && !plannedOnlyContext.isBlank()) {
            prompt.append(plannedOnlyContext).append("\n\n");
        }
        if (allowedTargetsContext != null && !allowedTargetsContext.isBlank()) {
            prompt.append(allowedTargetsContext).append("\n\n");
        }
        if (!candidateAnchors.isEmpty()) {
            prompt.append("=== CANDIDATE ANCHORS FOR NEW LOCATION ===\n");
            for (String a : candidateAnchors) prompt.append("- ").append(a).append("\n");
            prompt.append("\n");
        }
        if (!fullSummaryCtx.isBlank()) {
            prompt.append("=== RELEVANT VERBATIM ITEM SUMMARIES ===\n").append(fullSummaryCtx).append("\n");
        }

        System.out.printf("  [Stage 3 Modify Step %d] Rewriting step with guidance (think)...%n", origTask.stepNumber());

        String raw = callThinkTracked(sysPrompt, prompt.toString());
        List<PlannedTask> produced = parsePlannedTasks(stripMarkdownLabels(raw), origTask.stepNumber());
        String validationErr = validateScopedOperationResult(produced, false, 1);

        if (!validationErr.isBlank()) {
            System.out.printf("  [Stage 3 Modify Step %d] 0-LLM check flagged (%s) — retrying once with fix hint (think)...%n",
                    origTask.stepNumber(), validationErr);
            String retryPrompt = prompt + "\n=== DETERMINISTIC CHECK ERROR (FIX THIS) ===\n" + validationErr;
            String retryRaw = callThinkTracked(sysPrompt, retryPrompt);
            List<PlannedTask> retryProduced = parsePlannedTasks(stripMarkdownLabels(retryRaw), origTask.stepNumber());
            if (!retryProduced.isEmpty()) {
                produced = retryProduced;
            }
        }

        return produced.isEmpty() ? origTask : produced.get(0);
    }

    private String validateScopedOperationResult(List<PlannedTask> tasks, boolean isSplit, int expectedParts) {
        if (tasks == null || tasks.isEmpty()) {
            return "Output contained 0 parseable task lines.";
        }
        if (isSplit && tasks.size() < Math.max(2, expectedParts)) {
            return "Split produced only " + tasks.size() + " task(s); expected at least " + Math.max(2, expectedParts) + ".";
        }
        Set<String> seenLocations = new HashSet<>();
        Map<Path, CsStructuralParser.ParsedFile> parseCache = new HashMap<>();

        for (PlannedTask t : tasks) {
            if (ABBREVIATION_PATTERN.matcher(t.goal()).find()) {
                return "GOAL contains shorthand/wildcard ('etc.', '...', or '*').";
            }
            Path csFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE || !Files.exists(csFile)) {
                continue;
            }
            boolean hasAnchor = t.anchor() != null && !t.anchor().isBlank();
            DiffAndPatchManager.LiveLineSpan resolvedSpan;

            if (hasAnchor) {
                if (isCommentOnlyAnchor(t.anchor()) || isBareBraceAnchor(t.anchor())) {
                    return "Invalid comment or bare-brace anchor: '" + t.anchor() + "'.";
                }
                Optional<DiffAndPatchManager.AnchorResolution> res =
                        DiffAndPatchManager.resolveStaticSectionAnchorDetailed(
                                csFile, t.targetType(), t.targetName(), t.anchor(), t.suggestedAction(), t.goal());
                if (res.isEmpty()) {
                    return "Anchor '" + t.anchor() + "' does not exist in " + t.file() + ".";
                }
                if (res.get().ambiguous()) {
                    return "Anchor '" + t.anchor() + "' is ambiguous (" + res.get().detail() + ").";
                }
                resolvedSpan = res.get().span();
            } else {
                if ("SECTION".equalsIgnoreCase(t.targetType())) {
                    return "TYPE: SECTION requires a verified ANCHOR (cannot be NONE).";
                }
                Optional<DiffAndPatchManager.LiveLineSpan> sym =
                        DiffAndPatchManager.resolveLiveSymbolSpan(csFile, t.targetType(), t.targetName(), t.goal());
                if (sym.isEmpty()) {
                    return "TARGET '" + t.targetName() + "' does not exist in " + t.file() + ".";
                }
                resolvedSpan = sym.get();
            }

            if (isSplit) {
                String locKey = t.file().toLowerCase(Locale.ROOT) + "|" + t.suggestedAction()
                        + "|" + resolvedSpan.startLine() + "-" + resolvedSpan.endLine();
                if (!seenLocations.add(locKey)) {
                    return "Split parts collided on the exact same anchor/line (" + t.file()
                            + " Lines " + resolvedSpan.startLine() + "-" + resolvedSpan.endLine() + "). Pick distinct anchors for each part.";
                }
            }

            boolean isFieldGoal = "VARIABLE".equalsIgnoreCase(t.targetType())
                    || "FIELD".equalsIgnoreCase(t.targetType())
                    || FIELD_DECLARATION_GOAL_PATTERN.matcher(t.goal()).find();
            if (isFieldGoal) {
                String enclosing = findEnclosingMethodName(csFile, resolvedSpan.startLine(), parseCache);
                if (enclosing != null) {
                    return "Class field declaration cannot be placed inside method '" + enclosing + "'.";
                }
            }
        }
        return "";
    }

    // =========================================================================
    // INSPECT_AND_ADD (FULL VERBATIM SUMMARY + LIVE C# CODE INSPECTION -> THINK)
    // =========================================================================

    private InspectAddResult executeInspectAndAdd(
            String fullUnderstanding,
            SharedContract baseline,
            List<Utils.ManifestEntry> manifestItems,
            List<OversizedAnchorCatalog> allOversizedCatalogs,
            String allowedTargetsContext,
            String plannedOnlyContext,
            List<String> inspectSymbols,
            String addGuidance,
            String overallGuidance) throws IOException {

        System.out.printf("  [Stage 3 Inspect & Add] Reading live code & full summaries for %s (think)...%n",
                inspectSymbols.isEmpty() ? "requested new step(s)" : inspectSymbols);

        StringBuilder inspectedContext = new StringBuilder();

        for (String symReq : inspectSymbols) {
            Utils.ManifestEntry matched = Utils.findManifestEntryByName(manifestItems, symReq);
            if (matched == null) continue;

            inspectedContext.append("=== INSPECTED ITEM: ").append(matched.file())
                    .append(" :: ").append(matched.name())
                    .append(" (Lines ").append(matched.startLine()).append("-").append(matched.endLine()).append(") ===\n");
            inspectedContext.append("FULL SUMMARY ENTRY:\n").append(matched.fullLine()).append("\n");

            Path csFile = workspaceDir.resolve(matched.file()).toAbsolutePath().normalize();
            if (Files.exists(csFile)) {
                Optional<DiffAndPatchManager.LiveLineSpan> liveSpan =
                        DiffAndPatchManager.resolveLiveSymbolSpan(csFile, matched.type(), matched.name(), overallGuidance);
                int s = liveSpan.map(DiffAndPatchManager.LiveLineSpan::startLine).orElse(matched.startLine());
                int e = liveSpan.map(DiffAndPatchManager.LiveLineSpan::endLine).orElse(matched.endLine());
                int spanLen = e - s + 1;
                int maxLines = limits.getMaxInspectChunkLines();

                if (spanLen <= maxLines) {
                    inspectedContext.append("LIVE C# CODE (Lines ").append(s).append("-").append(e).append("):\n")
                            .append(readNumberedLinesSlice(csFile, s, e)).append("\n\n");
                } else {
                    List<String> landmarks = findTargetedAnchorsForHint(
                            matched.file(), matched.name(), overallGuidance + " " + addGuidance,
                            manifestItems, allOversizedCatalogs);
                    int headLen = Math.max(10, Math.min(25, maxLines / 3));
                    inspectedContext.append("LIVE C# CODE (Oversized: ").append(spanLen).append(" lines — head + relevant landmarks):\n")
                            .append(readNumberedLinesSlice(csFile, s, Math.min(e, s + headLen - 1))).append("\n");
                    if (!landmarks.isEmpty()) {
                        inspectedContext.append("MATCHING LANDMARKS:\n");
                        for (String lm : landmarks) inspectedContext.append("  - ").append(lm).append("\n");
                    }
                    inspectedContext.append("\n");
                }
            }
        }

        String sysPrompt = """
            Inspect the provided FULL SUMMARY ENTRIES and LIVE C# CODE and determine ONLY what brand-new tasks should be added to the existing plan to satisfy USER GUIDANCE (and APPROVED UNDERSTANDING).
            Rules:
            - PRECEDENCE ORDER: USER GUIDANCE > APPROVED UNDERSTANDING > existing file conventions (allow any explicit formatting/reorganization requested by USER GUIDANCE).
            - UNEXECUTED DRAFT RULE: ZERO steps from CURRENT PLAN have been executed on disk yet. Never emit a new task with `ACTION: MODIFY` targeting a symbol from PLANNED-ONLY SYMBOLS; if guidance asks to modify something introduced by an existing draft step, emit `NEW_TASKS: NONE` (that draft step is updated directly).
            - CONCRETE BEHAVIOR & EDIT STRATEGY: For any `FUNCTION` task, state concrete Trigger -> Affected Target(s) -> Effect behavior (e.g., whether an action affects only `sender` vs. all paired/related targets) and modify existing functions in-place (`ACTION: MODIFY`) instead of creating cloned/duplicate functions unless explicitly requested.
            - DO NOT repeat or rewrite existing steps in CURRENT PLAN (READ-ONLY). Output ONLY genuinely NEW tasks needed.
            - If inspecting a function shows NO code change is needed for it, omit it (do not invent unnecessary tasks).
            - Specify chronological placement for each new task via `PLACE: BEFORE_STEP <n>`, `PLACE: AFTER_STEP <n>`, or `PLACE: END` so producers always come before consumers.
            - TARGET MUST BE ON DISK: Every new task's TARGET must be an existing C# symbol from ALLOWED EXISTING TARGETS (or new file with ACTION: CREATE_FILE).
            - Output `EXACT_NAMES_ADD: NONE` and `CONTRACT_SUMMARY: UNCHANGED` unless the new tasks introduce new identifiers or change a global constraint.
            - No wildcards (`_*`, `etc.`, `...`), no C# code, no Markdown bold/headings.
            Output strictly in this plain-text format:
            THOUGHT: <concise inspection findings for each examined function>
            EXACT_NAMES_ADD: <comma-separated newly introduced identifiers, or NONE>
            CONTRACT_SUMMARY: <updated concise global constraints, or UNCHANGED>
            NEW_TASKS:
            1. PLACE: <BEFORE_STEP n | AFTER_STEP n | END> | ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear explicit edit description>
            (or NONE)
            """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("=== LATEST USER GUIDANCE ===\n").append(overallGuidance).append("\n");
        if (!addGuidance.isBlank() && !addGuidance.equals(overallGuidance)) {
            userPrompt.append("SPECIFIC INSPECTION/ADD FOCUS: ").append(addGuidance).append("\n");
        }
        userPrompt.append("\n=== APPROVED UNDERSTANDING (REFERENCE) ===\n").append(fullUnderstanding).append("\n\n");
        userPrompt.append("=== CURRENT PLAN (UNEXECUTED DRAFT — READ-ONLY, DO NOT DUPLICATE THESE) ===\n")
                  .append("EXACT_NAMES: ").append(baseline.exactNames()).append("\n")
                  .append("CONTRACT_SUMMARY: ").append(baseline.summary()).append("\n")
                  .append(formatTasksNumbered(baseline.tasks())).append("\n\n");
        if (plannedOnlyContext != null && !plannedOnlyContext.isBlank()) {
            userPrompt.append(plannedOnlyContext).append("\n\n");
        }
        if (allowedTargetsContext != null && !allowedTargetsContext.isBlank()) {
            userPrompt.append(allowedTargetsContext).append("\n\n");
        }
        if (!inspectedContext.isEmpty()) {
            userPrompt.append(inspectedContext);
        } else {
            userPrompt.append("=== RELEVANT ITEMS INDEX ===\n").append(Utils.buildCompactManifestIndex(manifestItems)).append("\n");
        }

        String response = callThinkTracked(sysPrompt, userPrompt.toString());
        String norm = stripMarkdownLabels(response);
        String addedNames = extractField(norm, "EXACT_NAMES_ADD:");
        if (addedNames.equalsIgnoreCase("NONE")) addedNames = "";
        String updatedSummary = Utils.extractSectionBounded(norm, "CONTRACT_SUMMARY:", List.of("NEW_TASKS:"));
        String newTasksBlock = extractBlockAfter(norm, "NEW_TASKS:");

        List<PlacedAddedTask> placed = parsePlacedAddedTasks(newTasksBlock);
        return new InspectAddResult(placed, addedNames, updatedSummary);
    }

    private SharedContract executeScopedContractUpdate(
            String currentExactNames,
            String currentSummary,
            String contractGuidance,
            List<PlannedTask> updatedOrAddedTasks,
            Set<Integer> removedSteps) {

        String sysPrompt = """
            Update EXACT_NAMES and CONTRACT_SUMMARY so they stay 100% consistent with USER GUIDANCE and the UPDATED / SPLIT / ADDED / REMOVED TASKS with ZERO contradictions.
            Rules:
            - Add any newly introduced or renamed identifiers appearing in UPDATED / SPLIT / ADDED TASKS to EXACT_NAMES, and remove any identifiers that were renamed away or dropped.
            - Replace any contradicted constraint in CONTRACT_SUMMARY cleanly.
            - Output `UNCHANGED` ONLY for a field that genuinely needs no update.
            - List every identifier explicitly (no wildcards like `_*`, no `etc.` or `...`).
            - Output plain text ONLY (no ** bold or ### headings):
            EXACT_NAMES: <complete updated comma-separated identifiers, or UNCHANGED>
            CONTRACT_SUMMARY: <complete updated global constraints, or UNCHANGED>
            """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("=== USER GUIDANCE ===\n").append(contractGuidance).append("\n\n")
                  .append("=== CURRENT EXACT_NAMES ===\n").append(currentExactNames).append("\n\n")
                  .append("=== CURRENT CONTRACT_SUMMARY ===\n").append(currentSummary).append("\n\n");
        if (updatedOrAddedTasks != null && !updatedOrAddedTasks.isEmpty()) {
            userPrompt.append("=== UPDATED / SPLIT / ADDED TASKS ===\n")
                      .append(formatTasksNumbered(updatedOrAddedTasks)).append("\n\n");
        }
        if (removedSteps != null && !removedSteps.isEmpty()) {
            userPrompt.append("=== REMOVED DRAFT STEPS ===\n").append(removedSteps).append("\n");
        }

        String raw = callThinkTracked(sysPrompt, userPrompt.toString());
        String norm = stripMarkdownLabels(raw);
        String nextNames = extractField(norm, "EXACT_NAMES:");
        String nextSummary = extractBlockAfter(norm, "CONTRACT_SUMMARY:");

        String resolvedNames = (nextNames.isBlank() || nextNames.equalsIgnoreCase("UNCHANGED")
                || ABBREVIATION_PATTERN.matcher(nextNames).find())
                ? currentExactNames : nextNames;
        String resolvedSummary = (nextSummary.isBlank() || nextSummary.equalsIgnoreCase("UNCHANGED"))
                ? currentSummary : nextSummary;
        return new SharedContract(resolvedNames, resolvedSummary, Collections.emptyList());
    }

    private AssemblyResult assembleRevisedPlanDeterministic(
            SharedContract baseline,
            String exactNames,
            String summary,
            Set<Integer> removeSteps,
            List<ReorderMove> reorderMoves,
            Map<Integer, List<PlannedTask>> splitResults,
            Map<Integer, PlannedTask> modifyResults,
            List<PlacedAddedTask> placedAdditions) {

        record TrackedEntry(int origStepNum, PlannedTask task) {}
        List<TrackedEntry> assembled = new ArrayList<>();

        for (PlannedTask orig : baseline.tasks()) {
            int s = orig.stepNumber();
            if (removeSteps.contains(s)) continue;
            if (splitResults.containsKey(s)) {
                for (PlannedTask part : splitResults.get(s)) {
                    assembled.add(new TrackedEntry(s, part));
                }
            } else if (modifyResults.containsKey(s)) {
                assembled.add(new TrackedEntry(s, modifyResults.get(s)));
            } else {
                assembled.add(new TrackedEntry(s, orig));
            }
        }

        for (ReorderMove mv : reorderMoves) {
            List<TrackedEntry> moving = new ArrayList<>();
            assembled.removeIf(e -> {
                if (e.origStepNum() == mv.stepNumber()) {
                    moving.add(e);
                    return true;
                }
                return false;
            });
            if (moving.isEmpty()) continue;

            int insertIdx = assembled.size();
            for (int i = 0; i < assembled.size(); i++) {
                if (assembled.get(i).origStepNum() == mv.referenceStep()) {
                    insertIdx = mv.before() ? i : (i + 1);
                    if (mv.before()) break;
                }
            }
            assembled.addAll(Math.max(0, Math.min(insertIdx, assembled.size())), moving);
        }

        for (PlacedAddedTask add : placedAdditions) {
            if (add.anchorStepNumber() <= 0) {
                assembled.add(new TrackedEntry(-1, add.task()));
                continue;
            }
            int insertIdx = assembled.size();
            for (int i = 0; i < assembled.size(); i++) {
                if (assembled.get(i).origStepNum() == add.anchorStepNumber()) {
                    insertIdx = add.insertBefore() ? i : (i + 1);
                    if (add.insertBefore()) break;
                }
            }
            assembled.add(Math.max(0, Math.min(insertIdx, assembled.size())), new TrackedEntry(-1, add.task()));
        }

        List<PlannedTask> renumbered = new ArrayList<>(assembled.size());
        Map<Integer, List<Integer>> splitOriginMap = new LinkedHashMap<>();
        int stepNum = 1;
        for (TrackedEntry entry : assembled) {
            PlannedTask t = entry.task();
            PlannedTask renum = new PlannedTask(
                    stepNum, t.suggestedAction(), t.file(), t.targetType(),
                    t.targetName(), t.anchor(), t.dependencies(), t.goal());
            renumbered.add(renum);
            if (entry.origStepNum() > 0 && splitResults.containsKey(entry.origStepNum())) {
                splitOriginMap.computeIfAbsent(entry.origStepNum(), k -> new ArrayList<>()).add(stepNum);
            }
            stepNum++;
        }

        return new AssemblyResult(new SharedContract(exactNames, summary, renumbered), splitOriginMap);
    }

    // =========================================================================
    // WHITELIST, PLANNED-ONLY MAP & INDEPENDENT PER-HINT ANCHOR LOOKUP
    // =========================================================================

    private String buildAllowedExistingTargetsContext(List<Utils.ManifestEntry> manifestItems) {
        if (manifestItems == null || manifestItems.isEmpty()) {
            return "";
        }
        Map<String, List<String>> byFile = new LinkedHashMap<>();
        for (Utils.ManifestEntry item : manifestItems) {
            String label = String.format("%s (%s, Lines %d-%d)",
                    item.name(), item.type(), item.startLine(), item.endLine());
            List<String> list = byFile.computeIfAbsent(item.file(), k -> new ArrayList<>());
            if (!list.contains(label)) {
                list.add(label);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("=== ALLOWED EXISTING TARGETS ON DISK (VALID TARGET SYMBOLS) ===\n");
        for (var entry : byFile.entrySet()) {
            sb.append("- ").append(entry.getKey()).append(": ")
              .append(String.join(", ", entry.getValue())).append("\n");
        }
        return sb.toString().trim();
    }

    private String buildPlannedOnlySymbolsContext(SharedContract baselinePlan, String extraExactNames) {
        if (baselinePlan == null || baselinePlan.tasks().isEmpty()) {
            return "";
        }
        Set<String> candidateSyms = new LinkedHashSet<>();
        candidateSyms.addAll(Utils.parseExactNameTokens(baselinePlan.exactNames()));
        candidateSyms.addAll(Utils.parseExactNameTokens(extraExactNames));
        if (candidateSyms.isEmpty()) {
            return "";
        }

        Map<String, String> diskTextByFileLower = new HashMap<>();
        for (PlannedTask t : baselinePlan.tasks()) {
            String fl = t.file().toLowerCase(Locale.ROOT);
            if (diskTextByFileLower.containsKey(fl)) continue;
            Path p = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
            if (Files.exists(p)) {
                try {
                    diskTextByFileLower.put(fl, Files.readString(p));
                } catch (IOException e) {
                    diskTextByFileLower.put(fl, "");
                }
            } else {
                diskTextByFileLower.put(fl, "");
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String sym : candidateSyms) {
            if (sym.length() < 3) continue;
            Pattern symPat = Utils.wholeIdentifierPattern(sym, false);
            boolean existsOnDisk = false;
            for (String text : diskTextByFileLower.values()) {
                if (!text.isEmpty() && symPat.matcher(text).find()) {
                    existsOnDisk = true;
                    break;
                }
            }
            if (existsOnDisk) continue;

            PlannedTask producer = null;
            int bestScore = 0;
            for (PlannedTask t : baselinePlan.tasks()) {
                int score = scoreSymbolProducerStep(t, sym, symPat);
                if (score > bestScore) {
                    bestScore = score;
                    producer = t;
                }
            }
            if (producer == null) {
                for (PlannedTask t : baselinePlan.tasks()) {
                    if (t.goal() != null && symPat.matcher(t.goal()).find()) {
                        producer = t;
                        break;
                    }
                }
            }

            if (producer != null) {
                sb.append(String.format(
                        "- %s: NOT ON DISK YET (introduced by unexecuted Draft Step %d in %s via %s %s). FORBIDDEN in TARGET; to modify %s, update Draft Step %d's GOAL directly (keeping its existing on-disk TARGET).%n",
                        sym, producer.stepNumber(), producer.file(),
                        producer.suggestedAction(), producer.targetName(), sym, producer.stepNumber()));
            } else {
                sb.append(String.format(
                        "- %s: NOT ON DISK YET (planned new identifier). FORBIDDEN in TARGET; use INSERT_AFTER/INSERT_BEFORE on an existing symbol on disk.%n",
                        sym));
            }
        }

        if (sb.isEmpty()) {
            return "";
        }
        return "=== PLANNED-ONLY SYMBOLS (NOT ON DISK — FORBIDDEN IN TARGET) ===\n" + sb.toString().trim();
    }

    private List<String> findTargetedAnchorsForHint(
            String fileName,
            String targetName,
            String hintQuery,
            List<Utils.ManifestEntry> manifestItems,
            List<OversizedAnchorCatalog> oversizedCatalogs) {

        List<String> candidates = new ArrayList<>();
        String q = hintQuery == null ? "" : hintQuery.trim();
        if (q.isEmpty()) return candidates;

        List<OversizedAnchorCatalog> relevantCats = new ArrayList<>();
        for (OversizedAnchorCatalog cat : oversizedCatalogs) {
            boolean sameFile = cat.file().equalsIgnoreCase(fileName);
            boolean namedInHint = Utils.containsWholeIdentifier(q, cat.symbolName(), true);
            if (sameFile || namedInHint) {
                relevantCats.add(cat);
            }
        }

        List<String> hintTokens = extractHintTokens(q);

        for (OversizedAnchorCatalog cat : relevantCats) {
            List<String> detHits = new ArrayList<>();
            for (String lm : cat.allLandmarks()) {
                String lowerLm = lm.toLowerCase(Locale.ROOT);
                for (String tok : hintTokens) {
                    if (lowerLm.contains(tok)) {
                        detHits.add(lm);
                        break;
                    }
                }
            }
            if (!detHits.isEmpty() && detHits.size() <= activeMaxLandmarksPerChunk) {
                for (String h : detHits) {
                    candidates.add("[" + cat.file() + " :: " + cat.symbolName() + "] " + h);
                }
                continue;
            }
            List<String> sourcePool = detHits.isEmpty() ? cat.allLandmarks() : detHits;
            List<List<String>> chunks = DiffAndPatchManager.chunkLandmarks(
                    sourcePool, activeMaxLandmarksPerChunk, activeMaxSectionAnchorChunkChars);
            List<String> searched = searchRemainingLandmarksLossless(
                    cat, chunks, "=== TARGET LOCATION HINT ===\n" + q, true);
            for (String h : searched) {
                candidates.add("[" + cat.file() + " :: " + cat.symbolName() + "] " + h);
            }
        }

        for (Utils.ManifestEntry item : manifestItems) {
            if (item.bareName().length() < 3) continue;
            if (Utils.containsWholeIdentifier(q, item.bareName(), true)) {
                String label = String.format("SYMBOL %s :: %s (%s, Lines %d-%d)",
                        item.file(), item.name(), item.type(), item.startLine(), item.endLine());
                if (!candidates.contains(label)) {
                    candidates.add(label);
                }
            }
        }

        return candidates;
    }

    private List<String> extractHintTokens(String hint) {
        List<String> tokens = new ArrayList<>();
        if (hint == null || hint.isBlank()) return tokens;
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{2,}").matcher(hint);
        while (m.find()) {
            String tok = m.group().toLowerCase(Locale.ROOT);
            if (!STOP_HINT_WORDS.contains(tok) && !tokens.contains(tok)) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

    // =========================================================================
    // DISPLAY-ONLY DETERMINISTIC 0-LLM OLD PLAN VS. NEW PLAN DIFF
    // =========================================================================

    private String formatDeterministicPlanDiff(
            SharedContract oldPlan,
            SharedContract newPlan,
            Map<Integer, List<Integer>> splitOriginMap) {

        StringBuilder sb = new StringBuilder();
        boolean anyDiff = Utils.appendExactNamesAndSummaryDiff(
                sb, oldPlan.exactNames(), newPlan.exactNames(),
                oldPlan.summary(), newPlan.summary(), true);

        Map<Integer, PlannedTask> newByStep = new LinkedHashMap<>();
        for (PlannedTask t : newPlan.tasks()) newByStep.put(t.stepNumber(), t);
        Set<Integer> matchedNewSteps = new HashSet<>();
        int unchangedCount = 0;

        if (splitOriginMap != null && !splitOriginMap.isEmpty()) {
            for (var entry : splitOriginMap.entrySet()) {
                int oldStepNum = entry.getKey();
                List<Integer> newStepNums = entry.getValue();
                PlannedTask oldTask = oldPlan.tasks().stream()
                        .filter(t -> t.stepNumber() == oldStepNum).findFirst().orElse(null);
                if (oldTask == null) continue;
                anyDiff = true;
                sb.append(String.format("[SPLIT] Old Step %d -> New Steps %s (%s :: %s):%n",
                        oldStepNum, newStepNums, oldTask.file(), oldTask.targetName()));
                sb.append("  - OLD: ").append(formatCompactTaskLine(oldTask)).append("\n");
                for (int ns : newStepNums) {
                    PlannedTask nt = newByStep.get(ns);
                    if (nt != null) {
                        matchedNewSteps.add(ns);
                        sb.append("  + NEW Step ").append(ns).append(": ").append(formatCompactTaskLine(nt)).append("\n");
                    }
                }
            }
        }

        for (PlannedTask oldTask : oldPlan.tasks()) {
            if (splitOriginMap != null && splitOriginMap.containsKey(oldTask.stepNumber())) continue;

            PlannedTask exactMatch = null;
            for (PlannedTask nt : newPlan.tasks()) {
                if (matchedNewSteps.contains(nt.stepNumber())) continue;
                if (Utils.tasksContentEqual(oldTask, nt)) {
                    exactMatch = nt;
                    break;
                }
            }
            if (exactMatch != null) {
                matchedNewSteps.add(exactMatch.stepNumber());
                unchangedCount++;
                continue;
            }

            PlannedTask modifiedMatch = null;
            for (PlannedTask nt : newPlan.tasks()) {
                if (matchedNewSteps.contains(nt.stepNumber())) continue;
                if (nt.file().equalsIgnoreCase(oldTask.file())
                        && nt.targetName().equalsIgnoreCase(oldTask.targetName())) {
                    modifiedMatch = nt;
                    break;
                }
            }
            if (modifiedMatch != null) {
                matchedNewSteps.add(modifiedMatch.stepNumber());
                anyDiff = true;
                sb.append(String.format("[MODIFIED] Step %d (was Step %d) %s :: %s:%n",
                        modifiedMatch.stepNumber(), oldTask.stepNumber(), modifiedMatch.file(), modifiedMatch.targetName()));
                Utils.appendFieldDiff(sb, "ACTION", oldTask.suggestedAction().name(), modifiedMatch.suggestedAction().name());
                Utils.appendFieldDiff(sb, "ANCHOR",
                        oldTask.anchor().isBlank() ? "NONE" : oldTask.anchor(),
                        modifiedMatch.anchor().isBlank() ? "NONE" : modifiedMatch.anchor());
                Utils.appendFieldDiff(sb, "DEPS",
                        oldTask.dependencies().isEmpty() ? "NONE" : String.join(", ", oldTask.dependencies()),
                        modifiedMatch.dependencies().isEmpty() ? "NONE" : String.join(", ", modifiedMatch.dependencies()));
                Utils.appendFieldDiff(sb, "GOAL", oldTask.goal(), modifiedMatch.goal());
            } else {
                anyDiff = true;
                sb.append(String.format("[REMOVED] Old Step %d: %s%n",
                        oldTask.stepNumber(), formatCompactTaskLine(oldTask)));
            }
        }

        for (PlannedTask nt : newPlan.tasks()) {
            if (matchedNewSteps.contains(nt.stepNumber())) continue;
            anyDiff = true;
            sb.append(String.format("[ADDED] New Step %d: %s%n",
                    nt.stepNumber(), formatCompactTaskLine(nt)));
        }

        if (!anyDiff) {
            return "(No differences vs. previous plan — " + unchangedCount + " unchanged step(s))";
        }
        if (unchangedCount > 0) {
            sb.append(String.format("(%d unchanged step(s) preserved verbatim)", unchangedCount));
        }
        return sb.toString().trim();
    }

    private String formatCompactTaskLine(PlannedTask t) {
        String anchor = t.anchor().isBlank() ? "" : (" | ANCHOR: " + t.anchor());
        return String.format("[%s] %s (%s: %s)%s — %s",
                t.suggestedAction(), t.file(), t.targetType(), t.targetName(), anchor, t.goal());
    }

    // =========================================================================
    // FULL VERBATIM SUMMARY CONTEXT & PLACED TASK PARSING HELPERS (0 LLM CALLS)
    // =========================================================================

    private String collectFullManifestContextForSymbols(
            List<Utils.ManifestEntry> items,
            String primaryFile,
            Set<String> targetNames,
            String guidanceText) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();
        for (Utils.ManifestEntry item : items) {
            boolean matchesTarget = false;
            for (String tn : targetNames) {
                if (item.bareName().equalsIgnoreCase(Utils.extractBareIdentifier(tn))) {
                    matchesTarget = true;
                    break;
                }
            }
            boolean mentionedInGuidance = item.bareName().length() >= 3
                    && Utils.containsWholeIdentifier(guidanceText, item.bareName(), true);
            if ((matchesTarget && item.file().equalsIgnoreCase(primaryFile)) || mentionedInGuidance) {
                if (seen.add(item.fullLine())) {
                    sb.append(item.fullLine()).append("\n");
                }
            }
        }
        return sb.toString().trim();
    }

    private List<PlacedAddedTask> parsePlacedAddedTasks(String rawBlock) {
        List<PlacedAddedTask> out = new ArrayList<>();
        if (rawBlock == null || rawBlock.isBlank() || rawBlock.trim().equalsIgnoreCase("NONE")) return out;

        for (String rawLine : rawBlock.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.equalsIgnoreCase("NONE") || !line.contains("|")) continue;
            int anchorStep = -1;
            boolean before = false;
            Matcher pm = Pattern.compile("(?i)PLACE\\s*:\\s*(BEFORE_STEP|AFTER_STEP|END)(?:\\s+(\\d+))?").matcher(line);
            if (pm.find()) {
                String dir = pm.group(1).toUpperCase(Locale.ROOT);
                if (!"END".equals(dir) && pm.group(2) != null) {
                    anchorStep = Integer.parseInt(pm.group(2));
                    before = "BEFORE_STEP".equals(dir);
                }
            }
            List<PlannedTask> parsed = parsePlannedTasks(line, 1);
            if (!parsed.isEmpty()) {
                out.add(new PlacedAddedTask(anchorStep, before, parsed.get(0)));
            }
        }
        return out;
    }
    // =========================================================================
    // DISPLAY & CHECKPOINTING
    // =========================================================================

    private void printProposedPlan(
            SharedContract contract,
            Map<Integer, String> resolvedLabels,
            String quickNotes,
            String displayDiff) {
        InteractionController.printDelimiter();
        if (displayDiff != null && !displayDiff.isBlank()) {
            System.out.println("[Changes vs. Previous Plan (Display-Only)]");
            System.out.println(displayDiff);
            System.out.println();
        }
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

    private void publishCheckpoint(
            String spotSummary,
            String cachedAnchorFocusKey,
            String oversizedSectionAnchors,
            SharedContract baselineProposal,
            String latestGuidance,
            PreviousPlanView previousView,
            int userIteration,
            boolean atGate,
            SharedContract displayedContract,
            Map<Integer, String> displayedLabels,
            String displayedNotes) {
        if (checkpointManager == null) return;
        Map<String, String> st = new LinkedHashMap<>();
        st.put("cachedAnchorFocusKey", cachedAnchorFocusKey == null ? "" : cachedAnchorFocusKey);
        st.put("oversizedSectionAnchors", oversizedSectionAnchors == null ? "" : oversizedSectionAnchors);
        st.put("latestGuidance", latestGuidance == null ? "" : latestGuidance);
        st.put("userIteration", String.valueOf(userIteration));
        st.put("forcedManifestSplitDepth", String.valueOf(forcedManifestSplitDepth));
        st.put("activeMaxLandmarksPerChunk", String.valueOf(activeMaxLandmarksPerChunk));
        st.put("activeMaxSectionAnchorChunkChars", String.valueOf(activeMaxSectionAnchorChunkChars));
        st.put("atGate", String.valueOf(atGate));

        encodeContract(st, "baseline_", baselineProposal);
        if (previousView != null) {
            encodeContract(st, "prev_", previousView.contract());
            st.put("prev_labels", StageCheckpointManager.encodeIntStringMap(previousView.resolvedLabels()));
            st.put("prev_notes", previousView.quickNotes() == null ? "" : previousView.quickNotes());
        }
        if (atGate && displayedContract != null) {
            encodeContract(st, "disp_", displayedContract);
            st.put("disp_labels", StageCheckpointManager.encodeIntStringMap(displayedLabels));
            st.put("disp_notes", displayedNotes == null ? "" : displayedNotes);
        }
        checkpointManager.updateLiveSnapshot(getStageNumber(), getStageName(), spotSummary, st);
    }

    private void encodeContract(Map<String, String> out, String prefix, SharedContract c) {
        if (c == null) return;
        out.put(prefix + "present", "true");
        out.put(prefix + "exactNames", c.exactNames() == null ? "NONE" : c.exactNames());
        out.put(prefix + "summary", c.summary() == null ? "" : c.summary());
        out.put(prefix + "tasks", formatTasksForStorage(c.tasks()));
    }

    private SharedContract decodeContract(Map<String, String> st, String prefix) {
        if (!StageCheckpointManager.parseBoolOrDefault(st.get(prefix + "present"), false)) {
            return null;
        }
        String exactNames = st.getOrDefault(prefix + "exactNames", "NONE");
        String summary = st.getOrDefault(prefix + "summary", "");
        List<PlannedTask> tasks = parsePlannedTasks(st.getOrDefault(prefix + "tasks", ""), 1);
        return new SharedContract(exactNames, summary, tasks);
    }

    // =========================================================================
    // LOSSLESS SECTION ANCHOR EXTRACTION & CHUNKED SEARCH
    // =========================================================================

    private List<OversizedAnchorCatalog> buildOversizedAnchorCatalogs(List<Utils.ManifestEntry> entries) {
        List<OversizedAnchorCatalog> catalogs = new ArrayList<>();
        if (entries == null || entries.isEmpty()) {
            return catalogs;
        }

        Set<String> relevantSymbolNames = new LinkedHashSet<>();
        for (Utils.ManifestEntry e : entries) {
            if (e.bareName().length() >= 3) {
                relevantSymbolNames.add(e.bareName());
            }
        }

        int maxSlice = limits.getMaxInspectChunkLines();
        for (Utils.ManifestEntry e : entries) {
            if ((e.endLine() - e.startLine() + 1) <= maxSlice) continue;
            Path csFile = workspaceDir.resolve(e.file()).toAbsolutePath().normalize();
            List<String> allLandmarks = DiffAndPatchManager.extractAllSectionLandmarks(csFile, e.startLine(), e.endLine());
            if (allLandmarks.isEmpty()) continue;

            Set<String> prioritySymbols = new LinkedHashSet<>(relevantSymbolNames);
            prioritySymbols.remove(e.bareName());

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
                    e.file(), e.name(), e.startLine(), e.endLine(),
                    allLandmarks, priority, remaining, overflowed));
        }
        return catalogs;
    }

    private List<OversizedAnchorCatalog> filterCatalogsForEntries(
            List<OversizedAnchorCatalog> allCatalogs,
            List<Utils.ManifestEntry> targetEntries) {
        if (allCatalogs == null || allCatalogs.isEmpty() || targetEntries == null || targetEntries.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> allowedKeys = new HashSet<>();
        for (Utils.ManifestEntry e : targetEntries) {
            allowedKeys.add(e.file().toLowerCase(Locale.ROOT) + "|" + e.name().toLowerCase(Locale.ROOT));
        }
        List<OversizedAnchorCatalog> filtered = new ArrayList<>();
        for (OversizedAnchorCatalog cat : allCatalogs) {
            String key = cat.file().toLowerCase(Locale.ROOT) + "|" + cat.symbolName().toLowerCase(Locale.ROOT);
            if (allowedKeys.contains(key)) {
                filtered.add(cat);
            }
        }
        return filtered;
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
        return "=== AVAILABLE SECTION ANCHORS FOR OVERSIZED EDIT TARGETS ===\n" + out.toString().trim();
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

            if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt)) {
                if (chunk.size() >= 2) {
                    int mid = chunk.size() / 2;
                    matches.addAll(searchRemainingLandmarksLossless(
                            cat, List.of(chunk.subList(0, mid), chunk.subList(mid, chunk.size())), focusText, isGuidedFocus));
                }
                continue;
            }

            try {
                String raw = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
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
                    String raw = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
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
            if (Utils.containsWholeIdentifier(lm, sym, false)) {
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
        Set<String> filesInSlice = extractFilesInBlock(manifestSlice);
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
        Set<String> filesInSlice = extractFilesInBlock(manifestSlice);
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
        return "=== AVAILABLE SECTION ANCHORS FOR OVERSIZED EDIT TARGETS ===\n" + out.toString().trim();
    }

    private String filterLineListByFiles(String block, Set<String> allowedFilesLower) {
        if (block == null || block.isBlank() || allowedFilesLower == null || allowedFilesLower.isEmpty()) {
            return "";
        }
        Pattern filePat = Pattern.compile("(?i)(?:FILE:\\s*|^-\\s*)([A-Za-z_][A-Za-z0-9_.-]*\\.cs)");
        StringBuilder out = new StringBuilder();
        for (String line : block.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("===")) continue;
            Matcher m = filePat.matcher(trimmed);
            if (m.find()) {
                String f = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
                if (allowedFilesLower.contains(f)) {
                    out.append(line).append('\n');
                }
            }
        }
        return out.toString().trim();
    }

    private String filterBracketedExcerptsByFiles(String excerptsBlock, Set<String> allowedFilesLower) {
        if (excerptsBlock == null || excerptsBlock.isBlank() || allowedFilesLower == null || allowedFilesLower.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean includeCurrent = false;
        Pattern secHeaderPat = Pattern.compile("^\\[([^:]+)::");
        for (String line : excerptsBlock.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("=== TARGETED LIVE C# EXCERPTS")) continue;
            Matcher sm = secHeaderPat.matcher(trimmed);
            if (sm.find()) {
                String f = ensureCsExtension(sm.group(1).trim()).toLowerCase(Locale.ROOT);
                includeCurrent = allowedFilesLower.contains(f);
            }
            if (includeCurrent) {
                out.append(line).append('\n');
            }
        }
        if (out.isEmpty()) return "";
        return "=== TARGETED LIVE C# EXCERPTS (FOR EDIT TARGETS) ===\n" + out.toString().trim();
    }

    private Set<String> extractFilesInBlock(String text) {
        Set<String> files = new HashSet<>();
        if (text == null || text.isBlank()) return files;
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : text.split("\\r?\\n")) {
            Matcher m = filePat.matcher(line.trim());
            if (m.find()) {
                files.add(ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT));
            }
        }
        return files;
    }

    // =========================================================================
    // FULL PLAN GENERATION (THINK) + SURGICAL REPAIR + CONTEXT SPLIT RECOVERY
    // =========================================================================

    private SharedContract buildSharedContractWithRecovery(
            String fullUnderstanding,
            String editTargetsManifest,
            String readOnlyContextBlock,
            String deferredIndexBlock,
            String targetedLiveCodeBlock,
            List<OversizedAnchorCatalog> editTargetCatalogs,
            String plannedOnlyContext,
            String focusText,
            boolean isGuidedFocus,
            String oversizedSectionAnchors,
            SharedContract currentProposal,
            String latestGuidance,
            String structuralFeedback,
            int depth) {
        try {
            return buildSharedContract(
                    fullUnderstanding, editTargetsManifest, readOnlyContextBlock, deferredIndexBlock, targetedLiveCodeBlock,
                    editTargetCatalogs, plannedOnlyContext,
                    focusText, isGuidedFocus, oversizedSectionAnchors,
                    currentProposal, latestGuidance, structuralFeedback);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()
                    || editTargetsManifest == null
                    || !editTargetsManifest.contains("\n")) {
                throw cle;
            }
            List<String> halves = splitManifestByFileOrHalf(editTargetsManifest);
            if (halves.size() < 2) {
                throw cle;
            }
            System.out.printf("  [Stage 3 Split Recovery] Edit targets exceeded context budget. Planning in 2 halves (depth %d)...%n",
                    depth + 1);
            Set<String> leftFiles = extractFilesInBlock(halves.get(0));
            Set<String> rightFiles = extractFilesInBlock(halves.get(1));

            String leftAnchors = filterAnchorsBlockForManifest(oversizedSectionAnchors, halves.get(0));
            String rightAnchors = filterAnchorsBlockForManifest(oversizedSectionAnchors, halves.get(1));
            List<OversizedAnchorCatalog> leftCatalogs = filterCatalogsForManifest(editTargetCatalogs, halves.get(0));
            List<OversizedAnchorCatalog> rightCatalogs = filterCatalogsForManifest(editTargetCatalogs, halves.get(1));

            String leftReadOnly = filterLineListByFiles(readOnlyContextBlock, leftFiles);
            String rightReadOnly = filterLineListByFiles(readOnlyContextBlock, rightFiles);
            String leftDeferred = filterLineListByFiles(deferredIndexBlock, leftFiles);
            String rightDeferred = filterLineListByFiles(deferredIndexBlock, rightFiles);
            String leftLiveCode = filterBracketedExcerptsByFiles(targetedLiveCodeBlock, leftFiles);
            String rightLiveCode = filterBracketedExcerptsByFiles(targetedLiveCodeBlock, rightFiles);

            SharedContract left = buildSharedContractWithRecovery(
                    fullUnderstanding, halves.get(0), leftReadOnly, leftDeferred, leftLiveCode, leftCatalogs,
                    plannedOnlyContext,
                    focusText, isGuidedFocus, leftAnchors,
                    currentProposal, latestGuidance, structuralFeedback, depth + 1);
            SharedContract right = buildSharedContractWithRecovery(
                    fullUnderstanding, halves.get(1), rightReadOnly, rightDeferred, rightLiveCode, rightCatalogs,
                    plannedOnlyContext,
                    focusText, isGuidedFocus, rightAnchors,
                    currentProposal, latestGuidance, structuralFeedback, depth + 1);
            return mergeSharedContracts(left, right);
        }
    }

    private SharedContract buildSharedContract(
            String fullUnderstanding,
            String editTargetsManifest,
            String readOnlyContextBlock,
            String deferredIndexBlock,
            String targetedLiveCodeBlock,
            List<OversizedAnchorCatalog> editTargetCatalogs,
            String plannedOnlyContext,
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
                - If a step put a NEW symbol (like a `_Clone` field or new method) in TARGET, KEEP the step — change ACTION to `INSERT_AFTER` and set TARGET to an EXISTING symbol from PRIMARY EDIT TARGETS / READ-ONLY CONTEXT / OTHER AVAILABLE SYMBOLS.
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
                Revise PREVIOUS PLAN DRAFT by thoroughly applying LATEST USER GUIDANCE across all affected steps in ONE pass.
                Rules:
                - GUIDANCE PRIORITY: LATEST USER GUIDANCE overrides any conflicting detail in PREVIOUS PLAN DRAFT (CONTRACT_SUMMARY, EXACT_NAMES, and TASKS), APPROVED UNDERSTANDING, and existing file conventions. Apply LATEST USER GUIDANCE completely (including any requested formatting/reorganization changes or overrides).
                - STRUCTURAL CONVENTION RULE (OVERRIDE-SAFE DEFAULT): Unless LATEST USER GUIDANCE or APPROVED UNDERSTANDING explicitly requests a different layout/reorganization, inspect AVAILABLE SECTION ANCHORS and TARGETED LIVE C# EXCERPTS and mirror the file's existing logical organization by splitting edits into separate anchored steps whenever the file separates distinct phases into different locations (e.g., `.Designer.cs` bulk `new Control()` instantiation vs. per-control property configuration paragraphs vs. `Controls.Add(...)` vs. field declarations, or distinct `#region` blocks).
                - CONCRETE BEHAVIOR & EDIT STRATEGY: Every `FUNCTION` task `GOAL` must state concrete Trigger -> Affected Target(s) -> Effect runtime behavior (exact objects/fields read or mutated, and whether an action affects only `sender` vs. all paired/related targets) rather than echoing abstract phrases. Explicitly modify existing functions in-place (`ACTION: MODIFY`) instead of creating cloned/duplicate functions (`ACTION: INSERT_AFTER`) unless explicitly requested.
                - ZERO CHANGES EXIST ON DISK BEFORE STEP 1: PREVIOUS PLAN DRAFT is an UNEXECUTED draft — nothing in it has been written to disk yet.
                  * When LATEST USER GUIDANCE asks to modify, adjust, or replace a calculation, field, control, or method introduced by an unexecuted draft step in PREVIOUS PLAN DRAFT, fold that modification directly into that draft step's insertion GOAL (keeping its `INSERT_AFTER`/`INSERT_BEFORE` action on an existing on-disk symbol). NEVER emit `ACTION: MODIFY` targeting a symbol from PLANNED-ONLY SYMBOLS.
                - FULL FREEDOM ON AFFECTED STEPS: For every step affected by LATEST USER GUIDANCE, freely update `ACTION`, `TYPE`, `TARGET`, `ANCHOR`, `DEPS`, and `GOAL` (or split/merge/reorder steps) so the revised plan implements the guidance cleanly from untouched files on disk. Keep genuinely orthogonal steps intact.
                - CLEAN OMISSION: When LATEST USER GUIDANCE removes or replaces a step/feature, OMIT those step lines completely from TASKS.
                - CHRONOLOGICAL ORDER: Every producer/declaration step MUST come before every consumer/wiring step (even across files); renumber 1..N.
                - FIELD-VS-METHOD PLACEMENT: Class field declarations ALWAYS target existing `VARIABLE` fields outside methods, NEVER `SECTION: InitializeComponent` or any method body.
                - TARGET MUST EXIST ON DISK: Every non-CREATE_FILE step's TARGET MUST be an existing symbol from PRIMARY EDIT TARGETS / READ-ONLY CONTEXT / OTHER AVAILABLE SYMBOLS (never a symbol from PLANNED-ONLY SYMBOLS).
                - Output TASKS FIRST, then CONTRACT_SUMMARY containing ONLY global invariants/constraints reflecting LATEST USER GUIDANCE.
                - Name every identifier explicitly (no wildcards like `_*_Clone`, no `etc.` or `...`). Exact full .cs filenames, no C# code, no Markdown bold/headings.
                Output strictly in this plain-text format:
                THOUGHT: <analysis of LATEST USER GUIDANCE, which unexecuted draft steps are updated/folded/split/omitted, and chronological order>
                EXACT_NAMES: <comma-separated exact identifier names, or NONE>
                TASKS:
                1. ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <LINE n :: exact line, #region, using, or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <clear positive edit description>
                CONTRACT_SUMMARY: <short global constraints/invariants only — NOT pre-executed work>
                """;
        } else {
            sysPrompt = """
                Create a complete, self-contained, chronologically ordered task list and global constraints contract using APPROVED UNDERSTANDING, PRIMARY EDIT TARGETS, and READ-ONLY CONTEXT.
                Rules:
                - ZERO CHANGES EXIST ON DISK BEFORE STEP 1: Nothing in APPROVED UNDERSTANDING or CONTRACT_SUMMARY has happened yet. TASKS MUST include EVERY step necessary to satisfy ALL requirements from scratch. Never assume anything in CONTRACT_SUMMARY is already done.
                - STRUCTURAL CONVENTION RULE (OVERRIDE-SAFE DEFAULT): Unless APPROVED UNDERSTANDING explicitly requests a different layout/reorganization, inspect AVAILABLE SECTION ANCHORS and TARGETED LIVE C# EXCERPTS and mirror the file's existing logical organization by splitting edits into separate anchored steps whenever the file separates distinct phases into different locations (e.g., `.Designer.cs` bulk `new Control()` instantiation vs. per-control property configuration paragraphs vs. `Controls.Add(...)` vs. field declarations, or distinct `#region` blocks). Never dump instantiation and property configuration into one monolithic block when the file separates them.
                - CONCRETE BEHAVIOR & EDIT STRATEGY: Every `FUNCTION` task `GOAL` must state concrete Trigger -> Affected Target(s) -> Effect runtime behavior (exact objects/fields read or mutated, and whether an action affects only `sender` vs. all paired/related targets) rather than echoing abstract phrases from CONTRACT_SUMMARY. Modify existing functions in-place (`ACTION: MODIFY`) instead of creating cloned/duplicate functions (`ACTION: INSERT_AFTER`) unless explicitly requested by APPROVED UNDERSTANDING.
                - STRICT CHRONOLOGICAL IMPLEMENTATION ORDER: Every producer/declaration step (creating a file, declaring a field/type, defining a method/event handler) MUST come BEFORE every consumer/caller/wiring step that references it (even if that interleaves files).
                - Exact full .cs filenames (e.g., Form1.Designer.cs vs Form1.cs). Never target .summary files.
                - FIELD-VS-METHOD PLACEMENT: Class field declarations ALWAYS target existing `VARIABLE` fields outside methods, NEVER `SECTION: InitializeComponent` or any method body.
                - TARGET must ALWAYS be an EXISTING C# symbol on disk from PRIMARY EDIT TARGETS / READ-ONLY CONTEXT / OTHER AVAILABLE SYMBOLS (never put a brand-new symbol name in TARGET):
                  * To add new fields: use `ACTION: INSERT_AFTER | TYPE: VARIABLE | TARGET: <existingFieldName> | ANCHOR: NONE`.
                  * To add new methods: use `ACTION: INSERT_AFTER | TYPE: FUNCTION | TARGET: <existingMethodName> | ANCHOR: NONE` (never `MODIFY` on an entire class).
                  * To insert inside a large method (e.g., InitializeComponent): use `ACTION: INSERT_BEFORE` or `INSERT_AFTER` with `TYPE: SECTION | TARGET: InitializeComponent | ANCHOR: <verbatim line from AVAILABLE SECTION ANCHORS>`.
                  * To edit an existing method: use `ACTION: MODIFY | TYPE: FUNCTION | TARGET: <existingMethodName> | ANCHOR: NONE`.
                - Combine multiple edits targeting the same file and same exact line/anchor into ONE single step (never repeat the same anchor across two steps).
                - List every new or renamed identifier explicitly in EXACT_NAMES (no wildcards like `_*_Clone`, no `etc.` or `...`).
                - Output TASKS FIRST, then write CONTRACT_SUMMARY with ONLY global invariants/constraints — NEVER put required work only in CONTRACT_SUMMARY without a step in TASKS.
                - No C# code, no Markdown bold/headings.
                Output strictly in this plain-text format:
                THOUGHT: <concise architectural plan, file layout mirroring, behavioral semantics, and dependency order>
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
            baseUserPrompt.append("=== PRIMARY EDIT TARGETS (EXISTING SYMBOLS ON DISK — FULL VERBATIM SUMMARIES) ===\n")
                    .append(editTargetsManifest.isBlank() ? "(None)" : editTargetsManifest).append("\n\n");
        } else if (isGuidedRevision) {
            baseUserPrompt.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES CONFLICTING PRIOR PLAN DETAILS & UNDERSTANDING) ===\n")
                    .append(latestGuidance).append("\n\n");
            baseUserPrompt.append("=== APPROVED UNDERSTANDING (BASELINE SPECIFICATION) ===\n")
                    .append(fullUnderstanding).append("\n\n");
            baseUserPrompt.append("=== PREVIOUS PLAN DRAFT (UNEXECUTED — ZERO STEPS EXIST ON DISK YET) ===\n")
                    .append(formatPlanForPrompt(currentProposal)).append("\n\n");
            baseUserPrompt.append("=== PRIMARY EDIT TARGETS (EXISTING SYMBOLS ON DISK — FULL VERBATIM SUMMARIES) ===\n")
                    .append(editTargetsManifest.isBlank() ? "(None)" : editTargetsManifest).append("\n\n");
        } else {
            baseUserPrompt.append("=== APPROVED UNDERSTANDING ===\n").append(fullUnderstanding).append("\n\n");
            baseUserPrompt.append("=== PRIMARY EDIT TARGETS (EXISTING SYMBOLS ON DISK — FULL VERBATIM SUMMARIES) ===\n")
                    .append(editTargetsManifest.isBlank() ? "(None)" : editTargetsManifest).append("\n\n");
            if (currentProposal != null && !currentProposal.tasks().isEmpty()) {
                baseUserPrompt.append("=== PREVIOUS DRAFT PLAN ===\n")
                        .append(formatPlanForPrompt(currentProposal)).append("\n\n");
            }
        }

        if (readOnlyContextBlock != null && !readOnlyContextBlock.isBlank()) {
            baseUserPrompt.append("=== READ-ONLY CONTEXT ITEMS (SIGNATURES / ENUMS / SUPPORTING SYMBOLS) ===\n")
                    .append(readOnlyContextBlock).append("\n\n");
        }
        if (deferredIndexBlock != null && !deferredIndexBlock.isBlank()) {
            baseUserPrompt.append("=== OTHER AVAILABLE SYMBOLS ON DISK (COMPACT INDEX) ===\n")
                    .append(deferredIndexBlock).append("\n\n");
        }
        if (targetedLiveCodeBlock != null && !targetedLiveCodeBlock.isBlank()) {
            baseUserPrompt.append(targetedLiveCodeBlock).append("\n\n");
        }
        if (plannedOnlyContext != null && !plannedOnlyContext.isBlank()) {
            baseUserPrompt.append(plannedOnlyContext).append("\n\n");
        }

        if (oversizedSectionAnchors != null && !oversizedSectionAnchors.isBlank()) {
            String anchorsToInclude = oversizedSectionAnchors;
            if (llamaClient.wouldExceedContextBudget(sysPrompt, baseUserPrompt + anchorsToInclude + "\n\n")) {
                int reserveTokens = Math.min(limits.getMaxTokens(),
                        Math.min(2048, Math.max(512, llamaClient.getContextBudgetTokens() / 8)));
                int remainingTokens = llamaClient.getContextBudgetTokens()
                        - llamaClient.estimateTokens(sysPrompt)
                        - llamaClient.estimateTokens(baseUserPrompt.toString())
                        - reserveTokens;
                int availableAnchorChars = (int) Math.floor(remainingTokens * 2.8);

                if (availableAnchorChars >= 400 && editTargetCatalogs != null && !editTargetCatalogs.isEmpty()) {
                    int tightenedBudget = Math.max(400, Math.min(activeMaxSectionAnchorChunkChars / 2, availableAnchorChars));
                    System.out.printf("  [Stage 3 Anchor Budget] Section anchors exceeded prompt budget; tightening anchor budget to %d chars...%n",
                            tightenedBudget);
                    anchorsToInclude = resolveOversizedSectionAnchors(
                            editTargetCatalogs, focusText, isGuidedFocus, tightenedBudget);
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
        int maxAttempts = Math.max(1, limits.getMaxThinkSteps());

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String userPrompt = (attempt == 1)
                    ? baseUserPrompt.toString().trim()
                    : baseUserPrompt + "=== FORMATTING ERROR ===\n"
                      + "Your previous response did not contain any parseable task lines under TASKS:. "
                      + "Output plain text ONLY with at least one line matching:\n"
                      + "1. ACTION: MODIFY | FILE: Example.cs | TYPE: FUNCTION | TARGET: MethodName | ANCHOR: NONE | DEPS: NONE | GOAL: What to change";

            String response = callThinkTracked(sysPrompt, userPrompt);

            String normalized = stripMarkdownLabels(response);
            exactNames = extractField(normalized, "EXACT_NAMES:");
            summary = Utils.extractSectionBounded(normalized, "CONTRACT_SUMMARY:", List.of("TASKS:", "EXACT_NAMES:"));
            String rawTasks = Utils.extractSectionBounded(normalized, "TASKS:", List.of("CONTRACT_SUMMARY:"));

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
        for (String sym : Utils.parseExactNameTokens(candidate.exactNames())) {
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
                    && Utils.extractBareIdentifier(t.anchor()).equalsIgnoreCase(Utils.extractBareIdentifier(t.targetName()))) {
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
                        + "'). Anchor on an executable C# statement or #region instead.");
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
                    String bareTarget = Utils.extractBareIdentifier(t.targetName()).toLowerCase(Locale.ROOT);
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
                    "- Steps %s use MODIFY on whole class in %s. Replace with INSERT_AFTER on an existing field or method%s.",
                    steps, file, formatValidSymbolsHint(filePath, relevantItemsManifest)));
        }

        if (!insertionModifyWarnSteps.isEmpty()) {
            warnings.add("- Step(s) " + insertionModifyWarnSteps + " use ACTION: MODIFY for an insertion-style goal; prefer INSERT_AFTER or INSERT_BEFORE.");
        }

        checkDuplicateTargetLocations(validResolvedLocations, isGuidedTurn, hardErrors, warnings);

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

    private static void checkChronologicalOrdering(
            String exactNames,
            List<PlannedTask> tasks,
            Map<Path, String> fileTextCache,
            List<String> hardErrors) {
        if (tasks == null || tasks.size() < 2) {
            return;
        }

        Map<String, Integer> createdFileProducerPos = new HashMap<>();
        Map<String, Integer> modifiedTargetPos = new HashMap<>();

        for (int idx = 0; idx < tasks.size(); idx++) {
            PlannedTask t = tasks.get(idx);
            String fileLower = t.file().toLowerCase(Locale.ROOT);
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                createdFileProducerPos.putIfAbsent(fileLower, idx);
            }
            if (t.suggestedAction() == DiffAndPatchManager.ActionType.MODIFY
                    || t.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                String bareTarget = Utils.extractBareIdentifier(t.targetName()).toLowerCase(Locale.ROOT);
                if (!bareTarget.isEmpty()) {
                    modifiedTargetPos.putIfAbsent(fileLower + "::" + bareTarget, idx);
                }
            }
        }

        Map<String, Integer> newSymbolProducerPos = new LinkedHashMap<>();
        Map<String, String> lowerToDisplaySymbol = new HashMap<>();
        for (String sym : Utils.parseExactNameTokens(exactNames)) {
            if (sym.length() < 3) continue;
            Pattern symPat = Utils.wholeIdentifierPattern(sym, false);
            boolean existsOnDisk = false;
            for (String text : fileTextCache.values()) {
                if (text != null && !text.isEmpty() && symPat.matcher(text).find()) {
                    existsOnDisk = true;
                    break;
                }
            }
            if (existsOnDisk) continue;

            int bestProducerPos = -1;
            int bestScore = 0;
            for (int idx = 0; idx < tasks.size(); idx++) {
                int score = scoreSymbolProducerStep(tasks.get(idx), sym, symPat);
                if (score > bestScore) {
                    bestScore = score;
                    bestProducerPos = idx;
                }
            }
            if (bestProducerPos >= 0) {
                String lower = sym.toLowerCase(Locale.ROOT);
                newSymbolProducerPos.put(lower, bestProducerPos);
                lowerToDisplaySymbol.put(lower, sym);
            }
        }

        Set<String> reportedOrderPairs = new HashSet<>();

        for (int consumerPos = 0; consumerPos < tasks.size(); consumerPos++) {
            PlannedTask t = tasks.get(consumerPos);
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
                String depBareLower = Utils.extractBareIdentifier(depSymRaw).toLowerCase(Locale.ROOT);

                Integer producerPos = newSymbolProducerPos.get(depBareLower);
                if (producerPos == null) {
                    producerPos = modifiedTargetPos.get(depFileLower + "::" + depBareLower);
                }
                if (producerPos == null) {
                    producerPos = createdFileProducerPos.get(depFileLower);
                }

                if (producerPos != null && producerPos > consumerPos) {
                    int producerStep = tasks.get(producerPos).stepNumber();
                    String pairKey = t.stepNumber() + "->" + producerStep + "::" + depBareLower;
                    if (reportedOrderPairs.add(pairKey)) {
                        hardErrors.add(String.format(
                                "- Chronological order error: Step %d depends on %s::%s, which is produced/modified later in Step %d. "
                                        + "Reorder tasks so Step %d executes before Step %d.",
                                t.stepNumber(), depFile, depSymRaw, producerStep, producerStep, t.stepNumber()));
                    }
                }
            }

            String taskSearchText = (t.targetName() == null ? "" : t.targetName()) + " "
                    + (t.anchor() == null ? "" : t.anchor()) + " "
                    + String.join(" ", t.dependencies()) + " "
                    + (t.goal() == null ? "" : t.goal());

            for (var entry : createdFileProducerPos.entrySet()) {
                String createdFileLower = entry.getKey();
                int createPos = entry.getValue();
                if (createPos <= consumerPos) continue;
                int createStep = tasks.get(createPos).stepNumber();
                String stem = stripLastExtension(createdFileLower);
                boolean mentionsFile = taskSearchText.toLowerCase(Locale.ROOT).contains(createdFileLower)
                        || (stem.length() >= 3
                            && Utils.containsWholeIdentifier(taskSearchText, stem, true));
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

            for (var entry : newSymbolProducerPos.entrySet()) {
                String symLower = entry.getKey();
                int producerPos = entry.getValue();
                if (producerPos <= consumerPos) continue;
                int producerStep = tasks.get(producerPos).stepNumber();
                String symDisplay = lowerToDisplaySymbol.getOrDefault(symLower, symLower);
                if (Utils.containsWholeIdentifier(taskSearchText, symDisplay, false)) {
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

    private static int scoreSymbolProducerStep(PlannedTask t, String sym, Pattern symPat) {
        String goal = t.goal() == null ? "" : t.goal();
        boolean inGoal = symPat.matcher(goal).find();
        boolean inTarget = t.targetName() != null && Utils.extractBareIdentifier(t.targetName()).equalsIgnoreCase(sym);
        if (!inGoal && !inTarget) {
            return 0;
        }
        for (String dep : t.dependencies()) {
            if (symPat.matcher(dep).find()) {
                return 0;
            }
        }

        String typeUpper = t.targetType() == null ? "" : t.targetType().trim().toUpperCase(Locale.ROOT);
        DiffAndPatchManager.ActionType action = t.suggestedAction();

        if (action == DiffAndPatchManager.ActionType.CREATE_FILE) {
            String stem = stripLastExtension(t.file());
            if (stem.equalsIgnoreCase(sym) || inTarget) return 100;
            if (inGoal) return 70;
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

    private static String findEnclosingMethodName(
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

    private static String findEnclosingMethodInClass(CsStructuralParser.ParsedClass cls, int lineNumber) {
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            if (lineNumber >= fn.startLine() && lineNumber <= fn.endLine()) {
                return Utils.extractBareIdentifier(fn.name());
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
            String key = Utils.collapseWhitespace(bt.goal()).toLowerCase(Locale.ROOT);
            if (!key.isEmpty()) {
                baseByNormGoal.computeIfAbsent(key, k -> new ArrayList<>()).add(bt);
            }
        }

        List<Integer> driftedSteps = new ArrayList<>();
        String firstDetail = "";
        for (PlannedTask cur : pinnedTasks) {
            String key = Utils.collapseWhitespace(cur.goal()).toLowerCase(Locale.ROOT);
            List<PlannedTask> matches = baseByNormGoal.get(key);
            if (matches == null || matches.size() != 1) continue;
            PlannedTask prev = matches.get(0);
            if (!cur.file().equalsIgnoreCase(prev.file())) continue;

            boolean typeChanged = !cur.targetType().equalsIgnoreCase(prev.targetType());
            boolean targetChanged = !cur.targetName().equalsIgnoreCase(prev.targetName());
            boolean anchorChanged = !Utils.collapseWhitespace(cur.anchor())
                    .equalsIgnoreCase(Utils.collapseWhitespace(prev.anchor()));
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
            Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line.trim());
            if (!m.find()) continue;
            String type = m.group(2).trim().toUpperCase(Locale.ROOT);
            if (!type.contains("FUNC") && !type.contains("METHOD")) continue;
            String fnName = Utils.extractBareIdentifier(m.group(3).trim());
            if (fnName.length() < 4 || !checked.add(fnName.toLowerCase(Locale.ROOT))) continue;

            Pattern wholeWord = Utils.wholeIdentifierPattern(fnName, false);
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
            String bare = Utils.extractBareIdentifier(sym);
            if (bare.length() < 2) {
                kept.add(sym);
                continue;
            }
            if (Utils.containsWholeIdentifier(corpus, bare, false)) {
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

        Set<String> baselineExact = Utils.parseExactNameTokens(baselineProposal.exactNames());
        Set<String> candidateExactLower = new HashSet<>();
        for (String s : Utils.parseExactNameTokens(candidateExactNames)) {
            candidateExactLower.add(s.toLowerCase(Locale.ROOT));
        }

        for (String baseSym : baselineExact) {
            if (candidateExactLower.contains(baseSym.toLowerCase(Locale.ROOT))) continue;
            Pattern wholeWord = Utils.wholeIdentifierPattern(baseSym, false);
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
                Pattern symInGuidance = Utils.wholeIdentifierPattern(baseSym, true);
                Matcher gm = symInGuidance.matcher(latestGuidance);
                if (!gm.find()) continue;

                int windowStart = Math.max(0, gm.start() - 50);
                String beforeSym = latestGuidance.substring(windowStart, gm.start());
                int lastStop = Math.max(beforeSym.lastIndexOf('.'), Math.max(beforeSym.lastIndexOf(';'), beforeSym.lastIndexOf('\n')));
                if (lastStop != -1) {
                    beforeSym = beforeSym.substring(lastStop + 1);
                }
                if (!NEGATION_CUE_PATTERN.matcher(beforeSym).find()) continue;

                Pattern wholeWord = Utils.wholeIdentifierPattern(baseSym, false);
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
                String t = Utils.extractBareIdentifier(token);
                if (t.length() >= 3) syms.add(t.toLowerCase(Locale.ROOT));
            }
        }
        for (PlannedTask t : contract.tasks()) {
            String bare = Utils.extractBareIdentifier(t.targetName());
            if (bare.length() >= 3) syms.add(bare.toLowerCase(Locale.ROOT));
        }
        return syms;
    }

    private static boolean isBareBraceAnchor(String anchor) {
        if (anchor == null || anchor.isBlank()) return false;
        String text = anchor.trim();
        int sep = text.indexOf("::");
        if (sep != -1) text = text.substring(sep + 2).trim();
        return text.equals("{") || text.equals("}");
    }

    private static boolean isCommentOnlyAnchor(String anchor) {
        if (anchor == null || anchor.isBlank()) return false;
        String text = anchor.trim();
        int sep = text.indexOf("::");
        if (sep != -1) text = text.substring(sep + 2).trim();
        return text.startsWith("//") || text.startsWith("/*") || text.startsWith("*") || text.startsWith("*/");
    }

    private void checkScatteredVariablesWarning(
            PlannedTask task,
            Map<String, Integer> varLines,
            List<String> warnings) {
        if (varLines == null || varLines.size() < 2 || task.goal() == null) return;
        String goalLower = task.goal().toLowerCase(Locale.ROOT);
        if (!goalLower.contains("corresponding") && !goalLower.contains("respective")) return;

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
            Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line.trim());
            if (!m.find()) continue;
            String file = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
            String type = m.group(2).trim().toUpperCase(Locale.ROOT);
            if (!type.contains("VAR") && !type.contains("FIELD")) continue;
            String name = Utils.extractBareIdentifier(m.group(3).trim());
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
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line.trim());
                if (!m.find()) continue;
                String f = ensureCsExtension(m.group(1).trim());
                String type = m.group(2).trim().toUpperCase(Locale.ROOT);
                if (!f.equalsIgnoreCase(fileName) || (!type.contains("VAR") && !type.contains("FIELD"))) continue;
                String name = Utils.extractBareIdentifier(m.group(3).trim());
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
                        vars.add(Utils.extractBareIdentifier(v.name()));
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
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line.trim());
                if (!m.find()) continue;
                String f = ensureCsExtension(m.group(1).trim());
                if (!f.equalsIgnoreCase(fileName)) continue;
                String name = Utils.extractBareIdentifier(m.group(3).trim());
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
                        syms.add(Utils.extractBareIdentifier(v.name()));
                        if (syms.size() >= 14) break;
                    }
                    for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
                        syms.add(Utils.extractBareIdentifier(fn.name()));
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

    // =========================================================================
    // FALLBACK-ONLY NO-THINK ADVISORY CHECK (NEVER RUNS AFTER VALID THINK PLAN)
    // =========================================================================

    private String runQuickNoThinkSanityCheck(
            String fullUnderstanding,
            String latestGuidance,
            SharedContract baselineProposal,
            SharedContract candidate) {

        boolean isGuided = latestGuidance != null && !latestGuidance.isBlank();
        System.out.println("  [Stage 3] Running fallback sanity check (no-think)...");

        String sysPrompt = isGuided
                ? """
                  Do a fast diff-aware sanity check of REVISED PLAN against LATEST USER GUIDANCE (and PREVIOUS PLAN TASKS if shown).
                  Use the exact numbered step indices shown in REVISED PLAN.
                  LATEST USER GUIDANCE has highest priority over earlier rules or prior CONTRACT_SUMMARY. Nothing in CONTRACT_SUMMARY is executed before Step 1.
                  Check specifically for:
                  1) Incomplete separation or overlap between split steps,
                  2) Dropped details from PREVIOUS PLAN TASKS,
                  3) Accidental drift on untouched steps,
                  4) Chronological order (any producer/declaration scheduled after a consumer/wiring step).
                  Output ONLY the word `OK` if none of the above apply, OR up to 4 short one-line `- ...` notes. No thinking, no preamble.
                  """
                : """
                  Do a fast sanity check of PROPOSED PLAN against APPROVED UNDERSTANDING.
                  Use the exact numbered step indices shown in PROPOSED PLAN.
                  Nothing in CONTRACT_SUMMARY is executed before Step 1 — every required change must have an actual step in TASKS.
                  Output ONLY the word `OK` if all major requirements have explicit steps in TASKS and chronological producer-before-consumer order looks valid, OR up to 3 short one-line `- ...` warnings. No thinking, no preamble.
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
                payload = !llamaClient.wouldExceedContextBudget(sysPrompt, withPrev)
                        ? withPrev : basePayload;
            } else {
                payload = basePayload;
            }
        } else {
            payload = "=== APPROVED UNDERSTANDING ===\n" + fullUnderstanding
                    + "\n\n=== PROPOSED PLAN ===\n" + formatPlanForPrompt(candidate);
        }

        if (llamaClient.wouldExceedContextBudget(sysPrompt, payload)) {
            return "";
        }

        try {
            String raw = llamaClient.chatCompletionNoThink(sysPrompt, payload);
            String cleaned = stripMarkdownLabels(raw).trim();
            return isOkOnlyAdvisory(cleaned) ? "" : cleaned;
        } catch (LlamaClient.ContextLimitExceededException ignored) {
            return "";
        }
    }

    private boolean isOkOnlyAdvisory(String text) {
        if (text == null || text.isBlank()) return true;
        boolean sawNonBlank = false;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            sawNonBlank = true;
            if (!OK_ONLY_LINE_PATTERN.matcher(trimmed).matches()) return false;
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
        String mergedNames = Utils.mergeCsvTokens(first.exactNames(), second.exactNames());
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
                    default -> { /* ignore extra fields like PLACE or LINES */ }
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