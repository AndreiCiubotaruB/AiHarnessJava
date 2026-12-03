import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ExecuteStage extends AbstractWorkflowStage<ExecuteStage.Input, ExecuteStage.ExecuteResult> {

    public record Input(
            PlanStage.PlanResult planResult,
            String relevantItemsManifest,
            String verifyFeedback) {}

    public record ExecuteResult(
            Set<Path> modifiedFiles,
            Map<Path, String> perFileDiffs,
            Map<Integer, String> perStepDiffs,
            String combinedDiffs) {}

    private int readOnlyPaddingLines;

    public ExecuteStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.readOnlyPaddingLines = limits.getMaxExecuteReadOnlyPaddingLines();
    }

    @Override
    public int getStageNumber() {
        return 4;
    }

    @Override
    public String getStageName() {
        return "Execute Stage";
    }

    @Override
    protected ExecuteResult runStageLogic(Input input) throws IOException {
        System.out.println("\n--- STAGE 4: EXECUTE ---");

        List<DiffAndPatchManager.PlanStep> workingSteps = cloneSteps(input.planResult().steps());
        Set<Path> targetFiles = new LinkedHashSet<>();
        for (DiffAndPatchManager.PlanStep s : workingSteps) {
            targetFiles.add(workspaceDir.resolve(s.file).toAbsolutePath().normalize());
        }
        diffManager.initDiffTracking(targetFiles);

        PromptLedger tempBuilder = new PromptLedger("");
        Map<Integer, String> perStepDiffs = new LinkedHashMap<>();
        String workingManifest = input.relevantItemsManifest() == null ? "" : input.relevantItemsManifest();

        for (int i = 0; i < workingSteps.size(); i++) {
            DiffAndPatchManager.PlanStep step = workingSteps.get(i);
            Path csFile = workspaceDir.resolve(step.file).toAbsolutePath().normalize();
            List<DiffAndPatchManager.PlanStep> remainingSteps = workingSteps.subList(i + 1, workingSteps.size());

            System.out.printf("Executing Step %d/%d [%s] on %s [Lines %d-%d]...%n",
                    i + 1, workingSteps.size(), step.actionType, step.file, step.startLine, step.endLine);

            String stepDependencies = filterRelevantItemsForStep(workingManifest, step);
            String stepVerifyFeedback = filterVerifyFeedbackForStep(input.verifyFeedback(), step);

            List<String> generatedLines = executeStepWithContextRecovery(
                    tempBuilder,
                    input.planResult().generalPlan(),
                    step,
                    csFile,
                    stepDependencies,
                    stepVerifyFeedback,
                    readOnlyPaddingLines,
                    false,
                    0
            );

            DiffAndPatchManager.StepApplyResult applyResult =
                    diffManager.applyStepAndGenerateDiff(csFile, step, generatedLines, remainingSteps);
            workingManifest = diffManager.shiftManifestLines(
                    workingManifest, step.file, step.actionType, applyResult.anchorLine(), applyResult.delta());
            activeTrackedFiles.add(csFile);
            perStepDiffs.put(step.stepNumber, applyResult.stepDiff());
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
        InteractionController.printDelimiter();
        System.out.println("\n=== GENERATED GIT-STYLE DIFFS ===\n" + (combined.isEmpty() ? "(No diffs generated)" : combined));
        return new ExecuteResult(targetFiles, perFileDiffs, perStepDiffs, combined);
    }

    @Override
    protected ExecuteResult handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        if (!activeTrackedFiles.isEmpty() && hasActiveDiffs(activeTrackedFiles)) {
            System.out.println("  [Stage 4 Split Recovery] Rolling back partial execute edits before retrying with tighter context...");
            diffManager.rollback(activeTrackedFiles);
            activeTrackedFiles.clear();
        }
        this.readOnlyPaddingLines = Math.max(0, limits.getMaxExecuteReadOnlyPaddingLines() - splitDepth);
        return runStageLogic(input);
    }

    private List<String> executeStepWithContextRecovery(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            Path csFile,
            String stepDependencies,
            String stepVerifyFeedback,
            int paddingLines,
            boolean alreadyCondensedExtras,
            int splitDepth) throws IOException {

        String readOnlyBefore = "";
        String targetSlice = "";
        String readOnlyAfter = "";

        if (step.actionType == DiffAndPatchManager.ActionType.MODIFY) {
            readOnlyBefore = paddingLines > 0 ? readContextWindow(csFile, step.startLine - paddingLines, step.startLine - 1) : "";
            targetSlice = readLinesSlice(csFile, step.startLine, step.endLine);
            readOnlyAfter = paddingLines > 0 ? readContextWindow(csFile, step.endLine + 1, step.endLine + paddingLines) : "";
        } else if (step.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
            readOnlyBefore = paddingLines > 0 ? readContextWindow(csFile, step.startLine - paddingLines, step.startLine - 1) : "";
            readOnlyAfter = readContextWindow(csFile, step.startLine, step.startLine + Math.max(1, paddingLines));
        } else if (step.actionType == DiffAndPatchManager.ActionType.INSERT_AFTER) {
            readOnlyBefore = readContextWindow(csFile, step.endLine - Math.max(1, paddingLines), step.endLine);
            readOnlyAfter = paddingLines > 0 ? readContextWindow(csFile, step.endLine + 1, step.endLine + paddingLines) : "";
        }

        try {
            return executeStepDirect(
                    contextBuilder, generalPlan, step, stepDependencies,
                    readOnlyBefore, targetSlice, readOnlyAfter, stepVerifyFeedback, true);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (splitDepth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }

            if (paddingLines > 0) {
                int smallerPadding = paddingLines / 2;
                System.out.printf("  [Stage 4 Split Recovery] Shrinking read-only padding to %d line(s) for Step %d...%n",
                        smallerPadding, step.stepNumber);
                return executeStepWithContextRecovery(
                        contextBuilder, generalPlan, step, csFile, stepDependencies, stepVerifyFeedback,
                        smallerPadding, alreadyCondensedExtras, splitDepth + 1);
            }

            if (!alreadyCondensedExtras && hasOversizedAuxiliaryContext(generalPlan, stepDependencies, stepVerifyFeedback)) {
                System.out.printf("  [Stage 4 Split Recovery] Condensing oversized contract/dependencies for Step %d to fit context...%n",
                        step.stepNumber);
                String compactPlan = generalPlan.length() > 1600
                        ? llamaClient.summarizeInternalContext("SHARED CONTRACT", generalPlan, limits.getMaxContextSplitDepth())
                        : generalPlan;
                String compactDeps = stepDependencies.length() > 800
                        ? llamaClient.summarizeInternalContext("STEP DEPENDENCIES", stepDependencies, limits.getMaxContextSplitDepth())
                        : stepDependencies;
                String compactFeedback = stepVerifyFeedback.length() > 800
                        ? llamaClient.summarizeInternalContext("VERIFICATION ISSUES", stepVerifyFeedback, limits.getMaxContextSplitDepth())
                        : stepVerifyFeedback;
                return executeStepWithContextRecovery(
                        contextBuilder, compactPlan, step, csFile, compactDeps, compactFeedback,
                        0, true, splitDepth + 1);
            }

            if (step.actionType == DiffAndPatchManager.ActionType.MODIFY) {
                List<String> targetLines = Arrays.asList(targetSlice.split("\\r?\\n", -1));
                if (targetLines.size() >= 4) {
                    return executeSplitModifyStep(
                            contextBuilder, generalPlan, step, csFile, stepDependencies,
                            readOnlyBefore, targetLines, readOnlyAfter, stepVerifyFeedback, splitDepth + 1);
                }
            }

            return executeSplitSequentialGeneration(
                    contextBuilder, generalPlan, step, stepDependencies,
                    readOnlyBefore, targetSlice, readOnlyAfter, stepVerifyFeedback, splitDepth + 1);
        }
    }

    private boolean hasOversizedAuxiliaryContext(String generalPlan, String stepDependencies, String verifyFeedback) {
        return (generalPlan != null && generalPlan.length() > 1600)
                || (stepDependencies != null && stepDependencies.length() > 800)
                || (verifyFeedback != null && verifyFeedback.length() > 800);
    }

    private List<String> executeSplitModifyStep(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            Path csFile,
            String stepDependencies,
            String readOnlyBefore,
            List<String> targetLines,
            String readOnlyAfter,
            String stepVerifyFeedback,
            int splitDepth) {

        int splitIdx = findBestSplitIndex(csFile, step.startLine, targetLines);
        int midLine = step.startLine + splitIdx - 1;

        List<String> topLines = targetLines.subList(0, splitIdx);
        List<String> bottomLines = targetLines.subList(splitIdx, targetLines.size());

        String topSlice = String.join("\n", topLines);
        String bottomSlice = String.join("\n", bottomLines);
        String topAfterBoundary = String.join("\n", bottomLines.subList(0, Math.min(3, bottomLines.size())));

        System.out.printf("  [Stage 4 Split Recovery] Splitting MODIFY Step %d (%d-%d) cleanly at line %d (depth %d)...%n",
                step.stepNumber, step.startLine, step.endLine, midLine, splitDepth);

        DiffAndPatchManager.PlanStep part1Step = new DiffAndPatchManager.PlanStep(
                step.stepNumber,
                DiffAndPatchManager.ActionType.MODIFY,
                step.file,
                step.targetName + " [Part 1/2]",
                step.startLine,
                midLine,
                step.conceptualChange + " (Implement ONLY the changes belonging to lines "
                        + step.startLine + "-" + midLine + "; Part 2 will handle lines "
                        + (midLine + 1) + "-" + step.endLine + ".)"
        );

        List<String> part1Result = generateModifySubSlice(
                contextBuilder, generalPlan, part1Step, csFile, stepDependencies,
                readOnlyBefore, topSlice, topAfterBoundary, stepVerifyFeedback, splitDepth);

        String part1Tail = String.join("\n",
                part1Result.subList(Math.max(0, part1Result.size() - 5), part1Result.size()));
        String part1Decls = extractDeclaredSignaturesCompact(part1Result);

        String part2Goal = step.conceptualChange + " (Part 1 already handled lines " + step.startLine + "-" + midLine
                + (part1Decls.isEmpty() ? "" : " defining: " + part1Decls)
                + ". Implement ONLY the remaining changes belonging to lines "
                + (midLine + 1) + "-" + step.endLine + ".)";

        DiffAndPatchManager.PlanStep part2Step = new DiffAndPatchManager.PlanStep(
                step.stepNumber,
                DiffAndPatchManager.ActionType.MODIFY,
                step.file,
                step.targetName + " [Part 2/2]",
                midLine + 1,
                step.endLine,
                part2Goal
        );

        List<String> part2Result = generateModifySubSlice(
                contextBuilder, generalPlan, part2Step, csFile, stepDependencies,
                part1Tail, bottomSlice, readOnlyAfter, stepVerifyFeedback, splitDepth);

        List<String> combined = new ArrayList<>(part1Result.size() + part2Result.size());
        combined.addAll(part1Result);
        combined.addAll(part2Result);

        String combinedStr = String.join("\n", combined);
        String fullOldSlice = String.join("\n", targetLines);
        if (!hasBalancedBraces(DiffAndPatchManager.ActionType.MODIFY, fullOldSlice, combinedStr)) {
            System.out.println("  [Stage 4 Split Recovery] Warning: merged split slice brace balance mismatch; Stage 5 Verify will inspect.");
        }
        return combined;
    }

    private List<String> generateModifySubSlice(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep subStep,
            Path csFile,
            String stepDependencies,
            String readOnlyBefore,
            String subSlice,
            String readOnlyAfter,
            String stepVerifyFeedback,
            int splitDepth) {
        try {
            return executeStepDirect(
                    contextBuilder, generalPlan, subStep, stepDependencies,
                    readOnlyBefore, subSlice, readOnlyAfter, stepVerifyFeedback, false);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            List<String> subLines = Arrays.asList(subSlice.split("\\r?\\n", -1));
            if (splitDepth >= limits.getMaxContextSplitDepth() || subLines.size() < 4) {
                throw cle;
            }
            return executeSplitModifyStep(
                    contextBuilder, generalPlan, subStep, csFile, stepDependencies,
                    readOnlyBefore, subLines, readOnlyAfter, stepVerifyFeedback, splitDepth + 1);
        }
    }

    private List<String> executeSplitSequentialGeneration(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String stepDependencies,
            String readOnlyBefore,
            String targetSlice,
            String readOnlyAfter,
            String stepVerifyFeedback,
            int splitDepth) {

        if (splitDepth > limits.getMaxContextSplitDepth()) {
            throw new LlamaClient.ContextLimitExceededException(
                    "Stage 4 sequential generation exceeded max split depth (" + limits.getMaxContextSplitDepth() + ").");
        }

        System.out.printf("  [Stage 4 Split Recovery] Generating Step %d (%s) in 2 sequential parts (depth %d)...%n",
                step.stepNumber, step.actionType, splitDepth);

        DiffAndPatchManager.PlanStep part1Step = new DiffAndPatchManager.PlanStep(
                step.stepNumber,
                step.actionType,
                step.file,
                step.targetName + " [Part 1/2]",
                step.startLine,
                step.endLine,
                step.conceptualChange + " (Generate ONLY the FIRST HALF of the required code, stopping cleanly at a complete statement or member boundary. Part 2 will emit the rest.)"
        );

        List<String> part1Lines;
        try {
            part1Lines = executeStepDirect(
                    contextBuilder, generalPlan, part1Step, stepDependencies,
                    readOnlyBefore, targetSlice, readOnlyAfter, stepVerifyFeedback, false);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (splitDepth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            part1Lines = executeSplitSequentialGeneration(
                    contextBuilder, generalPlan, part1Step, stepDependencies,
                    readOnlyBefore, targetSlice, readOnlyAfter, stepVerifyFeedback, splitDepth + 1);
        }

        String part1Tail = String.join("\n",
                part1Lines.subList(Math.max(0, part1Lines.size() - 6), part1Lines.size()));
        String part1Decls = extractDeclaredSignaturesCompact(part1Lines);

        String part2Goal = step.conceptualChange
                + (part1Decls.isEmpty() ? "" : " (Part 1 already emitted: " + part1Decls + ".)")
                + " Output ONLY the REMAINING code continuing immediately after READ-ONLY CONTEXT BEFORE. Do NOT repeat Part 1.";

        DiffAndPatchManager.PlanStep part2Step = new DiffAndPatchManager.PlanStep(
                step.stepNumber,
                step.actionType,
                step.file,
                step.targetName + " [Part 2/2]",
                step.startLine,
                step.endLine,
                part2Goal
        );

        List<String> part2Lines;
        try {
            part2Lines = executeStepDirect(
                    contextBuilder, generalPlan, part2Step, stepDependencies,
                    part1Tail, "", readOnlyAfter, stepVerifyFeedback, false);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (splitDepth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            part2Lines = executeSplitSequentialGeneration(
                    contextBuilder, generalPlan, part2Step, stepDependencies,
                    part1Tail, "", readOnlyAfter, stepVerifyFeedback, splitDepth + 1);
        }

        List<String> combined = new ArrayList<>(part1Lines.size() + part2Lines.size());
        combined.addAll(part1Lines);
        combined.addAll(part2Lines);
        return combined;
    }

    private String extractDeclaredSignaturesCompact(List<String> codeLines) {
        if (codeLines == null || codeLines.isEmpty()) return "";
        List<String> sigs = new ArrayList<>();
        Pattern declPat = Pattern.compile("^\\s*(?:public|private|protected|internal|static|virtual|override|async|readonly|const)\\b[^;={]{4,90}");
        for (String line : codeLines) {
            String trimmed = line.trim();
            if (declPat.matcher(trimmed).find()) {
                String clean = trimmed.replaceAll("\\s+", " ");
                if (clean.length() > 90) clean = clean.substring(0, 90);
                sigs.add(clean);
                if (sigs.size() >= 12) break;
            }
        }
        return String.join("; ", sigs);
    }

    private List<String> executeStepDirect(
            PromptLedger contextBuilder,
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String stepDependencies,
            String readOnlyBefore,
            String targetSlice,
            String readOnlyAfter,
            String stepVerifyFeedback,
            boolean enforceBraceBalance) {

        String feedback = "";
        String lastValidCandidate = null;
        int maxRetries = Math.max(1, limits.getMaxThinkSteps());
        int attempt = 0;

        String actionInstruction = switch (step.actionType) {
            case MODIFY -> "Replace ONLY the TARGET CODE SLICE TO REPLACE with complete, verbatim C# lines. Never use ellipsis comments and do NOT include READ-ONLY context lines.";
            case INSERT_BEFORE -> "Output ONLY the brand-new C# code lines to insert immediately BEFORE the anchor shown at the start of READ-ONLY CONTEXT AFTER. Do NOT repeat existing lines.";
            case INSERT_AFTER -> "Output ONLY the brand-new C# code lines to insert immediately AFTER the anchor shown at the end of READ-ONLY CONTEXT BEFORE. Do NOT repeat existing lines.";
            case CREATE_FILE -> "Output the complete C# source code for the brand-new file.";
        };

        String mutateSysPrompt = """
            Implement the STEP TO EXECUTE in valid C# matching surrounding indentation and naming.
            STRICT RULE: Do NOT write ANY comments (no //, no /* */, no /// XML doc comments) anywhere in the generated C# code.
            If PREVIOUS VERIFICATION ISSUES TO FIX is present, you MUST apply those fixes in addition to the step goal.
            Keep your internal reasoning brief and direct so you leave ample room for the full C# code output.
            """ + actionInstruction + """
            Output strictly in this format:
            THOUGHT: <1-2 concise sentences>
            STAGE_ACTION: FINAL_OUTPUT
            MODIFIED_CODE_START
            <exact comment-free C# code lines>
            MODIFIED_CODE_END
            """;

        while (true) {
            if (attempt >= maxRetries) {
                if (lastValidCandidate != null) {
                    System.out.println("  [Execute] Using last syntax-valid candidate for Step " + step.stepNumber + " (Stage 5 Verify will validate).");
                    return Arrays.asList(lastValidCandidate.split("\\r?\\n", -1));
                }
                int extra = interaction.awaitLimitIncreaseGate("Execute Step " + step.stepNumber + " Retries", maxRetries);
                if (extra > 0) {
                    maxRetries += extra;
                    limits.setMaxThinkSteps(Math.max(limits.getMaxThinkSteps(), maxRetries));
                    persistLimitsQuietly();
                } else {
                    throw new IllegalStateException("Step " + step.stepNumber + " (" + step.file + ") failed to produce valid code after " + maxRetries + " attempts.");
                }
            }
            attempt++;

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

            String mutationResponse = thinkLoop.executeLoop(mutateSysPrompt, execContext, 1, true, false);
            String newCodeBlock = extractBetween(mutationResponse, "MODIFIED_CODE_START", "MODIFIED_CODE_END");

            if (newCodeBlock.equals(mutationResponse.trim()) || newCodeBlock.isBlank()) {
                feedback = "Formatting Error: Wrap non-empty C# code between MODIFIED_CODE_START and MODIFIED_CODE_END.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " missing code markers. Retrying...");
                continue;
            }

            if (containsCSharpComments(newCodeBlock)) {
                feedback = "Comment Error: Do NOT include any comments (//, /* */, or ///) in the generated C# code. Remove all comments and output clean code only.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " contained comments. Retrying...");
                continue;
            }

            if (enforceBraceBalance && step.actionType == DiffAndPatchManager.ActionType.MODIFY
                    && newCodeBlock.trim().equals(targetSlice.trim())) {
                feedback = "No-Op Error: You returned the exact unchanged original code. Apply the requested GOAL changes.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " returned unchanged code. Retrying...");
                continue;
            }

            if (enforceBraceBalance && !hasBalancedBraces(step.actionType, targetSlice, newCodeBlock)) {
                feedback = "Syntax Error: Unbalanced '{' or '}' braces in generated code.";
                System.out.println("  [Execute Validation] Attempt " + attempt + " failed brace check. Retrying...");
                continue;
            }

            lastValidCandidate = newCodeBlock;

            String validationReason = validateGeneratedCodeWithRecovery(
                    generalPlan, step, targetSlice, newCodeBlock, stepVerifyFeedback);
            if (validationReason.isBlank()) {
                System.out.println("  [Execute Validation] Step " + step.stepNumber + " passed on attempt " + attempt + ".");
                return Arrays.asList(newCodeBlock.split("\\r?\\n", -1));
            }

            feedback = validationReason;
            System.out.println("  [Execute Validation] Attempt " + attempt + " failed (" + feedback + "). Retrying...");
        }
    }

    private String validateGeneratedCodeWithRecovery(
            String generalPlan,
            DiffAndPatchManager.PlanStep step,
            String targetSlice,
            String newCodeBlock,
            String stepVerifyFeedback) {

        String validateSysPrompt = """
            Verify whether the GENERATED CODE implements EVERY item in STEP TO EXECUTE and any VERIFICATION ISSUES TO FIX with exact identifier names.
            - Check every single field name, method name, and item listed in STEP TO EXECUTE and SHARED CONTRACT.
            - Fail if ANY item is omitted, abbreviated, or uses a different identifier spelling (for example missing underscore or different suffix).
            - If VERIFICATION ISSUES TO FIX is present, it overrides any conflicting wording in STEP TO EXECUTE.
            - Keep REASON to 1-2 short sentences naming the exact missing or mismatched identifier.
            Output strictly:
            ADHERENCE_VERDICT: <PASSED | FAILED>
            REASON: <concise explanation>
            """;

        String fullPrompt = "=== SHARED CONTRACT (EXACT IDENTIFIERS) ===\n" + generalPlan
                + "\n\n=== STEP TO EXECUTE ===\n"
                + "ACTION: " + step.actionType + "\nGOAL: " + step.conceptualChange
                + (stepVerifyFeedback.isBlank()
                    ? "" : "\n\n=== VERIFICATION ISSUES TO FIX (AUTHORITATIVE OVERRIDE) ===\n" + stepVerifyFeedback)
                + (step.actionType == DiffAndPatchManager.ActionType.MODIFY && !targetSlice.isBlank()
                    ? "\n\n=== ORIGINAL CODE SLICE ===\n" + targetSlice : "")
                + "\n\n=== GENERATED CODE ===\n" + newCodeBlock;

        try {
            return evaluateValidationResponse(llamaClient.chatCompletion(validateSysPrompt, fullPrompt));
        } catch (LlamaClient.ContextLimitExceededException cle) {
            System.out.println("  [Execute Validation] Context limit hit during validation; retrying with compact contract...");
            String compactContract = extractField(generalPlan, "EXACT_NAMES:");
            if (compactContract.isBlank()) {
                compactContract = llamaClient.summarizeInternalContext(
                        "SHARED CONTRACT", generalPlan, limits.getMaxContextSplitDepth());
            }
            String compactPrompt = "=== EXACT IDENTIFIERS ===\n" + compactContract
                    + "\n\n=== STEP TO EXECUTE ===\n"
                    + "ACTION: " + step.actionType + "\nGOAL: " + step.conceptualChange
                    + (stepVerifyFeedback.isBlank()
                        ? "" : "\n\n=== VERIFICATION ISSUES TO FIX ===\n" + stepVerifyFeedback)
                    + "\n\n=== GENERATED CODE ===\n" + newCodeBlock;
            try {
                return evaluateValidationResponse(llamaClient.chatCompletion(validateSysPrompt, compactPrompt));
            } catch (LlamaClient.ContextLimitExceededException cle2) {
                throw cle2;
            }
        }
    }

    private String evaluateValidationResponse(String valResponse) {
        String verdict = extractField(valResponse, "ADHERENCE_VERDICT:");
        String reason = extractField(valResponse, "REASON:");
        if (verdict.toUpperCase(Locale.ROOT).contains("PASSED")) {
            return "";
        }
        return reason.isBlank() ? "Generated code did not match step goal." : reason;
    }

    private boolean containsCSharpComments(String code) {
        if (code == null || code.isEmpty()) return false;
        int i = 0;
        int n = code.length();
        while (i < n) {
            char c = code.charAt(i);
            char next = (i + 1 < n) ? code.charAt(i + 1) : '\0';
            if (c == '/' && (next == '/' || next == '*')) {
                return true;
            } else if (c == '@' && next == '"') {
                i += 2;
                while (i < n) {
                    if (code.charAt(i) == '"' && (i + 1 < n && code.charAt(i + 1) == '"')) {
                        i += 2;
                    } else if (code.charAt(i) == '"') {
                        i++;
                        break;
                    } else {
                        i++;
                    }
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                while (i < n && code.charAt(i) != quote) {
                    if (code.charAt(i) == '\\' && i + 1 < n) {
                        i += 2;
                    } else {
                        i++;
                    }
                }
                if (i < n) i++;
            } else {
                i++;
            }
        }
        return false;
    }

    private int findBestSplitIndex(Path csFile, int sliceStartLine, List<String> lines) {
        int n = lines.size();
        int mid = n / 2;
        int lo = Math.max(1, n / 4);
        int hi = Math.min(n - 1, (3 * n) / 4);

        try {
            if (csFile != null && Files.exists(csFile)) {
                CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
                List<Integer> fnStarts = new ArrayList<>();
                for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                    collectFunctionStartLines(cls, fnStarts);
                }
                int bestFnIdx = -1;
                int bestFnDist = Integer.MAX_VALUE;
                for (int fnStart : fnStarts) {
                    int relIdx = fnStart - sliceStartLine;
                    if (relIdx >= lo && relIdx <= hi) {
                        int dist = Math.abs(relIdx - mid);
                        if (dist < bestFnDist) {
                            bestFnDist = dist;
                            bestFnIdx = relIdx;
                        }
                    }
                }
                if (bestFnIdx != -1) {
                    return bestFnIdx;
                }
            }
        } catch (Exception ignored) {
        }

        int bracketCut = findCodeCutBeforeFunction(lines, 0, mid);
        if (bracketCut + 1 >= lo && bracketCut + 1 <= hi) {
            return bracketCut + 1;
        }

        int depth = 0;
        int bestIdx = mid;
        int bestScore = Integer.MAX_VALUE;

        for (int i = 0; i < n; i++) {
            String masked = CsStructuralParser.maskCommentsAndStrings(lines.get(i));
            for (int c = 0; c < masked.length(); c++) {
                if (masked.charAt(c) == '{') depth++;
                else if (masked.charAt(c) == '}') depth = Math.max(0, depth - 1);
            }
            int splitPoint = i + 1;
            if (splitPoint >= lo && splitPoint <= hi) {
                int distPenalty = Math.abs(splitPoint - mid);
                int blankBonus = lines.get(i).isBlank() ? -10 : 0;
                int score = (depth * 25) + distPenalty + blankBonus;
                if (score < bestScore) {
                    bestScore = score;
                    bestIdx = splitPoint;
                }
            }
        }
        return bestIdx;
    }

    private void collectFunctionStartLines(CsStructuralParser.ParsedClass cls, List<Integer> out) {
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            out.add(fn.startLine());
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            collectFunctionStartLines(nested, out);
        }
    }

    private String filterRelevantItemsForStep(String manifest, DiffAndPatchManager.PlanStep step) {
        if (manifest == null || manifest.isBlank()) return "(None)";
        String combinedTargetAndGoal = (step.targetName + " " + step.conceptualChange).toLowerCase(Locale.ROOT);
        Set<String> selected = new LinkedHashSet<>();

        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            Matcher nameMatcher = Pattern.compile("NAME:\\s*([^|]+)").matcher(trimmed);
            if (nameMatcher.find()) {
                String symName = nameMatcher.group(1).trim().toLowerCase(Locale.ROOT);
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

    private String filterVerifyFeedbackForStep(String verifyFeedback, DiffAndPatchManager.PlanStep step) {
        if (verifyFeedback == null || verifyFeedback.isBlank()) return "";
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

    private List<DiffAndPatchManager.PlanStep> cloneSteps(List<DiffAndPatchManager.PlanStep> original) {
        List<DiffAndPatchManager.PlanStep> copy = new ArrayList<>();
        for (DiffAndPatchManager.PlanStep s : original) {
            copy.add(new DiffAndPatchManager.PlanStep(
                    s.stepNumber, s.actionType, s.file, s.targetName, s.startLine, s.endLine, s.conceptualChange));
        }
        return copy;
    }

    public static Map<Path, String> parsePerFileDiffsFromCombined(Path workspaceDir, String combinedDiffs) {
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
                if (currentBuilder == null) currentBuilder = new StringBuilder();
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
}