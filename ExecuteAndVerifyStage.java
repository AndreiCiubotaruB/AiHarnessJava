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

        public int getMaxInspectChunkLines() { return maxInspectChunkLines; }
        public int getMaxReadOnlyPaddingLines() { return maxReadOnlyPaddingLines; }
        public int getMaxVerifyChunkChars() { return maxVerifyChunkChars; }
        public int getMaxReferenceContextChars() { return maxReferenceContextChars; }
        public int getMaxDepSnippetLines() { return maxDepSnippetLines; }
        public int getMaxFeedbackContextChars() { return maxFeedbackContextChars; }
        public int getMaxLandmarksPerChunk() { return maxLandmarksPerChunk; }
    }

    private record FeedbackAnalysis(
            Set<Integer> mentionedSteps,
            Set<Integer> cancelSteps,
            boolean llmDetectedCascade,
            Set<Integer> llmCascadeSteps,
            String llmCascadeReason,
            Map<Integer, String> perStepGuidance,
            String updatedExactNames,
            String updatedContractSummary,
            List<PlanStage.PlannedTask> extraTasks,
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
        final TreeSet<Integer> pendingSteps = new TreeSet<>();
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

    private static final int MAX_PRIOR_MISTAKES_PER_STEP = 5;
    private static final Pattern STEP_FEEDBACK_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?STEP\\s*(\\d+)\\s*[:\\-]\\s*(.+)$"
    );

    private final ActiveBudgets budgets;
    private final ExecuteStep executeStep;
    private final VerifyStep verifyStep;
    private int localSplitDepth = 0;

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

        StageState state = new StageState(input.relevantItemsManifest(), approvedContract);
        for (PlanStage.PlannedTask t : state.activeTasks) {
            state.trackedFiles.add(workspaceDir.resolve(t.file()).toAbsolutePath().normalize());
        }
        diffManager.initDiffTracking(state.trackedFiles);

        System.out.printf("Executing %d chronologically ordered task(s). Each step completes local guards + isolated semantic verification (up to %d verify iteration(s) per step) before advancing.%n",
                state.activeTasks.size(), limits.getMaxVerifyIterations());

        while (true) {
            // =================================================================
            // CHRONOLOGICAL PER-STEP EXECUTION & ISOLATED DUAL VERIFICATION
            // =================================================================
            while (!state.pendingSteps.isEmpty()) {
                int stepNum = state.pendingSteps.first();
                PlanStage.PlannedTask task = state.taskByStep.get(stepNum);
                if (task == null) {
                    state.pendingSteps.remove(stepNum);
                    continue;
                }

                StepLoopStatus status = runSingleStepWithDualVerification(state, task);
                switch (status) {
                    case PASSED -> state.pendingSteps.remove(stepNum);
                    case BACKTRACKED, REQUEUED_CASCADE -> {
                        // pendingSteps has been updated with rolled-back / affected steps in chronological order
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

            // =================================================================
            // ALL STEPS PASSED — FINAL VERIFY PASSED GATE
            // =================================================================
            String bulletSummary = formatFinalBulletSummary(
                    state.contract, state.executedByStep,
                    "All " + state.activeTasks.size() + " step(s) individually passed local & semantic verification.");
            String combinedDiffs = collectCombinedDiffs(state.trackedFiles);

            InteractionController.printDelimiter();
            System.out.println("[STAGE 4: ALL STEPS EXECUTED & VERIFIED]");
            System.out.println("\n=== SUMMARY OF CHANGES MADE ===\n" + bulletSummary);
            System.out.println("\n=== GENERATED GIT-STYLE DIFFS ===\n"
                    + (combinedDiffs.isEmpty() ? "(No diffs generated)" : combinedDiffs));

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

        while (true) {
            stepVerifyAttempt++;
            Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
            String stepGuidance = state.stepUserGuidance.getOrDefault(stepNum, "");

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
            ExecuteStep.ExecutedStepRecord rec = executeTaskWithRecovery(
                    state, task, stepGuidance, failureFeedback, isFixPass, false, null);

            // Check if ExecuteStep explicitly signaled a blocking conflict with an earlier completed step
            if (rec.backtrackRequested() && !rec.backtrackTargetSteps().isEmpty()) {
                StepLoopStatus btOutcome = handleBacktrackRequest(
                        state, task, rec, rec.backtrackTargetSteps(), rec.backtrackReason(), false);
                if (btOutcome == StepLoopStatus.BACKTRACKED) {
                    return StepLoopStatus.BACKTRACKED;
                }
                // User pressed 'n' (do not revert earlier step) — retry this step with user confirmation noted
                isFixPass = true;
                latestStepVerifierFeedback = "User confirmed earlier step(s) " + rec.backtrackTargetSteps()
                        + " are correct as-is. Do NOT request backtracking; adapt Step " + stepNum + " to work with the existing code on disk.";
                stepVerifyAttempt--; // Backtrack denial does not consume a semantic verification attempt
                continue;
            }

            state.executedByStep.put(stepNum, rec);
            state.workingManifest = syncWorkingManifestAfterApply(state.workingManifest, rec);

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
                // User chose 'n' — keep earlier step intact and retry Step `stepNum` with that constraint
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
        String existingGuidance = state.stepUserGuidance.getOrDefault(stepNum, "");
        String mergedStepGuidance = existingGuidance.isBlank()
                ? stepSpecificGuidance
                : existingGuidance + "\n" + stepSpecificGuidance;
        state.stepUserGuidance.put(stepNum, mergedStepGuidance);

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
                    state, task, refinedRec, mergedStepGuidance, "");

            if (verify.passed()) {
                String combinedStepDiff = existingRec.stepDiff().isBlank()
                        ? refinedRec.stepDiff()
                        : (existingRec.stepDiff() + "\n" + refinedRec.stepDiff());
                String combinedSigs = mergeSignatures(existingRec.implementedSignatures(), refinedRec.implementedSignatures());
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
                    mergedStepGuidance = mergedStepGuidance + "\n" + limitDecision.feedback().trim();
                    state.stepUserGuidance.put(stepNum, mergedStepGuidance);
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
        return runWithLocalContextRecovery(
                "Step " + task.stepNumber() + " Execution (" + task.file() + " :: " + task.targetName() + ")",
                () -> executeStep.executeTask(
                        state.contract,
                        task,
                        state.workingManifest,
                        state.trackedFiles,
                        state.executedByStep,
                        state.userLockedSteps,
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

        // User approved revert ('y' or 'c'): undo current step attempt if applied, then selectively roll back earlier + dependent steps
        if (currentRecWasApplied && currentRec != null && currentRec.appliedAction() != null) {
            Path curFile = workspaceDir.resolve(currentTask.file()).toAbsolutePath().normalize();
            diffManager.popLastAppliedRecord(curFile, currentStepNum);
            state.executedByStep.remove(currentStepNum);
            state.workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, state.workingManifest, currentTask.file());
        }

        TreeSet<Integer> toRollback = new TreeSet<>(targetEarlier);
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
                if (decision.type() == InteractionController.BacktrackDecisionType.REVERT_WITH_GUIDANCE
                        && decision.guidance() != null && !decision.guidance().isBlank()) {
                    fixNote += "\nUser Guidance: " + decision.guidance().trim();
                    String prevG = state.stepUserGuidance.getOrDefault(s, "");
                    state.stepUserGuidance.put(s, prevG.isBlank() ? decision.guidance().trim() : prevG + "\n" + decision.guidance().trim());
                }
                state.pendingFixContextByStep.put(s, fixNote);
            }
        }

        Set<Integer> actuallyRolledBack = performSelectiveRelatedRollback(
                toRollback, state.taskByStep, state.executedByStep, state.trackedFiles);
        refreshManifestForSteps(state, actuallyRolledBack);

        state.pendingSteps.addAll(actuallyRolledBack);
        state.pendingSteps.add(currentStepNum);
        System.out.println("  [Backtrack Approved] Rolled back step(s) " + actuallyRolledBack
                + ". Resuming chronological execution from Step " + state.pendingSteps.first() + ".");
        return StepLoopStatus.BACKTRACKED;
    }

    private Set<Integer> filterValidBacktrackTargets(StageState state, int currentStepNum, Set<Integer> rawTargets) {
        TreeSet<Integer> valid = new TreeSet<>();
        if (rawTargets == null) return valid;
        for (int s : rawTargets) {
            if (s > 0 && s < currentStepNum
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

            // Deterministically verify whether modifying/canceling the targeted steps would physically or transitively cascade
            DeterministicCascadeResult detCascade = detectDeterministicCascades(state, analysis, activeLimitStepNum);

            TreeSet<Integer> mentioned = new TreeSet<>(analysis.mentionedSteps());
            mentioned.addAll(analysis.cancelSteps());
            mentioned.addAll(analysis.perStepGuidance().keySet());
            mentioned.retainAll(state.taskByStep.keySet());

            TreeSet<Integer> allCascaded = new TreeSet<>();
            for (int cs : analysis.llmCascadeSteps()) {
                if (state.executedByStep.containsKey(cs) && !mentioned.contains(cs)) {
                    allCascaded.add(cs);
                }
            }
            allCascaded.addAll(detCascade.cascadedSteps());

            // Also treat cross-interference among mentioned steps as a cascade if the LLM or dry-run flagged it
            boolean hasCascade = analysis.llmDetectedCascade()
                    || !allCascaded.isEmpty()
                    || !detCascade.reasons().isEmpty();

            if (!hasCascade) {
                // Non-cascading path: apply per-step guidance directly onto each mentioned step's live diff
                applyContractUpdates(state, analysis.updatedExactNames(), analysis.updatedContractSummary());

                String currentStepDirectGuidance = "";
                TreeSet<Integer> stepsToRefine = new TreeSet<>(analysis.perStepGuidance().keySet());
                stepsToRefine.addAll(analysis.mentionedSteps());
                stepsToRefine.retainAll(state.executedByStep.keySet());

                if (activeLimitStepNum > 0 && stepsToRefine.contains(activeLimitStepNum)) {
                    currentStepDirectGuidance = analysis.perStepGuidance().getOrDefault(activeLimitStepNum, currentGuidance);
                    stepsToRefine.remove(activeLimitStepNum);
                }

                if (!analysis.cancelSteps().isEmpty()) {
                    Set<Integer> safeCancel = new TreeSet<>();
                    for (int c : analysis.cancelSteps()) {
                        if (state.taskByStep.containsKey(c)) safeCancel.add(c);
                    }
                    if (!safeCancel.isEmpty()) {
                        Set<Integer> rolled = performSelectiveRelatedRollback(
                                safeCancel, state.taskByStep, state.executedByStep, state.trackedFiles);
                        refreshManifestForSteps(state, rolled);
                        dropCanceledSteps(state, safeCancel);
                    }
                }

                if (!stepsToRefine.isEmpty()) {
                    System.out.println("  [Feedback Understanding] Guidance is non-cascading. Refining step(s) "
                            + stepsToRefine + " directly on their live diffs without touching other steps.");
                    for (int s : stepsToRefine) {
                        String g = analysis.perStepGuidance().getOrDefault(s, currentGuidance);
                        runIsolatedStepRefinement(state, s, g);
                    }
                }

                if (!analysis.extraTasks().isEmpty()) {
                    addExtraTasksToState(state, analysis.extraTasks());
                    System.out.println("  [Feedback Understanding] Queued " + analysis.extraTasks().size()
                            + " standalone new task(s) for chronological execution & verification.");
                }

                // Fallback when called from Verify Limit Gate and the analyzer matched no other step
                if (activeLimitStepNum > 0 && currentStepDirectGuidance.isBlank()
                        && stepsToRefine.isEmpty() && analysis.extraTasks().isEmpty() && analysis.cancelSteps().isEmpty()) {
                    currentStepDirectGuidance = currentGuidance;
                }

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
                    applyContractUpdates(state, analysis.updatedExactNames(), analysis.updatedContractSummary());

                    TreeSet<Integer> stepsToCancel = new TreeSet<>();
                    for (int c : analysis.cancelSteps()) {
                        if (state.taskByStep.containsKey(c) || state.executedByStep.containsKey(c)) {
                            stepsToCancel.add(c);
                        }
                    }

                    TreeSet<Integer> toRollback = new TreeSet<>();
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
                        String stepFb = analysis.perStepGuidance().getOrDefault(s, "");
                        if (stepFb.isBlank() && mentioned.contains(s)) {
                            stepFb = currentGuidance;
                        }
                        if (!stepFb.isBlank()) {
                            state.explicitlyBlamedSteps.add(s);
                            state.pendingFixContextByStep.put(s, "User Feedback (Cascading Update): " + stepFb);
                            String prevG = state.stepUserGuidance.getOrDefault(s, "");
                            state.stepUserGuidance.put(s, prevG.isBlank() ? stepFb : prevG + "\n" + stepFb);
                        } else if (!analysis.overallSummary().isBlank()) {
                            state.pendingFixContextByStep.put(s, "Re-apply after cascading update: " + analysis.overallSummary());
                        }
                    }

                    String migrationCtx = formatBoundedMigrationDiffs(canceledDiffsForMigration, budgets.getMaxFeedbackContextChars());
                    Set<Integer> actuallyRolledBack = performSelectiveRelatedRollback(
                            toRollback, state.taskByStep, state.executedByStep, state.trackedFiles);
                    refreshManifestForSteps(state, actuallyRolledBack);

                    if (!stepsToCancel.isEmpty()) {
                        dropCanceledSteps(state, stepsToCancel);
                    }

                    List<PlanStage.PlannedTask> addedExtras = addExtraTasksToState(state, analysis.extraTasks());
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

                    System.out.println("  [Cascading Update Queued] Rolled back step(s) " + actuallyRolledBack
                            + ". Re-executing chronologically from Step "
                            + (state.pendingSteps.isEmpty() ? "N/A" : state.pendingSteps.first()) + ".");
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
        for (ExecuteStep.ExecutedStepRecord rec : state.executedByStep.values()) {
            stepLog.append(String.format("%d. [%s] %s (%s, Lines %d-%d): %s | SIGNATURES: %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.summaryBullet(), rec.implementedSignatures()));
        }

        Map<String, String> fileDiffs = collectFileDiffMap(state.trackedFiles);
        List<String> hunkChunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(fileDiffs, budgets.getMaxVerifyChunkChars());
        List<String> workspaceFiles = listWorkspaceCsFiles();

        String sysPrompt = """
            Understand USER FEEDBACK against the currently applied steps and live diffs, and determine TWO things:
            1) Whether the feedback can be applied independently per mentioned step (NO cascades to other steps or between the mentioned steps).
            2) Whether any change in the feedback would CASCADE (e.g., renaming a symbol/field/method, changing a method signature/visibility/return type, moving logic between files/classes, removing something referenced by another step, or changing shared state used by other steps).
            Rules:
            - USER FEEDBACK has highest priority and overrides prior contract details when conflicting.
            - If the user asks for changes to specific steps (e.g. Steps 3, 4, 5) that are self-contained inside each step and do NOT affect any other step's symbols, signatures, contracts, or behavior, set CAUSES_CASCADE: NO and emit clean per-step guidance under PER_STEP_GUIDANCE for each mentioned step.
            - If ANY change affects another step (whether another mentioned step or an untouched step), set CAUSES_CASCADE: YES, list the affected steps under CASCADE_STEPS, and explain clearly under CASCADE_REASON why cascades would happen.
            - Use CANCEL_STEPS only if an existing step's edit should be dropped/moved to another file.
            - Use EXTRA_TASKS only if brand-new work or moved work in another file/symbol is needed.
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
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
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
        basePrompt.append("=== CURRENTLY APPLIED STEPS ON DISK (NUMBERED) ===\n")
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

        TreeSet<Integer> cascaded = new TreeSet<>();
        List<String> reasons = new ArrayList<>();

        TreeSet<Integer> targeted = new TreeSet<>(analysis.mentionedSteps());
        targeted.addAll(analysis.perStepGuidance().keySet());
        targeted.retainAll(state.executedByStep.keySet());

        // 1. Canceling a step cascades to any step that depends on it or breaks during selective rollback preview
        if (!analysis.cancelSteps().isEmpty()) {
            TreeSet<Integer> validCancels = new TreeSet<>();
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
                TreeSet<Integer> depProbe = new TreeSet<>(validCancels);
                int anchor = depProbe.first();
                expandTransitiveRelatedSubsequentSteps(anchor, depProbe, state.taskByStep, state.executedByStep);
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
            TreeSet<Integer> fileCascades = new TreeSet<>();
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

        // 3. If LLM flagged a cascade, expand transitive downstream dependencies for those steps
        if (analysis.llmDetectedCascade() || !analysis.llmCascadeSteps().isEmpty()) {
            TreeSet<Integer> seed = new TreeSet<>(targeted);
            seed.addAll(analysis.llmCascadeSteps());
            seed.retainAll(state.executedByStep.keySet());
            if (!seed.isEmpty()) {
                TreeSet<Integer> expanded = new TreeSet<>(seed);
                expandTransitiveRelatedSubsequentSteps(expanded.first(), expanded, state.taskByStep, state.executedByStep);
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
        Set<Integer> mentioned = parseIntSet(extractField(normalized, "MENTIONED_STEPS:"));
        Set<Integer> cancels = parseIntSet(extractField(normalized, "CANCEL_STEPS:"));
        String cascadeFlag = extractField(normalized, "CAUSES_CASCADE:").toUpperCase(Locale.ROOT);
        boolean llmCascade = cascadeFlag.startsWith("YES") || cascadeFlag.contains("TRUE");
        Set<Integer> cascadeSteps = parseIntSet(extractField(normalized, "CASCADE_STEPS:"));
        String cascadeReason = extractSectionBounded(normalized, "CASCADE_REASON:",
                List.of("UPDATED_EXACT_NAMES:", "UPDATED_CONTRACT_SUMMARY:", "OVERALL_SUMMARY:", "PER_STEP_GUIDANCE:", "EXTRA_TASKS:"));
        String updatedNames = extractField(normalized, "UPDATED_EXACT_NAMES:");
        String updatedSummary = extractSectionBounded(normalized, "UPDATED_CONTRACT_SUMMARY:",
                List.of("OVERALL_SUMMARY:", "PER_STEP_GUIDANCE:", "EXTRA_TASKS:"));
        String overallSummary = extractSectionBounded(normalized, "OVERALL_SUMMARY:",
                List.of("PER_STEP_GUIDANCE:", "EXTRA_TASKS:"));
        String perStepBlock = extractSectionBounded(normalized, "PER_STEP_GUIDANCE:",
                List.of("EXTRA_TASKS:"));
        String extraBlock = extractBlockAfter(normalized, "EXTRA_TASKS:");

        Map<Integer, String> perStepGuidance = parseStepFeedbackBlock(perStepBlock);
        List<PlanStage.PlannedTask> extraTasks = PlanStage.parsePlannedTasks(extraBlock, nextStepNumber);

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

    private void applyContractUpdates(StageState state, String updatedExactNames, String updatedContractSummary) {
        String nextExactNames = (updatedExactNames != null && !updatedExactNames.isBlank()
                && !updatedExactNames.equalsIgnoreCase("NONE"))
                ? PlanStage.mergeExactNames(state.contract.exactNames(), updatedExactNames)
                : state.contract.exactNames();
        String nextSummary = (updatedContractSummary != null && !updatedContractSummary.isBlank()
                && !updatedContractSummary.equalsIgnoreCase("NONE"))
                ? updatedContractSummary.trim()
                : state.contract.summary();
        state.contract = new PlanStage.SharedContract(nextExactNames, nextSummary, state.activeTasks);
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

    private List<PlanStage.PlannedTask> addExtraTasksToState(StageState state, List<PlanStage.PlannedTask> extras) {
        List<PlanStage.PlannedTask> added = new ArrayList<>();
        if (extras == null || extras.isEmpty()) return added;
        for (PlanStage.PlannedTask et : extras) {
            int assignedStep = Math.max(state.nextStepNumber, et.stepNumber());
            state.nextStepNumber = assignedStep + 1;
            PlanStage.PlannedTask normalized = new PlanStage.PlannedTask(
                    assignedStep, et.suggestedAction(), et.file(), et.targetType(),
                    et.targetName(), et.anchor(), et.dependencies(), et.goal());
            state.activeTasks.add(normalized);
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
        TreeSet<Integer> probe = new TreeSet<>(targetEarlier);
        if (probe.isEmpty()) return Collections.emptySet();

        // 1. Transitive symbol/dependency expansion
        expandTransitiveRelatedSubsequentSteps(probe.first(), probe, state.taskByStep, state.executedByStep);

        // 2. Dry-run same-file rollback cascade preview (0 LLM calls, no disk writes)
        probe.addAll(previewSelectiveRollbackCascades(state, probe));

        TreeSet<Integer> dependents = new TreeSet<>();
        for (int s : probe) {
            if (!targetEarlier.contains(s) && s != currentStepNum && state.executedByStep.containsKey(s)) {
                dependents.add(s);
            }
        }
        return dependents;
    }

    private Set<Integer> previewSelectiveRollbackCascades(StageState state, Set<Integer> initialSteps) {
        TreeSet<Integer> allRemoved = new TreeSet<>(initialSteps);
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
            int anchorStep,
            TreeSet<Integer> toRevert,
            Map<Integer, PlanStage.PlannedTask> taskByStep,
            Map<Integer, ExecuteStep.ExecutedStepRecord> executedByStep) {

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int stepNum : new ArrayList<>(executedByStep.keySet())) {
                if (stepNum <= anchorStep || toRevert.contains(stepNum)) {
                    continue;
                }
                PlanStage.PlannedTask candidateTask = taskByStep.get(stepNum);
                ExecuteStep.ExecutedStepRecord candidateRec = executedByStep.get(stepNum);
                if (candidateTask == null || candidateRec == null) continue;

                for (int revertedStep : new ArrayList<>(toRevert)) {
                    if (revertedStep >= stepNum) continue;
                    PlanStage.PlannedTask prevTask = taskByStep.get(revertedStep);
                    ExecuteStep.ExecutedStepRecord prevRec = executedByStep.get(revertedStep);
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
        ExecuteStep.addIdentifierCandidate(earlierSymbols, earlierTask.targetName());
        if (earlierRec != null && earlierRec.implementedSignatures() != null
                && !earlierRec.implementedSignatures().equalsIgnoreCase("NONE")) {
            for (String token : earlierRec.implementedSignatures().split(",")) {
                ExecuteStep.addIdentifierCandidate(earlierSymbols, token);
            }
        }

        for (String dep : laterTask.dependencies()) {
            String depLower = dep.toLowerCase(Locale.ROOT);
            if (depLower.contains(earlierTask.file().toLowerCase(Locale.ROOT))
                    && depLower.contains(earlierTask.targetName().toLowerCase(Locale.ROOT))) {
                return true;
            }
            for (String sym : earlierSymbols) {
                if (ExecuteStep.containsWholeIdentifier(dep, sym)) {
                    return true;
                }
            }
        }

        String laterText = laterTask.goal() + "\n"
                + (laterTask.anchor() == null ? "" : laterTask.anchor() + "\n")
                + (laterRec == null ? "" : laterRec.stepDiff());
        for (String sym : earlierSymbols) {
            if (sym.length() >= 3 && ExecuteStep.containsWholeIdentifier(laterText, sym)) {
                return true;
            }
        }

        return false;
    }

    private Set<Integer> performSelectiveRelatedRollback(
            Set<Integer> initialStepsToRevert,
            Map<Integer, PlanStage.PlannedTask> taskByStep,
            Map<Integer, ExecuteStep.ExecutedStepRecord> executedByStep,
            Set<Path> trackedFiles) throws IOException {

        TreeSet<Integer> allRolledBack = new TreeSet<>();
        if (initialStepsToRevert == null || initialStepsToRevert.isEmpty()) {
            return allRolledBack;
        }

        TreeSet<Integer> pendingToRevert = new TreeSet<>(initialStepsToRevert);

        while (!pendingToRevert.isEmpty()) {
            Map<Path, Set<Integer>> byFile = new LinkedHashMap<>();
            for (int stepNum : pendingToRevert) {
                PlanStage.PlannedTask t = taskByStep.get(stepNum);
                if (t == null) continue;
                Path csFile = workspaceDir.resolve(t.file()).toAbsolutePath().normalize();
                trackedFiles.add(csFile);
                byFile.computeIfAbsent(csFile, k -> new LinkedHashSet<>()).add(stepNum);
            }

            TreeSet<Integer> newlyCascaded = new TreeSet<>();
            for (var entry : byFile.entrySet()) {
                Path csFile = entry.getKey();
                Set<Integer> requestedForFile = entry.getValue();

                DiffAndPatchManager.SelectiveRollbackResult res =
                        diffManager.rollbackFileRemovingSteps(csFile, requestedForFile);

                for (var keptEntry : res.keptStepSpans().entrySet()) {
                    ExecuteStep.ExecutedStepRecord existing = executedByStep.get(keptEntry.getKey());
                    if (existing != null) {
                        DiffAndPatchManager.LiveLineSpan span = keptEntry.getValue();
                        executedByStep.put(existing.stepNumber(), new ExecuteStep.ExecutedStepRecord(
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

            for (int req : pendingToRevert) {
                allRolledBack.add(req);
            }

            for (int removed : allRolledBack) {
                executedByStep.remove(removed);
            }

            TreeSet<Integer> nextWave = new TreeSet<>();
            if (!newlyCascaded.isEmpty()) {
                TreeSet<Integer> probe = new TreeSet<>(allRolledBack);
                int anchor = probe.first();
                expandTransitiveRelatedSubsequentSteps(anchor, probe, taskByStep, executedByStep);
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
            String out = llamaClient.chatCompletionNoThink(
                    chunkSysPrompt, chunkPrompt, Math.min(1024, limits.getMaxTokens()));
            String trimmed = out.trim();
            if (!trimmed.isBlank() && !trimmed.equalsIgnoreCase("NO_IMPACT")) {
                combined.append("--- Chunk ").append(i + 1).append(" ---\n").append(trimmed).append("\n\n");
            }
        }
        return combined.isEmpty() ? "(No specific hunks flagged across chunks)" : combined.toString().trim();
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
        String sliced = block.substring(0, cut).trim();
        return sliced.equalsIgnoreCase("NONE") ? "" : sliced;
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

    private Set<Integer> parseIntSet(String raw) {
        Set<Integer> result = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("NONE")) return result;
        Matcher m = Pattern.compile("(\\d+)").matcher(raw);
        while (m.find()) {
            try {
                int val = Integer.parseInt(m.group(1));
                if (val > 0) result.add(val);
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private String mergeSignatures(String existing, String added) {
        Set<String> set = new LinkedHashSet<>();
        for (String block : List.of(existing == null ? "" : existing, added == null ? "" : added)) {
            if (block.isBlank() || block.equalsIgnoreCase("NONE")) continue;
            for (String token : block.split(",")) {
                String t = token.trim();
                if (!t.isEmpty() && !t.equalsIgnoreCase("NONE")) set.add(t);
            }
        }
        return set.isEmpty() ? "NONE" : String.join(", ", set);
    }

    private void recordPriorMistake(Map<Integer, List<String>> priorMistakesByStep, int stepNumber, String mistakeNote) {
        if (mistakeNote == null || mistakeNote.isBlank()) return;
        String compact = mistakeNote.replaceAll("\\s+", " ").trim();
        if (compact.length() > 350) {
            compact = compact.substring(0, 350) + "...";
        }
        List<String> history = priorMistakesByStep.computeIfAbsent(stepNumber, k -> new ArrayList<>());
        if (!history.contains(compact)) {
            history.add(compact);
            while (history.size() > MAX_PRIOR_MISTAKES_PER_STEP) {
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
        for (ExecuteStep.ExecutedStepRecord rec : executedByStep.values()) {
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
}