import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

public class VerifyStage extends AbstractWorkflowStage<VerifyStage.Input, VerifyStage.VerifyOutcome> {

    public record Input(PlanStage.PlanResult planResult, ExecuteStage.ExecuteResult execResult) {}
    public record VerifyOutcome(boolean passed, String missingOrFixes, String summary) {}
    private record StepVerifyOutcome(boolean passed, String missingOrFixes, String summary, String implementedSignatures) {}

    private int activeMaxDiffBlockChars;
    private boolean forcePerStepMode = false;

    public VerifyStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.activeMaxDiffBlockChars = limits.getMaxVerifyChunkChars();
    }

    @Override
    public int getStageNumber() {
        return 5;
    }

    @Override
    public String getStageName() {
        return "Verify Stage";
    }

    @Override
    protected VerifyOutcome runStageLogic(Input input) throws IOException {
        System.out.println("\n--- STAGE 5: VERIFY ---");

        PlanStage.PlanResult planResult = input.planResult();
        ExecuteStage.ExecuteResult execResult = input.execResult();

        if (execResult.combinedDiffs().isBlank()) {
            return new VerifyOutcome(false, "[CROSS-FILE] No code changes were produced.", "Empty diff set.");
        }

        Map<Path, String> diffsToVerify = execResult.perFileDiffs().isEmpty()
                ? ExecuteStage.parsePerFileDiffsFromCombined(workspaceDir, execResult.combinedDiffs())
                : execResult.perFileDiffs();

        // 1. Programmatic coverage check: every planned file and step must have a diff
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
            return new VerifyOutcome(false, coverageErrors.toString().trim(),
                    "Coverage check failed: missing planned file/step changes.");
        }

        String fullPlanText = formatApprovedPlanForVerify(planResult.generalPlan(), planResult.steps());

        // 2. Fast path: if full plan + combined diffs <= max chunk size, verify in one call
        if (!forcePerStepMode && (fullPlanText.length() + execResult.combinedDiffs().length() <= activeMaxDiffBlockChars)) {
            try {
                System.out.println("Verifying complete plan and combined diffs in a single pass...");
                return verifySingleWholePass(fullPlanText, execResult.combinedDiffs());
            } catch (LlamaClient.ContextLimitExceededException cle) {
                System.out.println("  [Stage 5 Split Recovery] Single-pass verify hit context limit. Switching to per-step + integration verification...");
                forcePerStepMode = true;
            }
        }

        // 3. Per-step verification + cross-file holistic integration check
        System.out.println("Running per-step verification + cross-file integration check...");

        boolean allPassed = true;
        StringBuilder allMissing = new StringBuilder();
        StringBuilder allSummaries = new StringBuilder();
        Map<Integer, String> perStepFindingsMap = new LinkedHashMap<>();

        for (DiffAndPatchManager.PlanStep step : planResult.steps()) {
            String stepDiff = execResult.perStepDiffs().getOrDefault(step.stepNumber, "");
            if (stepDiff.isBlank()) {
                Path filePath = workspaceDir.resolve(step.file).toAbsolutePath().normalize();
                stepDiff = diffsToVerify.getOrDefault(filePath, "");
            }

            StepVerifyOutcome stepOutcome = verifySingleStepWithRecovery(
                    planResult.generalPlan(), step, stepDiff, activeMaxDiffBlockChars, 0);

            String stepSummaryLine = String.format("Step %d [%s %s Lines %d-%d] (%s): %s",
                    step.stepNumber, step.actionType, step.file, step.startLine, step.endLine,
                    stepOutcome.passed() ? "PASSED" : "FAILED", stepOutcome.summary());
            allSummaries.append(stepSummaryLine).append("\n");

            StringBuilder findingEntry = new StringBuilder(stepSummaryLine);
            if (!stepOutcome.implementedSignatures().isBlank()
                    && !stepOutcome.implementedSignatures().equalsIgnoreCase("NONE")) {
                findingEntry.append("\n  IMPLEMENTED_SIGNATURES: ").append(stepOutcome.implementedSignatures());
            }
            perStepFindingsMap.put(step.stepNumber, findingEntry.toString());

            if (!stepOutcome.passed()) {
                allPassed = false;
                allMissing.append(String.format("[FILE: %s | STEP: %d] %s%n",
                        step.file, step.stepNumber, stepOutcome.missingOrFixes()));
            }
        }

        System.out.println("Running holistic cross-file / cross-step integration verification...");
        VerifyOutcome integrationOutcome = verifyIntegrationWithRecovery(
                planResult.generalPlan(), planResult.steps(), perStepFindingsMap, 0);
        allSummaries.append("[INTEGRATION]: ").append(integrationOutcome.summary()).append("\n");
        if (!integrationOutcome.passed()) {
            allPassed = false;
            allMissing.append("[CROSS-FILE] ").append(integrationOutcome.missingOrFixes()).append("\n");
        }

        return new VerifyOutcome(allPassed, allMissing.toString().trim(), allSummaries.toString().trim());
    }

    @Override
    protected VerifyOutcome handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.forcePerStepMode = true;
        this.activeMaxDiffBlockChars = Math.max(1, limits.getMaxVerifyChunkChars() >> splitDepth);
        System.out.printf("  [Stage 5 Split Recovery] Reduced max verify chunk size to %d chars.%n", activeMaxDiffBlockChars);
        return runStageLogic(input);
    }

    private StepVerifyOutcome verifySingleStepWithRecovery(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String stepDiff,
            int maxBlockChars,
            int splitDepth) {

        List<String> diffBlocks = splitDiffIntoHunkBlocks(step.file, stepDiff, maxBlockChars);
        if (diffBlocks.isEmpty()) {
            String msg = "No diff hunks available for step.";
            return new StepVerifyOutcome(false, msg, msg, "NONE");
        }

        boolean stepPassed = true;
        StringBuilder blockSummaries = new StringBuilder();
        StringBuilder blockMissing = new StringBuilder();
        StringBuilder blockSignatures = new StringBuilder();

        for (int b = 0; b < diffBlocks.size(); b++) {
            System.out.printf("Verifying Step %d (%s, Block %d/%d, max %d chars)...%n",
                    step.stepNumber, step.file, b + 1, diffBlocks.size(), maxBlockChars);
            try {
                StepVerifyOutcome out = verifyPlanStepBlock(generalPlan, step, diffBlocks.get(b));
                blockSummaries.append(out.summary()).append(" ");
                if (!out.implementedSignatures().isBlank() && !out.implementedSignatures().equalsIgnoreCase("NONE")) {
                    blockSignatures.append(out.implementedSignatures()).append("; ");
                }
                if (!out.passed()) {
                    stepPassed = false;
                    blockMissing.append(out.missingOrFixes()).append(" ");
                }
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (splitDepth >= limits.getMaxContextSplitDepth() || maxBlockChars <= 1) {
                    throw cle;
                }
                int smallerBudget = Math.max(1, maxBlockChars / 2);
                activeMaxDiffBlockChars = Math.min(activeMaxDiffBlockChars, smallerBudget);
                System.out.printf("  [Stage 5 Split Recovery] Step %d diff hit context limit; shrinking max block size to %d chars...%n",
                        step.stepNumber, smallerBudget);
                return verifySingleStepWithRecovery(generalPlan, step, stepDiff, smallerBudget, splitDepth + 1);
            }
        }

        return new StepVerifyOutcome(
                stepPassed,
                blockMissing.toString().trim(),
                blockSummaries.toString().trim(),
                blockSignatures.toString().trim()
        );
    }

    private VerifyOutcome verifyIntegrationWithRecovery(
            String generalPlan,
            List<DiffAndPatchManager.PlanStep> steps,
            Map<Integer, String> perStepFindingsMap,
            int depth) {

        String planSlice = formatApprovedPlanForVerify(generalPlan, steps);
        StringBuilder findingsBuilder = new StringBuilder();
        for (DiffAndPatchManager.PlanStep s : steps) {
            String f = perStepFindingsMap.get(s.stepNumber);
            if (f != null && !f.isBlank()) {
                findingsBuilder.append(f).append("\n");
            }
        }

        try {
            return callIntegrationVerify(planSlice, findingsBuilder.toString().trim());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth() || steps.size() < 2) {
                throw cle;
            }
            int mid = steps.size() / 2;
            List<DiffAndPatchManager.PlanStep> leftSteps = steps.subList(0, mid);
            List<DiffAndPatchManager.PlanStep> rightSteps = steps.subList(mid, steps.size());

            System.out.printf("  [Stage 5 Split Recovery] Splitting cross-file integration verify into 2 batches (depth %d)...%n",
                    depth + 1);

            VerifyOutcome leftOut = verifyIntegrationWithRecovery(generalPlan, leftSteps, perStepFindingsMap, depth + 1);
            VerifyOutcome rightOut = verifyIntegrationWithRecovery(generalPlan, rightSteps, perStepFindingsMap, depth + 1);

            StringBuilder sigSummary = new StringBuilder();
            sigSummary.append("BATCH 1 SUMMARY: ").append(leftOut.summary()).append("\n");
            sigSummary.append("BATCH 2 SUMMARY: ").append(rightOut.summary()).append("\n");
            for (DiffAndPatchManager.PlanStep s : steps) {
                String entry = perStepFindingsMap.getOrDefault(s.stepNumber, "");
                for (String line : entry.split("\\r?\\n")) {
                    if (line.trim().startsWith("IMPLEMENTED_SIGNATURES:")) {
                        sigSummary.append("Step ").append(s.stepNumber).append(" (").append(s.file).append(") ")
                                  .append(line.trim()).append("\n");
                    }
                }
            }

            VerifyOutcome reconcileOut = callIntegrationVerify(
                    "GENERAL PLAN (SHARED CONTRACT):\n" + generalPlan,
                    sigSummary.toString().trim()
            );

            boolean allPassed = leftOut.passed() && rightOut.passed() && reconcileOut.passed();
            StringBuilder missing = new StringBuilder();
            if (!leftOut.passed()) missing.append(leftOut.missingOrFixes()).append("\n");
            if (!rightOut.passed()) missing.append(rightOut.missingOrFixes()).append("\n");
            if (!reconcileOut.passed()) missing.append(reconcileOut.missingOrFixes()).append("\n");

            String summary = (leftOut.summary() + " | " + rightOut.summary() + " | " + reconcileOut.summary()).trim();
            return new VerifyOutcome(allPassed, missing.toString().trim(), summary);
        }
    }

    private VerifyOutcome verifySingleWholePass(String planText, String diffText) {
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

        String response = thinkLoop.executeLoop(sysPrompt, verifyContext, limits.getMaxThinkSteps());
        return parseVerifyResponse(response);
    }

    private StepVerifyOutcome verifyPlanStepBlock(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String diffBlock) {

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

        String response = thinkLoop.executeLoop(sysPrompt, verifyContext, limits.getMaxThinkSteps());
        VerifyOutcome base = parseVerifyResponse(response);
        String signatures = extractField(response, "IMPLEMENTED_SIGNATURES:");
        return new StepVerifyOutcome(base.passed(), base.missingOrFixes(), base.summary(), signatures);
    }

    private VerifyOutcome callIntegrationVerify(String planText, String perStepFindings) {
        PromptLedger tempBuilder = new PromptLedger("");
        String integrationContext = tempBuilder.buildVerifyIntegrationContext(planText, perStepFindings);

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

        String response = thinkLoop.executeLoop(sysPrompt, integrationContext, limits.getMaxThinkSteps());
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

    private String formatApprovedPlanForVerify(String generalPlan, List<DiffAndPatchManager.PlanStep> steps) {
        StringBuilder sb = new StringBuilder();
        sb.append("GENERAL PLAN:\n").append(generalPlan).append("\n\nPLANNED STEPS:\n");
        for (DiffAndPatchManager.PlanStep s : steps) {
            sb.append(String.format("%d. [%s] %s (%s) [Lines %d-%d]: %s%n",
                    s.stepNumber, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange));
        }
        return sb.toString().trim();
    }

    private List<String> splitDiffIntoHunkBlocks(String fileName, String fileDiffText, int maxBlockChars) {
        List<String> blocks = new ArrayList<>();
        if (fileDiffText == null || fileDiffText.isBlank()) return blocks;
        if (fileDiffText.length() <= maxBlockChars) return List.of(fileDiffText.trim());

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
                if (currentHunk != null) hunks.add(currentHunk.toString().trim());
                currentHunk = new StringBuilder();
                currentHunk.append(line).append("\n");
            } else if (currentHunk != null) {
                currentHunk.append(line).append("\n");
            }
        }
        if (currentHunk != null) hunks.add(currentHunk.toString().trim());

        String fileHeader = (firstMinusHeader != null && firstPlusHeader != null)
                ? (firstMinusHeader + "\n" + firstPlusHeader)
                : ("--- a/" + fileName + "\n+++ b/" + fileName);

        if (hunks.isEmpty()) {
            return splitOversizedBlock(fileHeader, fileDiffText, maxBlockChars);
        }

        StringBuilder currentBatch = new StringBuilder(fileHeader);
        for (String hunk : hunks) {
            if (fileHeader.length() + hunk.length() + 2 > maxBlockChars) {
                if (currentBatch.length() > fileHeader.length()) {
                    blocks.add(currentBatch.toString().trim());
                    currentBatch = new StringBuilder(fileHeader);
                }
                blocks.addAll(splitOversizedBlock(fileHeader, hunk, maxBlockChars));
                continue;
            }

            if (currentBatch.length() + hunk.length() + 2 > maxBlockChars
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

    private List<String> splitOversizedBlock(String fileHeader, String largeHunkText, int maxBlockChars) {
        List<String> subBlocks = new ArrayList<>();
        int maxPayload = Math.max(1, maxBlockChars - fileHeader.length() - 2);
        String[] rawLines = largeHunkText.split("\\r?\\n");
        List<String> lines = Arrays.asList(rawLines);

        // Preserve hunk header (@@ ... @@) on continuation blocks so line context is never lost
        String hunkHeader = (!lines.isEmpty() && lines.get(0).startsWith("@@ ")) ? lines.get(0) : "";
        int bodyStart = hunkHeader.isEmpty() ? 0 : 1;

        boolean looksLikeCode = isCodeBlock(lines, bodyStart);
        if (!looksLikeCode) {
            // Non-code slice: split with contextual overlap so no context is lost
            String bodyText = String.join("\n", lines.subList(bodyStart, lines.size()));
            List<String> parts = splitTextRecursivelyToMax(bodyText, maxPayload);
            String prefix = fileHeader + (hunkHeader.isEmpty() ? "\n" : ("\n" + hunkHeader + "\n"));
            for (String p : parts) {
                subBlocks.add((prefix + p).trim());
            }
            return subBlocks;
        }

        // Code diff slice: strip diff markers (' ', '+', '-') to check brackets and cut BEFORE functions
        List<String> strippedCode = new ArrayList<>(lines.size());
        for (String l : lines) {
            if (l.startsWith("@@ ")) strippedCode.add("");
            else if (!l.isEmpty() && (l.charAt(0) == ' ' || l.charAt(0) == '+' || l.charAt(0) == '-')) {
                strippedCode.add(l.substring(1));
            } else {
                strippedCode.add(l);
            }
        }

        int cursor = bodyStart;
        while (cursor < lines.size()) {
            String prefix = fileHeader + (hunkHeader.isEmpty() ? "\n" : ("\n" + hunkHeader + "\n"));
            int chars = prefix.length();
            int rawEnd = cursor;

            while (rawEnd < lines.size()) {
                int nextLen = lines.get(rawEnd).length() + 1;
                if (chars + nextLen > maxBlockChars && rawEnd > cursor) {
                    break;
                }
                chars += nextLen;
                rawEnd++;
            }
            int inclusiveMaxEnd = rawEnd - 1;

            int chosenEnd = inclusiveMaxEnd;
            if (inclusiveMaxEnd < lines.size() - 1) {
                int fnCut = findCodeCutBeforeFunction(strippedCode, cursor, inclusiveMaxEnd);
                if (fnCut >= cursor) {
                    chosenEnd = fnCut;
                }
            }

            StringBuilder part = new StringBuilder(prefix);
            for (int i = cursor; i <= chosenEnd; i++) {
                part.append(lines.get(i)).append("\n");
            }
            subBlocks.add(part.toString().trim());
            cursor = chosenEnd + 1;
        }

        return subBlocks;
    }

    private boolean isCodeBlock(List<String> lines, int startIdx) {
        int codeSignals = 0;
        for (int i = startIdx; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (t.endsWith(";") || t.contains("{") || t.contains("}") || t.contains("=>")) {
                codeSignals++;
            }
        }
        return codeSignals >= 2;
    }

    private List<String> splitTextRecursivelyToMax(String text, int maxChars) {
        if (text.length() <= maxChars || maxChars <= 1) {
            return List.of(text);
        }
        List<String> halves = splitTextInHalfLossless(text);
        if (halves.size() < 2) {
            return List.of(text);
        }
        List<String> result = new ArrayList<>();
        for (String half : halves) {
            if (half.length() > maxChars && half.length() < text.length()) {
                result.addAll(splitTextRecursivelyToMax(half, maxChars));
            } else {
                result.add(half);
            }
        }
        return result;
    }
}