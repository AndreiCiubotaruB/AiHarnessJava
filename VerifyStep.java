import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

public class VerifyStep extends AbstractWorkflowStage<VerifyStep.Input, VerifyStep.StepVerifyResult> {

    public record Input(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            ExecuteStep.ExecutedStepRecord executedRecord,
            String stepGuidance,
            String antiCycleNote) {}

    public record StepVerifyResult(
            boolean passed,
            String fixInstructions,
            String extraScopeNotes,
            boolean backtrackNeeded,
            Set<Integer> backtrackTargetSteps,
            String backtrackReason,
            String summary,
            boolean fellBackToNoThink) {}

    public record GlobalCheckResult(
            boolean passed,
            String notes) {}

    private static final Pattern OK_ONLY_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]|\\d+[.)])?\\s*(?:ok|none|passed)[.!]?$"
    );

    private final ExecuteAndVerifyStage.ActiveBudgets budgets;

    public VerifyStep(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath,
            ExecuteAndVerifyStage.ActiveBudgets budgets) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.budgets = budgets;
    }

    @Override
    public int getStageNumber() {
        return 4;
    }

    @Override
    public String getStageName() {
        return "Verify Step";
    }

    @Override
    protected StepVerifyResult runStageLogic(Input input) throws IOException {
        return verifyStep(
                input.contract(),
                input.task(),
                input.executedRecord(),
                input.stepGuidance(),
                input.antiCycleNote());
    }

    @Override
    protected StepVerifyResult handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        // Context recovery is managed locally by ExecuteAndVerifyStage so completed steps are never rolled back.
        throw ex;
    }

    // =========================================================================
    // ISOLATED PER-STEP SEMANTIC VERIFICATION (THINK)
    // =========================================================================

    public StepVerifyResult verifyStep(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            ExecuteStep.ExecutedStepRecord rec,
            String stepGuidance,
            String antiCycleNote) {

        resetThinkFallbackFlag();
        String stepDiff = rec.stepDiff() == null ? "" : rec.stepDiff().trim();

        String sysPrompt = """
            Verify ONLY THIS SINGLE STEP'S diff against THIS SINGLE STEP'S plan (and any step-specific user guidance).
            Rules:
            - PRECEDENCE ORDER: `STEP USER GUIDANCE` (if present) > `STEP GOAL` > `GLOBAL CONSTRAINTS` > existing file conventions. If USER GUIDANCE or STEP GOAL explicitly overrides a prior rule or asks to change formatting/layout, follow the override and NEVER fail it for differing from earlier conventions.
            - STRICTLY ISOLATED SCOPE: Check ONLY whether THIS STEP'S diff:
              1) Attains ALL requirements stated in THIS STEP'S GOAL (and USER GUIDANCE if present), with valid C# syntax and exact spellings from EXACT_NAMES,
              2) Matches the EXACT runtime behavior and edit strategy required:
                 * Trace concrete Trigger -> Affected Target(s) -> Effect semantics. Fail if the diff narrows a multi-target / synchronized / paired-targets requirement to only `sender` (or vice versa), or mutates different objects/state than specified.
                 * Check edit strategy: fail if the diff creates a cloned/duplicate function when STEP GOAL / USER GUIDANCE asked to modify the existing function in-place (or vice versa).
              3) Respects logical structural formatting (override-safe):
                 * When NO formatting/reorganization change is requested, fail if the diff blatantly breaks the visible logical grouping or paragraphing of the surrounding hunk (e.g., dumping bulk `new Control()` instantiation and per-control property blocks into one monolithic block when the file separates them, or violating an explicit layout rule in STEP GOAL).
                 * When USER GUIDANCE or STEP GOAL explicitly requests reformatting, relocating, or reorganizing code, verify that the requested layout change was applied and do NOT fail it for differing from the file's prior style.
              4) Adds NOTHING EXTRA outside THIS STEP'S GOAL / USER GUIDANCE (fail if unrequested fields, methods, controls, behavioral edits, or out-of-scope changes were introduced).
            - You are viewing ONLY this step's partial unified diff hunk(s). Unchanged surrounding code (using directives, namespace/class declarations, ResumeLayout, unrelated members) already exists on disk — NEVER fail because unchanged surrounding code is not shown.
            - Ignore any other steps in the overall project; judge strictly against THIS STEP'S GOAL, USER GUIDANCE, and GLOBAL CONSTRAINTS.
            - If the diff is empty (ACTION: NO_CHANGE_NEEDED), pass ONLY if the goal genuinely required no edit; otherwise fail with clear FIX_INSTRUCTIONS.
            - Set BACKTRACK_NEEDED: YES ONLY if an existing earlier step's artifact on disk directly makes THIS STEP impossible to satisfy without modifying that earlier step (and name the exact earlier step integer(s) and concrete BACKTRACK_REASON). Otherwise ALWAYS set BACKTRACK_NEEDED: NO.
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <concise check of (1) goal attainment, (2) exact runtime behavior & edit strategy, (3) structural formatting per precedence, and (4) nothing extra added>
            VERDICT: <PASSED | FAILED>
            FIX_INSTRUCTIONS: <exact missing items, behavioral/edit-strategy fixes, or C# fixes required for this step, or NONE>
            EXTRA_SCOPE_FOUND: <exact out-of-scope/unrequested changes to remove, or NONE>
            BACKTRACK_NEEDED: <YES | NO>
            BACKTRACK_STEPS: <comma-separated earlier step integers that must be reverted, or NONE>
            BACKTRACK_REASON: <concrete reason why the earlier step must be reverted, or NONE>
            VERIFICATION_SUMMARY: <1 concise sentence>
            """;

        StringBuilder basePrompt = new StringBuilder();
        if (stepGuidance != null && !stepGuidance.isBlank()) {
            basePrompt.append("=== STEP USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES STEP GOAL & GLOBAL CONSTRAINTS IF CONFLICTING) ===\n")
                      .append(stepGuidance).append("\n\n");
        }
        if (antiCycleNote != null && !antiCycleNote.isBlank()) {
            basePrompt.append("=== ANTI-CYCLE NOTICE ===\n").append(antiCycleNote).append("\n\n");
        }
        basePrompt.append("=== GLOBAL CONSTRAINTS ===\n")
                  .append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                  .append("CONTRACT_SUMMARY: ").append(contract.summary()).append("\n\n");
        basePrompt.append("=== STEP ").append(task.stepNumber()).append(" PLAN ===\n")
                  .append("ACTION: ").append(task.suggestedAction()).append("\n")
                  .append("FILE: ").append(task.file()).append("\n")
                  .append("TARGET: ").append(task.targetName()).append("\n");
        if (task.anchor() != null && !task.anchor().isBlank()) {
            basePrompt.append("ANCHOR: ").append(task.anchor()).append("\n");
        }
        basePrompt.append("GOAL: ").append(task.goal()).append("\n\n");
        basePrompt.append("=== STEP ").append(task.stepNumber()).append(" EXECUTION RECORD ===\n")
                  .append("APPLIED_ACTION: ").append(rec.actionLabel()).append("\n")
                  .append("LINES: ").append(rec.startLine()).append("-").append(rec.endLine()).append("\n")
                  .append("STEP_SUMMARY: ").append(rec.summaryBullet()).append("\n")
                  .append("IMPLEMENTED_SIGNATURES: ").append(rec.implementedSignatures()).append("\n\n");

        String diffBlock = "=== STEP " + task.stepNumber() + " DIFF ===\n"
                + (stepDiff.isEmpty() ? "(No diff generated — ACTION: " + rec.actionLabel() + ")" : stepDiff);

        String verifyPrompt;
        if (diffBlock.length() <= budgets.getMaxVerifyChunkChars()
                && !llamaClient.wouldExceedContextBudget(sysPrompt, basePrompt + diffBlock)) {
            verifyPrompt = basePrompt + diffBlock;
        } else {
            System.out.printf("  [Step %d Verify] Step diff exceeds chunk budget; inspecting hunk-aligned batches first...%n",
                    task.stepNumber());
            String batchFindings = verifySingleStepDiffInBatches(contract, task, stepDiff, stepGuidance);
            verifyPrompt = basePrompt + "=== PER-BATCH STEP DIFF FINDINGS ===\n" + batchFindings;
        }

        String response = callThinkTracked(sysPrompt, verifyPrompt);
        return parseStepVerifyResponse(response, didTurnFallbackToNoThink());
    }

    // =========================================================================
    // FAST END-OF-PLAN GLOBAL CHECK (0-LLM SYMBOL CHECK + SINGLE NO-THINK PASS)
    // Surface findings to the user at the Final Verify Gate — NEVER auto-loop.
    // =========================================================================

    public GlobalCheckResult runFastGlobalVerification(
            String approvedUnderstanding,
            PlanStage.SharedContract contract,
            Map<Integer, ExecuteStep.ExecutedStepRecord> executedByStep,
            Map<String, String> cumulativeFileDiffs) {

        List<String> findings = new ArrayList<>();

        // 1. Deterministic 0-LLM checks across modified files and EXACT_NAMES
        Set<String> targetFileNames = new LinkedHashSet<>();
        for (PlanStage.PlannedTask t : contract.tasks()) {
            targetFileNames.add(t.file());
            if (!executedByStep.containsKey(t.stepNumber())) {
                findings.add(String.format("- Step %d (%s :: %s) has no execution record.",
                        t.stepNumber(), t.file(), t.targetName()));
            }
        }
        if (cumulativeFileDiffs != null) {
            targetFileNames.addAll(cumulativeFileDiffs.keySet());
        }

        Set<String> exactNames = Utils.parseExactNameTokens(contract.exactNames());
        if (!exactNames.isEmpty() && !targetFileNames.isEmpty()) {
            StringBuilder allTargetText = new StringBuilder();
            for (String fileName : targetFileNames) {
                Path p = workspaceDir.resolve(fileName).toAbsolutePath().normalize();
                if (Files.exists(p)) {
                    try {
                        allTargetText.append(Files.readString(p)).append('\n');
                    } catch (IOException ignored) {
                    }
                }
            }
            String corpus = allTargetText.toString();
            List<String> missingExactNames = new ArrayList<>();
            for (String sym : exactNames) {
                if (sym.length() < 3) continue;
                if (!Utils.containsWholeIdentifier(corpus, sym, false)) {
                    missingExactNames.add(sym);
                }
            }
            if (!missingExactNames.isEmpty()) {
                findings.add("- EXACT_NAMES symbol(s) not found on disk across target files: "
                        + String.join(", ", missingExactNames));
            }
        }

        Map<String, List<String>> symbolUsages = (!exactNames.isEmpty() && !targetFileNames.isEmpty())
                ? DiffAndPatchManager.scanSymbolUsagesInWorkspace(workspaceDir, targetFileNames, exactNames)
                : Collections.emptyMap();

        // 2. Fast no-think holistic sanity check over plan + executed records + hunk-bounded cumulative diffs
        System.out.println("  [Stage 4 Global Check] Running fast end-of-plan check (no-think)...");

        String sysPrompt = """
            Perform a fast end-of-plan check verifying whether the COMPLETED STEPS and CUMULATIVE DIFFS implement the entire APPROVED PLAN cleanly as a cohesive whole.
            Rules:
            - Check ONLY for concrete high-level issues:
              1) Any planned task or requirement visibly missed or contradictory across steps,
              2) Cross-step / cross-file wiring or EXACT_NAMES mismatches,
              3) Duplicate declarations or unintended regressions visible across cumulative hunks.
            - Ignore unchanged surrounding code not shown in the unified diff hunks.
            - Output ONLY `OK` if the overall plan looks properly implemented, OR up to 5 concise one-line `- ...` findings naming the specific step(s)/file(s).
            - No thinking steps, no preamble, no Markdown bold/headings.
            """;

        StringBuilder headerSb = new StringBuilder();
        headerSb.append("=== SHARED CONTRACT ===\n")
                .append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                .append("CONTRACT_SUMMARY: ").append(contract.summary()).append("\n\n");
        headerSb.append("=== APPROVED PLAN TASKS (CHRONOLOGICAL ORDER) ===\n")
                .append(PlanStage.formatTasksNumbered(contract.tasks())).append("\n\n");
        headerSb.append("=== EXECUTED STEP SUMMARIES & SIGNATURES ===\n");
        for (PlanStage.PlannedTask t : contract.tasks()) {
            ExecuteStep.ExecutedStepRecord rec = executedByStep.get(t.stepNumber());
            if (rec == null) {
                headerSb.append(String.format("- Step %d: (NOT EXECUTED)%n", t.stepNumber()));
            } else {
                headerSb.append(String.format("- Step %d [%s] %s :: %s (Lines %d-%d) | SIGNATURES: %s | %s%n",
                        rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                        rec.startLine(), rec.endLine(), rec.implementedSignatures(), rec.summaryBullet()));
            }
        }
        if (!symbolUsages.isEmpty()) {
            headerSb.append("\n=== WORKSPACE SYMBOL USAGES (LIVE ON DISK) ===\n");
            for (var entry : symbolUsages.entrySet()) {
                headerSb.append("- ").append(entry.getKey()).append(": ")
                        .append(String.join(", ", entry.getValue())).append("\n");
            }
        }
        headerSb.append("\n");

        List<String> hunkChunks = DiffAndPatchManager.chunkDiffsByHunkBoundary(
                cumulativeFileDiffs, Math.max(1000, budgets.getMaxVerifyChunkChars()));

        String diffSection;
        if (hunkChunks.isEmpty()) {
            diffSection = "=== CUMULATIVE DIFFS ===\n(No file diffs generated)";
        } else if (hunkChunks.size() == 1
                && !llamaClient.wouldExceedContextBudget(sysPrompt, headerSb + "=== CUMULATIVE DIFFS ===\n" + hunkChunks.get(0))) {
            diffSection = "=== CUMULATIVE DIFFS ===\n" + hunkChunks.get(0);
        } else {
            String chunkNotes = runFastCumulativeDiffChunkScan(contract, hunkChunks);
            diffSection = "=== HUNK-BY-HUNK FAST SCAN NOTES ===\n" + chunkNotes;
        }

        StringBuilder fullPayload = new StringBuilder(headerSb).append(diffSection);
        if (approvedUnderstanding != null && !approvedUnderstanding.isBlank()) {
            String withUnderstanding = "=== APPROVED UNDERSTANDING (REFERENCE) ===\n"
                    + approvedUnderstanding + "\n\n" + fullPayload;
            if (!llamaClient.wouldExceedContextBudget(sysPrompt, withUnderstanding)) {
                fullPayload = new StringBuilder(withUnderstanding);
            }
        }

        if (!llamaClient.wouldExceedContextBudget(sysPrompt, fullPayload.toString())) {
            try {
                String raw = llamaClient.chatCompletionNoThink(sysPrompt, fullPayload.toString());
                String cleaned = stripMarkdownLabels(raw).trim();
                if (!isOkOnlyOutput(cleaned)) {
                    findings.add(cleaned);
                }
            } catch (LlamaClient.ContextLimitExceededException ignored) {
                findings.add("- Fast global check skipped LLM diff synthesis due to context budget (deterministic symbol checks completed).");
            }
        }

        if (findings.isEmpty()) {
            return new GlobalCheckResult(true, "Fast end-of-plan check: OK (all planned steps and symbols look consistent).");
        }
        return new GlobalCheckResult(false, String.join("\n", findings).trim());
    }

    private String runFastCumulativeDiffChunkScan(
            PlanStage.SharedContract contract,
            List<String> hunkChunks) {
        String chunkSysPrompt = """
            Fast-scan this hunk-aligned chunk of cumulative C# diffs against EXACT_NAMES and CONTRACT_SUMMARY.
            Report ONLY concrete cross-step mismatches, duplicate declarations, missing wiring, or syntax defects in 1-3 short `- ...` bullets, OR output ONLY `OK`.
            No thinking steps, no preamble.
            """;

        StringBuilder notes = new StringBuilder();
        for (int i = 0; i < hunkChunks.size(); i++) {
            String chunkPrompt = "EXACT_NAMES: " + contract.exactNames()
                    + "\nCONTRACT_SUMMARY: " + contract.summary()
                    + "\n\n=== CUMULATIVE DIFF CHUNK " + (i + 1) + "/" + hunkChunks.size() + " ===\n"
                    + hunkChunks.get(i);
            if (llamaClient.wouldExceedContextBudget(chunkSysPrompt, chunkPrompt)) {
                continue;
            }
            try {
                String raw = llamaClient.chatCompletionNoThink(chunkSysPrompt, chunkPrompt);
                String cleaned = stripMarkdownLabels(raw).trim();
                if (!isOkOnlyOutput(cleaned)) {
                    notes.append("--- Chunk ").append(i + 1).append(" ---\n").append(cleaned).append("\n");
                }
            } catch (LlamaClient.ContextLimitExceededException ignored) {
            }
        }
        return notes.isEmpty() ? "OK (no issues flagged across cumulative diff chunks)" : notes.toString().trim();
    }

    private boolean isOkOnlyOutput(String text) {
        if (text == null || text.isBlank()) return true;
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

    public static String buildStepVerifyFeedbackText(StepVerifyResult verify) {
        StringBuilder sb = new StringBuilder();
        if (!verify.fixInstructions().isBlank()) {
            sb.append("Missing/Incorrect: ").append(verify.fixInstructions().trim());
        }
        if (!verify.extraScopeNotes().isBlank()) {
            if (!sb.isEmpty()) sb.append("\n");
            sb.append("Remove Extra/Out-of-Scope Changes: ").append(verify.extraScopeNotes().trim());
        }
        if (sb.isEmpty() && !verify.summary().isBlank()) {
            sb.append(verify.summary().trim());
        }
        if (sb.isEmpty()) {
            sb.append("Step diff did not match the step goal cleanly.");
        }
        return sb.toString();
    }

    private String verifySingleStepDiffInBatches(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            String stepDiff,
            String stepGuidance) {

        Map<String, String> singleFileMap = new LinkedHashMap<>();
        singleFileMap.put(task.file(), stepDiff);
        List<String> batches = DiffAndPatchManager.chunkDiffsByHunkBoundary(
                singleFileMap, Math.max(1000, budgets.getMaxVerifyChunkChars()));

        if (batches.isEmpty()) {
            return "(No diff hunks)";
        }

        String batchSysPrompt = """
            Inspect this hunk-aligned batch of a single step's C# diff against STEP GOAL (and USER GUIDANCE if present, which overrides STEP GOAL).
            Check ONLY:
            1) Visible C# syntax/compile errors or EXACT_NAMES mismatches,
            2) Which requirements from STEP GOAL / USER GUIDANCE are implemented in this batch, including exact runtime behavior (e.g., paired/all targets vs. sender-only) and edit strategy (modify existing function vs. create cloned/new function),
            3) Structural/layout consistency (unless STEP GOAL or USER GUIDANCE explicitly requests reformatting/reorganizing),
            4) Any out-of-scope / unrequested extra changes added in this batch.
            Output concise bullet points only.
            """;

        StringBuilder findings = new StringBuilder();
        for (int i = 0; i < batches.size(); i++) {
            System.out.printf("  [Step %d Verify] Checking hunk batch %d/%d (think)...%n",
                    task.stepNumber(), i + 1, batches.size());
            StringBuilder batchPrompt = new StringBuilder();
            if (stepGuidance != null && !stepGuidance.isBlank()) {
                batchPrompt.append("=== STEP USER GUIDANCE ===\n").append(stepGuidance).append("\n\n");
            }
            batchPrompt.append("EXACT_NAMES: ").append(contract.exactNames()).append("\n")
                       .append("STEP ").append(task.stepNumber()).append(" GOAL: ").append(task.goal()).append("\n\n")
                       .append("=== DIFF BATCH ").append(i + 1).append("/").append(batches.size()).append(" ===\n")
                       .append(batches.get(i));

            String batchOut = callThinkTracked(batchSysPrompt, batchPrompt.toString());
            findings.append("--- Batch ").append(i + 1).append(" ---\n").append(batchOut.trim()).append("\n\n");
        }
        return findings.toString().trim();
    }

    private StepVerifyResult parseStepVerifyResponse(String response, boolean fellBackToNoThink) {
        String normalized = stripMarkdownLabels(response);
        String verdict = extractField(normalized, "VERDICT:").toUpperCase(Locale.ROOT);
        boolean passed = verdict.contains("PASSED") && !verdict.contains("FAILED");

        String fixInstr = Utils.extractSectionBounded(normalized, "FIX_INSTRUCTIONS:",
                List.of("EXTRA_SCOPE_FOUND:", "BACKTRACK_NEEDED:", "BACKTRACK_STEPS:", "BACKTRACK_REASON:", "VERIFICATION_SUMMARY:"), true);
        String extraScope = Utils.extractSectionBounded(normalized, "EXTRA_SCOPE_FOUND:",
                List.of("BACKTRACK_NEEDED:", "BACKTRACK_STEPS:", "BACKTRACK_REASON:", "VERIFICATION_SUMMARY:"), true);
        String btFlag = extractField(normalized, "BACKTRACK_NEEDED:").toUpperCase(Locale.ROOT);
        boolean btNeeded = !passed && (btFlag.startsWith("YES") || btFlag.contains("TRUE"));
        Set<Integer> btSteps = btNeeded ? Utils.parseIntSet(extractField(normalized, "BACKTRACK_STEPS:")) : Collections.emptySet();
        String btReason = btNeeded
                ? Utils.extractSectionBounded(normalized, "BACKTRACK_REASON:", List.of("VERIFICATION_SUMMARY:"), true)
                : "";
        String summary = extractBlockAfter(normalized, "VERIFICATION_SUMMARY:");

        return new StepVerifyResult(
                passed,
                passed ? "" : fixInstr,
                passed ? "" : extraScope,
                btNeeded && !btSteps.isEmpty(),
                btSteps,
                btReason,
                summary,
                fellBackToNoThink);
    }
}