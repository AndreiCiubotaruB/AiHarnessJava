import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AgentWorkflowEngine {

    private static final String STATE_DIR = "HarnessState";
    private static final String LIMITS_FILE = "limits.txt";

    private final Path workspaceDir;
    private final LlamaClient llamaClient;
    private final SummarizerEngine summarizer;
    private final DiffAndPatchManager diffManager;
    private final InteractionController interaction;

    public AgentWorkflowEngine(Path workspaceDir, LlamaClient llamaClient, Scanner scanner) {
        this.workspaceDir = workspaceDir;
        this.llamaClient = llamaClient;
        this.summarizer = new SummarizerEngine(llamaClient);
        this.diffManager = new DiffAndPatchManager();
        this.interaction = new InteractionController(scanner);
    }

    public Path getLimitsPath() {
        return workspaceDir.resolve(STATE_DIR).resolve(LIMITS_FILE);
    }

    public Optional<WorkflowLimits> loadSavedLimits() throws IOException {
        return WorkflowLimits.load(getLimitsPath());
    }

    public void checkAndHandleOrphanedDiffs() throws IOException {
        Set<Path> orphaned = diffManager.findOrphanedDiffFiles(workspaceDir);
        if (orphaned.isEmpty()) return;
        StringBuilder names = new StringBuilder();
        for (Path p : orphaned) {
            if (names.length() > 0) names.append(", ");
            names.append(p.getFileName());
        }
        boolean shouldRevert = interaction.awaitConfirmRevertGate(
                "Detected unfinalized diff files from a previous interrupted run: " + names);
        if (shouldRevert) {
            diffManager.rollback(orphaned);
        } else {
            System.out.println("Keeping existing files and diffs as-is.");
        }
    }

    public List<Integer> detectAvailableResumeStages() {
        Path statePath = workspaceDir.resolve(STATE_DIR);
        if (!Files.exists(statePath)) return Collections.emptyList();
        List<Integer> available = new ArrayList<>();
        for (int stage = 1; stage <= 5; stage++) {
            if (Files.exists(getStageReceivedPath(stage))) {
                available.add(stage);
            }
        }
        return available;
    }

    public String getStageDisplayName(int stageNumber) {
        return switch (stageNumber) {
            case 1 -> "Initial Stage";
            case 2 -> "Prepare Stage";
            case 3 -> "Plan Stage";
            case 4 -> "Execute Stage";
            case 5 -> "Verify Stage";
            default -> "Unknown Stage";
        };
    }

    public void runWorkflow(String rawInitialPrompt, WorkflowLimits limits) throws IOException {
        clearAllSavedStages();
        limits.save(getLimitsPath());
        llamaClient.setMaxTokens(limits.getMaxTokens());
        llamaClient.setMaxReasoningChunksNoOutput(limits.getMaxReasoningChunks());
        summarizer.setMaxCharsForLlmSlice(limits.getMaxSummarizerSliceChars());
        saveStageReceived(1, formatKeyValueSections(Map.of(
                "INITIAL_PROMPT", rawInitialPrompt.trim()
        )));
        executeFromStage(1, limits);
    }

    public void resumeWorkflow(int startStage, WorkflowLimits limits) throws IOException {
        clearSavedStagesAfter(startStage);
        limits.save(getLimitsPath());
        llamaClient.setMaxTokens(limits.getMaxTokens());
        llamaClient.setMaxReasoningChunksNoOutput(limits.getMaxReasoningChunks());
        summarizer.setMaxCharsForLlmSlice(limits.getMaxSummarizerSliceChars());
        System.out.printf("Resuming from Stage %d (%s) using saved received context and saved limits...%n",
                startStage, getStageDisplayName(startStage));
        executeFromStage(startStage, limits);
    }

    private void executeFromStage(int startStage, WorkflowLimits limits) throws IOException {
        Path limitsPath = getLimitsPath();
        ThinkLoopExecutor thinkLoop = new ThinkLoopExecutor(llamaClient, limits, interaction, limitsPath);
        Set<Path> activeTrackedFiles = Collections.synchronizedSet(new LinkedHashSet<>());

        InitialStage initialStage = new InitialStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        PrepareStage prepareStage = new PrepareStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        PlanStage planStage = new PlanStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        ExecuteStage executeStage = new ExecuteStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        VerifyStage verifyStage = new VerifyStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);

        String approvedUnderstanding = null;
        String relevantItemsManifest = null;
        PlanStage.PlanResult planResult = null;
        ExecuteStage.ExecuteResult execResult = null;
        String verifyFeedback = "";

        Thread forcedExitHook = new Thread(() -> {
            llamaClient.cancelActiveTask();
            if (!activeTrackedFiles.isEmpty() && hasActiveDiffs(activeTrackedFiles)) {
                InteractionController.ping();
                System.err.println("\n[FORCED EXIT DETECTED] Unreverted changes remain in Diffs/. Re-run the harness to trigger the revert flow.");
            }
        });
        Runtime.getRuntime().addShutdownHook(forcedExitHook);

        try {
            if (startStage == 1) {
                Map<String, String> received1 = loadStageSections(getStageReceivedPath(1));
                String rawInitialPrompt = received1.getOrDefault("INITIAL_PROMPT", "");
                approvedUnderstanding = initialStage.execute(rawInitialPrompt);

                Map<String, String> stage1Out = new LinkedHashMap<>();
                stage1Out.put("APPROVED_UNDERSTANDING", approvedUnderstanding);
                String formatted1 = formatKeyValueSections(stage1Out);
                saveStagePassed(1, formatted1);
                saveStageReceived(2, formatted1);
            }

            if (startStage <= 2) {
                if (approvedUnderstanding == null) {
                    Map<String, String> received2 = loadStageSections(getStageReceivedPath(2));
                    approvedUnderstanding = received2.getOrDefault("APPROVED_UNDERSTANDING", "");
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                relevantItemsManifest = prepareStage.execute(new PrepareStage.Input(ledger));

                Map<String, String> stage2Out = new LinkedHashMap<>();
                stage2Out.put("APPROVED_UNDERSTANDING", approvedUnderstanding);
                stage2Out.put("RELEVANT_ITEMS", relevantItemsManifest);
                String formatted2 = formatKeyValueSections(stage2Out);
                saveStagePassed(2, formatted2);
                saveStageReceived(3, formatted2);
            }

            if (startStage <= 3) {
                if (approvedUnderstanding == null || relevantItemsManifest == null) {
                    Map<String, String> received3 = loadStageSections(getStageReceivedPath(3));
                    approvedUnderstanding = received3.getOrDefault("APPROVED_UNDERSTANDING", "");
                    relevantItemsManifest = received3.getOrDefault("RELEVANT_ITEMS", "");
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                planResult = planStage.execute(new PlanStage.Input(ledger, relevantItemsManifest));

                Map<String, String> stage3Out = new LinkedHashMap<>();
                stage3Out.put("RELEVANT_ITEMS", relevantItemsManifest);
                stage3Out.put("GENERAL_PLAN", planResult.generalPlan());
                stage3Out.put("RAW_TARGETS", planResult.rawTargetsBlock());
                saveStagePassed(3, formatKeyValueSections(stage3Out));

                Map<String, String> stage4In = new LinkedHashMap<>(stage3Out);
                stage4In.put("VERIFY_FEEDBACK", "");
                saveStageReceived(4, formatKeyValueSections(stage4In));
            }

            if (startStage == 4) {
                Map<String, String> received4 = loadStageSections(getStageReceivedPath(4));
                relevantItemsManifest = received4.getOrDefault("RELEVANT_ITEMS", "");
                String generalPlan = received4.getOrDefault("GENERAL_PLAN", "");
                String rawTargets = received4.getOrDefault("RAW_TARGETS", "");
                verifyFeedback = received4.getOrDefault("VERIFY_FEEDBACK", "");
                planResult = new PlanStage.PlanResult(PlanStage.parseTargetManifest(rawTargets), generalPlan, rawTargets);
            }

            if (startStage == 5) {
                Map<String, String> received5 = loadStageSections(getStageReceivedPath(5));
                relevantItemsManifest = received5.getOrDefault("RELEVANT_ITEMS", "");
                String generalPlan = received5.getOrDefault("GENERAL_PLAN", "");
                String rawTargets = received5.getOrDefault("RAW_TARGETS", "");
                String combinedDiffs = received5.getOrDefault("COMBINED_DIFFS", "");
                String rawPerStepDiffs = received5.getOrDefault("PER_STEP_DIFFS", "");
                planResult = new PlanStage.PlanResult(PlanStage.parseTargetManifest(rawTargets), generalPlan, rawTargets);
                execResult = reconstructExecuteResult(planResult, combinedDiffs, rawPerStepDiffs);
                activeTrackedFiles.addAll(execResult.modifiedFiles());
            }

            int maxVerifyAttempts = limits.getMaxVerifyIterations();
            int verifyAttempt = 0;
            boolean skipInitialExecute = (startStage == 5);

            while (true) {
                if (!skipInitialExecute) {
                    Map<String, String> stage4Rec = new LinkedHashMap<>();
                    stage4Rec.put("RELEVANT_ITEMS", relevantItemsManifest != null ? relevantItemsManifest : "");
                    stage4Rec.put("GENERAL_PLAN", planResult.generalPlan());
                    stage4Rec.put("RAW_TARGETS", planResult.rawTargetsBlock());
                    stage4Rec.put("VERIFY_FEEDBACK", verifyFeedback);
                    saveStageReceived(4, formatKeyValueSections(stage4Rec));

                    execResult = executeStage.execute(new ExecuteStage.Input(planResult, relevantItemsManifest, verifyFeedback));

                    Map<String, String> stage4Done = new LinkedHashMap<>();
                    stage4Done.put("RELEVANT_ITEMS", relevantItemsManifest != null ? relevantItemsManifest : "");
                    stage4Done.put("GENERAL_PLAN", planResult.generalPlan());
                    stage4Done.put("RAW_TARGETS", planResult.rawTargetsBlock());
                    stage4Done.put("COMBINED_DIFFS", execResult.combinedDiffs());
                    stage4Done.put("PER_STEP_DIFFS", serializePerStepDiffs(execResult.perStepDiffs()));
                    String formatted4Done = formatKeyValueSections(stage4Done);
                    saveStagePassed(4, formatted4Done);
                    saveStageReceived(5, formatted4Done);
                }
                skipInitialExecute = false;
                verifyAttempt++;

                VerifyStage.VerifyOutcome outcome = verifyStage.execute(new VerifyStage.Input(planResult, execResult));

                if (outcome.passed()) {
                    InteractionController.printDelimiter();
                    System.out.println("\n[STAGE 5: VERIFY PASSED]");
                    System.out.println(outcome.summary());

                    InteractionController.VerifyFinalType finalDecision = interaction.awaitVerifyFinalGate();
                    if (finalDecision == InteractionController.VerifyFinalType.YES) {
                        regenerateSummariesForFiles(execResult.modifiedFiles());
                        diffManager.cleanupDiffs(execResult.modifiedFiles());
                        Map<String, String> stage5Out = new LinkedHashMap<>();
                        stage5Out.put("VERDICT", "PASSED");
                        stage5Out.put("SUMMARY", outcome.summary());
                        stage5Out.put("COMBINED_DIFFS", execResult.combinedDiffs());
                        saveStagePassed(5, formatKeyValueSections(stage5Out));
                        activeTrackedFiles.clear();
                        interaction.notifyWorkflowEnded("Workflow finalized. Changes kept, temporary diffs cleaned, and summaries updated.");
                    } else {
                        diffManager.rollback(execResult.modifiedFiles());
                        activeTrackedFiles.clear();
                        interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                    }
                    return;
                }

                InteractionController.printDelimiter();
                System.out.printf("%n[STAGE 5: VERIFY FAILED / HIGH UNSURENESS (Attempt %d/%d)]%n",
                        verifyAttempt, maxVerifyAttempts);
                System.out.println("Missing or Required Fixes:\n" + outcome.missingOrFixes());

                if (verifyAttempt < maxVerifyAttempts) {
                    System.out.printf("Automatically reverting changes and retrying Execute (attempt %d/%d)...%n",
                            verifyAttempt + 1, maxVerifyAttempts);
                    diffManager.rollback(execResult.modifiedFiles());
                    activeTrackedFiles.clear();
                    verifyFeedback = outcome.missingOrFixes();
                } else {
                    InteractionController.VerifyLimitDecision limitDecision = interaction.awaitVerifyLimitGate(verifyAttempt);
                    switch (limitDecision.type()) {
                        case REVERT -> {
                            diffManager.rollback(execResult.modifiedFiles());
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                            return;
                        }
                        case KEEP_AND_EXIT -> {
                            activeTrackedFiles.clear();
                            interaction.notifyWorkflowEnded("Exiting without reverting changes.");
                            return;
                        }
                        case CONTINUE -> {
                            maxVerifyAttempts += limitDecision.extraIterations();
                            limits.setMaxVerifyIterations(maxVerifyAttempts);
                            limits.save(limitsPath);
                            diffManager.rollback(execResult.modifiedFiles());
                            activeTrackedFiles.clear();
                            verifyFeedback = outcome.missingOrFixes();
                            System.out.printf("Reverted changes. Continuing Execute/Verify loop for %d additional attempt(s)...%n",
                                    limitDecision.extraIterations());
                        }
                    }
                }
            }
        } catch (AbstractWorkflowStage.StageAbortException sae) {
            return;
        } catch (Throwable t) {
            Set<Path> trackedFiles = new LinkedHashSet<>(activeTrackedFiles);
            if (execResult != null && execResult.modifiedFiles() != null) {
                trackedFiles.addAll(execResult.modifiedFiles());
            }
            if (!trackedFiles.isEmpty() && hasActiveDiffs(trackedFiles)) {
                String errMsg = (t.getMessage() != null && !t.getMessage().isBlank())
                        ? t.getMessage()
                        : t.getClass().getSimpleName();
                boolean shouldRevert = interaction.awaitConfirmRevertGate("Workflow stopped due to error: " + errMsg);
                if (shouldRevert) {
                    diffManager.rollback(trackedFiles);
                } else {
                    System.out.println("User chose not to revert. Current file changes retained.");
                }
                activeTrackedFiles.clear();
            }
            interaction.notifyWorkflowEnded("Workflow ended due to error.");
            if (t instanceof IOException ioe) throw ioe;
            if (t instanceof RuntimeException re) throw re;
            if (t instanceof Error err) throw err;
            throw new RuntimeException(t);
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(forcedExitHook);
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private boolean hasActiveDiffs(Set<Path> files) {
        for (Path f : files) {
            if (Files.exists(diffManager.getDiffPath(f))) {
                return true;
            }
        }
        return false;
    }

    private void regenerateSummariesForFiles(Set<Path> csFiles) throws IOException {
        for (Path csFile : csFiles) {
            if (Files.exists(csFile) && csFile.toString().toLowerCase(Locale.ROOT).endsWith(".cs")) {
                System.out.println("Updating summary via SummarizerEngine for: " + csFile.getFileName() + "...");
                summarizer.summarizeFile(csFile);
            }
        }
    }

    private String serializePerStepDiffs(Map<Integer, String> perStepDiffs) {
        StringBuilder sb = new StringBuilder();
        for (var entry : perStepDiffs.entrySet()) {
            sb.append("<<<STEP_DIFF:").append(entry.getKey()).append(">>>\n")
              .append(entry.getValue() == null ? "" : entry.getValue())
              .append("\n<<<END_STEP_DIFF>>>\n\n");
        }
        return sb.toString().trim();
    }

    private Map<Integer, String> deserializePerStepDiffs(String raw) {
        Map<Integer, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        Pattern p = Pattern.compile("(?s)<<<STEP_DIFF:(\\d+)>>>\\r?\\n(.*?)\\r?\\n<<<END_STEP_DIFF>>>");
        Matcher m = p.matcher(raw);
        while (m.find()) {
            map.put(Integer.parseInt(m.group(1)), m.group(2).trim());
        }
        return map;
    }

    private ExecuteStage.ExecuteResult reconstructExecuteResult(
            PlanStage.PlanResult planResult, String combinedDiffs, String rawPerStepDiffs) throws IOException {
        Set<Path> modifiedFiles = new LinkedHashSet<>();
        for (DiffAndPatchManager.PlanStep s : planResult.steps()) {
            modifiedFiles.add(workspaceDir.resolve(s.file).toAbsolutePath().normalize());
        }
        Map<Path, String> perFileDiffs = ExecuteStage.parsePerFileDiffsFromCombined(workspaceDir, combinedDiffs);
        modifiedFiles.addAll(perFileDiffs.keySet());

        for (var entry : perFileDiffs.entrySet()) {
            Path diffPath = diffManager.getDiffPath(entry.getKey());
            if (!Files.exists(diffPath)) {
                Files.createDirectories(diffPath.getParent());
                Files.writeString(diffPath, entry.getValue() + "\n", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
        }
        Map<Integer, String> perStepDiffs = deserializePerStepDiffs(rawPerStepDiffs);
        return new ExecuteStage.ExecuteResult(modifiedFiles, perFileDiffs, perStepDiffs, combinedDiffs);
    }

    private Path getStageReceivedPath(int stage) {
        return workspaceDir.resolve(STATE_DIR).resolve("stage_" + stage + "_received.txt");
    }

    private Path getStagePassedPath(int stage) {
        return workspaceDir.resolve(STATE_DIR).resolve("stage_" + stage + "_passed.txt");
    }

    private void saveStageReceived(int stage, String content) throws IOException {
        Path p = getStageReceivedPath(stage);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void saveStagePassed(int stage, String content) throws IOException {
        Path p = getStagePassedPath(stage);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void clearAllSavedStages() throws IOException {
        Files.deleteIfExists(getLimitsPath());
        for (int s = 0; s <= 5; s++) {
            Files.deleteIfExists(getStageReceivedPath(s));
            Files.deleteIfExists(getStagePassedPath(s));
        }
    }

    private void clearSavedStagesAfter(int stage) throws IOException {
        Files.deleteIfExists(getStagePassedPath(stage));
        for (int s = stage + 1; s <= 5; s++) {
            Files.deleteIfExists(getStageReceivedPath(s));
            Files.deleteIfExists(getStagePassedPath(s));
        }
    }

    private String formatKeyValueSections(Map<String, String> sections) {
        StringBuilder sb = new StringBuilder();
        for (var entry : sections.entrySet()) {
            sb.append("<<<SECTION:").append(entry.getKey()).append(">>>\n")
              .append(entry.getValue() == null ? "" : entry.getValue())
              .append("\n<<<END_SECTION>>>\n\n");
        }
        return sb.toString().trim();
    }

    private Map<String, String> loadStageSections(Path file) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        if (!Files.exists(file)) return result;
        String raw = Files.readString(file);
        Pattern secPattern = Pattern.compile("(?s)<<<SECTION:([^>]+)>>>\\r?\\n(.*?)\\r?\\n<<<END_SECTION>>>");
        Matcher m = secPattern.matcher(raw);
        while (m.find()) {
            result.put(m.group(1).trim(), m.group(2));
        }
        return result;
    }
}