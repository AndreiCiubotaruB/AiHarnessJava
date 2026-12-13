import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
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
            String summary) {}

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

    public StepVerifyResult verifyStep(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            ExecuteStep.ExecutedStepRecord rec,
            String stepGuidance,
            String antiCycleNote) {

        String stepDiff = rec.stepDiff() == null ? "" : rec.stepDiff().trim();

        String sysPrompt = """
            Verify ONLY THIS SINGLE STEP'S diff against THIS SINGLE STEP'S plan (and any step-specific user guidance).
            Rules:
            - STRICTLY ISOLATED SCOPE: Check ONLY whether THIS STEP'S diff:
              1) Attains ALL requirements stated in THIS STEP'S GOAL (and USER GUIDANCE if present), with valid C# syntax and exact spellings from EXACT_NAMES, AND
              2) Adds NOTHING EXTRA outside THIS STEP'S GOAL / USER GUIDANCE (fail if unrequested fields, methods, controls, behavioral edits, or out-of-scope changes were introduced).
            - You are viewing ONLY this step's partial unified diff hunk(s). Unchanged surrounding code (using directives, namespace/class declarations, ResumeLayout, unrelated members) already exists on disk — NEVER fail because unchanged surrounding code is not shown.
            - Ignore any other steps in the overall project; judge strictly against THIS STEP'S GOAL and GLOBAL CONSTRAINTS.
            - If the diff is empty (ACTION: NO_CHANGE_NEEDED), pass ONLY if the goal genuinely required no edit; otherwise fail with clear FIX_INSTRUCTIONS.
            - Set BACKTRACK_NEEDED: YES ONLY if an existing earlier step's artifact on disk directly makes THIS STEP impossible to satisfy without modifying that earlier step (and name the exact earlier step integer(s) < this step and concrete BACKTRACK_REASON). Otherwise ALWAYS set BACKTRACK_NEEDED: NO.
            - Output plain text ONLY (no ** bold or ### headings).
            Output strictly in this format:
            THOUGHT: <concise check of (1) all items in this step's goal attained and (2) nothing extra added>
            VERDICT: <PASSED | FAILED>
            FIX_INSTRUCTIONS: <exact missing items or C# fixes required for this step, or NONE>
            EXTRA_SCOPE_FOUND: <exact out-of-scope/unrequested changes to remove, or NONE>
            BACKTRACK_NEEDED: <YES | NO>
            BACKTRACK_STEPS: <comma-separated earlier step integers strictly less than this step, or NONE>
            BACKTRACK_REASON: <concrete reason why the earlier step must be reverted, or NONE>
            VERIFICATION_SUMMARY: <1 concise sentence>
            """;

        StringBuilder basePrompt = new StringBuilder();
        if (stepGuidance != null && !stepGuidance.isBlank()) {
            basePrompt.append("=== STEP USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES STEP GOAL IF CONFLICTING) ===\n")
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

        String response = llamaClient.chatCompletion(sysPrompt, verifyPrompt);
        return parseStepVerifyResponse(response);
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
            Inspect this hunk-aligned batch of a single step's C# diff against STEP GOAL (and USER GUIDANCE if present).
            Check ONLY:
            1) Visible C# syntax/compile errors or EXACT_NAMES mismatches,
            2) Which requirements from STEP GOAL are implemented in this batch,
            3) Any out-of-scope / unrequested extra changes added in this batch.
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

            String batchOut = llamaClient.chatCompletion(batchSysPrompt, batchPrompt.toString());
            findings.append("--- Batch ").append(i + 1).append(" ---\n").append(batchOut.trim()).append("\n\n");
        }
        return findings.toString().trim();
    }

    private StepVerifyResult parseStepVerifyResponse(String response) {
        String normalized = stripMarkdownLabels(response);
        String verdict = extractField(normalized, "VERDICT:").toUpperCase(Locale.ROOT);
        boolean passed = verdict.contains("PASSED") && !verdict.contains("FAILED");

        String fixInstr = extractSectionBounded(normalized, "FIX_INSTRUCTIONS:",
                List.of("EXTRA_SCOPE_FOUND:", "BACKTRACK_NEEDED:", "BACKTRACK_STEPS:", "BACKTRACK_REASON:", "VERIFICATION_SUMMARY:"));
        String extraScope = extractSectionBounded(normalized, "EXTRA_SCOPE_FOUND:",
                List.of("BACKTRACK_NEEDED:", "BACKTRACK_STEPS:", "BACKTRACK_REASON:", "VERIFICATION_SUMMARY:"));
        String btFlag = extractField(normalized, "BACKTRACK_NEEDED:").toUpperCase(Locale.ROOT);
        boolean btNeeded = !passed && (btFlag.startsWith("YES") || btFlag.contains("TRUE"));
        Set<Integer> btSteps = btNeeded ? parseIntSet(extractField(normalized, "BACKTRACK_STEPS:")) : Collections.emptySet();
        String btReason = btNeeded
                ? extractSectionBounded(normalized, "BACKTRACK_REASON:", List.of("VERIFICATION_SUMMARY:"))
                : "";
        String summary = extractBlockAfter(normalized, "VERIFICATION_SUMMARY:");

        return new StepVerifyResult(
                passed,
                passed ? "" : fixInstr,
                passed ? "" : extraScope,
                btNeeded && !btSteps.isEmpty(),
                btSteps,
                btReason,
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
}