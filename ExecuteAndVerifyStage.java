import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class ExecuteAndVerifyStage extends AbstractWorkflowStage<ExecuteAndVerifyStage.Input, ExecuteAndVerifyStage.Outcome> {

    public record Input(
            PromptLedger ledger,
            String relevantItemsManifest,
            PlanStage.SharedContract approvedContract) {}

    public record Outcome(
            boolean finalized,
            Set<Path> modifiedFiles,
            String bulletSummary,
            String combinedDiffs) {}

    public static final class ActiveBudgets {
        private int maxInspectChunkLines;
        private int maxReadOnlyPaddingLines;
        private int maxVerifyChunkChars;
        private int maxReferenceContextChars;
        private int maxDepSnippetLines;
        private int maxFeedbackContextChars;
        private int maxLandmarksPerChunk;

        public ActiveBudgets(WorkflowLimits limits) {
            resetFrom(limits);
        }

        public void resetFrom(WorkflowLimits limits) {
            this.maxInspectChunkLines = limits.getMaxInspectChunkLines();
            this.maxReadOnlyPaddingLines = limits.getMaxExecuteReadOnlyPaddingLines();
            this.maxVerifyChunkChars = limits.getMaxVerifyChunkChars();
            this.maxReferenceContextChars = limits.getMaxReferenceContextChars();
            this.maxDepSnippetLines = limits.getMaxDepSnippetLines();
            this.maxFeedbackContextChars = limits.getMaxFeedbackContextChars();
            this.maxLandmarksPerChunk = limits.getMaxLandmarksPerChunk();
        }

        public void shrink(WorkflowLimits limits, int splitDepth) {
            // Stage-local only: reduce in-memory ceilings without mutating limits or limits.txt
            this.maxInspectChunkLines = Math.max(20, limits.getMaxInspectChunkLines() >> splitDepth);
            this.maxReadOnlyPaddingLines = Math.max(0, limits.getMaxExecuteReadOnlyPaddingLines() >> splitDepth);
            this.maxVerifyChunkChars = Math.max(1000, limits.getMaxVerifyChunkChars() >> splitDepth);
            this.maxReferenceContextChars = Math.max(800, limits.getMaxReferenceContextChars() >> splitDepth);
            this.maxDepSnippetLines = Math.max(8, limits.getMaxDepSnippetLines() >> splitDepth);
            this.maxFeedbackContextChars = Math.max(600, limits.getMaxFeedbackContextChars() >> splitDepth);
            this.maxLandmarksPerChunk = Math.max(10, limits.getMaxLandmarksPerChunk() >> splitDepth);
        }

        public void restore(
                int maxInspectChunkLines,
                int maxReadOnlyPaddingLines,
                int maxVerifyChunkChars,
                int maxReferenceContextChars,
                int maxDepSnippetLines,
                int maxFeedbackContextChars,
                int maxLandmarksPerChunk) {
            this.maxInspectChunkLines = maxInspectChunkLines;
            this.maxReadOnlyPaddingLines = maxReadOnlyPaddingLines;
            this.maxVerifyChunkChars = maxVerifyChunkChars;
            this.maxReferenceContextChars = maxReferenceContextChars;
            this.maxDepSnippetLines = maxDepSnippetLines;
            this.maxFeedbackContextChars = maxFeedbackContextChars;
            this.maxLandmarksPerChunk = maxLandmarksPerChunk;
        }

        public int getMaxInspectChunkLines() { return maxInspectChunkLines; }
        public int getMaxReadOnlyPaddingLines() { return maxReadOnlyPaddingLines; }
        public int getMaxVerifyChunkChars() { return maxVerifyChunkChars; }
        public int getMaxReferenceContextChars() { return maxReferenceContextChars; }
        public int getMaxDepSnippetLines() { return maxDepSnippetLines; }
        public int getMaxFeedbackContextChars() { return maxFeedbackContextChars; }
        public int getMaxLandmarksPerChunk() { return maxLandmarksPerChunk; }
    }

    private record PlacedExtraTask(
            int anchorStepNumber,
            boolean insertBefore,
            PlanStage.PlannedTask task) {}

    private record FeedbackAnalysis(
            Set<Integer> mentionedSteps,
            Set<Integer> inPlaceRefineSteps,
            Set<Integer> revertAndReapplySteps,
            Set<Integer> cancelSteps,
            String revertReason,
            Map<Integer, String> perStepGuidance,
            String updatedExactNames,
            String updatedContractSummary,
            List<PlacedExtraTask> extraTasks,
            String overallSummary,
            boolean fellBackToNoThink) {}

    private record PhysicalRollbackCheckResult(
            Set<Integer> physicalCollisionSteps,
            List<String> physicalReasons,
            List<String> advisoryNotes) {}

    private enum StepLoopStatus {
        PASSED,
        BACKTRACKED,
        REQUEUED_CASCADE,
        ABORT_REVERT,
        ABORT_KEEP
    }

    private enum FeedbackFlowStatus {
        APPLIED_NON_CASCADING,
        REQUEUED_CASCADE,
        CANCELED
    }

    private record FeedbackFlowResult(
            FeedbackFlowStatus status,
            String currentStepDirectGuidance) {}

    private record ProposedPlanRevision(
            String exactNames,
            String contractSummary,
            Map<Integer, PlanStage.PlannedTask> updatedTasksByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            boolean fellBackToNoThink) {}

    private record PreviousProposalSnapshot(
            ProposedPlanRevision proposal,
            Set<Integer> inPlaceRefineSteps,
            Set<Integer> semanticRevertSteps) {}

    private record PlanValidationResult(
            InteractionController.PlanRevisionDecisionType decisionType,
            ProposedPlanRevision approvedRevision,
            String revisedGuidance) {}

    private record MidStepSnapshot(
            int stepNumber,
            boolean awaitingVerify,
            int stepVerifyAttempt,
            int stepMaxVerifyAttempts,
            List<String> stepVerifyStateHistory,
            int consecutiveCycleHits,
            String antiCycleNote,
            String latestStepVerifierFeedback,
            String movedFromCanceled,
            String prevFaultyDiff,
            String prevBlamedPatchKey,
            boolean isBlamed,
            boolean isFixPass) {}

    private record MidRefinementSnapshot(
            int stepNumber,
            boolean awaitingVerify,
            int verifyAttempt,
            int maxVerifyAttempts,
            boolean retryPass,
            String stepSpecificGuidance,
            String latestVerifierFeedback,
            String prevFaultyDiff,
            String prevBlamedKey,
            ExecuteStep.ExecutedStepRecord lastRefinedRec) {}

    @FunctionalInterface
    private interface ContextAwareCall<T> {
        T call() throws IOException;
    }

    private static final class StageState {
        String workingManifest;
        PlanStage.SharedContract contract;
        final List<PlanStage.PlannedTask> activeTasks;
        final Map<Integer, PlanStage.PlannedTask> taskByStep = new TreeMap<>();
        final Set<Path> trackedFiles = new LinkedHashSet<>();
        final Map<Integer, ExecuteStep.ExecutedStepRecord> executedByStep = new TreeMap<>();
        final Map<Integer, List<String>> priorMistakesByStep = new HashMap<>();
        final Map<Integer, String> stepUserGuidance = new HashMap<>();
        final Map<Integer, String> pendingFixContextByStep = new HashMap<>();
        final Map<Integer, String> movedFromCanceledByStep = new HashMap<>();
        final Map<Integer, String> previousFaultyDiffByStep = new HashMap<>();
        final Map<Integer, String> previousBlamedPatchKeyByStep = new HashMap<>();
        final Set<Integer> explicitlyBlamedSteps = new HashSet<>();
        final Set<Integer> userLockedSteps = new TreeSet<>();
        final Set<Integer> noThinkVerifiedSteps = new TreeSet<>();
        final Set<Integer> pendingSteps = new LinkedHashSet<>();
        final Map<Integer, String> pendingRefinements = new TreeMap<>();
        MidStepSnapshot resumedMidStep = null;
        MidStepSnapshot activeMidStep = null;
        MidRefinementSnapshot resumedMidRefinement = null;
        int nextStepNumber;

        StageState(String workingManifest, PlanStage.SharedContract contract) {
            this.workingManifest = workingManifest == null ? "" : workingManifest;
            this.contract = contract;
            this.activeTasks = new ArrayList<>(contract.tasks());
            for (PlanStage.PlannedTask t : activeTasks) {
                taskByStep.put(t.stepNumber(), t);
                pendingSteps.add(t.stepNumber());
            }
            this.nextStepNumber = taskByStep.keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        }
    }

    private static final Pattern STEP_FEEDBACK_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?STEP\\s*(\\d+)\\s*[:\\-]\\s*(.+)$"
    );
    private static final Pattern STEP_TASK_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?(?:STEP\\s*)?(\\d+)\\s*[:.)\\-]\\s*(.+)$"
    );
    private static final Pattern PLACE_CLAUSE_PATTERN = Pattern.compile(
            "(?i)PLACE\\s*:\\s*(BEFORE_STEP|AFTER_STEP|END)(?:\\s+(\\d+))?"
    );

    private final ActiveBudgets budgets;
    private final ExecuteStep executeStep;
    private final VerifyStep verifyStep;
    private int localSplitDepth = 0;

    private StageCheckpointManager checkpointManager;

    public void setCheckpointManager(StageCheckpointManager checkpointManager) {
        this.checkpointManager = checkpointManager;
    }

    public ExecuteAndVerifyStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.budgets = new ActiveBudgets(limits);
        this.executeStep = new ExecuteStep(
                workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath, budgets);
        this.verifyStep = new VerifyStep(
                workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath, budgets);
    }

    private void resetActiveCeilings() {
        this.localSplitDepth = 0;
        this.budgets.resetFrom(limits);
    }

    @Override
    public int getStageNumber() {
        return 4;
    }

    @Override
    public String getStageName() {
        return "Execute & Verify Stage";
    }

    @Override
    protected Outcome runStageLogic(Input input) throws IOException {
        System.out.println("\n--- STAGE 4: EXECUTE & VERIFY (CHRONOLOGICAL PER-STEP DUAL VERIFICATION) ---");
        resetActiveCeilings();

        PlanStage.SharedContract approvedContract = input.approvedContract();
        if (approvedContract == null || approvedContract.tasks().isEmpty()) {
            throw new IllegalStateException("Stage 4 received no executable tasks from Stage 3 (Plan).");
        }

        StageState state = null;
        boolean resumedFromCheckpoint = false;

        if (checkpointManager != null) {
            Optional<StageCheckpointManager.CheckpointData> resumed =
                    checkpointManager.consumePendingResumeForStage(getStageNumber());
            if (resumed.isPresent()) {
                state = restoreStateFromCheckpoint(resumed.get().state(), input.relevantItemsManifest(), approvedContract);
                resumedFromCheckpoint = true;
                activeTrackedFiles.addAll(state.trackedFiles);
                System.out.printf("[Resume] Restored Stage 4 (%d pending step(s), %d completed step(s), %d pending refinement(s)).%n",
                        state.pendingSteps.size(), state.executedByStep.size(), state.pendingRefinements.size());
            }
        }

        if (state == null) {
            state = new StageState(input.relevantItemsManifest(), approvedContract);
            for (PlanStage.PlannedTask t : state.activeTasks) {
                state.trackedFiles.add(workspaceDir.resolve(t.file()).toAbsolutePath().normalize());
            }
            diffManager.initDiffTracking(state.trackedFiles);
        }

        if (!resumedFromCheckpoint) {
            System.out.printf("Executing %d chronologically ordered task(s). Each step completes local guards + isolated semantic verification (up to %d verify iteration(s) per step) before advancing.%n",
                    state.activeTasks.size(), limits.getMaxVerifyIterations());
        }

        int initialNextWork = nextPendingWorkStepNumber(state);
        publishCheckpoint(state,
                initialNextWork < 0
                        ? "Ready for final verification gate"
                        : ("Queued at Step " + initialNextWork),
                state.resumedMidStep,
                state.resumedMidRefinement);

        while (true) {
            // =================================================================
            // CHRONOLOGICAL PER-STEP EXECUTION, REFINEMENT & DUAL VERIFICATION
            // Driven strictly by activeTasks order so earlier refinements,
            // reverted steps, and spliced EXTRA_TASKS always land before later work.
            // =================================================================
            while (true) {
                int stepNum = nextPendingWorkStepNumber(state);
                if (stepNum < 0) {
                    state.pendingSteps.clear();
                    state.pendingRefinements.clear();
                    break;
                }

                // Prefer pendingSteps if a step is queued for full execution (and clear any redundant refinement entry)
                if (state.pendingSteps.contains(stepNum)) {
                    state.pendingRefinements.remove(stepNum);
                    PlanStage.PlannedTask task = state.taskByStep.get(stepNum);
                    if (task == null) {
                        state.pendingSteps.remove(stepNum);
                        continue;
                    }

                    StepLoopStatus status = runSingleStepWithDualVerification(state, task);
                    state.activeMidStep = null;
                    switch (status) {
                        case PASSED -> {
                            state.pendingSteps.remove(stepNum);
                            int followingStep = nextPendingWorkStepNumber(state);
                            publishCheckpoint(state,
                                    followingStep < 0
                                            ? ("Completed Step " + stepNum + " (all steps passed)")
                                            : ("Completed Step " + stepNum + "; next Step " + followingStep),
                                    null, null);
                        }
                        case BACKTRACKED, REQUEUED_CASCADE -> {
                            int requeuedStep = nextPendingWorkStepNumber(state);
                            publishCheckpoint(state,
                                    requeuedStep < 0
                                            ? "Requeued after backtrack/update"
                                            : ("Requeued chronologically at Step " + requeuedStep),
                                    null, null);
                        }
                        case ABORT_REVERT -> {
                            diffManager.rollback(state.trackedFiles);
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                            return new Outcome(false, state.trackedFiles, "", "");
                        }
                        case ABORT_KEEP -> {
                            String currentDiffs = collectCombinedDiffs(state.trackedFiles);
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("Exiting without reverting changes.");
                            return new Outcome(false, state.trackedFiles,
                                    formatFinalBulletSummary(state.contract, state.executedByStep,
                                            "Exited at user request before all steps passed."),
                                    currentDiffs);
                        }
                    }
                } else if (state.pendingRefinements.containsKey(stepNum)) {
                    String refGuidance = state.pendingRefinements.get(stepNum);
                    StepLoopStatus refStatus = runIsolatedStepRefinement(state, stepNum, refGuidance);
                    switch (refStatus) {
                        case PASSED -> {
                            state.pendingRefinements.remove(stepNum);
                            int followingStep = nextPendingWorkStepNumber(state);
                            publishCheckpoint(state,
                                    followingStep < 0
                                            ? ("Completed in-place refinement for Step " + stepNum)
                                            : ("Completed in-place refinement for Step " + stepNum + "; next Step " + followingStep),
                                    state.activeMidStep, null);
                        }
                        case ABORT_KEEP -> {
                            String currentDiffs = collectCombinedDiffs(state.trackedFiles);
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("Exiting without reverting changes.");
                            return new Outcome(false, state.trackedFiles,
                                    formatFinalBulletSummary(state.contract, state.executedByStep,
                                            "Exited at user request during in-place step refinement."),
                                    currentDiffs);
                        }
                        default -> state.pendingRefinements.remove(stepNum);
                    }
                }
            }

            // =================================================================
            // FAST END-OF-PLAN GLOBAL CHECK (NO AUTO-LOOP — SURFACE TO USER)
            // =================================================================
            Map<String, String> cumulativeFileDiffs = collectFileDiffMap(state.trackedFiles);
            VerifyStep.GlobalCheckResult globalCheck = runFastGlobalVerificationWithRecovery(
                    state, input.ledger().getApprovedUnderstanding(), cumulativeFileDiffs);

            // =================================================================
            // ALL STEPS PASSED — FINAL VERIFY GATE
            // =================================================================
            publishCheckpoint(state, "All steps passed — awaiting final Verify Gate", null, null);

            String verifyHeadline = globalCheck.passed()
                    ? ("All " + state.activeTasks.size() + " step(s) individually passed local & semantic verification; fast end-of-plan check: OK.")
                    : ("All " + state.activeTasks.size() + " step(s) individually verified, but fast end-of-plan check flagged potential issue(s) for your review.");
            String bulletSummary = formatFinalBulletSummary(
                    state.contract, state.executedByStep, verifyHeadline);
            String combinedDiffs = collectCombinedDiffs(state.trackedFiles);

            InteractionController.printDelimiter();
            System.out.println("[STAGE 4: ALL STEPS EXECUTED & VERIFIED]");
            System.out.println("\n=== SUMMARY OF CHANGES MADE ===\n" + bulletSummary);
            System.out.println("\n=== GENERATED GIT-STYLE DIFFS ===\n"
                    + (combinedDiffs.isEmpty() ? "(No diffs generated)" : combinedDiffs));

            if (!state.noThinkVerifiedSteps.isEmpty()) {
                System.out.println("\n=== [WARNING] VERIFICATION FELL BACK TO NO-THINK MODE ===");
                System.out.println("The following step(s) hit maxReasoningChunks during VerifyStep and passed only under no-think fallback:");
                System.out.println("  Steps: " + state.noThinkVerifiedSteps);
                System.out.println("(Review these diffs carefully before pressing 'y', or provide feedback / increase maxReasoningChunks.)");
            }

            if (globalCheck.passed()) {
                System.out.println("\n=== FAST END-OF-PLAN GLOBAL CHECK ===\n" + globalCheck.notes());
            } else {
                System.out.println("\n=== [WARNING] FAST END-OF-PLAN GLOBAL CHECK FLAGGED POTENTIAL ISSUE(S) ===");
                System.out.println(globalCheck.notes());
                System.out.println("(Review above — enter feedback to fix targeted step(s), 'y' to finalize anyway, or 'n' to revert.)");
            }

            InteractionController.VerifyFinalDecision finalDecision = interaction.awaitVerifyFinalGate();
            switch (finalDecision.type()) {
                case YES -> {
                    return new Outcome(true, state.trackedFiles, bulletSummary, combinedDiffs);
                }
                case NO -> {
                    diffManager.rollback(state.trackedFiles);
                    activeTrackedFiles.clear();
                    interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                    return new Outcome(false, state.trackedFiles, bulletSummary, combinedDiffs);
                }
                case FEEDBACK -> {
                    String feedbackText = finalDecision.feedback().trim();
                    handleUserFeedbackFlow(state, feedbackText, -1);
                }
            }
        }
    }

    // =========================================================================
    // CHRONOLOGICAL ORDER HELPERS (DRIVEN BY activeTasks ORDER, NOT STEP ID)
    // =========================================================================

    private int nextPendingWorkStepNumber(StageState state) {
        if (state.pendingSteps.isEmpty() && state.pendingRefinements.isEmpty()) return -1;
        for (PlanStage.PlannedTask t : state.activeTasks) {
            int s = t.stepNumber();
            if (state.pendingSteps.contains(s) || state.pendingRefinements.containsKey(s)) {
                return s;
            }
        }
        return -1;
    }

    private int getStepOrderIndex(StageState state, int stepNumber) {
        for (int i = 0; i < state.activeTasks.size(); i++) {
            if (state.activeTasks.get(i).stepNumber() == stepNumber) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private int getEarliestOrderStep(StageState state, Collection<Integer> steps) {
        int bestStep = -1;
        int bestIdx = Integer.MAX_VALUE;
        for (int s : steps) {
            int idx = getStepOrderIndex(state, s);
            if (idx < bestIdx) {
                bestIdx = idx;
                bestStep = s;
            }
        }
        return bestStep;
    }

    private Set<Integer> getAllowedBacktrackStepsForStep(StageState state, int currentStepNum) {
        Set<Integer> allowed = new LinkedHashSet<>();
        int currentIdx = getStepOrderIndex(state, currentStepNum);
        for (int i = 0; i < state.activeTasks.size() && i < currentIdx; i++) {
            int s = state.activeTasks.get(i).stepNumber();
            if (state.executedByStep.containsKey(s) && !state.userLockedSteps.contains(s)) {
                allowed.add(s);
            }
        }
        return allowed;
    }

    private int computeInsertionIndex(List<PlanStage.PlannedTask> tasks, PlacedExtraTask placed) {
        if (placed.anchorStepNumber() <= 0) {
            return tasks.size();
        }
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).stepNumber() == placed.anchorStepNumber()) {
                return placed.insertBefore() ? i : (i + 1);
            }
        }
        return tasks.size();
    }

    // =========================================================================
    // PER-STEP EXECUTION + ISOLATED VERIFICATION 1 & VERIFICATION 2 LOOP
    // =========================================================================

    private StepLoopStatus runSingleStepWithDualVerification(StageState state, PlanStage.PlannedTask task) throws IOException {
        int stepNum = task.stepNumber();
        int stepMaxVerifyAttempts = limits.getMaxVerifyIterations();
        int stepVerifyAttempt = 0;

        List<String> stepVerifyStateHistory = new ArrayList<>();
        Map<String, Integer> firstSeenStateIdx = new HashMap<>();
        int consecutiveCycleHits = 0;
        String antiCycleNote = "";

        String anchorInfo = (task.anchor() == null || task.anchor().isBlank()) ? "" : " [ANCHOR: " + task.anchor() + "]";
        System.out.printf("%n[Step %d] [%s] %s :: %s%s — %s%n",
                stepNum, task.suggestedAction(), task.file(), task.targetName(), anchorInfo, task.goal());

        String latestStepVerifierFeedback = state.pendingFixContextByStep.remove(stepNum);
        if (latestStepVerifierFeedback == null) latestStepVerifierFeedback = "";
        String movedFromCanceled = state.movedFromCanceledByStep.remove(stepNum);
        if (movedFromCanceled == null) movedFromCanceled = "";
        String prevFaultyDiff = state.previousFaultyDiffByStep.remove(stepNum);
        if (prevFaultyDiff == null) prevFaultyDiff = "";
        String prevBlamedPatchKey = state.previousBlamedPatchKeyByStep.remove(stepNum);
        if (prevBlamedPatchKey == null) prevBlamedPatchKey = "";
        boolean isBlamed = state.explicitlyBlamedSteps.remove(stepNum);
        boolean isFixPass = !latestStepVerifierFeedback.isBlank() || !prevFaultyDiff.isBlank() || isBlamed;
        boolean resumeAtVerify = false;

        if (state.resumedMidStep != null && state.resumedMidStep.stepNumber() == stepNum) {
            MidStepSnapshot ms = state.resumedMidStep;
            state.resumedMidStep = null;
            stepMaxVerifyAttempts = Math.max(1, ms.stepMaxVerifyAttempts());
            stepVerifyAttempt = Math.max(0, ms.stepVerifyAttempt());
            stepVerifyStateHistory.addAll(ms.stepVerifyStateHistory());
            for (int i = 0; i < stepVerifyStateHistory.size(); i++) {
                firstSeenStateIdx.putIfAbsent(stepVerifyStateHistory.get(i), i);
            }
            consecutiveCycleHits = ms.consecutiveCycleHits();
            antiCycleNote = ms.antiCycleNote();
            latestStepVerifierFeedback = ms.latestStepVerifierFeedback();
            movedFromCanceled = ms.movedFromCanceled();
            prevFaultyDiff = ms.prevFaultyDiff();
            prevBlamedPatchKey = ms.prevBlamedPatchKey();
            isBlamed = ms.isBlamed();
            isFixPass = ms.isFixPass();
            resumeAtVerify = ms.awaitingVerify() && state.executedByStep.containsKey(stepNum);
            System.out.printf("  [Resume] Continuing Step %d at %s (attempt %d/%d).%n",
                    stepNum,
                    resumeAtVerify ? "semantic verification of already-applied diff" : "code generation",
                    resumeAtVerify ? stepVerifyAttempt : (stepVerifyAttempt + 1),
                    stepMaxVerifyAttempts);
        }

        while (true) {
            task = state.taskByStep.getOrDefault(stepNum, task);
            Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
            String stepGuidance = state.stepUserGuidance.getOrDefault(stepNum, "");
            ExecuteStep.ExecutedStepRecord rec;

            if (resumeAtVerify) {
                resumeAtVerify = false;
                if (stepVerifyAttempt <= 0) stepVerifyAttempt = 1;
                rec = state.executedByStep.get(stepNum);
            } else {
                stepVerifyAttempt++;

                MidStepSnapshot execSnap = new MidStepSnapshot(
                        stepNum, false, stepVerifyAttempt - 1, stepMaxVerifyAttempts,
                        List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                        latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                        isBlamed, isFixPass);
                state.activeMidStep = execSnap;
                publishCheckpoint(state,
                        String.format("Executing Step %d (%s :: %s, attempt %d/%d)",
                                stepNum, task.file(), task.targetName(), stepVerifyAttempt, stepMaxVerifyAttempts),
                        execSnap, null);

                ExecuteStep.StepFailureFeedback failureFeedback = isFixPass
                        ? new ExecuteStep.StepFailureFeedback(
                                isBlamed,
                                latestStepVerifierFeedback,
                                prevFaultyDiff,
                                prevBlamedPatchKey,
                                List.copyOf(state.priorMistakesByStep.getOrDefault(stepNum, Collections.emptyList())),
                                movedFromCanceled)
                        : null;

                // --- VERIFICATION 1: EXECUTION + DETERMINISTIC PRE-WRITE GUARDS (via ExecuteStep) ---
                rec = executeTaskWithRecovery(
                        state, task, stepGuidance, failureFeedback, isFixPass, false, null);

                if (rec.backtrackRequested() && !rec.backtrackTargetSteps().isEmpty()) {
                    StepLoopStatus btOutcome = handleBacktrackRequest(
                            state, task, rec, rec.backtrackTargetSteps(), rec.backtrackReason(), false);
                    if (btOutcome == StepLoopStatus.BACKTRACKED) {
                        return StepLoopStatus.BACKTRACKED;
                    }
                    isFixPass = true;
                    latestStepVerifierFeedback = "User confirmed earlier step(s) " + rec.backtrackTargetSteps()
                            + " are correct as-is. Do NOT request backtracking; adapt Step " + stepNum + " to work with the existing code on disk.";
                    stepVerifyAttempt--;
                    continue;
                }

                state.executedByStep.put(stepNum, rec);
                state.workingManifest = syncWorkingManifestAfterApply(state.workingManifest, rec);
                refreshCachedExecutedSpansForFile(state, csFile);
            }

            MidStepSnapshot verifySnap = new MidStepSnapshot(
                    stepNum, true, stepVerifyAttempt, stepMaxVerifyAttempts,
                    List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                    latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                    isBlamed, isFixPass);
            state.activeMidStep = verifySnap;
            publishCheckpoint(state,
                    String.format("Verifying Step %d (%s :: %s, attempt %d/%d)",
                            stepNum, task.file(), task.targetName(), stepVerifyAttempt, stepMaxVerifyAttempts),
                    verifySnap, null);

            // --- VERIFICATION 2: ISOLATED PER-STEP SEMANTIC VERIFICATION (via VerifyStep) ---
            System.out.printf("  [Step %d Verify %d/%d] Verifying step diff attains plan goal & nothing extra (think)...%n",
                    stepNum, stepVerifyAttempt, stepMaxVerifyAttempts);

            VerifyStep.StepVerifyResult verify = verifySingleStepWithRecovery(
                    state, task, rec, stepGuidance, antiCycleNote);
            antiCycleNote = "";

            if (verify.fellBackToNoThink()) {
                System.out.printf("  [WARNING] Step %d VerifyStep hit maxReasoningChunks and fell back to no-think mode (verdict=%s).%n",
                        stepNum, verify.passed() ? "PASSED" : "FAILED");
            }

            if (verify.passed()) {
                state.stepUserGuidance.remove(stepNum);
                if (verify.fellBackToNoThink()) {
                    state.noThinkVerifiedSteps.add(stepNum);
                } else {
                    state.noThinkVerifiedSteps.remove(stepNum);
                }
                System.out.printf("  -> [Step %d PASSED%s] %s%n",
                        stepNum,
                        verify.fellBackToNoThink() ? " (NO-THINK FALLBACK)" : "",
                        verify.summary().isBlank() ? "Verified complete with no extra changes." : verify.summary());
                return StepLoopStatus.PASSED;
            }

            Set<Integer> validEarlierTargets = filterValidBacktrackTargets(state, stepNum, verify.backtrackTargetSteps());
            if (verify.backtrackNeeded() && !validEarlierTargets.isEmpty()) {
                StepLoopStatus btOutcome = handleBacktrackRequest(
                        state, task, rec, validEarlierTargets, verify.backtrackReason(), true);
                if (btOutcome == StepLoopStatus.BACKTRACKED) {
                    return StepLoopStatus.BACKTRACKED;
                }
                if (rec.appliedAction() != null) {
                    diffManager.popLastAppliedRecord(csFile, stepNum);
                    state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());
                    refreshCachedExecutedSpansForFile(state, csFile);
                }
                state.executedByStep.remove(stepNum);
                state.noThinkVerifiedSteps.remove(stepNum);
                isFixPass = true;
                isBlamed = true;
                prevFaultyDiff = boundDiffOnHunkBoundary(rec.file(), rec.stepDiff(), budgets.getMaxFeedbackContextChars());
                prevBlamedPatchKey = (rec.appliedAction() != null && rec.generatedCode() != null)
                        ? ExecuteStep.buildPatchKey(rec.appliedAction(), rec.startLine(), rec.endLine(), rec.generatedCode())
                        : "";
                latestStepVerifierFeedback = "User confirmed earlier step(s) " + validEarlierTargets
                        + " are correct as-is and MUST NOT be reverted. Adapt Step " + stepNum
                        + " to work with them. Verifier details: " + VerifyStep.buildStepVerifyFeedbackText(verify);
                continue;
            }

            // --- PER-STEP VERIFY FAILURE & CYCLE DETECTION ---
            String combinedFeedbackText = VerifyStep.buildStepVerifyFeedbackText(verify);
            String stateKey = normalizeDiffForFingerprint(rec.stepDiff())
                    + "\n::STEP_FAIL::\n"
                    + combinedFeedbackText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();

            Integer prevIdx = firstSeenStateIdx.get(stateKey);
            if (prevIdx != null) {
                consecutiveCycleHits++;
                int cycleLen = stepVerifyStateHistory.size() - prevIdx;
                System.out.printf("  [Notice] Step %d repeating error cycle detected (matches attempt %d, cycle length %d, repeat #%d).%n",
                        stepNum, prevIdx + 1, cycleLen, consecutiveCycleHits);
                antiCycleNote = String.format(
                        "ERROR CYCLE DETECTED on Step %d (returned to exact diff+failure state from attempt %d). "
                                + "Only fail if a genuine concrete defect or out-of-scope extra change remains.",
                        stepNum, prevIdx + 1);
            } else {
                firstSeenStateIdx.put(stateKey, stepVerifyStateHistory.size());
                consecutiveCycleHits = 0;
            }
            stepVerifyStateHistory.add(stateKey);

            InteractionController.printDelimiter();
            System.out.printf("[Step %d VERIFY FAILED (Attempt %d/%d)]%n", stepNum, stepVerifyAttempt, stepMaxVerifyAttempts);
            System.out.println("  Verifier Findings: " + combinedFeedbackText);

            boolean confirmedCycle = consecutiveCycleHits >= 2 || rec.stalledOnRepeatedPatch();
            if (stepVerifyAttempt >= stepMaxVerifyAttempts || confirmedCycle) {
                if (confirmedCycle && stepVerifyAttempt < stepMaxVerifyAttempts) {
                    System.out.printf("%n[Notice] Stopping Step %d automatic retries early because the same error cycle repeated without progress.%n",
                            stepNum);
                }
                System.out.println("\n=== STEP " + stepNum + " CURRENT DIFF ===\n"
                        + (rec.stepDiff().isBlank() ? "(No diff generated)" : rec.stepDiff()));

                MidStepSnapshot gateSnap = new MidStepSnapshot(
                        stepNum, true, stepVerifyAttempt, stepMaxVerifyAttempts,
                        List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                        latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                        isBlamed, isFixPass);
                state.activeMidStep = gateSnap;
                publishCheckpoint(state,
                        String.format("Awaiting Verify Limit Gate on Step %d (%d attempt(s))", stepNum, stepVerifyAttempt),
                        gateSnap, null);

                InteractionController.VerifyLimitDecision limitDecision =
                        interaction.awaitVerifyLimitGate("Step " + stepNum + " (" + task.file() + " :: " + task.targetName() + ")", stepVerifyAttempt);

                switch (limitDecision.type()) {
                    case REVERT -> {
                        return StepLoopStatus.ABORT_REVERT;
                    }
                    case KEEP_AND_EXIT -> {
                        return StepLoopStatus.ABORT_KEEP;
                    }
                    case CONTINUE -> {
                        // Stage-local only: do NOT mutate limits or limits.txt
                        stepMaxVerifyAttempts = Math.max(stepMaxVerifyAttempts, stepVerifyAttempt) + limitDecision.extraIterations();
                        stepVerifyStateHistory.clear();
                        firstSeenStateIdx.clear();
                        consecutiveCycleHits = 0;

                        String userFb = limitDecision.feedback() == null ? "" : limitDecision.feedback().trim();
                        if (!userFb.isBlank()) {
                            FeedbackFlowResult fbRes = handleUserFeedbackFlow(state, userFb, stepNum);
                            if (fbRes.status() == FeedbackFlowStatus.REQUEUED_CASCADE) {
                                return StepLoopStatus.REQUEUED_CASCADE;
                            }
                            if (!fbRes.currentStepDirectGuidance().isBlank()) {
                                String existingG = state.stepUserGuidance.getOrDefault(stepNum, "");
                                state.stepUserGuidance.put(stepNum,
                                        existingG.isBlank() ? fbRes.currentStepDirectGuidance()
                                                : existingG + "\n" + fbRes.currentStepDirectGuidance());
                            }
                        }
                    }
                }
            }

            // Undo ONLY this failed attempt of Step `stepNum` before retrying Step `stepNum`
            if (rec.appliedAction() != null) {
                diffManager.popLastAppliedRecord(csFile, stepNum);
                state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());
                refreshCachedExecutedSpansForFile(state, csFile);
            }
            state.executedByStep.remove(stepNum);
            state.noThinkVerifiedSteps.remove(stepNum);

            recordPriorMistake(state.priorMistakesByStep, stepNum, combinedFeedbackText);
            isFixPass = true;
            isBlamed = true;
            prevFaultyDiff = boundDiffOnHunkBoundary(rec.file(), rec.stepDiff(), budgets.getMaxFeedbackContextChars());
            prevBlamedPatchKey = (rec.appliedAction() != null && rec.generatedCode() != null)
                    ? ExecuteStep.buildPatchKey(rec.appliedAction(), rec.startLine(), rec.endLine(), rec.generatedCode())
                    : "";
            latestStepVerifierFeedback = combinedFeedbackText;

            MidStepSnapshot retrySnap = new MidStepSnapshot(
                    stepNum, false, stepVerifyAttempt, stepMaxVerifyAttempts,
                    List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                    latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                    isBlamed, isFixPass);
            state.activeMidStep = retrySnap;
            publishCheckpoint(state,
                    String.format("Retrying Step %d after verify failure (attempt %d/%d)",
                            stepNum, stepVerifyAttempt + 1, stepMaxVerifyAttempts),
                    retrySnap, null);
        }
    }

    // =========================================================================
    // ISOLATED IN-PLACE STEP REFINEMENT (WITH FULL MID-REFINEMENT CHECKPOINTING)
    // =========================================================================

    private StepLoopStatus runIsolatedStepRefinement(StageState state, int stepNum, String initialGuidance) throws IOException {
        PlanStage.PlannedTask task = state.taskByStep.get(stepNum);
        ExecuteStep.ExecutedStepRecord existingRec = state.executedByStep.get(stepNum);
        if (task == null || existingRec == null || initialGuidance == null || initialGuidance.isBlank()) {
            return StepLoopStatus.PASSED;
        }

        Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
        String stepSpecificGuidance = initialGuidance;
        int maxVerifyAttempts = limits.getMaxVerifyIterations();
        int verifyAttempt = 0;
        String latestVerifierFeedback = "";
        String prevFaultyDiff = "";
        String prevBlamedKey = "";
        boolean retryPass = false;
        boolean resumeAtVerify = false;
        ExecuteStep.ExecutedStepRecord resumedRefinedRec = null;

        if (state.resumedMidRefinement != null && state.resumedMidRefinement.stepNumber() == stepNum) {
            MidRefinementSnapshot mr = state.resumedMidRefinement;
            state.resumedMidRefinement = null;
            maxVerifyAttempts = Math.max(1, mr.maxVerifyAttempts());
            verifyAttempt = Math.max(0, mr.verifyAttempt());
            retryPass = mr.retryPass();
            if (mr.stepSpecificGuidance() != null && !mr.stepSpecificGuidance().isBlank()) {
                stepSpecificGuidance = mr.stepSpecificGuidance();
            }
            latestVerifierFeedback = mr.latestVerifierFeedback();
            prevFaultyDiff = mr.prevFaultyDiff();
            prevBlamedKey = mr.prevBlamedKey();
            resumedRefinedRec = mr.lastRefinedRec();
            resumeAtVerify = mr.awaitingVerify() && resumedRefinedRec != null;
            System.out.printf("  [Resume] Continuing in-place refinement for Step %d at %s (attempt %d/%d).%n",
                    stepNum,
                    resumeAtVerify ? "semantic verification of already-applied refinement diff" : "code generation",
                    resumeAtVerify ? verifyAttempt : (verifyAttempt + 1),
                    maxVerifyAttempts);
        }

        String verifyDeltaGuidance = buildRefinementVerifyGuidance(stepNum, stepSpecificGuidance);

        System.out.printf("%n[In-Place Refinement (No Revert) — Step %d] %s :: %s%n  Guidance: %s%n",
                stepNum, task.file(), task.targetName(), stepSpecificGuidance);

        while (true) {
            ExecuteStep.ExecutedStepRecord refinedRec;

            if (resumeAtVerify) {
                resumeAtVerify = false;
                if (verifyAttempt <= 0) verifyAttempt = 1;
                refinedRec = resumedRefinedRec;
                resumedRefinedRec = null;
            } else {
                verifyAttempt++;

                publishCheckpoint(state,
                        String.format("Refining Step %d in-place (%s :: %s, attempt %d/%d)",
                                stepNum, task.file(), task.targetName(), verifyAttempt, maxVerifyAttempts),
                        state.activeMidStep,
                        new MidRefinementSnapshot(stepNum, false, verifyAttempt - 1, maxVerifyAttempts, retryPass,
                                stepSpecificGuidance, latestVerifierFeedback, prevFaultyDiff, prevBlamedKey, null));

                DiffAndPatchManager.LiveLineSpan liveOwnedSpan =
                        diffManager.getLiveSpanOfAppliedStep(csFile, stepNum).orElse(null);

                ExecuteStep.StepFailureFeedback fb = new ExecuteStep.StepFailureFeedback(
                        retryPass,
                        retryPass
                                ? ("Apply this user guidance to Step " + stepNum + "'s existing changes on disk: "
                                   + stepSpecificGuidance + "\nVerifier Fix Required:\n" + latestVerifierFeedback)
                                : ("Apply ONLY this user guidance directly onto Step " + stepNum
                                   + "'s existing changes on disk without touching unrelated code:\n" + stepSpecificGuidance
                                   + (existingRec.stepDiff().isBlank() ? ""
                                      : "\nCurrent Step " + stepNum + " Diff on Disk:\n"
                                        + boundDiffOnHunkBoundary(existingRec.file(), existingRec.stepDiff(), budgets.getMaxFeedbackContextChars()))),
                        prevFaultyDiff,
                        prevBlamedKey,
                        List.copyOf(state.priorMistakesByStep.getOrDefault(stepNum, Collections.emptyList())),
                        "");

                refinedRec = executeTaskWithRecovery(
                        state, task, stepSpecificGuidance, fb, true, true, liveOwnedSpan);

                if (refinedRec.appliedAction() == null) {
                    System.out.printf("  -> [Step %d Refinement] No additional code edit needed.%n", stepNum);
                    return StepLoopStatus.PASSED;
                }

                state.workingManifest = syncWorkingManifestAfterApply(state.workingManifest, refinedRec);
                refreshCachedExecutedSpansForFile(state, csFile);
            }

            publishCheckpoint(state,
                    String.format("Verifying in-place refinement for Step %d (%s :: %s, attempt %d/%d)",
                            stepNum, task.file(), task.targetName(), verifyAttempt, maxVerifyAttempts),
                    state.activeMidStep,
                    new MidRefinementSnapshot(stepNum, true, verifyAttempt, maxVerifyAttempts, retryPass,
                            stepSpecificGuidance, latestVerifierFeedback, prevFaultyDiff, prevBlamedKey, refinedRec));

            System.out.printf("  [Step %d Refinement Verify %d/%d] Verifying updated diff satisfies guidance & nothing extra (think)...%n",
                    stepNum, verifyAttempt, maxVerifyAttempts);

            VerifyStep.StepVerifyResult verify = verifySingleStepWithRecovery(
                    state, task, refinedRec, verifyDeltaGuidance, "");

            if (verify.fellBackToNoThink()) {
                System.out.printf("  [WARNING] Step %d refinement VerifyStep hit maxReasoningChunks and fell back to no-think mode (verdict=%s).%n",
                        stepNum, verify.passed() ? "PASSED" : "FAILED");
            }

            if (verify.passed()) {
                if (verify.fellBackToNoThink()) {
                    state.noThinkVerifiedSteps.add(stepNum);
                } else {
                    state.noThinkVerifiedSteps.remove(stepNum);
                }
                String combinedStepDiff = existingRec.stepDiff().isBlank()
                        ? refinedRec.stepDiff()
                        : (existingRec.stepDiff() + "\n" + refinedRec.stepDiff());
                String combinedSigs = Utils.mergeCsvTokens(existingRec.implementedSignatures(), refinedRec.implementedSignatures());
                DiffAndPatchManager.LiveLineSpan liveSpan = diffManager.getLiveSpanOfAppliedStep(csFile, stepNum).orElse(null);
                int liveStart = liveSpan != null ? liveSpan.startLine() : refinedRec.startLine();
                int liveEnd = liveSpan != null ? liveSpan.endLine() : refinedRec.endLine();

                state.executedByStep.put(stepNum, new ExecuteStep.ExecutedStepRecord(
                        stepNum, refinedRec.file(), refinedRec.targetName(),
                        refinedRec.actionLabel(), refinedRec.appliedAction(),
                        liveStart, liveEnd,
                        refinedRec.appliedAnchorLine(), refinedRec.appliedDelta(),
                        refinedRec.summaryBullet(), combinedSigs,
                        combinedStepDiff, refinedRec.generatedCode(),
                        false, false, Collections.emptySet(), ""));
                refreshCachedExecutedSpansForFile(state, csFile);
                System.out.printf("  -> [Step %d Refinement PASSED%s] %s%n",
                        stepNum,
                        verify.fellBackToNoThink() ? " (NO-THINK FALLBACK)" : "",
                        verify.summary().isBlank() ? "Guidance applied cleanly." : verify.summary());
                return StepLoopStatus.PASSED;
            }

            String feedbackText = VerifyStep.buildStepVerifyFeedbackText(verify);
            InteractionController.printDelimiter();
            System.out.printf("[Step %d Refinement VERIFY FAILED (Attempt %d/%d)]%n  %s%n",
                    stepNum, verifyAttempt, maxVerifyAttempts, feedbackText);

            if (verifyAttempt >= maxVerifyAttempts) {
                System.out.println("\n=== STEP " + stepNum + " REFINEMENT DIFF ===\n" + refinedRec.stepDiff());
                publishCheckpoint(state,
                        String.format("Awaiting Verify Limit Gate on Step %d Refinement (%d attempt(s))", stepNum, verifyAttempt),
                        state.activeMidStep,
                        new MidRefinementSnapshot(stepNum, true, verifyAttempt, maxVerifyAttempts, retryPass,
                                stepSpecificGuidance, latestVerifierFeedback, prevFaultyDiff, prevBlamedKey, refinedRec));

                InteractionController.VerifyLimitDecision limitDecision =
                        interaction.awaitVerifyLimitGate("Step " + stepNum + " Refinement", verifyAttempt);
                if (limitDecision.type() == InteractionController.VerifyLimitType.REVERT) {
                    diffManager.popLastAppliedRecord(csFile, stepNum);
                    state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());
                    refreshCachedExecutedSpansForFile(state, csFile);
                    publishCheckpoint(state,
                            "Reverted failed refinement attempt for Step " + stepNum,
                            state.activeMidStep, null);
                    System.out.println("  [Notice] Reverted failed refinement attempt for Step " + stepNum + "; prior accepted changes preserved.");
                    return StepLoopStatus.PASSED;
                }
                if (limitDecision.type() == InteractionController.VerifyLimitType.KEEP_AND_EXIT) {
                    return StepLoopStatus.ABORT_KEEP;
                }
                maxVerifyAttempts = Math.max(maxVerifyAttempts, verifyAttempt) + limitDecision.extraIterations();
                if (limitDecision.feedback() != null && !limitDecision.feedback().isBlank()) {
                    stepSpecificGuidance = stepSpecificGuidance + "\n" + limitDecision.feedback().trim();
                    verifyDeltaGuidance = buildRefinementVerifyGuidance(stepNum, stepSpecificGuidance);
                }
            }

            diffManager.popLastAppliedRecord(csFile, stepNum);
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());
            refreshCachedExecutedSpansForFile(state, csFile);

            recordPriorMistake(state.priorMistakesByStep, stepNum, feedbackText);
            retryPass = true;
            latestVerifierFeedback = feedbackText;
            prevFaultyDiff = boundDiffOnHunkBoundary(refinedRec.file(), refinedRec.stepDiff(), budgets.getMaxFeedbackContextChars());
            prevBlamedKey = ExecuteStep.buildPatchKey(refinedRec.appliedAction(), refinedRec.startLine(), refinedRec.endLine(), refinedRec.generatedCode());

            publishCheckpoint(state,
                    String.format("Retrying in-place refinement for Step %d (attempt %d/%d)",
                            stepNum, verifyAttempt + 1, maxVerifyAttempts),
                    state.activeMidStep,
                    new MidRefinementSnapshot(stepNum, false, verifyAttempt, maxVerifyAttempts, true,
                            stepSpecificGuidance, latestVerifierFeedback, prevFaultyDiff, prevBlamedKey, null));
        }
    }

    private String buildRefinementVerifyGuidance(int stepNum, String stepSpecificGuidance) {
        return "Refinement delta applied to existing Step " + stepNum + " code on disk: "
                + stepSpecificGuidance
                + " (Other parts of Step " + stepNum + "'s goal already exist on disk outside this delta; "
                + "verify that this delta accurately implements the requested change, matches the revised STEP GOAL, and adds nothing extra.)";
    }

    private void refreshCachedExecutedSpansForFile(StageState state, Path csFile) {
        if (csFile == null || state == null) return;
        String targetFileName = csFile.getFileName().toString();
        for (var entry : new ArrayList<>(state.executedByStep.entrySet())) {
            ExecuteStep.ExecutedStepRecord rec = entry.getValue();
            if (rec == null || !rec.file().equalsIgnoreCase(targetFileName)) continue;
            Optional<DiffAndPatchManager.LiveLineSpan> liveSpan =
                    diffManager.getLiveSpanOfAppliedStep(csFile, rec.stepNumber());
            if (liveSpan.isPresent()) {
                DiffAndPatchManager.LiveLineSpan sp = liveSpan.get();
                if (sp.startLine() != rec.startLine() || sp.endLine() != rec.endLine()) {
                    state.executedByStep.put(rec.stepNumber(), new ExecuteStep.ExecutedStepRecord(
                            rec.stepNumber(), rec.file(), rec.targetName(),
                            rec.actionLabel(), rec.appliedAction(),
                            sp.startLine(), sp.endLine(),
                            rec.appliedAnchorLine(), rec.appliedDelta(),
                            rec.summaryBullet(), rec.implementedSignatures(),
                            rec.stepDiff(), rec.generatedCode(),
                            rec.stalledOnRepeatedPatch(), rec.backtrackRequested(),
                            rec.backtrackTargetSteps(), rec.backtrackReason()));
                }
            }
        }
    }

    // =========================================================================
    // DELEGATION WRAPPERS WITH LOCAL CONTEXT-LIMIT RECOVERY
    // =========================================================================

    private ExecuteStep.ExecutedStepRecord executeTaskWithRecovery(
            StageState state,
            PlanStage.PlannedTask task,
            String stepUserGuidance,
            ExecuteStep.StepFailureFeedback failureFeedback,
            boolean isFixPass,
            boolean directRefinementMode,
            DiffAndPatchManager.LiveLineSpan directRefinementSpan) throws IOException {
        Set<Integer> allowedBacktrackSteps = getAllowedBacktrackStepsForStep(state, task.stepNumber());
        return runWithLocalContextRecovery(
                "Step " + task.stepNumber() + " Execution (" + task.file() + " :: " + task.targetName() + ")",
                () -> executeStep.executeTask(
                        state.contract,
                        task,
                        state.workingManifest,
                        state.trackedFiles,
                        state.executedByStep,
                        allowedBacktrackSteps,
                        stepUserGuidance,
                        failureFeedback,
                        isFixPass,
                        directRefinementMode,
                        directRefinementSpan));
    }

    private VerifyStep.StepVerifyResult verifySingleStepWithRecovery(
            StageState state,
            PlanStage.PlannedTask task,
            ExecuteStep.ExecutedStepRecord rec,
            String stepGuidance,
            String antiCycleNote) throws IOException {
        return runWithLocalContextRecovery(
                "Step " + task.stepNumber() + " Semantic Verification",
                () -> verifyStep.verifyStep(state.contract, task, rec, stepGuidance, antiCycleNote));
    }

    private VerifyStep.GlobalCheckResult runFastGlobalVerificationWithRecovery(
            StageState state,
            String approvedUnderstanding,
            Map<String, String> cumulativeFileDiffs) throws IOException {
        return runWithLocalContextRecovery(
                "Fast End-of-Plan Global Check",
                () -> verifyStep.runFastGlobalVerification(
                        approvedUnderstanding, state.contract, state.executedByStep, cumulativeFileDiffs));
    }

    // =========================================================================
    // BACKTRACK APPROVAL GATE (USER WARNED & MUST APPROVE y / n / c)
    // =========================================================================

    private StepLoopStatus handleBacktrackRequest(
            StageState state,
            PlanStage.PlannedTask currentTask,
            ExecuteStep.ExecutedStepRecord currentRec,
            Set<Integer> requestedEarlierSteps,
            String reason,
            boolean currentRecWasApplied) throws IOException {

        int currentStepNum = currentTask.stepNumber();
        Set<Integer> targetEarlier = filterValidBacktrackTargets(state, currentStepNum, requestedEarlierSteps);
        if (targetEarlier.isEmpty()) {
            return StepLoopStatus.PASSED;
        }

        Set<Integer> dependentSteps = computeDependentStepsForBacktrack(state, targetEarlier, currentStepNum);

        InteractionController.BacktrackDecision decision = interaction.awaitBacktrackApprovalGate(
                currentStepNum, targetEarlier, dependentSteps, reason);

        if (decision.type() == InteractionController.BacktrackDecisionType.NO_KEEP_AND_CONTINUE) {
            state.userLockedSteps.addAll(targetEarlier);
            System.out.println("  [Backtrack Denied] Keeping earlier step(s) " + targetEarlier + " untouched as confirmed by user.");
            return StepLoopStatus.PASSED;
        }

        Set<Integer> toRollback = new LinkedHashSet<>(targetEarlier);
        toRollback.addAll(dependentSteps);

        String backtrackGuidance = (decision.type() == InteractionController.BacktrackDecisionType.REVERT_WITH_GUIDANCE
                && decision.guidance() != null)
                ? decision.guidance().trim()
                : "";

        if (!backtrackGuidance.isBlank()) {
            List<String> btGuidanceTurns = new ArrayList<>();
            btGuidanceTurns.add(backtrackGuidance);
            PreviousProposalSnapshot btPrevSnapshot = null;
            while (true) {
                String layeredBtGuidance = formatLayeredGuidance(btGuidanceTurns);
                Map<Integer, String> guidanceByStep = new LinkedHashMap<>();
                for (int s : targetEarlier) {
                    guidanceByStep.put(s, layeredBtGuidance);
                }
                PlanValidationResult planVal = proposeAndValidatePlanRevision(
                        state, targetEarlier, guidanceByStep, Collections.emptySet(), Collections.emptyList(),
                        toRollback, btPrevSnapshot, layeredBtGuidance, "", "");
                if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.CANCEL) {
                    System.out.println("  [Backtrack Canceled] Plan update canceled; keeping earlier step(s) untouched.");
                    return StepLoopStatus.PASSED;
                }
                if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.REVISE_GUIDANCE) {
                    if (planVal.approvedRevision() != null) {
                        btPrevSnapshot = new PreviousProposalSnapshot(
                                planVal.approvedRevision(), Collections.emptySet(), targetEarlier);
                    }
                    String extra = planVal.revisedGuidance().trim();
                    if (!extra.isEmpty()) {
                        btGuidanceTurns.add(extra);
                    }
                    continue;
                }
                if (planVal.approvedRevision() != null) {
                    commitApprovedPlanUpdatesToTasksAndContract(state, planVal.approvedRevision());
                    backtrackGuidance = layeredBtGuidance;
                }
                break;
            }
        }

        if (currentRecWasApplied && currentRec != null && currentRec.appliedAction() != null) {
            Path curFile = workspaceDir.resolve(currentTask.file()).toAbsolutePath().normalize();
            diffManager.popLastAppliedRecord(curFile, currentStepNum);
            state.executedByStep.remove(currentStepNum);
            state.noThinkVerifiedSteps.remove(currentStepNum);
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, currentTask.file());
            refreshCachedExecutedSpansForFile(state, curFile);
        }

        for (int s : toRollback) {
            ExecuteStep.ExecutedStepRecord oldRec = state.executedByStep.get(s);
            if (oldRec != null && !oldRec.stepDiff().isBlank()) {
                state.previousFaultyDiffByStep.put(s,
                        boundDiffOnHunkBoundary(oldRec.file(), oldRec.stepDiff(), budgets.getMaxFeedbackContextChars()));
            }
            if (targetEarlier.contains(s)) {
                state.explicitlyBlamedSteps.add(s);
                if (oldRec != null && oldRec.appliedAction() != null && oldRec.generatedCode() != null) {
                    state.previousBlamedPatchKeyByStep.put(s,
                            ExecuteStep.buildPatchKey(oldRec.appliedAction(), oldRec.startLine(), oldRec.endLine(), oldRec.generatedCode()));
                }
                String fixNote = "Backtrack requested during Step " + currentStepNum + ": "
                        + (reason == null ? "" : reason.trim());
                if (!backtrackGuidance.isBlank()) {
                    fixNote += "\nUser guidance for this step: " + backtrackGuidance;
                    state.stepUserGuidance.put(s, backtrackGuidance);
                }
                state.pendingFixContextByStep.put(s, fixNote);
            }
        }

        Set<Integer> actuallyRolledBack = performSelectivePhysicalRollback(state, toRollback);
        refreshManifestForSteps(state, actuallyRolledBack);

        state.pendingSteps.addAll(actuallyRolledBack);
        state.pendingSteps.add(currentStepNum);
        int resumeStep = nextPendingWorkStepNumber(state);
        System.out.println("  [Backtrack Approved] Rolled back step(s) " + actuallyRolledBack
                + ". Resuming chronological execution from Step " + resumeStep + ".");
        return StepLoopStatus.BACKTRACKED;
    }

    private Set<Integer> filterValidBacktrackTargets(StageState state, int currentStepNum, Set<Integer> rawTargets) {
        Set<Integer> valid = new LinkedHashSet<>();
        if (rawTargets == null) return valid;
        int currentIdx = getStepOrderIndex(state, currentStepNum);
        for (int s : rawTargets) {
            if (s > 0
                    && getStepOrderIndex(state, s) < currentIdx
                    && state.executedByStep.containsKey(s)
                    && !state.userLockedSteps.contains(s)) {
                valid.add(s);
            }
        }
        return valid;
    }

    // =========================================================================
    // SCOPED FEEDBACK UNDERSTANDING & 4-LEVEL SELECTIVE IMPACT EVALUATION
    // =========================================================================

    private FeedbackFlowResult handleUserFeedbackFlow(
            StageState state,
            String initialFeedback,
            int activeLimitStepNum) throws IOException {

        String firstTurn = initialFeedback == null ? "" : initialFeedback.trim();
        if (firstTurn.isEmpty()) {
            return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
        }

        List<String> guidanceTurns = new ArrayList<>();
        guidanceTurns.add(firstTurn);
        PreviousProposalSnapshot previousSnapshot = null;

        while (true) {
            String currentGuidance = formatLayeredGuidance(guidanceTurns);
            System.out.printf("%n  [Feedback Understanding] Evaluating minimal per-step impact against applied changes (%d guidance turn(s)%s, think)...%n",
                    guidanceTurns.size(),
                    previousSnapshot == null ? "" : ", preserving prior proposed update");
            FeedbackAnalysis analysis = understandUserFeedbackWithRecovery(
                    state, currentGuidance, previousSnapshot, activeLimitStepNum);

            if (analysis.fellBackToNoThink()) {
                System.out.println("  [WARNING] Feedback Understanding hit maxReasoningChunks and fell back to no-think mode. Review the impact breakdown carefully.");
            }

            Set<Integer> validCancels = new LinkedHashSet<>();
            for (int c : analysis.cancelSteps()) {
                if (state.taskByStep.containsKey(c) || state.executedByStep.containsKey(c)) {
                    validCancels.add(c);
                }
            }

            Set<Integer> semanticRevertAndReapply = new LinkedHashSet<>(analysis.revertAndReapplySteps());
            semanticRevertAndReapply.retainAll(state.executedByStep.keySet());
            semanticRevertAndReapply.removeAll(validCancels);

            Set<Integer> inPlaceRefine = new LinkedHashSet<>(analysis.inPlaceRefineSteps());
            inPlaceRefine.retainAll(state.executedByStep.keySet());
            inPlaceRefine.removeAll(validCancels);
            inPlaceRefine.removeAll(semanticRevertAndReapply);

            if (inPlaceRefine.isEmpty() && semanticRevertAndReapply.isEmpty()
                    && validCancels.isEmpty() && analysis.extraTasks().isEmpty()) {
                if (!analysis.perStepGuidance().isEmpty()) {
                    for (int s : analysis.perStepGuidance().keySet()) {
                        if (state.executedByStep.containsKey(s)) {
                            inPlaceRefine.add(s);
                        }
                    }
                } else {
                    for (int m : analysis.mentionedSteps()) {
                        if (state.executedByStep.containsKey(m)) {
                            inPlaceRefine.add(m);
                        }
                    }
                }
            }

            Set<Integer> mentionedDisplay = new LinkedHashSet<>(analysis.mentionedSteps());
            mentionedDisplay.addAll(validCancels);
            mentionedDisplay.addAll(inPlaceRefine);
            mentionedDisplay.addAll(semanticRevertAndReapply);
            mentionedDisplay.retainAll(state.taskByStep.keySet());

            PhysicalRollbackCheckResult physicalCheck = detectDeterministicPhysicalRollbacks(
                    state, semanticRevertAndReapply, validCancels, inPlaceRefine, activeLimitStepNum);

            Set<Integer> physicalReapplyOnly = new LinkedHashSet<>(physicalCheck.physicalCollisionSteps());
            physicalReapplyOnly.removeAll(validCancels);
            physicalReapplyOnly.removeAll(semanticRevertAndReapply);
            inPlaceRefine.removeAll(physicalReapplyOnly);

            Set<Integer> allRevertedForDisplay = new LinkedHashSet<>(semanticRevertAndReapply);
            allRevertedForDisplay.addAll(physicalReapplyOnly);

            Set<Integer> keepUntouched = new LinkedHashSet<>();
            for (PlanStage.PlannedTask t : state.activeTasks) {
                int s = t.stepNumber();
                if (state.executedByStep.containsKey(s)
                        && !validCancels.contains(s)
                        && !allRevertedForDisplay.contains(s)
                        && !inPlaceRefine.contains(s)) {
                    keepUntouched.add(s);
                }
            }

            Set<Integer> unexpectedReverts = new LinkedHashSet<>(allRevertedForDisplay);
            unexpectedReverts.removeAll(analysis.mentionedSteps());
            if (activeLimitStepNum > 0) {
                unexpectedReverts.remove(activeLimitStepNum);
            }
            boolean needsRollbackWarningGate = !unexpectedReverts.isEmpty() || !physicalReapplyOnly.isEmpty();

            if (needsRollbackWarningGate) {
                StringBuilder reasonSb = new StringBuilder();
                if (!analysis.revertReason().isBlank()) {
                    reasonSb.append("- Semantic impact: ").append(analysis.revertReason().trim()).append("\n");
                }
                for (String r : physicalCheck.physicalReasons()) {
                    reasonSb.append("- Physical hunk dependency (re-applied verbatim without plan rewrite): ").append(r).append("\n");
                }
                for (String adv : physicalCheck.advisoryNotes()) {
                    reasonSb.append("- Advisory: ").append(adv).append("\n");
                }

                InteractionController.CascadeDecision decision = interaction.awaitCascadeConfirmationGate(
                        mentionedDisplay,
                        keepUntouched,
                        inPlaceRefine,
                        allRevertedForDisplay,
                        validCancels,
                        analysis.extraTasks().size(),
                        reasonSb.toString().trim());

                if (decision.type() == InteractionController.CascadeDecisionType.CANCEL) {
                    System.out.println("  [Feedback Canceled] Current file changes remain untouched.");
                    return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
                }
                if (decision.type() == InteractionController.CascadeDecisionType.CHANGE_GUIDANCE) {
                    String nextNames = (analysis.updatedExactNames() != null
                            && !analysis.updatedExactNames().isBlank()
                            && !analysis.updatedExactNames().equalsIgnoreCase("NONE"))
                            ? Utils.mergeCsvTokens(state.contract.exactNames(), analysis.updatedExactNames())
                            : state.contract.exactNames();
                    String nextSummary = (analysis.updatedContractSummary() != null
                            && !analysis.updatedContractSummary().isBlank()
                            && !analysis.updatedContractSummary().equalsIgnoreCase("NONE"))
                            ? analysis.updatedContractSummary().trim()
                            : state.contract.summary();
                    ProposedPlanRevision cascadePreview = new ProposedPlanRevision(
                            nextNames, nextSummary, Collections.emptyMap(),
                            new LinkedHashSet<>(validCancels),
                            List.copyOf(analysis.extraTasks()),
                            analysis.fellBackToNoThink());
                    previousSnapshot = new PreviousProposalSnapshot(
                            cascadePreview,
                            new LinkedHashSet<>(inPlaceRefine),
                            new LinkedHashSet<>(semanticRevertAndReapply));

                    String followUp = decision.revisedGuidance().trim();
                    if (!followUp.isEmpty()) {
                        guidanceTurns.add(followUp);
                    }
                    System.out.printf("  [Follow-Up Guidance Added (#%d)] Re-analyzing layered guidance against untouched current diffs...%n",
                            guidanceTurns.size());
                    continue;
                }
            } else {
                System.out.printf("  [Selective Impact] Keep untouched=%s | Refine in-place (no revert)=%s | Revert & re-apply=%s | Cancel=%s | New extra tasks=%d%n",
                        keepUntouched.isEmpty() ? "NONE" : keepUntouched,
                        inPlaceRefine.isEmpty() ? "NONE" : inPlaceRefine,
                        allRevertedForDisplay.isEmpty() ? "NONE" : allRevertedForDisplay,
                        validCancels.isEmpty() ? "NONE" : validCancels,
                        analysis.extraTasks().size());
                for (String adv : physicalCheck.advisoryNotes()) {
                    System.out.println("  [Advisory] " + adv);
                }
            }

            Set<Integer> stepsToModifyInPlan = new LinkedHashSet<>();
            stepsToModifyInPlan.addAll(inPlaceRefine);
            stepsToModifyInPlan.addAll(semanticRevertAndReapply);
            stepsToModifyInPlan.removeAll(validCancels);
            stepsToModifyInPlan.retainAll(state.taskByStep.keySet());

            Map<Integer, String> guidanceByStep = new LinkedHashMap<>();
            for (int s : stepsToModifyInPlan) {
                String g = analysis.perStepGuidance().getOrDefault(s, "").trim();
                if (g.isBlank()) {
                    g = currentGuidance;
                }
                guidanceByStep.put(s, g);
            }

            Set<Integer> plannedRollbackSet = new LinkedHashSet<>(validCancels);
            plannedRollbackSet.addAll(semanticRevertAndReapply);
            plannedRollbackSet.addAll(physicalReapplyOnly);

            PlanValidationResult planVal = proposeAndValidatePlanRevision(
                    state, stepsToModifyInPlan, guidanceByStep, validCancels, analysis.extraTasks(),
                    plannedRollbackSet, previousSnapshot, currentGuidance,
                    analysis.updatedExactNames(), analysis.updatedContractSummary());

            if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.CANCEL) {
                System.out.println("  [Feedback Canceled] Current plan and files remain untouched.");
                return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
            }
            if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.REVISE_GUIDANCE) {
                if (planVal.approvedRevision() != null) {
                    previousSnapshot = new PreviousProposalSnapshot(
                            planVal.approvedRevision(),
                            new LinkedHashSet<>(inPlaceRefine),
                            new LinkedHashSet<>(semanticRevertAndReapply));
                }
                String followUp = planVal.revisedGuidance().trim();
                if (!followUp.isEmpty()) {
                    guidanceTurns.add(followUp);
                }
                System.out.printf("  [Follow-Up Guidance Added (#%d)] Re-analyzing layered guidance while preserving prior proposed update...%n",
                        guidanceTurns.size());
                continue;
            }

            ProposedPlanRevision approved = planVal.approvedRevision();
            commitApprovedPlanUpdatesToTasksAndContract(state, approved);

            // 1. Perform selective physical rollback ONLY for canceled + semanticRevertAndReapply + physicalReapplyOnly
            Map<String, String> canceledDiffsForMigration = new LinkedHashMap<>();
            for (int s : plannedRollbackSet) {
                ExecuteStep.ExecutedStepRecord oldRec = state.executedByStep.get(s);
                if (oldRec != null && !oldRec.stepDiff().isBlank()) {
                    state.previousFaultyDiffByStep.put(s,
                            boundDiffOnHunkBoundary(oldRec.file(), oldRec.stepDiff(), budgets.getMaxFeedbackContextChars()));
                    if (validCancels.contains(s)) {
                        String key = String.format("Canceled Step %d (%s :: %s)",
                                oldRec.stepNumber(), oldRec.file(), oldRec.targetName());
                        canceledDiffsForMigration.put(key, oldRec.stepDiff());
                    }
                }

                if (validCancels.contains(s)) {
                    state.stepUserGuidance.remove(s);
                } else if (semanticRevertAndReapply.contains(s)) {
                    String stepFeedback = guidanceByStep.getOrDefault(s, currentGuidance);
                    state.stepUserGuidance.put(s, stepFeedback);
                    state.explicitlyBlamedSteps.add(s);
                    if (oldRec != null && oldRec.appliedAction() != null && oldRec.generatedCode() != null) {
                        state.previousBlamedPatchKeyByStep.put(s,
                                ExecuteStep.buildPatchKey(oldRec.appliedAction(), oldRec.startLine(), oldRec.endLine(), oldRec.generatedCode()));
                    }
                    state.pendingFixContextByStep.put(s,
                            "Implement fresh on top of the post-rollback live file applying the relevant user feedback for this step (the previous faulty diff has been removed from disk): "
                                    + stepFeedback);
                } else {
                    state.stepUserGuidance.remove(s);
                    state.pendingFixContextByStep.put(s,
                            "Re-apply this unchanged step cleanly on top of the updated file after selective rollback of an earlier step.");
                }
            }

            String migrationCtx = formatBoundedMigrationDiffs(canceledDiffsForMigration, budgets.getMaxFeedbackContextChars());
            Set<Integer> actuallyRolledBack = plannedRollbackSet.isEmpty()
                    ? Collections.emptySet()
                    : performSelectivePhysicalRollback(state, plannedRollbackSet);
            if (!actuallyRolledBack.isEmpty()) {
                refreshManifestForSteps(state, actuallyRolledBack);
            }

            if (!validCancels.isEmpty()) {
                dropCanceledSteps(state, validCancels);
            }

            // 2. Queue rolled-back non-canceled steps for full chronological re-execution
            for (int s : actuallyRolledBack) {
                if (!validCancels.contains(s) && state.taskByStep.containsKey(s)) {
                    state.pendingSteps.add(s);
                    state.pendingRefinements.remove(s);
                    inPlaceRefine.remove(s);
                }
            }

            // 3. Queue IN_PLACE_REFINE steps (excluding activeLimitStepNum if it is already mid-retry)
            for (int s : inPlaceRefine) {
                if (s == activeLimitStepNum) {
                    state.stepUserGuidance.put(activeLimitStepNum, guidanceByStep.getOrDefault(activeLimitStepNum, currentGuidance));
                    continue;
                }
                if (state.executedByStep.containsKey(s) && state.taskByStep.containsKey(s)) {
                    state.pendingRefinements.put(s, guidanceByStep.getOrDefault(s, currentGuidance));
                }
            }

            // 4. Splice approved EXTRA_TASKS chronologically into activeTasks & pendingSteps
            List<PlanStage.PlannedTask> addedExtras = addExtraTasksToState(state, approved.extraTasks());
            if (!migrationCtx.isBlank()) {
                for (PlanStage.PlannedTask extra : addedExtras) {
                    state.movedFromCanceledByStep.put(extra.stepNumber(), migrationCtx);
                }
            }

            // 5. If called from a Verify Limit Gate on `activeLimitStepNum`, check whether earlier work must run first
            if (activeLimitStepNum > 0) {
                int earliestWork = nextPendingWorkStepNumber(state);
                boolean earlierWorkQueued = earliestWork > 0
                        && getStepOrderIndex(state, earliestWork) < getStepOrderIndex(state, activeLimitStepNum);
                boolean activeStepWasRolledBackOrCanceled = actuallyRolledBack.contains(activeLimitStepNum)
                        || validCancels.contains(activeLimitStepNum);

                if (earlierWorkQueued || activeStepWasRolledBackOrCanceled) {
                    if (!actuallyRolledBack.contains(activeLimitStepNum)) {
                        ExecuteStep.ExecutedStepRecord failedRec = state.executedByStep.remove(activeLimitStepNum);
                        if (failedRec != null) {
                            if (failedRec.appliedAction() != null) {
                                Path activeFile = workspaceDir.resolve(failedRec.file()).toAbsolutePath().normalize();
                                diffManager.popLastAppliedRecord(activeFile, activeLimitStepNum);
                                state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(
                                        workspaceDir, state.workingManifest, failedRec.file());
                                refreshCachedExecutedSpansForFile(state, activeFile);
                            }
                            if (!failedRec.stepDiff().isBlank()) {
                                state.previousFaultyDiffByStep.put(activeLimitStepNum,
                                        boundDiffOnHunkBoundary(failedRec.file(), failedRec.stepDiff(), budgets.getMaxFeedbackContextChars()));
                            }
                            if (failedRec.appliedAction() != null && failedRec.generatedCode() != null) {
                                state.previousBlamedPatchKeyByStep.put(activeLimitStepNum,
                                        ExecuteStep.buildPatchKey(failedRec.appliedAction(), failedRec.startLine(), failedRec.endLine(), failedRec.generatedCode()));
                            }
                        }
                    }
                    if (!validCancels.contains(activeLimitStepNum) && state.taskByStep.containsKey(activeLimitStepNum)) {
                        state.pendingSteps.add(activeLimitStepNum);
                    }
                    publishCheckpoint(state,
                            "Queued selective updates chronologically from Step " + nextPendingWorkStepNumber(state),
                            null, null);
                    return new FeedbackFlowResult(FeedbackFlowStatus.REQUEUED_CASCADE, "");
                }

                publishCheckpoint(state, "Updated Step " + activeLimitStepNum + " plan per user feedback",
                        state.activeMidStep, null);
                return new FeedbackFlowResult(FeedbackFlowStatus.APPLIED_NON_CASCADING, "");
            }

            int nextWork = nextPendingWorkStepNumber(state);
            publishCheckpoint(state,
                    nextWork < 0
                            ? "Applied approved feedback update"
                            : ("Queued selective feedback updates starting at Step " + nextWork),
                    null, null);
            return new FeedbackFlowResult(
                    actuallyRolledBack.isEmpty() ? FeedbackFlowStatus.APPLIED_NON_CASCADING : FeedbackFlowStatus.REQUEUED_CASCADE,
                    "");
        }
    }

    private String formatLayeredGuidance(List<String> guidanceTurns) {
        if (guidanceTurns == null || guidanceTurns.isEmpty()) {
            return "";
        }
        if (guidanceTurns.size() == 1) {
            return guidanceTurns.get(0).trim();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("INITIAL FEEDBACK:\n").append(guidanceTurns.get(0).trim());
        for (int i = 1; i < guidanceTurns.size(); i++) {
            sb.append("\n\nFOLLOW-UP GUIDANCE ").append(i)
              .append(" (INCREMENTALLY REFINES / OVERRIDES ONLY CONFLICTING PARTS; KEEPS ALL OTHER GOOD PROPOSED CHANGES & NON-CONFLICTING REQUIREMENTS):\n")
              .append(guidanceTurns.get(i).trim());
        }
        return sb.toString().trim();
    }

    private String formatPreviousProposalForPrompt(StageState state, PreviousProposalSnapshot prev) {
        if (prev == null || prev.proposal() == null) {
            return "";
        }
        ProposedPlanRevision p = prev.proposal();
        StringBuilder sb = new StringBuilder();
        sb.append("=== PREVIOUS PROPOSED PLAN UPDATE (WHAT THE USER JUST REVIEWED — PRESERVE ALL GOOD PARTS) ===\n");

        if (p.exactNames() != null && !p.exactNames().equals(state.contract.exactNames())) {
            sb.append("PROPOSED EXACT_NAMES: ").append(p.exactNames()).append("\n");
        }
        if (p.contractSummary() != null && !p.contractSummary().equals(state.contract.summary())) {
            sb.append("PROPOSED CONTRACT_SUMMARY: ").append(p.contractSummary()).append("\n");
        }

        Set<Integer> listedSteps = new LinkedHashSet<>();
        if (prev.inPlaceRefineSteps() != null) listedSteps.addAll(prev.inPlaceRefineSteps());
        if (prev.semanticRevertSteps() != null) listedSteps.addAll(prev.semanticRevertSteps());
        if (p.updatedTasksByStep() != null) listedSteps.addAll(p.updatedTasksByStep().keySet());

        for (int s : listedSteps) {
            if (p.cancelSteps() != null && p.cancelSteps().contains(s)) continue;
            PlanStage.PlannedTask t = (p.updatedTasksByStep() != null && p.updatedTasksByStep().containsKey(s))
                    ? p.updatedTasksByStep().get(s)
                    : state.taskByStep.get(s);
            if (t == null) continue;
            String tag = (prev.semanticRevertSteps() != null && prev.semanticRevertSteps().contains(s))
                    ? "PROPOSED REVERT_AND_REAPPLY"
                    : "PROPOSED IN_PLACE_REFINE";
            String anchor = (t.anchor() == null || t.anchor().isBlank()) ? "NONE" : t.anchor();
            String deps = t.dependencies().isEmpty() ? "NONE" : String.join(", ", t.dependencies());
            sb.append(String.format("- [%s] STEP %d: ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                    tag, s, t.suggestedAction().name(), t.file(), t.targetType(), t.targetName(), anchor, deps, t.goal()));
        }

        if (p.cancelSteps() != null) {
            for (int c : p.cancelSteps()) {
                PlanStage.PlannedTask t = state.taskByStep.get(c);
                if (t != null) {
                    sb.append(String.format("- [PROPOSED CANCEL] STEP %d: [%s] %s (%s: %s) — %s%n",
                            c, t.suggestedAction().name(), t.file(), t.targetType(), t.targetName(), t.goal()));
                }
            }
        }

        int previewNextStep = state.nextStepNumber;
        if (p.extraTasks() != null) {
            for (PlacedExtraTask placed : p.extraTasks()) {
                PlanStage.PlannedTask et = placed.task();
                int assigned = Math.max(previewNextStep, et.stepNumber());
                previewNextStep = assigned + 1;
                String place = placed.anchorStepNumber() <= 0
                        ? "END"
                        : ((placed.insertBefore() ? "BEFORE_STEP " : "AFTER_STEP ") + placed.anchorStepNumber());
                String anchor = (et.anchor() == null || et.anchor().isBlank()) ? "NONE" : et.anchor();
                String deps = et.dependencies().isEmpty() ? "NONE" : String.join(", ", et.dependencies());
                sb.append(String.format("- [PROPOSED ADDED STEP %d] PLACE: %s | ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                        assigned, place, et.suggestedAction().name(), et.file(), et.targetType(), et.targetName(), anchor, deps, et.goal()));
            }
        }

        return sb.toString().trim();
    }

    private List<String> detectOmittedPreviousProposalItems(
            StageState state,
            PreviousProposalSnapshot prev,
            ProposedPlanRevision current) {
        List<String> omitted = new ArrayList<>();
        if (prev == null || prev.proposal() == null || current == null) {
            return omitted;
        }
        ProposedPlanRevision oldProp = prev.proposal();

        if (oldProp.updatedTasksByStep() != null) {
            for (var entry : oldProp.updatedTasksByStep().entrySet()) {
                int s = entry.getKey();
                if (current.cancelSteps() != null && current.cancelSteps().contains(s)) continue;
                boolean stillModified = current.updatedTasksByStep() != null && current.updatedTasksByStep().containsKey(s);
                if (!stillModified) {
                    PlanStage.PlannedTask t = entry.getValue();
                    omitted.add(String.format("- Previously proposed [MODIFIED] Step %d (%s :: %s) is no longer in this update.",
                            s, t.file(), t.targetName()));
                }
            }
        }

        if (oldProp.extraTasks() != null && !oldProp.extraTasks().isEmpty()) {
            Set<String> newExtraKeys = new HashSet<>();
            if (current.extraTasks() != null) {
                for (PlacedExtraTask ne : current.extraTasks()) {
                    newExtraKeys.add(buildExtraTaskIdentityKey(ne.task()));
                }
            }
            int previewNextStep = state.nextStepNumber;
            for (PlacedExtraTask oe : oldProp.extraTasks()) {
                PlanStage.PlannedTask et = oe.task();
                int assigned = Math.max(previewNextStep, et.stepNumber());
                previewNextStep = assigned + 1;
                if (!newExtraKeys.contains(buildExtraTaskIdentityKey(et))) {
                    omitted.add(String.format("- Previously proposed [ADDED] Step %d ([%s] %s :: %s) was omitted in this update.",
                            assigned, et.suggestedAction(), et.file(), et.targetName()));
                }
            }
        }
        return omitted;
    }

    private String buildExtraTaskIdentityKey(PlanStage.PlannedTask t) {
        if (t == null) return "";
        return t.suggestedAction().name() + "|"
                + t.file().toLowerCase(Locale.ROOT) + "|"
                + Utils.extractBareIdentifier(t.targetName()).toLowerCase(Locale.ROOT);
    }

    private int countDiffLines(String stepDiff) {
        if (stepDiff == null || stepDiff.isBlank()) return 0;
        int count = 0;
        for (String line : stepDiff.split("\\r?\\n")) {
            if ((line.startsWith("+") && !line.startsWith("+++"))
                    || (line.startsWith("-") && !line.startsWith("---"))) {
                count++;
            }
        }
        return count;
    }

    private FeedbackAnalysis understandUserFeedbackWithRecovery(
            StageState state,
            String userFeedback,
            PreviousProposalSnapshot previousSnapshot,
            int activeLimitStepNum) throws IOException {
        return runWithLocalContextRecovery("Feedback Understanding",
                () -> understandUserFeedbackOnce(state, userFeedback, previousSnapshot, activeLimitStepNum));
    }

    private FeedbackAnalysis understandUserFeedbackOnce(
            StageState state,
            String userFeedback,
            PreviousProposalSnapshot previousSnapshot,
            int activeLimitStepNum) throws IOException {

        StringBuilder stepLog = new StringBuilder();
        for (PlanStage.PlannedTask pt : state.activeTasks) {
            ExecuteStep.ExecutedStepRecord rec = state.executedByStep.get(pt.stepNumber());
            if (rec != null) {
                int diffLines = countDiffLines(rec.stepDiff());
                Set<Integer> previewCascade = previewSelectiveRollbackCascades(state, Set.of(rec.stepNumber()));
                previewCascade.remove(rec.stepNumber());
                int totalDiscardedLines = diffLines;
                for (int cStep : previewCascade) {
                    ExecuteStep.ExecutedStepRecord cRec = state.executedByStep.get(cStep);
                    if (cRec != null) {
                        totalDiscardedLines += countDiffLines(cRec.stepDiff());
                    }
                }
                String costInfo = previewCascade.isEmpty()
                        ? String.format("%d diff line(s) | 0 cascades", diffLines)
                        : String.format("%d diff line(s) | revert would cascade: Steps %s (%d total diff lines discarded)",
                                diffLines, previewCascade, totalDiscardedLines);

                stepLog.append(String.format("%d. [APPLIED: %s] %s (%s, Lines %d-%d | %s): %s | SIGNATURES: %s%n",
                        rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                        rec.startLine(), rec.endLine(), costInfo, rec.summaryBullet(), rec.implementedSignatures()));
            } else {
                stepLog.append(String.format("%d. [PENDING: %s] %s (%s): %s%n",
                        pt.stepNumber(), pt.suggestedAction(), pt.file(), pt.targetName(), pt.goal()));
            }
        }

        Map<String, String> fileDiffs = collectFileDiffMap(state.trackedFiles);
        List<String> hunkChunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(fileDiffs, budgets.getMaxVerifyChunkChars());
        List<String> workspaceFiles = listWorkspaceCsFiles();
        String compactManifestIndex = Utils.buildCompactManifestIndex(state.workingManifest);
        String onDemandExistingCode = buildOnDemandExistingCodeContext(state, userFeedback);
        String previousProposalBlock = formatPreviousProposalForPrompt(state, previousSnapshot);

        String sysPrompt = """
            Evaluate USER FEEDBACK strictly against the APPLIED STEPS and CURRENT LIVE DIFFS (plus any PREVIOUS PROPOSED PLAN UPDATE and referenced existing code) and choose the SMALLEST possible set of edits needed.
            CRITICAL MINIMAL-CHANGE, INCREMENTAL-PRESERVATION, SCOPING & GROUNDING RULES:
            1) INCREMENTAL DELTA-PRESERVATION WHEN REVISING A PREVIOUS PROPOSAL:
               * If `PREVIOUS PROPOSED PLAN UPDATE` is shown, treat the latest `FOLLOW-UP GUIDANCE` as an INCREMENTAL PATCH to that proposed plan update — NOT a reset from scratch.
               * PRESERVE and RE-EMIT every non-conflicting modified step (`IN_PLACE_REFINE_STEPS` / `REVERT_AND_REAPPLY_STEPS` + `PER_STEP_GUIDANCE`), `CANCEL_STEPS`, and `EXTRA_TASKS` from `PREVIOUS PROPOSED PLAN UPDATE` so no previously approved/good change is lost.
               * Resolve any reference to a newly added preview step number (e.g., "Step 32") directly from `[PROPOSED ADDED STEP <n>]` inside `PREVIOUS PROPOSED PLAN UPDATE` (for example, if the user says "Step 32 was good, also apply that to FuncB and FuncC", KEEP Step 32 and ALL other good items from `PREVIOUS PROPOSED PLAN UPDATE`, and ADD new `EXTRA_TASKS` for FuncB and FuncC).
            2) STRICT TARGET-SCOPE ISOLATION (NEVER OVER-GENERALIZE REMOVALS OR CHANGES):
               * If USER FEEDBACK asks to remove, revert, or change a call/edit in a SPECIFIC function, file, or step (e.g., "remove the call added to FuncA"), apply that removal/change ONLY to that named function/step.
               * NEVER generalize a removal or edit to other functions or steps that have similar calls/edits unless the user explicitly says "all" or explicitly names those other functions/steps.
            3) LAYERED GUIDANCE:
               * When USER FEEDBACK contains `INITIAL FEEDBACK` plus `FOLLOW-UP GUIDANCE 1..N`, satisfy ALL non-conflicting requirements across every turn; where a later turn conflicts with an earlier turn, the later turn overrides ONLY the conflicting part.
            4) SMALL FIX VS. REVERT COST (USE THE METRICS ON EACH STEP):
               * Prefer a small forward `EXTRA_TASK` (on the live file, with ZERO reverts) over `REVERT_AND_REAPPLY_STEPS` whenever:
                 - The requested fix only changes a small fraction of the step's diff (e.g., a few lines/statements or <= ~25% of the step's diff lines while most of the step is correct), OR
                 - Reverting the step would discard a large diff or physically cascade to other passing steps (`revert would cascade: Steps [...]`), whereas a small targeted forward `EXTRA_TASK` avoids any rollback.
               * Forward structural/reorganization requests (e.g., moving members inside a class, grouping into a #region, formatting) MUST use ONLY minimal forward `EXTRA_TASKS` with `IN_PLACE_REFINE_STEPS: NONE` and `REVERT_AND_REAPPLY_STEPS: NONE`.
               * Reserve `REVERT_AND_REAPPLY_STEPS` for cases where most of the step's diff is wrong/unusable, or where the step is small with `0 cascades` and redoing it cleanly is simpler than patching forward.
            5) CONTRACT-PRESERVING REVERT-AND-FIX -> KEEP DOWNSTREAM STEPS UNTOUCHED:
               * When reverting & fixing Step S fixes a defect internal to Step S (or restores expected behavior/signatures) so that downstream steps already on disk will work identically once Step S is fixed, classify ALL those downstream steps as `KEEP_UNTOUCHED` (do NOT put them in `IN_PLACE_REFINE_STEPS`, `REVERT_AND_REAPPLY_STEPS`, or `PER_STEP_GUIDANCE`).
               * Only mark a downstream step as affected if (a) USER FEEDBACK directly asks to change that downstream step's own behavior, or (b) the fixed Step S intentionally changes a symbol name, signature, or contract that the downstream step calls.
               * Even when a downstream step does need an update, if it only needs to ADD code (not remove/rewrite its existing lines), use `IN_PLACE_REFINE_STEPS` (or an additive `EXTRA_TASK`) — NEVER `REVERT_AND_REAPPLY_STEPS`.
            6) IMPLEMENTED-ONLY GROUNDING & REVERTED-CODE FENCING:
               * NEVER plan edits to modify or remove code/symbols that were NOT actually implemented on disk (check CURRENT LIVE DIFFS and on-disk code; do not assume something exists just because it was discussed or appears in CONTRACT_SUMMARY).
               * Whenever a step is placed in `REVERT_AND_REAPPLY_STEPS` or `CANCEL_STEPS`, its entire diff will be REMOVED from disk before execution resumes. Neither that step's rewritten goal nor ANY other step or `EXTRA_TASK` may target, anchor on, modify, or assume anything introduced by that reverted diff.
            7) NO DOUBLE-HANDLING & SCOPED PER_STEP_GUIDANCE:
               * Never handle the same change in both `EXTRA_TASKS` and `IN_PLACE_REFINE_STEPS`/`REVERT_AND_REAPPLY_STEPS`.
               * Emit `PER_STEP_GUIDANCE` ONLY for steps listed in `IN_PLACE_REFINE_STEPS` or `REVERT_AND_REAPPLY_STEPS`, containing ONLY the concrete feedback slice relevant to that step.
            8) 4-LEVEL IMPACT CLASSIFICATION:
               * KEEP_UNTOUCHED: Omit from IN_PLACE_REFINE_STEPS, REVERT_AND_REAPPLY_STEPS, and CANCEL_STEPS.
               * IN_PLACE_REFINE_STEPS (NO REVERT): Existing diff stays valid; only needs code added or a small localized in-place edit.
               * REVERT_AND_REAPPLY_STEPS (ROLLBACK REQUIRED): Existing diff lines must be removed/rewritten because most of the step is wrong or directly contradicted.
               * CANCEL_STEPS (REVERT & DROP): Existing step should be permanently dropped/moved to another file.
               * EXTRA_TASKS: Minimal forward tasks on the live file (`PLACE: BEFORE_STEP <n>`, `PLACE: AFTER_STEP <n>`, or `PLACE: END`).
            - USER FEEDBACK has highest priority and overrides prior contract details when conflicting.
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <concise cost-aware minimal-change analysis: what is preserved from PREVIOUS PROPOSED PLAN UPDATE, exact single-target scoping, diff size & cascade comparison, why downstream steps stay untouched, and verification that all targets exist on post-rollback disk>
            MENTIONED_STEPS: <comma-separated existing step integers referenced for context, or NONE>
            IN_PLACE_REFINE_STEPS: <comma-separated applied step integers to update/extend in-place WITHOUT reverting, or NONE>
            REVERT_AND_REAPPLY_STEPS: <comma-separated applied step integers whose existing diff must be reverted & re-applied, or NONE>
            CANCEL_STEPS: <comma-separated existing step integers to revert and drop permanently, or NONE>
            REVERT_REASON: <concrete reason why each REVERT_AND_REAPPLY / CANCEL step requires rollback, or NONE>
            UPDATED_EXACT_NAMES: <comma-separated any new/renamed identifiers, or NONE>
            UPDATED_CONTRACT_SUMMARY: <updated global constraints summary if changed, or NONE>
            OVERALL_SUMMARY: <1-2 sentence summary of the minimal feedback plan>
            PER_STEP_GUIDANCE:
            - STEP <n>: <ONLY the specific feedback relevant to step n>
            (or NONE)
            EXTRA_TASKS:
            - PLACE: <BEFORE_STEP n | AFTER_STEP n | END> | ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
            (or NONE)
            """;

        StringBuilder basePrompt = new StringBuilder();
        basePrompt.append("=== USER FEEDBACK (HIGHEST PRIORITY) ===\n").append(userFeedback).append("\n\n");
        if (!previousProposalBlock.isBlank()) {
            basePrompt.append(previousProposalBlock).append("\n\n");
        }
        if (activeLimitStepNum > 0) {
            basePrompt.append("=== CURRENTLY ACTIVE STEP AT LIMIT GATE ===\nStep ").append(activeLimitStepNum).append("\n\n");
        }
        if (!workspaceFiles.isEmpty()) {
            basePrompt.append("=== AVAILABLE WORKSPACE .CS FILES ===\n")
                      .append(String.join(", ", workspaceFiles)).append("\n\n");
        }
        basePrompt.append("=== CURRENT PLAN & APPLIED STEPS ON DISK (CHRONOLOGICAL ORDER + ROLLBACK COST) ===\n")
                  .append(stepLog.isEmpty() ? "(None yet)" : stepLog).append("\n");
        basePrompt.append("=== CURRENT SHARED CONTRACT ===\n")
                  .append("EXACT_NAMES: ").append(state.contract.exactNames()).append("\n")
                  .append("CONTRACT_SUMMARY: ").append(state.contract.summary()).append("\n\n");
        if (!compactManifestIndex.isBlank()
                && compactManifestIndex.length() <= budgets.getMaxReferenceContextChars()) {
            basePrompt.append("=== RELEVANT WORKSPACE SYMBOLS INDEX (EXISTING CODE FOR EXTRA_TASKS) ===\n")
                      .append(compactManifestIndex).append("\n\n");
        }
        if (!onDemandExistingCode.isBlank()) {
            basePrompt.append(onDemandExistingCode).append("\n\n");
        }

        String chosenPrompt;
        if (hunkChunks.isEmpty()) {
            chosenPrompt = basePrompt + "=== CURRENT LIVE DIFFS ===\n(No diffs on disk yet)";
        } else if (hunkChunks.size() == 1
                && !llamaClient.wouldExceedContextBudget(sysPrompt, basePrompt + "=== CURRENT LIVE DIFFS ===\n" + hunkChunks.get(0))) {
            chosenPrompt = basePrompt + "=== CURRENT LIVE DIFFS ===\n" + hunkChunks.get(0);
        } else {
            System.out.printf("  [Feedback Understanding] Diffs span %d hunk-aligned chunk(s); analyzing per chunk...%n",
                    hunkChunks.size());
            String chunkNotes = analyzeDiffChunksForUserGuidance(userFeedback, stepLog.toString(), hunkChunks);
            chosenPrompt = basePrompt + "=== HUNK-BY-HUNK IMPACT ANALYSIS OF CURRENT LIVE DIFFS ===\n" + chunkNotes;
        }

        resetThinkFallbackFlag();
        String response = callThinkTracked(sysPrompt, chosenPrompt);
        return parseFeedbackAnalysis(
                response, state.nextStepNumber, activeLimitStepNum, userFeedback, state, didTurnFallbackToNoThink());
    }

    private String buildOnDemandExistingCodeContext(StageState state, String userFeedback) {
        if (userFeedback == null || userFeedback.isBlank()
                || state.workingManifest == null || state.workingManifest.isBlank()) {
            return "";
        }

        Set<String> appliedTargetsLower = new HashSet<>();
        for (ExecuteStep.ExecutedStepRecord rec : state.executedByStep.values()) {
            appliedTargetsLower.add(Utils.extractBareIdentifier(rec.targetName()).toLowerCase(Locale.ROOT));
        }

        int charBudget = Math.max(800, budgets.getMaxReferenceContextChars() / 2);
        int maxLines = Math.max(15, Math.min(budgets.getMaxInspectChunkLines(), budgets.getMaxDepSnippetLines()));
        StringBuilder sb = new StringBuilder();

        for (Utils.ManifestEntry entry : Utils.parseManifestItems(state.workingManifest)) {
            if (sb.length() >= charBudget) break;
            if (entry.bareName().length() < 3) continue;
            if (appliedTargetsLower.contains(entry.bareName().toLowerCase(Locale.ROOT))) continue;
            if (!Utils.containsWholeIdentifier(userFeedback, entry.bareName(), true)) continue;

            Path csFile = workspaceDir.resolve(entry.file()).toAbsolutePath().normalize();
            if (!Files.exists(csFile)) continue;
            try {
                Optional<DiffAndPatchManager.LiveLineSpan> liveSpan =
                        DiffAndPatchManager.resolveLiveSymbolSpan(csFile, entry.type(), entry.name(), userFeedback);
                int s = liveSpan.map(DiffAndPatchManager.LiveLineSpan::startLine).orElse(entry.startLine());
                int e = liveSpan.map(DiffAndPatchManager.LiveLineSpan::endLine).orElse(entry.endLine());
                int boundedEnd = Math.min(e, s + maxLines - 1);
                String numbered = readNumberedLinesSlice(csFile, s, boundedEnd);
                String block = String.format("[%s :: %s (Live Lines %d-%d%s)]%n%s%n%n",
                        entry.file(), entry.name(), s, boundedEnd,
                        boundedEnd < e ? " of " + e : "", numbered);
                if (sb.length() + block.length() <= charBudget) {
                    sb.append(block);
                }
            } catch (IOException ignored) {
            }
        }

        if (sb.isEmpty()) return "";
        return "=== REFERENCED EXISTING CODE ON DISK (ON-DEMAND FOR EXTRA_TASKS) ===\n" + sb.toString().trim();
    }

    private PhysicalRollbackCheckResult detectDeterministicPhysicalRollbacks(
            StageState state,
            Set<Integer> revertAndReapplySteps,
            Set<Integer> cancelSteps,
            Set<Integer> inPlaceRefineSteps,
            int activeLimitStepNum) {

        Set<Integer> physicalCollisions = new LinkedHashSet<>();
        List<String> physicalReasons = new ArrayList<>();
        List<String> advisoryNotes = new ArrayList<>();

        Set<Integer> actualRemovals = new LinkedHashSet<>();
        for (int s : revertAndReapplySteps) {
            if (state.executedByStep.containsKey(s) && s != activeLimitStepNum) {
                actualRemovals.add(s);
            }
        }
        for (int c : cancelSteps) {
            if (state.executedByStep.containsKey(c)) {
                actualRemovals.add(c);
            }
        }

        if (!actualRemovals.isEmpty()) {
            Set<Integer> previewRemoved = previewSelectiveRollbackCascades(state, actualRemovals);
            for (int r : previewRemoved) {
                if (!actualRemovals.contains(r) && state.executedByStep.containsKey(r)) {
                    physicalCollisions.add(r);
                }
            }
            if (!physicalCollisions.isEmpty()) {
                physicalReasons.add(String.format(
                        "Reverting step(s) %s physically invalidates same-file line anchors/hunks of step(s) %s, which cannot be replayed without rolling back and re-applying them.",
                        actualRemovals, physicalCollisions));
            }

            Set<Integer> accounted = new LinkedHashSet<>(actualRemovals);
            accounted.addAll(physicalCollisions);
            accounted.addAll(inPlaceRefineSteps);

            Set<Integer> relatedProbe = new LinkedHashSet<>(actualRemovals);
            int earliest = getEarliestOrderStep(state, relatedProbe);
            if (earliest > 0) {
                expandTransitiveRelatedSubsequentSteps(state, earliest, relatedProbe);
            }
            Set<Integer> unmentionedRelated = new LinkedHashSet<>();
            for (int s : relatedProbe) {
                if (!accounted.contains(s) && state.executedByStep.containsKey(s)) {
                    unmentionedRelated.add(s);
                }
            }
            if (!unmentionedRelated.isEmpty()) {
                advisoryNotes.add("Downstream step(s) " + unmentionedRelated
                        + " share file/symbols with reverted step(s) " + actualRemovals
                        + " and are being kept untouched on disk (re-verified via end-of-plan global check).");
            }
        }

        return new PhysicalRollbackCheckResult(physicalCollisions, physicalReasons, advisoryNotes);
    }

    private FeedbackAnalysis parseFeedbackAnalysis(
            String response,
            int nextStepNumber,
            int activeLimitStepNum,
            String rawFeedback,
            StageState state,
            boolean fellBackToNoThink) {

        String normalized = stripMarkdownLabels(response);
        Set<Integer> mentioned = Utils.parseIntSet(extractField(normalized, "MENTIONED_STEPS:"));
        Set<Integer> inPlaceRefine = Utils.parseIntSet(extractField(normalized, "IN_PLACE_REFINE_STEPS:"));
        Set<Integer> revertAndReapply = Utils.parseIntSet(extractField(normalized, "REVERT_AND_REAPPLY_STEPS:"));
        Set<Integer> cancels = Utils.parseIntSet(extractField(normalized, "CANCEL_STEPS:"));
        String revertReason = Utils.extractSectionBounded(normalized, "REVERT_REASON:",
                List.of("UPDATED_EXACT_NAMES:", "UPDATED_CONTRACT_SUMMARY:", "OVERALL_SUMMARY:", "PER_STEP_GUIDANCE:", "EXTRA_TASKS:"), true);
        String updatedNames = extractField(normalized, "UPDATED_EXACT_NAMES:");
        String updatedSummary = Utils.extractSectionBounded(normalized, "UPDATED_CONTRACT_SUMMARY:",
                List.of("OVERALL_SUMMARY:", "PER_STEP_GUIDANCE:", "EXTRA_TASKS:"), true);
        String overallSummary = Utils.extractSectionBounded(normalized, "OVERALL_SUMMARY:",
                List.of("PER_STEP_GUIDANCE:", "EXTRA_TASKS:"), true);
        String perStepBlock = Utils.extractSectionBounded(normalized, "PER_STEP_GUIDANCE:",
                List.of("EXTRA_TASKS:"), true);
        String extraBlock = extractBlockAfter(normalized, "EXTRA_TASKS:");

        Map<Integer, String> perStepGuidance = parseStepFeedbackBlock(perStepBlock);
        List<PlacedExtraTask> extraTasks = parsePlacedExtraTasks(extraBlock, nextStepNumber);

        if (mentioned.isEmpty() && inPlaceRefine.isEmpty() && revertAndReapply.isEmpty()
                && cancels.isEmpty() && perStepGuidance.isEmpty() && extraTasks.isEmpty()) {
            if (activeLimitStepNum > 0) {
                mentioned.add(activeLimitStepNum);
                inPlaceRefine.add(activeLimitStepNum);
                perStepGuidance.put(activeLimitStepNum, rawFeedback);
            } else {
                String fbLower = rawFeedback.toLowerCase(Locale.ROOT);
                for (ExecuteStep.ExecutedStepRecord rec : state.executedByStep.values()) {
                    if (fbLower.contains(rec.file().toLowerCase(Locale.ROOT))
                            || fbLower.contains(rec.targetName().toLowerCase(Locale.ROOT))) {
                        mentioned.add(rec.stepNumber());
                        inPlaceRefine.add(rec.stepNumber());
                        perStepGuidance.put(rec.stepNumber(), rawFeedback);
                    }
                }
            }
        }

        return new FeedbackAnalysis(
                mentioned, inPlaceRefine, revertAndReapply, cancels, revertReason,
                perStepGuidance, updatedNames, updatedSummary, extraTasks, overallSummary, fellBackToNoThink);
    }

    private List<PlacedExtraTask> parsePlacedExtraTasks(String rawBlock, int startStepNumber) {
        List<PlacedExtraTask> out = new ArrayList<>();
        if (rawBlock == null || rawBlock.isBlank() || rawBlock.trim().equalsIgnoreCase("NONE")) {
            return out;
        }
        int stepNum = Math.max(1, startStepNumber);
        for (String rawLine : rawBlock.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.equalsIgnoreCase("NONE") || !line.contains("|")) continue;
            int anchorStep = -1;
            boolean before = false;
            Matcher pm = PLACE_CLAUSE_PATTERN.matcher(line);
            if (pm.find()) {
                String dir = pm.group(1).toUpperCase(Locale.ROOT);
                if (!"END".equals(dir) && pm.group(2) != null) {
                    anchorStep = Integer.parseInt(pm.group(2));
                    before = "BEFORE_STEP".equals(dir);
                }
            }
            List<PlanStage.PlannedTask> parsed = PlanStage.parsePlannedTasks(line, stepNum);
            if (!parsed.isEmpty()) {
                out.add(new PlacedExtraTask(anchorStep, before, parsed.get(0)));
                stepNum++;
            }
        }
        return out;
    }

    private void dropCanceledSteps(StageState state, Set<Integer> stepsToCancel) {
        System.out.println("  [Canceled Steps Dropped] Removing step(s) " + stepsToCancel
                + " from active plan (reverted on disk, will not be re-executed).");
        state.activeTasks.removeIf(t -> stepsToCancel.contains(t.stepNumber()));
        for (int c : stepsToCancel) {
            state.taskByStep.remove(c);
            state.executedByStep.remove(c);
            state.priorMistakesByStep.remove(c);
            state.pendingSteps.remove(c);
            state.pendingRefinements.remove(c);
            state.noThinkVerifiedSteps.remove(c);
        }
        state.contract = new PlanStage.SharedContract(state.contract.exactNames(), state.contract.summary(), state.activeTasks);
    }

    private List<PlanStage.PlannedTask> addExtraTasksToState(StageState state, List<PlacedExtraTask> extras) {
        List<PlanStage.PlannedTask> added = new ArrayList<>();
        if (extras == null || extras.isEmpty()) return added;
        for (PlacedExtraTask placed : extras) {
            PlanStage.PlannedTask et = placed.task();
            int assignedStep = Math.max(state.nextStepNumber, et.stepNumber());
            state.nextStepNumber = assignedStep + 1;
            PlanStage.PlannedTask normalized = new PlanStage.PlannedTask(
                    assignedStep, et.suggestedAction(), et.file(), et.targetType(),
                    et.targetName(), et.anchor(), et.dependencies(), et.goal());

            int insertIdx = computeInsertionIndex(state.activeTasks, placed);
            state.activeTasks.add(Math.max(0, Math.min(insertIdx, state.activeTasks.size())), normalized);
            state.taskByStep.put(assignedStep, normalized);
            state.pendingSteps.add(assignedStep);
            added.add(normalized);
        }
        state.contract = new PlanStage.SharedContract(state.contract.exactNames(), state.contract.summary(), state.activeTasks);
        return added;
    }

    private void refreshManifestForSteps(StageState state, Set<Integer> stepNumbers) {
        Set<String> files = new LinkedHashSet<>();
        for (int s : stepNumbers) {
            PlanStage.PlannedTask t = state.taskByStep.get(s);
            if (t != null) files.add(t.file());
        }
        for (String f : files) {
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, f);
        }
    }

    // =========================================================================
    // LOCAL CONTEXT-LIMIT RECOVERY (NO WHOLE-STAGE ROLLBACK)
    // =========================================================================

    private <T> T runWithLocalContextRecovery(String operationLabel, ContextAwareCall<T> action) throws IOException {
        while (true) {
            try {
                return action.call();
            } catch (LlamaClient.ContextLimitExceededException cle) {
                localSplitDepth++;
                if (!ensureSplitDepthAllowed(localSplitDepth)) {
                    throw cle;
                }
                shrinkStageLocalCeilings(localSplitDepth);
                System.err.printf(
                        "%n[Stage 4 Local Context Recovery] %s exceeded context budget. Reduced stage-local ceilings (depth %d/%d) and retrying ONLY this call without rolling back completed steps.%n",
                        operationLabel, localSplitDepth, getActiveMaxContextSplitDepth());
            }
        }
    }

    private void shrinkStageLocalCeilings(int splitDepth) {
        budgets.shrink(limits, splitDepth);
        System.out.printf("  [Stage 4 Ceilings] slice=%d lines, pad=%d, verifyChars=%d, refChars=%d, depLines=%d, fbChars=%d, landmarks=%d.%n",
                budgets.getMaxInspectChunkLines(), budgets.getMaxReadOnlyPaddingLines(), budgets.getMaxVerifyChunkChars(),
                budgets.getMaxReferenceContextChars(), budgets.getMaxDepSnippetLines(), budgets.getMaxFeedbackContextChars(),
                budgets.getMaxLandmarksPerChunk());
    }

    @Override
    protected Outcome handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        throw ex;
    }

    // =========================================================================
    // RELATED-CHANGE DETECTION & SELECTIVE PHYSICAL ROLLBACK (0 LLM CALLS)
    // =========================================================================

    private Set<Integer> computeDependentStepsForBacktrack(
            StageState state,
            Set<Integer> targetEarlier,
            int currentStepNum) {
        Set<Integer> probe = new LinkedHashSet<>(targetEarlier);
        if (probe.isEmpty()) return Collections.emptySet();

        int earliest = getEarliestOrderStep(state, probe);
        if (earliest > 0) {
            expandTransitiveRelatedSubsequentSteps(state, earliest, probe);
        }

        probe.addAll(previewSelectiveRollbackCascades(state, probe));

        Set<Integer> dependents = new LinkedHashSet<>();
        for (int s : probe) {
            if (!targetEarlier.contains(s) && s != currentStepNum && state.executedByStep.containsKey(s)) {
                dependents.add(s);
            }
        }
        return dependents;
    }

    private Set<Integer> previewSelectiveRollbackCascades(StageState state, Set<Integer> initialSteps) {
        Set<Integer> allRemoved = new LinkedHashSet<>(initialSteps);
        boolean changed = true;
        while (changed) {
            changed = false;
            Map<Path, Set<Integer>> byFile = new LinkedHashMap<>();
            for (int stepNum : allRemoved) {
                PlanStage.PlannedTask t = state.taskByStep.get(stepNum);
                if (t == null) continue;
                Path csFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
                byFile.computeIfAbsent(csFile, k -> new LinkedHashSet<>()).add(stepNum);
            }
            for (var entry : byFile.entrySet()) {
                DiffAndPatchManager.SelectiveRollbackResult preview =
                        diffManager.previewRollbackFileRemovingSteps(entry.getKey(), entry.getValue());
                for (int r : preview.removedStepNumbers()) {
                    if (allRemoved.add(r)) {
                        changed = true;
                    }
                }
            }
        }
        return allRemoved;
    }

    private void expandTransitiveRelatedSubsequentSteps(
            StageState state,
            int anchorStep,
            Set<Integer> toRevert) {

        int anchorIdx = getStepOrderIndex(state, anchorStep);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (int candIdx = anchorIdx + 1; candIdx < state.activeTasks.size(); candIdx++) {
                PlanStage.PlannedTask candidateTask = state.activeTasks.get(candIdx);
                int stepNum = candidateTask.stepNumber();
                if (toRevert.contains(stepNum)) continue;
                ExecuteStep.ExecutedStepRecord candidateRec = state.executedByStep.get(stepNum);
                if (candidateRec == null) continue;

                for (int revertedStep : new ArrayList<>(toRevert)) {
                    if (getStepOrderIndex(state, revertedStep) >= candIdx) continue;
                    PlanStage.PlannedTask prevTask = state.taskByStep.get(revertedStep);
                    ExecuteStep.ExecutedStepRecord prevRec = state.executedByStep.get(revertedStep);
                    if (isStepRelatedToEarlierStep(candidateTask, candidateRec, prevTask, prevRec)) {
                        toRevert.add(stepNum);
                        changed = true;
                        break;
                    }
                }
            }
        }
    }

    private boolean isStepRelatedToEarlierStep(
            PlanStage.PlannedTask laterTask,
            ExecuteStep.ExecutedStepRecord laterRec,
            PlanStage.PlannedTask earlierTask,
            ExecuteStep.ExecutedStepRecord earlierRec) {

        if (earlierTask == null) return false;

        boolean sameFile = laterTask.file().equalsIgnoreCase(earlierTask.file());
        if (sameFile) {
            if (laterTask.targetName().equalsIgnoreCase(earlierTask.targetName())) {
                return true;
            }
            if (earlierTask.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
                return true;
            }
            if (earlierTask.anchor() != null && !earlierTask.anchor().isBlank()
                    && laterTask.anchor() != null && laterTask.anchor().equalsIgnoreCase(earlierTask.anchor())) {
                return true;
            }
        }

        Set<String> earlierSymbols = new LinkedHashSet<>();
        Utils.addIdentifierCandidate(earlierSymbols, earlierTask.targetName());
        if (earlierRec != null && earlierRec.implementedSignatures() != null
                && !earlierRec.implementedSignatures().equalsIgnoreCase("NONE")) {
            for (String token : earlierRec.implementedSignatures().split(",")) {
                Utils.addIdentifierCandidate(earlierSymbols, token);
            }
        }

        for (String dep : laterTask.dependencies()) {
            String depLower = dep.toLowerCase(Locale.ROOT);
            if (depLower.contains(earlierTask.file().toLowerCase(Locale.ROOT))
                    && depLower.contains(earlierTask.targetName().toLowerCase(Locale.ROOT))) {
                return true;
            }
            for (String sym : earlierSymbols) {
                if (Utils.containsWholeIdentifier(dep, sym)) {
                    return true;
                }
            }
        }

        String laterText = laterTask.goal() + "\n"
                + (laterTask.anchor() == null ? "" : laterTask.anchor() + "\n")
                + (laterRec == null ? "" : laterRec.stepDiff());
        for (String sym : earlierSymbols) {
            if (sym.length() >= 3 && Utils.containsWholeIdentifier(laterText, sym)) {
                return true;
            }
        }

        return false;
    }

    private Set<Integer> performSelectivePhysicalRollback(
            StageState state,
            Set<Integer> initialStepsToRevert) throws IOException {

        Set<Integer> allRolledBack = new LinkedHashSet<>();
        if (initialStepsToRevert == null || initialStepsToRevert.isEmpty()) {
            return allRolledBack;
        }

        Set<Integer> pendingToRevert = new LinkedHashSet<>(initialStepsToRevert);

        while (!pendingToRevert.isEmpty()) {
            Map<Path, Set<Integer>> byFile = new LinkedHashMap<>();
            for (int stepNum : pendingToRevert) {
                PlanStage.PlannedTask t = state.taskByStep.get(stepNum);
                if (t == null) continue;
                Path csFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
                state.trackedFiles.add(csFile);
                byFile.computeIfAbsent(csFile, k -> new LinkedHashSet<>()).add(stepNum);
            }

            Set<Integer> newlyPhysicallyRemoved = new LinkedHashSet<>();
            for (var entry : byFile.entrySet()) {
                Path csFile = entry.getKey();
                Set<Integer> requestedForFile = entry.getValue();

                DiffAndPatchManager.SelectiveRollbackResult res =
                        diffManager.rollbackFileRemovingSteps(csFile, requestedForFile);

                for (var keptEntry : res.keptStepSpans().entrySet()) {
                    ExecuteStep.ExecutedStepRecord existing = state.executedByStep.get(keptEntry.getKey());
                    if (existing != null) {
                        DiffAndPatchManager.LiveLineSpan span = keptEntry.getValue();
                        state.executedByStep.put(existing.stepNumber(), new ExecuteStep.ExecutedStepRecord(
                                existing.stepNumber(), existing.file(), existing.targetName(),
                                existing.actionLabel(), existing.appliedAction(),
                                span.startLine(), span.endLine(),
                                existing.appliedAnchorLine(), existing.appliedDelta(),
                                existing.summaryBullet(), existing.implementedSignatures(),
                                existing.stepDiff(), existing.generatedCode(),
                                false, false, Collections.emptySet(), ""));
                    }
                }

                for (int removedStep : res.removedStepNumbers()) {
                    if (allRolledBack.add(removedStep)) {
                        newlyPhysicallyRemoved.add(removedStep);
                    }
                }
            }

            allRolledBack.addAll(pendingToRevert);

            for (int removed : allRolledBack) {
                state.executedByStep.remove(removed);
                state.noThinkVerifiedSteps.remove(removed);
            }

            Set<Integer> nextWave = new LinkedHashSet<>();
            for (int r : newlyPhysicallyRemoved) {
                if (!pendingToRevert.contains(r)) {
                    nextWave.add(r);
                }
            }
            pendingToRevert = nextWave;
        }

        return allRolledBack;
    }

    // =========================================================================
    // HANDLER HELPERS: DIFF CHUNKING, PARSING & FORMATTING
    // =========================================================================

    private String syncWorkingManifestAfterApply(String workingManifest, ExecuteStep.ExecutedStepRecord rec) {
        if (workingManifest == null || workingManifest.isBlank() || rec == null) {
            return workingManifest;
        }
        String updated = workingManifest;
        if (rec.appliedAction() != null && rec.appliedDelta() != 0) {
            updated = diffManager.shiftManifestLines(
                    updated, rec.file(), rec.appliedAction(), rec.appliedAnchorLine(), rec.appliedDelta());
        }
        return DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, updated, rec.file());
    }

    private String analyzeDiffChunksForUserGuidance(
            String activeFeedback,
            String stepLog,
            List<String> hunkChunks) {
        String chunkSysPrompt = """
            Inspect this hunk-aligned chunk of current live diffs against USER FEEDBACK.
            Identify concisely which files, symbols, or step numbers in this chunk need a small forward edit vs. in-place update vs. rollback, or output `NO_IMPACT`.
            Keep output compact bullet points. No thinking steps.
            """;

        StringBuilder combined = new StringBuilder();
        for (int i = 0; i < hunkChunks.size(); i++) {
            String chunkPrompt = "=== USER FEEDBACK ===\n" + activeFeedback
                    + "\n\n=== APPLIED STEPS ===\n" + stepLog
                    + "\n\n=== LIVE DIFF CHUNK " + (i + 1) + "/" + hunkChunks.size() + " ===\n" + hunkChunks.get(i);
            String out = llamaClient.chatCompletionNoThink(chunkSysPrompt, chunkPrompt);
            String trimmed = out.trim();
            if (!trimmed.isBlank() && !trimmed.equalsIgnoreCase("NO_IMPACT")) {
                combined.append("--- Chunk ").append(i + 1).append(" ---\n").append(trimmed).append("\n\n");
            }
        }
        return combined.isEmpty() ? "(No specific hunks flagged across chunks)" : combined.toString().trim();
    }

    private Map<Integer, String> parseStepFeedbackBlock(String block) {
        Map<Integer, String> map = new LinkedHashMap<>();
        if (block == null || block.isBlank()) return map;
        for (String line : block.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.equalsIgnoreCase("NONE")) continue;
            Matcher m = STEP_FEEDBACK_LINE_PATTERN.matcher(trimmed);
            if (m.find()) {
                try {
                    int stepNum = Integer.parseInt(m.group(1));
                    String note = m.group(2).trim();
                    if (stepNum > 0 && !note.isEmpty()) {
                        map.merge(stepNum, note, (a, b) -> a + " " + b);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return map;
    }

    private void recordPriorMistake(Map<Integer, List<String>> priorMistakesByStep, int stepNumber, String mistakeNote) {
        if (mistakeNote == null || mistakeNote.isBlank()) return;
        int maxMistakes = Math.max(limits.getMaxThinkSteps(), limits.getMaxVerifyIterations());
        int perEntryMaxChars = Math.max(120, budgets.getMaxFeedbackContextChars() / Math.max(1, maxMistakes));
        String compact = Utils.collapseWhitespace(mistakeNote);
        if (compact.length() > perEntryMaxChars) {
            compact = compact.substring(0, perEntryMaxChars) + "...";
        }
        List<String> history = priorMistakesByStep.computeIfAbsent(stepNumber, k -> new ArrayList<>());
        if (!history.contains(compact)) {
            history.add(compact);
            while (history.size() > maxMistakes) {
                history.remove(0);
            }
        }
    }

    private String boundDiffOnHunkBoundary(String label, String diffText, int maxChars) {
        if (diffText == null || diffText.isBlank()) return "";
        if (diffText.length() <= maxChars) return diffText.trim();
        Map<String, String> single = new LinkedHashMap<>();
        single.put(label, diffText);
        List<String> chunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(single, maxChars);
        if (chunks.isEmpty()) return diffText.trim();
        if (chunks.size() == 1) return chunks.get(0);
        return chunks.get(0) + "\n... (" + (chunks.size() - 1) + " additional hunk chunk(s) omitted to fit maxFeedbackContextChars)";
    }

    private String formatBoundedMigrationDiffs(Map<String, String> canceledDiffs, int maxChars) {
        if (canceledDiffs == null || canceledDiffs.isEmpty()) return "";
        List<String> chunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(canceledDiffs, maxChars);
        if (chunks.isEmpty()) return "";
        if (chunks.size() == 1) return chunks.get(0);
        return chunks.get(0) + "\n... (" + (chunks.size() - 1) + " additional canceled-step hunk chunk(s) exceeded maxFeedbackContextChars)";
    }

    private List<String> listWorkspaceCsFiles() {
        List<String> files = new ArrayList<>();
        try (Stream<Path> s = Files.list(workspaceDir)) {
            s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.toLowerCase(Locale.ROOT).endsWith(".cs"))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(files::add);
        } catch (IOException ignored) {
        }
        return files;
    }

    private Map<String, String> collectFileDiffMap(Set<Path> trackedFiles) throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        for (Path f : trackedFiles) {
            String diff = diffManager.readDiffFile(f);
            if (!diff.isBlank()) {
                map.put(f.getFileName().toString(), diff);
            }
        }
        return map;
    }

    private String normalizeDiffForFingerprint(String diff) {
        if (diff == null || diff.isBlank()) return "";
        StringBuilder sb = new StringBuilder(diff.length());
        for (String line : diff.split("\\r?\\n")) {
            if (line.startsWith("@@ ")) continue;
            String trimmed = line.stripTrailing();
            if (trimmed.isEmpty()) continue;
            sb.append(trimmed).append('\n');
        }
        return sb.toString();
    }

    private String formatFinalBulletSummary(
            PlanStage.SharedContract contract,
            Map<Integer, ExecuteStep.ExecutedStepRecord> executedByStep,
            String verifySummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("Verification: ").append(verifySummary.isBlank() ? "PASSED" : verifySummary).append("\n");
        if (!contract.exactNames().isBlank() && !contract.exactNames().equalsIgnoreCase("NONE")) {
            sb.append("Contract Symbols: ").append(contract.exactNames()).append("\n");
        }
        sb.append("\nChanges Applied:\n");
        Set<Integer> emitted = new HashSet<>();
        for (PlanStage.PlannedTask t : contract.tasks()) {
            ExecuteStep.ExecutedStepRecord rec = executedByStep.get(t.stepNumber());
            if (rec == null) continue;
            emitted.add(rec.stepNumber());
            if ("NO_CHANGE_NEEDED".equals(rec.actionLabel()) || "REQUEST_BACKTRACK".equals(rec.actionLabel())) continue;
            sb.append(String.format("- [Step %d | %s] %s (%s, Lines %d-%d): %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.summaryBullet()));
        }
        for (ExecuteStep.ExecutedStepRecord rec : executedByStep.values()) {
            if (emitted.contains(rec.stepNumber())) continue;
            if ("NO_CHANGE_NEEDED".equals(rec.actionLabel()) || "REQUEST_BACKTRACK".equals(rec.actionLabel())) continue;
            sb.append(String.format("- [Step %d | %s] %s (%s, Lines %d-%d): %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.summaryBullet()));
        }
        return sb.toString().trim();
    }

    private String collectCombinedDiffs(Set<Path> files) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Path f : files) {
            String diff = diffManager.readDiffFile(f);
            if (!diff.isBlank()) {
                sb.append(diff).append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    // =========================================================================
    // POST-ROLLBACK SIMULATION & REVERTED-SYMBOL FENCING (0 LLM CALLS)
    // =========================================================================

    private Map<Path, DiffAndPatchManager.SimulatedFileState> buildSimulatedPostRollbackFiles(
            StageState state,
            Set<Integer> plannedRollbackSet) {
        Map<Path, DiffAndPatchManager.SimulatedFileState> simMap = new LinkedHashMap<>();
        if (plannedRollbackSet == null || plannedRollbackSet.isEmpty()) {
            return simMap;
        }

        Map<Path, Set<Integer>> stepsByFile = new LinkedHashMap<>();
        for (int s : plannedRollbackSet) {
            PlanStage.PlannedTask t = state.taskByStep.get(s);
            if (t == null) continue;
            Path p = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
            stepsByFile.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(s);
        }

        for (var entry : stepsByFile.entrySet()) {
            diffManager.simulateFileAfterRemovingSteps(entry.getKey(), entry.getValue())
                    .ifPresent(sim -> simMap.put(entry.getKey(), sim));
        }
        return simMap;
    }

    private Set<String> extractRevertedOnlySymbols(
            StageState state,
            Set<Integer> plannedRollbackSet,
            Map<Path, DiffAndPatchManager.SimulatedFileState> simulatedFiles) {
        Set<String> revertedOnly = new LinkedHashSet<>();
        if (plannedRollbackSet == null || plannedRollbackSet.isEmpty()) {
            return revertedOnly;
        }

        Map<String, String> postRollbackTextByFileLower = new HashMap<>();
        for (Path tracked : state.trackedFiles) {
            String fl = tracked.getFileName().toString().toLowerCase(Locale.ROOT);
            DiffAndPatchManager.SimulatedFileState sim = simulatedFiles.get(tracked);
            if (sim != null) {
                postRollbackTextByFileLower.put(fl, sim.exists() ? String.join("\n", sim.lines()) : "");
            } else if (Files.exists(tracked)) {
                try {
                    postRollbackTextByFileLower.put(fl, Files.readString(tracked));
                } catch (IOException e) {
                    postRollbackTextByFileLower.put(fl, "");
                }
            }
        }

        for (int s : plannedRollbackSet) {
            ExecuteStep.ExecutedStepRecord rec = state.executedByStep.get(s);
            if (rec == null || rec.implementedSignatures() == null
                    || rec.implementedSignatures().isBlank()
                    || rec.implementedSignatures().equalsIgnoreCase("NONE")) {
                continue;
            }
            for (String token : rec.implementedSignatures().split(",")) {
                String bare = Utils.extractBareIdentifier(token);
                if (bare.length() < 3 || !bare.matches("[A-Za-z_][A-Za-z0-9_]*")) continue;

                boolean existsPostRollback = false;
                for (String text : postRollbackTextByFileLower.values()) {
                    if (!text.isEmpty() && Utils.containsWholeIdentifier(text, bare, false)) {
                        existsPostRollback = true;
                        break;
                    }
                }
                if (!existsPostRollback) {
                    revertedOnly.add(bare);
                }
            }
        }
        return revertedOnly;
    }

    private String formatRevertedStepsFencingBlock(
            StageState state,
            Set<Integer> plannedRollbackSet,
            Set<String> revertedOnlySymbols) {
        if (plannedRollbackSet == null || plannedRollbackSet.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("=== STEPS BEING REVERTED / CANCELED (THEIR DIFFS WILL BE REMOVED FROM DISK — DO NOT USE OR REFERENCE THEIR SYMBOLS/LINES) ===\n");
        for (int s : plannedRollbackSet) {
            ExecuteStep.ExecutedStepRecord rec = state.executedByStep.get(s);
            if (rec != null) {
                sb.append(String.format("- Step %d (%s :: %s): %s | REMOVED SIGNATURES: %s%n",
                        rec.stepNumber(), rec.file(), rec.targetName(),
                        rec.summaryBullet(), rec.implementedSignatures()));
            } else {
                PlanStage.PlannedTask t = state.taskByStep.get(s);
                if (t != null) {
                    sb.append(String.format("- Step %d (%s :: %s): %s%n",
                            t.stepNumber(), t.file(), t.targetName(), t.goal()));
                }
            }
        }
        if (revertedOnlySymbols != null && !revertedOnlySymbols.isEmpty()) {
            sb.append("SYMBOLS THAT WILL NOT EXIST ON POST-ROLLBACK DISK: ")
              .append(String.join(", ", revertedOnlySymbols)).append("\n");
        }
        return sb.toString().trim();
    }

    // =========================================================================
    // PLAN INTEGRATION, POST-ROLLBACK 0-LLM VALIDATION, PLAN DIFF & USER GATE
    // =========================================================================

    private PlanValidationResult proposeAndValidatePlanRevision(
            StageState state,
            Set<Integer> stepsToRewrite,
            Map<Integer, String> guidanceByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            Set<Integer> plannedRollbackSet,
            PreviousProposalSnapshot previousSnapshot,
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary) throws IOException {

        String activeGuidance = overallGuidance == null ? "" : overallGuidance.trim();
        Map<Path, DiffAndPatchManager.SimulatedFileState> simulatedFiles =
                buildSimulatedPostRollbackFiles(state, plannedRollbackSet);
        Set<String> revertedOnlySymbols =
                extractRevertedOnlySymbols(state, plannedRollbackSet, simulatedFiles);
        String revertedFencingBlock =
                formatRevertedStepsFencingBlock(state, plannedRollbackSet, revertedOnlySymbols);

        while (true) {
            ProposedPlanRevision proposal;
            boolean hasRewrittenSteps = stepsToRewrite != null && !stepsToRewrite.isEmpty();
            if (!hasRewrittenSteps) {
                String nextNames = (suggestedExactNames != null && !suggestedExactNames.isBlank()
                        && !suggestedExactNames.equalsIgnoreCase("NONE"))
                        ? Utils.mergeCsvTokens(state.contract.exactNames(), suggestedExactNames)
                        : state.contract.exactNames();
                String nextSummary = (suggestedContractSummary != null && !suggestedContractSummary.isBlank()
                        && !suggestedContractSummary.equalsIgnoreCase("NONE"))
                        ? suggestedContractSummary.trim()
                        : state.contract.summary();
                proposal = new ProposedPlanRevision(
                        nextNames, nextSummary, Collections.emptyMap(),
                        cancelSteps == null ? Collections.emptySet() : new LinkedHashSet<>(cancelSteps),
                        extraTasks == null ? Collections.emptyList() : List.copyOf(extraTasks),
                        false);
            } else {
                System.out.printf("  [Plan Integration] Updating step(s) %s with user guidance (think)...%n",
                        stepsToRewrite);
                proposal = integrateGuidanceIntoPlanWithRecovery(
                        state, stepsToRewrite, guidanceByStep, cancelSteps, extraTasks,
                        revertedFencingBlock, activeGuidance, suggestedExactNames, suggestedContractSummary, true, "");
            }

            Set<Integer> focusSteps = new LinkedHashSet<>();
            if (stepsToRewrite != null) focusSteps.addAll(stepsToRewrite);
            List<PlanStage.PlannedTask> previewOrdered = buildPreviewOrderedTasks(state, proposal, focusSteps);
            List<String> validationErrors = PlanStage.validateRevisedTasksDeterministic(
                    workspaceDir, diffManager, proposal.exactNames(), previewOrdered, focusSteps,
                    simulatedFiles, revertedOnlySymbols);

            if (!validationErrors.isEmpty()) {
                String errSummary = String.join("\n", validationErrors);
                if (hasRewrittenSteps) {
                    System.out.println("  [Plan Integration] Revision failed 0-LLM post-rollback validation — retrying once with fix hints (think):\n" + errSummary);
                    ProposedPlanRevision retryProposal = integrateGuidanceIntoPlanWithRecovery(
                            state, stepsToRewrite, guidanceByStep, cancelSteps, proposal.extraTasks(),
                            revertedFencingBlock, activeGuidance, suggestedExactNames, suggestedContractSummary, true, errSummary);
                    Set<Integer> retryFocus = new LinkedHashSet<>(stepsToRewrite);
                    List<PlanStage.PlannedTask> retryPreview = buildPreviewOrderedTasks(state, retryProposal, retryFocus);
                    List<String> retryErrors = PlanStage.validateRevisedTasksDeterministic(
                            workspaceDir, diffManager, retryProposal.exactNames(), retryPreview, retryFocus,
                            simulatedFiles, revertedOnlySymbols);
                    if (retryErrors.size() <= validationErrors.size()) {
                        proposal = retryProposal;
                        validationErrors = retryErrors;
                    }
                }

                // Also repair invalid EXTRA_TASKS (including pure EXTRA_TASKS flows where stepsToRewrite is empty)
                if (!validationErrors.isEmpty() && !proposal.extraTasks().isEmpty()) {
                    String extraErrSummary = String.join("\n", validationErrors);
                    System.out.println("  [Plan Integration] EXTRA_TASKS failed 0-LLM post-rollback validation — repairing once (think):\n" + extraErrSummary);
                    List<PlacedExtraTask> repairedExtras = repairInvalidExtraTasksWithRecovery(
                            state, proposal.extraTasks(), revertedFencingBlock, activeGuidance, extraErrSummary);
                    ProposedPlanRevision repairedProposal = new ProposedPlanRevision(
                            proposal.exactNames(), proposal.contractSummary(),
                            proposal.updatedTasksByStep(), proposal.cancelSteps(),
                            repairedExtras, proposal.fellBackToNoThink());
                    Set<Integer> retryFocus = new LinkedHashSet<>();
                    if (stepsToRewrite != null) retryFocus.addAll(stepsToRewrite);
                    List<PlanStage.PlannedTask> retryPreview = buildPreviewOrderedTasks(state, repairedProposal, retryFocus);
                    List<String> retryErrors = PlanStage.validateRevisedTasksDeterministic(
                            workspaceDir, diffManager, repairedProposal.exactNames(), retryPreview, retryFocus,
                            simulatedFiles, revertedOnlySymbols);
                    if (retryErrors.size() <= validationErrors.size()) {
                        proposal = repairedProposal;
                        validationErrors = retryErrors;
                    }
                }
            }

            String deterministicDiff = formatDeterministicPlanDiff(state, proposal);
            List<String> omittedItems = detectOmittedPreviousProposalItems(state, previousSnapshot, proposal);
            if (!omittedItems.isEmpty()) {
                deterministicDiff = deterministicDiff
                        + "\n\n[Notice: Items From Previous Proposed Update Omitted Here]\n"
                        + String.join("\n", omittedItems);
            }
            if (!validationErrors.isEmpty()) {
                deterministicDiff = deterministicDiff
                        + "\n\n[Plan Validation Warnings (0-LLM Post-Rollback Check)]\n"
                        + String.join("\n", validationErrors);
            }
            if (proposal.fellBackToNoThink()) {
                deterministicDiff = deterministicDiff
                        + "\n\n[Notice] Plan Integration hit maxReasoningChunks and fell back to no-think mode. Review carefully or press 'r' to retry.";
            }

            InteractionController.PlanRevisionDecision decision =
                    interaction.awaitPlanRevisionApprovalGate(deterministicDiff);
            switch (decision.type()) {
                case YES -> {
                    return new PlanValidationResult(InteractionController.PlanRevisionDecisionType.YES, proposal, activeGuidance);
                }
                case CANCEL -> {
                    return new PlanValidationResult(InteractionController.PlanRevisionDecisionType.CANCEL, null, "");
                }
                case RETRY -> {
                    System.out.println("  [Plan Integration] Retrying plan integration with same guidance...");
                }
                case REVISE_GUIDANCE -> {
                    return new PlanValidationResult(
                            InteractionController.PlanRevisionDecisionType.REVISE_GUIDANCE,
                            proposal,
                            decision.guidance().trim());
                }
            }
        }
    }

    private List<PlacedExtraTask> repairInvalidExtraTasksWithRecovery(
            StageState state,
            List<PlacedExtraTask> extraTasks,
            String revertedFencingBlock,
            String overallGuidance,
            String validationFeedback) throws IOException {
        return runWithLocalContextRecovery("Repair Extra Tasks",
                () -> repairInvalidExtraTasksOnce(state, extraTasks, revertedFencingBlock, overallGuidance, validationFeedback));
    }

    private List<PlacedExtraTask> repairInvalidExtraTasksOnce(
            StageState state,
            List<PlacedExtraTask> extraTasks,
            String revertedFencingBlock,
            String overallGuidance,
            String validationFeedback) {

        String sysPrompt = """
            Fix the validation errors on these EXTRA_TASKS so every task targets an existing symbol/anchor on the POST-ROLLBACK disk state and never references unimplemented or reverted-only symbols.
            Rules:
            - TARGET must ALWAYS be an existing C# symbol on post-rollback disk from AVAILABLE EXISTING SYMBOLS (never a symbol from STEPS BEING REVERTED / CANCELED or unimplemented symbols).
            - Never claim to modify or remove code that does not exist on disk.
            - Keep the user's requested intent intact with minimal tasks. If a task was only trying to undo/modify something that doesn't exist, omit it (or output `EXTRA_TASKS: NONE`).
            - Output plain text ONLY (no ** bold or ### headings):
            EXTRA_TASKS:
            - PLACE: <BEFORE_STEP n | AFTER_STEP n | END> | ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactExistingCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
            (or NONE)
            """;

        StringBuilder prompt = new StringBuilder();
        prompt.append("=== VALIDATION ERRORS TO FIX ===\n").append(validationFeedback).append("\n\n");
        prompt.append("=== USER GUIDANCE ===\n").append(overallGuidance).append("\n\n");
        if (revertedFencingBlock != null && !revertedFencingBlock.isBlank()) {
            prompt.append(revertedFencingBlock).append("\n\n");
        }
        prompt.append("=== CURRENT EXTRA_TASKS TO REPAIR ===\n");
        for (PlacedExtraTask placed : extraTasks) {
            PlanStage.PlannedTask t = placed.task();
            String place = placed.anchorStepNumber() <= 0
                    ? "END"
                    : ((placed.insertBefore() ? "BEFORE_STEP " : "AFTER_STEP ") + placed.anchorStepNumber());
            String anchor = (t.anchor() == null || t.anchor().isBlank()) ? "NONE" : t.anchor();
            String deps = t.dependencies().isEmpty() ? "NONE" : String.join(", ", t.dependencies());
            prompt.append(String.format(
                    "- PLACE: %s | ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                    place, t.suggestedAction().name(), t.file(), t.targetType(), t.targetName(), anchor, deps, t.goal()));
        }
        String existingManifestIndex = Utils.buildCompactManifestIndex(state.workingManifest);
        if (!existingManifestIndex.isBlank()) {
            prompt.append("\n=== AVAILABLE EXISTING SYMBOLS ON DISK (VALID TARGETS) ===\n")
                  .append(existingManifestIndex).append("\n");
        }

        resetThinkFallbackFlag();
        String response = callThinkTracked(sysPrompt, prompt.toString());
        String normalized = stripMarkdownLabels(response);
        String block = extractBlockAfter(normalized, "EXTRA_TASKS:");
        return parsePlacedExtraTasks(block.isBlank() ? normalized : block, state.nextStepNumber);
    }

    private List<PlanStage.PlannedTask> buildPreviewOrderedTasks(
            StageState state,
            ProposedPlanRevision proposal,
            Set<Integer> outFocusSteps) {
        List<PlanStage.PlannedTask> preview = new ArrayList<>();
        for (PlanStage.PlannedTask orig : state.activeTasks) {
            int s = orig.stepNumber();
            if (proposal.cancelSteps().contains(s)) continue;
            PlanStage.PlannedTask updated = proposal.updatedTasksByStep().get(s);
            preview.add(updated != null ? updated : orig);
        }
        int nextStep = state.nextStepNumber;
        for (PlacedExtraTask placed : proposal.extraTasks()) {
            PlanStage.PlannedTask et = placed.task();
            int assigned = Math.max(nextStep, et.stepNumber());
            nextStep = assigned + 1;
            PlanStage.PlannedTask normalized = new PlanStage.PlannedTask(
                    assigned, et.suggestedAction(), et.file(), et.targetType(),
                    et.targetName(), et.anchor(), et.dependencies(), et.goal());
            int insertIdx = computeInsertionIndex(preview, placed);
            preview.add(Math.max(0, Math.min(insertIdx, preview.size())), normalized);
            if (outFocusSteps != null) {
                outFocusSteps.add(assigned);
            }
        }
        return preview;
    }

    private ProposedPlanRevision integrateGuidanceIntoPlanWithRecovery(
            StageState state,
            Set<Integer> stepsToRewrite,
            Map<Integer, String> guidanceByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            String revertedFencingBlock,
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary,
            boolean useThinkMode,
            String validationFeedback) throws IOException {
        return runWithLocalContextRecovery(
                useThinkMode ? "Plan Integration (think)" : "Plan Integration (no-think)",
                () -> integrateGuidanceIntoPlanOnce(
                        state, stepsToRewrite, guidanceByStep, cancelSteps, extraTasks,
                        revertedFencingBlock, overallGuidance, suggestedExactNames, suggestedContractSummary,
                        useThinkMode, validationFeedback));
    }

    private ProposedPlanRevision integrateGuidanceIntoPlanOnce(
            StageState state,
            Set<Integer> stepsToRewrite,
            Map<Integer, String> guidanceByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            String revertedFencingBlock,
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary,
            boolean useThinkMode,
            String validationFeedback) {

        String sysPrompt = """
            Update ONLY the listed TARGET STEP(S) and global contract fields so each step's PER-STEP GUIDANCE is cleanly integrated with ZERO contradictions.
            Rules:
            - STRICT PER-STEP SCOPE ISOLATION: Apply each step's own `PER-STEP GUIDANCE` strictly to THAT step, replacing any contradicted clauses while preserving unaffected parts of its GOAL. NEVER bleed a removal or change requested for one specific function/step into any other listed step.
            - You MAY update ACTION, TYPE, TARGET, ANCHOR, DEPS, and GOAL whenever that step's own guidance changes how or where the edit should occur.
            - POST-ROLLBACK GROUNDING: Any step listed under `STEPS BEING REVERTED / CANCELED` will have its prior diff COMPLETELY REMOVED from disk before re-execution. Write each reverted step's updated GOAL strictly against the clean pre-step / post-rollback file state — NEVER assume, modify, anchor on, or reference code/symbols introduced by a reverted diff.
            - TARGET must ALWAYS be an EXISTING C# symbol on post-rollback disk from AVAILABLE EXISTING SYMBOLS (never invent a new symbol or reference a reverted-only symbol in TARGET).
            - NEVER invent new steps or omit any of the listed step numbers. Emit exactly one `STEP <n>:` line for every listed step number.
            - For EXACT_NAMES and CONTRACT_SUMMARY, output `UNCHANGED` unless the guidance actually adds, renames, removes, or contradicts a symbol or global constraint; if changed, output the complete clean replacement value.
            - No code, no Markdown bold/headings.
            Output strictly in this plain-text format:
            EXACT_NAMES: <complete updated comma-separated identifier list, or UNCHANGED>
            CONTRACT_SUMMARY: <complete updated concise global constraints, or UNCHANGED>
            UPDATED_TASKS:
            STEP <n>: ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactSymbol> | ANCHOR: <anchor or NONE> | DEPS: <deps or NONE> | GOAL: <clean integrated goal>
            """;

        StringBuilder prompt = new StringBuilder();
        prompt.append("=== OVERALL USER GUIDANCE (CONTEXT ONLY) ===\n")
              .append(overallGuidance).append("\n\n");

        if (validationFeedback != null && !validationFeedback.isBlank()) {
            prompt.append("=== DETERMINISTIC POST-ROLLBACK VALIDATION ERRORS FROM PREVIOUS DRAFT (FIX THESE) ===\n")
                  .append(validationFeedback).append("\n\n");
        }

        if (revertedFencingBlock != null && !revertedFencingBlock.isBlank()) {
            prompt.append(revertedFencingBlock).append("\n\n");
        }

        if (guidanceByStep != null && !guidanceByStep.isEmpty()) {
            prompt.append("=== PER-STEP GUIDANCE (APPLY STRICTLY PER STEP — DO NOT BLEED ACROSS STEPS) ===\n");
            for (int s : stepsToRewrite) {
                String g = guidanceByStep.getOrDefault(s, "");
                if (!g.isBlank()) {
                    prompt.append("- STEP ").append(s).append(": ").append(g).append("\n");
                }
            }
            prompt.append("\n");
        }

        prompt.append("=== CURRENT GLOBAL CONTRACT ===\n")
              .append("EXACT_NAMES: ").append(state.contract.exactNames()).append("\n")
              .append("CONTRACT_SUMMARY: ").append(state.contract.summary()).append("\n");
        if (suggestedExactNames != null && !suggestedExactNames.isBlank() && !suggestedExactNames.equalsIgnoreCase("NONE")) {
            prompt.append("HINT_NEW_NAMES: ").append(suggestedExactNames).append("\n");
        }
        if (suggestedContractSummary != null && !suggestedContractSummary.isBlank() && !suggestedContractSummary.equalsIgnoreCase("NONE")) {
            prompt.append("HINT_CONTRACT_SUMMARY: ").append(suggestedContractSummary).append("\n");
        }
        prompt.append("\n=== TARGET STEP(S) TO UPDATE (KEEP ORIGINAL STEP NUMBERS) ===\n");
        for (int s : stepsToRewrite) {
            PlanStage.PlannedTask t = state.taskByStep.get(s);
            if (t == null) continue;
            String anchor = (t.anchor() == null || t.anchor().isBlank()) ? "NONE" : t.anchor();
            String deps = t.dependencies().isEmpty() ? "NONE" : String.join(", ", t.dependencies());
            prompt.append(String.format(
                    "STEP %d: ACTION: %s | FILE: %s | TYPE: %s | TARGET: %s | ANCHOR: %s | DEPS: %s | GOAL: %s%n",
                    t.stepNumber(), t.suggestedAction().name(), t.file(), t.targetType(),
                    t.targetName(), anchor, deps, t.goal()));
        }

        String existingManifestIndex = Utils.buildCompactManifestIndex(state.workingManifest);
        if (!existingManifestIndex.isBlank()) {
            prompt.append("\n=== AVAILABLE EXISTING SYMBOLS ON DISK (VALID TARGETS) ===\n")
                  .append(existingManifestIndex).append("\n");
        }

        resetThinkFallbackFlag();
        String response = useThinkMode
                ? callThinkTracked(sysPrompt, prompt.toString())
                : llamaClient.chatCompletionNoThink(sysPrompt, prompt.toString());
        boolean fellBack = useThinkMode && didTurnFallbackToNoThink();
        String normalized = stripMarkdownLabels(response);

        String rawNames = extractField(normalized, "EXACT_NAMES:");
        String nextNames = (rawNames.isBlank() || rawNames.equalsIgnoreCase("UNCHANGED"))
                ? state.contract.exactNames()
                : rawNames.trim();

        String rawSummary = Utils.extractSectionBounded(normalized, "CONTRACT_SUMMARY:", List.of("UPDATED_TASKS:"), true);
        String nextSummary = (rawSummary.isBlank() || rawSummary.equalsIgnoreCase("UNCHANGED"))
                ? state.contract.summary()
                : rawSummary.trim();

        String tasksBlock = extractBlockAfter(normalized, "UPDATED_TASKS:");
        Map<Integer, PlanStage.PlannedTask> parsedUpdates = parseUpdatedStepTasks(
                tasksBlock.isBlank() ? normalized : tasksBlock, stepsToRewrite);

        Map<Integer, PlanStage.PlannedTask> finalUpdates = new TreeMap<>();
        for (int s : stepsToRewrite) {
            PlanStage.PlannedTask updated = parsedUpdates.get(s);
            if (updated != null) {
                finalUpdates.put(s, updated);
            }
        }

        return new ProposedPlanRevision(
                nextNames,
                nextSummary,
                finalUpdates,
                cancelSteps == null ? Collections.emptySet() : new LinkedHashSet<>(cancelSteps),
                extraTasks == null ? Collections.emptyList() : List.copyOf(extraTasks),
                fellBack);
    }

    private Map<Integer, PlanStage.PlannedTask> parseUpdatedStepTasks(String block, Set<Integer> allowedSteps) {
        Map<Integer, PlanStage.PlannedTask> result = new TreeMap<>();
        if (block == null || block.isBlank()) return result;

        for (String rawLine : block.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || !line.contains("|")) continue;
            Matcher m = STEP_TASK_LINE_PATTERN.matcher(line);
            if (!m.find()) continue;
            try {
                int stepNum = Integer.parseInt(m.group(1));
                if (!allowedSteps.contains(stepNum)) continue;
                String taskPayload = m.group(2).trim();
                List<PlanStage.PlannedTask> parsed = PlanStage.parsePlannedTasks(taskPayload, stepNum);
                if (!parsed.isEmpty()) {
                    PlanStage.PlannedTask t = parsed.get(0);
                    result.put(stepNum, new PlanStage.PlannedTask(
                            stepNum, t.suggestedAction(), t.file(), t.targetType(),
                            t.targetName(), t.anchor(), t.dependencies(), t.goal()));
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private void commitApprovedPlanUpdatesToTasksAndContract(StageState state, ProposedPlanRevision approved) {
        if (approved == null) return;
        for (var entry : approved.updatedTasksByStep().entrySet()) {
            int stepNum = entry.getKey();
            PlanStage.PlannedTask updated = entry.getValue();
            state.taskByStep.put(stepNum, updated);
            for (int i = 0; i < state.activeTasks.size(); i++) {
                if (state.activeTasks.get(i).stepNumber() == stepNum) {
                    state.activeTasks.set(i, updated);
                    break;
                }
            }
        }
        state.contract = new PlanStage.SharedContract(approved.exactNames(), approved.contractSummary(), state.activeTasks);
    }

    private String formatDeterministicPlanDiff(StageState state, ProposedPlanRevision proposal) {
        StringBuilder sb = new StringBuilder();
        boolean anyDiff = Utils.appendExactNamesAndSummaryDiff(
                sb,
                state.contract.exactNames(),
                proposal.exactNames(),
                state.contract.summary(),
                proposal.contractSummary(),
                false);
        if (anyDiff) {
            sb.append("\n");
        }

        int unchangedCount = 0;
        for (PlanStage.PlannedTask oldTask : state.activeTasks) {
            int stepNum = oldTask.stepNumber();
            if (proposal.cancelSteps().contains(stepNum)) {
                anyDiff = true;
                sb.append(String.format("[CANCELED] Step %d: [%s] %s (%s: %s) — %s%n",
                        stepNum, oldTask.suggestedAction(), oldTask.file(), oldTask.targetType(),
                        oldTask.targetName(), oldTask.goal()));
                continue;
            }
            PlanStage.PlannedTask newTask = proposal.updatedTasksByStep().get(stepNum);
            if (newTask == null || Utils.tasksContentEqual(oldTask, newTask)) {
                unchangedCount++;
                continue;
            }

            anyDiff = true;
            sb.append(String.format("[MODIFIED] Step %d (%s :: %s):%n", stepNum, newTask.file(), newTask.targetName()));
            Utils.appendFieldDiff(sb, "ACTION", oldTask.suggestedAction().name(), newTask.suggestedAction().name());
            Utils.appendFieldDiff(sb, "FILE", oldTask.file(), newTask.file());
            Utils.appendFieldDiff(sb, "TYPE", oldTask.targetType(), newTask.targetType());
            Utils.appendFieldDiff(sb, "TARGET", oldTask.targetName(), newTask.targetName());
            Utils.appendFieldDiff(sb, "ANCHOR",
                    oldTask.anchor().isBlank() ? "NONE" : oldTask.anchor(),
                    newTask.anchor().isBlank() ? "NONE" : newTask.anchor());
            Utils.appendFieldDiff(sb, "DEPS",
                    oldTask.dependencies().isEmpty() ? "NONE" : String.join(", ", oldTask.dependencies()),
                    newTask.dependencies().isEmpty() ? "NONE" : String.join(", ", newTask.dependencies()));
            Utils.appendFieldDiff(sb, "GOAL", oldTask.goal(), newTask.goal());
        }

        int previewNextStep = state.nextStepNumber;
        for (PlacedExtraTask placed : proposal.extraTasks()) {
            PlanStage.PlannedTask extra = placed.task();
            anyDiff = true;
            int assigned = Math.max(previewNextStep, extra.stepNumber());
            previewNextStep = assigned + 1;
            String placeLabel = placed.anchorStepNumber() <= 0
                    ? "at END"
                    : ((placed.insertBefore() ? "BEFORE Step " : "AFTER Step ") + placed.anchorStepNumber());
            String anchorInfo = extra.anchor().isBlank() ? "" : " | ANCHOR: " + extra.anchor();
            String depInfo = extra.dependencies().isEmpty() ? "" : " | DEPS: " + String.join(", ", extra.dependencies());
            sb.append(String.format("[ADDED (%s)] Step %d: [%s] %s (%s: %s)%s%s%n  + GOAL: %s%n",
                    placeLabel, assigned, extra.suggestedAction(), extra.file(), extra.targetType(),
                    extra.targetName(), anchorInfo, depInfo, extra.goal()));
        }

        if (!anyDiff) {
            return "(Proposed plan is identical to the current plan — " + unchangedCount + " unchanged step(s))";
        }
        if (unchangedCount > 0) {
            sb.append(String.format("%n(%d unchanged step(s) preserved verbatim)", unchangedCount));
        }
        return sb.toString().trim();
    }

    // =========================================================================
    // INTERRUPT-ONLY CHECKPOINT SNAPSHOT & EXACT-SPOT RESTORE
    // =========================================================================

    private void publishCheckpoint(
            StageState state,
            String spotSummary,
            MidStepSnapshot midStep,
            MidRefinementSnapshot midRefinement) {
        if (checkpointManager == null || state == null) return;
        Map<String, String> st = new LinkedHashMap<>();
        st.put("workingManifest", state.workingManifest == null ? "" : state.workingManifest);
        st.put("contractExactNames", state.contract.exactNames() == null ? "NONE" : state.contract.exactNames());
        st.put("contractSummary", state.contract.summary() == null ? "" : state.contract.summary());
        st.put("activeTasks", encodePlannedTasksWithStepNums(state.activeTasks));

        List<String> trackedPaths = new ArrayList<>();
        for (Path p : state.trackedFiles) {
            trackedPaths.add(p.toString());
        }
        st.put("trackedFiles", StageCheckpointManager.encodeStringCollection(trackedPaths));
        st.put("executedByStep", encodeExecutedRecords(state.executedByStep));
        st.put("priorMistakesByStep", StageCheckpointManager.encodeIntStringListMap(state.priorMistakesByStep));
        st.put("stepUserGuidance", StageCheckpointManager.encodeIntStringMap(state.stepUserGuidance));
        st.put("pendingFixContextByStep", StageCheckpointManager.encodeIntStringMap(state.pendingFixContextByStep));
        st.put("movedFromCanceledByStep", StageCheckpointManager.encodeIntStringMap(state.movedFromCanceledByStep));
        st.put("previousFaultyDiffByStep", StageCheckpointManager.encodeIntStringMap(state.previousFaultyDiffByStep));
        st.put("previousBlamedPatchKeyByStep", StageCheckpointManager.encodeIntStringMap(state.previousBlamedPatchKeyByStep));
        st.put("explicitlyBlamedSteps", StageCheckpointManager.encodeIntCollection(state.explicitlyBlamedSteps));
        st.put("userLockedSteps", StageCheckpointManager.encodeIntCollection(state.userLockedSteps));
        st.put("noThinkVerifiedSteps", StageCheckpointManager.encodeIntCollection(state.noThinkVerifiedSteps));
        st.put("pendingSteps", StageCheckpointManager.encodeIntCollection(state.pendingSteps));
        st.put("pendingRefinements", StageCheckpointManager.encodeIntStringMap(state.pendingRefinements));
        st.put("nextStepNumber", String.valueOf(state.nextStepNumber));

        st.put("localSplitDepth", String.valueOf(localSplitDepth));
        st.put("budget_maxInspectChunkLines", String.valueOf(budgets.getMaxInspectChunkLines()));
        st.put("budget_maxReadOnlyPaddingLines", String.valueOf(budgets.getMaxReadOnlyPaddingLines()));
        st.put("budget_maxVerifyChunkChars", String.valueOf(budgets.getMaxVerifyChunkChars()));
        st.put("budget_maxReferenceContextChars", String.valueOf(budgets.getMaxReferenceContextChars()));
        st.put("budget_maxDepSnippetLines", String.valueOf(budgets.getMaxDepSnippetLines()));
        st.put("budget_maxFeedbackContextChars", String.valueOf(budgets.getMaxFeedbackContextChars()));
        st.put("budget_maxLandmarksPerChunk", String.valueOf(budgets.getMaxLandmarksPerChunk()));

        st.put("diffTrackingState", diffManager.exportTrackingState());
        if (midStep != null) {
            encodeMidStep(st, midStep);
        }
        if (midRefinement != null) {
            encodeMidRefinement(st, midRefinement);
        }

        checkpointManager.updateLiveSnapshot(getStageNumber(), getStageName(), spotSummary, st);
    }

    private StageState restoreStateFromCheckpoint(
            Map<String, String> st,
            String fallbackManifest,
            PlanStage.SharedContract fallbackContract) {
        String manifest = st.getOrDefault("workingManifest", fallbackManifest == null ? "" : fallbackManifest);
        String exactNames = st.getOrDefault("contractExactNames", fallbackContract.exactNames());
        String summary = st.getOrDefault("contractSummary", fallbackContract.summary());
        List<PlanStage.PlannedTask> restoredTasks = decodePlannedTasksWithStepNums(st.get("activeTasks"));
        if (restoredTasks.isEmpty()) {
            restoredTasks = new ArrayList<>(fallbackContract.tasks());
        }

        PlanStage.SharedContract restoredContract = new PlanStage.SharedContract(exactNames, summary, restoredTasks);
        StageState state = new StageState(manifest, restoredContract);

        state.trackedFiles.clear();
        for (String p : StageCheckpointManager.decodeStringList(st.get("trackedFiles"))) {
            if (p != null && !p.isBlank()) {
                state.trackedFiles.add(Paths.get(p).toAbsolutePath().normalize());
            }
        }
        state.executedByStep.putAll(decodeExecutedRecords(st.get("executedByStep")));
        state.priorMistakesByStep.putAll(StageCheckpointManager.decodeIntStringListMap(st.get("priorMistakesByStep")));
        state.stepUserGuidance.putAll(StageCheckpointManager.decodeIntStringMap(st.get("stepUserGuidance")));
        state.pendingFixContextByStep.putAll(StageCheckpointManager.decodeIntStringMap(st.get("pendingFixContextByStep")));
        state.movedFromCanceledByStep.putAll(StageCheckpointManager.decodeIntStringMap(st.get("movedFromCanceledByStep")));
        state.previousFaultyDiffByStep.putAll(StageCheckpointManager.decodeIntStringMap(st.get("previousFaultyDiffByStep")));
        state.previousBlamedPatchKeyByStep.putAll(StageCheckpointManager.decodeIntStringMap(st.get("previousBlamedPatchKeyByStep")));
        state.explicitlyBlamedSteps.addAll(StageCheckpointManager.decodeIntSet(st.get("explicitlyBlamedSteps")));
        state.userLockedSteps.addAll(StageCheckpointManager.decodeIntSet(st.get("userLockedSteps")));
        state.noThinkVerifiedSteps.addAll(StageCheckpointManager.decodeIntSet(st.get("noThinkVerifiedSteps")));

        state.pendingSteps.clear();
        state.pendingSteps.addAll(StageCheckpointManager.decodeIntSet(st.get("pendingSteps")));
        state.pendingRefinements.putAll(StageCheckpointManager.decodeIntStringMap(st.get("pendingRefinements")));
        state.nextStepNumber = StageCheckpointManager.parseIntOrDefault(st.get("nextStepNumber"), state.nextStepNumber);

        this.localSplitDepth = StageCheckpointManager.parseIntOrDefault(st.get("localSplitDepth"), 0);
        this.budgets.restore(
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxInspectChunkLines"), limits.getMaxInspectChunkLines()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxReadOnlyPaddingLines"), limits.getMaxExecuteReadOnlyPaddingLines()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxVerifyChunkChars"), limits.getMaxVerifyChunkChars()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxReferenceContextChars"), limits.getMaxReferenceContextChars()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxDepSnippetLines"), limits.getMaxDepSnippetLines()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxFeedbackContextChars"), limits.getMaxFeedbackContextChars()),
                StageCheckpointManager.parseIntOrDefault(st.get("budget_maxLandmarksPerChunk"), limits.getMaxLandmarksPerChunk()));

        diffManager.restoreTrackingState(st.get("diffTrackingState"));
        state.resumedMidStep = decodeMidStep(st);
        state.activeMidStep = state.resumedMidStep;
        state.resumedMidRefinement = decodeMidRefinement(st);
        return state;
    }

    private String encodePlannedTasksWithStepNums(List<PlanStage.PlannedTask> tasks) {
        StringBuilder sb = new StringBuilder();
        for (PlanStage.PlannedTask t : tasks) {
            sb.append(t.stepNumber()).append('|')
              .append(t.suggestedAction().name()).append('|')
              .append(StageCheckpointManager.encodeString(t.file())).append('|')
              .append(StageCheckpointManager.encodeString(t.targetType())).append('|')
              .append(StageCheckpointManager.encodeString(t.targetName())).append('|')
              .append(StageCheckpointManager.encodeString(t.anchor())).append('|')
              .append(StageCheckpointManager.encodeString(
                      StageCheckpointManager.encodeStringCollection(t.dependencies()))).append('|')
              .append(StageCheckpointManager.encodeString(t.goal()))
              .append('\n');
        }
        return sb.toString();
    }

    private List<PlanStage.PlannedTask> decodePlannedTasksWithStepNums(String raw) {
        List<PlanStage.PlannedTask> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            String[] p = line.split("\\|", -1);
            if (p.length != 8) continue;
            int stepNum = Integer.parseInt(p[0]);
            DiffAndPatchManager.ActionType action = DiffAndPatchManager.ActionType.valueOf(p[1]);
            String file = StageCheckpointManager.decodeString(p[2]);
            String targetType = StageCheckpointManager.decodeString(p[3]);
            String targetName = StageCheckpointManager.decodeString(p[4]);
            String anchor = StageCheckpointManager.decodeString(p[5]);
            List<String> deps = StageCheckpointManager.decodeStringList(StageCheckpointManager.decodeString(p[6]));
            String goal = StageCheckpointManager.decodeString(p[7]);
            out.add(new PlanStage.PlannedTask(stepNum, action, file, targetType, targetName,
                    anchor == null ? "" : anchor, List.copyOf(deps), goal == null ? "" : goal));
        }
        return out;
    }

    private String encodeSingleExecutedRecord(ExecuteStep.ExecutedStepRecord r) {
        if (r == null) return "";
        return r.stepNumber() + "|"
                + StageCheckpointManager.encodeString(r.file()) + "|"
                + StageCheckpointManager.encodeString(r.targetName()) + "|"
                + StageCheckpointManager.encodeString(r.actionLabel()) + "|"
                + (r.appliedAction() == null ? "NULL" : r.appliedAction().name()) + "|"
                + r.startLine() + "|"
                + r.endLine() + "|"
                + r.appliedAnchorLine() + "|"
                + r.appliedDelta() + "|"
                + StageCheckpointManager.encodeString(r.summaryBullet()) + "|"
                + StageCheckpointManager.encodeString(r.implementedSignatures()) + "|"
                + StageCheckpointManager.encodeString(r.stepDiff()) + "|"
                + StageCheckpointManager.encodeString(r.generatedCode()) + "|"
                + r.stalledOnRepeatedPatch() + "|"
                + r.backtrackRequested() + "|"
                + StageCheckpointManager.encodeIntCollection(r.backtrackTargetSteps()) + "|"
                + StageCheckpointManager.encodeString(r.backtrackReason());
    }

    private ExecuteStep.ExecutedStepRecord decodeSingleExecutedRecord(String line) {
        if (line == null || line.isBlank()) return null;
        String[] p = line.split("\\|", -1);
        if (p.length != 17) return null;
        int stepNum = Integer.parseInt(p[0]);
        String file = StageCheckpointManager.decodeString(p[1]);
        String targetName = StageCheckpointManager.decodeString(p[2]);
        String actionLabel = StageCheckpointManager.decodeString(p[3]);
        DiffAndPatchManager.ActionType appliedAction = "NULL".equals(p[4])
                ? null : DiffAndPatchManager.ActionType.valueOf(p[4]);
        int startLine = Integer.parseInt(p[5]);
        int endLine = Integer.parseInt(p[6]);
        int appliedAnchorLine = Integer.parseInt(p[7]);
        int appliedDelta = Integer.parseInt(p[8]);
        String summaryBullet = StageCheckpointManager.decodeString(p[9]);
        String implementedSigs = StageCheckpointManager.decodeString(p[10]);
        String stepDiff = StageCheckpointManager.decodeString(p[11]);
        String generatedCode = StageCheckpointManager.decodeString(p[12]);
        boolean stalled = Boolean.parseBoolean(p[13]);
        boolean btReq = Boolean.parseBoolean(p[14]);
        Set<Integer> btTargets = StageCheckpointManager.decodeIntSet(p[15]);
        String btReason = StageCheckpointManager.decodeString(p[16]);
        return new ExecuteStep.ExecutedStepRecord(
                stepNum, file, targetName, actionLabel, appliedAction,
                startLine, endLine, appliedAnchorLine, appliedDelta,
                summaryBullet == null ? "" : summaryBullet,
                implementedSigs == null ? "NONE" : implementedSigs,
                stepDiff == null ? "" : stepDiff,
                generatedCode == null ? "" : generatedCode,
                stalled, btReq, btTargets, btReason == null ? "" : btReason);
    }

    private String encodeExecutedRecords(Map<Integer, ExecuteStep.ExecutedStepRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (ExecuteStep.ExecutedStepRecord r : records.values()) {
            sb.append(encodeSingleExecutedRecord(r)).append('\n');
        }
        return sb.toString();
    }

    private Map<Integer, ExecuteStep.ExecutedStepRecord> decodeExecutedRecords(String raw) {
        Map<Integer, ExecuteStep.ExecutedStepRecord> out = new TreeMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\\r?\\n")) {
            ExecuteStep.ExecutedStepRecord rec = decodeSingleExecutedRecord(line);
            if (rec != null) {
                out.put(rec.stepNumber(), rec);
            }
        }
        return out;
    }

    private void encodeMidStep(Map<String, String> out, MidStepSnapshot ms) {
        out.put("mid_present", "true");
        out.put("mid_stepNumber", String.valueOf(ms.stepNumber()));
        out.put("mid_awaitingVerify", String.valueOf(ms.awaitingVerify()));
        out.put("mid_stepVerifyAttempt", String.valueOf(ms.stepVerifyAttempt()));
        out.put("mid_stepMaxVerifyAttempts", String.valueOf(ms.stepMaxVerifyAttempts()));
        out.put("mid_stepVerifyStateHistory", StageCheckpointManager.encodeStringCollection(ms.stepVerifyStateHistory()));
        out.put("mid_consecutiveCycleHits", String.valueOf(ms.consecutiveCycleHits()));
        out.put("mid_antiCycleNote", ms.antiCycleNote() == null ? "" : ms.antiCycleNote());
        out.put("mid_latestStepVerifierFeedback", ms.latestStepVerifierFeedback() == null ? "" : ms.latestStepVerifierFeedback());
        out.put("mid_movedFromCanceled", ms.movedFromCanceled() == null ? "" : ms.movedFromCanceled());
        out.put("mid_prevFaultyDiff", ms.prevFaultyDiff() == null ? "" : ms.prevFaultyDiff());
        out.put("mid_prevBlamedPatchKey", ms.prevBlamedPatchKey() == null ? "" : ms.prevBlamedPatchKey());
        out.put("mid_isBlamed", String.valueOf(ms.isBlamed()));
        out.put("mid_isFixPass", String.valueOf(ms.isFixPass()));
    }

    private MidStepSnapshot decodeMidStep(Map<String, String> st) {
        if (!StageCheckpointManager.parseBoolOrDefault(st.get("mid_present"), false)) {
            return null;
        }
        return new MidStepSnapshot(
                StageCheckpointManager.parseIntOrDefault(st.get("mid_stepNumber"), 0),
                StageCheckpointManager.parseBoolOrDefault(st.get("mid_awaitingVerify"), false),
                StageCheckpointManager.parseIntOrDefault(st.get("mid_stepVerifyAttempt"), 0),
                StageCheckpointManager.parseIntOrDefault(st.get("mid_stepMaxVerifyAttempts"), limits.getMaxVerifyIterations()),
                StageCheckpointManager.decodeStringList(st.get("mid_stepVerifyStateHistory")),
                StageCheckpointManager.parseIntOrDefault(st.get("mid_consecutiveCycleHits"), 0),
                st.getOrDefault("mid_antiCycleNote", ""),
                st.getOrDefault("mid_latestStepVerifierFeedback", ""),
                st.getOrDefault("mid_movedFromCanceled", ""),
                st.getOrDefault("mid_prevFaultyDiff", ""),
                st.getOrDefault("mid_prevBlamedPatchKey", ""),
                StageCheckpointManager.parseBoolOrDefault(st.get("mid_isBlamed"), false),
                StageCheckpointManager.parseBoolOrDefault(st.get("mid_isFixPass"), false));
    }

    private void encodeMidRefinement(Map<String, String> out, MidRefinementSnapshot mr) {
        out.put("midRef_present", "true");
        out.put("midRef_stepNumber", String.valueOf(mr.stepNumber()));
        out.put("midRef_awaitingVerify", String.valueOf(mr.awaitingVerify()));
        out.put("midRef_verifyAttempt", String.valueOf(mr.verifyAttempt()));
        out.put("midRef_maxVerifyAttempts", String.valueOf(mr.maxVerifyAttempts()));
        out.put("midRef_retryPass", String.valueOf(mr.retryPass()));
        out.put("midRef_stepSpecificGuidance", mr.stepSpecificGuidance() == null ? "" : mr.stepSpecificGuidance());
        out.put("midRef_latestVerifierFeedback", mr.latestVerifierFeedback() == null ? "" : mr.latestVerifierFeedback());
        out.put("midRef_prevFaultyDiff", mr.prevFaultyDiff() == null ? "" : mr.prevFaultyDiff());
        out.put("midRef_prevBlamedKey", mr.prevBlamedKey() == null ? "" : mr.prevBlamedKey());
        out.put("midRef_lastRefinedRec", encodeSingleExecutedRecord(mr.lastRefinedRec()));
    }

    private MidRefinementSnapshot decodeMidRefinement(Map<String, String> st) {
        if (!StageCheckpointManager.parseBoolOrDefault(st.get("midRef_present"), false)) {
            return null;
        }
        return new MidRefinementSnapshot(
                StageCheckpointManager.parseIntOrDefault(st.get("midRef_stepNumber"), 0),
                StageCheckpointManager.parseBoolOrDefault(st.get("midRef_awaitingVerify"), false),
                StageCheckpointManager.parseIntOrDefault(st.get("midRef_verifyAttempt"), 0),
                StageCheckpointManager.parseIntOrDefault(st.get("midRef_maxVerifyAttempts"), limits.getMaxVerifyIterations()),
                StageCheckpointManager.parseBoolOrDefault(st.get("midRef_retryPass"), false),
                st.getOrDefault("midRef_stepSpecificGuidance", ""),
                st.getOrDefault("midRef_latestVerifierFeedback", ""),
                st.getOrDefault("midRef_prevFaultyDiff", ""),
                st.getOrDefault("midRef_prevBlamedKey", ""),
                decodeSingleExecutedRecord(st.get("midRef_lastRefinedRec")));
    }
}