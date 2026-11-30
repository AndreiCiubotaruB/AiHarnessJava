import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class AgentWorkflowEngine {

    private static final String STATE_DIR = "HarnessState";
    private static final int MAX_SINGLE_VERIFY_CHARS = 11000;
    private static final int MAX_VERIFY_DIFF_BLOCK_CHARS = 9000;
    private static final int MAX_INSPECTION_NOTES_CHARS = 4500;
    private static final int INSPECT_LINES_CHUNK_SIZE = 120;

    private final Path workspaceDir;
    private final LlamaClient llamaClient;
    private final ThinkLoopExecutor thinkLoop;
    private final SummarizerEngine summarizer;
    private final DiffAndPatchManager diffManager;
    private final InteractionController interaction;

    public AgentWorkflowEngine(Path workspaceDir, LlamaClient llamaClient, Scanner scanner) {
        this.workspaceDir = workspaceDir;
        this.llamaClient = llamaClient;
        this.thinkLoop = new ThinkLoopExecutor(llamaClient);
        this.summarizer = new SummarizerEngine(llamaClient);
        this.diffManager = new DiffAndPatchManager();
        this.interaction = new InteractionController(scanner);
    }

    public void checkAndHandleOrphanedDiffs() throws IOException {
        Set<Path> orphaned = diffManager.findOrphanedDiffFiles(workspaceDir);
        if (orphaned.isEmpty()) {
            return;
        }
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
        if (!Files.exists(statePath)) {
            return Collections.emptyList();
        }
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

    public void runWorkflow(String rawInitialPrompt, int maxSteps) throws IOException {
        clearAllSavedStages();
        saveStageReceived(1, formatKeyValueSections(Map.of(
                "INITIAL_PROMPT", rawInitialPrompt.trim()
        )));
        executeFromStage(1, maxSteps);
    }

    public void resumeWorkflow(int startStage, int maxSteps) throws IOException {
        clearSavedStagesAfter(startStage);
        System.out.printf("Resuming from Stage %d (%s) using saved received context...%n",
                startStage, getStageDisplayName(startStage));
        executeFromStage(startStage, maxSteps);
    }

    private void executeFromStage(int startStage, int maxSteps) throws IOException {
        String approvedUnderstanding = null;
        String relevantItemsManifest = null;
        PlanResult planResult = null;
        ExecuteResult execResult = null;
        String verifyFeedback = "";

        Set<Path> activeTrackedFiles = Collections.synchronizedSet(new LinkedHashSet<>());

        Thread forcedExitHook = new Thread(() -> {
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
                approvedUnderstanding = runInitialStage(rawInitialPrompt);
                saveStagePassed(1, formatKeyValueSections(Map.of(
                        "APPROVED_UNDERSTANDING", approvedUnderstanding
                )));
                saveStageReceived(2, formatKeyValueSections(Map.of(
                        "APPROVED_UNDERSTANDING", approvedUnderstanding
                )));
            }

            if (startStage <= 2) {
                if (approvedUnderstanding == null) {
                    Map<String, String> received2 = loadStageSections(getStageReceivedPath(2));
                    approvedUnderstanding = received2.getOrDefault("APPROVED_UNDERSTANDING", "");
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                relevantItemsManifest = runPrepareStage(ledger, maxSteps);
                saveStagePassed(2, formatKeyValueSections(Map.of(
                        "APPROVED_UNDERSTANDING", approvedUnderstanding,
                        "RELEVANT_ITEMS", relevantItemsManifest
                )));
                saveStageReceived(3, formatKeyValueSections(Map.of(
                        "APPROVED_UNDERSTANDING", approvedUnderstanding,
                        "RELEVANT_ITEMS", relevantItemsManifest
                )));
            }

            if (startStage <= 3) {
                if (approvedUnderstanding == null || relevantItemsManifest == null) {
                    Map<String, String> received3 = loadStageSections(getStageReceivedPath(3));
                    approvedUnderstanding = received3.getOrDefault("APPROVED_UNDERSTANDING", "");
                    relevantItemsManifest = received3.getOrDefault("RELEVANT_ITEMS", "");
                }
                PromptLedger ledger = new PromptLedger(approvedUnderstanding);
                planResult = runPlanStage(ledger, relevantItemsManifest, maxSteps);
                saveStagePassed(3, formatKeyValueSections(Map.of(
                        "RELEVANT_ITEMS", relevantItemsManifest,
                        "GENERAL_PLAN", planResult.generalPlan(),
                        "RAW_TARGETS", planResult.rawTargetsBlock()
                )));
                saveStageReceived(4, formatKeyValueSections(Map.of(
                        "RELEVANT_ITEMS", relevantItemsManifest,
                        "GENERAL_PLAN", planResult.generalPlan(),
                        "RAW_TARGETS", planResult.rawTargetsBlock(),
                        "VERIFY_FEEDBACK", ""
                )));
            }

            if (startStage == 4) {
                Map<String, String> received4 = loadStageSections(getStageReceivedPath(4));
                relevantItemsManifest = received4.getOrDefault("RELEVANT_ITEMS", "");
                String generalPlan = received4.getOrDefault("GENERAL_PLAN", "");
                String rawTargets = received4.getOrDefault("RAW_TARGETS", "");
                verifyFeedback = received4.getOrDefault("VERIFY_FEEDBACK", "");
                planResult = new PlanResult(parseTargetManifest(rawTargets), generalPlan, rawTargets);
            }

            if (startStage == 5) {
                Map<String, String> received5 = loadStageSections(getStageReceivedPath(5));
                relevantItemsManifest = received5.getOrDefault("RELEVANT_ITEMS", "");
                String generalPlan = received5.getOrDefault("GENERAL_PLAN", "");
                String rawTargets = received5.getOrDefault("RAW_TARGETS", "");
                String combinedDiffs = received5.getOrDefault("COMBINED_DIFFS", "");
                String rawPerStepDiffs = received5.getOrDefault("PER_STEP_DIFFS", "");
                planResult = new PlanResult(parseTargetManifest(rawTargets), generalPlan, rawTargets);
                execResult = reconstructExecuteResult(planResult, combinedDiffs, rawPerStepDiffs);
                activeTrackedFiles.addAll(execResult.modifiedFiles());
            }

            int maxVerifyAttempts = Math.max(1, maxSteps);
            int verifyAttempt = 0;
            boolean skipInitialExecute = (startStage == 5);

            while (true) {
                if (!skipInitialExecute) {
                    saveStageReceived(4, formatKeyValueSections(Map.of(
                            "RELEVANT_ITEMS", relevantItemsManifest != null ? relevantItemsManifest : "",
                            "GENERAL_PLAN", planResult.generalPlan(),
                            "RAW_TARGETS", planResult.rawTargetsBlock(),
                            "VERIFY_FEEDBACK", verifyFeedback
                    )));

                    execResult = runExecuteStage(planResult, relevantItemsManifest, verifyFeedback, maxSteps, activeTrackedFiles);

                    saveStagePassed(4, formatKeyValueSections(Map.of(
                            "RELEVANT_ITEMS", relevantItemsManifest != null ? relevantItemsManifest : "",
                            "GENERAL_PLAN", planResult.generalPlan(),
                            "RAW_TARGETS", planResult.rawTargetsBlock(),
                            "COMBINED_DIFFS", execResult.combinedDiffs(),
                            "PER_STEP_DIFFS", serializePerStepDiffs(execResult.perStepDiffs())
                    )));
                    saveStageReceived(5, formatKeyValueSections(Map.of(
                            "RELEVANT_ITEMS", relevantItemsManifest != null ? relevantItemsManifest : "",
                            "GENERAL_PLAN", planResult.generalPlan(),
                            "RAW_TARGETS", planResult.rawTargetsBlock(),
                            "COMBINED_DIFFS", execResult.combinedDiffs(),
                            "PER_STEP_DIFFS", serializePerStepDiffs(execResult.perStepDiffs())
                    )));
                }
                skipInitialExecute = false;
                verifyAttempt++;

                VerifyOutcome outcome = runVerifyStage(planResult, execResult, maxSteps);

                if (outcome.passed()) {
                    System.out.println("\n[STAGE 5: VERIFY PASSED]");
                    System.out.println(outcome.summary());

                    InteractionController.VerifyFinalType finalDecision = interaction.awaitVerifyFinalGate();
                    if (finalDecision == InteractionController.VerifyFinalType.YES) {
                        regenerateSummariesForFiles(execResult.modifiedFiles());
                        saveStagePassed(5, formatKeyValueSections(Map.of(
                                "VERDICT", "PASSED",
                                "SUMMARY", outcome.summary(),
                                "COMBINED_DIFFS", execResult.combinedDiffs()
                        )));
                        activeTrackedFiles.clear();
                        interaction.notifyWorkflowEnded("Workflow finalized. Changes kept and summaries updated.");
                    } else {
                        diffManager.rollback(execResult.modifiedFiles());
                        activeTrackedFiles.clear();
                        interaction.notifyWorkflowEnded("All changes reverted. Exiting workflow.");
                    }
                    return;
                }

                System.out.printf("%n[STAGE 5: VERIFY FAILED / HIGH UNSURENESS (Attempt %d/%d)]%n",
                        verifyAttempt, maxVerifyAttempts);
                System.out.println("Missing or Required Fixes:\n" + outcome.missingOrFixes());

                if (verifyAttempt < maxVerifyAttempts) {
                    // Continuous Execute -> Verify -> Revert -> Execute loop with NO user input
                    System.out.printf("Automatically reverting changes and retrying Execute (attempt %d/%d)...%n",
                            verifyAttempt + 1, maxVerifyAttempts);
                    diffManager.rollback(execResult.modifiedFiles());
                    activeTrackedFiles.clear();
                    verifyFeedback = outcome.missingOrFixes();
                } else {
                    // Final iteration reached: prompt user BEFORE reverting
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
                            diffManager.rollback(execResult.modifiedFiles());
                            activeTrackedFiles.clear();
                            verifyFeedback = outcome.missingOrFixes();
                            System.out.printf("Reverted changes. Continuing Execute/Verify loop for %d additional attempt(s)...%n",
                                    limitDecision.extraIterations());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Set<Path> trackedFiles = new LinkedHashSet<>(activeTrackedFiles);
            if (execResult != null && execResult.modifiedFiles() != null) {
                trackedFiles.addAll(execResult.modifiedFiles());
            }
            if (trackedFiles.isEmpty()) {
                trackedFiles.addAll(collectPlannedFiles(planResult));
            }
            if (!trackedFiles.isEmpty() && hasActiveDiffs(trackedFiles)) {
                String errMsg = (t.getMessage() != null && !t.getMessage().isBlank())
                        ? t.getMessage()
                        : t.getClass().getSimpleName();
                boolean shouldRevert = interaction.awaitConfirmRevertGate(
                        "Workflow stopped due to error: " + errMsg);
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
                // JVM already shutting down
            }
        }
    }

    private Set<Path> collectPlannedFiles(PlanResult planResult) {
        Set<Path> files = new LinkedHashSet<>();
        if (planResult != null && planResult.steps() != null) {
            for (DiffAndPatchManager.PlanStep s : planResult.steps()) {
                files.add(workspaceDir.resolve(s.file));
            }
        }
        return files;
    }

    private boolean hasActiveDiffs(Set<Path> files) {
        for (Path f : files) {
            if (Files.exists(diffManager.getDiffPath(f))) {
                return true;
            }
        }
        return false;
    }

    private String runInitialStage(String rawInitialPrompt) {
        String latestUnderstanding = rawInitialPrompt.trim();
        String latestGuidance = "";
        int iteration = 1;

        while (true) {
            System.out.printf("%n--- STAGE 1: INITIAL UNDERSTANDING (Iteration %d) ---%n", iteration);

            String sysPrompt;
            StringBuilder userPayload = new StringBuilder();

            if (latestGuidance.isBlank()) {
                sysPrompt = """
                    You are a Technical Understanding Assistant for a C# coding agent.
                    Analyze the user prompt and restate your exact, unambiguous technical understanding of what must be changed.
                    Check for colloquialisms, coordinate-system shortcuts, or imprecise terms (such as calling a child control a window).
                    Preserve every explicit user requirement without summarizing away details.
                    Output strictly in this format:
                    AMBIGUITIES: <NONE, or concise list of technical ambiguities>
                    UNDERSTANDING: <complete, precise technical statement of the requested change>
                    """;
                userPayload.append("USER PROMPT:\n").append(latestUnderstanding);
            } else {
                sysPrompt = """
                    You are a Technical Understanding Assistant for a C# coding agent.
                    Update the PREVIOUS UNDERSTANDING using the LATEST GUIDANCE PROMPT.
                    Keep all unaffected details from PREVIOUS UNDERSTANDING and apply the LATEST GUIDANCE PROMPT verbatim in meaning without summarizing away requirements.
                    Output strictly in this format:
                    AMBIGUITIES: <NONE, or any remaining technical ambiguities>
                    UNDERSTANDING: <complete, precise updated technical statement of the requested change>
                    """;
                userPayload.append("PREVIOUS UNDERSTANDING:\n").append(latestUnderstanding).append("\n\n")
                           .append("LATEST GUIDANCE PROMPT:\n").append(latestGuidance);
            }

            String response = llamaClient.chatCompletion(sysPrompt, userPayload.toString());
            String ambiguities = extractField(response, "AMBIGUITIES:");
            String proposedUnderstanding = extractBlockAfter(response, "UNDERSTANDING:");
            if (proposedUnderstanding.isBlank()) {
                proposedUnderstanding = latestUnderstanding;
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
                    iteration++;
                }
                case GUIDANCE -> {
                    latestUnderstanding = proposedUnderstanding;
                    latestGuidance = decision.guidanceText();
                    iteration++;
                }
            }
        }
    }

    private String runPrepareStage(PromptLedger ledger, int maxSteps) throws IOException {
        Path summaryDir = workspaceDir.resolve("SummarizedCS");
        if (!Files.exists(summaryDir)) {
            throw new IllegalStateException("SummarizedCS folder not found. Run summarizer first.");
        }

        String contextRelevantItems = "";

        while (true) {
            System.out.println("\n--- STAGE 2: PREPARE ---");

            String baseContext = ledger.buildPrepareContext(contextRelevantItems, ledger.getMergedPrepareGuidance());
            StringBuilder aggregatedRelevantItems = new StringBuilder();

            List<Path> summaryFiles;
            try (Stream<Path> s = Files.list(summaryDir)) {
                summaryFiles = s.filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".summary")).sorted().toList();
            }

            for (Path sumFile : summaryFiles) {
                List<String> chunks = SummarizerEngine.chunkSummaryFile(sumFile);
                for (int i = 0; i < chunks.size(); i++) {
                    System.out.printf("Scanning %s (Chunk %d/%d)...%n", sumFile.getFileName(), i + 1, chunks.size());

                    String chunkText = chunks.get(i);
                    Set<String> chunkItems = new LinkedHashSet<>();
                    Set<String> chunkItemKeys = new HashSet<>();

                    for (int pass = 1; pass <= maxSteps; pass++) {
                        String passPrompt = baseContext + "\n\n=== CURRENT SUMMARY FILE CHUNK ===\n" + chunkText;
                        if (!chunkItems.isEmpty()) {
                            passPrompt += "\n\n=== ALREADY SELECTED IN THIS CHUNK (DO NOT REPEAT) ===\n"
                                    + String.join("\n", chunkItems)
                                    + "\n\nCheck if any other functions, variables, or enums in this chunk are needed. Output ONLY newly discovered items under RELEVANT_ITEMS, or write NONE.";
                        }

                        String sysPrompt = """
                            You are analyzing a C# summary chunk to identify relevant variables, functions, enums, and line ranges for the APPROVED UNDERSTANDING.
                            - If GUIDANCE FOR RELEVANT ITEMS LIST is present, follow it strictly to add, keep, or exclude items from this chunk.
                            - NEVER select .summary files; FILE must always be the source .cs file name.
                            - Do NOT select TYPE: CLASS when specific FUNCTION or VARIABLE entries exist inside it.
                            - Whenever selecting variables or UI controls, also select the functions that initialize, modify, or use them.
                            Output strictly in this format:
                            THOUGHT: <concise reasoning>
                            STAGE_ACTION: FINAL_OUTPUT
                            RELEVANT_ITEMS:
                            - FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|ENUM|SLICE|CLASS> | NAME: <Name> | LINES: <start>-<end> | SUMMARY_EXCERPT: <summary>
                            (Write NONE under RELEVANT_ITEMS if nothing new in this chunk is relevant)
                            """;

                        String response = thinkLoop.executeLoop(sysPrompt, passPrompt, 1);
                        String itemsBlock = extractBlockAfter(response, "RELEVANT_ITEMS:");
                        if (itemsBlock.isBlank() || itemsBlock.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                            break;
                        }

                        int newlyAdded = 0;
                        for (String line : itemsBlock.split("\\r?\\n")) {
                            String trimmed = line.trim();
                            if (!trimmed.startsWith("- FILE:")) continue;
                            String key = extractItemKey(trimmed);
                            if (chunkItemKeys.add(key)) {
                                chunkItems.add(trimmed);
                                newlyAdded++;
                            }
                        }

                        if (newlyAdded == 0) {
                            break;
                        }
                    }

                    for (String item : chunkItems) {
                        aggregatedRelevantItems.append(item).append("\n");
                    }
                }
            }

            String cleanedManifest = filterRedundantClassSpans(aggregatedRelevantItems.toString().trim());
            String finalManifest = enrichManifestWithShortSnippets(cleanedManifest);

            System.out.println("\n[Prepare Complete]");
            System.out.println("Relevant Items Found:\n" + (finalManifest.isEmpty() ? "(None)" : finalManifest));

            InteractionController.StageGateDecision decision = interaction.awaitStageGate("Prepare", "Plan");
            switch (decision.type()) {
                case YES -> {
                    return finalManifest;
                }
                case RETRY -> {
                }
                case GUIDANCE -> {
                    contextRelevantItems = finalManifest;
                    String existingGuidance = ledger.getMergedPrepareGuidance();
                    if (existingGuidance.isBlank()) {
                        ledger.setMergedPrepareGuidance(decision.guidanceText());
                    } else {
                        String merged = mergePrepareGuidance(existingGuidance, decision.guidanceText());
                        ledger.setMergedPrepareGuidance(merged);
                    }
                }
            }
        }
    }

    private String mergePrepareGuidance(String existingGuidance, String newGuidance) {
        String sysPrompt = """
            Merge the EXISTING GUIDANCE and NEW GUIDANCE into one compact guidance block for finding relevant code items.
            Rules:
            - Do NOT lose any concrete requirement, file name, variable name, function name, or exclusion rule from either guidance unless the NEW GUIDANCE explicitly overrides or contradicts it.
            - Keep the wording concise and direct.
            Output strictly in this format:
            MERGED_GUIDANCE:
            <merged guidance text>
            """;

        String userPrompt = "=== EXISTING GUIDANCE ===\n" + existingGuidance
                + "\n\n=== NEW GUIDANCE ===\n" + newGuidance;

        String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
        String merged = extractBlockAfter(response, "MERGED_GUIDANCE:");
        return merged.isBlank() ? (existingGuidance + "\n" + newGuidance) : merged;
    }

    public record PlanResult(List<DiffAndPatchManager.PlanStep> steps, String generalPlan, String rawTargetsBlock) {}

    private PlanResult runPlanStage(PromptLedger ledger, String relevantItemsManifest, int maxSteps) throws IOException {
        String contextLatestPlan = "";

        while (true) {
            System.out.println("\n--- STAGE 3: PLAN ---");

            String basePlanContext = ledger.buildPlanContext(
                    relevantItemsManifest,
                    contextLatestPlan,
                    ledger.getLatestPlanGuidance()
            );

            String response = executePlanLoopWithInspection(
                    ledger.getApprovedUnderstanding(),
                    relevantItemsManifest,
                    basePlanContext,
                    ledger.getLatestPlanGuidance(),
                    maxSteps
            );

            String generalPlan = extractBetween(response, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
            String rawTargetsBlock = extractBlockAfter(response, "TARGETS_TO_MODIFY:");
            if (generalPlan.equals(response.trim())) {
                generalPlan = extractBlockAfter(response, "GENERAL_PLAN:");
            }

            List<DiffAndPatchManager.PlanStep> steps = parseTargetManifest(rawTargetsBlock);
            String renderedPlan = "GENERAL_PLAN:\n" + generalPlan + "\n\nTARGETS_TO_MODIFY:\n" + rawTargetsBlock;

            System.out.println("\n[Generated General Plan]");
            System.out.println(generalPlan.isEmpty() ? "(No general plan parsed)" : generalPlan);

            System.out.println("\n[Planned Steps]");
            if (steps.isEmpty()) {
                System.out.println("(No valid target lines parsed)");
            } else {
                for (DiffAndPatchManager.PlanStep s : steps) {
                    System.out.printf("%d. [%s] %s (%s) [Lines %d-%d]: %s%n",
                            s.stepNumber, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange);
                }
            }

            InteractionController.StageGateDecision decision = interaction.awaitStageGate("Plan", "Execute");
            switch (decision.type()) {
                case YES -> {
                    return new PlanResult(steps, generalPlan, rawTargetsBlock);
                }
                case RETRY -> {
                }
                case GUIDANCE -> {
                    contextLatestPlan = renderedPlan;
                    ledger.setLatestPlanGuidance(decision.guidanceText());
                }
            }
        }
    }

    private record InspectedSpan(String file, int start, int end) {}

    private String executePlanLoopWithInspection(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String basePlanContext,
            String planGuidance,
            int maxSteps) throws IOException {

        String planSysPrompt = """
            Formulate a concrete, atomic modification plan to satisfy APPROVED UNDERSTANDING.
            - DO NOT write full C# code implementations.
            - NEVER target .summary files or SummarizedCS files; only target .cs source files.
            - Split work into small, independent steps where each step edits ONE narrow target or inserts at ONE exact anchor line.
            - Every step's GOAL must be self-contained and explicitly state exact field names, method signatures, and values from GENERAL_PLAN so Execute needs no other context.
            - Never rewrite an entire existing function just to add a call or a few lines inside it; inspect the function's internal structure first and use INSERT_BEFORE, INSERT_AFTER, or a narrow MODIFY on the exact lines that change.
            - For INSERT_BEFORE and INSERT_AFTER, LINES MUST be the single exact anchor line (e.g., LINES: 685-685).
            - For MODIFY, LINES MUST strictly lie inside the actual lines of TARGET.
            - If GUIDANCE FOR LATEST PLAN is present, it is MANDATORY and OVERRIDES any conflicting detail in LATEST PLAN or APPROVED UNDERSTANDING.
            - Before finalizing, inspect ONE target at a time if you do not yet know exact internal line numbers:
              1. To map the internal sections and anchor lines of a large function/range, output ONLY:
                 INSPECT_REASON: <what anchor or section you need to locate>
                 STAGE_ACTION: INSPECT_OUTLINE <File.cs>:<start>-<end>
              2. To read exact numbered lines of a narrow snippet, output ONLY:
                 INSPECT_REASON: <exact question you need answered from this snippet>
                 STAGE_ACTION: INSPECT_LINES <File.cs>:<start>-<end>
              3. To inspect a summary file, output ONLY:
                 INSPECT_REASON: <exact question you need answered from this summary>
                 STAGE_ACTION: INSPECT_SUMMARY <File.cs>
            - Never abbreviate lists of controls, fields, or method calls with "etc." or "...". Explicitly name EVERY single item in both GENERAL_PLAN and each step's GOAL.
            - Every step in TARGETS_TO_MODIFY MUST use the exact spelling of field names, variable names, and method signatures defined under EXACT_NAMES in GENERAL_PLAN.
            When ready to output the final plan, output strictly in this format:
            THOUGHT: <internal reasoning>
            STAGE_ACTION: <CONTINUE_THINKING | FINAL_OUTPUT>
            GUIDANCE_APPLIED: <exact mapping of how GUIDANCE FOR LATEST PLAN is implemented in TARGETS_TO_MODIFY, or NONE if no guidance was given>
            GENERAL_PLAN:
            EXACT_NAMES: <comma-separated list of every exact new/modified field, control, and method name>
            SUMMARY: <concise architectural goal and cross-file rules>
            TARGETS_TO_MODIFY:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete, explicit list of every line/item to add or change strictly for LINES using EXACT_NAMES>
            """;

        Pattern inspectOutlinePattern = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_OUTLINE\\s+([^:\\s]+):(\\d+)-(\\d+)");
        Pattern inspectLinesPattern = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_LINES\\s+([^:\\s]+):(\\d+)-(\\d+)");
        Pattern inspectSummaryPattern = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_SUMMARY\\s+([^\\s]+)");

        List<String> inspectionNotes = new ArrayList<>();
        Set<String> alreadyInspected = new HashSet<>();
        List<InspectedSpan> inspectedSpans = new ArrayList<>();

        int maxInspections = Math.max(8, maxSteps * 2);
        int maxValidationRetries = Math.max(3, maxSteps);
        int inspectionCount = 0;
        int validationRetries = 0;

        while (true) {
            if (inspectionCount >= maxInspections) {
                int extra = interaction.awaitLimitIncreaseGate("Plan Inspections", maxInspections);
                if (extra > 0) {
                    maxInspections += extra;
                } else {
                    break;
                }
            }
            inspectionCount++;

            String notesBlock = formatOrSummarizeInspectionNotes(inspectionNotes);
            StringBuilder currentContext = new StringBuilder(basePlanContext);
            if (!notesBlock.isBlank()) {
                currentContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
            }

            String response = thinkLoop.executeLoop(planSysPrompt, currentContext.toString(), maxSteps);

            Matcher outlineMatch = inspectOutlinePattern.matcher(response);
            if (outlineMatch.find()) {
                String fileName = ensureCsExtension(outlineMatch.group(1).trim());
                int s = Integer.parseInt(outlineMatch.group(2));
                int e = Integer.parseInt(outlineMatch.group(3));
                int start = Math.min(s, e);
                int end = Math.max(s, e);
                String key = "OUTLINE:" + fileName + ":" + start + "-" + end;
                String reason = extractField(response, "INSPECT_REASON:");

                if (!alreadyInspected.add(key)) {
                    inspectionNotes.add("[" + fileName + ":" + start + "-" + end + "] Outline already inspected. Proceed with final plan.");
                    continue;
                }

                String outline = inspectRangeOutlineInChunks(
                        approvedUnderstanding,
                        relevantItemsManifest,
                        planGuidance,
                        fileName,
                        start,
                        end,
                        reason
                );
                inspectedSpans.add(new InspectedSpan(fileName, start, end));
                inspectionNotes.add("=== OUTLINE (" + fileName + ":" + start + "-" + end + ") ===\n" + outline);
                continue;
            }

            Matcher lineMatch = inspectLinesPattern.matcher(response);
            if (lineMatch.find()) {
                String fileName = ensureCsExtension(lineMatch.group(1).trim());
                int s = Integer.parseInt(lineMatch.group(2));
                int e = Integer.parseInt(lineMatch.group(3));
                int start = Math.min(s, e);
                int end = Math.max(s, e);
                String key = "LINES:" + fileName + ":" + start + "-" + end;
                String reason = extractField(response, "INSPECT_REASON:");

                if (!alreadyInspected.add(key)) {
                    inspectionNotes.add("[" + fileName + ":" + start + "-" + end + "] Already inspected. Proceed with final plan.");
                    continue;
                }

                String finding = inspectSingleSnippet(
                        approvedUnderstanding,
                        relevantItemsManifest,
                        planGuidance,
                        fileName,
                        start,
                        end,
                        reason
                );
                inspectedSpans.add(new InspectedSpan(fileName, start, end));
                inspectionNotes.add("=== FINDING (" + fileName + ":" + start + "-" + end + ") ===\n" + finding);
                continue;
            }

            Matcher sumMatch = inspectSummaryPattern.matcher(response);
            if (sumMatch.find()) {
                String fileName = ensureCsExtension(sumMatch.group(1).trim());
                String key = "SUMMARY:" + fileName;
                String reason = extractField(response, "INSPECT_REASON:");

                if (!alreadyInspected.add(key)) {
                    inspectionNotes.add("[Summary " + fileName + "] Already inspected. Proceed with final plan.");
                    continue;
                }

                String finding = inspectSingleSummary(
                        approvedUnderstanding,
                        relevantItemsManifest,
                        planGuidance,
                        fileName,
                        reason
                );
                inspectionNotes.add("=== SUMMARY FINDING (" + fileName + ") ===\n" + finding);
                continue;
            }

            String rawTargets = extractBlockAfter(response, "TARGETS_TO_MODIFY:");
            List<DiffAndPatchManager.PlanStep> parsedSteps = parseTargetManifest(rawTargets);
            String structuralError = validatePlanStepsAgainstFiles(parsedSteps, relevantItemsManifest, inspectedSpans);

            if (!structuralError.isBlank()) {
                if (validationRetries >= maxValidationRetries) {
                    int extra = interaction.awaitLimitIncreaseGate("Plan Validation Retries", maxValidationRetries);
                    if (extra > 0) {
                        maxValidationRetries += extra;
                    } else {
                        return response;
                    }
                }
                validationRetries++;
                System.out.println("  [Plan Structure Validation] Refinement needed. Requesting fix...");
                inspectionNotes.add("=== PLAN STRUCTURE VALIDATION (RETRY " + validationRetries + ") ===\n" + structuralError);
                continue;
            }

            if (planGuidance != null && !planGuidance.isBlank()) {
                String missingGuidance = verifyPlanAppliesGuidance(planGuidance, rawTargets);
                if (!missingGuidance.isBlank()) {
                    if (validationRetries >= maxValidationRetries) {
                        int extra = interaction.awaitLimitIncreaseGate("Plan Guidance Validation Retries", maxValidationRetries);
                        if (extra > 0) {
                            maxValidationRetries += extra;
                        } else {
                            return response;
                        }
                    }
                    validationRetries++;
                    System.out.println("  [Plan Guidance Check] Guidance not yet applied (" + missingGuidance + "). Retrying...");
                    inspectionNotes.add("=== GUIDANCE COMPLIANCE FAILURE (RETRY " + validationRetries + ") ===\n"
                            + missingGuidance
                            + "\nInspect the target file's summary, outline, or lines first if you lack exact line numbers, then regenerate TARGETS_TO_MODIFY.");
                    continue;
                }
            }

            return response;
        }

        StringBuilder forcedContext = new StringBuilder(basePlanContext);
        String notesBlock = formatOrSummarizeInspectionNotes(inspectionNotes);
        if (!notesBlock.isBlank()) {
            forcedContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
        }
        forcedContext.append("\n\n[SYSTEM: Do NOT request further inspections. Output STAGE_ACTION: FINAL_OUTPUT with GENERAL_PLAN and TARGETS_TO_MODIFY now.]");
        return thinkLoop.executeLoop(planSysPrompt, forcedContext.toString(), 1);
    }

    private String formatOrSummarizeInspectionNotes(List<String> inspectionNotes) {
        if (inspectionNotes.isEmpty()) {
            return "";
        }
        String combined = String.join("\n\n", inspectionNotes);
        if (combined.length() <= MAX_INSPECTION_NOTES_CHARS) {
            return combined;
        }
        System.out.println("  [Plan Inspector] Summarizing accumulated inspection notes to protect context budget...");
        String condensed = llamaClient.summarizeInternalContext("EXTRACTED INSPECTION NOTES", combined);
        inspectionNotes.clear();
        inspectionNotes.add(condensed);
        return condensed;
    }

    private String validatePlanStepsAgainstFiles(
            List<DiffAndPatchManager.PlanStep> steps,
            String relevantItemsManifest,
            List<InspectedSpan> inspectedSpans) throws IOException {

        if (steps.isEmpty()) {
            return "TARGETS_TO_MODIFY contained no valid steps.";
        }

        record ItemRange(String file, String type, String name, int start, int end) {}
        List<ItemRange> knownRanges = new ArrayList<>();
        Pattern p = Pattern.compile("FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?");
        if (relevantItemsManifest != null) {
            for (String line : relevantItemsManifest.split("\\r?\\n")) {
                Matcher m = p.matcher(line.trim());
                if (m.find()) {
                    int s = Integer.parseInt(m.group(4).trim());
                    int e = (m.group(5) != null) ? Integer.parseInt(m.group(5).trim()) : s;
                    knownRanges.add(new ItemRange(
                            m.group(1).trim(),
                            m.group(2).trim().toUpperCase(Locale.ROOT),
                            m.group(3).trim(),
                            Math.min(s, e),
                            Math.max(s, e)));
                }
            }
        }

        StringBuilder errors = new StringBuilder();
        for (DiffAndPatchManager.PlanStep step : steps) {
            Path filePath = workspaceDir.resolve(step.file);
            if (step.actionType == DiffAndPatchManager.ActionType.CREATE_FILE) {
                if (Files.exists(filePath)) {
                    errors.append(String.format("- Step %d uses CREATE_FILE for '%s', which already exists. Use MODIFY/INSERT_BEFORE/INSERT_AFTER instead.%n",
                            step.stepNumber, step.file));
                }
                continue;
            }

            if (!Files.exists(filePath)) {
                errors.append("- File not found: ").append(step.file).append("\n");
                continue;
            }
            List<String> lines = Files.readAllLines(filePath);
            if (step.startLine < 1 || step.endLine > lines.size()) {
                errors.append(String.format("- Step %d (%s) lines %d-%d exceed file length (%d lines).%n",
                        step.stepNumber, step.file, step.startLine, step.endLine, lines.size()));
                continue;
            }

            if ((step.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE
                    || step.actionType == DiffAndPatchManager.ActionType.INSERT_AFTER)
                    && step.startLine != step.endLine) {
                errors.append(String.format("- Step %d (%s) uses %s with multi-line range %d-%d. %s MUST use a single anchor line (e.g., %d-%d).%n",
                        step.stepNumber, step.file, step.actionType, step.startLine, step.endLine,
                        step.actionType, step.endLine, step.endLine));
            }

            for (ItemRange item : knownRanges) {
                if (!item.file.equals(step.file)) continue;

                if (step.targetName.contains(item.name) && (item.end - item.start) >= 5) {
                    boolean completelyOutside = step.endLine < item.start || step.startLine > item.end;
                    if (completelyOutside) {
                        String actualPreview = readNumberedLinesSlice(filePath, step.startLine, Math.min(step.endLine, step.startLine + 8));
                        errors.append(String.format(
                                "- Step %d claims TARGET '%s' (whose actual span is lines %d-%d in %s), but specifies LINES %d-%d which currently contains:%n%s%nInspect %s around the real target lines first and fix LINES.%n",
                                step.stepNumber, item.name, item.start, item.end, step.file,
                                step.startLine, step.endLine, actualPreview, step.file));
                    }
                }

                if (step.actionType == DiffAndPatchManager.ActionType.MODIFY
                        && item.type.equals("FUNCTION")
                        && step.startLine == item.start
                        && step.endLine == item.end
                        && (item.end - item.start) > 25) {
                    boolean rangeWasInspected = inspectedSpans.stream().anyMatch(sp ->
                            sp.file().equals(step.file)
                            && sp.end() >= item.start
                            && sp.start() <= item.end);
                    if (!rangeWasInspected) {
                        errors.append(String.format(
                                "- Step %d targets the entire span (%d-%d) of function '%s' in %s without inspecting its interior. Run INSPECT_OUTLINE %s:%d-%d first to locate exact internal anchor lines, then emit narrow INSERT_BEFORE, INSERT_AFTER, or MODIFY steps.%n",
                                step.stepNumber, item.start, item.end, item.name, step.file,
                                step.file, item.start, item.end));
                    }
                }
            }
        }
        return errors.toString().trim();
    }

    private String filterRelevantItemsForStep(String manifest, DiffAndPatchManager.PlanStep step) {
        if (manifest == null || manifest.isBlank()) {
            return "(None)";
        }
        String combinedTargetAndGoal = (step.targetName + " " + step.conceptualChange).toLowerCase(Locale.ROOT);
        Set<String> selected = new LinkedHashSet<>();

        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            Matcher nameMatcher = Pattern.compile("NAME:\\s*([^|]+)").matcher(trimmed);
            if (nameMatcher.find()) {
                String symName = nameMatcher.group(1).trim().toLowerCase(Locale.ROOT);
                // Strip return type / params if present to get core identifier
                String bareSym = symName.contains("(") ? symName.substring(0, symName.indexOf('(')).trim() : symName;
                if (bareSym.contains(" ")) {
                    bareSym = bareSym.substring(bareSym.lastIndexOf(' ') + 1).trim();
                }

                boolean nameMatches = (!symName.isEmpty() && combinedTargetAndGoal.contains(symName))
                        || (bareSym.length() >= 3 && combinedTargetAndGoal.contains(bareSym));
                if (nameMatches) {
                    selected.add(trimmed);
                }
            }
        }
        return selected.isEmpty() ? "(None)" : String.join("\n", selected);
    }

    private String inspectRangeOutlineInChunks(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String fileName,
            int startLine,
            int endLine,
            String inspectReason) throws IOException {

        Path filePath = workspaceDir.resolve(fileName);
        if (!Files.exists(filePath)) {
            return "File not found: " + fileName;
        }

        List<String> allLines = Files.readAllLines(filePath);
        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));

        System.out.printf("  [Plan Inspector] Mapping outline of %s:%d-%d in %d-line chunks...%n",
                fileName, boundedStart, boundedEnd, INSPECT_LINES_CHUNK_SIZE);

        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, fileName);
        String brief = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, fileName, boundedStart, boundedEnd, inspectReason);

        String sysPrompt = """
            Extract ONLY structural milestones and exact anchor line numbers from this numbered code chunk so a planner knows where to insert or edit without reading the whole function.
            Include:
            - Opening/closing braces of methods or blocks with exact line numbers
            - #region / #endregion markers and major section comments with exact line numbers
            - Key lifecycle calls (such as SuspendLayout, ResumeLayout, Controls.Add, event subscriptions) with exact line numbers
            Output NONE if this chunk contains no relevant landmarks or anchors.
            Output strictly in this format:
            LANDMARKS:
            <bullet points with exact line numbers, or NONE>
            """;

        StringBuilder combinedLandmarks = new StringBuilder();
        for (int cursor = boundedStart; cursor <= boundedEnd; cursor += INSPECT_LINES_CHUNK_SIZE) {
            int chunkEnd = Math.min(boundedEnd, cursor + INSPECT_LINES_CHUNK_SIZE - 1);
            String numberedChunk = readNumberedLinesSlice(filePath, cursor, chunkEnd);
            String userPrompt = "=== INSPECTION BRIEF ===\n" + brief
                    + "\n\n=== NUMBERED CHUNK (" + fileName + " LINES " + cursor + "-" + chunkEnd + ") ===\n"
                    + numberedChunk;

            String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
            String landmarks = extractBlockAfter(response, "LANDMARKS:");
            if (!landmarks.isBlank() && !landmarks.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                combinedLandmarks.append(landmarks.trim()).append("\n");
            }
        }

        return combinedLandmarks.isEmpty()
                ? "No structural landmarks found in lines " + boundedStart + "-" + boundedEnd + "."
                : combinedLandmarks.toString().trim();
    }

    private String inspectSingleSnippet(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String fileName,
            int startLine,
            int endLine,
            String inspectReason) throws IOException {

        Path filePath = workspaceDir.resolve(fileName);
        if (!Files.exists(filePath)) {
            return "File not found: " + fileName;
        }
        List<String> allLines = Files.readAllLines(filePath);
        if (allLines.isEmpty()) {
            return "File is empty: " + fileName;
        }

        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));

        System.out.printf("  [Plan Inspector] Opening single snippet %s:%d-%d...%n", fileName, boundedStart, boundedEnd);
        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, fileName);
        String snippetContext = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, fileName, boundedStart, boundedEnd, inspectReason);

        String sysPrompt = """
            Extract ONLY the concrete facts needed for planning from the single C# code snippet below.
            Include exact line numbers for modification ranges or insertion anchors, exact symbol names, and control-flow constraints.
            Output NONE if this chunk contains no relevant facts.
            Keep the output compact so it does not bloat planning context.
            Output strictly in this format:
            FINDINGS:
            <concise bullet points with exact line numbers and symbol names, or NONE>
            """;

        StringBuilder combinedFindings = new StringBuilder();
        for (int cursor = boundedStart; cursor <= boundedEnd; cursor += INSPECT_LINES_CHUNK_SIZE) {
            int chunkEnd = Math.min(boundedEnd, cursor + INSPECT_LINES_CHUNK_SIZE - 1);
            String numberedSlice = readNumberedLinesSlice(filePath, cursor, chunkEnd);
            String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + snippetContext
                    + "\n\n=== CODE SNIPPET (" + fileName + " LINES " + cursor + "-" + chunkEnd + ") ===\n"
                    + numberedSlice;

            String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
            String findings = extractBlockAfter(response, "FINDINGS:");
            String resolved = findings.isBlank() ? response.trim() : findings.trim();
            if (!resolved.isBlank() && !resolved.toUpperCase(Locale.ROOT).startsWith("NONE")) {
                combinedFindings.append(resolved).append("\n");
            }
        }

        return combinedFindings.isEmpty()
                ? "No relevant details found in lines " + boundedStart + "-" + boundedEnd + "."
                : combinedFindings.toString().trim();
    }

    private String inspectSingleSummary(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String fileName,
            String inspectReason) throws IOException {

        String baseName = fileName;
        if (baseName.toLowerCase(Locale.ROOT).endsWith(".summary")) {
            baseName = baseName.substring(0, baseName.length() - 8);
        } else if (baseName.toLowerCase(Locale.ROOT).endsWith(".cs")) {
            baseName = baseName.substring(0, baseName.length() - 3);
        }

        Path summaryPath = workspaceDir.resolve("SummarizedCS").resolve(baseName + ".summary");
        if (!Files.exists(summaryPath)) {
            return "Summary file not found for " + fileName;
        }

        System.out.printf("  [Plan Inspector] Inspecting summary %s one chunk at a time...%n", summaryPath.getFileName());
        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, baseName + ".cs");
        String snippetContext = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, baseName + ".cs", 1, 1, inspectReason);

        List<String> chunks = SummarizerEngine.chunkSummaryFile(summaryPath);
        StringBuilder combinedFindings = new StringBuilder();

        String sysPrompt = """
            Extract ONLY the concrete facts from this summary chunk that answer the SNIPPET-SPECIFIC CONTEXT.
            Output NONE if this chunk has no relevant details.
            Output strictly in this format:
            FINDINGS:
            <concise facts with exact line ranges, or NONE>
            """;

        for (int i = 0; i < chunks.size(); i++) {
            String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + snippetContext
                    + "\n\n=== SUMMARY CHUNK " + (i + 1) + "/" + chunks.size() + " ===\n" + chunks.get(i);
            String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
            String findings = extractBlockAfter(response, "FINDINGS:");
            if (!findings.isBlank() && !findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                combinedFindings.append(findings.trim()).append("\n");
            }
        }

        return combinedFindings.isEmpty() ? "No additional relevant entries found." : combinedFindings.toString().trim();
    }

    private String buildSnippetSpecificContext(
            String approvedUnderstanding,
            String fileManifestSubset,
            String planGuidance,
            String fileName,
            int startLine,
            int endLine,
            String inspectReason) {

        String sysPrompt = """
            Create a brief, focused inspection brief specific to the requested file/snippet based on the APPROVED UNDERSTANDING, USER PLAN GUIDANCE, and relevant item summary.
            Prioritize USER PLAN GUIDANCE when present. Keep it to 2-4 concise sentences stating exactly what to locate in this snippet.
            Output strictly in this format:
            INSPECTION_BRIEF: <focused context for inspecting this single snippet>
            """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("=== APPROVED UNDERSTANDING ===\n").append(approvedUnderstanding).append("\n\n");
        if (planGuidance != null && !planGuidance.isBlank()) {
            userPrompt.append("=== USER PLAN GUIDANCE (HIGHEST PRIORITY) ===\n").append(planGuidance).append("\n\n");
        }
        userPrompt.append("=== TARGET SNIPPET ===\n").append(fileName).append(" (Lines ").append(startLine).append("-").append(endLine).append(")\n\n");
        if (inspectReason != null && !inspectReason.isBlank()) {
            userPrompt.append("=== PLANNER QUESTION ===\n").append(inspectReason).append("\n\n");
        }
        if (fileManifestSubset != null && !fileManifestSubset.isBlank()) {
            userPrompt.append("=== RELEVANT SUMMARY ITEMS FOR THIS FILE ===\n").append(fileManifestSubset);
        }

        String response = llamaClient.chatCompletion(sysPrompt, userPrompt.toString());
        String brief = extractBlockAfter(response, "INSPECTION_BRIEF:");
        return brief.isBlank() ? approvedUnderstanding : brief;
    }

    private String verifyPlanAppliesGuidance(String planGuidance, String rawTargetsBlock) {
        if (rawTargetsBlock == null || rawTargetsBlock.isBlank()) {
            return "TARGETS_TO_MODIFY is empty.";
        }

        String sysPrompt = """
            Check whether TARGETS_TO_MODIFY concretely implements every requirement in USER PLAN GUIDANCE.
            - Verify that requested changes target the exact file(s) and locations requested by the guidance, not a different file.
            - If the guidance is fully implemented in TARGETS_TO_MODIFY, output GUIDANCE_MET: YES and MISSING: NONE.
            - Otherwise output GUIDANCE_MET: NO and state concisely what is missing or contradicts the guidance.
            Output strictly in this format:
            GUIDANCE_MET: <YES | NO>
            MISSING: <NONE, or concise description of what TARGETS_TO_MODIFY failed to apply>
            """;

        String userPrompt = "=== USER PLAN GUIDANCE ===\n" + planGuidance
                + "\n\n=== TARGETS_TO_MODIFY ===\n" + rawTargetsBlock;

        String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
        String met = extractField(response, "GUIDANCE_MET:").toUpperCase(Locale.ROOT);
        if (met.contains("YES") && !met.contains("NO")) {
            return "";
        }
        String missing = extractBlockAfter(response, "MISSING:");
        return (missing.isBlank() || missing.equalsIgnoreCase("NONE"))
                ? "TARGETS_TO_MODIFY did not apply: " + planGuidance
                : missing;
    }

    private String ensureCsExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".cs") || lower.endsWith(".summary")) {
            return fileName;
        }
        return fileName + ".cs";
    }

    public record ExecuteResult(
            Set<Path> modifiedFiles,
            Map<Path, String> perFileDiffs,
            Map<Integer, String> perStepDiffs,
            String combinedDiffs) {}

    private ExecuteResult runExecuteStage(
            PlanResult planResult,
            String relevantItemsManifest,
            String verifyFeedback,
            int maxSteps,
            Set<Path> activeTrackedFiles) throws IOException {

        System.out.println("\n--- STAGE 4: EXECUTE ---");

        List<DiffAndPatchManager.PlanStep> workingSteps = cloneSteps(planResult.steps());
        Set<Path> targetFiles = new LinkedHashSet<>();
        for (DiffAndPatchManager.PlanStep s : workingSteps) {
            targetFiles.add(workspaceDir.resolve(s.file).toAbsolutePath().normalize());
        }
        diffManager.initDiffTracking(targetFiles);

        PromptLedger tempBuilder = new PromptLedger("");
        Map<Integer, String> perStepDiffs = new LinkedHashMap<>();

        for (int i = 0; i < workingSteps.size(); i++) {
            DiffAndPatchManager.PlanStep step = workingSteps.get(i);
            Path csFile = workspaceDir.resolve(step.file).toAbsolutePath().normalize();
            List<DiffAndPatchManager.PlanStep> remainingSteps = workingSteps.subList(i + 1, workingSteps.size());

            System.out.printf("Executing Step %d/%d [%s] on %s [Lines %d-%d]...%n",
                    i + 1, workingSteps.size(), step.actionType, step.file, step.startLine, step.endLine);

            String stepDependencies = filterRelevantItemsForStep(relevantItemsManifest, step);
            String stepVerifyFeedback = filterVerifyFeedbackForStep(verifyFeedback, step);

            List<String> generatedLines = executeStepWithAutoRetry(
                    tempBuilder,
                    planResult.generalPlan(),
                    step,
                    csFile,
                    stepDependencies,
                    stepVerifyFeedback,
                    maxSteps
            );

            String stepDiff = diffManager.applyStepAndGenerateDiff(csFile, step, generatedLines, remainingSteps);
            activeTrackedFiles.add(csFile);
            perStepDiffs.put(step.stepNumber, stepDiff);
        }

        Map<Path, String> perFileDiffs = new LinkedHashMap<>();
        StringBuilder combinedCleanDiffs = new StringBuilder();
        for (Path csFile : targetFiles) {
            String diffContent = diffManager.readDiffFile(csFile);
            if (!diffContent.isBlank()) {
                perFileDiffs.put(csFile, diffContent);
                combinedCleanDiffs.append(diffContent).append("\n\n");
            }
        }

        String combined = combinedCleanDiffs.toString().trim();
        System.out.println("\n=== GENERATED GIT-STYLE DIFFS ===\n" + (combined.isEmpty() ? "(No diffs generated)" : combined));
        return new ExecuteResult(targetFiles, perFileDiffs, perStepDiffs, combined);
    }

    private String filterVerifyFeedbackForStep(String verifyFeedback, DiffAndPatchManager.PlanStep step) {
        if (verifyFeedback == null || verifyFeedback.isBlank()) {
            return "";
        }
        List<String> matched = new ArrayList<>();
        String stepTag = "[FILE: " + step.file + " | STEP: " + step.stepNumber + "]";
        String fileTag = "[FILE: " + step.file + "]";

        for (String line : verifyFeedback.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith(stepTag)
                    || trimmed.startsWith(fileTag)
                    || trimmed.startsWith("[CROSS-FILE]")
                    || !trimmed.startsWith("[FILE:")) {
                matched.add(trimmed);
            }
        }
        return String.join("\n", matched);
    }

    private List<String> executeStepWithAutoRetry(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            Path csFile,
            String stepDependencies,
            String stepVerifyFeedback,
            int maxRetries) throws IOException {

        String readOnlyBefore = "";
        String targetSlice = "";
        String readOnlyAfter = "";

        if (step.actionType == DiffAndPatchManager.ActionType.MODIFY) {
            readOnlyBefore = readContextWindow(csFile, step.startLine - 4, step.startLine - 1);
            targetSlice = readLinesSlice(csFile, step.startLine, step.endLine);
            readOnlyAfter = readContextWindow(csFile, step.endLine + 1, step.endLine + 4);
        } else if (step.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
            readOnlyBefore = readContextWindow(csFile, step.startLine - 6, step.startLine - 1);
            readOnlyAfter = readContextWindow(csFile, step.startLine, step.startLine + 6);
        } else if (step.actionType == DiffAndPatchManager.ActionType.INSERT_AFTER) {
            readOnlyBefore = readContextWindow(csFile, step.endLine - 6, step.endLine);
            readOnlyAfter = readContextWindow(csFile, step.endLine + 1, step.endLine + 6);
        }

        String feedback = "";
        String lastValidCandidate = null;

        String actionInstruction = switch (step.actionType) {
            case MODIFY -> "Replace ONLY the TARGET CODE SLICE TO REPLACE with complete, verbatim C# lines. Never use ellipsis comments like '// ... existing code ...' and do NOT include READ-ONLY context lines.";
            case INSERT_BEFORE -> "Output ONLY the brand-new C# code lines to insert immediately BEFORE the anchor shown at the start of READ-ONLY CONTEXT AFTER. Do NOT repeat existing lines or use placeholder comments.";
            case INSERT_AFTER -> "Output ONLY the brand-new C# code lines to insert immediately AFTER the anchor shown at the end of READ-ONLY CONTEXT BEFORE. Do NOT repeat existing lines or use placeholder comments.";
            case CREATE_FILE -> "Output the complete C# source code for the brand-new file without any placeholder comments.";
        };

        String mutateSysPrompt = """
            Implement the STEP TO EXECUTE in valid C# matching surrounding indentation and naming.
            If PREVIOUS VERIFICATION ISSUES TO FIX is present, you MUST apply those fixes in addition to the step goal.
            Keep your internal reasoning brief and direct so you leave ample room for the full C# code output.
            """ + actionInstruction + """
            Output strictly in this format:
            THOUGHT: <1-2 concise sentences>
            STAGE_ACTION: FINAL_OUTPUT
            MODIFIED_CODE_START
            <exact C# code lines>
            MODIFIED_CODE_END
            """;

        for (int attempt = 1; attempt <= Math.max(1, maxRetries); attempt++) {
            String execContext = contextBuilder.buildExecuteContext(
                    generalPlan,
                    step,
                    stepDependencies,
                    readOnlyBefore,
                    targetSlice,
                    readOnlyAfter,
                    stepVerifyFeedback
            );
            if (!feedback.isBlank()) {
                execContext += "\n\n=== PREVIOUS ATTEMPT ISSUE ===\n" + feedback;
            }

            String mutationResponse = thinkLoop.executeLoop(mutateSysPrompt, execContext, 1);
            String newCodeBlock = extractBetween(mutationResponse, "MODIFIED_CODE_START", "MODIFIED_CODE_END");

            if (newCodeBlock.equals(mutationResponse.trim()) || newCodeBlock.isBlank()) {
                feedback = "Formatting Error: Wrap non-empty C# code between MODIFIED_CODE_START and MODIFIED_CODE_END.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " missing code markers. Retrying...");
                continue;
            }

            if (containsElisionPlaceholder(newCodeBlock)) {
                feedback = "Placeholder Error: Do NOT omit code with '// ...' or ellipsis comments. Output exact, complete code lines only.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " used elision placeholder. Retrying...");
                continue;
            }

            if (step.actionType == DiffAndPatchManager.ActionType.MODIFY && newCodeBlock.trim().equals(targetSlice.trim())) {
                feedback = "No-Op Error: You returned the exact unchanged original code. Apply the requested GOAL changes.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " returned unchanged code. Retrying...");
                continue;
            }

            if (!hasBalancedBraces(step.actionType, targetSlice, newCodeBlock)) {
                feedback = "Syntax Error: Unbalanced '{' or '}' braces in generated code.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " failed brace check. Retrying...");
                continue;
            }

            lastValidCandidate = newCodeBlock;

            String validateSysPrompt = """
                Verify whether the GENERATED CODE implements EVERY item in STEP TO EXECUTE and any VERIFICATION ISSUES TO FIX with exact identifier names.
                - Check every single field name, method name, and item listed in STEP TO EXECUTE and SHARED CONTRACT.
                - Fail if ANY item is omitted, abbreviated, or uses a different identifier spelling (for example missing underscore or different suffix).
                - If VERIFICATION ISSUES TO FIX is present, it overrides any conflicting wording in STEP TO EXECUTE.
                Keep REASON to 1-2 short sentences naming the exact missing or mismatched identifier.
                Output strictly:
                ADHERENCE_VERDICT: <PASSED | FAILED>
                REASON: <concise explanation>
                """;
            String validateUserPrompt = "=== SHARED CONTRACT (EXACT IDENTIFIERS) ===\n" + generalPlan
                    + "\n\n=== STEP TO EXECUTE ===\n"
                    + "ACTION: " + step.actionType + "\nGOAL: " + step.conceptualChange
                    + (stepVerifyFeedback.isBlank()
                        ? "" : "\n\n=== VERIFICATION ISSUES TO FIX (AUTHORITATIVE OVERRIDE) ===\n" + stepVerifyFeedback)
                    + (step.actionType == DiffAndPatchManager.ActionType.MODIFY
                        ? "\n\n=== ORIGINAL CODE SLICE ===\n" + targetSlice : "")
                    + "\n\n=== GENERATED CODE ===\n" + newCodeBlock;

            String valResponse = llamaClient.chatCompletion(validateSysPrompt, validateUserPrompt);
            String verdict = extractField(valResponse, "ADHERENCE_VERDICT:");
            String reason = extractField(valResponse, "REASON:");

            if (verdict.toUpperCase(Locale.ROOT).contains("PASSED")) {
                System.out.println("  [Execute Validation] Step " + step.stepNumber + " passed on attempt " + attempt + ".");
                return Arrays.asList(newCodeBlock.split("\\r?\\n", -1));
            }

            feedback = reason;
            System.out.println("  [Execute Validation] Attempt " + attempt + " failed (" + feedback + "). Retrying...");
        }

        if (lastValidCandidate != null) {
            System.out.println("  [Execute] Using last syntax-valid candidate for Step " + step.stepNumber + " (Stage 5 Verify will validate).");
            return Arrays.asList(lastValidCandidate.split("\\r?\\n", -1));
        }

        throw new IllegalStateException("Step " + step.stepNumber + " (" + step.file + ") failed to produce valid code after " + maxRetries + " attempts.");
    }

    private boolean containsElisionPlaceholder(String code) {
        return Pattern.compile("(?m)^\\s*(?://|/\\*)\\s*\\.{3}.*$").matcher(code).find();
    }

    private record VerifyOutcome(boolean passed, String missingOrFixes, String summary) {}
    private record StepVerifyOutcome(boolean passed, String missingOrFixes, String summary, String implementedSignatures) {}

    private VerifyOutcome runVerifyStage(PlanResult planResult, ExecuteResult execResult, int maxSteps) {
        System.out.println("\n--- STAGE 5: VERIFY ---");

        if (execResult.combinedDiffs().isBlank()) {
            return new VerifyOutcome(false, "[CROSS-FILE] No code changes were produced.", "Empty diff set.");
        }

        Map<Path, String> diffsToVerify = execResult.perFileDiffs().isEmpty()
                ? parsePerFileDiffsFromCombined(execResult.combinedDiffs())
                : execResult.perFileDiffs();

        // 1. Programmatic coverage pre-check: ensure every planned file & step produced changes
        StringBuilder coverageErrors = new StringBuilder();
        Set<String> modifiedFileNames = new HashSet<>();
        for (Path p : diffsToVerify.keySet()) {
            modifiedFileNames.add(p.getFileName().toString());
        }
        Set<String> reportedMissingFiles = new HashSet<>();
        for (DiffAndPatchManager.PlanStep step : planResult.steps()) {
            if (!modifiedFileNames.contains(step.file) && reportedMissingFiles.add(step.file)) {
                coverageErrors.append(String.format("[FILE: %s] Planned file had no diff generated.%n", step.file));
            }
            if (!execResult.perStepDiffs().isEmpty()) {
                String sDiff = execResult.perStepDiffs().getOrDefault(step.stepNumber, "");
                if (sDiff.isBlank()) {
                    coverageErrors.append(String.format("[FILE: %s | STEP: %d] Planned step produced an empty diff.%n",
                            step.file, step.stepNumber));
                }
            }
        }
        if (coverageErrors.length() > 0) {
            String err = coverageErrors.toString().trim();
            return new VerifyOutcome(false, err, "Coverage check failed: missing planned file/step changes.");
        }

        String fullPlanText = formatApprovedPlanForVerify(planResult);

        // 2. Fast path: entire plan + combined diffs fit within single-verify context budget
        if (fullPlanText.length() + execResult.combinedDiffs().length() <= MAX_SINGLE_VERIFY_CHARS) {
            System.out.println("Verifying complete plan and combined diffs in a single pass...");
            return verifySingleWholePass(fullPlanText, execResult.combinedDiffs(), maxSteps);
        }

        // 3. Budget-exceeded path:
        //    Phase A: Verify each planned step separately with its exact diff (never truncating plans)
        //    Phase B: Cross-file / cross-step holistic integration check to ensure all changes meet the entire plan together
        System.out.println("Combined plan + diffs exceed single-call budget. Running per-step verification + cross-file integration check...");

        boolean allPassed = true;
        StringBuilder allMissing = new StringBuilder();
        StringBuilder allSummaries = new StringBuilder();
        StringBuilder perStepFindings = new StringBuilder();

        for (DiffAndPatchManager.PlanStep step : planResult.steps()) {
            String stepDiff = execResult.perStepDiffs().getOrDefault(step.stepNumber, "");
            if (stepDiff.isBlank()) {
                Path filePath = workspaceDir.resolve(step.file).toAbsolutePath().normalize();
                stepDiff = diffsToVerify.getOrDefault(filePath, "");
            }

            List<String> diffBlocks = splitDiffIntoHunkBlocks(step.file, stepDiff);
            if (diffBlocks.isEmpty()) {
                allPassed = false;
                String msg = String.format("[FILE: %s | STEP: %d] No diff hunks available for step.", step.file, step.stepNumber);
                allMissing.append(msg).append("\n");
                perStepFindings.append(msg).append("\n");
                continue;
            }

            boolean stepPassed = true;
            StringBuilder stepBlockSummaries = new StringBuilder();
            StringBuilder stepSignatures = new StringBuilder();

            for (int b = 0; b < diffBlocks.size(); b++) {
                System.out.printf("Verifying Step %d (%s, Block %d/%d)...%n",
                        step.stepNumber, step.file, b + 1, diffBlocks.size());
                StepVerifyOutcome blockOutcome = verifyPlanStepBlock(
                        planResult.generalPlan(), step, diffBlocks.get(b), maxSteps);

                stepBlockSummaries.append(blockOutcome.summary()).append(" ");
                if (!blockOutcome.implementedSignatures().isBlank()
                        && !blockOutcome.implementedSignatures().equalsIgnoreCase("NONE")) {
                    stepSignatures.append(blockOutcome.implementedSignatures()).append("; ");
                }

                if (!blockOutcome.passed()) {
                    stepPassed = false;
                    allPassed = false;
                    allMissing.append(String.format("[FILE: %s | STEP: %d] %s%n",
                            step.file, step.stepNumber, blockOutcome.missingOrFixes()));
                }
            }

            String stepSummaryLine = String.format("Step %d [%s %s Lines %d-%d] (%s): %s",
                    step.stepNumber, step.actionType, step.file, step.startLine, step.endLine,
                    stepPassed ? "PASSED" : "FAILED", stepBlockSummaries.toString().trim());
            allSummaries.append(stepSummaryLine).append("\n");

            perStepFindings.append(stepSummaryLine).append("\n");
            if (stepSignatures.length() > 0) {
                perStepFindings.append("  IMPLEMENTED_SIGNATURES: ").append(stepSignatures.toString().trim()).append("\n");
            }
        }

        // Phase B: Cross-file / holistic integration validation
        System.out.println("Running holistic cross-file / cross-step integration verification...");
        VerifyOutcome integrationOutcome = verifyCrossStepIntegration(fullPlanText, perStepFindings.toString().trim(), maxSteps);
        allSummaries.append("[INTEGRATION]: ").append(integrationOutcome.summary()).append("\n");
        if (!integrationOutcome.passed()) {
            allPassed = false;
            allMissing.append("[CROSS-FILE] ").append(integrationOutcome.missingOrFixes()).append("\n");
        }

        return new VerifyOutcome(allPassed, allMissing.toString().trim(), allSummaries.toString().trim());
    }

    private VerifyOutcome verifySingleWholePass(String planText, String diffText, int maxSteps) {
        PromptLedger tempBuilder = new PromptLedger("");
        String verifyContext = tempBuilder.buildVerifyContext(planText, diffText);

        String sysPrompt = """
            Verify whether the CHANGE FILES (GIT DIFFS) completely and accurately implement EVERY planned step and cross-file contract in APPROVED PLAN.
            - Check that EVERY identifier name (fields, methods, controls, event handlers) matches APPROVED PLAN character-for-character across all files.
            - Fail with VERDICT: FAILED or UNSURE if ANY step or item was omitted, partially implemented, mismatched across files, or introduced syntax/logic errors.
            - Prefix each item in MISSING_OR_FIXES with [FILE: <File.cs> | STEP: <N>] or [CROSS-FILE].
            Output strictly in this format:
            THOUGHT: <step-by-step verification>
            STAGE_ACTION: <CONTINUE_THINKING | FINAL_OUTPUT>
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            MISSING_OR_FIXES: <prefixed list of exact missing items or mismatched identifiers, or NONE>
            VERIFICATION_SUMMARY: <concise summary of verification result>
            """;

        String response = thinkLoop.executeLoop(sysPrompt, verifyContext, maxSteps);
        return parseVerifyResponse(response);
    }

    private StepVerifyOutcome verifyPlanStepBlock(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String diffBlock,
            int maxSteps) {

        PromptLedger tempBuilder = new PromptLedger("");
        String verifyContext = tempBuilder.buildVerifyStepContext(generalPlan, step, diffBlock);

        String sysPrompt = """
            Verify whether STEP DIFF accurately implements PLANNED STEP TO VERIFY using exact identifier names from GENERAL PLAN.
            - Check that every field, method, control, and statement requested in PLANNED STEP TO VERIFY is present and spelled character-for-character as in GENERAL PLAN.
            - Fail with VERDICT: FAILED or UNSURE if anything in PLANNED STEP TO VERIFY is missing, incomplete, or mismatched.
            - Under IMPLEMENTED_SIGNATURES, list the exact field names, method signatures, control names, and cross-file calls actually added/modified in STEP DIFF so a subsequent integration check can validate cross-file consistency.
            Output strictly in this format:
            THOUGHT: <step-by-step verification>
            STAGE_ACTION: <CONTINUE_THINKING | FINAL_OUTPUT>
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            IMPLEMENTED_SIGNATURES: <comma-separated exact symbols/signatures/calls seen in STEP DIFF, or NONE>
            MISSING_OR_FIXES: <exact missing item or mismatched identifier, or NONE>
            VERIFICATION_SUMMARY: <concise summary>
            """;

        String response = thinkLoop.executeLoop(sysPrompt, verifyContext, maxSteps);
        VerifyOutcome base = parseVerifyResponse(response);
        String signatures = extractField(response, "IMPLEMENTED_SIGNATURES:");
        return new StepVerifyOutcome(base.passed(), base.missingOrFixes(), base.summary(), signatures);
    }

    private VerifyOutcome verifyCrossStepIntegration(String fullApprovedPlan, String perStepFindings, int maxSteps) {
        PromptLedger tempBuilder = new PromptLedger("");
        String integrationContext = tempBuilder.buildVerifyIntegrationContext(fullApprovedPlan, perStepFindings);

        String sysPrompt = """
            Perform a holistic cross-file and cross-step integration check using FULL APPROVED PLAN and PER-STEP VERIFICATION FINDINGS & IMPLEMENTED SIGNATURES.
            Verify:
            1. Together, do all steps cover 100% of FULL APPROVED PLAN with no missing step or unfulfilled requirement?
            2. Do all cross-file identifiers (field names, method signatures, event handlers, control names, types) in IMPLEMENTED_SIGNATURES match character-for-character across files?
            3. Are there any contradictions or missing wiring between steps split across different files?
            Fail with VERDICT: FAILED or UNSURE if any cross-file mismatch, missing wiring, or unfulfilled plan requirement exists.
            Output strictly in this format:
            THOUGHT: <cross-file integration reasoning>
            STAGE_ACTION: <CONTINUE_THINKING | FINAL_OUTPUT>
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            MISSING_OR_FIXES: <exact cross-file mismatch or missing plan requirement, or NONE>
            VERIFICATION_SUMMARY: <concise summary of holistic verification>
            """;

        String response = thinkLoop.executeLoop(sysPrompt, integrationContext, maxSteps);
        return parseVerifyResponse(response);
    }

    private VerifyOutcome parseVerifyResponse(String response) {
        String verdict = extractField(response, "VERDICT:").toUpperCase(Locale.ROOT);
        String confidence = extractField(response, "CONFIDENCE:").toUpperCase(Locale.ROOT);
        String missing = extractBlockAfter(response, "MISSING_OR_FIXES:");
        int summaryIdx = missing.indexOf("VERIFICATION_SUMMARY:");
        if (summaryIdx != -1) {
            missing = missing.substring(0, summaryIdx).trim();
        }
        String summary = extractBlockAfter(response, "VERIFICATION_SUMMARY:");

        boolean isPassed = verdict.contains("PASSED")
                && !verdict.contains("FAILED")
                && !verdict.contains("UNSURE")
                && !confidence.contains("LOW");

        if (!isPassed && (missing.isBlank() || missing.equalsIgnoreCase("NONE"))) {
            missing = summary.isBlank() ? "Verification failed or had low confidence." : summary;
        }

        return new VerifyOutcome(isPassed, missing, summary);
    }

    private void regenerateSummariesForFiles(Set<Path> csFiles) throws IOException {
        for (Path csFile : csFiles) {
            if (Files.exists(csFile) && csFile.toString().toLowerCase(Locale.ROOT).endsWith(".cs")) {
                System.out.println("Updating summary via SummarizerEngine for: " + csFile.getFileName() + "...");
                summarizer.summarizeFile(csFile);
            }
        }
    }

    private List<DiffAndPatchManager.PlanStep> cloneSteps(List<DiffAndPatchManager.PlanStep> original) {
        List<DiffAndPatchManager.PlanStep> copy = new ArrayList<>();
        for (DiffAndPatchManager.PlanStep s : original) {
            copy.add(new DiffAndPatchManager.PlanStep(
                    s.stepNumber, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange));
        }
        return copy;
    }

    private String formatApprovedPlanForVerify(PlanResult planResult) {
        StringBuilder sb = new StringBuilder();
        sb.append("GENERAL PLAN:\n").append(planResult.generalPlan()).append("\n\nPLANNED STEPS:\n");
        for (DiffAndPatchManager.PlanStep s : planResult.steps()) {
            sb.append(String.format("%d. [%s] %s (%s) [Lines %d-%d]: %s%n",
                    s.stepNumber, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange));
        }
        return sb.toString().trim();
    }

    private String readLinesSlice(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file)) {
            return "";
        }
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty()) {
            return "";
        }

        int minLine = Math.min(startLine, endLine);
        int maxLine = Math.max(startLine, endLine);
        if (minLine > all.size()) {
            return "";
        }

        int s = Math.max(0, Math.min(minLine - 1, all.size() - 1));
        int e = Math.max(s + 1, Math.min(all.size(), maxLine));
        return String.join("\n", all.subList(s, e));
    }

    private String readNumberedLinesSlice(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file)) {
            return "[File not found: " + file.getFileName() + "]";
        }
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty()) {
            return "[File is empty]";
        }

        int minLine = Math.max(1, Math.min(startLine, endLine));
        int maxLine = Math.min(all.size(), Math.max(startLine, endLine));
        if (minLine > all.size()) {
            return "[Requested lines exceed EOF (" + all.size() + " lines)]";
        }

        StringBuilder sb = new StringBuilder();
        for (int lineNum = minLine; lineNum <= maxLine; lineNum++) {
            sb.append(lineNum).append(": ").append(all.get(lineNum - 1)).append("\n");
        }
        return sb.toString().trim();
    }

    private String readContextWindow(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file) || endLine < 1 || endLine < startLine) {
            return "";
        }
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty() || startLine > all.size()) {
            return "";
        }
        int s = Math.max(0, startLine - 1);
        int e = Math.min(all.size(), endLine);
        if (s >= e) {
            return "";
        }
        return String.join("\n", all.subList(s, e));
    }

    private String enrichManifestWithShortSnippets(String manifest) throws IOException {
        if (manifest.isBlank()) return "";

        Pattern p = Pattern.compile("FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*[^|]+\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?");
        StringBuilder enriched = new StringBuilder();

        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            Matcher m = p.matcher(trimmed);
            if (m.find() && !trimmed.contains("| SNIPPET:")) {
                String fileName = m.group(1).trim();
                int start = Integer.parseInt(m.group(3).trim());
                int end = (m.group(4) != null) ? Integer.parseInt(m.group(4).trim()) : start;
                if (Math.abs(end - start) <= 2) {
                    Path csPath = workspaceDir.resolve(fileName);
                    String snippet = readLinesSlice(csPath, start, end).replaceAll("\\s+", " ").trim();
                    if (!snippet.isEmpty() && snippet.length() <= 160) {
                        enriched.append(trimmed).append(" | SNIPPET: ").append(snippet).append("\n");
                        continue;
                    }
                }
            }
            enriched.append(trimmed).append("\n");
        }
        return enriched.toString().trim();
    }

    private List<DiffAndPatchManager.PlanStep> parseTargetManifest(String rawTargets) {
        List<DiffAndPatchManager.PlanStep> rawList = new ArrayList<>();
        Pattern p = Pattern.compile(
                "(?:ACTION:\\s*(MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE)\\s*\\|\\s*)?"
                + "FILE:\\s*([^|]+)\\|\\s*TARGET:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?\\s*\\|\\s*GOAL:\\s*(.+)",
                Pattern.CASE_INSENSITIVE
        );

        for (String line : rawTargets.split("\\r?\\n")) {
            Matcher m = p.matcher(line.trim());
            if (m.find()) {
                String actionStr = (m.group(1) != null) ? m.group(1).trim().toUpperCase(Locale.ROOT) : "MODIFY";
                DiffAndPatchManager.ActionType actionType = DiffAndPatchManager.ActionType.valueOf(actionStr);

                String file = m.group(2).trim();
                String lowerFile = file.toLowerCase(Locale.ROOT);
                if (lowerFile.endsWith(".summary") || lowerFile.contains("summarizedcs")) {
                    System.out.println("  [Security Guard] Ignoring modification target on summary file: " + file);
                    continue;
                }
                String target = m.group(3).trim();
                int start = Integer.parseInt(m.group(4).trim());
                int end = (m.group(5) != null) ? Integer.parseInt(m.group(5).trim()) : start;
                String goal = m.group(6).trim();

                rawList.add(new DiffAndPatchManager.PlanStep(
                        0, actionType, file, target, Math.min(start, end), Math.max(start, end), goal));
            }
        }

        List<DiffAndPatchManager.PlanStep> filtered = rawList.stream()
                .filter(candidate -> {
                    if (candidate.actionType != DiffAndPatchManager.ActionType.MODIFY) return true;
                    int span = candidate.endLine - candidate.startLine;
                    if (span <= 250) return true;
                    boolean hasSmallerChild = rawList.stream().anyMatch(other ->
                            other != candidate
                            && other.actionType == DiffAndPatchManager.ActionType.MODIFY
                            && other.file.equals(candidate.file)
                            && other.startLine >= candidate.startLine
                            && other.endLine <= candidate.endLine
                            && (other.endLine - other.startLine) < span);
                    return !hasSmallerChild;
                })
                .toList();

        List<DiffAndPatchManager.PlanStep> sorted = new ArrayList<>(filtered);
        sorted.sort(Comparator.comparing((DiffAndPatchManager.PlanStep s) -> s.file)
                .thenComparingInt(s -> s.startLine)
                .thenComparingInt(s -> actionSortOrder(s.actionType))
                .thenComparingInt(s -> s.endLine));

        List<DiffAndPatchManager.PlanStep> merged = new ArrayList<>();
        for (DiffAndPatchManager.PlanStep current : sorted) {
            if (merged.isEmpty()) {
                merged.add(current);
                continue;
            }
            DiffAndPatchManager.PlanStep prev = merged.get(merged.size() - 1);
            if (prev.actionType == DiffAndPatchManager.ActionType.MODIFY
                    && current.actionType == DiffAndPatchManager.ActionType.MODIFY
                    && prev.file.equals(current.file)
                    && current.startLine <= prev.endLine) {
                int newStart = Math.min(prev.startLine, current.startLine);
                int newEnd = Math.max(prev.endLine, current.endLine);
                String newTarget = prev.targetName.equals(current.targetName)
                        ? prev.targetName
                        : prev.targetName + " + " + current.targetName;
                String newGoal = prev.conceptualChange.contains(current.conceptualChange)
                        ? prev.conceptualChange
                        : prev.conceptualChange + " | Also (" + current.targetName + "): " + current.conceptualChange;

                merged.set(merged.size() - 1, new DiffAndPatchManager.PlanStep(
                        0, DiffAndPatchManager.ActionType.MODIFY, prev.file, newTarget, newStart, newEnd, newGoal));
            } else {
                merged.add(current);
            }
        }

        List<DiffAndPatchManager.PlanStep> numbered = new ArrayList<>();
        for (int i = 0; i < merged.size(); i++) {
            DiffAndPatchManager.PlanStep s = merged.get(i);
            numbered.add(new DiffAndPatchManager.PlanStep(
                    i + 1, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange));
        }
        return numbered;
    }

    private int actionSortOrder(DiffAndPatchManager.ActionType type) {
        return switch (type) {
            case INSERT_BEFORE -> 0;
            case MODIFY -> 1;
            case INSERT_AFTER -> 2;
            case CREATE_FILE -> 3;
        };
    }

    private String extractRelevantItemsForFile(String manifest, String fileName) {
        if (manifest == null || manifest.isBlank()) {
            return "(None listed)";
        }
        Set<String> uniqueLines = new LinkedHashSet<>();
        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.contains(fileName)) {
                uniqueLines.add(trimmed);
            }
        }
        return uniqueLines.isEmpty() ? "(None listed)" : String.join("\n", uniqueLines);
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

    private String extractField(String text, String prefix) {
        for (String line : text.split("\\r?\\n")) {
            if (line.trim().startsWith(prefix)) {
                return line.trim().substring(prefix.length()).trim();
            }
        }
        return "";
    }

    private String extractBlockAfter(String text, String header) {
        int idx = text.indexOf(header);
        if (idx == -1) return "";
        return text.substring(idx + header.length()).trim();
    }

    private String extractBetween(String text, String startMarker, String endMarker) {
        int s = text.indexOf(startMarker);
        int e = text.indexOf(endMarker);
        if (s == -1 || e == -1 || e <= s) return text.trim();
        return text.substring(s + startMarker.length(), e).trim();
    }

    private String extractItemKey(String line) {
        Pattern p = Pattern.compile("FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+(?:-\\d+)?)");
        Matcher m = p.matcher(line);
        if (m.find()) {
            return (m.group(1).trim() + "|" + m.group(2).trim() + "|" + m.group(3).trim() + "|" + m.group(4).trim()).toUpperCase(Locale.ROOT);
        }
        return line.toUpperCase(Locale.ROOT);
    }

    private String filterRedundantClassSpans(String rawManifest) {
        if (rawManifest.isBlank()) return "";

        record ManifestEntry(String rawLine, String file, String type, int start, int end) {}
        List<ManifestEntry> entries = new ArrayList<>();
        Pattern p = Pattern.compile("FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*[^|]+\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?");

        for (String line : rawManifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = p.matcher(trimmed);
            if (m.find()) {
                String file = m.group(1).trim();
                String lowerFile = file.toLowerCase(Locale.ROOT);
                if (lowerFile.endsWith(".summary") || lowerFile.contains("summarizedcs")) continue;
                String type = m.group(2).trim().toUpperCase(Locale.ROOT);
                int s = Integer.parseInt(m.group(3).trim());
                int e = (m.group(4) != null) ? Integer.parseInt(m.group(4).trim()) : s;
                entries.add(new ManifestEntry(trimmed, file, type, Math.min(s, e), Math.max(s, e)));
            } else {
                entries.add(new ManifestEntry(trimmed, "", "OTHER", -1, -1));
            }
        }

        StringBuilder cleaned = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();

        for (ManifestEntry cur : entries) {
            if ((cur.type.equals("CLASS") || cur.type.equals("STRUCT")) && (cur.end - cur.start) > 30) {
                boolean hasChildFunctionOrSlice = entries.stream().anyMatch(other ->
                        other != cur
                        && other.file.equals(cur.file)
                        && (other.type.equals("FUNCTION") || other.type.equals("SLICE"))
                        && other.start >= cur.start
                        && other.end <= cur.end);
                if (hasChildFunctionOrSlice) {
                    continue;
                }
            }
            if (seen.add(cur.rawLine)) {
                cleaned.append(cur.rawLine).append("\n");
            }
        }
        return cleaned.toString().trim();
    }

    private List<String> splitDiffIntoHunkBlocks(String fileName, String fileDiffText) {
        List<String> blocks = new ArrayList<>();
        if (fileDiffText == null || fileDiffText.isBlank()) {
            return blocks;
        }

        String[] lines = fileDiffText.split("\\r?\\n");
        String firstMinusHeader = null;
        String firstPlusHeader = null;
        List<String> hunks = new ArrayList<>();
        StringBuilder currentHunk = null;

        for (String line : lines) {
            if (line.startsWith("--- ")) {
                if (firstMinusHeader == null) firstMinusHeader = line;
            } else if (line.startsWith("+++ ")) {
                if (firstPlusHeader == null) firstPlusHeader = line;
            } else if (line.startsWith("@@ ")) {
                if (currentHunk != null) {
                    hunks.add(currentHunk.toString().trim());
                }
                currentHunk = new StringBuilder();
                currentHunk.append(line).append("\n");
            } else if (currentHunk != null) {
                currentHunk.append(line).append("\n");
            }
        }
        if (currentHunk != null) {
            hunks.add(currentHunk.toString().trim());
        }

        String fileHeader = (firstMinusHeader != null && firstPlusHeader != null)
                ? (firstMinusHeader + "\n" + firstPlusHeader)
                : ("--- a/" + fileName + "\n+++ b/" + fileName);

        if (hunks.isEmpty()) {
            return splitOversizedBlock(fileHeader, fileDiffText);
        }

        StringBuilder currentBatch = new StringBuilder(fileHeader);
        for (String hunk : hunks) {
            if (fileHeader.length() + hunk.length() + 2 > MAX_VERIFY_DIFF_BLOCK_CHARS) {
                if (currentBatch.length() > fileHeader.length()) {
                    blocks.add(currentBatch.toString().trim());
                    currentBatch = new StringBuilder(fileHeader);
                }
                blocks.addAll(splitOversizedBlock(fileHeader, hunk));
                continue;
            }

            if (currentBatch.length() + hunk.length() + 2 > MAX_VERIFY_DIFF_BLOCK_CHARS
                    && currentBatch.length() > fileHeader.length()) {
                blocks.add(currentBatch.toString().trim());
                currentBatch = new StringBuilder(fileHeader);
            }
            currentBatch.append("\n").append(hunk);
        }

        if (currentBatch.length() > fileHeader.length()) {
            blocks.add(currentBatch.toString().trim());
        }

        return blocks;
    }

    private List<String> splitOversizedBlock(String fileHeader, String largeHunkText) {
        List<String> subBlocks = new ArrayList<>();
        int maxPayload = Math.max(1000, MAX_VERIFY_DIFF_BLOCK_CHARS - fileHeader.length() - 16);
        String[] lines = largeHunkText.split("\\r?\\n");
        StringBuilder part = new StringBuilder(fileHeader).append("\n");

        for (String line : lines) {
            if (part.length() + line.length() + 1 > maxPayload && part.length() > fileHeader.length() + 2) {
                subBlocks.add(part.toString().trim());
                part = new StringBuilder(fileHeader).append("\n");
            }
            part.append(line).append("\n");
        }
        if (part.length() > fileHeader.length() + 2) {
            subBlocks.add(part.toString().trim());
        }
        return subBlocks;
    }

    private Map<Path, String> parsePerFileDiffsFromCombined(String combinedDiffs) {
        Map<Path, String> map = new LinkedHashMap<>();
        String[] lines = combinedDiffs.split("\\r?\\n");
        Path currentPath = null;
        StringBuilder currentBuilder = null;

        for (String line : lines) {
            if (line.startsWith("--- ")) {
                if (currentPath != null && currentBuilder != null) {
                    String segment = currentBuilder.toString().trim();
                    map.merge(currentPath, segment, (oldVal, newVal) -> oldVal + "\n" + newVal);
                }
                currentBuilder = new StringBuilder();
                currentBuilder.append(line).append("\n");
                String rawName = line.substring(4).trim();
                if (!rawName.equals("/dev/null")) {
                    if (rawName.startsWith("a/")) rawName = rawName.substring(2);
                    currentPath = workspaceDir.resolve(rawName).toAbsolutePath().normalize();
                } else {
                    currentPath = null;
                }
            } else if (line.startsWith("+++ ")) {
                if (currentBuilder == null) {
                    currentBuilder = new StringBuilder();
                }
                currentBuilder.append(line).append("\n");
                String rawName = line.substring(4).trim();
                if (!rawName.equals("/dev/null")) {
                    if (rawName.startsWith("b/")) rawName = rawName.substring(2);
                    currentPath = workspaceDir.resolve(rawName).toAbsolutePath().normalize();
                }
            } else if (currentBuilder != null) {
                currentBuilder.append(line).append("\n");
            }
        }
        if (currentPath != null && currentBuilder != null) {
            String segment = currentBuilder.toString().trim();
            map.merge(currentPath, segment, (oldVal, newVal) -> oldVal + "\n" + newVal);
        }
        return map;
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
        if (raw == null || raw.isBlank()) {
            return map;
        }
        Pattern p = Pattern.compile("(?s)<<<STEP_DIFF:(\\d+)>>>\\r?\\n(.*?)\\r?\\n<<<END_STEP_DIFF>>>");
        Matcher m = p.matcher(raw);
        while (m.find()) {
            map.put(Integer.parseInt(m.group(1)), m.group(2).trim());
        }
        return map;
    }

    private ExecuteResult reconstructExecuteResult(PlanResult planResult, String combinedDiffs, String rawPerStepDiffs) throws IOException {
        Set<Path> modifiedFiles = new LinkedHashSet<>();
        for (DiffAndPatchManager.PlanStep s : planResult.steps()) {
            modifiedFiles.add(workspaceDir.resolve(s.file).toAbsolutePath().normalize());
        }
        Map<Path, String> perFileDiffs = parsePerFileDiffsFromCombined(combinedDiffs);
        modifiedFiles.addAll(perFileDiffs.keySet());

        for (var entry : perFileDiffs.entrySet()) {
            Path diffPath = diffManager.getDiffPath(entry.getKey());
            if (!Files.exists(diffPath)) {
                Files.createDirectories(diffPath.getParent());
                Files.writeString(diffPath, entry.getValue() + "\n", StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
        }
        Map<Integer, String> perStepDiffs = deserializePerStepDiffs(rawPerStepDiffs);
        return new ExecuteResult(modifiedFiles, perFileDiffs, perStepDiffs, combinedDiffs);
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
        if (!Files.exists(file)) {
            return result;
        }
        String raw = Files.readString(file);
        Pattern secPattern = Pattern.compile("(?s)<<<SECTION:([^>]+)>>>\\r?\\n(.*?)\\r?\\n<<<END_SECTION>>>");
        Matcher m = secPattern.matcher(raw);
        while (m.find()) {
            result.put(m.group(1).trim(), m.group(2));
        }
        return result;
    }
}