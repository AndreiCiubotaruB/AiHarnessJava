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
            Set<Integer> cancelSteps,
            boolean llmDetectedCascade,
            Set<Integer> llmCascadeSteps,
            String llmCascadeReason,
            Map<Integer, String> perStepGuidance,
            String updatedExactNames,
            String updatedContractSummary,
            List<PlacedExtraTask> extraTasks,
            String overallSummary) {}

    private record DeterministicCascadeResult(
            Set<Integer> cascadedSteps,
            List<String> reasons) {}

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
            List<PlacedExtraTask> extraTasks) {}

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
        final Set<Integer> pendingSteps = new LinkedHashSet<>();
        final Map<Integer, String> pendingRefinements = new TreeMap<>();
        MidStepSnapshot resumedMidStep = null;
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

        int initialNextStep = nextPendingStepNumber(state);
        publishCheckpoint(state,
                initialNextStep < 0
                        ? "Ready for final verification gate"
                        : ("Queued at Step " + initialNextStep),
                state.resumedMidStep);

        while (true) {
            // =================================================================
            // CHRONOLOGICAL PER-STEP EXECUTION & ISOLATED DUAL VERIFICATION
            // Driven by activeTasks list order so spliced EXTRA_TASKS execute in place.
            // =================================================================
            while (true) {
                int stepNum = nextPendingStepNumber(state);
                if (stepNum < 0) {
                    state.pendingSteps.clear();
                    break;
                }
                PlanStage.PlannedTask task = state.taskByStep.get(stepNum);
                if (task == null) {
                    state.pendingSteps.remove(stepNum);
                    continue;
                }

                StepLoopStatus status = runSingleStepWithDualVerification(state, task);
                switch (status) {
                    case PASSED -> {
                        state.pendingSteps.remove(stepNum);
                        int followingStep = nextPendingStepNumber(state);
                        publishCheckpoint(state,
                                followingStep < 0
                                        ? ("Completed Step " + stepNum + " (all steps passed)")
                                        : ("Completed Step " + stepNum + "; next Step " + followingStep),
                                null);
                    }
                    case BACKTRACKED, REQUEUED_CASCADE -> {
                        int requeuedStep = nextPendingStepNumber(state);
                        publishCheckpoint(state,
                                requeuedStep < 0
                                        ? "Requeued after backtrack/cascade"
                                        : ("Requeued chronologically at Step " + requeuedStep),
                                null);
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
            }

            // Drain any pending non-cascading refinements in chronological plan order
            while (!state.pendingRefinements.isEmpty()) {
                int refStep = nextPendingRefinementStep(state);
                String refGuidance = state.pendingRefinements.get(refStep);
                publishCheckpoint(state, "Applying non-cascading refinement to Step " + refStep, null);
                runIsolatedStepRefinement(state, refStep, refGuidance);
                state.pendingRefinements.remove(refStep);
                publishCheckpoint(state, "Finished non-cascading refinement for Step " + refStep, null);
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
            publishCheckpoint(state, "All steps passed — awaiting final Verify Gate", null);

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

    private int nextPendingStepNumber(StageState state) {
        if (state.pendingSteps.isEmpty()) return -1;
        for (PlanStage.PlannedTask t : state.activeTasks) {
            if (state.pendingSteps.contains(t.stepNumber())) {
                return t.stepNumber();
            }
        }
        return -1;
    }

    private int nextPendingRefinementStep(StageState state) {
        for (PlanStage.PlannedTask t : state.activeTasks) {
            if (state.pendingRefinements.containsKey(t.stepNumber())) {
                return t.stepNumber();
            }
        }
        return state.pendingRefinements.keySet().iterator().next();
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

                publishCheckpoint(state,
                        String.format("Executing Step %d (%s :: %s, attempt %d/%d)",
                                stepNum, task.file(), task.targetName(), stepVerifyAttempt, stepMaxVerifyAttempts),
                        new MidStepSnapshot(stepNum, false, stepVerifyAttempt - 1, stepMaxVerifyAttempts,
                                List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                                latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                                isBlamed, isFixPass));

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

                // Check if ExecuteStep explicitly signaled a blocking conflict with an earlier completed step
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
            }

            // Record live checkpoint BEFORE VerifyStep so an interrupt here resumes directly at VerifyStep (never double-applying)
            publishCheckpoint(state,
                    String.format("Verifying Step %d (%s :: %s, attempt %d/%d)",
                            stepNum, task.file(), task.targetName(), stepVerifyAttempt, stepMaxVerifyAttempts),
                    new MidStepSnapshot(stepNum, true, stepVerifyAttempt, stepMaxVerifyAttempts,
                            List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                            latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                            isBlamed, isFixPass));

            // --- VERIFICATION 2: ISOLATED PER-STEP SEMANTIC VERIFICATION (via VerifyStep) ---
            System.out.printf("  [Step %d Verify %d/%d] Verifying step diff attains plan goal & nothing extra (think)...%n",
                    stepNum, stepVerifyAttempt, stepMaxVerifyAttempts);

            VerifyStep.StepVerifyResult verify = verifySingleStepWithRecovery(
                    state, task, rec, stepGuidance, antiCycleNote);
            antiCycleNote = "";

            if (verify.passed()) {
                System.out.printf("  -> [Step %d PASSED] %s%n",
                        stepNum, verify.summary().isBlank() ? "Verified complete with no extra changes." : verify.summary());
                return StepLoopStatus.PASSED;
            }

            // If VerifyStep believes an earlier completed step must change, gate behind user approval (y/n/c)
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
                }
                state.executedByStep.remove(stepNum);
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

                publishCheckpoint(state,
                        String.format("Awaiting Verify Limit Gate on Step %d (%d attempt(s))", stepNum, stepVerifyAttempt),
                        new MidStepSnapshot(stepNum, true, stepVerifyAttempt, stepMaxVerifyAttempts,
                                List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                                latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                                isBlamed, isFixPass));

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
            }
            state.executedByStep.remove(stepNum);

            recordPriorMistake(state.priorMistakesByStep, stepNum, combinedFeedbackText);
            isFixPass = true;
            isBlamed = true;
            prevFaultyDiff = boundDiffOnHunkBoundary(rec.file(), rec.stepDiff(), budgets.getMaxFeedbackContextChars());
            prevBlamedPatchKey = (rec.appliedAction() != null && rec.generatedCode() != null)
                    ? ExecuteStep.buildPatchKey(rec.appliedAction(), rec.startLine(), rec.endLine(), rec.generatedCode())
                    : "";
            latestStepVerifierFeedback = combinedFeedbackText;

            publishCheckpoint(state,
                    String.format("Retrying Step %d after verify failure (attempt %d/%d)",
                            stepNum, stepVerifyAttempt + 1, stepMaxVerifyAttempts),
                    new MidStepSnapshot(stepNum, false, stepVerifyAttempt, stepMaxVerifyAttempts,
                            List.copyOf(stepVerifyStateHistory), consecutiveCycleHits, antiCycleNote,
                            latestStepVerifierFeedback, movedFromCanceled, prevFaultyDiff, prevBlamedPatchKey,
                            isBlamed, isFixPass));
        }
    }

    // =========================================================================
    // ISOLATED NON-CASCADING PER-STEP REFINEMENT (DIRECTLY UPDATES STEP DIFF)
    // =========================================================================

    private void runIsolatedStepRefinement(StageState state, int stepNum, String stepSpecificGuidance) throws IOException {
        PlanStage.PlannedTask task = state.taskByStep.get(stepNum);
        ExecuteStep.ExecutedStepRecord existingRec = state.executedByStep.get(stepNum);
        if (task == null || existingRec == null || stepSpecificGuidance == null || stepSpecificGuidance.isBlank()) {
            return;
        }

        Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
        String verifyDeltaGuidance = "Refinement delta applied to existing Step " + stepNum + " code on disk: "
                + stepSpecificGuidance
                + " (Other parts of Step " + stepNum + "'s goal already exist on disk outside this delta; "
                + "verify that this delta accurately implements the requested change, matches the revised STEP GOAL, and adds nothing extra.)";

        int maxVerifyAttempts = limits.getMaxVerifyIterations();
        int verifyAttempt = 0;
        String latestVerifierFeedback = "";
        String prevFaultyDiff = "";
        String prevBlamedKey = "";
        boolean retryPass = false;

        System.out.printf("%n[Direct Non-Cascading Refinement — Step %d] %s :: %s%n  Guidance: %s%n",
                stepNum, task.file(), task.targetName(), stepSpecificGuidance);

        while (true) {
            verifyAttempt++;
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

            ExecuteStep.ExecutedStepRecord refinedRec = executeTaskWithRecovery(
                    state, task, stepSpecificGuidance, fb, true, true, liveOwnedSpan);

            if (refinedRec.appliedAction() == null) {
                System.out.printf("  -> [Step %d Refinement] No additional code edit needed.%n", stepNum);
                return;
            }

            state.workingManifest = syncWorkingManifestAfterApply(state.workingManifest, refinedRec);

            System.out.printf("  [Step %d Refinement Verify %d/%d] Verifying updated diff satisfies guidance & nothing extra (think)...%n",
                    stepNum, verifyAttempt, maxVerifyAttempts);

            VerifyStep.StepVerifyResult verify = verifySingleStepWithRecovery(
                    state, task, refinedRec, verifyDeltaGuidance, "");

            if (verify.passed()) {
                String combinedStepDiff = existingRec.stepDiff().isBlank()
                        ? refinedRec.stepDiff()
                        : (existingRec.stepDiff() + "\n" + refinedRec.stepDiff());
                String combinedSigs = Utils.mergeCsvTokens(existingRec.implementedSignatures(), refinedRec.implementedSignatures());
                state.executedByStep.put(stepNum, new ExecuteStep.ExecutedStepRecord(
                        stepNum, refinedRec.file(), refinedRec.targetName(),
                        refinedRec.actionLabel(), refinedRec.appliedAction(),
                        refinedRec.startLine(), refinedRec.endLine(),
                        refinedRec.appliedAnchorLine(), refinedRec.appliedDelta(),
                        refinedRec.summaryBullet(), combinedSigs,
                        combinedStepDiff, refinedRec.generatedCode(),
                        false, false, Collections.emptySet(), ""));
                System.out.printf("  -> [Step %d Refinement PASSED] %s%n",
                        stepNum, verify.summary().isBlank() ? "Guidance applied cleanly." : verify.summary());
                return;
            }

            String feedbackText = VerifyStep.buildStepVerifyFeedbackText(verify);
            InteractionController.printDelimiter();
            System.out.printf("[Step %d Refinement VERIFY FAILED (Attempt %d/%d)]%n  %s%n",
                    stepNum, verifyAttempt, maxVerifyAttempts, feedbackText);

            if (verifyAttempt >= maxVerifyAttempts) {
                System.out.println("\n=== STEP " + stepNum + " REFINEMENT DIFF ===\n" + refinedRec.stepDiff());
                InteractionController.VerifyLimitDecision limitDecision =
                        interaction.awaitVerifyLimitGate("Step " + stepNum + " Refinement", verifyAttempt);
                if (limitDecision.type() == InteractionController.VerifyLimitType.REVERT) {
                    diffManager.popLastAppliedRecord(csFile, stepNum);
                    state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());
                    System.out.println("  [Notice] Reverted failed refinement attempt for Step " + stepNum + "; prior accepted changes preserved.");
                    return;
                }
                if (limitDecision.type() == InteractionController.VerifyLimitType.KEEP_AND_EXIT) {
                    return;
                }
                maxVerifyAttempts = Math.max(maxVerifyAttempts, verifyAttempt) + limitDecision.extraIterations();
                if (limitDecision.feedback() != null && !limitDecision.feedback().isBlank()) {
                    stepSpecificGuidance = stepSpecificGuidance + "\n" + limitDecision.feedback().trim();
                    verifyDeltaGuidance = "Refinement delta applied to existing Step " + stepNum + " code on disk: "
                            + stepSpecificGuidance
                            + " (Other parts of Step " + stepNum + "'s goal already exist on disk outside this delta; "
                            + "verify that this delta accurately implements the requested change, matches the revised STEP GOAL, and adds nothing extra.)";
                }
            }

            // Undo ONLY this failed refinement attempt (keeps Step `stepNum`'s prior accepted diff & all other steps intact)
            diffManager.popLastAppliedRecord(csFile, stepNum);
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, task.file());

            recordPriorMistake(state.priorMistakesByStep, stepNum, feedbackText);
            retryPass = true;
            latestVerifierFeedback = feedbackText;
            prevFaultyDiff = boundDiffOnHunkBoundary(refinedRec.file(), refinedRec.stepDiff(), budgets.getMaxFeedbackContextChars());
            prevBlamedKey = ExecuteStep.buildPatchKey(refinedRec.appliedAction(), refinedRec.startLine(), refinedRec.endLine(), refinedRec.generatedCode());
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

        // Deterministically preview all intermediate/dependent steps that would also roll back (0 LLM calls)
        Set<Integer> dependentSteps = computeDependentStepsForBacktrack(state, targetEarlier, currentStepNum);

        InteractionController.BacktrackDecision decision = interaction.awaitBacktrackApprovalGate(
                currentStepNum, targetEarlier, dependentSteps, reason);

        if (decision.type() == InteractionController.BacktrackDecisionType.NO_KEEP_AND_CONTINUE) {
            state.userLockedSteps.addAll(targetEarlier);
            System.out.println("  [Backtrack Denied] Keeping earlier step(s) " + targetEarlier + " untouched as confirmed by user.");
            return StepLoopStatus.PASSED;
        }

        String backtrackGuidance = (decision.type() == InteractionController.BacktrackDecisionType.REVERT_WITH_GUIDANCE
                && decision.guidance() != null)
                ? decision.guidance().trim()
                : "";

        if (!backtrackGuidance.isBlank()) {
            Map<Integer, String> guidanceByStep = new LinkedHashMap<>();
            for (int s : targetEarlier) {
                guidanceByStep.put(s, backtrackGuidance);
            }
            PlanValidationResult planVal = proposeAndValidatePlanRevision(
                    state, targetEarlier, guidanceByStep, Collections.emptySet(), Collections.emptyList(),
                    backtrackGuidance, "", "");
            if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.CANCEL) {
                System.out.println("  [Backtrack Canceled] Plan update canceled; keeping earlier step(s) untouched.");
                return StepLoopStatus.PASSED;
            }
            if (planVal.approvedRevision() != null) {
                commitApprovedPlanUpdatesToTasksAndContract(state, planVal.approvedRevision());
                for (int s : targetEarlier) {
                    state.stepUserGuidance.remove(s);
                }
                backtrackGuidance = planVal.revisedGuidance().isBlank() ? backtrackGuidance : planVal.revisedGuidance();
            }
        }

        // User approved revert ('y' or 'c'): undo current step attempt if applied, then selectively roll back earlier + dependent steps
        if (currentRecWasApplied && currentRec != null && currentRec.appliedAction() != null) {
            Path curFile = workspaceDir.resolve(currentTask.file()).toAbsolutePath().normalize();
            diffManager.popLastAppliedRecord(curFile, currentStepNum);
            state.executedByStep.remove(currentStepNum);
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, currentTask.file());
        }

        Set<Integer> toRollback = new LinkedHashSet<>(targetEarlier);
        toRollback.addAll(dependentSteps);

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
                    fixNote += "\nPlan was updated per user guidance — implement the revised STEP GOAL cleanly.";
                }
                state.pendingFixContextByStep.put(s, fixNote);
            }
        }

        Set<Integer> actuallyRolledBack = performSelectiveRelatedRollback(state, toRollback);
        refreshManifestForSteps(state, actuallyRolledBack);

        state.pendingSteps.addAll(actuallyRolledBack);
        state.pendingSteps.add(currentStepNum);
        int resumeStep = nextPendingStepNumber(state);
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
    // FEEDBACK UNDERSTANDING & CASCADE ANALYSIS (VERIFY PASSED / LIMIT GATES)
    // =========================================================================

    private FeedbackFlowResult handleUserFeedbackFlow(
            StageState state,
            String initialFeedback,
            int activeLimitStepNum) throws IOException {

        String currentGuidance = initialFeedback == null ? "" : initialFeedback.trim();
        if (currentGuidance.isEmpty()) {
            return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
        }

        while (true) {
            System.out.println("\n  [Feedback Understanding] Analyzing user guidance for per-step scope and potential cascades (think)...");
            FeedbackAnalysis analysis = understandUserFeedbackWithRecovery(state, currentGuidance, activeLimitStepNum);

            // Deterministically verify whether modifying/canceling/splicing steps would physically or transitively cascade
            DeterministicCascadeResult detCascade = detectDeterministicCascades(state, analysis, activeLimitStepNum);

            Set<Integer> mentioned = new LinkedHashSet<>(analysis.mentionedSteps());
            mentioned.addAll(analysis.cancelSteps());
            mentioned.addAll(analysis.perStepGuidance().keySet());
            mentioned.retainAll(state.taskByStep.keySet());

            Set<Integer> allCascaded = new LinkedHashSet<>();
            for (int cs : analysis.llmCascadeSteps()) {
                if (state.executedByStep.containsKey(cs) && !mentioned.contains(cs)) {
                    allCascaded.add(cs);
                }
            }
            allCascaded.addAll(detCascade.cascadedSteps());

            boolean hasCascade = analysis.llmDetectedCascade()
                    || !allCascaded.isEmpty()
                    || !detCascade.reasons().isEmpty();

            if (!hasCascade) {
                Set<Integer> stepsToModifyInPlan = new LinkedHashSet<>(analysis.perStepGuidance().keySet());
                stepsToModifyInPlan.addAll(mentioned);
                stepsToModifyInPlan.removeAll(analysis.cancelSteps());
                stepsToModifyInPlan.retainAll(state.taskByStep.keySet());

                Set<Integer> validCancels = new LinkedHashSet<>();
                for (int c : analysis.cancelSteps()) {
                    if (state.taskByStep.containsKey(c)) validCancels.add(c);
                }

                Map<Integer, String> guidanceByStep = new LinkedHashMap<>();
                for (int s : stepsToModifyInPlan) {
                    guidanceByStep.put(s, analysis.perStepGuidance().getOrDefault(s, currentGuidance));
                }

                PlanValidationResult planVal = proposeAndValidatePlanRevision(
                        state, stepsToModifyInPlan, guidanceByStep, validCancels, analysis.extraTasks(),
                        currentGuidance, analysis.updatedExactNames(), analysis.updatedContractSummary());

                if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.CANCEL) {
                    System.out.println("  [Feedback Canceled] Current plan and files remain untouched.");
                    return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
                }
                if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.REVISE_GUIDANCE) {
                    currentGuidance = planVal.revisedGuidance().trim();
                    System.out.println("  [Feedback Revised] Re-analyzing updated guidance against untouched current diffs...");
                    continue;
                }

                ProposedPlanRevision approved = planVal.approvedRevision();
                commitApprovedPlanUpdatesToTasksAndContract(state, approved);

                String currentStepDirectGuidance = "";
                Set<Integer> stepsToRefine = new LinkedHashSet<>(stepsToModifyInPlan);
                stepsToRefine.retainAll(state.executedByStep.keySet());

                if (activeLimitStepNum > 0 && stepsToRefine.contains(activeLimitStepNum)) {
                    // Guidance is now integrated directly into Step `activeLimitStepNum`'s PlannedTask; clear stale side guidance
                    state.stepUserGuidance.remove(activeLimitStepNum);
                    stepsToRefine.remove(activeLimitStepNum);
                }

                if (!approved.cancelSteps().isEmpty()) {
                    Set<Integer> rolled = performSelectiveRelatedRollback(state, approved.cancelSteps());
                    refreshManifestForSteps(state, rolled);
                    dropCanceledSteps(state, approved.cancelSteps());
                }

                if (!stepsToRefine.isEmpty()) {
                    System.out.println("  [Feedback Understanding] Guidance integrated into plan (non-cascading). Refining step(s) "
                            + stepsToRefine + " directly on their live diffs without touching other steps.");
                    for (int s : stepsToRefine) {
                        String g = guidanceByStep.getOrDefault(s, currentGuidance);
                        state.pendingRefinements.put(s, g);
                    }
                    publishCheckpoint(state, "Queued non-cascading refinements for step(s) " + stepsToRefine, null);
                    while (!state.pendingRefinements.isEmpty()) {
                        int s = nextPendingRefinementStep(state);
                        String g = state.pendingRefinements.get(s);
                        if (g != null) {
                            runIsolatedStepRefinement(state, s, g);
                        }
                        state.pendingRefinements.remove(s);
                        publishCheckpoint(state, "Completed non-cascading refinement for Step " + s, null);
                    }
                }

                if (!approved.extraTasks().isEmpty()) {
                    List<PlanStage.PlannedTask> spliced = addExtraTasksToState(state, approved.extraTasks());
                    System.out.println("  [Feedback Understanding] Spliced " + spliced.size()
                            + " new task(s) chronologically into active plan for execution & verification.");
                    // If a new task was spliced before the active limit step, undo the active step's failed on-disk attempt first
                    if (activeLimitStepNum > 0) {
                        int nextPending = nextPendingStepNumber(state);
                        if (nextPending > 0 && nextPending != activeLimitStepNum) {
                            ExecuteStep.ExecutedStepRecord failedRec = state.executedByStep.remove(activeLimitStepNum);
                            if (failedRec != null) {
                                if (failedRec.appliedAction() != null) {
                                    Path activeFile = workspaceDir.resolve(failedRec.file()).toAbsolutePath().normalize();
                                    diffManager.popLastAppliedRecord(activeFile, activeLimitStepNum);
                                    state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(
                                            workspaceDir, state.workingManifest, failedRec.file());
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
                            if (state.taskByStep.containsKey(activeLimitStepNum)) {
                                state.pendingSteps.add(activeLimitStepNum);
                            }
                            publishCheckpoint(state, "Spliced new task Step " + nextPending + " before Step " + activeLimitStepNum, null);
                            return new FeedbackFlowResult(FeedbackFlowStatus.REQUEUED_CASCADE, "");
                        }
                    }
                }

                publishCheckpoint(state, "Applied approved non-cascading plan update", null);
                return new FeedbackFlowResult(FeedbackFlowStatus.APPLIED_NON_CASCADING, currentStepDirectGuidance);
            }

            // Cascading path: warn the user with full reasons and validate before changing any files
            StringBuilder reasonSb = new StringBuilder();
            if (!analysis.llmCascadeReason().isBlank()) {
                reasonSb.append("- Semantic impact: ").append(analysis.llmCascadeReason().trim()).append("\n");
            }
            for (String r : detCascade.reasons()) {
                reasonSb.append("- ").append(r).append("\n");
            }

            InteractionController.CascadeDecision decision = interaction.awaitCascadeConfirmationGate(
                    mentioned, allCascaded, reasonSb.toString().trim());

            switch (decision.type()) {
                case CANCEL -> {
                    System.out.println("  [Feedback Canceled] Current file changes remain untouched.");
                    return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
                }
                case CHANGE_GUIDANCE -> {
                    currentGuidance = decision.revisedGuidance().trim();
                    System.out.println("  [Feedback Revised] Re-analyzing updated guidance against untouched current diffs...");
                }
                case PROCEED -> {
                    Set<Integer> stepsToCancel = new LinkedHashSet<>();
                    for (int c : analysis.cancelSteps()) {
                        if (state.taskByStep.containsKey(c) || state.executedByStep.containsKey(c)) {
                            stepsToCancel.add(c);
                        }
                    }

                    Set<Integer> stepsToModifyInPlan = new LinkedHashSet<>(mentioned);
                    stepsToModifyInPlan.addAll(analysis.perStepGuidance().keySet());
                    stepsToModifyInPlan.addAll(allCascaded);
                    stepsToModifyInPlan.removeAll(stepsToCancel);
                    stepsToModifyInPlan.retainAll(state.taskByStep.keySet());

                    Map<Integer, String> guidanceByStep = new LinkedHashMap<>();
                    for (int s : stepsToModifyInPlan) {
                        String stepFb = analysis.perStepGuidance().getOrDefault(s, "");
                        if (stepFb.isBlank() && mentioned.contains(s)) {
                            stepFb = currentGuidance;
                        } else if (stepFb.isBlank()) {
                            stepFb = "Adjust only if needed to align with cascading update: " + currentGuidance;
                        }
                        guidanceByStep.put(s, stepFb);
                    }

                    PlanValidationResult planVal = proposeAndValidatePlanRevision(
                            state, stepsToModifyInPlan, guidanceByStep, stepsToCancel, analysis.extraTasks(),
                            currentGuidance, analysis.updatedExactNames(), analysis.updatedContractSummary());

                    if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.CANCEL) {
                        System.out.println("  [Feedback Canceled] Current plan and files remain untouched.");
                        return new FeedbackFlowResult(FeedbackFlowStatus.CANCELED, "");
                    }
                    if (planVal.decisionType() == InteractionController.PlanRevisionDecisionType.REVISE_GUIDANCE) {
                        currentGuidance = planVal.revisedGuidance().trim();
                        System.out.println("  [Feedback Revised] Re-analyzing updated guidance against untouched current diffs...");
                        continue;
                    }

                    ProposedPlanRevision approved = planVal.approvedRevision();
                    commitApprovedPlanUpdatesToTasksAndContract(state, approved);

                    Set<Integer> toRollback = new LinkedHashSet<>();
                    toRollback.addAll(stepsToCancel);
                    for (int m : mentioned) {
                        if (state.executedByStep.containsKey(m)) toRollback.add(m);
                    }
                    toRollback.addAll(allCascaded);
                    if (activeLimitStepNum > 0 && state.executedByStep.containsKey(activeLimitStepNum)) {
                        toRollback.add(activeLimitStepNum);
                    }

                    Map<String, String> canceledDiffsForMigration = new LinkedHashMap<>();
                    for (int s : toRollback) {
                        ExecuteStep.ExecutedStepRecord oldRec = state.executedByStep.get(s);
                        if (oldRec != null && !oldRec.stepDiff().isBlank()) {
                            state.previousFaultyDiffByStep.put(s,
                                    boundDiffOnHunkBoundary(oldRec.file(), oldRec.stepDiff(), budgets.getMaxFeedbackContextChars()));
                            if (stepsToCancel.contains(s)) {
                                String key = String.format("Canceled Step %d (%s :: %s)",
                                        oldRec.stepNumber(), oldRec.file(), oldRec.targetName());
                                canceledDiffsForMigration.put(key, oldRec.stepDiff());
                            }
                        }
                        state.stepUserGuidance.remove(s);
                        if (mentioned.contains(s) || analysis.perStepGuidance().containsKey(s)) {
                            state.explicitlyBlamedSteps.add(s);
                            state.pendingFixContextByStep.put(s,
                                    "Plan updated per user feedback — implement the revised STEP GOAL cleanly.");
                        } else if (!analysis.overallSummary().isBlank()) {
                            state.pendingFixContextByStep.put(s,
                                    "Re-apply against updated plan/dependencies: " + analysis.overallSummary());
                        }
                    }

                    String migrationCtx = formatBoundedMigrationDiffs(canceledDiffsForMigration, budgets.getMaxFeedbackContextChars());
                    Set<Integer> actuallyRolledBack = performSelectiveRelatedRollback(state, toRollback);
                    refreshManifestForSteps(state, actuallyRolledBack);

                    if (!stepsToCancel.isEmpty()) {
                        dropCanceledSteps(state, stepsToCancel);
                    }

                    List<PlanStage.PlannedTask> addedExtras = addExtraTasksToState(state, approved.extraTasks());
                    if (!migrationCtx.isBlank()) {
                        for (PlanStage.PlannedTask extra : addedExtras) {
                            state.movedFromCanceledByStep.put(extra.stepNumber(), migrationCtx);
                        }
                    }

                    for (int s : actuallyRolledBack) {
                        if (!stepsToCancel.contains(s) && state.taskByStep.containsKey(s)) {
                            state.pendingSteps.add(s);
                        }
                    }
                    if (activeLimitStepNum > 0 && !stepsToCancel.contains(activeLimitStepNum)
                            && state.taskByStep.containsKey(activeLimitStepNum)) {
                        state.pendingSteps.add(activeLimitStepNum);
                    }

                    int nextStep = nextPendingStepNumber(state);
                    publishCheckpoint(state,
                            nextStep < 0
                                    ? "Committed cascading plan update"
                                    : ("Committed cascading plan update; queued at Step " + nextStep),
                            null);

                    System.out.println("  [Cascading Update Queued] Rolled back step(s) " + actuallyRolledBack
                            + ". Re-executing chronologically from Step "
                            + (nextStep < 0 ? "N/A" : nextStep) + ".");
                    return new FeedbackFlowResult(FeedbackFlowStatus.REQUEUED_CASCADE, "");
                }
            }
        }
    }

    private FeedbackAnalysis understandUserFeedbackWithRecovery(
            StageState state,
            String userFeedback,
            int activeLimitStepNum) throws IOException {
        return runWithLocalContextRecovery("Feedback Understanding",
                () -> understandUserFeedbackOnce(state, userFeedback, activeLimitStepNum));
    }

    private FeedbackAnalysis understandUserFeedbackOnce(
            StageState state,
            String userFeedback,
            int activeLimitStepNum) throws IOException {

        StringBuilder stepLog = new StringBuilder();
        for (PlanStage.PlannedTask pt : state.activeTasks) {
            ExecuteStep.ExecutedStepRecord rec = state.executedByStep.get(pt.stepNumber());
            if (rec != null) {
                stepLog.append(String.format("%d. [APPLIED: %s] %s (%s, Lines %d-%d): %s | SIGNATURES: %s%n",
                        rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                        rec.startLine(), rec.endLine(), rec.summaryBullet(), rec.implementedSignatures()));
            } else {
                stepLog.append(String.format("%d. [PENDING: %s] %s (%s): %s%n",
                        pt.stepNumber(), pt.suggestedAction(), pt.file(), pt.targetName(), pt.goal()));
            }
        }

        Map<String, String> fileDiffs = collectFileDiffMap(state.trackedFiles);
        List<String> hunkChunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(fileDiffs, budgets.getMaxVerifyChunkChars());
        List<String> workspaceFiles = listWorkspaceCsFiles();

        String sysPrompt = """
            Understand USER FEEDBACK against the currently applied steps and live diffs, and determine TWO things:
            1) Whether the feedback can be applied independently per mentioned step (NO cascades to other steps or between the mentioned steps).
            2) Whether any change in the feedback would CASCADE (e.g., renaming a symbol/field/method, changing a method signature/visibility/return type, moving logic between files/classes, removing something referenced by another step, splicing a new producer step before an already-executed consumer step, or changing shared state used by other steps).
            Rules:
            - USER FEEDBACK has highest priority and overrides prior contract details when conflicting.
            - If the user asks for changes to specific steps (e.g. Steps 3, 4, 5) that are self-contained inside each step and do NOT affect any other step's symbols, signatures, contracts, or behavior, set CAUSES_CASCADE: NO and emit clean per-step guidance under PER_STEP_GUIDANCE for each mentioned step.
            - If ANY change affects another step (whether another mentioned step or an untouched step), set CAUSES_CASCADE: YES, list the affected steps under CASCADE_STEPS, and explain clearly under CASCADE_REASON why cascades would happen.
            - Use CANCEL_STEPS only if an existing step's edit should be dropped/moved to another file.
            - Use EXTRA_TASKS only if brand-new work or moved work in another file/symbol is needed. ALWAYS specify chronological placement for each extra task via `PLACE: BEFORE_STEP <n>`, `PLACE: AFTER_STEP <n>`, or `PLACE: END` so producers execute before consumers.
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <step-by-step cascade analysis>
            MENTIONED_STEPS: <comma-separated existing step integers directly referenced by feedback, or NONE>
            CANCEL_STEPS: <comma-separated existing step integers to revert and drop permanently, or NONE>
            CAUSES_CASCADE: <YES | NO>
            CASCADE_STEPS: <comma-separated additional step integers affected by cascades, or NONE>
            CASCADE_REASON: <concrete explanation of why cascades would occur, or NONE>
            UPDATED_EXACT_NAMES: <comma-separated any new/renamed identifiers, or NONE>
            UPDATED_CONTRACT_SUMMARY: <updated global constraints summary if changed, or NONE>
            OVERALL_SUMMARY: <1-2 sentence summary of the feedback plan>
            PER_STEP_GUIDANCE:
            - STEP <n>: <exact self-contained guidance to apply to step n>
            (or NONE)
            EXTRA_TASKS:
            - PLACE: <BEFORE_STEP n | AFTER_STEP n | END> | ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
            (or NONE)
            """;

        StringBuilder basePrompt = new StringBuilder();
        basePrompt.append("=== USER FEEDBACK (HIGHEST PRIORITY) ===\n").append(userFeedback).append("\n\n");
        if (activeLimitStepNum > 0) {
            basePrompt.append("=== CURRENTLY ACTIVE STEP AT LIMIT GATE ===\nStep ").append(activeLimitStepNum).append("\n\n");
        }
        if (!workspaceFiles.isEmpty()) {
            basePrompt.append("=== AVAILABLE WORKSPACE .CS FILES ===\n")
                      .append(String.join(", ", workspaceFiles)).append("\n\n");
        }
        basePrompt.append("=== CURRENT PLAN & APPLIED STEPS ON DISK (CHRONOLOGICAL ORDER) ===\n")
                  .append(stepLog.isEmpty() ? "(None yet)" : stepLog).append("\n");
        basePrompt.append("=== CURRENT SHARED CONTRACT ===\n")
                  .append("EXACT_NAMES: ").append(state.contract.exactNames()).append("\n")
                  .append("CONTRACT_SUMMARY: ").append(state.contract.summary()).append("\n\n");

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

        String response = llamaClient.chatCompletion(sysPrompt, chosenPrompt);
        return parseFeedbackAnalysis(response, state.nextStepNumber, activeLimitStepNum, userFeedback, state);
    }

    private DeterministicCascadeResult detectDeterministicCascades(
            StageState state,
            FeedbackAnalysis analysis,
            int activeLimitStepNum) {

        Set<Integer> cascaded = new LinkedHashSet<>();
        List<String> reasons = new ArrayList<>();

        Set<Integer> targeted = new LinkedHashSet<>(analysis.mentionedSteps());
        targeted.addAll(analysis.perStepGuidance().keySet());
        targeted.retainAll(state.executedByStep.keySet());

        // 1. Canceling a step cascades to any step that depends on it or breaks during selective rollback preview
        if (!analysis.cancelSteps().isEmpty()) {
            Set<Integer> validCancels = new LinkedHashSet<>();
            for (int c : analysis.cancelSteps()) {
                if (state.executedByStep.containsKey(c)) validCancels.add(c);
            }
            if (!validCancels.isEmpty()) {
                Set<Integer> previewRemoved = previewSelectiveRollbackCascades(state, validCancels);
                for (int r : previewRemoved) {
                    if (!validCancels.contains(r)) {
                        cascaded.add(r);
                    }
                }
                Set<Integer> depProbe = new LinkedHashSet<>(validCancels);
                int earliest = getEarliestOrderStep(state, depProbe);
                if (earliest > 0) {
                    expandTransitiveRelatedSubsequentSteps(state, earliest, depProbe);
                }
                for (int d : depProbe) {
                    if (!validCancels.contains(d)) {
                        cascaded.add(d);
                    }
                }
                if (!cascaded.isEmpty()) {
                    reasons.add("Canceling step(s) " + validCancels + " affects dependent/overlapping step(s) " + cascaded + ".");
                }
            }
        }

        // 2. For each targeted step, dry-run whether its live region overlaps or physically underpins any other applied step
        for (int s : targeted) {
            if (s == activeLimitStepNum) continue;
            PlanStage.PlannedTask t = state.taskByStep.get(s);
            if (t == null) continue;
            Path csFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();

            DiffAndPatchManager.SelectiveRollbackResult preview =
                    diffManager.previewRollbackFileRemovingSteps(csFile, Set.of(s));
            Set<Integer> fileCascades = new LinkedHashSet<>();
            for (int removed : preview.removedStepNumbers()) {
                if (removed != s && state.executedByStep.containsKey(removed)) {
                    fileCascades.add(removed);
                }
            }
            if (!fileCascades.isEmpty()) {
                cascaded.addAll(fileCascades);
                reasons.add(String.format(
                        "Same-file edit dependency in %s: Step %d underpins or overlaps the lines/anchors of step(s) %s.",
                        t.file(), s, fileCascades));
            }
        }

        // 3. Check if any EXTRA_TASK spliced chronologically BEFORE already-executed steps impacts downstream steps
        for (PlacedExtraTask placed : analysis.extraTasks()) {
            int insertIdx = computeInsertionIndex(state.activeTasks, placed);
            if (insertIdx >= state.activeTasks.size()) continue;

            Set<Integer> affectedDownstream = new LinkedHashSet<>();
            for (int i = insertIdx; i < state.activeTasks.size(); i++) {
                PlanStage.PlannedTask downstream = state.activeTasks.get(i);
                int dsNum = downstream.stepNumber();
                if (!state.executedByStep.containsKey(dsNum)) continue;
                if (targeted.contains(dsNum) || analysis.cancelSteps().contains(dsNum)) continue;
                ExecuteStep.ExecutedStepRecord dsRec = state.executedByStep.get(dsNum);
                if (isStepRelatedToEarlierStep(downstream, dsRec, placed.task(), null)) {
                    affectedDownstream.add(dsNum);
                }
            }
            if (!affectedDownstream.isEmpty()) {
                cascaded.addAll(affectedDownstream);
                reasons.add(String.format(
                        "New task (%s :: %s) inserted before Step %d affects already-executed downstream step(s) %s.",
                        placed.task().file(), placed.task().targetName(),
                        state.activeTasks.get(insertIdx).stepNumber(), affectedDownstream));
            }
        }

        // 4. If LLM flagged a cascade, expand transitive downstream dependencies for those steps
        if (analysis.llmDetectedCascade() || !analysis.llmCascadeSteps().isEmpty()) {
            Set<Integer> seed = new LinkedHashSet<>(targeted);
            seed.addAll(analysis.llmCascadeSteps());
            seed.retainAll(state.executedByStep.keySet());
            if (!seed.isEmpty()) {
                Set<Integer> expanded = new LinkedHashSet<>(seed);
                int earliest = getEarliestOrderStep(state, expanded);
                if (earliest > 0) {
                    expandTransitiveRelatedSubsequentSteps(state, earliest, expanded);
                }
                for (int e : expanded) {
                    if (!targeted.contains(e)) {
                        cascaded.add(e);
                    }
                }
            }
        }

        return new DeterministicCascadeResult(cascaded, reasons);
    }

    private FeedbackAnalysis parseFeedbackAnalysis(
            String response,
            int nextStepNumber,
            int activeLimitStepNum,
            String rawFeedback,
            StageState state) {

        String normalized = stripMarkdownLabels(response);
        Set<Integer> mentioned = Utils.parseIntSet(extractField(normalized, "MENTIONED_STEPS:"));
        Set<Integer> cancels = Utils.parseIntSet(extractField(normalized, "CANCEL_STEPS:"));
        String cascadeFlag = extractField(normalized, "CAUSES_CASCADE:").toUpperCase(Locale.ROOT);
        boolean llmCascade = cascadeFlag.startsWith("YES") || cascadeFlag.contains("TRUE");
        Set<Integer> cascadeSteps = Utils.parseIntSet(extractField(normalized, "CASCADE_STEPS:"));
        String cascadeReason = Utils.extractSectionBounded(normalized, "CASCADE_REASON:",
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

        // Fallback if the LLM omitted step numbers despite user feedback referencing a file/symbol or active limit step
        if (mentioned.isEmpty() && cancels.isEmpty() && perStepGuidance.isEmpty() && extraTasks.isEmpty()) {
            if (activeLimitStepNum > 0) {
                mentioned.add(activeLimitStepNum);
                perStepGuidance.put(activeLimitStepNum, rawFeedback);
            } else {
                String fbLower = rawFeedback.toLowerCase(Locale.ROOT);
                for (ExecuteStep.ExecutedStepRecord rec : state.executedByStep.values()) {
                    if (fbLower.contains(rec.file().toLowerCase(Locale.ROOT))
                            || fbLower.contains(rec.targetName().toLowerCase(Locale.ROOT))) {
                        mentioned.add(rec.stepNumber());
                        perStepGuidance.put(rec.stepNumber(), rawFeedback);
                    }
                }
            }
        }

        if (!cascadeSteps.isEmpty()) {
            llmCascade = true;
        }

        return new FeedbackAnalysis(
                mentioned, cancels, llmCascade, cascadeSteps, cascadeReason,
                perStepGuidance, updatedNames, updatedSummary, extraTasks, overallSummary);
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
        // Stage 4 handles context overflows locally per call/step so earlier verified steps are NEVER wiped out.
        throw ex;
    }

    // =========================================================================
    // RELATED-CHANGE DETECTION & SELECTIVE ROLLBACK / DRY-RUN PREVIEW (0 LLM)
    // =========================================================================

    private Set<Integer> computeDependentStepsForBacktrack(
            StageState state,
            Set<Integer> targetEarlier,
            int currentStepNum) {
        Set<Integer> probe = new LinkedHashSet<>(targetEarlier);
        if (probe.isEmpty()) return Collections.emptySet();

        // 1. Transitive symbol/dependency expansion in chronological plan order
        int earliest = getEarliestOrderStep(state, probe);
        if (earliest > 0) {
            expandTransitiveRelatedSubsequentSteps(state, earliest, probe);
        }

        // 2. Dry-run same-file rollback cascade preview (0 LLM calls, no disk writes)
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

    private Set<Integer> performSelectiveRelatedRollback(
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

            Set<Integer> newlyCascaded = new LinkedHashSet<>();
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
                        newlyCascaded.add(removedStep);
                    }
                }
            }

            allRolledBack.addAll(pendingToRevert);

            for (int removed : allRolledBack) {
                state.executedByStep.remove(removed);
            }

            Set<Integer> nextWave = new LinkedHashSet<>();
            if (!newlyCascaded.isEmpty()) {
                Set<Integer> probe = new LinkedHashSet<>(allRolledBack);
                int earliest = getEarliestOrderStep(state, probe);
                if (earliest > 0) {
                    expandTransitiveRelatedSubsequentSteps(state, earliest, probe);
                }
                for (int s : probe) {
                    if (!allRolledBack.contains(s)) {
                        nextWave.add(s);
                    }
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
            Identify concisely which files, symbols, or step numbers in this chunk are affected by USER FEEDBACK (or could cascade to other steps), or output `NO_IMPACT`.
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
    // FAST NO-THINK PLAN INTEGRATION, 0-LLM VALIDATION, PLAN DIFF & USER GATE
    // =========================================================================

    private PlanValidationResult proposeAndValidatePlanRevision(
            StageState state,
            Set<Integer> stepsToRewrite,
            Map<Integer, String> guidanceByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary) throws IOException {

        String activeGuidance = overallGuidance == null ? "" : overallGuidance.trim();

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
                        extraTasks == null ? Collections.emptyList() : List.copyOf(extraTasks));
            } else {
                System.out.printf("  [Plan Integration] Updating step(s) %s with user guidance (think)...%n",
                        stepsToRewrite);
                proposal = integrateGuidanceIntoPlanWithRecovery(
                        state, stepsToRewrite, guidanceByStep, cancelSteps, extraTasks,
                        activeGuidance, suggestedExactNames, suggestedContractSummary, true, "");
            }

            // Deterministic 0-LLM validation on revised & added tasks (anchor/symbol resolution + chronological order)
            Set<Integer> focusSteps = new LinkedHashSet<>();
            if (stepsToRewrite != null) focusSteps.addAll(stepsToRewrite);
            List<PlanStage.PlannedTask> previewOrdered = buildPreviewOrderedTasks(state, proposal, focusSteps);
            List<String> validationErrors = PlanStage.validateRevisedTasksDeterministic(
                    workspaceDir, diffManager, proposal.exactNames(), previewOrdered, focusSteps);

            // Retry once in think mode with explicit fix hints if 0-LLM validation flagged an error
            if (!validationErrors.isEmpty() && hasRewrittenSteps) {
                String errSummary = String.join("\n", validationErrors);
                System.out.println("  [Plan Integration] Revision failed 0-LLM validation — retrying once with fix hints (think):\n" + errSummary);
                ProposedPlanRevision retryProposal = integrateGuidanceIntoPlanWithRecovery(
                        state, stepsToRewrite, guidanceByStep, cancelSteps, extraTasks,
                        activeGuidance, suggestedExactNames, suggestedContractSummary, true, errSummary);
                Set<Integer> retryFocus = new LinkedHashSet<>(stepsToRewrite);
                List<PlanStage.PlannedTask> retryPreview = buildPreviewOrderedTasks(state, retryProposal, retryFocus);
                List<String> retryErrors = PlanStage.validateRevisedTasksDeterministic(
                        workspaceDir, diffManager, retryProposal.exactNames(), retryPreview, retryFocus);
                if (retryErrors.size() <= validationErrors.size()) {
                    proposal = retryProposal;
                    validationErrors = retryErrors;
                }
            }

            // Deterministic 0-LLM comparison (display-only, never saved)
            String deterministicDiff = formatDeterministicPlanDiff(state, proposal);
            if (!validationErrors.isEmpty()) {
                deterministicDiff = deterministicDiff
                        + "\n\n[Plan Validation Warnings (0-LLM Check)]\n"
                        + String.join("\n", validationErrors);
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
                            null,
                            decision.guidance().trim());
                }
            }
        }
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
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary,
            boolean useThinkMode,
            String validationFeedback) throws IOException {
        return runWithLocalContextRecovery(
                useThinkMode ? "Plan Integration (think)" : "Plan Integration (no-think)",
                () -> integrateGuidanceIntoPlanOnce(
                        state, stepsToRewrite, guidanceByStep, cancelSteps, extraTasks,
                        overallGuidance, suggestedExactNames, suggestedContractSummary,
                        useThinkMode, validationFeedback));
    }

    private ProposedPlanRevision integrateGuidanceIntoPlanOnce(
            StageState state,
            Set<Integer> stepsToRewrite,
            Map<Integer, String> guidanceByStep,
            Set<Integer> cancelSteps,
            List<PlacedExtraTask> extraTasks,
            String overallGuidance,
            String suggestedExactNames,
            String suggestedContractSummary,
            boolean useThinkMode,
            String validationFeedback) {

        String sysPrompt = """
            Update the listed TARGET STEP(S) and global contract fields so USER GUIDANCE is thoroughly and cleanly integrated into the plan with ZERO contradictions.
            Rules:
            - GUIDANCE-FIRST UPDATE: Apply USER GUIDANCE completely across the listed steps, replacing any contradicted clauses in each GOAL, EXACT_NAMES, or CONTRACT_SUMMARY. You MAY update ACTION, TYPE, TARGET, ANCHOR, DEPS, and GOAL whenever USER GUIDANCE changes how or where the edit should occur.
            - TARGET must ALWAYS be an EXISTING C# symbol on disk from AVAILABLE EXISTING SYMBOLS (never invent a new symbol in TARGET).
            - NEVER invent new steps or omit any of the listed step numbers. Emit exactly one `STEP <n>:` line for every listed step number.
            - For EXACT_NAMES and CONTRACT_SUMMARY, output `UNCHANGED` unless USER GUIDANCE actually adds, renames, removes, or contradicts a symbol or global constraint; if changed, output the complete clean replacement value.
            - No code, no Markdown bold/headings.
            Output strictly in this plain-text format:
            EXACT_NAMES: <complete updated comma-separated identifier list, or UNCHANGED>
            CONTRACT_SUMMARY: <complete updated concise global constraints, or UNCHANGED>
            UPDATED_TASKS:
            STEP <n>: ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactSymbol> | ANCHOR: <anchor or NONE> | DEPS: <deps or NONE> | GOAL: <clean integrated goal>
            """;

        StringBuilder prompt = new StringBuilder();
        prompt.append("=== USER GUIDANCE (OVERRIDES CONFLICTING PLAN DETAILS) ===\n")
              .append(overallGuidance).append("\n\n");

        if (validationFeedback != null && !validationFeedback.isBlank()) {
            prompt.append("=== DETERMINISTIC VALIDATION ERRORS FROM PREVIOUS DRAFT (FIX THESE) ===\n")
                  .append(validationFeedback).append("\n\n");
        }

        if (guidanceByStep != null && !guidanceByStep.isEmpty()) {
            prompt.append("=== PER-STEP GUIDANCE ===\n");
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

        String response = useThinkMode
                ? llamaClient.chatCompletion(sysPrompt, prompt.toString())
                : llamaClient.chatCompletionNoThink(sysPrompt, prompt.toString());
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
                extraTasks == null ? Collections.emptyList() : List.copyOf(extraTasks));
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

    /**
     * Pure deterministic (0-LLM) display-only comparison between the current Stage 4 plan
     * and the proposed revised plan. Never persisted to disk or sent to any LLM.
     */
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

        // Per-step deterministic field diff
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

        // Newly added tasks with explicit chronological placement label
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

    private void publishCheckpoint(StageState state, String spotSummary, MidStepSnapshot midStep) {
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

    private String encodeExecutedRecords(Map<Integer, ExecuteStep.ExecutedStepRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (ExecuteStep.ExecutedStepRecord r : records.values()) {
            sb.append(r.stepNumber()).append('|')
              .append(StageCheckpointManager.encodeString(r.file())).append('|')
              .append(StageCheckpointManager.encodeString(r.targetName())).append('|')
              .append(StageCheckpointManager.encodeString(r.actionLabel())).append('|')
              .append(r.appliedAction() == null ? "NULL" : r.appliedAction().name()).append('|')
              .append(r.startLine()).append('|')
              .append(r.endLine()).append('|')
              .append(r.appliedAnchorLine()).append('|')
              .append(r.appliedDelta()).append('|')
              .append(StageCheckpointManager.encodeString(r.summaryBullet())).append('|')
              .append(StageCheckpointManager.encodeString(r.implementedSignatures())).append('|')
              .append(StageCheckpointManager.encodeString(r.stepDiff())).append('|')
              .append(StageCheckpointManager.encodeString(r.generatedCode())).append('|')
              .append(r.stalledOnRepeatedPatch()).append('|')
              .append(r.backtrackRequested()).append('|')
              .append(StageCheckpointManager.encodeIntCollection(r.backtrackTargetSteps())).append('|')
              .append(StageCheckpointManager.encodeString(r.backtrackReason()))
              .append('\n');
        }
        return sb.toString();
    }

    private Map<Integer, ExecuteStep.ExecutedStepRecord> decodeExecutedRecords(String raw) {
        Map<Integer, ExecuteStep.ExecutedStepRecord> out = new TreeMap<>();
        if (raw == null || raw.isBlank()) return out;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            String[] p = line.split("\\|", -1);
            if (p.length != 17) continue;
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
            out.put(stepNum, new ExecuteStep.ExecutedStepRecord(
                    stepNum, file, targetName, actionLabel, appliedAction,
                    startLine, endLine, appliedAnchorLine, appliedDelta,
                    summaryBullet == null ? "" : summaryBullet,
                    implementedSigs == null ? "NONE" : implementedSigs,
                    stepDiff == null ? "" : stepDiff,
                    generatedCode == null ? "" : generatedCode,
                    stalled, btReq, btTargets, btReason == null ? "" : btReason));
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
}