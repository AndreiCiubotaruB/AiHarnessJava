import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlanStage extends AbstractWorkflowStage<PlanStage.Input, PlanStage.PlanResult> {

    public record Input(PromptLedger ledger, String relevantItemsManifest) {}
    public record PlanResult(List<DiffAndPatchManager.PlanStep> steps, String generalPlan, String rawTargetsBlock) {}
    private record InspectedSpan(String file, int start, int end) {}
    private record LineRange(int start, int end) {}

    private int activeMaxInspectChunkLines;
    private boolean forceFilePartitionedPlanning = false;

    public PlanStage(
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
    }

    @Override
    public int getStageNumber() {
        return 3;
    }

    @Override
    public String getStageName() {
        return "Plan Stage";
    }

    @Override
    protected PlanResult runStageLogic(Input input) throws IOException {
        PromptLedger ledger = input.ledger();
        String relevantItemsManifest = input.relevantItemsManifest();
        String contextLatestPlan = "";

        while (true) {
            System.out.println("\n--- STAGE 3: PLAN ---");

            String response = executePlanWithContextRecovery(
                    ledger,
                    relevantItemsManifest,
                    contextLatestPlan,
                    "",
                    forceFilePartitionedPlanning ? 1 : 0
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

    @Override
    protected PlanResult handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.activeMaxInspectChunkLines = Math.max(1, limits.getMaxInspectChunkLines() >> splitDepth);
        this.forceFilePartitionedPlanning = true;
        System.out.printf("  [Stage 3 Split Recovery] Enabling file-partitioned planning and max %d-line inspection chunks.%n",
                activeMaxInspectChunkLines);
        return runStageLogic(input);
    }

    private String executePlanWithContextRecovery(
            PromptLedger ledger,
            String relevantItemsManifest,
            String contextLatestPlan,
            String inheritedExactNames,
            int splitDepth) throws IOException {

        if (splitDepth == 0) {
            try {
                return executeSinglePlanLoop(ledger, relevantItemsManifest, contextLatestPlan, inheritedExactNames);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                System.out.println("  [Stage 3 Split Recovery] Plan context exceeded limit. Partitioning relevant items without losing context...");
                return executePartitionedPlan(ledger, relevantItemsManifest, contextLatestPlan, inheritedExactNames, 1);
            }
        }
        return executePartitionedPlan(ledger, relevantItemsManifest, contextLatestPlan, inheritedExactNames, splitDepth);
    }

    private String executePartitionedPlan(
            PromptLedger ledger,
            String relevantItemsManifest,
            String contextLatestPlan,
            String inheritedExactNames,
            int depth) throws IOException {

        if (depth > limits.getMaxContextSplitDepth()) {
            throw new LlamaClient.ContextLimitExceededException(
                    "Stage 3 exceeded max context split depth (" + limits.getMaxContextSplitDepth() + ").");
        }

        List<String> partitions = partitionManifestByFileOrHalf(relevantItemsManifest);
        if (partitions.size() < 2) {
            if (contextLatestPlan != null && !contextLatestPlan.isBlank()) {
                return executeSinglePlanLoop(ledger, relevantItemsManifest, "", inheritedExactNames);
            }
            throw new LlamaClient.ContextLimitExceededException("Stage 3 relevant items cannot be partitioned further.");
        }

        System.out.printf("  [Stage 3 Split Recovery] Planning across %d context partitions (depth %d)...%n",
                partitions.size(), depth);

        Set<String> combinedExactNames = new LinkedHashSet<>();
        if (inheritedExactNames != null && !inheritedExactNames.isBlank()) {
            for (String n : inheritedExactNames.split(",")) {
                if (!n.trim().isEmpty()) combinedExactNames.add(n.trim());
            }
        }
        StringBuilder combinedSummaries = new StringBuilder();
        StringBuilder combinedTargets = new StringBuilder();

        for (int p = 0; p < partitions.size(); p++) {
            System.out.printf("  [Stage 3 Split Recovery] Generating sub-plan for partition %d/%d...%n",
                    p + 1, partitions.size());
            String contractSoFar = String.join(", ", combinedExactNames);
            String subResponse;
            try {
                subResponse = executeSinglePlanLoop(ledger, partitions.get(p), contextLatestPlan, contractSoFar);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                subResponse = executePartitionedPlan(ledger, partitions.get(p), contextLatestPlan, contractSoFar, depth + 1);
            }

            String subGeneral = extractBetween(subResponse, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
            if (subGeneral.equals(subResponse.trim())) {
                subGeneral = extractBlockAfter(subResponse, "GENERAL_PLAN:");
            }
            String subExactNames = extractField(subGeneral, "EXACT_NAMES:");
            if (!subExactNames.isBlank()) {
                for (String n : subExactNames.split(",")) {
                    if (!n.trim().isEmpty()) combinedExactNames.add(n.trim());
                }
            }
            String subSummary = extractBlockAfter(subGeneral, "SUMMARY:");
            if (!subSummary.isBlank()) {
                combinedSummaries.append(subSummary.trim()).append("\n");
            } else if (!subGeneral.isBlank()) {
                combinedSummaries.append(subGeneral.trim()).append("\n");
            }

            String subTargets = extractBlockAfter(subResponse, "TARGETS_TO_MODIFY:");
            if (!subTargets.isBlank()) {
                combinedTargets.append(subTargets.trim()).append("\n");
            }
        }

        return "THOUGHT: Merged file-partitioned sub-plans.\n"
                + "STAGE_ACTION: FINAL_OUTPUT\n"
                + "GENERAL_PLAN:\n"
                + "EXACT_NAMES: " + String.join(", ", combinedExactNames) + "\n"
                + "SUMMARY: " + combinedSummaries.toString().trim() + "\n"
                + "TARGETS_TO_MODIFY:\n"
                + combinedTargets.toString().trim();
    }

    private List<String> partitionManifestByFileOrHalf(String manifest) {
        if (manifest == null || manifest.isBlank()) return List.of();
        Map<String, List<String>> byFile = new LinkedHashMap<>();
        List<String> sharedLines = new ArrayList<>();
        Pattern filePat = Pattern.compile("FILE:\\s*([^|]+)");

        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = filePat.matcher(trimmed);
            if (m.find()) {
                String file = m.group(1).trim();
                byFile.computeIfAbsent(file, k -> new ArrayList<>()).add(trimmed);
            } else {
                sharedLines.add(trimmed);
            }
        }

        if (byFile.size() >= 2) {
            List<String> files = new ArrayList<>(byFile.keySet());
            int mid = files.size() / 2;
            StringBuilder left = new StringBuilder();
            StringBuilder right = new StringBuilder();
            for (String s : sharedLines) {
                left.append(s).append("\n");
                right.append(s).append("\n");
            }
            for (int i = 0; i < files.size(); i++) {
                StringBuilder target = (i < mid) ? left : right;
                for (String l : byFile.get(files.get(i))) target.append(l).append("\n");
            }
            return List.of(left.toString().trim(), right.toString().trim());
        }

        return splitTextInHalfLossless(manifest);
    }

    private String executeSinglePlanLoop(
            PromptLedger ledger,
            String relevantItemsManifest,
            String contextLatestPlan,
            String inheritedExactNames) throws IOException {

        String approvedUnderstanding = ledger.getApprovedUnderstanding();
        String planGuidance = ledger.getLatestPlanGuidance();
        String basePlanContext = ledger.buildPlanContext(relevantItemsManifest, contextLatestPlan, planGuidance);
        if (inheritedExactNames != null && !inheritedExactNames.isBlank()) {
            basePlanContext += "\n\n=== ALREADY DEFINED EXACT_NAMES FROM OTHER FILES (MUST MATCH EXACTLY) ===\n"
                    + inheritedExactNames;
        }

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

        int inspectionCount = 0;
        int validationRetries = 0;

        while (true) {
            if (inspectionCount >= limits.getMaxPlanInspections()) {
                int extra = interaction.awaitLimitIncreaseGate("Plan Inspections", limits.getMaxPlanInspections());
                if (extra > 0) {
                    limits.setMaxPlanInspections(limits.getMaxPlanInspections() + extra);
                    persistLimitsQuietly();
                } else {
                    break;
                }
            }
            inspectionCount++;

            String notesBlock = formatOrSummarizeInspectionNotes(inspectionNotes, false);
            StringBuilder currentContext = new StringBuilder(basePlanContext);
            if (!notesBlock.isBlank()) {
                currentContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
            }

            String response;
            try {
                response = thinkLoop.executeLoop(planSysPrompt, currentContext.toString(), limits.getMaxThinkSteps());
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (!inspectionNotes.isEmpty()) {
                    String condensed = formatOrSummarizeInspectionNotes(inspectionNotes, true);
                    String retryCtx = basePlanContext + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + condensed;
                    response = thinkLoop.executeLoop(planSysPrompt, retryCtx, limits.getMaxThinkSteps());
                } else {
                    throw cle;
                }
            }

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
                        approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, start, end, reason);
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
                        approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, start, end, reason);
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
                        approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, reason);
                inspectionNotes.add("=== SUMMARY FINDING (" + fileName + ") ===\n" + finding);
                continue;
            }

            String rawTargets = extractBlockAfter(response, "TARGETS_TO_MODIFY:");
            List<DiffAndPatchManager.PlanStep> parsedSteps = parseTargetManifest(rawTargets);
            String structuralError = validatePlanStepsAgainstFiles(parsedSteps, relevantItemsManifest, inspectedSpans);

            if (!structuralError.isBlank()) {
                if (validationRetries >= limits.getMaxPlanValidationRetries()) {
                    int extra = interaction.awaitLimitIncreaseGate("Plan Validation Retries", limits.getMaxPlanValidationRetries());
                    if (extra > 0) {
                        limits.setMaxPlanValidationRetries(limits.getMaxPlanValidationRetries() + extra);
                        persistLimitsQuietly();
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
                    if (validationRetries >= limits.getMaxPlanValidationRetries()) {
                        int extra = interaction.awaitLimitIncreaseGate("Plan Guidance Validation Retries", limits.getMaxPlanValidationRetries());
                        if (extra > 0) {
                            limits.setMaxPlanValidationRetries(limits.getMaxPlanValidationRetries() + extra);
                            persistLimitsQuietly();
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
        String notesBlock = formatOrSummarizeInspectionNotes(inspectionNotes, false);
        if (!notesBlock.isBlank()) {
            forcedContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
        }
        forcedContext.append("\n\n[SYSTEM: Do NOT request further inspections. Output STAGE_ACTION: FINAL_OUTPUT with GENERAL_PLAN and TARGETS_TO_MODIFY now.]");
        return thinkLoop.executeLoop(planSysPrompt, forcedContext.toString(), 1);
    }

    private String formatOrSummarizeInspectionNotes(List<String> inspectionNotes, boolean force) {
        if (inspectionNotes.isEmpty()) return "";
        String combined = String.join("\n\n", inspectionNotes);
        int maxNotesChars = limits.getMaxInspectionNotesChars();
        if (!force && combined.length() <= maxNotesChars) {
            return combined;
        }
        System.out.println("  [Plan Inspector] Condensing accumulated inspection notes to respect max limit ("
                + maxNotesChars + " chars)...");
        String condensed = llamaClient.summarizeInternalContext("EXTRACTED INSPECTION NOTES", combined);
        inspectionNotes.clear();
        inspectionNotes.add(condensed);
        return condensed;
    }

    /**
     * Splits [startLine..endLine] into chunks <= maxLines.
     * Uses both CsStructuralParser spans and a fast bracket check so that if a slice limit
     * lands inside a function, the entire function is removed from the current chunk and
     * placed intact in the next chunk.
     */
    private List<LineRange> buildFunctionBoundaryChunks(Path filePath, int startLine, int endLine, int maxLines) throws IOException {
        if (endLine - startLine + 1 <= maxLines) {
            return List.of(new LineRange(startLine, endLine));
        }

        List<String> allLines = Files.readAllLines(filePath);
        List<LineRange> functionSpans = collectFunctionSpans(filePath);
        List<LineRange> chunks = new ArrayList<>();
        int cursor = startLine;

        while (cursor <= endLine) {
            int rawEnd = Math.min(endLine, cursor + maxLines - 1);
            if (rawEnd >= endLine) {
                chunks.add(new LineRange(cursor, endLine));
                break;
            }

            int chosenEnd = rawEnd;

            for (LineRange fn : functionSpans) {
                if (fn.start() > cursor && fn.start() <= rawEnd && fn.end() > rawEnd) {
                    chosenEnd = fn.start() - 1;
                    break;
                }
            }

            if (chosenEnd == rawEnd) {
                int bracketCut0 = findCodeCutBeforeFunction(allLines, cursor - 1, rawEnd - 1);
                if (bracketCut0 >= cursor - 1) {
                    chosenEnd = bracketCut0 + 1;
                } else {
                    chosenEnd = findCleanIntraFunctionCut(allLines, cursor, rawEnd);
                }
            }

            if (chosenEnd < cursor) {
                chosenEnd = rawEnd;
            }
            chunks.add(new LineRange(cursor, chosenEnd));
            cursor = chosenEnd + 1;
        }
        return chunks;
    }

    private List<LineRange> collectFunctionSpans(Path filePath) {
        List<LineRange> spans = new ArrayList<>();
        try {
            CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(filePath);
            for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                collectClassFunctionsRecursive(cls, spans);
            }
            spans.sort(Comparator.comparingInt(LineRange::start));
        } catch (Exception ignored) {
        }
        return spans;
    }

    private void collectClassFunctionsRecursive(CsStructuralParser.ParsedClass cls, List<LineRange> out) {
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            out.add(new LineRange(fn.startLine(), fn.endLine()));
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            collectClassFunctionsRecursive(nested, out);
        }
    }

    private int findCleanIntraFunctionCut(List<String> allLines, int startLine, int maxEndLine) {
        int searchStart = Math.max(startLine, maxEndLine - Math.max(5, (maxEndLine - startLine) / 4));
        int bestLine = maxEndLine;
        for (int lineNum = maxEndLine; lineNum >= searchStart; lineNum--) {
            String trimmed = allLines.get(lineNum - 1).trim();
            if (trimmed.isEmpty() || trimmed.equals("}") || trimmed.startsWith("#region") || trimmed.startsWith("#endregion")) {
                bestLine = lineNum;
                break;
            }
        }
        return bestLine;
    }

    /**
     * Checks whether the requested line span covers an entire class larger than maxInspectChunkLines;
     * if so, returns the class's .summary block instead of dumping raw class code.
     */
    private String tryResolveWholeClassSummary(String fileName, int startLine, int endLine, int maxLines) {
        if ((endLine - startLine + 1) <= maxLines) {
            return null;
        }
        String baseName = fileName.replaceAll("(?i)\\.(cs|summary)$", "");
        Path summaryPath = workspaceDir.resolve("SummarizedCS").resolve(baseName + ".summary");
        if (!Files.exists(summaryPath)) {
            return null;
        }
        try {
            SummarizerEngine.ParsedSummaryFile parsed = SummarizerEngine.parseSummaryFile(summaryPath);
            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                if (startLine <= cls.startLine() + 2 && endLine >= cls.endLine() - 2) {
                    System.out.printf("  [Plan Inspector] Requested span covers entire class %s (%d lines > max %d). Passing class summary instead of raw class code.%n",
                            cls.name(), endLine - startLine + 1, maxLines);
                    return "[CLASS SUMMARY PROVIDED INSTEAD OF RAW CLASS CODE — inspect specific member line ranges if needed]\n"
                            + cls.fullClassText();
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    /**
     * Extractive structural landmark scan (No-Think mode).
     */
    private String inspectRangeOutlineInChunks(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String fileName,
            int startLine,
            int endLine,
            String inspectReason) throws IOException {

        Path filePath = workspaceDir.resolve(fileName);
        if (!Files.exists(filePath)) return "File not found: " + fileName;

        List<String> allLines = Files.readAllLines(filePath);
        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));

        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, fileName);
        String brief = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, fileName, boundedStart, boundedEnd, inspectReason);

        String sysPrompt = """
            Extract ONLY structural milestones and exact anchor line numbers from this numbered code chunk so a planner knows where to insert or edit without reading the whole function.
            Include:
            - Opening/closing braces of methods or blocks with exact line numbers
            - #region / #endregion markers and major section comments with exact line numbers
            - Key lifecycle calls (such as SuspendLayout, ResumeLayout, Controls.Add, event subscriptions) with exact line numbers
            Output NONE if this chunk contains no relevant landmarks or anchors. Do not output thinking steps.
            Output strictly in this format:
            LANDMARKS:
            <bullet points with exact line numbers, or NONE>
            """;

        int maxLines = activeMaxInspectChunkLines;
        int splitAttempts = 0;

        while (true) {
            List<LineRange> chunks = buildFunctionBoundaryChunks(filePath, boundedStart, boundedEnd, maxLines);
            StringBuilder combinedLandmarks = new StringBuilder();
            boolean overflowed = false;

            for (LineRange range : chunks) {
                System.out.printf("  [Plan Inspector] Mapping outline of %s:%d-%d...%n", fileName, range.start(), range.end());
                String numberedChunk = readNumberedLinesSlice(filePath, range.start(), range.end());
                String userPrompt = "=== INSPECTION BRIEF ===\n" + brief
                        + "\n\n=== NUMBERED CHUNK (" + fileName + " LINES " + range.start() + "-" + range.end() + ") ===\n"
                        + numberedChunk;

                try {
                    String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
                    String landmarks = extractBlockAfter(response, "LANDMARKS:");
                    if (!landmarks.isBlank() && !landmarks.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                        combinedLandmarks.append(landmarks.trim()).append("\n");
                    }
                } catch (LlamaClient.ContextLimitExceededException cle) {
                    if (maxLines <= 1 || splitAttempts >= limits.getMaxContextSplitDepth()) throw cle;
                    maxLines = Math.max(1, maxLines / 2);
                    activeMaxInspectChunkLines = Math.min(activeMaxInspectChunkLines, maxLines);
                    splitAttempts++;
                    System.out.printf("  [Plan Inspector] Context limit hit; shrinking max outline chunk to %d lines.%n", maxLines);
                    overflowed = true;
                    break;
                }
            }

            if (!overflowed) {
                return combinedLandmarks.isEmpty()
                        ? "No structural landmarks found in lines " + boundedStart + "-" + boundedEnd + "."
                        : combinedLandmarks.toString().trim();
            }
        }
    }

    /**
     * Snippet inspection (Thinking enabled).
     * Uses deterministic snippet context, function-boundary chunking, class-summary substitution
     * for oversized whole classes, and automatic cross-file summary-first fallback if insufficient info is found.
     */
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
            return inspectOtherWorkspaceSummariesFallback(
                    approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, inspectReason);
        }
        List<String> allLines = Files.readAllLines(filePath);
        if (allLines.isEmpty()) {
            return inspectOtherWorkspaceSummariesFallback(
                    approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, inspectReason);
        }

        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));

        String wholeClassSummary = tryResolveWholeClassSummary(fileName, boundedStart, boundedEnd, activeMaxInspectChunkLines);
        if (wholeClassSummary != null) {
            return wholeClassSummary;
        }

        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, fileName);
        String snippetContext = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, fileName, boundedStart, boundedEnd, inspectReason);

        String sysPrompt = """
            Extract ONLY the concrete facts needed for planning from the single C# code snippet below.
            Include exact line numbers for modification ranges or insertion anchors, exact symbol names, and control-flow constraints.
            - If the snippet does NOT contain the answer to PLANNER QUESTION / SNIPPET-SPECIFIC CONTEXT, output INSUFFICIENT_INFO: YES and FINDINGS: NONE.
            - Otherwise output INSUFFICIENT_INFO: NO and list concise bullet points with exact line numbers and symbol names under FINDINGS.
            Output strictly in this format:
            INSUFFICIENT_INFO: <YES | NO>
            FINDINGS:
            <concise bullet points with exact line numbers and symbol names, or NONE>
            """;

        int maxLines = activeMaxInspectChunkLines;
        int splitAttempts = 0;

        while (true) {
            List<LineRange> chunks = buildFunctionBoundaryChunks(filePath, boundedStart, boundedEnd, maxLines);
            StringBuilder combinedFindings = new StringBuilder();
            boolean overflowed = false;

            for (LineRange range : chunks) {
                System.out.printf("  [Plan Inspector] Opening snippet %s:%d-%d...%n", fileName, range.start(), range.end());
                String numberedSlice = readNumberedLinesSlice(filePath, range.start(), range.end());
                String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + snippetContext
                        + "\n\n=== CODE SNIPPET (" + fileName + " LINES " + range.start() + "-" + range.end() + ") ===\n"
                        + numberedSlice;

                try {
                    String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
                    String findings = extractBlockAfter(response, "FINDINGS:");
                    String resolved = findings.isBlank() ? response.trim() : findings.trim();
                    if (!resolved.isBlank() && !resolved.toUpperCase(Locale.ROOT).startsWith("NONE")) {
                        combinedFindings.append(resolved).append("\n");
                    }
                } catch (LlamaClient.ContextLimitExceededException cle) {
                    if (maxLines <= 1 || splitAttempts >= limits.getMaxContextSplitDepth()) throw cle;
                    maxLines = Math.max(1, maxLines / 2);
                    activeMaxInspectChunkLines = Math.min(activeMaxInspectChunkLines, maxLines);
                    splitAttempts++;
                    System.out.printf("  [Plan Inspector] Context limit hit; shrinking max snippet chunk to %d lines.%n", maxLines);
                    overflowed = true;
                    break;
                }
            }

            if (!overflowed) {
                if (!combinedFindings.isEmpty()) {
                    return combinedFindings.toString().trim();
                }
                // Insufficient information found in this snippet -> check other workspace summaries (summary first, then matching sections)
                System.out.printf("  [Plan Inspector] Insufficient info in %s:%d-%d. Checking other workspace summaries...%n",
                        fileName, boundedStart, boundedEnd);
                String fallback = inspectOtherWorkspaceSummariesFallback(
                        approvedUnderstanding, relevantItemsManifest, planGuidance, fileName, inspectReason);
                return "No relevant details found in " + fileName + " lines " + boundedStart + "-" + boundedEnd + ".\n" + fallback;
            }
        }
    }

    /**
     * Single-summary inspection (Thinking enabled).
     * Skips chunking when the whole summary fits within maxSummaryChunkChars, and falls back
     * to checking other workspace summaries if insufficient info is found.
     */
    private String inspectSingleSummary(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String fileName,
            String inspectReason) throws IOException {

        String baseName = fileName.replaceAll("(?i)\\.(cs|summary)$", "");
        String canonicalCs = baseName + ".cs";
        Path summaryPath = workspaceDir.resolve("SummarizedCS").resolve(baseName + ".summary");
        if (!Files.exists(summaryPath)) {
            String fallback = inspectOtherWorkspaceSummariesFallback(
                    approvedUnderstanding, relevantItemsManifest, planGuidance, canonicalCs, inspectReason);
            return "Summary file not found for " + fileName + " (may be external/plugin).\n" + fallback;
        }

        System.out.printf("  [Plan Inspector] Inspecting summary %s...%n", summaryPath.getFileName());
        String fileManifestSubset = extractRelevantItemsForFile(relevantItemsManifest, canonicalCs);
        String snippetContext = buildSnippetSpecificContext(
                approvedUnderstanding, fileManifestSubset, planGuidance, canonicalCs, 1, 1, inspectReason);

        String sysPrompt = """
            Extract ONLY the concrete facts from this summary that answer the SNIPPET-SPECIFIC CONTEXT.
            Output NONE if this summary has no relevant details.
            Output strictly in this format:
            FINDINGS:
            <concise facts with exact line ranges, or NONE>
            """;

        int chunkBudget = limits.getMaxSummaryChunkChars();
        int splitAttempts = 0;
        while (true) {
            try {
                List<String> chunks = SummarizerEngine.chunkSummaryFile(summaryPath, chunkBudget);
                StringBuilder combinedFindings = new StringBuilder();
                for (int i = 0; i < chunks.size(); i++) {
                    String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + snippetContext
                            + "\n\n=== SUMMARY CHUNK " + (i + 1) + "/" + chunks.size() + " ===\n" + chunks.get(i);
                    String response = llamaClient.chatCompletion(sysPrompt, userPrompt);
                    String findings = extractBlockAfter(response, "FINDINGS:");
                    if (!findings.isBlank() && !findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                        combinedFindings.append(findings.trim()).append("\n");
                    }
                }
                if (!combinedFindings.isEmpty()) {
                    return combinedFindings.toString().trim();
                }
                System.out.printf("  [Plan Inspector] Insufficient info in %s. Checking other workspace summaries...%n",
                        summaryPath.getFileName());
                String fallback = inspectOtherWorkspaceSummariesFallback(
                        approvedUnderstanding, relevantItemsManifest, planGuidance, canonicalCs, inspectReason);
                return "No relevant entries found in " + summaryPath.getFileName() + ".\n" + fallback;
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (chunkBudget <= 1 || splitAttempts >= limits.getMaxContextSplitDepth()) throw cle;
                chunkBudget = Math.max(1, chunkBudget / 2);
                splitAttempts++;
                System.out.printf("  [Plan Inspector] Context limit hit; shrinking max summary chunk to %d chars.%n", chunkBudget);
            }
        }
    }

    /**
     * Cross-file summary-first fallback when inspecting a target does not yield enough info:
     * 1. Checks each other .summary file's class/enum SUMMARY overview first (or whole summary if it fits in budget).
     * 2. Only inspects the detailed member sections of classes flagged as relevant.
     */
    private String inspectOtherWorkspaceSummariesFallback(
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String excludeFileName,
            String inspectReason) throws IOException {

        Path summaryDir = workspaceDir.resolve("SummarizedCS");
        if (!Files.exists(summaryDir)) {
            return "No SummarizedCS directory available for cross-file lookup.";
        }

        List<Path> otherSummaries;
        try (var stream = Files.list(summaryDir)) {
            otherSummaries = stream
                    .filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".summary"))
                    .sorted()
                    .toList();
        }

        String excludeStem = excludeFileName.replaceAll("(?i)\\.(cs|summary)$", "").toLowerCase(Locale.ROOT);
        StringBuilder crossFileFindings = new StringBuilder();
        int chunkBudget = limits.getMaxSummaryChunkChars();

        String overviewSysPrompt = """
            Check whether any class or enum in this file's summary overview can answer the PLANNER QUESTION.
            Output NONE if nothing in this file is relevant; otherwise list the exact matching class names under RELEVANT_CLASSES.
            Output strictly in this format:
            RELEVANT_CLASSES: <comma-separated class names, ALL, or NONE>
            """;

        String detailSysPrompt = """
            Extract ONLY the concrete facts, symbol names, and line ranges from this summary section that answer the SNIPPET-SPECIFIC CONTEXT.
            Output NONE if nothing here answers the question.
            Output strictly in this format:
            FINDINGS:
            <concise facts with file name and exact line ranges, or NONE>
            """;

        for (Path sumPath : otherSummaries) {
            String stem = sumPath.getFileName().toString().replaceAll("(?i)\\.summary$", "").toLowerCase(Locale.ROOT);
            if (stem.equals(excludeStem)) continue;

            SummarizerEngine.ParsedSummaryFile parsed = SummarizerEngine.parseSummaryFile(sumPath);
            String fullText = Files.readString(sumPath).trim();
            String brief = buildSnippetSpecificContext(
                    approvedUnderstanding,
                    extractRelevantItemsForFile(relevantItemsManifest, parsed.sourceFileName()),
                    planGuidance,
                    parsed.sourceFileName(),
                    1,
                    1,
                    inspectReason);

            // Fast-path: if the whole .summary fits within maxSummaryChunkChars, check it in one call
            if (fullText.length() <= chunkBudget) {
                String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + brief
                        + "\n\n=== FULL SUMMARY (" + sumPath.getFileName() + ") ===\n" + fullText;
                String resp = llamaClient.chatCompletion(detailSysPrompt, userPrompt);
                String findings = extractBlockAfter(resp, "FINDINGS:");
                if (!findings.isBlank() && !findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                    crossFileFindings.append("[").append(parsed.sourceFileName()).append("]\n")
                                     .append(findings.trim()).append("\n");
                }
                continue;
            }

            // Step 1: Check class/enum SUMMARY overview first
            StringBuilder overview = new StringBuilder(parsed.fileHeader()).append("\n\n");
            for (String eb : parsed.topEnumBlocks()) {
                overview.append(eb).append("\n\n");
            }
            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                overview.append(cls.headerAndSummary()).append("\n\n");
            }

            String ovResp = llamaClient.chatCompletion(
                    overviewSysPrompt,
                    "=== SNIPPET-SPECIFIC CONTEXT ===\n" + brief + "\n\n=== SUMMARY OVERVIEW ===\n" + overview.toString().trim());
            String relField = extractField(ovResp, "RELEVANT_CLASSES:");
            if (relField.isBlank() || relField.equalsIgnoreCase("NONE")) {
                continue;
            }

            boolean checkAll = relField.equalsIgnoreCase("ALL");
            Set<String> targetClasses = new HashSet<>();
            for (String part : relField.split(",")) {
                if (!part.trim().isEmpty()) targetClasses.add(part.trim().toLowerCase(Locale.ROOT));
            }

            // Step 2: Batch only the non-summary member sections of all matching classes into chunks
            List<SummarizerEngine.ParsedSummaryClass> matchingClasses = new ArrayList<>();
            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                if (checkAll || targetClasses.contains(cls.name().toLowerCase(Locale.ROOT))) {
                    matchingClasses.add(cls);
                }
            }

            List<String> memberChunks = SummarizerEngine.chunkFlaggedClassesMembersOnly(
                    parsed.fileHeader(), matchingClasses, chunkBudget);
            for (String mc : memberChunks) {
                String dResp = llamaClient.chatCompletion(
                        detailSysPrompt,
                        "=== SNIPPET-SPECIFIC CONTEXT ===\n" + brief + "\n\n=== FLAGGED MEMBER SECTIONS ===\n" + mc);
                String findings = extractBlockAfter(dResp, "FINDINGS:");
                if (!findings.isBlank() && !findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                    crossFileFindings.append("[").append(parsed.sourceFileName()).append("]\n")
                                     .append(findings.trim()).append("\n");
                }
            }
        }

        return crossFileFindings.isEmpty()
                ? "Cross-file summary check found no additional relevant entries."
                : "Cross-file summary findings:\n" + crossFileFindings.toString().trim();
    }

    /**
     * Deterministic snippet-specific context builder (zero LLM calls).
     */
    private String buildSnippetSpecificContext(
            String approvedUnderstanding,
            String fileManifestSubset,
            String planGuidance,
            String fileName,
            int startLine,
            int endLine,
            String inspectReason) {

        StringBuilder sb = new StringBuilder();
        sb.append("TARGET: ").append(fileName).append(" (Lines ").append(startLine).append("-").append(endLine).append(")\n");
        if (inspectReason != null && !inspectReason.isBlank()) {
            sb.append("PLANNER QUESTION: ").append(inspectReason.trim()).append("\n");
        }
        sb.append("APPROVED UNDERSTANDING:\n").append(approvedUnderstanding.trim()).append("\n");
        if (planGuidance != null && !planGuidance.isBlank()) {
            sb.append("USER PLAN GUIDANCE (HIGHEST PRIORITY):\n").append(planGuidance.trim()).append("\n");
        }
        if (fileManifestSubset != null && !fileManifestSubset.isBlank() && !fileManifestSubset.equals("(None listed)")) {
            sb.append("RELEVANT SUMMARY ITEMS FOR THIS FILE:\n").append(fileManifestSubset.trim()).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * Guidance compliance check (Thinking enabled so multi-constraint rules are verified accurately).
     */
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

    private String extractRelevantItemsForFile(String manifest, String fileName) {
        if (manifest == null || manifest.isBlank()) return "(None listed)";
        Set<String> uniqueLines = new LinkedHashSet<>();
        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.contains(fileName)) {
                uniqueLines.add(trimmed);
            }
        }
        return uniqueLines.isEmpty() ? "(None listed)" : String.join("\n", uniqueLines);
    }

    public static List<DiffAndPatchManager.PlanStep> parseTargetManifest(String rawTargets) {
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
                if (isSummaryPath(file)) {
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

    private static int actionSortOrder(DiffAndPatchManager.ActionType type) {
        return switch (type) {
            case INSERT_BEFORE -> 0;
            case MODIFY -> 1;
            case INSERT_AFTER -> 2;
            case CREATE_FILE -> 3;
        };
    }
}