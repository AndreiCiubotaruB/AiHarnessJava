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

    private record ExecutedStepRecord(
            int stepNumber,
            String file,
            String targetName,
            String actionLabel,
            DiffAndPatchManager.ActionType appliedAction,
            int startLine,
            int endLine,
            int appliedAnchorLine,
            int appliedDelta,
            String summaryBullet,
            String implementedSignatures,
            String stepDiff,
            String generatedCode,
            boolean stalledOnRepeatedPatch) {}

    private record StepFailureFeedback(
            boolean explicitlyBlamed,
            String latestVerifierFeedback,
            String previousFaultyDiff,
            String previousBlamedPatchKey,
            List<String> priorMistakesHistory,
            String movedFromCanceledContext) {}

    private record HolisticVerifyResult(
            boolean passed,
            Set<Integer> cancelSteps,
            int earliestFailedStep,
            Set<Integer> relatedSubsequentSteps,
            Map<Integer, String> perStepFeedback,
            String updatedExactNames,
            String updatedContractSummary,
            List<PlanStage.PlannedTask> extraTasks,
            String fixSummary,
            String summary) {}

    private record RecoveryPlan(
            Set<Integer> cancelSteps,
            int earliestFailedStep,
            Set<Integer> relatedSubsequentSteps,
            Map<Integer, String> perStepFeedback,
            String updatedExactNames,
            String updatedContractSummary,
            List<PlanStage.PlannedTask> extraTasks,
            String fixSummary) {}

    private record ExtractedCodeResult(String code, String emptyCause) {}

    private static final int MAX_PRIOR_MISTAKES_PER_STEP = 5;
    private static final int CHUNK_SEARCH_MAX_TOKENS = 384;
    private static final Pattern LEAKED_LINE_NUM_PATTERN = Pattern.compile("^[ \\t]*(\\d+):([ \\t]?)(.*)$");
    private static final Pattern STEP_FEEDBACK_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?STEP\\s*(\\d+)\\s*[:\\-]\\s*(.+)$"
    );
    private static final Pattern LINE_RANGE_SCAN_PATTERN = Pattern.compile(
            "(?i)(?:LINES?\\s*[:\\-]?\\s*)?(\\d+)(?:\\s*-\\s*(\\d+))?"
    );
    private static final Set<String> IGNORED_GOAL_TOKENS = Set.of(
            "this", "that", "with", "from", "into", "after", "before", "where", "when", "then",
            "void", "public", "private", "protected", "internal", "static", "class", "struct",
            "string", "bool", "true", "false", "null", "return", "using", "system", "windows",
            "forms", "control", "controls", "method", "function", "field", "variable", "section",
            "add", "new", "set", "get", "update", "modify", "insert", "create", "remove", "delete",
            "copy", "clone", "clones", "cloned", "original", "originals", "logic", "code", "lines",
            "line", "file", "ensure", "exact", "names", "properties", "property", "values"
    );

    private int activeMaxInspectChunkLines;
    private int activeMaxReadOnlyPaddingLines;
    private int activeMaxReferenceContextChars;
    private int activeMaxDepSnippetLines;
    private int activeMaxFeedbackContextChars;
    private int activeMaxLandmarksPerChunk;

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
        this.activeMaxInspectChunkLines = limits.getMaxInspectChunkLines();
        this.activeMaxReadOnlyPaddingLines = limits.getMaxExecuteReadOnlyPaddingLines();
        this.activeMaxReferenceContextChars = limits.getMaxReferenceContextChars();
        this.activeMaxDepSnippetLines = limits.getMaxDepSnippetLines();
        this.activeMaxFeedbackContextChars = limits.getMaxFeedbackContextChars();
        this.activeMaxLandmarksPerChunk = limits.getMaxLandmarksPerChunk();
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
        System.out.println("\n--- STAGE 4: EXECUTE & VERIFY ---");

        String fullUnderstanding = input.ledger().getApprovedUnderstanding();
        String workingManifest = input.relevantItemsManifest() == null ? "" : input.relevantItemsManifest();
        PlanStage.SharedContract contract = input.approvedContract();

        if (contract == null || contract.tasks().isEmpty()) {
            throw new IllegalStateException("Stage 4 received no executable tasks from Stage 3 (Plan).");
        }

        List<PlanStage.PlannedTask> activeTasks = new ArrayList<>(contract.tasks());
        Map<Integer, PlanStage.PlannedTask> taskByStep = new TreeMap<>();
        for (PlanStage.PlannedTask t : activeTasks) {
            taskByStep.put(t.stepNumber(), t);
        }

        Set<Path> trackedFiles = new LinkedHashSet<>();
        for (PlanStage.PlannedTask t : activeTasks) {
            trackedFiles.add(workspaceDir.resolve(t.file()).toAbsolutePath().normalize());
        }
        diffManager.initDiffTracking(trackedFiles);

        Map<Integer, ExecutedStepRecord> executedByStep = new TreeMap<>();
        Map<Integer, List<String>> priorMistakesByStep = new HashMap<>();
        int nextStepNumber = taskByStep.keySet().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;

        // =====================================================================
        // PHASE 1: INITIAL EXECUTION (NO-THINK ON ATTEMPT 1, THINK ON RETRY)
        // =====================================================================
        System.out.printf("[Phase 1] Executing %d approved task(s) from Stage 3 (initial attempt = no-think, retries = think)...%n",
                activeTasks.size());
        for (PlanStage.PlannedTask task : activeTasks) {
            ExecutedStepRecord rec = executeTask(
                    contract, task, workingManifest, trackedFiles, executedByStep,
                    "", null, false);
            executedByStep.put(task.stepNumber(), rec);
            workingManifest = syncWorkingManifestAfterApply(workingManifest, rec);
        }

        // =====================================================================
        // PHASE 2: HOLISTIC VERIFICATION, RELATED-CHANGE ROLLBACK & RE-EXECUTION
        // =====================================================================
        int maxVerifyAttempts = limits.getMaxVerifyIterations();
        int verifyAttempt = 0;

        String latestUserFeedback = "";
        List<String> verifyStateHistory = new ArrayList<>();
        Map<String, Integer> firstSeenVerifyStateIdx = new HashMap<>();
        int consecutiveCycleHits = 0;
        String antiCycleNote = "";

        while (true) {
            verifyAttempt++;
            System.out.printf("%n[Phase 2] Running semantic verification (think, attempt %d/%d)...%n",
                    verifyAttempt, maxVerifyAttempts);

            HolisticVerifyResult verify = verifyHolistically(
                    fullUnderstanding, contract, workingManifest, trackedFiles, executedByStep,
                    latestUserFeedback, antiCycleNote, nextStepNumber);
            antiCycleNote = "";

            String currentTurnFeedback = "";
            boolean drivenByUserFeedback = false;
            RecoveryPlan recoveryPlan = null;

            if (verify.passed()) {
                String bulletSummary = formatFinalBulletSummary(contract, executedByStep, verify.summary());
                String combinedDiffs = collectCombinedDiffs(trackedFiles);

                InteractionController.printDelimiter();
                System.out.println("[STAGE 4: EXECUTE & VERIFY PASSED]");
                System.out.println("\n=== SUMMARY OF CHANGES MADE ===\n" + bulletSummary);
                System.out.println("\n=== GENERATED GIT-STYLE DIFFS ===\n"
                        + (combinedDiffs.isEmpty() ? "(No diffs generated)" : combinedDiffs));

                InteractionController.VerifyFinalDecision finalDecision = interaction.awaitVerifyFinalGate();
                switch (finalDecision.type()) {
                    case YES -> {
                        return new Outcome(true, trackedFiles, bulletSummary, combinedDiffs);
                    }
                    case NO -> {
                        diffManager.rollback(trackedFiles);
                        activeTrackedFiles.clear();
                        interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                        return new Outcome(false, trackedFiles, bulletSummary, combinedDiffs);
                    }
                    case FEEDBACK -> {
                        currentTurnFeedback = finalDecision.feedback().trim();
                        latestUserFeedback = latestUserFeedback.isBlank()
                                ? currentTurnFeedback
                                : latestUserFeedback + "\n" + currentTurnFeedback;
                        verifyStateHistory.clear();
                        firstSeenVerifyStateIdx.clear();
                        consecutiveCycleHits = 0;
                        drivenByUserFeedback = true;
                        // Stage-local only: do NOT modify limits or limits.txt
                        if (verifyAttempt >= maxVerifyAttempts) {
                            maxVerifyAttempts = verifyAttempt + 1;
                        }
                    }
                }
            } else {
                String currentDiffs = collectCombinedDiffs(trackedFiles);
                String diffFingerprint = normalizeDiffForFingerprint(currentDiffs);
                String curFailureSig = buildFailureSignature(verify);
                String combinedStateKey = diffFingerprint + "\n::FAIL::\n" + curFailureSig;

                // Cycle-only detection: distinct sequential errors (err1 -> err2 -> err3) NEVER break early.
                Integer prevCycleIdx = firstSeenVerifyStateIdx.get(combinedStateKey);
                boolean cycleDetected = (prevCycleIdx != null);
                if (cycleDetected) {
                    consecutiveCycleHits++;
                    int cycleLen = verifyStateHistory.size() - prevCycleIdx;
                    System.out.printf("[Notice] Repeating error cycle detected (matches verify attempt %d, cycle length %d, repeat #%d).%n",
                            prevCycleIdx + 1, cycleLen, consecutiveCycleHits);
                    antiCycleNote = String.format(
                            "ERROR CYCLE DETECTED (returned to exact diff+failure state from attempt %d, cycle length %d). "
                                    + "Only fail if a genuine concrete defect remains; if so, emit a DIFFERENT fix strategy "
                                    + "(CANCEL_STEPS, a different EARLIEST_FAILED_STEP, or explicit EXTRA_TASKS).",
                            prevCycleIdx + 1, cycleLen);
                } else {
                    firstSeenVerifyStateIdx.put(combinedStateKey, verifyStateHistory.size());
                    consecutiveCycleHits = 0;
                }
                verifyStateHistory.add(combinedStateKey);

                InteractionController.printDelimiter();
                System.out.printf("[STAGE 4: VERIFY FAILED (Attempt %d/%d)]%n", verifyAttempt, maxVerifyAttempts);
                if (!verify.fixSummary().isBlank()) {
                    System.out.println("Verifier Findings:\n" + verify.fixSummary());
                }
                if (!verify.cancelSteps().isEmpty()) {
                    System.out.println("Steps to Cancel & Roll Back: " + verify.cancelSteps());
                }
                if (verify.earliestFailedStep() > 0) {
                    System.out.println("Earliest Problem Step: Step " + verify.earliestFailedStep());
                }
                if (!verify.relatedSubsequentSteps().isEmpty()) {
                    System.out.println("Related Subsequent Steps Flagged: " + verify.relatedSubsequentSteps());
                }
                if (!verify.extraTasks().isEmpty()) {
                    System.out.println("Additional / Replacement Tasks Identified:");
                    for (PlanStage.PlannedTask et : verify.extraTasks()) {
                        String anchorInfo = (et.anchor() == null || et.anchor().isBlank()) ? "" : " [ANCHOR: " + et.anchor() + "]";
                        System.out.printf("  - [%s] %s :: %s%s — %s%n",
                                et.suggestedAction(), et.file(), et.targetName(), anchorInfo, et.goal());
                    }
                }

                boolean confirmedRepeatingCycle = consecutiveCycleHits >= 2;
                if (verifyAttempt >= maxVerifyAttempts || confirmedRepeatingCycle) {
                    if (confirmedRepeatingCycle && verifyAttempt < maxVerifyAttempts) {
                        System.out.println("\n[Notice] Stopping automatic retry early because the exact same error cycle repeated without progress.");
                    }
                    System.out.println("\n=== CURRENT GENERATED DIFFS (FOR YOUR REVIEW) ===\n"
                            + (currentDiffs.isEmpty() ? "(No diffs generated)" : currentDiffs));

                    InteractionController.VerifyLimitDecision limitDecision = interaction.awaitVerifyLimitGate(verifyAttempt);
                    switch (limitDecision.type()) {
                        case REVERT -> {
                            diffManager.rollback(trackedFiles);
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                            return new Outcome(false, trackedFiles, "", "");
                        }
                        case KEEP_AND_EXIT -> {
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("Exiting without reverting changes.");
                            return new Outcome(false, trackedFiles,
                                    formatFinalBulletSummary(contract, executedByStep, verify.summary()),
                                    currentDiffs);
                        }
                        case CONTINUE -> {
                            // Stage-local only: do NOT modify limits or limits.txt
                            maxVerifyAttempts = Math.max(maxVerifyAttempts, verifyAttempt) + limitDecision.extraIterations();
                            verifyStateHistory.clear();
                            firstSeenVerifyStateIdx.clear();
                            consecutiveCycleHits = 0;
                            currentTurnFeedback = limitDecision.feedback() == null ? "" : limitDecision.feedback().trim();
                            if (!currentTurnFeedback.isBlank()) {
                                latestUserFeedback = latestUserFeedback.isBlank()
                                        ? currentTurnFeedback
                                        : latestUserFeedback + "\n" + currentTurnFeedback;
                                drivenByUserFeedback = true;
                            }
                        }
                    }
                }

                if (!drivenByUserFeedback) {
                    recoveryPlan = new RecoveryPlan(
                            verify.cancelSteps(),
                            verify.earliestFailedStep(),
                            verify.relatedSubsequentSteps(),
                            verify.perStepFeedback(),
                            verify.updatedExactNames(),
                            verify.updatedContractSummary(),
                            verify.extraTasks(),
                            verify.fixSummary());
                }
            }

            if (drivenByUserFeedback) {
                System.out.println("  [Phase 2 Feedback Planner] Planning incremental changes from current live diffs & latest user guidance (think)...");
                recoveryPlan = planRecoveryForUserFeedback(
                        contract, workingManifest, trackedFiles, executedByStep,
                        latestUserFeedback, currentTurnFeedback, verify.passed() ? "" : verify.fixSummary(), nextStepNumber);
            }

            if (recoveryPlan == null) {
                continue;
            }

            String nextExactNames = (!recoveryPlan.updatedExactNames().isBlank()
                    && !recoveryPlan.updatedExactNames().equalsIgnoreCase("NONE"))
                    ? PlanStage.mergeExactNames(contract.exactNames(), recoveryPlan.updatedExactNames())
                    : contract.exactNames();
            String nextContractSummary = (!recoveryPlan.updatedContractSummary().isBlank()
                    && !recoveryPlan.updatedContractSummary().equalsIgnoreCase("NONE"))
                    ? recoveryPlan.updatedContractSummary().trim()
                    : contract.summary();
            contract = new PlanStage.SharedContract(nextExactNames, nextContractSummary, activeTasks);

            String diffBeforeRecovery = normalizeDiffForFingerprint(collectCombinedDiffs(trackedFiles));

            // =================================================================
            // SELECTIVE ROLLBACK OF CANCELED + FAILING + RELATED SUBSEQUENT STEPS
            // (0 LLM CALLS, NO WHOLE-FILE REVERTS, PRIOR PASSING STEPS UNTOUCHED)
            // =================================================================
            Set<Integer> stepsToCancel = new TreeSet<>();
            for (int c : recoveryPlan.cancelSteps()) {
                if (taskByStep.containsKey(c) || executedByStep.containsKey(c)) {
                    stepsToCancel.add(c);
                }
            }

            Set<Integer> stepsToRollback = computeStepsToRollbackAndRedo(
                    recoveryPlan, stepsToCancel, taskByStep, executedByStep);

            Map<Integer, String> previousFaultyDiffs = new HashMap<>();
            Map<Integer, String> previousBlamedPatchKeys = new HashMap<>();
            Map<String, String> canceledDiffsForMigration = new LinkedHashMap<>();

            for (int stepNum : stepsToRollback) {
                ExecutedStepRecord oldRec = executedByStep.get(stepNum);
                if (oldRec == null) continue;
                if (!oldRec.stepDiff().isBlank()) {
                    previousFaultyDiffs.put(stepNum,
                            boundDiffOnHunkBoundary(oldRec.file(), oldRec.stepDiff(), activeMaxFeedbackContextChars));
                }
                boolean explicitlyBlamed = (stepNum == recoveryPlan.earliestFailedStep())
                        || recoveryPlan.perStepFeedback().containsKey(stepNum);
                if (explicitlyBlamed && oldRec.appliedAction() != null && oldRec.generatedCode() != null) {
                    previousBlamedPatchKeys.put(stepNum,
                            buildPatchKey(oldRec.appliedAction(), oldRec.startLine(), oldRec.endLine(), oldRec.generatedCode()));
                }
                if (stepsToCancel.contains(stepNum) && !oldRec.stepDiff().isBlank()) {
                    String key = String.format("Canceled Step %d (%s :: %s)",
                            oldRec.stepNumber(), oldRec.file(), oldRec.targetName());
                    canceledDiffsForMigration.put(key, oldRec.stepDiff());
                }
            }
            String movedFromCanceledContext = formatBoundedMigrationDiffs(
                    canceledDiffsForMigration, activeMaxFeedbackContextChars);

            Set<Integer> actuallyRolledBackSteps = performSelectiveRelatedRollback(
                    stepsToRollback, taskByStep, executedByStep, trackedFiles);

            Set<String> affectedFileNames = new LinkedHashSet<>();
            for (int stepNum : actuallyRolledBackSteps) {
                PlanStage.PlannedTask t = taskByStep.get(stepNum);
                if (t != null) {
                    affectedFileNames.add(t.file());
                }
            }
            for (String fileName : affectedFileNames) {
                workingManifest = DiffAndPatchManager.refreshManifestLinesLive(workspaceDir, workingManifest, fileName);
            }

            if (!stepsToCancel.isEmpty()) {
                System.out.println("  [Canceled Steps Dropped] Removing step(s) " + stepsToCancel
                        + " from active plan (reverted on disk, will not be re-executed).");
                activeTasks.removeIf(t -> stepsToCancel.contains(t.stepNumber()));
                for (int c : stepsToCancel) {
                    taskByStep.remove(c);
                    executedByStep.remove(c);
                    priorMistakesByStep.remove(c);
                }
            }

            List<PlanStage.PlannedTask> newlyAddedTasks = new ArrayList<>();
            if (!recoveryPlan.extraTasks().isEmpty()) {
                for (PlanStage.PlannedTask et : recoveryPlan.extraTasks()) {
                    int assignedStep = Math.max(nextStepNumber, et.stepNumber());
                    nextStepNumber = assignedStep + 1;
                    PlanStage.PlannedTask normalizedExtra = new PlanStage.PlannedTask(
                            assignedStep, et.suggestedAction(), et.file(), et.targetType(),
                            et.targetName(), et.anchor(), et.dependencies(), et.goal());
                    activeTasks.add(normalizedExtra);
                    taskByStep.put(assignedStep, normalizedExtra);
                    newlyAddedTasks.add(normalizedExtra);
                }
            }
            contract = new PlanStage.SharedContract(contract.exactNames(), contract.summary(), activeTasks);

            int minCanceled = stepsToCancel.isEmpty()
                    ? Integer.MAX_VALUE
                    : stepsToCancel.stream().mapToInt(Integer::intValue).min().orElse(Integer.MAX_VALUE);

            List<PlanStage.PlannedTask> tasksBeforeReplacements = new ArrayList<>();
            List<PlanStage.PlannedTask> tasksAfterReplacements = new ArrayList<>();
            for (int stepNum : actuallyRolledBackSteps) {
                if (stepsToCancel.contains(stepNum)) continue;
                PlanStage.PlannedTask t = taskByStep.get(stepNum);
                if (t == null) continue;
                if (stepNum < minCanceled) {
                    tasksBeforeReplacements.add(t);
                } else {
                    tasksAfterReplacements.add(t);
                }
            }

            List<PlanStage.PlannedTask> tasksToExecute = new ArrayList<>();
            tasksToExecute.addAll(tasksBeforeReplacements);
            tasksToExecute.addAll(newlyAddedTasks);
            tasksToExecute.addAll(tasksAfterReplacements);

            if (tasksToExecute.isEmpty() && stepsToCancel.isEmpty()) {
                System.out.println("  [Notice] No actionable recovery steps were identified for this iteration.");
                antiCycleNote = "THE PREVIOUS VERIFICATION FAILURE PRODUCED ZERO ACTIONABLE RECOVERY STEPS. "
                        + "Only return VERDICT: FAILED if you can name an exact EARLIEST_FAILED_STEP, CANCEL_STEPS, or EXTRA_TASKS.";
                continue;
            }

            boolean anyStepStalled = false;
            if (!tasksToExecute.isEmpty()) {
                System.out.printf("  [Phase 2 -> Phase 1 Fix Pass] Executing %d step(s) in chronological order (mode=think)...%n",
                        tasksToExecute.size());

                Set<Integer> newlyAddedStepNums = new HashSet<>();
                for (PlanStage.PlannedTask nt : newlyAddedTasks) {
                    newlyAddedStepNums.add(nt.stepNumber());
                }

                for (PlanStage.PlannedTask task : tasksToExecute) {
                    boolean isNewTask = newlyAddedStepNums.contains(task.stepNumber());
                    boolean isBlamed = !isNewTask && previousBlamedPatchKeys.containsKey(task.stepNumber());
                    String stepSpecificNote = resolveStepFeedbackMessage(task.stepNumber(), recoveryPlan);
                    List<String> priorHistory = priorMistakesByStep.getOrDefault(task.stepNumber(), Collections.emptyList());
                    String prevFaultyDiff = isNewTask ? "" : previousFaultyDiffs.getOrDefault(task.stepNumber(), "");
                    String prevBlamedKey = isBlamed ? previousBlamedPatchKeys.getOrDefault(task.stepNumber(), "") : "";
                    String movedCtx = isNewTask ? movedFromCanceledContext : "";

                    StepFailureFeedback failureFeedback = new StepFailureFeedback(
                            isBlamed,
                            stepSpecificNote,
                            prevFaultyDiff,
                            prevBlamedKey,
                            List.copyOf(priorHistory),
                            movedCtx);

                    String anchorInfo = (task.anchor() == null || task.anchor().isBlank()) ? "" : " [ANCHOR: " + task.anchor() + "]";
                    System.out.printf("  [%s Step %d] [%s] %s :: %s%s — %s%n",
                            isNewTask ? "New Task" : "Fix",
                            task.stepNumber(), task.suggestedAction(), task.file(), task.targetName(), anchorInfo, task.goal());

                    ExecutedStepRecord rec = executeTask(
                            contract, task, workingManifest, trackedFiles, executedByStep,
                            latestUserFeedback, failureFeedback, true);
                    executedByStep.put(task.stepNumber(), rec);
                    workingManifest = syncWorkingManifestAfterApply(workingManifest, rec);
                    if (rec.stalledOnRepeatedPatch()) {
                        anyStepStalled = true;
                    }

                    if (!stepSpecificNote.isBlank()) {
                        recordPriorMistake(priorMistakesByStep, task.stepNumber(), stepSpecificNote);
                    }
                }
            }

            String diffAfterRecovery = normalizeDiffForFingerprint(collectCombinedDiffs(trackedFiles));
            if (anyStepStalled || diffAfterRecovery.equals(diffBeforeRecovery)) {
                System.out.println("  [Notice] Recovery pass produced zero net change in workspace diffs.");
                antiCycleNote = "THE PREVIOUS RECOVERY PASS PRODUCED ZERO NET CHANGE IN WORKSPACE DIFFS. "
                        + "Do NOT repeat the same failure unless a concrete defect genuinely remains; if it does, emit a DIFFERENT fix (CANCEL_STEPS, a different EARLIEST_FAILED_STEP, or explicit EXTRA_TASKS).";
            }
        }
    }

    private String syncWorkingManifestAfterApply(String workingManifest, ExecutedStepRecord rec) {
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

    // =========================================================================
    // RELATED-CHANGE DETECTION & SELECTIVE ROLLBACK (0 LLM CALLS)
    // =========================================================================

    private Set<Integer> computeStepsToRollbackAndRedo(
            RecoveryPlan plan,
            Set<Integer> stepsToCancel,
            Map<Integer, PlanStage.PlannedTask> taskByStep,
            Map<Integer, ExecutedStepRecord> executedByStep) {

        TreeSet<Integer> toRevert = new TreeSet<>();

        for (int c : stepsToCancel) {
            if (executedByStep.containsKey(c)) {
                toRevert.add(c);
            }
        }

        int earliest = plan.earliestFailedStep();
        if (earliest > 0 && executedByStep.containsKey(earliest)) {
            toRevert.add(earliest);
        }

        for (int s : plan.relatedSubsequentSteps()) {
            if (executedByStep.containsKey(s) && (toRevert.isEmpty() || s >= toRevert.first())) {
                toRevert.add(s);
            }
        }

        if (toRevert.isEmpty() && !plan.perStepFeedback().isEmpty()) {
            for (int s : plan.perStepFeedback().keySet()) {
                if (executedByStep.containsKey(s)) {
                    toRevert.add(s);
                }
            }
        }

        if (toRevert.isEmpty() && stepsToCancel.isEmpty() && plan.extraTasks().isEmpty() && !executedByStep.isEmpty()) {
            String summaryLower = plan.fixSummary() == null ? "" : plan.fixSummary().toLowerCase(Locale.ROOT);
            for (ExecutedStepRecord rec : executedByStep.values()) {
                if (summaryLower.contains(rec.file().toLowerCase(Locale.ROOT))
                        || summaryLower.contains(rec.targetName().toLowerCase(Locale.ROOT))) {
                    toRevert.add(rec.stepNumber());
                    break;
                }
            }
            if (toRevert.isEmpty()) {
                int lastStep = ((TreeMap<Integer, ExecutedStepRecord>) executedByStep).lastKey();
                toRevert.add(lastStep);
            }
        }

        if (toRevert.isEmpty()) {
            return toRevert;
        }

        int anchorStep = toRevert.first();
        expandTransitiveRelatedSubsequentSteps(anchorStep, toRevert, taskByStep, executedByStep);
        return toRevert;
    }

    private void expandTransitiveRelatedSubsequentSteps(
            int anchorStep,
            TreeSet<Integer> toRevert,
            Map<Integer, PlanStage.PlannedTask> taskByStep,
            Map<Integer, ExecutedStepRecord> executedByStep) {

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int stepNum : new ArrayList<>(executedByStep.keySet())) {
                if (stepNum <= anchorStep || toRevert.contains(stepNum)) {
                    continue;
                }
                PlanStage.PlannedTask candidateTask = taskByStep.get(stepNum);
                ExecutedStepRecord candidateRec = executedByStep.get(stepNum);
                if (candidateTask == null || candidateRec == null) continue;

                for (int revertedStep : new ArrayList<>(toRevert)) {
                    if (revertedStep >= stepNum) continue;
                    PlanStage.PlannedTask prevTask = taskByStep.get(revertedStep);
                    ExecutedStepRecord prevRec = executedByStep.get(revertedStep);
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
            ExecutedStepRecord laterRec,
            PlanStage.PlannedTask earlierTask,
            ExecutedStepRecord earlierRec) {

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
        addIdentifierCandidate(earlierSymbols, earlierTask.targetName());
        if (earlierRec != null && earlierRec.implementedSignatures() != null
                && !earlierRec.implementedSignatures().equalsIgnoreCase("NONE")) {
            for (String token : earlierRec.implementedSignatures().split(",")) {
                addIdentifierCandidate(earlierSymbols, token);
            }
        }

        for (String dep : laterTask.dependencies()) {
            String depLower = dep.toLowerCase(Locale.ROOT);
            if (depLower.contains(earlierTask.file().toLowerCase(Locale.ROOT))
                    && depLower.contains(earlierTask.targetName().toLowerCase(Locale.ROOT))) {
                return true;
            }
            for (String sym : earlierSymbols) {
                if (containsWholeIdentifier(dep, sym)) {
                    return true;
                }
            }
        }

        String laterText = laterTask.goal() + "\n"
                + (laterTask.anchor() == null ? "" : laterTask.anchor() + "\n")
                + (laterRec == null ? "" : laterRec.stepDiff());
        for (String sym : earlierSymbols) {
            if (sym.length() >= 3 && containsWholeIdentifier(laterText, sym)) {
                return true;
            }
        }

        return false;
    }

    private void addIdentifierCandidate(Set<String> out, String raw) {
        if (raw == null || raw.isBlank()) return;
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren != -1) s = s.substring(0, paren).trim();
        int eq = s.indexOf('=');
        if (eq != -1) s = s.substring(0, eq).trim();
        int lastSpace = s.lastIndexOf(' ');
        if (lastSpace != -1) s = s.substring(lastSpace + 1).trim();
        int lastDot = s.lastIndexOf('.');
        if (lastDot != -1) s = s.substring(lastDot + 1).trim();
        if (s.matches("[A-Za-z_][A-Za-z0-9_]*") && s.length() >= 3) {
            out.add(s);
        }
    }

    private boolean containsWholeIdentifier(String text, String identifier) {
        if (text == null || text.isBlank() || identifier == null || identifier.isBlank()) return false;
        Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(identifier) + "(?![A-Za-z0-9_])");
        return p.matcher(text).find();
    }

    private Set<Integer> performSelectiveRelatedRollback(
            Set<Integer> initialStepsToRevert,
            Map<Integer, PlanStage.PlannedTask> taskByStep,
            Map<Integer, ExecutedStepRecord> executedByStep,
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
                    ExecutedStepRecord existing = executedByStep.get(keptEntry.getKey());
                    if (existing != null) {
                        DiffAndPatchManager.LiveLineSpan span = keptEntry.getValue();
                        executedByStep.put(existing.stepNumber(), new ExecutedStepRecord(
                                existing.stepNumber(), existing.file(), existing.targetName(),
                                existing.actionLabel(), existing.appliedAction(),
                                span.startLine(), span.endLine(),
                                existing.appliedAnchorLine(), existing.appliedDelta(),
                                existing.summaryBullet(), existing.implementedSignatures(),
                                existing.stepDiff(), existing.generatedCode(), false));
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

    private String resolveStepFeedbackMessage(int stepNumber, RecoveryPlan plan) {
        String specific = plan.perStepFeedback().getOrDefault(stepNumber, "").trim();
        String general = plan.fixSummary() == null ? "" : plan.fixSummary().trim();
        if (!specific.isBlank() && !general.isBlank() && !specific.equalsIgnoreCase(general)) {
            return specific + "\nOverall verifier context: " + general;
        }
        return !specific.isBlank() ? specific : general;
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

    /**
     * Bounds a diff string on complete @@ ... @@ hunk boundaries (never cutting mid-line/mid-hunk).
     */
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

    private String formatManifestForTrackedFiles(String manifest, Set<Path> trackedFiles, int maxChars) {
        if (manifest == null || manifest.isBlank()) return "";
        if (manifest.length() <= maxChars) return manifest;

        Set<String> trackedNames = new HashSet<>();
        for (Path p : trackedFiles) {
            trackedNames.add(p.getFileName().toString().toLowerCase(Locale.ROOT));
        }

        StringBuilder filtered = new StringBuilder();
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = filePat.matcher(trimmed);
            if (!m.find()) continue;
            String f = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
            if (!trackedNames.contains(f)) continue;
            if (filtered.length() + trimmed.length() + 1 > maxChars) break;
            filtered.append(trimmed).append("\n");
        }
        return filtered.toString().trim();
    }

    private String buildPatchKey(DiffAndPatchManager.ActionType action, int startLine, int endLine, String code) {
        return (action == null ? "NONE" : action.name()) + "|" + startLine + "-" + endLine + "|" + normalizeCodeForCompare(code);
    }

    private String normalizeCodeForCompare(String code) {
        if (code == null) return "";
        StringBuilder sb = new StringBuilder(code.length());
        for (String line : code.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                sb.append(trimmed).append('\n');
            }
        }
        return sb.toString().trim();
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

    // =========================================================================
    // PHASE 1 EXECUTION (+ LOSSLESS OVERSIZED-TARGET SEARCH & CYCLE-SAFE GUARDS)
    // =========================================================================

    private ExecutedStepRecord executeTask(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            String workingManifest,
            Set<Path> trackedFiles,
            Map<Integer, ExecutedStepRecord> executedByStep,
            String latestUserFeedback,
            StepFailureFeedback failureFeedback,
            boolean isFixPass) throws IOException {

        Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
        trackedFiles.add(csFile);
        diffManager.trackFileIfAbsent(csFile);

        boolean fileExists = Files.exists(csFile);
        List<String> allFileLines = fileExists ? Files.readAllLines(csFile) : Collections.emptyList();
        int totalFileLines = allFileLines.size();

        String liveCodeView;
        int resolvedStart = 1;
        int resolvedEnd = Math.max(1, totalFileLines);

        if (task.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE || !fileExists) {
            liveCodeView = "(Brand-new file to create: " + task.file() + ")";
        } else {
            boolean resolvedViaAnchor = false;
            boolean symbolExistsOnDisk = false;

            // 1. Live instance-level anchor resolution (uses mapOriginalLineSpanToLive for pinned LINE anchors)
            if (task.anchor() != null && !task.anchor().isBlank()) {
                Optional<DiffAndPatchManager.AnchorResolution> anchorRes =
                        diffManager.resolveLiveSectionAnchorDetailed(
                                csFile, task.targetType(), task.targetName(),
                                task.anchor(), task.suggestedAction(), task.goal());
                if (anchorRes.isPresent()) {
                    resolvedStart = anchorRes.get().span().startLine();
                    resolvedEnd = anchorRes.get().span().endLine();
                    resolvedViaAnchor = true;
                    symbolExistsOnDisk = true;
                    System.out.printf("  [Anchor Resolved] Step %d (%s): '%s' -> live lines %d-%d (%s)%n",
                            task.stepNumber(), task.file(), task.anchor(),
                            resolvedStart, resolvedEnd, anchorRes.get().detail());
                }
            }

            // 2. Fallback to deterministic overload-aware symbol resolution -> manifest -> smart anchor
            if (!resolvedViaAnchor) {
                Optional<DiffAndPatchManager.LiveLineSpan> liveSpan =
                        DiffAndPatchManager.resolveLiveSymbolSpan(csFile, task.targetType(), task.targetName(), task.goal());
                if (liveSpan.isPresent()) {
                    resolvedStart = liveSpan.get().startLine();
                    resolvedEnd = liveSpan.get().endLine();
                    symbolExistsOnDisk = true;
                } else {
                    Optional<DiffAndPatchManager.LiveLineSpan> manifestSpan =
                            findManifestSpanForSymbol(workingManifest, task.file(), task.targetName());
                    if (manifestSpan.isPresent()) {
                        resolvedStart = Math.max(1, Math.min(manifestSpan.get().startLine(), totalFileLines));
                        resolvedEnd = Math.max(resolvedStart, Math.min(manifestSpan.get().endLine(), totalFileLines));
                        symbolExistsOnDisk = true;
                    } else {
                        Optional<Integer> smartAnchor = resolveSmartInsertionAnchor(csFile, task.targetType());
                        if (smartAnchor.isPresent()) {
                            resolvedStart = smartAnchor.get();
                            resolvedEnd = smartAnchor.get();
                        }
                    }
                }
            }

            int spanLen = resolvedEnd - resolvedStart + 1;
            if (resolvedViaAnchor && spanLen > activeMaxInspectChunkLines) {
                if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_AFTER) {
                    resolvedStart = resolvedEnd;
                    spanLen = 1;
                } else if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
                    resolvedEnd = resolvedStart;
                    spanLen = 1;
                }
            }

            // For INSERT_AFTER / INSERT_BEFORE on an oversized existing function/class (e.g., adding new methods after a large method),
            // anchor directly on the edge line instead of scanning the entire body.
            if (!resolvedViaAnchor && symbolExistsOnDisk && spanLen > activeMaxInspectChunkLines) {
                if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_AFTER) {
                    resolvedStart = resolvedEnd;
                    spanLen = 1;
                } else if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
                    resolvedEnd = resolvedStart;
                    spanLen = 1;
                }
            }

            int pad = (resolvedViaAnchor || !symbolExistsOnDisk)
                    ? Math.max(8, activeMaxReadOnlyPaddingLines)
                    : activeMaxReadOnlyPaddingLines;

            if (spanLen <= activeMaxInspectChunkLines) {
                int viewStart = Math.max(1, resolvedStart - pad);
                int viewEnd = Math.min(totalFileLines, resolvedEnd + pad);
                String numbered = readNumberedLinesSlice(csFile, viewStart, viewEnd);
                String anchorNote;
                if (resolvedViaAnchor) {
                    anchorNote = "(Deterministically resolved section anchor '" + task.anchor()
                            + "' at live lines " + resolvedStart + "-" + resolvedEnd
                            + (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_AFTER
                                ? ". To insert after this section, use ACTION: INSERT_AFTER with LINES: " + resolvedEnd + "-" + resolvedEnd + "."
                                : task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_BEFORE
                                    ? ". To insert before this section, use ACTION: INSERT_BEFORE with LINES: " + resolvedStart + "-" + resolvedStart + "."
                                    : ".")
                            + ")";
                } else if (symbolExistsOnDisk) {
                    anchorNote = "(Target symbol '" + task.targetName() + "' is currently at lines " + resolvedStart + "-" + resolvedEnd + ")";
                } else {
                    anchorNote = "(Symbol '" + task.targetName() + "' does not exist yet in " + task.file()
                            + ". Suggested insertion anchor is line " + resolvedStart
                            + ". Use INSERT_AFTER or INSERT_BEFORE on a single line rather than MODIFY across closing braces.)";
                }
                liveCodeView = "=== LIVE ON-DISK CODE (" + task.file() + " LINES " + viewStart + "-" + viewEnd + ") ===\n"
                        + anchorNote + "\n"
                        + numbered;
            } else {
                // Lossless oversized-target handling (no blind middle omission):
                // 1) Deterministic identifier-window narrowing (0 LLM calls)
                // 2) Full chunk-by-chunk no-think line-range search across the entire symbol
                liveCodeView = buildLosslessOversizedLiveView(
                        csFile, allFileLines, task, resolvedStart, resolvedEnd,
                        workingManifest, latestUserFeedback, failureFeedback);
            }
        }

        String readOnlyRefContext = buildMultiItemReferenceContext(task, workingManifest, executedByStep);

        String sysPrompt = """
            Implement ONLY the SINGLE TASK below in valid C# inside the specified FILE and TARGET using the exact live line numbers shown.
            Rules:
            - PRIORITY ORDER: USER FEEDBACK (if present) and PHASE 2 VERIFIER FEEDBACK (if present) OVERRIDE any conflicting details in SHARED CONTRACT or the original TASK GOAL.
            - FILE & SCOPE ISOLATION: Edit ONLY the specified FILE and TARGET. NEVER edit unrelated files here.
            - READ-ONLY REFERENCE CONTEXT (if provided) shows related same-file/cross-file symbols and earlier step signatures for reference only — DO NOT edit or duplicate them here.
            - NEVER include line-number prefixes (like "773: ") inside MODIFIED_CODE_START/MODIFIED_CODE_END. Output raw C# code only, matching the exact indentation of the surrounding lines.
            - STRICT COMMENT RULE: Preserve any existing comments already present in the target lines being modified, but do NOT add any NEW comments (no new //, /* */, or /// comments).
            - Never use placeholder/ellipsis comments ("// ...", "// existing code"). Output complete verbatim C# lines.
            - Prefer narrow MODIFY, INSERT_BEFORE, or INSERT_AFTER over rewriting an entire large method.
            - For INSERT_BEFORE and INSERT_AFTER, LINES MUST be a single exact anchor line (e.g. 42-42) and output ONLY the brand-new lines to insert (net 0 braces).
            - For MODIFY, LINES MUST be the exact inclusive range being replaced (e.g. 40-48) and output ONLY the replacement lines for that exact range. Do NOT include unrelated closing '}' braces in MODIFY.
            - If the GOAL is ALREADY completely satisfied in the LIVE ON-DISK CODE shown, OR if PHASE 2 VERIFIER FEEDBACK indicates this edit does not belong in this file (and its previous faulty diff was rolled back), output ACTION: NO_CHANGE_NEEDED and explain why in STEP_SUMMARY.
            - Use exact spellings from EXACT_NAMES character-for-character.
            Output strictly in this format:
            ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE|NO_CHANGE_NEEDED>
            LINES: <start>-<end>
            STEP_SUMMARY: <1 concise sentence describing what this edit does>
            IMPLEMENTED_SIGNATURES: <comma-separated exact fields/controls/methods/calls added or modified, or NONE>
            MODIFIED_CODE_START
            <exact C# code lines with NO line numbers and NO newly added comments>
            MODIFIED_CODE_END
            """;

        int maxRetries = Math.max(1, limits.getMaxThinkSteps());
        String localFeedback = "";
        Set<String> seenLocalErrorPatchKeys = new HashSet<>();
        DiffAndPatchManager.ActionType defaultAction = task.suggestedAction();
        boolean blamedStepWasRolledBack = isFixPass && failureFeedback != null
                && failureFeedback.explicitlyBlamed()
                && !failureFeedback.previousFaultyDiff().isBlank();
        boolean blockNoChangeNeeded = isFixPass && failureFeedback != null
                && failureFeedback.explicitlyBlamed()
                && failureFeedback.previousFaultyDiff().isBlank();
        boolean enforceBlamedDiffCheck = isFixPass && failureFeedback != null
                && failureFeedback.explicitlyBlamed()
                && !failureFeedback.previousBlamedPatchKey().isBlank();
        String prevBlamedPatchKey = enforceBlamedDiffCheck ? failureFeedback.previousBlamedPatchKey() : "";

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            boolean useThinkThisAttempt = isFixPass || attempt > 1;
            System.out.printf("  [Step %d] Generating %s :: %s (attempt %d/%d, mode=%s)...%n",
                    task.stepNumber(), task.file(), task.targetName(), attempt, maxRetries,
                    useThinkThisAttempt ? "think" : "no-think");

            StringBuilder userPrompt = new StringBuilder();
            if (latestUserFeedback != null && !latestUserFeedback.isBlank()) {
                userPrompt.append("=== USER FEEDBACK (HIGHEST PRIORITY — OVERRIDES SHARED CONTRACT & ORIGINAL GOAL IF CONFLICTING) ===\n")
                          .append(latestUserFeedback).append("\n\n");
            }
            userPrompt.append("=== SHARED CONTRACT (GLOBAL CONSTRAINTS ONLY — NOTHING HERE HAS RUN YET UNLESS LISTED IN 'Currently Applied Steps on Disk') ===\n")
                      .append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                      .append("GLOBAL_CONSTRAINTS: ").append(contract.summary()).append("\n\n");
            userPrompt.append("=== TASK (STEP ").append(task.stepNumber()).append(") ===\n")
                      .append("SUGGESTED_ACTION: ").append(defaultAction).append("\n")
                      .append("FILE: ").append(task.file()).append("\n")
                      .append("TARGET: ").append(task.targetName()).append("\n");
            if (task.anchor() != null && !task.anchor().isBlank()) {
                userPrompt.append("ANCHOR: ").append(task.anchor()).append("\n");
            }
            userPrompt.append("GOAL: ").append(task.goal()).append("\n\n");

            if (!readOnlyRefContext.isBlank()) {
                userPrompt.append("=== READ-ONLY REFERENCE CONTEXT (SAME-FILE & CROSS-FILE — DO NOT EDIT) ===\n")
                          .append(readOnlyRefContext).append("\n\n");
            }

            if (isFixPass && failureFeedback != null) {
                userPrompt.append("=== PHASE 2 VERIFIER FEEDBACK ===\n");
                if (!failureFeedback.latestVerifierFeedback().isBlank()) {
                    userPrompt.append("Required Fix:\n").append(failureFeedback.latestVerifierFeedback()).append("\n\n");
                }
                if (!failureFeedback.movedFromCanceledContext().isBlank()) {
                    userPrompt.append("Code Removed/Moved From Canceled Step(s) (Reference for Migration):\n")
                              .append(failureFeedback.movedFromCanceledContext()).append("\n\n");
                }
                if (!failureFeedback.previousFaultyDiff().isBlank()) {
                    userPrompt.append(failureFeedback.explicitlyBlamed()
                                    ? "Previous Faulty Diff (Rolled Back — DO NOT REPEAT THIS; if no code belongs in this file anymore, output ACTION: NO_CHANGE_NEEDED):\n"
                                    : "Previous Diff (Rolled Back Due to Earlier Step Change — Re-apply Against Updated Code):\n")
                              .append(failureFeedback.previousFaultyDiff()).append("\n\n");
                }
                if (!failureFeedback.priorMistakesHistory().isEmpty()) {
                    userPrompt.append("Earlier Mistakes Avoided on This Step (Do NOT Regress):\n");
                    for (String m : failureFeedback.priorMistakesHistory()) {
                        userPrompt.append("- ").append(m).append("\n");
                    }
                    userPrompt.append("\n");
                }
            }

            if (!localFeedback.isBlank()) {
                userPrompt.append("=== PREVIOUS ATTEMPT LOCAL GUARD ERROR (FIX THIS) ===\n")
                          .append(localFeedback).append("\n\n");
            }
            userPrompt.append(liveCodeView);

            String response = useThinkThisAttempt
                    ? llamaClient.chatCompletionCode(sysPrompt, userPrompt.toString())
                    : llamaClient.chatCompletionNoThink(sysPrompt, userPrompt.toString());

            String rawActionField = extractField(response, "ACTION:").toUpperCase(Locale.ROOT);
            if (rawActionField.contains("NO_CHANGE_NEEDED")) {
                if (!blockNoChangeNeeded) {
                    String stepSummary = extractField(response, "STEP_SUMMARY:");
                    String reason = stepSummary.isBlank()
                            ? (blamedStepWasRolledBack ? "Previous faulty diff rolled back; no further edit belongs in this file." : "Already satisfied on disk.")
                            : stepSummary;
                    System.out.printf("  -> [No Change Needed Step %d] %s (%s): %s%n",
                            task.stepNumber(), task.file(), task.targetName(), reason);
                    return new ExecutedStepRecord(
                            task.stepNumber(), task.file(), task.targetName(),
                            "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                            reason, "NONE", "", "", false);
                }
                String noChangeKey = "NO_CHANGE_BLOCKED|NO_CHANGE_NEEDED";
                if (!seenLocalErrorPatchKeys.add(noChangeKey)) {
                    String reason = "Deferred to Phase 2 after repeating NO_CHANGE_NEEDED on blamed step with empty prior diff.";
                    System.out.printf("  [Step %d Local Guard] Repeating error cycle (NO_CHANGE_BLOCKED); deferring to Phase 2.%n",
                            task.stepNumber());
                    return new ExecutedStepRecord(
                            task.stepNumber(), task.file(), task.targetName(),
                            "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                            reason, "NONE", "", "", true);
                }
                localFeedback = "Action Error: NO_CHANGE_NEEDED is not allowed on a blamed step that previously made no change. Apply the required C# edit.";
                System.out.printf("  [Step %d Local Guard] Attempt %d/%d failed: %s%n",
                        task.stepNumber(), attempt, maxRetries, localFeedback);
                if (attempt >= maxRetries) {
                    int extra = interaction.awaitStepRetryIncreaseGate(
                            "Step " + task.stepNumber() + " (" + task.file() + " :: " + task.targetName() + ") Local Validation Retries",
                            maxRetries);
                    if (extra > 0) maxRetries += extra;
                }
                continue;
            }

            DiffAndPatchManager.ActionType action = parseActionField(response, defaultAction);
            int[] linesRange = parseLinesField(response, resolvedStart, resolvedEnd);
            String stepSummary = extractField(response, "STEP_SUMMARY:");
            String sigs = extractField(response, "IMPLEMENTED_SIGNATURES:");
            ExtractedCodeResult extracted = extractGeneratedCodeBlockDetailed(response);
            String code = stripLeakedLineNumberPrefixes(extracted.code(), totalFileLines);

            boolean failedGate = false;
            String errorCategory = "";

            if (action == DiffAndPatchManager.ActionType.CREATE_FILE && fileExists) {
                localFeedback = "Action Error: Target file " + task.file() + " already exists. Use MODIFY, INSERT_BEFORE, or INSERT_AFTER instead of CREATE_FILE.";
                errorCategory = "CREATE_EXISTS";
                failedGate = true;
            } else if (action != DiffAndPatchManager.ActionType.CREATE_FILE) {
                if (!fileExists) {
                    localFeedback = "Action Error: Target file " + task.file() + " does not exist yet. Use CREATE_FILE.";
                    errorCategory = "MISSING_FILE";
                    failedGate = true;
                } else if (linesRange[0] < 1 || linesRange[1] > totalFileLines || linesRange[0] > linesRange[1]) {
                    localFeedback = String.format("Line Range Error: You emitted ACTION: %s, LINES: %d-%d, which is out of bounds for %s (1-%d).",
                            action, linesRange[0], linesRange[1], task.file(), totalFileLines);
                    errorCategory = "RANGE_OOB";
                    failedGate = true;
                } else if (action == DiffAndPatchManager.ActionType.INSERT_BEFORE && linesRange[0] != linesRange[1]) {
                    linesRange[1] = linesRange[0];
                } else if (action == DiffAndPatchManager.ActionType.INSERT_AFTER && linesRange[0] != linesRange[1]) {
                    linesRange[0] = linesRange[1];
                }
            }

            String oldSlice = (!failedGate && action == DiffAndPatchManager.ActionType.MODIFY && fileExists)
                    ? readLinesSlice(csFile, linesRange[0], linesRange[1])
                    : "";

            if (!failedGate && containsPlaceholderComment(code)) {
                localFeedback = "Truncation Error: Never use ellipsis/placeholder comments. Output complete verbatim C# code.";
                errorCategory = "PLACEHOLDER";
                failedGate = true;
            }

            boolean onlyAddedComments = false;
            if (!failedGate) {
                String beforeCommentStrip = code;
                code = stripOnlyAddedCSharpComments(oldSlice, code);
                onlyAddedComments = !beforeCommentStrip.trim().equals(oldSlice.trim())
                        && code.trim().equals(oldSlice.trim());

                boolean explicitDeletion = action == DiffAndPatchManager.ActionType.MODIFY
                        && task.goal().toLowerCase(Locale.ROOT).matches(".*\\b(remove|delete|drop|strip|clean up)\\b.*");
                if (code.isBlank() && !explicitDeletion) {
                    String emptyCause = !beforeCommentStrip.isBlank() ? "comments_stripped" : extracted.emptyCause();
                    errorCategory = "EMPTY_CODE_" + emptyCause.toUpperCase(Locale.ROOT);
                    localFeedback = switch (emptyCause) {
                        case "missing_markers" -> String.format(
                                "Formatting Error [missing_markers] (response=%d chars): Output lacked MODIFIED_CODE_START and MODIFIED_CODE_END markers. "
                                        + "Wrap complete C# lines inside MODIFIED_CODE_START/MODIFIED_CODE_END%s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if no edit belongs in " + task.file() + "." : ".");
                        case "comments_stripped" -> String.format(
                                "Formatting Error [comments_stripped] (response=%d chars): Code block contained only new comments, which are stripped automatically. "
                                        + "Output executable C# code%s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if no edit belongs in " + task.file() + "." : ".");
                        default -> String.format(
                                "Formatting Error [empty_block] (response=%d chars): MODIFIED_CODE_START/MODIFIED_CODE_END was empty. %s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded
                                        ? "If no code belongs in " + task.file() + " (e.g., logic moved to another file), output ACTION: NO_CHANGE_NEEDED with a short STEP_SUMMARY; otherwise output the exact C# lines."
                                        : "Output the exact C# lines required by the task.");
                    };
                    failedGate = true;
                }
            }

            if (!failedGate && !code.isBlank() && action != DiffAndPatchManager.ActionType.CREATE_FILE && fileExists) {
                code = alignIndentation(allFileLines, action, linesRange[0], linesRange[1], oldSlice, code);
            }

            if (!failedGate && action == DiffAndPatchManager.ActionType.MODIFY && code.trim().equals(oldSlice.trim())) {
                errorCategory = onlyAddedComments ? "COMMENT_ONLY" : "NO_OP";
                if (onlyAddedComments) {
                    localFeedback = "Comment-Only Error: Your only change on LINES " + linesRange[0] + "-" + linesRange[1]
                            + " was adding new comments, which are stripped automatically. Make the actual C# code change"
                            + (!blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if no code change is required." : ".");
                } else {
                    localFeedback = String.format(
                            "No-Op Error: Your MODIFY on LINES %d-%d produced code identical to the existing slice. "
                                    + "Either apply an actual code change, choose a different line range/INSERT action%s",
                            linesRange[0], linesRange[1],
                            !blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if the GOAL is already fully satisfied on disk." : ".");
                }
                failedGate = true;
            }

            if (!failedGate && !hasBalancedBraces(action, oldSlice, code)) {
                String numberedAttempted = (fileExists && linesRange[0] >= 1 && linesRange[1] <= totalFileLines)
                        ? readNumberedLinesSlice(csFile, linesRange[0], Math.min(linesRange[1], linesRange[0] + 24))
                        : "";
                localFeedback = describeBraceImbalance(action, oldSlice, code)
                        + String.format("\nYou emitted ACTION: %s, LINES: %d-%d.", action, linesRange[0], linesRange[1])
                        + "\nHint: Do NOT use MODIFY across an enclosing class or method closing '}' brace. "
                        + "To add new fields/methods, use ACTION: INSERT_AFTER or INSERT_BEFORE on a single anchor line (e.g., LINES: "
                        + resolvedStart + "-" + resolvedStart + ") with net 0 braces."
                        + (numberedAttempted.isBlank() ? "" : "\nLines currently at your selected range:\n" + numberedAttempted);
                errorCategory = "BRACE_ERR";
                failedGate = true;
            }

            boolean stalledOnRepeatedPatch = false;
            if (!failedGate && enforceBlamedDiffCheck) {
                String curPatchKey = buildPatchKey(action, linesRange[0], linesRange[1], code);
                if (curPatchKey.equals(prevBlamedPatchKey)) {
                    String repeatCycleKey = "REPEATED_FAULTY_PATCH|" + curPatchKey;
                    if (seenLocalErrorPatchKeys.add(repeatCycleKey)) {
                        localFeedback = "Repeated Faulty Code Error: You generated the EXACT same patch (action, lines, and code) that just failed Phase 2 verification. "
                                + "Apply a concrete change based on PHASE 2 VERIFIER FEEDBACK, or output ACTION: NO_CHANGE_NEEDED if the rolled-back code does not belong in this file.";
                        errorCategory = "REPEATED_FAULTY_PATCH";
                        failedGate = true;
                    } else {
                        System.out.printf("  [Step %d Local Guard] Blamed patch repeated in a cycle; applying and escalating to Phase 2 cycle check.%n",
                                task.stepNumber());
                        stalledOnRepeatedPatch = true;
                    }
                }
            }

            if (failedGate) {
                if (!"REPEATED_FAULTY_PATCH".equals(errorCategory)) {
                    String localCycleKey = errorCategory.startsWith("EMPTY_CODE_")
                            ? (errorCategory + "|" + action)
                            : (errorCategory + "|" + buildPatchKey(action, linesRange[0], linesRange[1], code));
                    boolean repeatedSameLocalError = !seenLocalErrorPatchKeys.add(localCycleKey);
                    if (repeatedSameLocalError) {
                        String firstLine = localFeedback.split("\\r?\\n", 2)[0];
                        System.out.printf("  [Step %d Local Guard] Repeating error cycle (%s); deferring cleanly as NO_CHANGE_NEEDED for Phase 2 recovery.%n",
                                task.stepNumber(), errorCategory);
                        String deferReason = "Deferred to Phase 2 after repeating local guard error (" + errorCategory + "): "
                                + firstLine + " (cancel this step in Phase 2 if its work belongs in another file or clarify the fix).";
                        return new ExecutedStepRecord(
                                task.stepNumber(), task.file(), task.targetName(),
                                "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                                deferReason, "NONE", "", "", !blamedStepWasRolledBack);
                    }
                }
                System.out.printf("  [Step %d Local Guard] Attempt %d/%d failed: %s%n",
                        task.stepNumber(), attempt, maxRetries, localFeedback.split("\\r?\\n", 2)[0]);
                if (attempt >= maxRetries) {
                    int extra = interaction.awaitStepRetryIncreaseGate(
                            "Step " + task.stepNumber() + " (" + task.file() + " :: " + task.targetName() + ") Local Validation Retries",
                            maxRetries);
                    if (extra > 0) {
                        maxRetries += extra;
                    }
                }
                continue;
            }

            DiffAndPatchManager.PlanStep appliedStep = new DiffAndPatchManager.PlanStep(
                    task.stepNumber(), action, task.file(), task.targetName(),
                    linesRange[0], linesRange[1], task.goal());
            List<String> newLines = code.isEmpty()
                    ? Collections.emptyList()
                    : Arrays.asList(code.split("\\r?\\n", -1));
            DiffAndPatchManager.StepApplyResult applyRes =
                    diffManager.applyStepAndGenerateDiff(csFile, appliedStep, newLines, Collections.emptyList());
            activeTrackedFiles.add(csFile);

            String resolvedSummary = stepSummary.isBlank() ? task.goal() : stepSummary;
            System.out.printf("  -> [%s Step %d] [%s] %s (%s, Lines %d-%d): %s%n",
                    isFixPass ? "Re-Applied" : "Applied",
                    task.stepNumber(), action, task.file(), task.targetName(),
                    linesRange[0], linesRange[1], resolvedSummary);

            return new ExecutedStepRecord(
                    task.stepNumber(),
                    task.file(),
                    task.targetName(),
                    action.name(),
                    action,
                    linesRange[0],
                    linesRange[1],
                    applyRes.anchorLine(),
                    applyRes.delta(),
                    resolvedSummary,
                    sigs.isBlank() ? "NONE" : sigs,
                    applyRes.stepDiff(),
                    code,
                    stalledOnRepeatedPatch
            );
        }

        throw new IllegalStateException("Step " + task.stepNumber() + " (" + task.file() + " :: " + task.targetName()
                + ") failed local validation after " + maxRetries + " attempts. Last error: " + localFeedback);
    }

    // =========================================================================
    // LOSSLESS OVERSIZED-TARGET SEARCH (DETERMINISTIC + CHUNKED NO-THINK SCAN)
    // =========================================================================

    private String buildLosslessOversizedLiveView(
            Path csFile,
            List<String> allFileLines,
            PlanStage.PlannedTask task,
            int resolvedStart,
            int resolvedEnd,
            String workingManifest,
            String latestUserFeedback,
            StepFailureFeedback failureFeedback) throws IOException {

        int totalLines = allFileLines.size();
        int spanLen = resolvedEnd - resolvedStart + 1;
        int pad = Math.max(4, activeMaxReadOnlyPaddingLines);

        // 1. Deterministic narrowing (0 extra LLM calls): if GOAL/DEPS symbols cluster into a single fitting window
        Optional<DiffAndPatchManager.LiveLineSpan> detWindow =
                findDeterministicFocusWindow(allFileLines, resolvedStart, resolvedEnd, task);
        if (detWindow.isPresent()) {
            int ws = Math.max(1, detWindow.get().startLine() - pad);
            int we = Math.min(totalLines, detWindow.get().endLine() + pad);
            if ((we - ws + 1) <= activeMaxInspectChunkLines) {
                System.out.printf("  [Oversized Target Focus] '%s' (%d lines) narrowed deterministically to live lines %d-%d (0 LLM calls).%n",
                        task.targetName(), spanLen, ws, we);
                return "=== LIVE ON-DISK CODE (" + task.file() + " :: " + task.targetName()
                        + ", FULL SPAN " + resolvedStart + "-" + resolvedEnd + ", FOCUSED LINES " + ws + "-" + we + ") ===\n"
                        + readNumberedLinesSlice(csFile, ws, we);
            }
        }

        // 2. Lossless chunked no-think scan across the entire oversized symbol (no middle lines dropped)
        List<DiffAndPatchManager.LiveLineSpan> chunks = DiffAndPatchManager.splitLineRangeIntoCodeChunks(
                csFile, resolvedStart, resolvedEnd, activeMaxInspectChunkLines);
        System.out.printf("  [Oversized Target Search] '%s' in %s (%d lines > max %d): scanning all %d chunk(s) (no-think) so no middle lines are lost...%n",
                task.targetName(), task.file(), spanLen, activeMaxInspectChunkLines, chunks.size());

        List<DiffAndPatchManager.LiveLineSpan> matchedSpans = scanOversizedChunksForRelevantSpans(
                csFile, task, chunks, latestUserFeedback, failureFeedback);

        if (!matchedSpans.isEmpty()) {
            List<DiffAndPatchManager.LiveLineSpan> merged = mergeNearbySpans(matchedSpans, pad * 2);
            StringBuilder viewSb = new StringBuilder();
            String summaryExcerpt = findManifestSummaryExcerpt(workingManifest, task.file(), task.targetName());
            if (!summaryExcerpt.isBlank()) {
                viewSb.append("=== SUMMARY EXCERPT FOR '").append(task.targetName()).append("' ===\n")
                      .append(summaryExcerpt).append("\n\n");
            }
            viewSb.append(String.format("=== LIVE MATCHED SLICES IN %s :: %s (FULL SPAN %d-%d) ===%n",
                    task.file(), task.targetName(), resolvedStart, resolvedEnd));

            int linesEmitted = 0;
            int totalLineBudget = Math.max(activeMaxInspectChunkLines, activeMaxInspectChunkLines + pad * 2);
            for (DiffAndPatchManager.LiveLineSpan sp : merged) {
                int sliceStart = Math.max(resolvedStart, sp.startLine() - pad);
                int sliceEnd = Math.min(resolvedEnd, sp.endLine() + pad);
                int sliceLen = sliceEnd - sliceStart + 1;
                if (linesEmitted > 0 && linesEmitted + sliceLen > totalLineBudget) {
                    int remaining = totalLineBudget - linesEmitted;
                    if (remaining < 10) break;
                    sliceEnd = Math.min(sliceEnd, sliceStart + remaining - 1);
                    sliceLen = sliceEnd - sliceStart + 1;
                }
                viewSb.append(String.format("--- Lines %d-%d ---%n%s%n%n",
                        sliceStart, sliceEnd, readNumberedLinesSlice(csFile, sliceStart, sliceEnd)));
                linesEmitted += sliceLen;
                if (linesEmitted >= totalLineBudget) break;
            }
            return viewSb.toString().trim();
        }

        // 3. Final fallback if chunk search returned NONE: structural landmarks (bounded by maxLandmarksPerChunk) + head/tail
        String outline = buildDeterministicOutline(csFile, resolvedStart, resolvedEnd);
        String summaryExcerpt = findManifestSummaryExcerpt(workingManifest, task.file(), task.targetName());
        int edgeLines = Math.max(10, Math.min(25, activeMaxInspectChunkLines / 4));
        String headSlice = readNumberedLinesSlice(csFile, resolvedStart, Math.min(resolvedEnd, resolvedStart + edgeLines - 1));
        String tailSlice = readNumberedLinesSlice(csFile, Math.max(resolvedStart, resolvedEnd - edgeLines + 1), resolvedEnd);

        StringBuilder viewSb = new StringBuilder();
        if (!summaryExcerpt.isBlank()) {
            viewSb.append("=== SUMMARY EXCERPT FOR '").append(task.targetName()).append("' ===\n")
                  .append(summaryExcerpt).append("\n\n");
        }
        viewSb.append("=== LIVE STRUCTURAL OUTLINE (").append(task.file())
              .append(" LINES ").append(resolvedStart).append("-").append(resolvedEnd).append(") ===\n")
              .append(outline).append("\n\n")
              .append("=== TARGET HEAD LINES ===\n").append(headSlice).append("\n\n")
              .append("=== TARGET TAIL LINES ===\n").append(tailSlice);
        return viewSb.toString();
    }

    private Optional<DiffAndPatchManager.LiveLineSpan> findDeterministicFocusWindow(
            List<String> allFileLines,
            int startLine,
            int endLine,
            PlanStage.PlannedTask task) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String dep : task.dependencies()) {
            addIdentifierCandidate(tokens, dep);
        }
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{3,}").matcher(task.goal() == null ? "" : task.goal());
        while (m.find()) {
            String tok = m.group();
            if (!IGNORED_GOAL_TOKENS.contains(tok.toLowerCase(Locale.ROOT))
                    && (tok.contains("_") || tok.matches(".*[a-z][A-Z].*"))) {
                tokens.add(tok);
            }
        }
        tokens.remove(task.targetName());
        if (tokens.isEmpty()) return Optional.empty();

        List<Integer> matchedLines = new ArrayList<>();
        for (int ln = startLine; ln <= endLine; ln++) {
            String line = allFileLines.get(ln - 1);
            for (String tok : tokens) {
                if (containsWholeIdentifier(line, tok)) {
                    matchedLines.add(ln);
                    break;
                }
            }
        }
        if (matchedLines.isEmpty()) return Optional.empty();

        int minLn = matchedLines.get(0);
        int maxLn = matchedLines.get(matchedLines.size() - 1);
        if ((maxLn - minLn + 1) <= activeMaxInspectChunkLines) {
            return Optional.of(new DiffAndPatchManager.LiveLineSpan(minLn, maxLn));
        }
        return Optional.empty();
    }

    private List<DiffAndPatchManager.LiveLineSpan> scanOversizedChunksForRelevantSpans(
            Path csFile,
            PlanStage.PlannedTask task,
            List<DiffAndPatchManager.LiveLineSpan> chunks,
            String latestUserFeedback,
            StepFailureFeedback failureFeedback) throws IOException {

        String sysPrompt = """
            Locate the exact line range(s) in CODE CHUNK that need to be viewed or edited to accomplish TASK GOAL (and any feedback).
            Rules:
            - Output ONLY matching line ranges, one per line, in the format `LINES: <start>-<end>` (using exact line numbers shown in CODE CHUNK).
            - Output ONLY `NONE` if nothing in this chunk is relevant to TASK GOAL.
            - No code, no explanations.
            """;

        StringBuilder goalHeader = new StringBuilder();
        goalHeader.append("=== TASK GOAL (").append(task.file()).append(" :: ").append(task.targetName()).append(") ===\n")
                  .append("ACTION: ").append(task.suggestedAction()).append("\n")
                  .append("GOAL: ").append(task.goal()).append("\n");
        if (latestUserFeedback != null && !latestUserFeedback.isBlank()) {
            goalHeader.append("USER FEEDBACK: ").append(latestUserFeedback).append("\n");
        }
        if (failureFeedback != null && !failureFeedback.latestVerifierFeedback().isBlank()) {
            goalHeader.append("VERIFIER FEEDBACK: ").append(failureFeedback.latestVerifierFeedback()).append("\n");
        }

        List<DiffAndPatchManager.LiveLineSpan> found = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            DiffAndPatchManager.LiveLineSpan chunk = chunks.get(i);
            String numberedChunk = readNumberedLinesSlice(csFile, chunk.startLine(), chunk.endLine());
            String userPrompt = goalHeader
                    + String.format("%n=== CODE CHUNK %d/%d (%s LINES %d-%d) ===%n%s",
                    i + 1, chunks.size(), task.file(), chunk.startLine(), chunk.endLine(), numberedChunk);

            if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt, CHUNK_SEARCH_MAX_TOKENS)) {
                int spanLen = chunk.endLine() - chunk.startLine() + 1;
                if (spanLen >= 20) {
                    int mid = chunk.startLine() + (spanLen / 2);
                    found.addAll(scanOversizedChunksForRelevantSpans(
                            csFile, task,
                            List.of(new DiffAndPatchManager.LiveLineSpan(chunk.startLine(), mid),
                                    new DiffAndPatchManager.LiveLineSpan(mid + 1, chunk.endLine())),
                            latestUserFeedback, failureFeedback));
                }
                continue;
            }

            try {
                String raw = llamaClient.chatCompletionNoThink(
                        sysPrompt, userPrompt, Math.min(CHUNK_SEARCH_MAX_TOKENS, limits.getMaxTokens()));
                found.addAll(parseChunkSearchSpans(raw, chunk.startLine(), chunk.endLine()));
            } catch (LlamaClient.ContextLimitExceededException cle) {
                int spanLen = chunk.endLine() - chunk.startLine() + 1;
                if (spanLen >= 20) {
                    int mid = chunk.startLine() + (spanLen / 2);
                    found.addAll(scanOversizedChunksForRelevantSpans(
                            csFile, task,
                            List.of(new DiffAndPatchManager.LiveLineSpan(chunk.startLine(), mid),
                                    new DiffAndPatchManager.LiveLineSpan(mid + 1, chunk.endLine())),
                            latestUserFeedback, failureFeedback));
                }
            }
        }
        return found;
    }

    private List<DiffAndPatchManager.LiveLineSpan> parseChunkSearchSpans(String raw, int minLine, int maxLine) {
        List<DiffAndPatchManager.LiveLineSpan> spans = new ArrayList<>();
        if (raw == null || raw.isBlank()) return spans;
        String cleaned = PlanStage.stripMarkdownLabels(raw).trim();
        if (cleaned.equalsIgnoreCase("NONE")) return spans;

        for (String line : cleaned.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.equalsIgnoreCase("NONE")) continue;
            Matcher m = LINE_RANGE_SCAN_PATTERN.matcher(t);
            if (m.find()) {
                try {
                    int s = Integer.parseInt(m.group(1));
                    int e = m.group(2) != null ? Integer.parseInt(m.group(2)) : s;
                    int lo = Math.min(s, e);
                    int hi = Math.max(s, e);
                    if (hi < minLine || lo > maxLine) continue;
                    spans.add(new DiffAndPatchManager.LiveLineSpan(
                            Math.max(minLine, lo), Math.min(maxLine, hi)));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return spans;
    }

    private List<DiffAndPatchManager.LiveLineSpan> mergeNearbySpans(
            List<DiffAndPatchManager.LiveLineSpan> spans, int maxGapLines) {
        if (spans == null || spans.isEmpty()) return Collections.emptyList();
        List<DiffAndPatchManager.LiveLineSpan> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparingInt(DiffAndPatchManager.LiveLineSpan::startLine));
        List<DiffAndPatchManager.LiveLineSpan> merged = new ArrayList<>();
        DiffAndPatchManager.LiveLineSpan cur = sorted.get(0);
        for (int i = 1; i < sorted.size(); i++) {
            DiffAndPatchManager.LiveLineSpan next = sorted.get(i);
            if (next.startLine() <= cur.endLine() + maxGapLines) {
                cur = new DiffAndPatchManager.LiveLineSpan(cur.startLine(), Math.max(cur.endLine(), next.endLine()));
            } else {
                merged.add(cur);
                cur = next;
            }
        }
        merged.add(cur);
        return merged;
    }

    // =========================================================================
    // PHASE 2: HOLISTIC VERIFICATION (THINK)
    // =========================================================================

    private HolisticVerifyResult verifyHolistically(
            String fullUnderstanding,
            PlanStage.SharedContract contract,
            String workingManifest,
            Set<Path> trackedFiles,
            Map<Integer, ExecutedStepRecord> executedByStep,
            String latestUserFeedback,
            String antiCycleNote,
            int nextStepNumber) throws IOException {

        StringBuilder stepLog = new StringBuilder();
        for (ExecutedStepRecord rec : executedByStep.values()) {
            stepLog.append(String.format("- STEP %d [%s] %s (%s, Lines %d-%d): %s | SIGNATURES: %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.summaryBullet(), rec.implementedSignatures()));
        }

        String perStepDiffs = collectPerStepDiffs(executedByStep);
        String cumulativeFileDiffs = collectFormattedFileDiffs(trackedFiles);

        String sysPrompt = """
            Verify chronologically whether the executed steps and diffs satisfy the requirements according to this STRICT PRECEDENCE CHAIN:
            1) STAGE 4 USER FEEDBACK (if present) — HIGHEST PRIORITY, overrides everything below.
            2) USER-APPROVED SHARED CONTRACT (CONTRACT_SUMMARY + EXACT_NAMES from Stage 3/4) — OVERRIDES any conflicting or superseded details in ORIGINAL APPROVED UNDERSTANDING.
            3) ORIGINAL APPROVED UNDERSTANDING — baseline reference for anything not changed by (1) or (2).
            CRITICAL RULES TO PREVENT FALSE FAILURES:
            - NEVER fail verification because code followed USER FEEDBACK or USER-APPROVED SHARED CONTRACT instead of an overridden detail in ORIGINAL APPROVED UNDERSTANDING.
            - You are viewing PARTIAL UNIFIED DIFF HUNKS, NOT full source files. Unchanged code (using directives, namespace/class declarations, existing fields, existing controls, ResumeLayout, unchanged methods) ALREADY EXISTS in the file — NEVER fail because unchanged surrounding code is not visible in the diff.
            - DEFAULT TO VERDICT: PASSED unless you can point to a CONCRETE, DIRECTLY VISIBLE defect:
              (1) an actual C# syntax/compile error visible in the added/modified lines,
              (2) a misspelled identifier contradicting EXACT_NAMES or cross-file usage,
              (3) a clearly unimplemented requirement from USER-APPROVED SHARED CONTRACT or non-overridden APPROVED UNDERSTANDING, or
              (4) an unapplied item from USER FEEDBACK.
            - Do NOT nitpick style, formatting, ordering of independent property assignments, or valid alternative implementations.
            - IF VERDICT IS FAILED:
              * Under CANCEL_STEPS, list any executed step numbers that should be selectively rolled back and PERMANENTLY DROPPED (not re-executed). CRITICAL: If a step placed code in the WRONG file/class and has NO remaining valid edit to make in that file (e.g., wiring placed in Form1.Designer.cs that belongs in Form1.cs), or if a step deferred as NO_CHANGE_NEEDED because its work belongs elsewhere, you MUST put it in CANCEL_STEPS (and emit an EXTRA_TASK in the correct file) — NEVER put it in EARLIEST_FAILED_STEP.
              * Under EARLIEST_FAILED_STEP, list the FIRST non-canceled executed step whose diff caused the root problem AND still needs a corrected edit in that SAME file (or 0 if only CANCEL_STEPS / EXTRA_TASKS are needed).
              * Under RELATED_SUBSEQUENT_STEPS, list any later step numbers (> EARLIEST_FAILED_STEP or > CANCEL_STEPS) whose edits depend on or are affected by the fix (or NONE). Earlier correct steps will be preserved untouched automatically; NEVER request whole-file reverts.
              * Under STEP_FEEDBACK, write explicit per-step instructions (`STEP <n>: <what was wrong and the exact C# fix>`) so Phase 1 produces DIFFERENT, fixed code when re-executing.
              * Under EXTRA_TASKS, emit new/replacement tasks ONLY if a requirement is missing or logic needs to move to a different file/class (otherwise NONE). Use an exact C# symbol in TARGET (and exact ANCHOR for SECTION tasks).
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <chronological check respecting precedence: USER FEEDBACK > SHARED CONTRACT > APPROVED UNDERSTANDING>
            VERDICT: <PASSED | FAILED>
            CANCEL_STEPS: <comma-separated step integers to revert and drop permanently, or NONE>
            EARLIEST_FAILED_STEP: <step integer to revert and re-execute, or 0>
            RELATED_SUBSEQUENT_STEPS: <comma-separated later step integers affected by the fix, or NONE>
            UPDATED_EXACT_NAMES: <comma-separated any new/renamed identifiers, or NONE>
            UPDATED_CONTRACT_SUMMARY: <updated contract summary if needed, or NONE>
            FIX_SUMMARY: <concise summary of concrete defects found, or NONE>
            STEP_FEEDBACK:
            - STEP <n>: <exact mistake made and exact fix required>
            (or NONE if PASSED)
            EXTRA_TASKS:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
            (or NONE)
            VERIFICATION_SUMMARY: <concise overall summary>
            """;

        StringBuilder basePrompt = new StringBuilder();
        if (latestUserFeedback != null && !latestUserFeedback.isBlank()) {
            basePrompt.append("=== 1. USER FEEDBACK (HIGHEST PRIORITY — OVERRIDES SHARED CONTRACT & ORIGINAL UNDERSTANDING) ===\n")
                      .append(latestUserFeedback).append("\n\n");
        }
        if (antiCycleNote != null && !antiCycleNote.isBlank()) {
            basePrompt.append("=== ANTI-CYCLE NOTICE ===\n").append(antiCycleNote).append("\n\n");
        }
        basePrompt.append("=== 2. USER-APPROVED SHARED CONTRACT (OVERRIDES CONFLICTING DETAILS IN ORIGINAL UNDERSTANDING) ===\n")
                  .append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                  .append("CONTRACT_SUMMARY: ").append(contract.summary()).append("\n\n");
        basePrompt.append("=== 3. ORIGINAL APPROVED UNDERSTANDING (SUBORDINATE TO 1 & 2) ===\n")
                  .append(fullUnderstanding).append("\n\n");
        basePrompt.append("=== EXECUTED STEP LOG & SIGNATURES (CHRONOLOGICAL) ===\n").append(stepLog).append("\n");
        String manifestExcerpt = formatManifestForTrackedFiles(workingManifest, trackedFiles, activeMaxReferenceContextChars);
        if (!manifestExcerpt.isBlank()) {
            basePrompt.append("=== RELEVANT ITEMS MANIFEST ===\n").append(manifestExcerpt).append("\n\n");
        }

        String preferredDiffBlock = !perStepDiffs.isBlank()
                ? "=== PER-STEP DIFFS (CHRONOLOGICAL) ===\n" + perStepDiffs
                  + "\n\n=== CURRENT CUMULATIVE FILE DIFFS ===\n" + cumulativeFileDiffs
                : "=== CURRENT CUMULATIVE FILE DIFFS ===\n" + cumulativeFileDiffs;

        String verifyUserPrompt;
        if (preferredDiffBlock.length() <= limits.getMaxVerifyChunkChars()
                && !llamaClient.wouldExceedContextBudget(sysPrompt, basePrompt + preferredDiffBlock)) {
            verifyUserPrompt = basePrompt + preferredDiffBlock;
        } else if (cumulativeFileDiffs.length() <= limits.getMaxVerifyChunkChars()
                && !llamaClient.wouldExceedContextBudget(sysPrompt, basePrompt + "=== CURRENT CUMULATIVE FILE DIFFS ===\n" + cumulativeFileDiffs)) {
            verifyUserPrompt = basePrompt + "=== CURRENT CUMULATIVE FILE DIFFS ===\n" + cumulativeFileDiffs;
        } else {
            System.out.println("  [Phase 2] Diffs exceed single-pass verify chunk limit. Verifying hunk-aligned diff batches before holistic check...");
            String batchFindings = verifyDiffsInBatches(fullUnderstanding, contract, trackedFiles, latestUserFeedback);
            verifyUserPrompt = basePrompt + "=== PER-BATCH DIFF VERIFICATION FINDINGS ===\n" + batchFindings;
        }

        String response;
        try {
            response = llamaClient.chatCompletion(sysPrompt, verifyUserPrompt);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            String batchFindings = verifyDiffsInBatches(fullUnderstanding, contract, trackedFiles, latestUserFeedback);
            verifyUserPrompt = basePrompt + "=== PER-BATCH DIFF VERIFICATION FINDINGS ===\n" + batchFindings;
            response = llamaClient.chatCompletion(sysPrompt, verifyUserPrompt);
        }

        HolisticVerifyResult parsed = parseVerifyResponse(response, nextStepNumber);
        if (!parsed.passed() && parsed.cancelSteps().isEmpty() && parsed.earliestFailedStep() <= 0
                && parsed.perStepFeedback().isEmpty() && parsed.extraTasks().isEmpty()) {
            System.out.println("  [Phase 2] Verifier failed without specifying CANCEL_STEPS, EARLIEST_FAILED_STEP, or EXTRA_TASKS. Retrying once...");
            String retryResponse = llamaClient.chatCompletion(sysPrompt,
                    verifyUserPrompt + "\n\n=== FORMATTING ERROR ===\n"
                    + "You returned VERDICT: FAILED without identifying CANCEL_STEPS, EARLIEST_FAILED_STEP, or EXTRA_TASKS. "
                    + "Output at least one concrete recovery action.");
            parsed = parseVerifyResponse(retryResponse, nextStepNumber);
        }
        return parsed;
    }

    // =========================================================================
    // PLAN-LIKE STAGE 4 USER GUIDANCE WITH HUNK-PRESERVING DIFF CHUNKING
    // =========================================================================

    private RecoveryPlan planRecoveryForUserFeedback(
            PlanStage.SharedContract contract,
            String workingManifest,
            Set<Path> trackedFiles,
            Map<Integer, ExecutedStepRecord> executedByStep,
            String latestUserFeedback,
            String currentTurnFeedback,
            String verifierFindings,
            int nextStepNumber) throws IOException {

        StringBuilder stepLog = new StringBuilder();
        for (ExecutedStepRecord rec : executedByStep.values()) {
            stepLog.append(String.format("%d. [%s] %s (%s, Lines %d-%d): %s | SIGNATURES: %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.summaryBullet(), rec.implementedSignatures()));
        }

        Map<String, String> fileDiffs = collectFileDiffMap(trackedFiles);
        List<String> hunkChunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(fileDiffs, limits.getMaxVerifyChunkChars());
        List<String> workspaceFiles = listWorkspaceCsFiles();

        String activeFeedback = currentTurnFeedback.isBlank() ? latestUserFeedback : currentTurnFeedback;

        String sysPrompt = """
            Apply LATEST USER GUIDANCE strictly onto the CURRENT LIVE CHANGES (mirroring Stage 3 guided planning).
            CRITICAL RULES:
            - CURRENT LIVE CHANGES + LATEST USER GUIDANCE are your SOLE authoritative baseline. LATEST USER GUIDANCE OVERRIDES any prior plan, contract summary, or file placement whenever they conflict.
            - MOVING CODE BETWEEN CLASSES/FILES (e.g., moving logic from Class1.cs to Class2.cs):
              1) Put the old Class1.cs step number(s) under CANCEL_STEPS so those edits are selectively rolled back and PERMANENTLY DROPPED (NOT re-executed into Class1.cs).
              2) Put the new Class2.cs task(s) under EXTRA_TASKS using exact filenames from AVAILABLE WORKSPACE .CS FILES (or CREATE_FILE if brand new), exact C# symbols in TARGET, and an exact ANCHOR if targeting a SECTION.
              3) If any later steps (e.g., callers in Form1.cs) must reference Class2 instead of Class1, list them under RELATED_SUBSEQUENT_STEPS and specify the exact change in STEP_FEEDBACK.
            - REMOVING A CHANGE: Put the obsolete step number(s) under CANCEL_STEPS (and update UPDATED_CONTRACT_SUMMARY so the removed item is no longer required).
            - MODIFYING AN EXISTING STEP IN PLACE: Set EARLIEST_FAILED_STEP to that step, list affected later steps under RELATED_SUBSEQUENT_STEPS, and write explicit instructions in STEP_FEEDBACK.
            - ADDING BRAND-NEW FUNCTIONALITY WITHOUT TOUCHING EXISTING STEPS: Set CANCEL_STEPS: NONE, EARLIEST_FAILED_STEP: 0, and emit EXTRA_TASKS.
            - NEVER request whole-file reverts. Unaffected earlier steps are preserved untouched automatically.
            - Update UPDATED_CONTRACT_SUMMARY whenever LATEST USER GUIDANCE changes architecture/placement so future verification checks align with your revised plan.
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <concise delta plan applying LATEST USER GUIDANCE onto current live changes>
            CANCEL_STEPS: <comma-separated executed step integers to revert and drop permanently, or NONE>
            EARLIEST_FAILED_STEP: <earliest non-canceled executed step integer to revert and re-execute, or 0>
            RELATED_SUBSEQUENT_STEPS: <comma-separated later step integers that need re-execution after the change, or NONE>
            UPDATED_EXACT_NAMES: <comma-separated any new/renamed identifiers, or NONE>
            UPDATED_CONTRACT_SUMMARY: <updated concise contract summary reflecting LATEST USER GUIDANCE, or NONE>
            FIX_SUMMARY: <concise summary of changes needed for LATEST USER GUIDANCE>
            STEP_FEEDBACK:
            - STEP <n>: <exact adjustment needed when re-executing step n>
            (or NONE)
            EXTRA_TASKS:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|CLASS|ENUM|SECTION|FILE> | TARGET: <ExactCSharpSymbol> | ANCHOR: <exact #region/using/statement marker or NONE> | DEPS: <comma-separated File.cs::SymbolName or NONE> | GOAL: <complete explicit edit>
            (or NONE)
            """;

        StringBuilder baseUserPrompt = new StringBuilder();
        baseUserPrompt.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES PRIOR PLAN & CONTRACT) ===\n")
                      .append(activeFeedback).append("\n\n");
        if (!latestUserFeedback.equals(activeFeedback) && !latestUserFeedback.isBlank()) {
            baseUserPrompt.append("=== PRIOR USER GUIDANCE IN THIS STAGE ===\n").append(latestUserFeedback).append("\n\n");
        }
        if (verifierFindings != null && !verifierFindings.isBlank()) {
            baseUserPrompt.append("=== VERIFIER FINDINGS ===\n").append(verifierFindings).append("\n\n");
        }
        if (!workspaceFiles.isEmpty()) {
            baseUserPrompt.append("=== AVAILABLE WORKSPACE .CS FILES ===\n")
                          .append(String.join(", ", workspaceFiles)).append("\n\n");
        }
        baseUserPrompt.append("=== CURRENTLY APPLIED STEPS ON DISK (NUMBERED) ===\n").append(stepLog).append("\n");
        baseUserPrompt.append("=== CURRENT SHARED CONTRACT (UPDATE IF GUIDANCE CHANGES IT) ===\n")
                      .append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                      .append("CONTRACT_SUMMARY: ").append(contract.summary()).append("\n\n");
        String manifestExcerpt = formatManifestForTrackedFiles(workingManifest, trackedFiles, activeMaxReferenceContextChars);
        if (!manifestExcerpt.isBlank()) {
            baseUserPrompt.append("=== REFERENCE: RELEVANT ITEMS ===\n").append(manifestExcerpt).append("\n\n");
        }

        String chosenPrompt;
        if (hunkChunks.isEmpty()) {
            chosenPrompt = baseUserPrompt + "=== CURRENT LIVE DIFFS ===\n(No diffs on disk yet)";
        } else if (hunkChunks.size() == 1
                && !llamaClient.wouldExceedContextBudget(sysPrompt, baseUserPrompt + "=== CURRENT LIVE DIFFS ===\n" + hunkChunks.get(0))) {
            chosenPrompt = baseUserPrompt + "=== CURRENT LIVE DIFFS ===\n" + hunkChunks.get(0);
        } else {
            System.out.printf("  [Phase 2 Feedback Planner] Diffs span %d hunk-aligned chunk(s); analyzing per chunk...%n",
                    hunkChunks.size());
            String chunkNotes = analyzeDiffChunksForUserGuidance(activeFeedback, stepLog.toString(), hunkChunks);
            chosenPrompt = baseUserPrompt + "=== HUNK-BY-HUNK IMPACT ANALYSIS OF CURRENT LIVE DIFFS ===\n" + chunkNotes;
        }

        String response;
        try {
            response = llamaClient.chatCompletion(sysPrompt, chosenPrompt);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            String chunkNotes = analyzeDiffChunksForUserGuidance(activeFeedback, stepLog.toString(), hunkChunks);
            response = llamaClient.chatCompletion(sysPrompt,
                    baseUserPrompt + "=== HUNK-BY-HUNK IMPACT ANALYSIS OF CURRENT LIVE DIFFS ===\n" + chunkNotes);
        }

        HolisticVerifyResult parsed = parseVerifyResponse(response, nextStepNumber);

        Set<Integer> cancelSteps = new LinkedHashSet<>(parsed.cancelSteps());
        int earliest = parsed.earliestFailedStep();
        Set<Integer> related = new LinkedHashSet<>(parsed.relatedSubsequentSteps());
        Map<Integer, String> stepFb = new LinkedHashMap<>(parsed.perStepFeedback());
        List<PlanStage.PlannedTask> extra = new ArrayList<>(parsed.extraTasks());
        String fixSummary = parsed.fixSummary().isBlank() ? activeFeedback : parsed.fixSummary();

        if (cancelSteps.isEmpty() && earliest <= 0 && stepFb.isEmpty() && extra.isEmpty()) {
            String fbLower = activeFeedback.toLowerCase(Locale.ROOT);

            for (String wsFile : workspaceFiles) {
                String stem = stripLastExtension(wsFile).toLowerCase(Locale.ROOT);
                boolean mentioned = fbLower.contains(wsFile.toLowerCase(Locale.ROOT))
                        || (stem.length() >= 3 && Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(stem) + "(?![A-Za-z0-9_])").matcher(activeFeedback).find());
                boolean alreadyEdited = executedByStep.values().stream().anyMatch(r -> r.file().equalsIgnoreCase(wsFile));
                if (mentioned && !alreadyEdited) {
                    extra.add(new PlanStage.PlannedTask(
                            nextStepNumber, DiffAndPatchManager.ActionType.MODIFY, wsFile, "CLASS",
                            stripLastExtension(wsFile).replaceAll("(?i)\\.designer$", ""),
                            "", Collections.emptyList(), "Apply user feedback: " + activeFeedback));
                    break;
                }
            }

            if (extra.isEmpty()) {
                for (ExecutedStepRecord rec : executedByStep.values()) {
                    if (fbLower.contains(rec.file().toLowerCase(Locale.ROOT))
                            || fbLower.contains(rec.targetName().toLowerCase(Locale.ROOT))) {
                        earliest = rec.stepNumber();
                        stepFb.put(earliest, "Apply user feedback: " + activeFeedback);
                        break;
                    }
                }
            }
            if (extra.isEmpty() && earliest <= 0 && !executedByStep.isEmpty()) {
                earliest = executedByStep.keySet().iterator().next();
                stepFb.put(earliest, "Apply user feedback: " + activeFeedback);
            }
        }

        return new RecoveryPlan(
                cancelSteps, earliest, related, stepFb,
                parsed.updatedExactNames(), parsed.updatedContractSummary(),
                extra, fixSummary);
    }

    private String analyzeDiffChunksForUserGuidance(
            String activeFeedback,
            String stepLog,
            List<String> hunkChunks) {
        String chunkSysPrompt = """
            Inspect this hunk-aligned chunk of current live diffs against LATEST USER GUIDANCE.
            Identify concisely which files, symbols, or step numbers in this chunk are affected by LATEST USER GUIDANCE (should be canceled/removed, modified, or referenced when moving code), or output `NO_IMPACT`.
            Keep output compact bullet points. No thinking steps.
            """;

        StringBuilder combined = new StringBuilder();
        for (int i = 0; i < hunkChunks.size(); i++) {
            String chunkPrompt = "=== LATEST USER GUIDANCE ===\n" + activeFeedback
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

    private HolisticVerifyResult parseVerifyResponse(String response, int nextStepNumber) {
        String normalized = PlanStage.stripMarkdownLabels(response);
        String verdict = extractField(normalized, "VERDICT:").toUpperCase(Locale.ROOT);
        boolean passed = verdict.contains("PASSED") && !verdict.contains("FAILED");

        Set<Integer> cancelSteps = parseIntSet(extractField(normalized, "CANCEL_STEPS:"));
        int earliestFailed = parseFirstPositiveInt(extractField(normalized, "EARLIEST_FAILED_STEP:"));
        Set<Integer> relatedSteps = parseIntSet(extractField(normalized, "RELATED_SUBSEQUENT_STEPS:"));
        String updatedNames = extractField(normalized, "UPDATED_EXACT_NAMES:");
        String updatedContractSummary = extractSectionBounded(normalized, "UPDATED_CONTRACT_SUMMARY:",
                List.of("FIX_SUMMARY:", "STEP_FEEDBACK:", "EXTRA_TASKS:", "VERIFICATION_SUMMARY:"));

        String fixSummary = extractSectionBounded(normalized, "FIX_SUMMARY:",
                List.of("STEP_FEEDBACK:", "EXTRA_TASKS:", "VERIFICATION_SUMMARY:"));
        String stepFeedbackBlock = extractSectionBounded(normalized, "STEP_FEEDBACK:",
                List.of("EXTRA_TASKS:", "VERIFICATION_SUMMARY:"));
        String extraTasksBlock = extractSectionBounded(normalized, "EXTRA_TASKS:",
                List.of("VERIFICATION_SUMMARY:"));
        String summary = extractBlockAfter(normalized, "VERIFICATION_SUMMARY:");

        Map<Integer, String> perStepFeedback = parseStepFeedbackBlock(stepFeedbackBlock);
        List<PlanStage.PlannedTask> extraTasks = passed
                ? Collections.emptyList()
                : PlanStage.parsePlannedTasks(extraTasksBlock, nextStepNumber);

        return new HolisticVerifyResult(
                passed,
                passed ? Collections.emptySet() : cancelSteps,
                passed ? 0 : earliestFailed,
                passed ? Collections.emptySet() : relatedSteps,
                passed ? Collections.emptyMap() : perStepFeedback,
                updatedNames,
                updatedContractSummary,
                extraTasks,
                fixSummary,
                summary);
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

    private int parseFirstPositiveInt(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        Matcher m = Pattern.compile("(\\d+)").matcher(raw);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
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

    private String collectPerStepDiffs(Map<Integer, ExecutedStepRecord> executedByStep) {
        StringBuilder sb = new StringBuilder();
        for (ExecutedStepRecord rec : executedByStep.values()) {
            if (rec.stepDiff() == null || rec.stepDiff().isBlank()) continue;
            sb.append(String.format("--- STEP %d [%s] %s :: %s ---%n%s%n%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(), rec.stepDiff()));
        }
        return sb.toString().trim();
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

    private String collectFormattedFileDiffs(Set<Path> trackedFiles) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (var entry : collectFileDiffMap(trackedFiles).entrySet()) {
            sb.append("=== CUMULATIVE DIFF: ").append(entry.getKey()).append(" ===\n")
              .append(entry.getValue()).append("\n\n");
        }
        return sb.toString().trim();
    }

    private String verifyDiffsInBatches(
            String fullUnderstanding,
            PlanStage.SharedContract contract,
            Set<Path> trackedFiles,
            String latestUserFeedback) throws IOException {

        Map<String, String> fileDiffs = collectFileDiffMap(trackedFiles);
        List<String> batches = DiffAndPatchManager.chunkDiffsByHunkBoundary(
                fileDiffs, Math.max(1000, limits.getMaxVerifyChunkChars()));

        if (batches.isEmpty()) {
            return "(No diffs to verify)";
        }

        String batchSysPrompt = """
            Inspect this hunk-aligned batch of cumulative C# file diffs following this strict precedence:
            1) USER FEEDBACK (if present) > 2) USER-APPROVED SHARED CONTRACT > 3) ORIGINAL APPROVED UNDERSTANDING.
            Remember these are partial diff hunks (unchanged surrounding code already exists on disk).
            Report ONLY concrete, directly visible defects (syntax errors, EXACT_NAMES mismatches, missing requirements) or confirm the batch is valid.
            Output concise bullet points naming exact files and symbols.
            """;

        StringBuilder findings = new StringBuilder();
        for (int i = 0; i < batches.size(); i++) {
            System.out.printf("  [Phase 2] Verifying hunk-aligned diff batch %d/%d (think)...%n", i + 1, batches.size());
            StringBuilder batchPrompt = new StringBuilder();
            if (latestUserFeedback != null && !latestUserFeedback.isBlank()) {
                batchPrompt.append("=== 1. USER FEEDBACK (HIGHEST PRIORITY) ===\n")
                           .append(latestUserFeedback).append("\n\n");
            }
            batchPrompt.append("=== 2. USER-APPROVED SHARED CONTRACT ===\nEXACT_NAMES: ").append(contract.exactNames())
                       .append("\nCONTRACT_SUMMARY: ").append(contract.summary()).append("\n\n")
                       .append("=== 3. ORIGINAL APPROVED UNDERSTANDING (SUBORDINATE TO 1 & 2) ===\n")
                       .append(fullUnderstanding).append("\n\n")
                       .append("=== DIFF BATCH ").append(i + 1).append("/").append(batches.size()).append(" ===\n")
                       .append(batches.get(i));

            String batchOut = llamaClient.chatCompletion(batchSysPrompt, batchPrompt.toString());
            findings.append("--- Batch ").append(i + 1).append(" ---\n").append(batchOut.trim()).append("\n\n");
        }
        return findings.toString().trim();
    }

    @Override
    protected Outcome handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        if (!activeTrackedFiles.isEmpty() && hasActiveDiffs(activeTrackedFiles)) {
            diffManager.rollback(activeTrackedFiles);
            activeTrackedFiles.clear();
        }
        // Stage-local only: reduce in-memory ceilings without mutating limits or limits.txt
        this.activeMaxInspectChunkLines = Math.max(20, limits.getMaxInspectChunkLines() >> splitDepth);
        this.activeMaxReadOnlyPaddingLines = Math.max(0, limits.getMaxExecuteReadOnlyPaddingLines() >> splitDepth);
        this.activeMaxReferenceContextChars = Math.max(800, limits.getMaxReferenceContextChars() >> splitDepth);
        this.activeMaxDepSnippetLines = Math.max(8, limits.getMaxDepSnippetLines() >> splitDepth);
        this.activeMaxFeedbackContextChars = Math.max(600, limits.getMaxFeedbackContextChars() >> splitDepth);
        this.activeMaxLandmarksPerChunk = Math.max(10, limits.getMaxLandmarksPerChunk() >> splitDepth);
        System.out.printf("  [Stage 4 Split Recovery] slice=%d lines, pad=%d, refChars=%d, depLines=%d, fbChars=%d, landmarks=%d.%n",
                activeMaxInspectChunkLines, activeMaxReadOnlyPaddingLines, activeMaxReferenceContextChars,
                activeMaxDepSnippetLines, activeMaxFeedbackContextChars, activeMaxLandmarksPerChunk);
        return runStageLogic(input);
    }

    // =========================================================================
    // SUMMARY, FINGERPRINT & PRE-WRITE GUARD HELPERS
    // =========================================================================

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

    private String buildFailureSignature(HolisticVerifyResult verify) {
        StringBuilder sb = new StringBuilder();
        sb.append("C=").append(verify.cancelSteps())
          .append("|E=").append(verify.earliestFailedStep())
          .append("|R=").append(verify.relatedSubsequentSteps())
          .append("|F=").append(verify.fixSummary() == null ? "" : verify.fixSummary().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim());
        for (PlanStage.PlannedTask t : verify.extraTasks()) {
            sb.append('|').append(t.suggestedAction()).append(':').append(t.file()).append(':').append(t.targetName());
        }
        return sb.toString();
    }

    private String formatFinalBulletSummary(
            PlanStage.SharedContract contract,
            Map<Integer, ExecutedStepRecord> executedByStep,
            String verifySummary) {
        StringBuilder sb = new StringBuilder();
        sb.append("Verification: ").append(verifySummary.isBlank() ? "PASSED" : verifySummary).append("\n");
        if (!contract.exactNames().isBlank() && !contract.exactNames().equalsIgnoreCase("NONE")) {
            sb.append("Contract Symbols: ").append(contract.exactNames()).append("\n");
        }
        sb.append("\nChanges Applied:\n");
        for (ExecutedStepRecord rec : executedByStep.values()) {
            if ("NO_CHANGE_NEEDED".equals(rec.actionLabel())) continue;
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

    private String stripLeakedLineNumberPrefixes(String code, int totalFileLines) {
        if (code == null || code.isEmpty()) return "";
        String[] lines = code.split("\\r?\\n", -1);
        int maxPlausibleLine = Math.max(500, totalFileLines + 150);
        String prevNonBlankTrimmed = "";

        StringBuilder sb = new StringBuilder(code.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher m = LEAKED_LINE_NUM_PATTERN.matcher(line);
            if (m.matches() && !prevNonBlankTrimmed.endsWith("?")) {
                try {
                    int num = Integer.parseInt(m.group(1));
                    if (num >= 1 && num <= maxPlausibleLine) {
                        line = m.group(3);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            sb.append(line);
            if (i < lines.length - 1) sb.append('\n');
            if (!line.isBlank()) {
                prevNonBlankTrimmed = line.trim();
            }
        }
        return sb.toString();
    }

    private String alignIndentation(
            List<String> allFileLines,
            DiffAndPatchManager.ActionType action,
            int startLine,
            int endLine,
            String oldSlice,
            String code) {
        if (code == null || code.isBlank() || allFileLines == null || allFileLines.isEmpty()) {
            return code;
        }

        String targetIndent = resolveTargetIndent(allFileLines, action, startLine, endLine, oldSlice);
        if (targetIndent == null) {
            return code;
        }

        String[] lines = code.split("\\r?\\n", -1);
        int minIndentLen = Integer.MAX_VALUE;
        for (String l : lines) {
            if (l.isBlank()) continue;
            int len = leadingWhitespaceLength(l);
            if (len < minIndentLen) {
                minIndentLen = len;
            }
        }
        if (minIndentLen == Integer.MAX_VALUE) {
            return code;
        }

        boolean alreadyMatches = true;
        for (String l : lines) {
            if (l.isBlank()) continue;
            if (leadingWhitespaceLength(l) == minIndentLen) {
                if (!l.startsWith(targetIndent) || leadingWhitespaceLength(l) != targetIndent.length()) {
                    alreadyMatches = false;
                }
                break;
            }
        }
        if (alreadyMatches) {
            return code;
        }

        StringBuilder sb = new StringBuilder(code.length() + lines.length * targetIndent.length());
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (l.isBlank()) {
                sb.append("");
            } else {
                String remainder = l.substring(Math.min(minIndentLen, l.length()));
                sb.append(targetIndent).append(remainder);
            }
            if (i < lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    private String resolveTargetIndent(
            List<String> allFileLines,
            DiffAndPatchManager.ActionType action,
            int startLine,
            int endLine,
            String oldSlice) {
        if (action == DiffAndPatchManager.ActionType.MODIFY && oldSlice != null && !oldSlice.isBlank()) {
            String minWs = null;
            for (String l : oldSlice.split("\\r?\\n", -1)) {
                if (l.isBlank()) continue;
                String ws = leadingWhitespace(l);
                if (minWs == null || ws.length() < minWs.length()) {
                    minWs = ws;
                }
            }
            return minWs;
        }

        int n = allFileLines.size();
        if (action == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
            int idx = Math.max(0, Math.min(startLine - 1, n - 1));
            String anchor = findNearestNonBlankLine(allFileLines, idx, true);
            if (anchor == null) return "";
            String ws = leadingWhitespace(anchor);
            if (anchor.trim().equals("}")) {
                return ws + detectIndentUnit(allFileLines);
            }
            return ws;
        }

        if (action == DiffAndPatchManager.ActionType.INSERT_AFTER) {
            int idx = Math.max(0, Math.min(endLine - 1, n - 1));
            String anchor = findNearestNonBlankLine(allFileLines, idx, false);
            if (anchor == null) return "";
            String ws = leadingWhitespace(anchor);
            String trimmed = anchor.trim();
            if (trimmed.endsWith("{")) {
                return ws + detectIndentUnit(allFileLines);
            }
            return ws;
        }

        return null;
    }

    private String findNearestNonBlankLine(List<String> lines, int startIdx, boolean preferForward) {
        int n = lines.size();
        if (startIdx >= 0 && startIdx < n && !lines.get(startIdx).isBlank()) {
            return lines.get(startIdx);
        }
        for (int offset = 1; offset < n; offset++) {
            int first = preferForward ? startIdx + offset : startIdx - offset;
            int second = preferForward ? startIdx - offset : startIdx + offset;
            if (first >= 0 && first < n && !lines.get(first).isBlank()) return lines.get(first);
            if (second >= 0 && second < n && !lines.get(second).isBlank()) return lines.get(second);
        }
        return null;
    }

    private String detectIndentUnit(List<String> lines) {
        for (String l : lines) {
            if (l.startsWith("\t")) return "\t";
        }
        return "    ";
    }

    private int leadingWhitespaceLength(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        return i;
    }

    private String leadingWhitespace(String line) {
        return line.substring(0, leadingWhitespaceLength(line));
    }

    private Optional<Integer> resolveSmartInsertionAnchor(Path csFile, String targetType) {
        if (csFile == null || !Files.exists(csFile)) return Optional.empty();
        try {
            CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
            if (parsed.classes().isEmpty()) return Optional.empty();

            String stem = stripLastExtension(csFile.getFileName().toString())
                    .replaceAll("(?i)\\.designer$", "");
            CsStructuralParser.ParsedClass primary = parsed.classes().get(0);
            for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                if (cls.name().equalsIgnoreCase(stem)) {
                    primary = cls;
                    break;
                }
            }

            String typeUpper = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
            if (typeUpper.contains("VAR") || typeUpper.contains("FIELD")) {
                if (!primary.variables().isEmpty()) {
                    return Optional.of(primary.variables().get(primary.variables().size() - 1).line());
                }
                return Optional.of(Math.min(primary.startLine() + 1, primary.endLine()));
            }
            if (typeUpper.contains("ENUM")) {
                if (!primary.enums().isEmpty()) {
                    return Optional.of(primary.enums().get(primary.enums().size() - 1).endLine());
                }
                return Optional.of(Math.max(primary.startLine(), primary.endLine() - 1));
            }
            if (!primary.functions().isEmpty()) {
                return Optional.of(primary.functions().get(primary.functions().size() - 1).endLine());
            }
            return Optional.of(Math.max(primary.startLine(), primary.endLine() - 1));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private String buildMultiItemReferenceContext(
            PlanStage.PlannedTask task,
            String workingManifest,
            Map<Integer, ExecutedStepRecord> executedByStep) throws IOException {

        StringBuilder sb = new StringBuilder();
        int budget = activeMaxReferenceContextChars;

        StringBuilder earlierSb = new StringBuilder();
        for (ExecutedStepRecord rec : executedByStep.values()) {
            if (rec.stepNumber() == task.stepNumber()) continue;
            if ("NO_CHANGE_NEEDED".equals(rec.actionLabel())) continue;
            earlierSb.append(String.format("- Step %d [%s] %s :: %s (Lines %d-%d) | SIGNATURES: %s | %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.implementedSignatures(), rec.summaryBullet()));
        }
        if (!earlierSb.isEmpty()) {
            String block = "Currently Applied Steps on Disk (live signatures):\n" + earlierSb + "\n";
            if (sb.length() + block.length() <= budget) {
                sb.append(block);
            }
        }

        if (!task.dependencies().isEmpty()) {
            StringBuilder depSb = new StringBuilder("Referenced Symbols (DEPS):\n");
            for (String dep : task.dependencies()) {
                String depFile = task.file();
                String depSymbol = dep;
                if (dep.contains("::")) {
                    String[] parts = dep.split("::", 2);
                    depFile = ensureCsExtension(parts[0].trim());
                    depSymbol = parts[1].trim();
                } else if (dep.toLowerCase(Locale.ROOT).endsWith(".cs")) {
                    depFile = dep.trim();
                    depSymbol = stripLastExtension(depFile);
                }

                Path depPath = workspaceDir.resolve(depFile).toAbsolutePath().normalize();
                if (!Files.exists(depPath)) continue;

                Optional<DiffAndPatchManager.LiveLineSpan> span =
                        DiffAndPatchManager.resolveLiveSymbolSpan(depPath, "", depSymbol, task.goal());
                if (span.isEmpty()) {
                    span = findManifestSpanForSymbol(workingManifest, depFile, depSymbol);
                }

                String entryText;
                if (span.isPresent()) {
                    int s = span.get().startLine();
                    int e = span.get().endLine();
                    if ((e - s + 1) <= activeMaxDepSnippetLines) {
                        entryText = String.format("[%s :: %s (Lines %d-%d)]\n%s\n",
                                depFile, depSymbol, s, e, readNumberedLinesSlice(depPath, s, e));
                    } else {
                        String excerpt = findManifestSummaryExcerpt(workingManifest, depFile, depSymbol);
                        int headLen = Math.max(6, Math.min(12, activeMaxDepSnippetLines / 2));
                        String head = readNumberedLinesSlice(depPath, s, Math.min(e, s + headLen - 1));
                        entryText = String.format("[%s :: %s (Lines %d-%d)]%s\n%s\n",
                                depFile, depSymbol, s, e,
                                excerpt.isBlank() ? "" : " Summary: " + excerpt, head);
                    }
                } else {
                    String excerpt = findManifestSummaryExcerpt(workingManifest, depFile, depSymbol);
                    if (excerpt.isBlank()) continue;
                    entryText = String.format("[%s :: %s] Summary: %s\n", depFile, depSymbol, excerpt);
                }

                if (sb.length() + depSb.length() + entryText.length() <= budget) {
                    depSb.append(entryText);
                }
            }
            if (depSb.length() > "Referenced Symbols (DEPS):\n".length()) {
                sb.append(depSb).append("\n");
            }
        }

        if (workingManifest != null && !workingManifest.isBlank()) {
            StringBuilder sameFileSb = new StringBuilder("Other Relevant Items in " + task.file() + ":\n");
            Pattern p = Pattern.compile("(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*[^|]+\\|\\s*NAME:\\s*([^|]+)\\|");
            int added = 0;
            for (String line : workingManifest.split("\\r?\\n")) {
                String trimmed = line.trim();
                Matcher m = p.matcher(trimmed);
                if (!m.find()) continue;
                String f = ensureCsExtension(m.group(1).trim());
                String name = m.group(2).trim();
                if (!f.equalsIgnoreCase(task.file()) || name.equalsIgnoreCase(task.targetName())) continue;
                String compact = trimmed.length() > 220 ? trimmed.substring(0, 220) + "..." : trimmed;
                if (sb.length() + sameFileSb.length() + compact.length() + 1 > budget) break;
                sameFileSb.append(compact).append("\n");
                added++;
            }
            if (added > 0) {
                sb.append(sameFileSb);
            }
        }

        return sb.toString().trim();
    }

    private Optional<DiffAndPatchManager.LiveLineSpan> findManifestSpanForSymbol(
            String manifest, String fileName, String targetName) {
        if (manifest == null || manifest.isBlank()) return Optional.empty();
        String targetLower = targetName.toLowerCase(Locale.ROOT);
        Pattern p = Pattern.compile("(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*[^|]+\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?");
        for (String line : manifest.split("\\r?\\n")) {
            Matcher m = p.matcher(line.trim());
            if (m.find() && ensureCsExtension(m.group(1).trim()).equalsIgnoreCase(fileName)) {
                String name = m.group(2).trim().toLowerCase(Locale.ROOT);
                if (name.equals(targetLower) || name.contains(targetLower) || targetLower.contains(name)) {
                    int s = Integer.parseInt(m.group(3));
                    int e = m.group(4) != null ? Integer.parseInt(m.group(4)) : s;
                    return Optional.of(new DiffAndPatchManager.LiveLineSpan(Math.min(s, e), Math.max(s, e)));
                }
            }
        }
        return Optional.empty();
    }

    private String findManifestSummaryExcerpt(String manifest, String fileName, String targetName) {
        if (manifest == null || manifest.isBlank()) return "";
        String targetLower = targetName.toLowerCase(Locale.ROOT);
        Pattern p = Pattern.compile("(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*[^|]+\\|\\s*NAME:\\s*([^|]+)\\|.*SUMMARY_EXCERPT:\\s*(.+)");
        for (String line : manifest.split("\\r?\\n")) {
            Matcher m = p.matcher(line.trim());
            if (m.find() && ensureCsExtension(m.group(1).trim()).equalsIgnoreCase(fileName)) {
                String name = m.group(2).trim().toLowerCase(Locale.ROOT);
                if (name.equals(targetLower) || name.contains(targetLower) || targetLower.contains(name)) {
                    return m.group(3).trim();
                }
            }
        }
        return "";
    }

    private DiffAndPatchManager.ActionType parseActionField(String response, DiffAndPatchManager.ActionType fallback) {
        String raw = extractField(response, "ACTION:").toUpperCase(Locale.ROOT);
        for (DiffAndPatchManager.ActionType type : DiffAndPatchManager.ActionType.values()) {
            if (raw.contains(type.name())) {
                return type;
            }
        }
        return fallback;
    }

    private int[] parseLinesField(String response, int fallbackStart, int fallbackEnd) {
        String raw = extractField(response, "LINES:");
        Matcher m = Pattern.compile("(\\d+)(?:\\s*-\\s*(\\d+))?").matcher(raw);
        if (m.find()) {
            int s = Integer.parseInt(m.group(1));
            int e = m.group(2) != null ? Integer.parseInt(m.group(2)) : s;
            return new int[]{Math.min(s, e), Math.max(s, e)};
        }
        return new int[]{fallbackStart, fallbackEnd};
    }

    private ExtractedCodeResult extractGeneratedCodeBlockDetailed(String response) {
        if (response == null || response.isBlank()) {
            return new ExtractedCodeResult("", "missing_markers");
        }
        boolean foundContainer = false;
        String extracted = "";

        Pattern markerPat = Pattern.compile(
                "(?ms)^[ \\t]*MODIFIED_CODE_START[ \\t]*\\r?\\n(.*?)[ \\t]*MODIFIED_CODE_END[ \\t]*$");
        Matcher mm = markerPat.matcher(response);
        while (mm.find()) {
            foundContainer = true;
            extracted = mm.group(1);
        }

        if (!foundContainer) {
            int startIdx = response.lastIndexOf("MODIFIED_CODE_START");
            int endIdx = response.lastIndexOf("MODIFIED_CODE_END");
            if (startIdx != -1 && endIdx > startIdx) {
                foundContainer = true;
                extracted = response.substring(startIdx + "MODIFIED_CODE_START".length(), endIdx);
            }
        }

        if (!foundContainer) {
            Pattern fencePat = Pattern.compile(
                    "(?s)```(?:csharp|cs|c#)?[ \\t]*\\r?\\n(.*?)```", Pattern.CASE_INSENSITIVE);
            Matcher fm = fencePat.matcher(response);
            while (fm.find()) {
                foundContainer = true;
                extracted = fm.group(1);
            }
        }

        if (!foundContainer) {
            return new ExtractedCodeResult("", "missing_markers");
        }

        String cleaned = extracted.replaceFirst("(?s)^\\s*```(?:csharp|cs|c#)?[ \\t]*\\r?\\n", "");
        cleaned = cleaned.replaceFirst("(?s)\\r?\\n[ \\t]*```\\s*$", "");
        cleaned = cleaned.replaceFirst("^[\\r\\n]+", "").replaceFirst("[\\r\\n]+$", "");
        if (cleaned.isBlank()) {
            return new ExtractedCodeResult("", "empty_block");
        }
        return new ExtractedCodeResult(cleaned, "");
    }

    private boolean containsPlaceholderComment(String code) {
        if (code == null || code.isEmpty()) return false;
        Pattern placeholderPat = Pattern.compile(
                "(?i)(?://|/\\*)\\s*(?:\\.{3}|…|existing\\s+code|rest\\s+of\\s+|unchanged|omitted|same\\s+as\\s+before)");
        return placeholderPat.matcher(code).find();
    }

    private Set<String> extractNormalizedComments(String code) {
        Set<String> comments = new HashSet<>();
        if (code == null || code.isEmpty()) return comments;
        int i = 0, n = code.length();
        while (i < n) {
            char c = code.charAt(i);
            char next = (i + 1 < n) ? code.charAt(i + 1) : '\0';
            char next2 = (i + 2 < n) ? code.charAt(i + 2) : '\0';
            if (c == '/' && next == '/') {
                int start = i;
                while (i < n && code.charAt(i) != '\n' && code.charAt(i) != '\r') i++;
                comments.add(code.substring(start, i).trim());
            } else if (c == '/' && next == '*') {
                int start = i;
                i += 2;
                while (i < n && !(code.charAt(i) == '*' && (i + 1 < n && code.charAt(i + 1) == '/'))) i++;
                if (i + 1 < n) i += 2;
                comments.add(code.substring(start, i).trim());
            } else if ((c == '@' && next == '"') || ((c == '@' && next == '$' || c == '$' && next == '@') && next2 == '"')) {
                i += (c == '@' && next == '"') ? 2 : 3;
                while (i < n) {
                    if (code.charAt(i) == '"' && (i + 1 < n && code.charAt(i + 1) == '"')) i += 2;
                    else if (code.charAt(i) == '"') { i++; break; }
                    else i++;
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < n && code.charAt(i) != quote) {
                    if (code.charAt(i) == '\\' && i + 1 < n) i += 2;
                    else i++;
                }
                if (i < n) i++;
            } else {
                i++;
            }
        }
        return comments;
    }

    private String stripOnlyAddedCSharpComments(String oldSlice, String newCode) {
        if (newCode == null || newCode.isEmpty()) return "";
        Set<String> existingComments = extractNormalizedComments(oldSlice);
        StringBuilder sb = new StringBuilder(newCode.length());
        int i = 0, n = newCode.length();

        while (i < n) {
            char c = newCode.charAt(i);
            char next = (i + 1 < n) ? newCode.charAt(i + 1) : '\0';
            char next2 = (i + 2 < n) ? newCode.charAt(i + 2) : '\0';

            if (c == '/' && next == '/') {
                int start = i;
                while (i < n && newCode.charAt(i) != '\n' && newCode.charAt(i) != '\r') i++;
                String rawComment = newCode.substring(start, i);
                if (existingComments.contains(rawComment.trim())) {
                    sb.append(rawComment);
                }
            } else if (c == '/' && next == '*') {
                int start = i;
                i += 2;
                while (i < n && !(newCode.charAt(i) == '*' && (i + 1 < n && newCode.charAt(i + 1) == '/'))) i++;
                if (i + 1 < n) i += 2;
                String rawComment = newCode.substring(start, i);
                if (existingComments.contains(rawComment.trim())) {
                    sb.append(rawComment);
                } else {
                    for (int k = 0; k < rawComment.length(); k++) {
                        char ch = rawComment.charAt(k);
                        if (ch == '\n' || ch == '\r') sb.append(ch);
                    }
                }
            } else if ((c == '@' && next == '"') || ((c == '@' && next == '$' || c == '$' && next == '@') && next2 == '"')) {
                if (c == '@' && next == '"') {
                    sb.append(c).append(next);
                    i += 2;
                } else {
                    sb.append(c).append(next).append(next2);
                    i += 3;
                }
                while (i < n) {
                    if (newCode.charAt(i) == '"' && (i + 1 < n && newCode.charAt(i + 1) == '"')) {
                        sb.append("\"\"");
                        i += 2;
                    } else if (newCode.charAt(i) == '"') {
                        sb.append('"');
                        i++;
                        break;
                    } else {
                        sb.append(newCode.charAt(i));
                        i++;
                    }
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                sb.append(c);
                i++;
                while (i < n && newCode.charAt(i) != quote) {
                    if (newCode.charAt(i) == '\\' && i + 1 < n) {
                        sb.append(newCode.charAt(i)).append(newCode.charAt(i + 1));
                        i += 2;
                    } else {
                        sb.append(newCode.charAt(i));
                        i++;
                    }
                }
                if (i < n) {
                    sb.append(newCode.charAt(i));
                    i++;
                }
            } else {
                sb.append(c);
                i++;
            }
        }

        String[] origLines = newCode.split("\\r?\\n", -1);
        String[] strippedLines = sb.toString().split("\\r?\\n", -1);
        if (origLines.length != strippedLines.length) {
            return sb.toString().trim();
        }

        List<String> kept = new ArrayList<>(strippedLines.length);
        for (int idx = 0; idx < strippedLines.length; idx++) {
            if (!origLines[idx].isBlank() && strippedLines[idx].isBlank()) {
                continue;
            }
            kept.add(strippedLines[idx].stripTrailing());
        }
        return String.join("\n", kept);
    }

    private boolean hasBalancedBraces(DiffAndPatchManager.ActionType actionType, String oldSlice, String newSlice) {
        String maskedNew = CsStructuralParser.maskCommentsAndStrings(newSlice);
        long newDiff = maskedNew.chars().filter(c -> c == '{').count() - maskedNew.chars().filter(c -> c == '}').count();
        if (actionType == DiffAndPatchManager.ActionType.MODIFY) {
            String maskedOld = CsStructuralParser.maskCommentsAndStrings(oldSlice);
            long oldDiff = maskedOld.chars().filter(c -> c == '{').count() - maskedOld.chars().filter(c -> c == '}').count();
            return oldDiff == newDiff;
        }
        return newDiff == 0;
    }

    private String describeBraceImbalance(DiffAndPatchManager.ActionType actionType, String oldSlice, String newSlice) {
        String maskedNew = CsStructuralParser.maskCommentsAndStrings(newSlice);
        long newOpen = maskedNew.chars().filter(c -> c == '{').count();
        long newClose = maskedNew.chars().filter(c -> c == '}').count();
        long expectedDiff = 0;
        if (actionType == DiffAndPatchManager.ActionType.MODIFY) {
            String maskedOld = CsStructuralParser.maskCommentsAndStrings(oldSlice);
            expectedDiff = maskedOld.chars().filter(c -> c == '{').count() - maskedOld.chars().filter(c -> c == '}').count();
        }
        return String.format("Syntax Error: Brace mismatch (%d '{' vs %d '}', net %+d; expected %+d).",
                newOpen, newClose, newOpen - newClose, expectedDiff);
    }

    private String buildDeterministicOutline(Path filePath, int startLine, int endLine) throws IOException {
        if (filePath == null || !Files.exists(filePath)) return "File not found.";
        List<String> allLines = Files.readAllLines(filePath);
        if (allLines.isEmpty()) return "File is empty.";
        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));

        List<String> landmarks = new ArrayList<>();
        try {
            CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(filePath);
            for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                collectOutlineStructures(cls, boundedStart, boundedEnd, landmarks, "");
            }
        } catch (Exception ignored) {
        }

        for (String lm : DiffAndPatchManager.extractAllSectionLandmarks(filePath, boundedStart, boundedEnd)) {
            landmarks.add("- " + lm);
        }

        List<String> unique = new ArrayList<>(new LinkedHashSet<>(landmarks));
        int cap = Math.max(10, activeMaxLandmarksPerChunk);
        if (unique.size() > cap) {
            int half = cap / 2;
            List<String> sampled = new ArrayList<>(unique.subList(0, half));
            sampled.add("- ... (" + (unique.size() - cap) + " landmarks beyond maxLandmarksPerChunk) ...");
            sampled.addAll(unique.subList(unique.size() - half, unique.size()));
            unique = sampled;
        }
        return String.join("\n", unique);
    }

    private void collectOutlineStructures(
            CsStructuralParser.ParsedClass cls, int start, int end, List<String> out, String indent) {
        if (cls.endLine() < start || cls.startLine() > end) return;
        out.add(String.format("- %s[Lines %d-%d] %s %s", indent, cls.startLine(), cls.endLine(), cls.type(), cls.name()));
        for (CsStructuralParser.ParsedVariable v : cls.variables()) {
            if (v.line() >= start && v.line() <= end) {
                out.add(String.format("- %s  [Line %d] %s %s", indent, v.line(), v.type(), v.name()));
            }
        }
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            if (fn.endLine() >= start && fn.startLine() <= end) {
                out.add(String.format("- %s  [Lines %d-%d] %s(%s)", indent, fn.startLine(), fn.endLine(), fn.name(), fn.params()));
            }
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            collectOutlineStructures(nested, start, end, out, indent + "  ");
        }
    }
}