import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ExecuteStep extends AbstractWorkflowStage<ExecuteStep.Input, ExecuteStep.ExecutedStepRecord> {

    public record Input(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            String workingManifest,
            Set<Path> trackedFiles,
            Map<Integer, ExecutedStepRecord> executedByStep,
            Set<Integer> allowedBacktrackSteps,
            String stepUserGuidance,
            StepFailureFeedback failureFeedback,
            boolean isFixPass,
            boolean directRefinementMode,
            DiffAndPatchManager.LiveLineSpan directRefinementSpan) {}

    public record ExecutedStepRecord(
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
            boolean stalledOnRepeatedPatch,
            boolean backtrackRequested,
            Set<Integer> backtrackTargetSteps,
            String backtrackReason) {}

    public record StepFailureFeedback(
            boolean explicitlyBlamed,
            String latestVerifierFeedback,
            String previousFaultyDiff,
            String previousBlamedPatchKey,
            List<String> priorMistakesHistory,
            String movedFromCanceledContext) {}

    private record ExtractedCodeResult(String code, String emptyCause) {}

    private static final Pattern LEAKED_LINE_NUM_PATTERN = Pattern.compile("^[ \\t]*(\\d+):([ \\t]?)(.*)$");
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

    private final ExecuteAndVerifyStage.ActiveBudgets budgets;

    public ExecuteStep(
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
        return "Execute Step";
    }

    @Override
    protected ExecutedStepRecord runStageLogic(Input input) throws IOException {
        return executeTask(
                input.contract(),
                input.task(),
                input.workingManifest(),
                input.trackedFiles(),
                input.executedByStep(),
                input.allowedBacktrackSteps(),
                input.stepUserGuidance(),
                input.failureFeedback(),
                input.isFixPass(),
                input.directRefinementMode(),
                input.directRefinementSpan());
    }

    @Override
    protected ExecutedStepRecord handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        // Context recovery is managed locally by ExecuteAndVerifyStage so completed steps are never rolled back.
        throw ex;
    }

    private boolean shouldUseThinkOnFirstAttempt(PlanStage.PlannedTask task) {
        if (task == null) return false;
        boolean isDesigner = task.file() != null
                && task.file().toLowerCase(Locale.ROOT).endsWith(".designer.cs");
        if (isDesigner || task.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE) {
            return false;
        }
        String typeUpper = task.targetType() == null ? "" : task.targetType().trim().toUpperCase(Locale.ROOT);
        return typeUpper.contains("FUNC") || typeUpper.contains("METHOD") || typeUpper.contains("PROP");
    }

    public ExecutedStepRecord executeTask(
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            String workingManifest,
            Set<Path> trackedFiles,
            Map<Integer, ExecutedStepRecord> executedByStep,
            Set<Integer> allowedBacktrackSteps,
            String stepUserGuidance,
            StepFailureFeedback failureFeedback,
            boolean isFixPass,
            boolean directRefinementMode,
            DiffAndPatchManager.LiveLineSpan directRefinementSpan) throws IOException {

        Path csFile = workspaceDir.resolve(task.file()).toAbsolutePath().normalize();
        trackedFiles.add(csFile);
        diffManager.trackFileIfAbsent(csFile);

        boolean fileExists = Files.exists(csFile);
        List<String> allFileLines = fileExists ? Files.readAllLines(csFile) : Collections.emptyList();
        int totalFileLines = allFileLines.size();

        String liveCodeView;
        int resolvedStart = 1;
        int resolvedEnd = Math.max(1, totalFileLines);
        int viewedStart = 1;
        int viewedEnd = Math.max(1, totalFileLines);
        boolean hasNumberedView = false;

        if (directRefinementMode && directRefinementSpan != null && fileExists && totalFileLines > 0) {
            resolvedStart = Math.max(1, Math.min(directRefinementSpan.startLine(), totalFileLines));
            resolvedEnd = Math.max(resolvedStart, Math.min(directRefinementSpan.endLine(), totalFileLines));
            int pad = budgets.getMaxReadOnlyPaddingLines() == 0
                    ? 0
                    : Math.max(6, budgets.getMaxReadOnlyPaddingLines());
            int spanLen = resolvedEnd - resolvedStart + 1;
            hasNumberedView = true;
            if (spanLen <= budgets.getMaxInspectChunkLines()) {
                int viewStart = Math.max(1, resolvedStart - pad);
                int viewEnd = Math.min(totalFileLines, resolvedEnd + pad);
                viewedStart = viewStart;
                viewedEnd = viewEnd;
                liveCodeView = "=== LIVE ON-DISK CODE FOR STEP " + task.stepNumber()
                        + " (" + task.file() + " LINES " + viewStart + "-" + viewEnd + ") ===\n"
                        + "(Step " + task.stepNumber() + "'s currently applied lines are " + resolvedStart + "-" + resolvedEnd
                        + ". Apply ONLY the requested refinement within/around these lines without touching other steps.)\n"
                        + readNumberedLinesSlice(csFile, viewStart, viewEnd);
            } else {
                viewedStart = Math.max(1, resolvedStart - pad);
                viewedEnd = Math.min(totalFileLines, resolvedEnd + pad);
                liveCodeView = buildLosslessOversizedLiveView(
                        csFile, allFileLines, task, resolvedStart, resolvedEnd,
                        workingManifest, stepUserGuidance, failureFeedback);
            }
        } else if (task.suggestedAction() == DiffAndPatchManager.ActionType.CREATE_FILE || !fileExists) {
            liveCodeView = "(Brand-new file to create: " + task.file() + ")";
        } else {
            boolean resolvedViaAnchor = false;
            boolean symbolExistsOnDisk = false;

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
            if (resolvedViaAnchor && spanLen > budgets.getMaxInspectChunkLines()) {
                if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_AFTER) {
                    resolvedStart = resolvedEnd;
                    spanLen = 1;
                } else if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
                    resolvedEnd = resolvedStart;
                    spanLen = 1;
                }
            }

            if (!resolvedViaAnchor && symbolExistsOnDisk && spanLen > budgets.getMaxInspectChunkLines()) {
                if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_AFTER) {
                    resolvedStart = resolvedEnd;
                    spanLen = 1;
                } else if (task.suggestedAction() == DiffAndPatchManager.ActionType.INSERT_BEFORE) {
                    resolvedEnd = resolvedStart;
                    spanLen = 1;
                }
            }

            int basePad = budgets.getMaxReadOnlyPaddingLines();
            boolean isSectionTask = "SECTION".equalsIgnoreCase(task.targetType());
            int pad = (basePad == 0)
                    ? 0
                    : (isSectionTask
                            ? Math.max(12, basePad)
                            : ((resolvedViaAnchor || !symbolExistsOnDisk) ? Math.max(8, basePad) : basePad));
            hasNumberedView = totalFileLines > 0;

            if (spanLen <= budgets.getMaxInspectChunkLines()) {
                int viewStart = Math.max(1, resolvedStart - pad);
                int viewEnd = Math.min(totalFileLines, resolvedEnd + pad);
                viewedStart = viewStart;
                viewedEnd = viewEnd;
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
                int oversizePad = basePad == 0 ? 0 : Math.max(4, basePad);
                viewedStart = Math.max(1, resolvedStart - oversizePad);
                viewedEnd = Math.min(totalFileLines, resolvedEnd + oversizePad);
                liveCodeView = buildLosslessOversizedLiveView(
                        csFile, allFileLines, task, resolvedStart, resolvedEnd,
                        workingManifest, stepUserGuidance, failureFeedback);
            }
        }

        String readOnlyRefContext = buildMultiItemReferenceContext(contract, task, workingManifest, executedByStep);

        String sysPrompt = """
            Implement ONLY the SINGLE TASK below in valid C# inside the specified FILE and TARGET using the exact live line numbers shown.
            Rules:
            - STRICT SCOPE: Implement EVERY item requested in TASK GOAL (and USER GUIDANCE if present) and NOTHING EXTRA. Do NOT add unrequested methods, fields, or unrelated edits.
            - PRECEDENCE ORDER: `USER GUIDANCE` (if present) and `VERIFIER FEEDBACK` (if present) > `TASK GOAL` > `SHARED CONTRACT` > existing file conventions.
            - EXACT RUNTIME BEHAVIOR & EDIT STRATEGY:
              * Obey the exact Trigger -> Affected Target(s) -> Effect behavior specified (e.g., if an action must update BOTH an original and its paired clone/all targets together, do NOT narrow it to only `sender`; if only `sender` is specified, do NOT mutate others).
              * Obey the exact edit strategy: when `TASK GOAL` / `USER GUIDANCE` asks to modify an existing function in-place, use `ACTION: MODIFY` on that function and NEVER create a cloned/duplicate function instead. Create a new function ONLY when explicitly requested.
            - LOCAL STYLE & STRUCTURAL MATCHING (OVERRIDE-SAFE):
              * By default, match the surrounding code's logical grouping, blank-line paragraphing, statement ordering, and indentation (e.g., if a `.Designer.cs` section only instantiates controls or only sets one control's properties per paragraph, emit ONLY the matching kind of statements in the same style).
              * If `USER GUIDANCE` or `TASK GOAL` explicitly asks to reformat, relocate, or change the file's structure, follow that explicit request rather than preserving the old layout.
            - FILE & SCOPE ISOLATION: Edit ONLY the specified FILE and TARGET. NEVER edit unrelated files here.
            - READ-ONLY REFERENCE CONTEXT (if provided) shows related symbols and earlier step signatures for reference only — DO NOT edit or duplicate them here.
            - NEVER include line-number prefixes (like "773: ") inside MODIFIED_CODE_START/MODIFIED_CODE_END. Output raw C# code only, matching the exact indentation of the surrounding lines.
            - STRICT COMMENT RULE: Preserve any existing comments already present in the target lines being modified, but do NOT add any NEW comments (no new //, /* */, or /// comments).
            - Never use placeholder/ellipsis comments ("// ...", "// existing code"). Output complete verbatim C# lines.
            - Prefer narrow MODIFY, INSERT_BEFORE, or INSERT_AFTER over rewriting an entire large method.
            - For INSERT_BEFORE and INSERT_AFTER, LINES MUST be a single exact anchor line (e.g. 42-42) and output ONLY the brand-new lines to insert (net 0 braces).
            - For MODIFY, LINES MUST be the exact inclusive range being replaced (e.g. 40-48) and output ONLY the replacement lines for that exact range. Do NOT include unrelated closing '}' braces in MODIFY.
            - If the GOAL is ALREADY completely satisfied in the LIVE ON-DISK CODE shown, output ACTION: NO_CHANGE_NEEDED and explain why in STEP_SUMMARY.
            - ONLY if an earlier completed step's code on disk makes THIS step genuinely impossible without changing that earlier step, output ACTION: REQUEST_BACKTRACK with BACKTRACK_STEPS and BACKTRACK_REASON.
            - Use exact spellings from EXACT_NAMES character-for-character.
            Output strictly in this format:
            ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE|NO_CHANGE_NEEDED|REQUEST_BACKTRACK>
            LINES: <start>-<end>
            STEP_SUMMARY: <1 concise sentence describing what this edit does>
            IMPLEMENTED_SIGNATURES: <comma-separated exact fields/controls/methods/calls added or modified, or NONE>
            BACKTRACK_STEPS: <comma-separated earlier applied step integers if ACTION is REQUEST_BACKTRACK, else NONE>
            BACKTRACK_REASON: <concrete reason if ACTION is REQUEST_BACKTRACK, else NONE>
            MODIFIED_CODE_START
            <exact C# code lines with NO line numbers and NO newly added comments>
            MODIFIED_CODE_END
            """;

        int maxRetries = Math.max(1, limits.getMaxThinkSteps());
        String localFeedback = "";
        Set<String> seenLocalErrorPatchKeys = new HashSet<>();
        DiffAndPatchManager.ActionType defaultAction = directRefinementMode
                ? DiffAndPatchManager.ActionType.MODIFY
                : task.suggestedAction();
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
            boolean useThinkThisAttempt = isFixPass
                    || directRefinementMode
                    || attempt > 1
                    || shouldUseThinkOnFirstAttempt(task);
            System.out.printf("  [Step %d] Generating %s :: %s (attempt %d/%d, mode=%s)...%n",
                    task.stepNumber(), task.file(), task.targetName(), attempt, maxRetries,
                    useThinkThisAttempt ? "think" : "no-think");

            StringBuilder userPrompt = new StringBuilder();
            if (stepUserGuidance != null && !stepUserGuidance.isBlank()) {
                userPrompt.append("=== STEP USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES SHARED CONTRACT & ORIGINAL GOAL IF CONFLICTING) ===\n")
                          .append(stepUserGuidance).append("\n\n");
            }
            userPrompt.append("=== SHARED CONTRACT (GLOBAL CONSTRAINTS ONLY) ===\n")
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
                userPrompt.append("=== READ-ONLY REFERENCE CONTEXT (DO NOT EDIT) ===\n")
                          .append(readOnlyRefContext).append("\n\n");
            }

            if (isFixPass && failureFeedback != null) {
                userPrompt.append("=== VERIFIER / REFINEMENT FEEDBACK ===\n");
                if (!failureFeedback.latestVerifierFeedback().isBlank()) {
                    userPrompt.append("Required Fix:\n").append(failureFeedback.latestVerifierFeedback()).append("\n\n");
                }
                if (!failureFeedback.movedFromCanceledContext().isBlank()) {
                    userPrompt.append("Code Removed/Moved From Canceled Step(s) (Reference for Migration):\n")
                              .append(failureFeedback.movedFromCanceledContext()).append("\n\n");
                }
                if (!failureFeedback.previousFaultyDiff().isBlank()) {
                    userPrompt.append(failureFeedback.explicitlyBlamed()
                                    ? "Previous Faulty Diff (REMOVED FROM DISK — none of these lines exist anymore; implement fresh from the live code shown below without reusing the flawed approach):\n"
                                    : "Previous Diff (Rolled Back — Re-apply Against Updated Code):\n")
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

            resetThinkFallbackFlag();
            String response = useThinkThisAttempt
                    ? callThinkCodeTracked(sysPrompt, userPrompt.toString())
                    : llamaClient.chatCompletionNoThink(sysPrompt, userPrompt.toString());

            if (useThinkThisAttempt && didTurnFallbackToNoThink()) {
                System.out.printf("  [Notice] Step %d code generation (attempt %d/%d) hit maxReasoningChunks and fell back to no-think mode (VerifyStep will still inspect the resulting diff).%n",
                        task.stepNumber(), attempt, maxRetries);
            }

            String normalizedMeta = stripMarkdownLabels(response);
            String rawActionField = extractField(normalizedMeta, "ACTION:").toUpperCase(Locale.ROOT);

            if (rawActionField.contains("REQUEST_BACKTRACK")) {
                Set<Integer> btTargets = filterValidBacktrackTargets(
                        allowedBacktrackSteps,
                        Utils.parseIntSet(extractField(normalizedMeta, "BACKTRACK_STEPS:")));
                String btReason = Utils.extractSectionBounded(normalizedMeta, "BACKTRACK_REASON:", List.of("MODIFIED_CODE_START"), true);
                if (!btTargets.isEmpty()) {
                    return new ExecutedStepRecord(
                            task.stepNumber(), task.file(), task.targetName(),
                            "REQUEST_BACKTRACK", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                            btReason, "NONE", "", "", false, true, btTargets, btReason);
                }
                localFeedback = "Backtrack Error: REQUEST_BACKTRACK named no valid unlocked earlier applied step. Implement Step "
                        + task.stepNumber() + " directly against the current code.";
                System.out.printf("  [Step %d Local Guard] Attempt %d/%d failed: %s%n",
                        task.stepNumber(), attempt, maxRetries, localFeedback);
                continue;
            }

            if (rawActionField.contains("NO_CHANGE_NEEDED")) {
                if (!blockNoChangeNeeded) {
                    String stepSummary = extractField(normalizedMeta, "STEP_SUMMARY:");
                    String reason = stepSummary.isBlank()
                            ? (blamedStepWasRolledBack ? "Previous faulty diff undone; no further edit required." : "Already satisfied on disk.")
                            : stepSummary;
                    System.out.printf("  -> [No Change Needed Step %d] %s (%s): %s%n",
                            task.stepNumber(), task.file(), task.targetName(), reason);
                    return new ExecutedStepRecord(
                            task.stepNumber(), task.file(), task.targetName(),
                            "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                            reason, "NONE", "", "", false, false, Collections.emptySet(), "");
                }
                String noChangeKey = "NO_CHANGE_BLOCKED|NO_CHANGE_NEEDED";
                if (!seenLocalErrorPatchKeys.add(noChangeKey)) {
                    String reason = "Deferred to step verification after repeating NO_CHANGE_NEEDED on blamed step with empty prior diff.";
                    System.out.printf("  [Step %d Local Guard] Repeating error cycle (NO_CHANGE_BLOCKED); deferring to step verification.%n",
                            task.stepNumber());
                    return new ExecutedStepRecord(
                            task.stepNumber(), task.file(), task.targetName(),
                            "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                            reason, "NONE", "", "", true, false, Collections.emptySet(), "");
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

            DiffAndPatchManager.ActionType action = parseActionField(normalizedMeta, defaultAction);
            int[] linesRange = parseLinesField(normalizedMeta, resolvedStart, resolvedEnd);
            String stepSummary = extractField(normalizedMeta, "STEP_SUMMARY:");
            String sigs = extractField(normalizedMeta, "IMPLEMENTED_SIGNATURES:");
            ExtractedCodeResult extracted = extractGeneratedCodeBlockDetailed(response);
            String code = stripLeakedLineNumberPrefixes(
                    extracted.code(), viewedStart, viewedEnd, totalFileLines, hasNumberedView);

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

                String goalAndGuidanceLower = (task.goal() + " " + (stepUserGuidance == null ? "" : stepUserGuidance))
                        .toLowerCase(Locale.ROOT);
                boolean explicitDeletion = action == DiffAndPatchManager.ActionType.MODIFY
                        && goalAndGuidanceLower.matches(".*\\b(remove|delete|drop|strip|clean up)\\b.*");
                if (code.isBlank() && !explicitDeletion) {
                    String emptyCause = !beforeCommentStrip.isBlank() ? "comments_stripped" : extracted.emptyCause();
                    errorCategory = "EMPTY_CODE_" + emptyCause.toUpperCase(Locale.ROOT);
                    localFeedback = switch (emptyCause) {
                        case "missing_markers" -> String.format(
                                "Formatting Error [missing_markers] (response=%d chars): Output lacked MODIFIED_CODE_START and MODIFIED_CODE_END markers. "
                                        + "Wrap complete C# lines inside MODIFIED_CODE_START/MODIFIED_CODE_END%s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if no edit is needed." : ".");
                        case "comments_stripped" -> String.format(
                                "Formatting Error [comments_stripped] (response=%d chars): Code block contained only new comments, which are stripped automatically. "
                                        + "Output executable C# code%s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded ? ", or output ACTION: NO_CHANGE_NEEDED if no edit is needed." : ".");
                        default -> String.format(
                                "Formatting Error [empty_block] (response=%d chars): MODIFIED_CODE_START/MODIFIED_CODE_END was empty. %s",
                                response == null ? 0 : response.length(),
                                !blockNoChangeNeeded
                                        ? "If no code change is needed, output ACTION: NO_CHANGE_NEEDED; otherwise output the exact C# lines."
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
                        localFeedback = "Repeated Faulty Code Error: You generated the EXACT same patch (action, lines, and code) that just failed step verification. "
                                + "Apply a concrete change based on VERIFIER FEEDBACK.";
                        errorCategory = "REPEATED_FAULTY_PATCH";
                        failedGate = true;
                    } else {
                        System.out.printf("  [Step %d Local Guard] Blamed patch repeated in a cycle; applying and escalating to step verify cycle check.%n",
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
                        System.out.printf("  [Step %d Local Guard] Repeating error cycle (%s); deferring cleanly as NO_CHANGE_NEEDED for step verification.%n",
                                task.stepNumber(), errorCategory);
                        String deferReason = "Deferred to step verification after repeating local guard error (" + errorCategory + "): " + firstLine;
                        return new ExecutedStepRecord(
                                task.stepNumber(), task.file(), task.targetName(),
                                "NO_CHANGE_NEEDED", null, resolvedStart, resolvedEnd, resolvedStart, 0,
                                deferReason, "NONE", "", "", !blamedStepWasRolledBack, false, Collections.emptySet(), "");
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
                    directRefinementMode ? "Refined" : (isFixPass ? "Re-Applied" : "Applied"),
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
                    stalledOnRepeatedPatch,
                    false,
                    Collections.emptySet(),
                    ""
            );
        }

        throw new IllegalStateException("Step " + task.stepNumber() + " (" + task.file() + " :: " + task.targetName()
                + ") failed local validation after " + maxRetries + " attempts. Last error: " + localFeedback);
    }

    public static String buildPatchKey(DiffAndPatchManager.ActionType action, int startLine, int endLine, String code) {
        return (action == null ? "NONE" : action.name()) + "|" + startLine + "-" + endLine + "|" + normalizeCodeForCompare(code);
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
        int pad = budgets.getMaxReadOnlyPaddingLines() == 0
                ? 0
                : Math.max(4, budgets.getMaxReadOnlyPaddingLines());

        Optional<DiffAndPatchManager.LiveLineSpan> detWindow =
                findDeterministicFocusWindow(allFileLines, resolvedStart, resolvedEnd, task);
        if (detWindow.isPresent()) {
            int ws = Math.max(1, detWindow.get().startLine() - pad);
            int we = Math.min(totalLines, detWindow.get().endLine() + pad);
            if ((we - ws + 1) <= budgets.getMaxInspectChunkLines()) {
                System.out.printf("  [Oversized Target Focus] '%s' (%d lines) narrowed deterministically to live lines %d-%d (0 LLM calls).%n",
                        task.targetName(), spanLen, ws, we);
                return "=== LIVE ON-DISK CODE (" + task.file() + " :: " + task.targetName()
                        + ", FULL SPAN " + resolvedStart + "-" + resolvedEnd + ", FOCUSED LINES " + ws + "-" + we + ") ===\n"
                        + readNumberedLinesSlice(csFile, ws, we);
            }
        }

        List<DiffAndPatchManager.LiveLineSpan> chunks = DiffAndPatchManager.splitLineRangeIntoCodeChunks(
                csFile, resolvedStart, resolvedEnd, budgets.getMaxInspectChunkLines());
        System.out.printf("  [Oversized Target Search] '%s' in %s (%d lines > max %d): scanning all %d chunk(s) (no-think) so no middle lines are lost...%n",
                task.targetName(), task.file(), spanLen, budgets.getMaxInspectChunkLines(), chunks.size());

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
            int totalLineBudget = Math.max(budgets.getMaxInspectChunkLines(), budgets.getMaxInspectChunkLines() + pad * 2);
            List<String> omittedRanges = new ArrayList<>();
            boolean budgetExhausted = false;

            for (DiffAndPatchManager.LiveLineSpan sp : merged) {
                int sliceStart = Math.max(resolvedStart, sp.startLine() - pad);
                int fullSliceEnd = Math.min(resolvedEnd, sp.endLine() + pad);
                if (budgetExhausted) {
                    omittedRanges.add(sp.startLine() == sp.endLine()
                            ? String.valueOf(sp.startLine())
                            : sp.startLine() + "-" + sp.endLine());
                    continue;
                }
                int sliceEnd = fullSliceEnd;
                int sliceLen = sliceEnd - sliceStart + 1;
                if (linesEmitted > 0 && linesEmitted + sliceLen > totalLineBudget) {
                    int remaining = totalLineBudget - linesEmitted;
                    if (remaining < 10) {
                        omittedRanges.add(sp.startLine() == sp.endLine()
                                ? String.valueOf(sp.startLine())
                                : sp.startLine() + "-" + sp.endLine());
                        budgetExhausted = true;
                        continue;
                    }
                    sliceEnd = Math.min(sliceEnd, sliceStart + remaining - 1);
                    sliceLen = sliceEnd - sliceStart + 1;
                    if (sliceEnd < fullSliceEnd) {
                        omittedRanges.add((sliceEnd + 1) + "-" + fullSliceEnd);
                    }
                    budgetExhausted = true;
                }
                viewSb.append(String.format("--- Lines %d-%d ---%n%s%n%n",
                        sliceStart, sliceEnd, readNumberedLinesSlice(csFile, sliceStart, sliceEnd)));
                linesEmitted += sliceLen;
                if (linesEmitted >= totalLineBudget) {
                    budgetExhausted = true;
                }
            }
            if (!omittedRanges.isEmpty()) {
                viewSb.append(String.format(
                        "--- Note: Additional matched line range(s) omitted to fit %d-line budget: %s ---%n",
                        totalLineBudget, String.join(", ", omittedRanges)));
            }
            return viewSb.toString().trim();
        }

        String outline = buildDeterministicOutline(csFile, resolvedStart, resolvedEnd);
        String summaryExcerpt = findManifestSummaryExcerpt(workingManifest, task.file(), task.targetName());
        int edgeLines = Math.max(10, Math.min(25, budgets.getMaxInspectChunkLines() / 4));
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
            Utils.addIdentifierCandidate(tokens, dep);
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
                if (Utils.containsWholeIdentifier(line, tok)) {
                    matchedLines.add(ln);
                    break;
                }
            }
        }
        if (matchedLines.isEmpty()) return Optional.empty();

        int minLn = matchedLines.get(0);
        int maxLn = matchedLines.get(matchedLines.size() - 1);
        if ((maxLn - minLn + 1) <= budgets.getMaxInspectChunkLines()) {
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
            goalHeader.append("USER GUIDANCE: ").append(latestUserFeedback).append("\n");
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

            if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt)) {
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
                String raw = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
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
        String cleaned = stripMarkdownLabels(raw).trim();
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
    // REFERENCE CONTEXT, PARSING & PRE-WRITE GUARD HELPERS
    // =========================================================================

    private Set<Integer> filterValidBacktrackTargets(
            Set<Integer> allowedBacktrackSteps,
            Set<Integer> rawTargets) {
        Set<Integer> valid = new LinkedHashSet<>();
        if (allowedBacktrackSteps == null || rawTargets == null) return valid;
        for (int s : rawTargets) {
            if (allowedBacktrackSteps.contains(s)) {
                valid.add(s);
            }
        }
        return valid;
    }

    private static String normalizeCodeForCompare(String code) {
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

    private String stripLeakedLineNumberPrefixes(
            String code,
            int viewStart,
            int viewEnd,
            int totalFileLines,
            boolean hasNumberedView) {
        if (code == null || code.isEmpty() || !hasNumberedView || totalFileLines <= 0) {
            return code == null ? "" : code;
        }

        int minBound = Math.max(1, Math.min(viewStart, totalFileLines));
        int maxBound = Math.min(totalFileLines, Math.max(minBound, viewEnd));

        String[] lines = code.split("\\r?\\n", -1);
        int n = lines.length;

        boolean[] startsInsideMultilineString = computeMultilineStringStartMask(lines);
        boolean[] matchesCandidate = new boolean[n];
        int[] parsedNum = new int[n];
        String[] sepGroup = new String[n];
        String[] remainderGroup = new String[n];

        int nonBlankOutsideString = 0;
        int candidateCount = 0;

        for (int i = 0; i < n; i++) {
            if (startsInsideMultilineString[i]) {
                continue;
            }
            String line = lines[i];
            if (!line.isBlank()) {
                nonBlankOutsideString++;
            }
            Matcher m = LEAKED_LINE_NUM_PATTERN.matcher(line);
            if (m.matches()) {
                try {
                    int num = Integer.parseInt(m.group(1));
                    if (num >= minBound && num <= maxBound) {
                        matchesCandidate[i] = true;
                        parsedNum[i] = num;
                        sepGroup[i] = m.group(2);
                        remainderGroup[i] = m.group(3);
                        candidateCount++;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        if (candidateCount == 0) {
            return code;
        }

        boolean[] shouldStrip = new boolean[n];

        if (nonBlankOutsideString <= 1) {
            for (int i = 0; i < n; i++) {
                if (!matchesCandidate[i]) continue;
                boolean exactSep = " ".equals(sepGroup[i]) || remainderGroup[i].isEmpty();
                if (!exactSep) continue;
                if (looksLikeTernaryOrLabelContinuation(lines, i, remainderGroup[i])) continue;
                shouldStrip[i] = true;
            }
        } else {
            int strictlyIncreasingPairs = 0;
            int contiguousPlusOnePairs = 0;
            int prevNum = -1;
            int prevIdx = -1;
            for (int i = 0; i < n; i++) {
                if (!matchesCandidate[i]) continue;
                if (prevNum != -1) {
                    if (parsedNum[i] > prevNum) {
                        strictlyIncreasingPairs++;
                        if (i == prevIdx + 1 && parsedNum[i] == prevNum + 1) {
                            contiguousPlusOnePairs++;
                        }
                    }
                }
                prevNum = parsedNum[i];
                prevIdx = i;
            }

            boolean blockHasLeakedNumbering = contiguousPlusOnePairs >= 1
                    || (strictlyIncreasingPairs >= 1 && candidateCount * 2 >= nonBlankOutsideString);

            if (!blockHasLeakedNumbering) {
                return code;
            }

            int lastStrippedNum = -1;
            for (int i = 0; i < n; i++) {
                if (!matchesCandidate[i]) continue;
                if (looksLikeTernaryOrLabelContinuation(lines, i, remainderGroup[i])) continue;
                if (lastStrippedNum == -1 || parsedNum[i] > lastStrippedNum) {
                    shouldStrip[i] = true;
                    lastStrippedNum = parsedNum[i];
                }
            }
        }

        StringBuilder sb = new StringBuilder(code.length());
        for (int i = 0; i < n; i++) {
            sb.append(shouldStrip[i] ? remainderGroup[i] : lines[i]);
            if (i < n - 1) sb.append('\n');
        }
        return sb.toString();
    }

    private boolean[] computeMultilineStringStartMask(String[] lines) {
        boolean[] mask = new boolean[lines.length];
        boolean inVerbatim = false;
        int rawQuoteCount = 0;
        boolean inBlockComment = false;

        for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
            mask[lineIdx] = inVerbatim || rawQuoteCount >= 3;
            String line = lines[lineIdx];
            int len = line.length();
            int i = 0;

            while (i < len) {
                if (inBlockComment) {
                    if (line.charAt(i) == '*' && i + 1 < len && line.charAt(i + 1) == '/') {
                        inBlockComment = false;
                        i += 2;
                    } else {
                        i++;
                    }
                    continue;
                }

                if (rawQuoteCount >= 3) {
                    if (line.charAt(i) == '"') {
                        int run = 0;
                        while (i + run < len && line.charAt(i + run) == '"') run++;
                        if (run >= rawQuoteCount) {
                            rawQuoteCount = 0;
                        }
                        i += run;
                    } else {
                        i++;
                    }
                    continue;
                }

                if (inVerbatim) {
                    if (line.charAt(i) == '"') {
                        if (i + 1 < len && line.charAt(i + 1) == '"') {
                            i += 2;
                        } else {
                            inVerbatim = false;
                            i++;
                        }
                    } else {
                        i++;
                    }
                    continue;
                }

                char c = line.charAt(i);
                char next = (i + 1 < len) ? line.charAt(i + 1) : '\0';
                char next2 = (i + 2 < len) ? line.charAt(i + 2) : '\0';

                if (c == '/' && next == '/') {
                    break;
                }
                if (c == '/' && next == '*') {
                    inBlockComment = true;
                    i += 2;
                    continue;
                }
                if (c == '$' || c == '"') {
                    int probe = i;
                    while (probe < len && line.charAt(probe) == '$') probe++;
                    if (probe < len && line.charAt(probe) == '"') {
                        int qRun = 0;
                        while (probe + qRun < len && line.charAt(probe + qRun) == '"') qRun++;
                        if (qRun >= 3) {
                            rawQuoteCount = qRun;
                            i = probe + qRun;
                            continue;
                        }
                    }
                }
                if (c == '@' && next == '"') {
                    inVerbatim = true;
                    i += 2;
                    continue;
                }
                if (((c == '@' && next == '$') || (c == '$' && next == '@')) && next2 == '"') {
                    inVerbatim = true;
                    i += 3;
                    continue;
                }
                if (c == '"' || c == '\'') {
                    char quote = c;
                    i++;
                    while (i < len && line.charAt(i) != quote) {
                        if (line.charAt(i) == '\\' && i + 1 < len) i += 2;
                        else i++;
                    }
                    if (i < len) i++;
                    continue;
                }
                i++;
            }
        }
        return mask;
    }

    private boolean looksLikeTernaryOrLabelContinuation(String[] lines, int lineIdx, String remainder) {
        String prevNonBlank = "";
        for (int j = lineIdx - 1; j >= 0; j--) {
            String t = lines[j].trim();
            if (!t.isEmpty()) {
                prevNonBlank = t;
                break;
            }
        }
        if (prevNonBlank.endsWith("?")) {
            return true;
        }
        if (prevNonBlank.contains("?") && !prevNonBlank.contains(":") && !prevNonBlank.endsWith(";")) {
            return true;
        }
        String remTrim = remainder == null ? "" : remainder.trim();
        return remTrim.startsWith(")") || remTrim.startsWith("]") || remTrim.startsWith(",") || remTrim.startsWith(";");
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
            PlanStage.SharedContract contract,
            PlanStage.PlannedTask task,
            String workingManifest,
            Map<Integer, ExecutedStepRecord> executedByStep) throws IOException {

        StringBuilder sb = new StringBuilder();
        int budget = budgets.getMaxReferenceContextChars();

        StringBuilder earlierSb = new StringBuilder();
        Set<Integer> emitted = new HashSet<>();
        if (contract != null && contract.tasks() != null) {
            for (PlanStage.PlannedTask pt : contract.tasks()) {
                if (pt.stepNumber() == task.stepNumber()) break;
                ExecutedStepRecord rec = executedByStep.get(pt.stepNumber());
                if (rec == null) continue;
                if ("NO_CHANGE_NEEDED".equals(rec.actionLabel()) || "REQUEST_BACKTRACK".equals(rec.actionLabel())) continue;
                emitted.add(rec.stepNumber());
                earlierSb.append(String.format("- Step %d [%s] %s :: %s (Lines %d-%d) | SIGNATURES: %s | %s%n",
                        rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                        rec.startLine(), rec.endLine(), rec.implementedSignatures(), rec.summaryBullet()));
            }
        }
        for (ExecutedStepRecord rec : executedByStep.values()) {
            if (rec.stepNumber() == task.stepNumber() || emitted.contains(rec.stepNumber())) continue;
            if ("NO_CHANGE_NEEDED".equals(rec.actionLabel()) || "REQUEST_BACKTRACK".equals(rec.actionLabel())) continue;
            earlierSb.append(String.format("- Step %d [%s] %s :: %s (Lines %d-%d) | SIGNATURES: %s | %s%n",
                    rec.stepNumber(), rec.actionLabel(), rec.file(), rec.targetName(),
                    rec.startLine(), rec.endLine(), rec.implementedSignatures(), rec.summaryBullet()));
        }
        if (!earlierSb.isEmpty()) {
            String block = "Currently Applied Earlier Steps on Disk (live signatures):\n" + earlierSb + "\n";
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
                    if ((e - s + 1) <= budgets.getMaxDepSnippetLines()) {
                        entryText = String.format("[%s :: %s (Lines %d-%d)]\n%s\n",
                                depFile, depSymbol, s, e, readNumberedLinesSlice(depPath, s, e));
                    } else {
                        String excerpt = findManifestSummaryExcerpt(workingManifest, depFile, depSymbol);
                        int headLen = Math.max(6, Math.min(12, budgets.getMaxDepSnippetLines() / 2));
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
        Utils.ManifestEntry entry = Utils.findManifestEntryInFile(manifest, fileName, targetName);
        if (entry == null) {
            return Optional.empty();
        }
        return Optional.of(new DiffAndPatchManager.LiveLineSpan(entry.startLine(), entry.endLine()));
    }

    private String findManifestSummaryExcerpt(String manifest, String fileName, String targetName) {
        Utils.ManifestEntry entry = Utils.findManifestEntryInFile(manifest, fileName, targetName);
        if (entry == null) {
            return "";
        }
        if (!entry.summary().isEmpty() && !entry.extraInfo().isEmpty()) {
            return entry.summary() + " [Extra: " + entry.extraInfo() + "]";
        }
        return !entry.summary().isEmpty() ? entry.summary() : entry.extraInfo();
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
        int cap = Math.max(10, budgets.getMaxLandmarksPerChunk());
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