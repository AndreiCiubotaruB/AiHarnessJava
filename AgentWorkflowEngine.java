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
    private final StageCheckpointManager checkpointManager;

    public AgentWorkflowEngine(Path workspaceDir, LlamaClient llamaClient, Scanner scanner) {
        this.workspaceDir = workspaceDir;
        this.llamaClient = llamaClient;
        this.summarizer = new SummarizerEngine(llamaClient);
        this.diffManager = new DiffAndPatchManager();
        this.interaction = new InteractionController(scanner);
        this.checkpointManager = new StageCheckpointManager(workspaceDir.resolve(STATE_DIR));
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
        for (int stage = 1; stage <= 4; stage++) {
            if (Files.exists(getStageReceivedPath(stage))) {
                available.add(stage);
            }
        }
        return available;
    }

    public Optional<StageCheckpointManager.CheckpointData> detectInterruptedCurrentStage() {
        return checkpointManager.loadCurrent();
    }

    public String getStageDisplayName(int stageNumber) {
        return switch (stageNumber) {
            case 1 -> "Initial Stage";
            case 2 -> "Prepare Stage";
            case 3 -> "Plan Stage";
            case 4 -> "Execute & Verify Stage";
            default -> "Unknown Stage";
        };
    }

    public void runWorkflow(String rawInitialPrompt, WorkflowLimits limits) throws IOException {
        clearAllSavedStages();
        limits.save(getLimitsPath());
        applyLimits(limits);
        saveStageReceived(1, formatKeyValueSections(Map.of(
                "INITIAL_PROMPT", rawInitialPrompt.trim()
        )));
        executeFromStage(1, limits);
    }

    public void resumeWorkflow(int startStage, WorkflowLimits limits) throws IOException {
        checkpointManager.clearActiveStage();
        clearSavedStagesAfter(startStage);
        limits.save(getLimitsPath());
        applyLimits(limits);
        System.out.printf("Resuming from start of Stage %d (%s) using saved received context and saved limits...%n",
                startStage, getStageDisplayName(startStage));
        executeFromStage(startStage, limits);
    }

    public void resumeFromCurrent(WorkflowLimits limits) throws IOException {
        Optional<StageCheckpointManager.CheckpointData> opt = checkpointManager.loadCurrent();
        if (opt.isEmpty()) {
            throw new IllegalStateException("No interrupted stage_current.txt checkpoint found to resume.");
        }
        StageCheckpointManager.CheckpointData data = opt.get();
        int startStage = data.stageNumber();
        clearSavedStagesAfter(startStage);
        limits.save(getLimitsPath());
        applyLimits(limits);

        checkpointManager.setPendingResume(data);
        checkpointManager.updateLiveSnapshot(data.stageNumber(), data.stageName(), data.spotSummary(), data.state());

        System.out.printf("Resuming interrupted Stage %d (%s) from exact saved spot: %s%n",
                startStage, getStageDisplayName(startStage),
                data.spotSummary().isBlank() ? "(saved state)" : data.spotSummary());
        executeFromStage(startStage, limits);
    }

    private void applyLimits(WorkflowLimits limits) {
        llamaClient.setMaxTokens(limits.getMaxTokens());
        llamaClient.setMaxReasoningChunksNoOutput(limits.getMaxReasoningChunks());
        llamaClient.setMaxContextSplitDepth(limits.getMaxContextSplitDepth());
        summarizer.setMaxCharsForLlmSlice(limits.getMaxSummarizerSliceChars());
    }

    private void executeFromStage(int startStage, WorkflowLimits limits) throws IOException {
        Path limitsPath = getLimitsPath();
        ThinkLoopExecutor thinkLoop = new ThinkLoopExecutor(llamaClient, limits, interaction, limitsPath);
        Set<Path> activeTrackedFiles = Collections.synchronizedSet(new LinkedHashSet<>());

        InitialStage initialStage = new InitialStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        PrepareStage prepareStage = new PrepareStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        PlanStage planStage = new PlanStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);
        ExecuteAndVerifyStage executeAndVerifyStage = new ExecuteAndVerifyStage(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsPath);

        initialStage.setCheckpointManager(checkpointManager);
        prepareStage.setCheckpointManager(checkpointManager);
        planStage.setCheckpointManager(checkpointManager);
        executeAndVerifyStage.setCheckpointManager(checkpointManager);

        String approvedUnderstanding = null;
        String relevantItemsManifest = null;
        PlanStage.SharedContract approvedContract = null;

        Thread forcedExitHook = new Thread(() -> {
            llamaClient.cancelActiveTask();
            boolean savedCurrent = checkpointManager.saveCurrentOnInterrupt("Forced exit / interrupted");
            if (savedCurrent) {
                System.err.println("\n[FORCED EXIT DETECTED] Saved interrupted state to HarnessState/"
                        + StageCheckpointManager.CURRENT_FILE_NAME + ". Re-run the harness and select 'c' to resume from this exact spot.");
            }
            if (!activeTrackedFiles.isEmpty() && hasActiveDiffs(activeTrackedFiles)) {
                InteractionController.pingOnce("Forced exit detected: interrupted state saved.");
                System.err.println("[FORCED EXIT DETECTED] Unfinalized diffs remain in Diffs/ (preserved for resume, or revert on next run).");
            } else if (savedCurrent) {
                InteractionController.pingOnce("Forced exit detected: interrupted state saved.");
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
                saveStageReceived(2, formatKeyValueSections(stage1Out));
                checkpointManager.clearActiveStage();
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
                saveStageReceived(3, formatKeyValueSections(stage2Out));
                checkpointManager.clearActiveStage();
            }

            if (startStage <= 3) {
                if (approvedUnderstanding == null || relevantItemsManifest == null) {
                    Map<String, String> received3 = loadStageSections(getStageReceivedPath(3));
                    approvedUnderstanding = received3.getOrDefault("APPROVED_UNDERSTANDING", "");
                    relevantItemsManifest = received3.getOrDefault("RELEVANT_ITEMS", "");
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                approvedContract = planStage.execute(new PlanStage.Input(ledger, relevantItemsManifest));

                Map<String, String> stage3Out = new LinkedHashMap<>();
                stage3Out.put("APPROVED_UNDERSTANDING", approvedUnderstanding);
                stage3Out.put("RELEVANT_ITEMS", relevantItemsManifest);
                stage3Out.put("EXACT_NAMES", approvedContract.exactNames());
                stage3Out.put("CONTRACT_SUMMARY", approvedContract.summary());
                stage3Out.put("TASKS", PlanStage.formatTasksForStorage(approvedContract.tasks()));
                saveStageReceived(4, formatKeyValueSections(stage3Out));
                checkpointManager.clearActiveStage();
            }

            if (startStage <= 4) {
                if (approvedUnderstanding == null || relevantItemsManifest == null || approvedContract == null) {
                    Map<String, String> received4 = loadStageSections(getStageReceivedPath(4));
                    approvedUnderstanding = received4.getOrDefault("APPROVED_UNDERSTANDING", "");
                    relevantItemsManifest = received4.getOrDefault("RELEVANT_ITEMS", "");
                    String exactNames = received4.getOrDefault("EXACT_NAMES", "NONE");
                    String contractSummary = received4.getOrDefault("CONTRACT_SUMMARY", "");
                    String rawTasks = received4.getOrDefault("TASKS", "");
                    List<PlanStage.PlannedTask> parsedTasks = PlanStage.parsePlannedTasks(rawTasks, 1);
                    approvedContract = new PlanStage.SharedContract(exactNames, contractSummary, parsedTasks);
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                ExecuteAndVerifyStage.Outcome outcome =
                        executeAndVerifyStage.execute(new ExecuteAndVerifyStage.Input(ledger, relevantItemsManifest, approvedContract));

                if (outcome.finalized()) {
                    regenerateSummariesForFiles(outcome.modifiedFiles());
                    diffManager.cleanupDiffs(outcome.modifiedFiles());
                    checkpointManager.clearActiveStage();
                    activeTrackedFiles.clear();
                    interaction.notifyWorkflowEnded("Workflow finalized. Changes kept, temporary diffs cleaned, and summaries updated.");
                } else if (diffManager.wasRolledBack()) {
                    checkpointManager.clearActiveStage();
                } else {
                    if (checkpointManager.saveCurrentOnInterrupt("Exited Stage 4 keeping current changes")) {
                        System.out.println("Saved current Stage 4 state to HarnessState/"
                                + StageCheckpointManager.CURRENT_FILE_NAME + " so you can resume from this exact spot.");
                    }
                }
            }
        } catch (AbstractWorkflowStage.StageAbortException sae) {
            if (diffManager.wasRolledBack()) {
                checkpointManager.clearActiveStage();
            } else {
                String reason = (sae.getCause() != null && sae.getCause().getMessage() != null && !sae.getCause().getMessage().isBlank())
                        ? sae.getCause().getMessage()
                        : sae.getMessage();
                if (checkpointManager.saveCurrentOnInterrupt(reason)) {
                    System.out.println("Saved interrupted stage state to HarnessState/"
                            + StageCheckpointManager.CURRENT_FILE_NAME + " for exact-spot resume.");
                }
            }
            return;
        } catch (Throwable t) {
            Set<Path> trackedFiles = new LinkedHashSet<>(activeTrackedFiles);
            boolean reverted = false;
            if (!trackedFiles.isEmpty() && hasActiveDiffs(trackedFiles)) {
                String errMsg = (t.getMessage() != null && !t.getMessage().isBlank())
                        ? t.getMessage()
                        : t.getClass().getSimpleName();
                boolean shouldRevert = interaction.awaitConfirmRevertGate("Workflow stopped due to error: " + errMsg);
                if (shouldRevert) {
                    diffManager.rollback(trackedFiles);
                    reverted = true;
                } else {
                    System.out.println("User chose not to revert. Current file changes retained.");
                }
                activeTrackedFiles.clear();
            }
            if (reverted || diffManager.wasRolledBack()) {
                checkpointManager.clearActiveStage();
            } else {
                String reason = (t.getMessage() != null && !t.getMessage().isBlank())
                        ? t.getMessage()
                        : t.getClass().getSimpleName();
                if (checkpointManager.saveCurrentOnInterrupt(reason)) {
                    System.out.println("Saved interrupted stage state to HarnessState/"
                            + StageCheckpointManager.CURRENT_FILE_NAME + " for exact-spot resume.");
                }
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

    private Path getStageReceivedPath(int stage) {
        return workspaceDir.resolve(STATE_DIR).resolve("stage_" + stage + "_received.txt");
    }

    private void saveStageReceived(int stage, String content) throws IOException {
        Path p = getStageReceivedPath(stage);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void clearAllSavedStages() throws IOException {
        Files.deleteIfExists(getLimitsPath());
        checkpointManager.clearActiveStage();
        for (int s = 0; s <= 5; s++) {
            Files.deleteIfExists(getStageReceivedPath(s));
            Files.deleteIfExists(workspaceDir.resolve(STATE_DIR).resolve("stage_" + s + "_passed.txt"));
        }
    }

    private void clearSavedStagesAfter(int stage) throws IOException {
        for (int s = stage + 1; s <= 5; s++) {
            Files.deleteIfExists(getStageReceivedPath(s));
            Files.deleteIfExists(workspaceDir.resolve(STATE_DIR).resolve("stage_" + s + "_passed.txt"));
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