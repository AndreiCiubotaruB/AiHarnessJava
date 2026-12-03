import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VerifyStage extends AbstractWorkflowStage<VerifyStage.Input, VerifyStage.VerifyOutcome> {

    public record Input(PlanStage.PlanResult planResult, ExecuteStage.ExecuteResult execResult) {}
    public record VerifyOutcome(boolean passed, String missingOrFixes, String summary) {}
    private record StepVerifyOutcome(boolean passed, String missingOrFixes, String summary, String implementedSignatures) {}
    private record BlockEvidence(String implementedChanges, String implementedSignatures, String syntaxOrLogicIssues) {}
    private record ParsedDiffHunk(int oldStart, int oldEnd, String text) {}
    private record StepWithDiff(DiffAndPatchManager.PlanStep step, String diffText) {}

    private static final Pattern HUNK_HEADER_PATTERN = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");

    private int activeMaxDiffBlockChars;
    private boolean forceGroupedOrPerStepMode = false;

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

        if (!forceGroupedOrPerStepMode
                && (fullPlanText.length() + execResult.combinedDiffs().length() <= activeMaxDiffBlockChars)
                && !llamaClient.wouldExceedContextBudget(WHOLE_PASS_SYS_PROMPT, fullPlanText + "\n" + execResult.combinedDiffs())) {
            try {
                System.out.println("Verifying complete plan and combined diffs in a single pass...");
                return verifySingleWholePass(fullPlanText, execResult.combinedDiffs());
            } catch (LlamaClient.ContextLimitExceededException cle) {
                System.out.println("  [Stage 5 Split Recovery] Single-pass verify hit context limit. Switching to step-group + integration verification...");
                forceGroupedOrPerStepMode = true;
            }
        }

        List<StepWithDiff> resolvedSteps = new ArrayList<>();
        for (DiffAndPatchManager.PlanStep step : planResult.steps()) {
            String stepDiff = execResult.perStepDiffs().getOrDefault(step.stepNumber, "");
            if (stepDiff.isBlank()) {
                Path filePath = workspaceDir.resolve(step.file).toAbsolutePath().normalize();
                String fileDiff = diffsToVerify.getOrDefault(filePath, "");
                stepDiff = matchDiffHunksForStep(step, fileDiff);
            }
            resolvedSteps.add(new StepWithDiff(step, stepDiff));
        }

        List<List<StepWithDiff>> stepGroups = packStepGroupsByBudget(planResult.generalPlan(), resolvedSteps, activeMaxDiffBlockChars);
        System.out.printf("Running step-group verification (%d group(s) across %d step(s)) + holistic integration check...%n",
                stepGroups.size(), resolvedSteps.size());

        boolean allPassed = true;
        StringBuilder allMissing = new StringBuilder();
        StringBuilder allSummaries = new StringBuilder();
        Map<Integer, String> perStepFindingsMap = new LinkedHashMap<>();

        for (int g = 0; g < stepGroups.size(); g++) {
            List<StepWithDiff> group = stepGroups.get(g);
            if (group.size() == 1) {
                StepWithDiff single = group.get(0);
                StepVerifyOutcome stepOutcome = verifySingleStepWithRecovery(
                        planResult.generalPlan(), single.step(), single.diffText(), activeMaxDiffBlockChars, 0);
                recordSingleStepOutcome(single.step(), stepOutcome, allSummaries, perStepFindingsMap, allMissing);
                if (!stepOutcome.passed()) allPassed = false;
            } else {
                System.out.printf("Verifying Step Group %d/%d (%d steps)...%n", g + 1, stepGroups.size(), group.size());
                boolean groupPassed = verifyStepGroupWithRecovery(
                        planResult.generalPlan(), group, allSummaries, perStepFindingsMap, allMissing, 0);
                if (!groupPassed) allPassed = false;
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
        this.forceGroupedOrPerStepMode = true;
        this.activeMaxDiffBlockChars = Math.max(1, limits.getMaxVerifyChunkChars() >> splitDepth);
        System.out.printf("  [Stage 5 Split Recovery] Reduced max verify chunk size to %d chars.%n", activeMaxDiffBlockChars);
        return runStageLogic(input);
    }

    private String matchDiffHunksForStep(DiffAndPatchManager.PlanStep step, String fileDiff) {
        if (fileDiff == null || fileDiff.isBlank()) return "";
        if (step.actionType == DiffAndPatchManager.ActionType.CREATE_FILE) return fileDiff;

        String[] lines = fileDiff.split("\\r?\\n");
        String minusHeader = null;
        String plusHeader = null;
        List<ParsedDiffHunk> hunks = new ArrayList<>();
        StringBuilder curHunk = null;
        int curStart = 0;
        int curEnd = 0;

        for (String line : lines) {
            if (line.startsWith("--- ")) {
                if (minusHeader == null) minusHeader = line;
            } else if (line.startsWith("+++ ")) {
                if (plusHeader == null) plusHeader = line;
            } else if (line.startsWith("@@ ")) {
                if (curHunk != null) {
                    hunks.add(new ParsedDiffHunk(curStart, curEnd, curHunk.toString().trim()));
                }
                curHunk = new StringBuilder(line).append("\n");
                Matcher m = HUNK_HEADER_PATTERN.matcher(line);
                if (m.find()) {
                    curStart = Integer.parseInt(m.group(1));
                    int len = m.group(2) != null ? Integer.parseInt(m.group(2)) : 1;
                    curEnd = curStart + Math.max(1, len);
                } else {
                    curStart = 1;
                    curEnd = Integer.MAX_VALUE;
                }
            } else if (curHunk != null) {
                curHunk.append(line).append("\n");
            }
        }
        if (curHunk != null) {
            hunks.add(new ParsedDiffHunk(curStart, curEnd, curHunk.toString().trim()));
        }

        if (hunks.isEmpty()) return fileDiff;

        String header = (minusHeader != null && plusHeader != null)
                ? (minusHeader + "\n" + plusHeader)
                : ("--- a/" + step.file + "\n+++ b/" + step.file);

        int margin = 5;
        StringBuilder matched = new StringBuilder(header);
        boolean anyMatched = false;
        for (ParsedDiffHunk h : hunks) {
            boolean overlaps = (h.oldEnd() + margin >= step.startLine) && (h.oldStart() - margin <= step.endLine);
            if (overlaps) {
                matched.append("\n").append(h.text());
                anyMatched = true;
            }
        }
        return anyMatched ? matched.toString().trim() : fileDiff;
    }

    private List<List<StepWithDiff>> packStepGroupsByBudget(
            String generalPlan,
            List<StepWithDiff> items,
            int maxChars) {
        List<List<StepWithDiff>> groups = new ArrayList<>();
        if (items.isEmpty()) return groups;

        int baseOverhead = Math.min(generalPlan.length(), maxChars / 2);
        List<StepWithDiff> currentGroup = new ArrayList<>();
        int currentChars = baseOverhead;

        for (StepWithDiff swd : items) {
            int entryCost = swd.step().conceptualChange.length() + swd.diffText().length() + 140;
            if (!currentGroup.isEmpty() && (currentChars + entryCost > maxChars)) {
                groups.add(currentGroup);
                currentGroup = new ArrayList<>();
                currentChars = baseOverhead;
            }
            currentGroup.add(swd);
            currentChars += entryCost;
        }
        if (!currentGroup.isEmpty()) {
            groups.add(currentGroup);
        }
        return groups;
    }

    private boolean verifyStepGroupWithRecovery(
            String generalPlan,
            List<StepWithDiff> group,
            StringBuilder allSummaries,
            Map<Integer, String> perStepFindingsMap,
            StringBuilder allMissing,
            int depth) {

        if (group.size() == 1) {
            StepWithDiff single = group.get(0);
            StepVerifyOutcome out = verifySingleStepWithRecovery(
                    generalPlan, single.step(), single.diffText(), activeMaxDiffBlockChars, 0);
            recordSingleStepOutcome(single.step(), out, allSummaries, perStepFindingsMap, allMissing);
            return out.passed();
        }

        List<DiffAndPatchManager.PlanStep> steps = new ArrayList<>();
        StringBuilder combinedDiffs = new StringBuilder();
        for (StepWithDiff swd : group) {
            steps.add(swd.step());
            combinedDiffs.append("--- STEP ").append(swd.step().stepNumber)
                         .append(" (").append(swd.step().file).append(") ---\n")
                         .append(swd.diffText()).append("\n\n");
        }

        PromptLedger tempBuilder = new PromptLedger("");
        String groupContext = tempBuilder.buildVerifyStepGroupContext(generalPlan, steps, combinedDiffs.toString().trim());

        try {
            String response = llamaClient.chatCompletion(STEP_GROUP_SYS_PROMPT, groupContext);
            VerifyOutcome outcome = parseVerifyResponse(response);
            String signatures = extractField(response, "IMPLEMENTED_SIGNATURES:");

            StringBuilder groupRange = new StringBuilder();
            for (int i = 0; i < steps.size(); i++) {
                if (i > 0) groupRange.append(", ");
                groupRange.append("Step ").append(steps.get(i).stepNumber).append(" (").append(steps.get(i).file).append(")");
            }

            String summaryLine = String.format("Group [%s] (%s): %s",
                    groupRange, outcome.passed() ? "PASSED" : "FAILED", outcome.summary());
            allSummaries.append(summaryLine).append("\n");

            for (DiffAndPatchManager.PlanStep s : steps) {
                StringBuilder entry = new StringBuilder();
                entry.append(String.format("Step %d [%s %s Lines %d-%d] (%s): %s",
                        s.stepNumber, s.actionType, s.file, s.startLine, s.endLine,
                        outcome.passed() ? "PASSED" : "FAILED", outcome.summary()));
                if (!signatures.isBlank() && !signatures.equalsIgnoreCase("NONE")) {
                    entry.append("\n  IMPLEMENTED_SIGNATURES: ").append(signatures);
                }
                perStepFindingsMap.put(s.stepNumber, entry.toString());
            }

            if (!outcome.passed()) {
                allMissing.append(outcome.missingOrFixes()).append("\n");
            }
            return outcome.passed();
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            int mid = group.size() / 2;
            System.out.printf("  [Stage 5 Split Recovery] Step group hit context limit; splitting %d steps into 2 smaller groups (depth %d)...%n",
                    group.size(), depth + 1);
            boolean leftOk = verifyStepGroupWithRecovery(
                    generalPlan, group.subList(0, mid), allSummaries, perStepFindingsMap, allMissing, depth + 1);
            boolean rightOk = verifyStepGroupWithRecovery(
                    generalPlan, group.subList(mid, group.size()), allSummaries, perStepFindingsMap, allMissing, depth + 1);
            return leftOk && rightOk;
        }
    }

    private void recordSingleStepOutcome(
            DiffAndPatchManager.PlanStep step,
            StepVerifyOutcome stepOutcome,
            StringBuilder allSummaries,
            Map<Integer, String> perStepFindingsMap,
            StringBuilder allMissing) {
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
            allMissing.append(String.format("[FILE: %s | STEP: %d] %s%n",
                    step.file, step.stepNumber, stepOutcome.missingOrFixes()));
        }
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

        if (diffBlocks.size() == 1) {
            System.out.printf("Verifying Step %d (%s, single block)...%n", step.stepNumber, step.file);
            try {
                return verifyPlanStepBlock(generalPlan, step, diffBlocks.get(0));
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (splitDepth >= limits.getMaxContextSplitDepth()) {
                    throw cle;
                }
                if (maxBlockChars > 400 && stepDiff.length() > 400) {
                    int smallerBudget = Math.max(200, Math.min(maxBlockChars, stepDiff.length()) / 2);
                    activeMaxDiffBlockChars = Math.min(activeMaxDiffBlockChars, smallerBudget);
                    System.out.printf("  [Stage 5 Split Recovery] Step %d diff hit context limit; shrinking max block size to %d chars...%n",
                            step.stepNumber, smallerBudget);
                    return verifySingleStepWithRecovery(generalPlan, step, stepDiff, smallerBudget, splitDepth + 1);
                }
                String compactPlan = shrinkGeneralPlanForVerify(generalPlan);
                return verifySingleStepWithRecovery(compactPlan, step, stepDiff, maxBlockChars, splitDepth + 1);
            }
        }

        StringBuilder combinedExtractions = new StringBuilder();
        StringBuilder combinedSignatures = new StringBuilder();

        for (int b = 0; b < diffBlocks.size(); b++) {
            System.out.printf("Extracting verification evidence for Step %d (%s, Block %d/%d)...%n",
                    step.stepNumber, step.file, b + 1, diffBlocks.size());
            BlockEvidence evidence = extractBlockEvidenceWithRecovery(
                    generalPlan, step, diffBlocks.get(b), b + 1, diffBlocks.size(), splitDepth);

            combinedExtractions.append("=== BLOCK ").append(b + 1).append("/").append(diffBlocks.size()).append(" ===\n");
            combinedExtractions.append("IMPLEMENTED_CHANGES: ").append(evidence.implementedChanges()).append("\n");
            combinedExtractions.append("IMPLEMENTED_SIGNATURES: ").append(evidence.implementedSignatures()).append("\n");
            combinedExtractions.append("SYNTAX_OR_LOGIC_ISSUES: ").append(evidence.syntaxOrLogicIssues()).append("\n\n");

            if (!evidence.implementedSignatures().isBlank() && !evidence.implementedSignatures().equalsIgnoreCase("NONE")) {
                if (combinedSignatures.length() > 0) combinedSignatures.append("; ");
                combinedSignatures.append(evidence.implementedSignatures());
            }
        }

        System.out.printf("Evaluating combined evidence across %d blocks for Step %d (%s)...%n",
                diffBlocks.size(), step.stepNumber, step.file);
        return judgeStepFromCombinedExtractionsWithRecovery(
                generalPlan, step, combinedExtractions.toString().trim(), combinedSignatures.toString().trim(), 0);
    }

    private BlockEvidence extractBlockEvidenceWithRecovery(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String diffBlock,
            int blockNum,
            int totalBlocks,
            int depth) {

        String sysPrompt = """
            You are inspecting ONE PARTIAL DIFF BLOCK of a larger step. Do NOT fail this block for omitting changes that belong in other blocks of the same step.
            Extract factually:
            1. What concrete changes, assignments, controls, or logic are present in THIS block.
            2. Exact field names, method signatures, control names, and calls implemented in THIS block.
            3. Any syntax error, typo, mismatched identifier spelling against GENERAL PLAN, or logic bug visible inside THIS block (or NONE).
            Output strictly in this format:
            IMPLEMENTED_CHANGES: <concise factual list of what this block implements>
            IMPLEMENTED_SIGNATURES: <comma-separated exact symbols/signatures/calls seen here, or NONE>
            SYNTAX_OR_LOGIC_ISSUES: <exact bug or mismatched identifier in this block, or NONE>
            """;

        String userPrompt = "=== GENERAL PLAN (EXACT IDENTIFIERS) ===\n" + generalPlan
                + "\n\n=== TARGET STEP (BLOCK " + blockNum + "/" + totalBlocks + ") ===\n"
                + "STEP " + step.stepNumber + " [" + step.actionType + "] " + step.file + " (" + step.targetName + ")\n"
                + "GOAL: " + step.conceptualChange
                + "\n\n=== DIFF BLOCK " + blockNum + "/" + totalBlocks + " ===\n" + diffBlock;

        try {
            String resp = llamaClient.chatCompletion(sysPrompt, userPrompt);
            String changes = extractField(resp, "IMPLEMENTED_CHANGES:");
            String sigs = extractField(resp, "IMPLEMENTED_SIGNATURES:");
            String issues = extractField(resp, "SYNTAX_OR_LOGIC_ISSUES:");
            return new BlockEvidence(
                    changes.isBlank() ? resp.trim() : changes,
                    sigs.isBlank() ? "NONE" : sigs,
                    issues.isBlank() ? "NONE" : issues
            );
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            List<String> halves = splitTextInHalfLossless(diffBlock);
            if (halves.size() == 2) {
                BlockEvidence e1 = extractBlockEvidenceWithRecovery(generalPlan, step, halves.get(0), blockNum, totalBlocks, depth + 1);
                BlockEvidence e2 = extractBlockEvidenceWithRecovery(generalPlan, step, halves.get(1), blockNum, totalBlocks, depth + 1);
                return new BlockEvidence(
                        (e1.implementedChanges() + "; " + e2.implementedChanges()).trim(),
                        combineNonEmpty(e1.implementedSignatures(), e2.implementedSignatures(), "; "),
                        combineNonEmpty(e1.syntaxOrLogicIssues(), e2.syntaxOrLogicIssues(), "; ")
                );
            }
            String compactPlan = shrinkGeneralPlanForVerify(generalPlan);
            return extractBlockEvidenceWithRecovery(compactPlan, step, diffBlock, blockNum, totalBlocks, depth + 1);
        }
    }

    private StepVerifyOutcome judgeStepFromCombinedExtractionsWithRecovery(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String combinedExtractions,
            String combinedSignatures,
            int depth) {

        String sysPrompt = """
            Judge whether the COMBINED DIFF BLOCK EVIDENCE across all blocks of this step completely and accurately satisfies PLANNED STEP TO VERIFY using exact identifier names from GENERAL PLAN.
            - Fail with VERDICT: FAILED or UNSURE if ANY required item from PLANNED STEP TO VERIFY is missing across all blocks, if any identifier spelling mismatches GENERAL PLAN, or if any block reported a real syntax/logic issue.
            Output strictly in this format:
            THOUGHT: <step-by-step completeness check>
            STAGE_ACTION: FINAL_OUTPUT
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            MISSING_OR_FIXES: <exact missing item or mismatched identifier, or NONE>
            VERIFICATION_SUMMARY: <concise summary>
            """;

        String userPrompt = "=== GENERAL PLAN (SHARED CONTRACT) ===\n" + generalPlan
                + "\n\n=== PLANNED STEP TO VERIFY ===\n"
                + "STEP " + step.stepNumber + " [" + step.actionType + "] " + step.file + " (" + step.targetName + ") "
                + "[Lines " + step.startLine + "-" + step.endLine + "]\n"
                + "GOAL: " + step.conceptualChange
                + "\n\n=== COMBINED DIFF BLOCK EVIDENCE ===\n" + combinedExtractions;

        try {
            String resp = llamaClient.chatCompletion(sysPrompt, userPrompt);
            VerifyOutcome base = parseVerifyResponse(resp);
            return new StepVerifyOutcome(base.passed(), base.missingOrFixes(), base.summary(), combinedSignatures);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            String condensedEvidence = llamaClient.summarizeInternalContext(
                    "COMBINED DIFF BLOCK EVIDENCE", combinedExtractions, limits.getMaxContextSplitDepth());
            String compactPlan = shrinkGeneralPlanForVerify(generalPlan);
            return judgeStepFromCombinedExtractionsWithRecovery(
                    compactPlan, step, condensedEvidence, combinedSignatures, depth + 1);
        }
    }

    private String combineNonEmpty(String a, String b, String sep) {
        boolean aNone = a == null || a.isBlank() || a.equalsIgnoreCase("NONE");
        boolean bNone = b == null || b.isBlank() || b.equalsIgnoreCase("NONE");
        if (aNone && bNone) return "NONE";
        if (aNone) return b.trim();
        if (bNone) return a.trim();
        return a.trim() + sep + b.trim();
    }

    private String shrinkGeneralPlanForVerify(String generalPlan) {
        if (generalPlan == null || generalPlan.isBlank()) return "";
        String exactNames = extractField(generalPlan, "EXACT_NAMES:");
        if (!exactNames.isBlank() && generalPlan.length() > exactNames.length() + 400) {
            return "EXACT_NAMES: " + exactNames;
        }
        return llamaClient.summarizeInternalContext("GENERAL PLAN", generalPlan, limits.getMaxContextSplitDepth());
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
                if (depth < limits.getMaxContextSplitDepth()) {
                    String condensedFindings = llamaClient.summarizeInternalContext(
                            "PER-STEP FINDINGS", findingsBuilder.toString(), limits.getMaxContextSplitDepth());
                    String compactPlan = shrinkGeneralPlanForVerify(generalPlan);
                    return callIntegrationVerifyWithFallback(compactPlan, condensedFindings, depth + 1);
                }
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

            VerifyOutcome reconcileOut = callIntegrationVerifyWithFallback(
                    "GENERAL PLAN (SHARED CONTRACT):\n" + generalPlan,
                    sigSummary.toString().trim(),
                    depth + 1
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

    private VerifyOutcome callIntegrationVerifyWithFallback(String planText, String findingsText, int depth) {
        try {
            return callIntegrationVerify(planText, findingsText);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            System.out.printf("  [Stage 5 Split Recovery] Reconcile integration check hit context limit; condensing findings (depth %d)...%n",
                    depth + 1);
            String condensedFindings = llamaClient.summarizeInternalContext(
                    "IMPLEMENTED SIGNATURES & SUMMARIES", findingsText, limits.getMaxContextSplitDepth());
            String compactPlan = planText.length() > 1600
                    ? llamaClient.summarizeInternalContext("GENERAL PLAN", planText, limits.getMaxContextSplitDepth())
                    : planText;
            return callIntegrationVerifyWithFallback(compactPlan, condensedFindings, depth + 1);
        }
    }

    private static final String WHOLE_PASS_SYS_PROMPT = """
        Verify whether the CHANGE FILES (GIT DIFFS) completely and accurately implement EVERY planned step and cross-file contract in APPROVED PLAN.
        - Check that EVERY identifier name (fields, methods, controls, event handlers) matches APPROVED PLAN character-for-character across all files.
        - Fail with VERDICT: FAILED or UNSURE if ANY step or item was omitted, partially implemented, mismatched across files, or introduced syntax/logic errors.
        - Prefix each item in MISSING_OR_FIXES with [FILE: <File.cs> | STEP: <N>] or [CROSS-FILE].
        Output strictly in this format:
        THOUGHT: <step-by-step verification>
        STAGE_ACTION: FINAL_OUTPUT
        VERDICT: <PASSED | FAILED | UNSURE>
        CONFIDENCE: <HIGH | MEDIUM | LOW>
        MISSING_OR_FIXES: <prefixed list of exact missing items or mismatched identifiers, or NONE>
        VERIFICATION_SUMMARY: <concise summary of verification result>
        """;

    private static final String STEP_GROUP_SYS_PROMPT = """
        Verify whether MATCHED DIFF HUNKS completely and accurately implement EVERY step in PLANNED STEP GROUP TO VERIFY using exact identifier names from GENERAL PLAN.
        - Check every single step listed in PLANNED STEP GROUP TO VERIFY; do not drop or skip any step.
        - Prefix every missing or mismatched item with [FILE: <File.cs> | STEP: <N>].
        - Under IMPLEMENTED_SIGNATURES, list the exact field names, method signatures, control names, and cross-file calls actually added/modified across this group so a subsequent integration check can validate cross-file consistency.
        Output strictly in this format:
        THOUGHT: <step-by-step verification across all steps in this group>
        STAGE_ACTION: FINAL_OUTPUT
        VERDICT: <PASSED | FAILED | UNSURE>
        CONFIDENCE: <HIGH | MEDIUM | LOW>
        IMPLEMENTED_SIGNATURES: <comma-separated exact symbols/signatures/calls seen in these diffs, or NONE>
        MISSING_OR_FIXES: <prefixed list of exact missing items or mismatched identifiers, or NONE>
        VERIFICATION_SUMMARY: <concise summary>
        """;

    private VerifyOutcome verifySingleWholePass(String planText, String diffText) {
        PromptLedger tempBuilder = new PromptLedger("");
        String verifyContext = tempBuilder.buildVerifyContext(planText, diffText);
        String response = llamaClient.chatCompletion(WHOLE_PASS_SYS_PROMPT, verifyContext);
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
            STAGE_ACTION: FINAL_OUTPUT
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            IMPLEMENTED_SIGNATURES: <comma-separated exact symbols/signatures/calls seen in STEP DIFF, or NONE>
            MISSING_OR_FIXES: <exact missing item or mismatched identifier, or NONE>
            VERIFICATION_SUMMARY: <concise summary>
            """;

        String response = llamaClient.chatCompletion(sysPrompt, verifyContext);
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
            STAGE_ACTION: FINAL_OUTPUT
            VERDICT: <PASSED | FAILED | UNSURE>
            CONFIDENCE: <HIGH | MEDIUM | LOW>
            MISSING_OR_FIXES: <exact cross-file mismatch or missing plan requirement, or NONE>
            VERIFICATION_SUMMARY: <concise summary of holistic verification>
            """;

        String response = llamaClient.chatCompletion(sysPrompt, integrationContext);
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

        String hunkHeader = (!lines.isEmpty() && lines.get(0).startsWith("@@ ")) ? lines.get(0) : "";
        int bodyStart = hunkHeader.isEmpty() ? 0 : 1;

        boolean looksLikeCode = isCodeBlock(lines, bodyStart);
        if (!looksLikeCode) {
            String bodyText = String.join("\n", lines.subList(bodyStart, lines.size()));
            List<String> parts = splitTextRecursivelyToMax(bodyText, maxPayload);
            String prefix = fileHeader + (hunkHeader.isEmpty() ? "\n" : ("\n" + hunkHeader + "\n"));
            for (String p : parts) {
                subBlocks.add((prefix + p).trim());
            }
            return subBlocks;
        }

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