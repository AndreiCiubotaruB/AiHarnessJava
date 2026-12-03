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
    private record RelevantItem(String file, String type, String name, int startLine, int endLine, String summaryExcerpt, String rawLine) {}
    private record FilePlanPart(String label, String file, String exactNames, String summary, String rawSteps) {}
    private record PreparedItemContext(RelevantItem item, String contextBlock, boolean usedSummaryFallback) {}

    private static final int MAX_OUTLINE_LANDMARKS = 90;

    private static final int DIRECT_SNIPPET_MAX_LINES = 60;
    private static final int DIRECT_UNDERSTANDING_MAX_CHARS = 2200;

    private static final Pattern INSPECT_OUTLINE_PATTERN = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_OUTLINE\\s+([^:\\s]+):(\\d+)-(\\d+)");
    private static final Pattern INSPECT_LINES_PATTERN = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_LINES\\s+([^:\\s]+):(\\d+)-(\\d+)");
    private static final Pattern INSPECT_SUMMARY_PATTERN = Pattern.compile("(?m)^(?:STAGE_ACTION:\\s*)?INSPECT_SUMMARY\\s+([^\\s]+)");
    private static final Pattern RELEVANT_ITEM_PATTERN = Pattern.compile(
            "FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*LINES:\\s*(\\d+)(?:-(\\d+))?(?:\\s*\\|\\s*SUMMARY_EXCERPT:\\s*(.+))?",
            Pattern.CASE_INSENSITIVE
    );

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

            String response;
            if (contextLatestPlan.isBlank() && ledger.getLatestPlanGuidance().isBlank()) {
                response = executePerFileAndCumulatePlan(ledger, relevantItemsManifest);
            } else {
                response = executePlanWithContextRecovery(
                        ledger,
                        relevantItemsManifest,
                        contextLatestPlan,
                        "",
                        forceFilePartitionedPlanning ? 1 : 0
                );
            }

            String generalPlan = extractBetween(response, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
            String rawTargetsBlock = extractBlockAfter(response, "TARGETS_TO_MODIFY:");
            if (generalPlan.equals(response.trim())) {
                generalPlan = extractBlockAfter(response, "GENERAL_PLAN:");
            }

            List<DiffAndPatchManager.PlanStep> steps = parseTargetManifest(rawTargetsBlock);
            String renderedPlan = "GENERAL_PLAN:\n" + generalPlan + "\n\nTARGETS_TO_MODIFY:\n" + rawTargetsBlock;

            InteractionController.printDelimiter();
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
        System.out.printf("  [Stage 3 Split Recovery] Enabling partitioned planning and max %d-line inspection chunks.%n",
                activeMaxInspectChunkLines);
        return runStageLogic(input);
    }

    private String executePerFileAndCumulatePlan(PromptLedger ledger, String relevantItemsManifest) throws IOException {
        List<RelevantItem> items = parseRelevantItemsForPlanning(relevantItemsManifest);
        if (items.isEmpty()) {
            String direct = executePlanWithContextRecovery(ledger, relevantItemsManifest, "", "", forceFilePartitionedPlanning ? 1 : 0);
            return checkAndRepairUnderstandingCoverageOnce(ledger.getApprovedUnderstanding(), relevantItemsManifest, direct);
        }

        Map<String, List<RelevantItem>> itemsByFile = new LinkedHashMap<>();
        for (RelevantItem item : items) {
            itemsByFile.computeIfAbsent(item.file(), k -> new ArrayList<>()).add(item);
        }

        String fullUnderstanding = ledger.getApprovedUnderstanding();
        String compactIndex = buildCompactManifestIndex(items);
        List<FilePlanPart> filePlans = new ArrayList<>();
        List<InspectedSpan> inspectedSpans = new ArrayList<>();
        int[] sharedInspectionBudgetUsed = new int[]{0};
        String inheritedExactNames = "";

        System.out.printf("[Plan] Phase 1: Planning across %d file(s) with token-budgeted batching...%n",
                itemsByFile.size());

        int fileIdx = 0;
        for (var entry : itemsByFile.entrySet()) {
            fileIdx++;
            String fileName = entry.getKey();
            List<RelevantItem> fileItems = entry.getValue();
            System.out.printf("%n[Plan File %d/%d] %s (%d relevant item(s))%n",
                    fileIdx, itemsByFile.size(), fileName, fileItems.size());

            List<FilePlanPart> parts = planFileWithBudget(
                    fullUnderstanding,
                    relevantItemsManifest,
                    compactIndex,
                    fileName,
                    fileItems,
                    inheritedExactNames,
                    inspectedSpans,
                    sharedInspectionBudgetUsed
            );
            for (FilePlanPart part : parts) {
                filePlans.add(part);
                inheritedExactNames = combineCsvNames(inheritedExactNames, part.exactNames());
            }
        }

        String unifiedResponse;
        if (filePlans.isEmpty()) {
            System.out.println("[Plan] No file plans emitted changes; running direct workspace planning pass...");
            unifiedResponse = executePlanWithContextRecovery(ledger, relevantItemsManifest, "", "", forceFilePartitionedPlanning ? 1 : 0);
        } else if (filePlans.size() == 1) {
            FilePlanPart only = filePlans.get(0);
            unifiedResponse = "THOUGHT: Single-file plan completed.\n"
                    + "STAGE_ACTION: FINAL_OUTPUT\n"
                    + "GENERAL_PLAN:\n"
                    + "EXACT_NAMES: " + (only.exactNames().isBlank() ? "NONE" : only.exactNames()) + "\n"
                    + "SUMMARY: " + only.summary() + "\n"
                    + "TARGETS_TO_MODIFY:\n"
                    + only.rawSteps();
        } else {
            System.out.printf("%n[Plan] Phase 2: Cumulating and cross-checking %d file/batch plan(s)...%n", filePlans.size());
            unifiedResponse = cumulateFilePlansWithRecovery(ledger, fullUnderstanding, compactIndex, filePlans, "", 0);
        }

        String validated = validateAndRepairCumulatedPlan(ledger, relevantItemsManifest, unifiedResponse, inspectedSpans);
        return checkAndRepairUnderstandingCoverageOnce(fullUnderstanding, relevantItemsManifest, validated);
    }

    private List<RelevantItem> parseRelevantItemsForPlanning(String manifest) {
        List<RelevantItem> items = new ArrayList<>();
        if (manifest == null || manifest.isBlank()) return items;

        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = RELEVANT_ITEM_PATTERN.matcher(trimmed);
            if (m.find()) {
                String file = m.group(1).trim();
                if (isSummaryPath(file)) continue;
                String type = m.group(2).trim().toUpperCase(Locale.ROOT);
                String name = m.group(3).trim();
                int s = Integer.parseInt(m.group(4).trim());
                int e = (m.group(5) != null) ? Integer.parseInt(m.group(5).trim()) : s;
                String summary = (m.group(6) != null) ? m.group(6).trim() : "";
                items.add(new RelevantItem(file, type, name, Math.min(s, e), Math.max(s, e), summary, trimmed));
            }
        }
        return items;
    }

    private List<FilePlanPart> planFileWithBudget(
            String fullUnderstanding,
            String relevantItemsManifest,
            String compactIndex,
            String fileName,
            List<RelevantItem> fileItems,
            String inheritedExactNames,
            List<InspectedSpan> inspectedSpans,
            int[] sharedInspectionBudgetUsed) throws IOException {

        Path filePath = workspaceDir.resolve(fileName);
        String sysPrompt = fileSysPrompt();
        String baseHeader = buildFilePlanBaseHeader(fullUnderstanding, fileName, compactIndex, inheritedExactNames);

        List<PreparedItemContext> preparedItems = new ArrayList<>();
        for (RelevantItem item : fileItems) {
            preparedItems.add(prepareItemContextForFilePlan(
                    sysPrompt, baseHeader, filePath, item, inspectedSpans));
        }

        List<List<PreparedItemContext>> batches = new ArrayList<>();
        List<PreparedItemContext> currentBatch = new ArrayList<>();
        StringBuilder currentItemsText = new StringBuilder();
        int maxBatchChars = Math.max(limits.getMaxSummaryChunkChars(), 8000);

        for (PreparedItemContext pic : preparedItems) {
            String candidate = baseHeader + "\n\n=== TARGET FILE ITEMS & CODE ===\n"
                    + currentItemsText + pic.contextBlock() + "\n\n";
            boolean tooLargeForBatch = (currentItemsText.length() + pic.contextBlock().length() > maxBatchChars)
                    || llamaClient.wouldExceedContextBudget(sysPrompt, candidate);
            if (!currentBatch.isEmpty() && tooLargeForBatch) {
                batches.add(currentBatch);
                currentBatch = new ArrayList<>();
                currentItemsText.setLength(0);
            }
            currentBatch.add(pic);
            currentItemsText.append(pic.contextBlock()).append("\n\n");
        }
        if (!currentBatch.isEmpty()) {
            batches.add(currentBatch);
        }

        if (batches.size() > 1) {
            System.out.printf("  [Plan Budget] %s split into %d function/item batches to fit context budget.%n",
                    fileName, batches.size());
        }

        List<FilePlanPart> results = new ArrayList<>();
        String runningExactNames = inheritedExactNames;
        for (int b = 0; b < batches.size(); b++) {
            String batchLabel = batches.size() == 1 ? fileName : (fileName + " [Batch " + (b + 1) + "/" + batches.size() + "]");
            FilePlanPart part = planFileBatchWithRecovery(
                    fullUnderstanding,
                    relevantItemsManifest,
                    compactIndex,
                    fileName,
                    batchLabel,
                    batches.get(b),
                    runningExactNames,
                    inspectedSpans,
                    sharedInspectionBudgetUsed,
                    0
            );
            if (part != null) {
                results.add(part);
                runningExactNames = combineCsvNames(runningExactNames, part.exactNames());
            }
        }
        return results;
    }

    private PreparedItemContext prepareItemContextForFilePlan(
            String sysPrompt,
            String baseHeader,
            Path filePath,
            RelevantItem item,
            List<InspectedSpan> inspectedSpans) throws IOException {

        int spanLines = item.endLine() - item.startLine() + 1;
        boolean isWholeClassSpan = "CLASS".equals(item.type()) || "STRUCT".equals(item.type());

        if (!Files.exists(filePath)) {
            return new PreparedItemContext(item,
                    "--- ITEM: " + item.rawLine() + " ---\n(File does not exist yet on disk)", false);
        }

        if (isWholeClassSpan && spanLines > activeMaxInspectChunkLines) {
            String outline = buildDeterministicOutline(filePath, item.startLine(), item.endLine());
            inspectedSpans.add(new InspectedSpan(item.file(), item.startLine(), item.endLine()));
            return new PreparedItemContext(item,
                    "--- ITEM: " + item.rawLine() + " ---\n[STRUCTURAL OUTLINE]\n" + outline, false);
        }

        String numberedCode = readNumberedLinesSlice(filePath, item.startLine(), item.endLine());
        String codeBlock = "--- ITEM: " + item.rawLine() + " ---\n[SOURCE LINES "
                + item.startLine() + "-" + item.endLine() + "]\n" + numberedCode;

        String soloPrompt = baseHeader + "\n\n=== TARGET FILE ITEMS & CODE ===\n" + codeBlock;
        boolean fitsInBudget = !llamaClient.wouldExceedContextBudget(sysPrompt, soloPrompt)
                && (spanLines <= activeMaxInspectChunkLines || "VARIABLE".equals(item.type()));

        if (fitsInBudget) {
            inspectedSpans.add(new InspectedSpan(item.file(), item.startLine(), item.endLine()));
            return new PreparedItemContext(item, codeBlock, false);
        }

        return buildOversizedFunctionSummaryFallback(filePath, item, inspectedSpans);
    }

    private PreparedItemContext buildOversizedFunctionSummaryFallback(
            Path filePath,
            RelevantItem item,
            List<InspectedSpan> inspectedSpans) throws IOException {
        int spanLines = item.endLine() - item.startLine() + 1;
        System.out.printf("  [Plan Notice] %s '%s' in %s (Lines %d-%d, %d lines) exceeds the LLM context/token budget.%n"
                + "                Falling back to its summary + structural outline — the plan for this function may be less accurate.%n",
                item.type(), item.name(), item.file(), item.startLine(), item.endLine(), spanLines);

        String summaryText = item.summaryExcerpt().isBlank()
                ? "(No summary excerpt available in manifest)"
                : item.summaryExcerpt();
        String outline = Files.exists(filePath)
                ? buildDeterministicOutline(filePath, item.startLine(), item.endLine())
                : "";
        inspectedSpans.add(new InspectedSpan(item.file(), item.startLine(), item.endLine()));

        String fallbackBlock = "--- ITEM (SUMMARY FALLBACK - TOO LARGE FOR FULL CODE): " + item.rawLine() + " ---\n"
                + "SUMMARY: " + summaryText + "\n"
                + (outline.isBlank() ? "" : "[STRUCTURAL OUTLINE / ANCHOR LINES]\n" + outline);
        return new PreparedItemContext(item, fallbackBlock, true);
    }

    private FilePlanPart planFileBatchWithRecovery(
            String fullUnderstanding,
            String relevantItemsManifest,
            String compactIndex,
            String fileName,
            String batchLabel,
            List<PreparedItemContext> batch,
            String inheritedExactNames,
            List<InspectedSpan> inspectedSpans,
            int[] sharedInspectionBudgetUsed,
            int depth) throws IOException {

        String sysPrompt = fileSysPrompt();
        String baseHeader = buildFilePlanBaseHeader(fullUnderstanding, fileName, compactIndex, inheritedExactNames);
        StringBuilder itemsSection = new StringBuilder();
        for (PreparedItemContext pic : batch) {
            itemsSection.append(pic.contextBlock()).append("\n\n");
        }
        String basePrompt = baseHeader + "\n\n=== TARGET FILE ITEMS & CODE (" + batchLabel + ") ===\n"
                + itemsSection.toString().trim();

        List<String> localNotes = new ArrayList<>();
        Set<String> alreadyInspected = new HashSet<>();
        int localValidationRetries = 0;

        while (true) {
            String notesBlock = formatInspectionNotesIfNeeded(sysPrompt, basePrompt, localNotes, false);
            String currentPrompt = notesBlock.isBlank()
                    ? basePrompt
                    : basePrompt + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + notesBlock;

            String response;
            try {
                response = llamaClient.chatCompletion(sysPrompt, currentPrompt);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (!localNotes.isEmpty()) {
                    String condensed = formatInspectionNotesIfNeeded(sysPrompt, basePrompt, localNotes, true);
                    response = llamaClient.chatCompletion(
                            sysPrompt, basePrompt + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + condensed);
                } else if (batch.size() >= 2 && depth < limits.getMaxContextSplitDepth()) {
                    int mid = batch.size() / 2;
                    System.out.printf("  [Plan Budget] Context limit hit on %s; splitting %d items into 2 batches (depth %d)...%n",
                            batchLabel, batch.size(), depth + 1);
                    FilePlanPart left = planFileBatchWithRecovery(
                            fullUnderstanding, relevantItemsManifest, compactIndex, fileName,
                            batchLabel + " [1/2]", batch.subList(0, mid), inheritedExactNames,
                            inspectedSpans, sharedInspectionBudgetUsed, depth + 1);
                    String nextNames = combineCsvNames(inheritedExactNames, left == null ? "" : left.exactNames());
                    FilePlanPart right = planFileBatchWithRecovery(
                            fullUnderstanding, relevantItemsManifest, compactIndex, fileName,
                            batchLabel + " [2/2]", batch.subList(mid, batch.size()), nextNames,
                            inspectedSpans, sharedInspectionBudgetUsed, depth + 1);
                    return mergeTwoFilePlanParts(batchLabel, fileName, left, right);
                } else if (batch.size() == 1 && !batch.get(0).usedSummaryFallback()) {
                    Path filePath = workspaceDir.resolve(fileName);
                    PreparedItemContext fallback = buildOversizedFunctionSummaryFallback(filePath, batch.get(0).item(), inspectedSpans);
                    return planFileBatchWithRecovery(
                            fullUnderstanding, relevantItemsManifest, compactIndex, fileName,
                            batchLabel, List.of(fallback), inheritedExactNames,
                            inspectedSpans, sharedInspectionBudgetUsed, depth + 1);
                } else {
                    throw cle;
                }
            }

            Matcher outlineMatch = INSPECT_OUTLINE_PATTERN.matcher(response);
            if (outlineMatch.find()) {
                if (!consumeInspectionSlot(sharedInspectionBudgetUsed)) {
                    localNotes.add("[SYSTEM: Inspection budget reached. Emit FILE_STEPS now using existing facts.]");
                    continue;
                }
                String fName = ensureCsExtension(outlineMatch.group(1).trim());
                int s = Integer.parseInt(outlineMatch.group(2));
                int e = Integer.parseInt(outlineMatch.group(3));
                int start = Math.min(s, e);
                int end = Math.max(s, e);
                String key = "OUTLINE:" + fName + ":" + start + "-" + end;
                if (!alreadyInspected.add(key)) {
                    localNotes.add("[" + fName + ":" + start + "-" + end + "] Outline already provided. Emit FILE_STEPS now.");
                    continue;
                }
                String outline = buildDeterministicOutline(workspaceDir.resolve(fName), start, end);
                inspectedSpans.add(new InspectedSpan(fName, start, end));
                localNotes.add("=== OUTLINE (" + fName + ":" + start + "-" + end + ") ===\n" + outline);
                continue;
            }

            Matcher lineMatch = INSPECT_LINES_PATTERN.matcher(response);
            if (lineMatch.find()) {
                if (!consumeInspectionSlot(sharedInspectionBudgetUsed)) {
                    localNotes.add("[SYSTEM: Inspection budget reached. Emit FILE_STEPS now using existing facts.]");
                    continue;
                }
                String fName = ensureCsExtension(lineMatch.group(1).trim());
                int s = Integer.parseInt(lineMatch.group(2));
                int e = Integer.parseInt(lineMatch.group(3));
                int start = Math.min(s, e);
                int end = Math.max(s, e);
                String key = "LINES:" + fName + ":" + start + "-" + end;
                String reason = extractField(response, "INSPECT_REASON:");
                if (!alreadyInspected.add(key)) {
                    localNotes.add("[" + fName + ":" + start + "-" + end + "] Already inspected. Emit FILE_STEPS now.");
                    continue;
                }
                String finding = inspectSingleSnippet(fullUnderstanding, relevantItemsManifest, "", fName, start, end, reason);
                inspectedSpans.add(new InspectedSpan(fName, start, end));
                localNotes.add("=== FINDING (" + fName + ":" + start + "-" + end + ") ===\n" + finding);
                continue;
            }

            Matcher sumMatch = INSPECT_SUMMARY_PATTERN.matcher(response);
            if (sumMatch.find()) {
                if (!consumeInspectionSlot(sharedInspectionBudgetUsed)) {
                    localNotes.add("[SYSTEM: Inspection budget reached. Emit FILE_STEPS now using existing facts.]");
                    continue;
                }
                String fName = ensureCsExtension(sumMatch.group(1).trim());
                String key = "SUMMARY:" + fName;
                String reason = extractField(response, "INSPECT_REASON:");
                if (!alreadyInspected.add(key)) {
                    localNotes.add("[Summary " + fName + "] Already inspected. Emit FILE_STEPS now.");
                    continue;
                }
                String finding = inspectSingleSummary(fullUnderstanding, relevantItemsManifest, "", fName, reason);
                localNotes.add("=== SUMMARY FINDING (" + fName + ") ===\n" + finding);
                continue;
            }

            String needed = extractField(response, "FILE_NEEDED:").toUpperCase(Locale.ROOT);
            String rawSteps = extractBlockAfter(response, "FILE_STEPS:");
            if (needed.contains("NO") && !needed.contains("YES")) {
                System.out.printf("  -> [File Skipped] No edits needed in %s.%n", batchLabel);
                return null;
            }
            if (rawSteps.isBlank() || rawSteps.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                return null;
            }

            List<DiffAndPatchManager.PlanStep> steps = parseTargetManifest(rawSteps);
            String structuralError = validatePlanStepsAgainstFiles(steps, relevantItemsManifest, inspectedSpans);
            if (!structuralError.isBlank()) {
                if (localValidationRetries >= limits.getMaxPlanValidationRetries()) {
                    int extra = interaction.awaitLimitIncreaseGate("Plan Validation Retries", limits.getMaxPlanValidationRetries());
                    if (extra > 0) {
                        limits.setMaxPlanValidationRetries(limits.getMaxPlanValidationRetries() + extra);
                        persistLimitsQuietly();
                    } else {
                        return new FilePlanPart(batchLabel, fileName, extractField(response, "EXACT_NAMES:"),
                                extractField(response, "FILE_SUMMARY:"), rawSteps);
                    }
                }
                localValidationRetries++;
                System.out.printf("  [File Structure Validation] Fixing %s (retry %d)...%n", batchLabel, localValidationRetries);
                localNotes.add("=== STRUCTURE VALIDATION ERRORS ===\n" + structuralError);
                continue;
            }

            System.out.printf("  -> [File Planned] %d step(s) drafted for %s.%n", steps.size(), batchLabel);
            return new FilePlanPart(batchLabel, fileName, extractField(response, "EXACT_NAMES:"),
                    extractField(response, "FILE_SUMMARY:"), rawSteps);
        }
    }

    private boolean consumeInspectionSlot(int[] usedCounter) {
        if (usedCounter[0] >= limits.getMaxPlanInspections()) {
            int extra = interaction.awaitLimitIncreaseGate("Plan Inspections", limits.getMaxPlanInspections());
            if (extra > 0) {
                limits.setMaxPlanInspections(limits.getMaxPlanInspections() + extra);
                persistLimitsQuietly();
            } else {
                return false;
            }
        }
        usedCounter[0]++;
        return true;
    }

    private String fileSysPrompt() {
        return """
            Plan ALL concrete modification steps required in the TARGET FILE items below to satisfy APPROVED UNDERSTANDING.
            - DO NOT write full C# code implementations.
            - NEVER target .summary files or SummarizedCS files; always use the exact full `.cs` filename including multi-dot suffixes (e.g., `ClassName.Designer.cs` vs `ClassName.cs`, never shorten to `ClassName`).
            - Do NOT call INSPECT_OUTLINE or INSPECT_LINES for line ranges already shown under TARGET FILE ITEMS & CODE. Only inspect if a specific needed anchor line is missing from the provided code.
            - Cover EVERY requirement in APPROVED UNDERSTANDING that belongs to this file/batch. Do NOT assume another file will handle edits belonging to these items.
            - Never rewrite an entire large existing function just to add a call or a few lines; use INSERT_BEFORE, INSERT_AFTER, or a narrow MODIFY on the exact lines that change.
            - For INSERT_BEFORE and INSERT_AFTER, LINES MUST be the single exact anchor line (e.g., LINES: 685-685).
            - Never abbreviate lists of controls, fields, or calls with "etc." or "...". Name every single item explicitly.
            - If you need exact lines from ONE target before deciding, output ONLY one of:
              1. INSPECT_REASON: <what anchor/section you need>
                 STAGE_ACTION: INSPECT_OUTLINE <File.cs>:<start>-<end>
              2. INSPECT_REASON: <exact question you need answered>
                 STAGE_ACTION: INSPECT_LINES <File.cs>:<start>-<end>
              3. INSPECT_REASON: <exact question you need answered>
                 STAGE_ACTION: INSPECT_SUMMARY <File.cs>
            When ready, output strictly in this format:
            THOUGHT: <concise reasoning covering all relevant requirements for this file>
            STAGE_ACTION: FINAL_OUTPUT
            FILE_NEEDED: <YES | NO>
            EXACT_NAMES: <comma-separated exact new/modified/referenced symbols for this file, or NONE>
            FILE_SUMMARY: <concise architectural summary and constraints for this file's changes>
            FILE_STEPS:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete explicit edit description for LINES>
            (Write NONE under FILE_STEPS if FILE_NEEDED is NO)
            """;
    }

    private String buildFilePlanBaseHeader(
            String fullUnderstanding,
            String fileName,
            String compactIndex,
            String inheritedExactNames) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== APPROVED UNDERSTANDING ===\n").append(fullUnderstanding).append("\n\n");
        sb.append("=== CURRENT TARGET FILE ===\n").append(fileName).append("\n\n");
        if (compactIndex != null && !compactIndex.isBlank()) {
            sb.append("=== ALL RELEVANT ITEMS ACROSS WORKSPACE (REFERENCE INDEX) ===\n")
              .append(compactIndex).append("\n\n");
        }
        if (inheritedExactNames != null && !inheritedExactNames.isBlank()) {
            sb.append("=== ALREADY DEFINED EXACT_NAMES FROM OTHER FILES (MUST MATCH EXACTLY) ===\n")
              .append(inheritedExactNames).append("\n\n");
        }
        return sb.toString().trim();
    }

    private String buildCompactManifestIndex(List<RelevantItem> items) {
        StringBuilder sb = new StringBuilder();
        for (RelevantItem it : items) {
            sb.append(String.format("- FILE: %s | TYPE: %s | NAME: %s | LINES: %d-%d%n",
                    it.file(), it.type(), it.name(), it.startLine(), it.endLine()));
        }
        return sb.toString().trim();
    }

    private FilePlanPart mergeTwoFilePlanParts(String label, String fileName, FilePlanPart a, FilePlanPart b) {
        if (a == null) return b;
        if (b == null) return a;
        String names = combineCsvNames(a.exactNames(), b.exactNames());
        String summary = (a.summary() + " " + b.summary()).trim();
        String steps = (a.rawSteps().trim() + "\n" + b.rawSteps().trim()).trim();
        return new FilePlanPart(label, fileName, names, summary, steps);
    }

    private String cumulateFilePlansWithRecovery(
            PromptLedger ledger,
            String fullUnderstanding,
            String compactIndex,
            List<FilePlanPart> filePlans,
            String inheritedExactNames,
            int depth) {
        StringBuilder partsBlock = new StringBuilder();
        for (int i = 0; i < filePlans.size(); i++) {
            FilePlanPart fp = filePlans.get(i);
            partsBlock.append("--- PART ").append(i + 1).append(": ").append(fp.label()).append(" ---\n");
            if (!fp.exactNames().isBlank() && !fp.exactNames().equalsIgnoreCase("NONE")) {
                partsBlock.append("EXACT_NAMES: ").append(fp.exactNames()).append("\n");
            }
            if (!fp.summary().isBlank()) {
                partsBlock.append("FILE_SUMMARY: ").append(fp.summary()).append("\n");
            }
            partsBlock.append("FILE_STEPS:\n").append(fp.rawSteps()).append("\n\n");
        }

        String sysPrompt = """
            Cumulate all per-file plans into ONE coherent, conflict-free modification plan that completely satisfies APPROVED UNDERSTANDING.
            - Align all cross-file identifiers so every step matches EXACT_NAMES character-for-character.
            - Add any missing wiring or CREATE_FILE step required by APPROVED UNDERSTANDING using the workspace reference index.
            - Remove duplicate steps and fold all constraints/acceptance criteria into GENERAL_PLAN.
            - NEVER abbreviate lists of controls, fields, or calls with "etc." or "...".
            Output strictly in this format:
            THOUGHT: <cross-file consistency audit>
            STAGE_ACTION: FINAL_OUTPUT
            GENERAL_PLAN:
            EXACT_NAMES: <comma-separated list of every exact new/modified field, control, and method name>
            SUMMARY: <concise architectural goal, cross-file wiring rules, and strict constraints/acceptance criteria>
            TARGETS_TO_MODIFY:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete, explicit description strictly for LINES using EXACT_NAMES>
            """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("=== APPROVED UNDERSTANDING ===\n").append(fullUnderstanding).append("\n\n");
        if (compactIndex != null && !compactIndex.isBlank()) {
            userPrompt.append("=== WORKSPACE RELEVANT ITEMS INDEX ===\n").append(compactIndex).append("\n\n");
        }
        if (inheritedExactNames != null && !inheritedExactNames.isBlank()) {
            userPrompt.append("=== ALREADY DEFINED EXACT_NAMES ===\n").append(inheritedExactNames).append("\n\n");
        }
        userPrompt.append("=== PER-FILE PLANS TO CUMULATE ===\n").append(partsBlock.toString().trim());

        try {
            return llamaClient.chatCompletion(sysPrompt, userPrompt.toString());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth() || filePlans.size() < 2) {
                throw cle;
            }
            int mid = filePlans.size() / 2;
            String leftMerged = cumulateFilePlansWithRecovery(
                    ledger, fullUnderstanding, compactIndex, filePlans.subList(0, mid), inheritedExactNames, depth + 1);
            String leftExact = extractField(extractBetween(leftMerged, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:"), "EXACT_NAMES:");
            String rightMerged = cumulateFilePlansWithRecovery(
                    ledger, fullUnderstanding, compactIndex, filePlans.subList(mid, filePlans.size()),
                    combineCsvNames(inheritedExactNames, leftExact), depth + 1);
            return reconcileTwoCumulatedPlans(ledger, leftMerged, rightMerged, depth + 1);
        }
    }

    private String checkAndRepairUnderstandingCoverageOnce(
            String fullUnderstanding,
            String relevantItemsManifest,
            String candidatePlanResponse) {
        if (fullUnderstanding == null || fullUnderstanding.isBlank() || candidatePlanResponse == null || candidatePlanResponse.isBlank()) {
            return candidatePlanResponse;
        }

        System.out.println("[Plan] Running quick coverage check against full Approved Understanding...");

        String checkSysPrompt = """
            Perform a quick, high-level completeness check of the PROPOSED PLAN against APPROVED UNDERSTANDING.
            Rules:
            - Output COVERAGE_OK: NO ONLY if a concrete requirement, target file, or explicit constraint in APPROVED UNDERSTANDING is COMPLETELY MISSING or CONTRADICTED by GENERAL_PLAN + TARGETS_TO_MODIFY.
            - Do NOT nitpick wording, code-level implementation details belonging to Stage 4, or minor phrasing differences.
            Output strictly in this format:
            COVERAGE_OK: <YES | NO>
            MISSING_REQUIREMENTS: <NONE, or concise bullet list of concretely missing requirements only>
            """;

        String checkUserPrompt = "=== APPROVED UNDERSTANDING ===\n" + fullUnderstanding
                + "\n\n=== PROPOSED PLAN ===\n" + candidatePlanResponse;

        try {
            String checkResp = llamaClient.chatCompletionNoThink(checkSysPrompt, checkUserPrompt, limits.getMaxTokens());
            String ok = extractField(checkResp, "COVERAGE_OK:").toUpperCase(Locale.ROOT);
            if (ok.contains("YES") && !ok.contains("NO")) {
                System.out.println("  -> [Coverage Check] All requirements covered.");
                return candidatePlanResponse;
            }

            String missing = extractBlockAfter(checkResp, "MISSING_REQUIREMENTS:");
            if (missing.isBlank() || missing.equalsIgnoreCase("NONE")) {
                return candidatePlanResponse;
            }

            System.out.println("  -> [Coverage Check] Found missing requirement(s); running 1 automatic repair pass...");
            String repairSysPrompt = """
                Update the PROPOSED PLAN to incorporate ONLY the MISSING_REQUIREMENTS listed below while keeping all existing valid steps and EXACT_NAMES intact.
                Output strictly in this format:
                THOUGHT: <concise additions>
                STAGE_ACTION: FINAL_OUTPUT
                GENERAL_PLAN:
                EXACT_NAMES: <comma-separated exact names>
                SUMMARY: <architectural goal and constraints>
                TARGETS_TO_MODIFY:
                - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete explicit description>
                """;

            String repairUserPrompt = "=== APPROVED UNDERSTANDING ===\n" + fullUnderstanding
                    + "\n\n=== RELEVANT ITEMS ===\n" + relevantItemsManifest
                    + "\n\n=== CURRENT PROPOSED PLAN ===\n" + candidatePlanResponse
                    + "\n\n=== MISSING REQUIREMENTS TO ADD ===\n" + missing;

            String repaired = llamaClient.chatCompletion(repairSysPrompt, repairUserPrompt);
            return repaired.contains("TARGETS_TO_MODIFY:") ? repaired : candidatePlanResponse;
        } catch (LlamaClient.ContextLimitExceededException cle) {
            System.out.println("  -> [Coverage Check] Skipped automatic repair due to context limit; presenting current plan for your review.");
            return candidatePlanResponse;
        }
    }

    private String reconcileTwoCumulatedPlans(PromptLedger ledger, String leftPlan, String rightPlan, int depth) {
        String leftGeneral = extractBetween(leftPlan, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
        String rightGeneral = extractBetween(rightPlan, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
        String leftTargets = extractBlockAfter(leftPlan, "TARGETS_TO_MODIFY:");
        String rightTargets = extractBlockAfter(rightPlan, "TARGETS_TO_MODIFY:");

        String mergedNames = combineCsvNames(extractField(leftGeneral, "EXACT_NAMES:"), extractField(rightGeneral, "EXACT_NAMES:"));
        String mergedSummary = (extractBlockAfter(leftGeneral, "SUMMARY:") + "\n" + extractBlockAfter(rightGeneral, "SUMMARY:")).trim();
        String mergedTargets = (leftTargets.trim() + "\n" + rightTargets.trim()).trim();

        String sysPrompt = """
            Reconcile two partial plans into one unified plan.
            Ensure every identifier in TARGETS_TO_MODIFY matches EXACT_NAMES character-for-character across both parts and no planned step is dropped.
            Output strictly in this format:
            THOUGHT: <reconciliation check>
            STAGE_ACTION: FINAL_OUTPUT
            GENERAL_PLAN:
            EXACT_NAMES: <unified comma-separated exact names>
            SUMMARY: <unified architectural goal, cross-file rules, and constraints>
            TARGETS_TO_MODIFY:
            <all unified '- ACTION: ...' lines>
            """;

        String userPrompt = "=== PART 1 ===\nGENERAL_PLAN:\n" + leftGeneral + "\nTARGETS_TO_MODIFY:\n" + leftTargets
                + "\n\n=== PART 2 ===\nGENERAL_PLAN:\n" + rightGeneral + "\nTARGETS_TO_MODIFY:\n" + rightTargets;

        try {
            return llamaClient.chatCompletion(sysPrompt, userPrompt);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return "THOUGHT: Merged partitioned cumulation plans preserving all targets.\n"
                    + "STAGE_ACTION: FINAL_OUTPUT\n"
                    + "GENERAL_PLAN:\n"
                    + "EXACT_NAMES: " + mergedNames + "\n"
                    + "SUMMARY: " + (mergedSummary.isBlank() ? (leftGeneral + "\n" + rightGeneral).trim() : mergedSummary) + "\n"
                    + "TARGETS_TO_MODIFY:\n"
                    + mergedTargets;
        }
    }

    private String validateAndRepairCumulatedPlan(
            PromptLedger ledger,
            String relevantItemsManifest,
            String candidateResponse,
            List<InspectedSpan> inspectedSpans) throws IOException {

        String currentResponse = candidateResponse;
        int validationRetries = 0;

        while (true) {
            String rawTargets = extractBlockAfter(currentResponse, "TARGETS_TO_MODIFY:");
            List<DiffAndPatchManager.PlanStep> parsedSteps = parseTargetManifest(rawTargets);
            String structuralError = validatePlanStepsAgainstFiles(parsedSteps, relevantItemsManifest, inspectedSpans);
            if (structuralError.isBlank()) {
                return currentResponse;
            }

            if (validationRetries >= limits.getMaxPlanValidationRetries()) {
                int extra = interaction.awaitLimitIncreaseGate("Plan Validation Retries", limits.getMaxPlanValidationRetries());
                if (extra > 0) {
                    limits.setMaxPlanValidationRetries(limits.getMaxPlanValidationRetries() + extra);
                    persistLimitsQuietly();
                } else {
                    return currentResponse;
                }
            }
            validationRetries++;
            System.out.printf("  [Plan Structure Validation] Repairing cumulated plan (retry %d)...%n", validationRetries);

            String repairSysPrompt = """
                Fix ONLY the structural validation errors in the plan below while keeping all valid steps and EXACT_NAMES intact.
                Output strictly in this format:
                THOUGHT: <concise fix>
                STAGE_ACTION: FINAL_OUTPUT
                GENERAL_PLAN:
                EXACT_NAMES: <comma-separated exact names>
                SUMMARY: <architectural goal and constraints>
                TARGETS_TO_MODIFY:
                - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete explicit description>
                """;
            String repairUserPrompt = "=== CURRENT PLAN ===\n" + currentResponse
                    + "\n\n=== STRUCTURAL VALIDATION ERRORS TO FIX ===\n" + structuralError;

            try {
                currentResponse = llamaClient.chatCompletion(repairSysPrompt, repairUserPrompt);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                return executePlanWithContextRecovery(ledger, relevantItemsManifest, currentResponse, "", 1);
            }
        }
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
                String condensedLatest = llamaClient.summarizeInternalContext(
                        "LATEST PLAN", contextLatestPlan, limits.getMaxContextSplitDepth());
                return executeSinglePlanLoop(ledger, relevantItemsManifest, condensedLatest, inheritedExactNames);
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
        Set<String> combinedSummaries = new LinkedHashSet<>();
        Set<String> combinedTargets = new LinkedHashSet<>();

        for (int p = 0; p < partitions.size(); p++) {
            System.out.printf("  [Stage 3 Split Recovery] Generating sub-plan for partition %d/%d...%n",
                    p + 1, partitions.size());
            String contractSoFar = String.join(", ", combinedExactNames);
            String partitionLatestPlan = filterLatestPlanForPartition(contextLatestPlan, partitions.get(p));
            String subResponse;
            try {
                subResponse = executeSinglePlanLoop(ledger, partitions.get(p), partitionLatestPlan, contractSoFar);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                subResponse = executePartitionedPlan(ledger, partitions.get(p), partitionLatestPlan, contractSoFar, depth + 1);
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
                combinedSummaries.add(subSummary.trim());
            } else if (!subGeneral.isBlank()) {
                combinedSummaries.add(subGeneral.trim());
            }

            String subTargets = extractBlockAfter(subResponse, "TARGETS_TO_MODIFY:");
            if (!subTargets.isBlank()) {
                for (String line : subTargets.split("\\r?\\n")) {
                    String t = line.trim();
                    if (!t.isEmpty()) combinedTargets.add(t);
                }
            }
        }

        return "THOUGHT: Merged file-partitioned sub-plans.\n"
                + "STAGE_ACTION: FINAL_OUTPUT\n"
                + "GENERAL_PLAN:\n"
                + "EXACT_NAMES: " + String.join(", ", combinedExactNames) + "\n"
                + "SUMMARY: " + String.join("\n", combinedSummaries) + "\n"
                + "TARGETS_TO_MODIFY:\n"
                + String.join("\n", combinedTargets);
    }

    private String filterLatestPlanForPartition(String latestPlan, String partitionManifest) {
        if (latestPlan == null || latestPlan.isBlank()) return "";
        Set<String> partitionFiles = new HashSet<>();
        Matcher fm = Pattern.compile("(?i)FILE:\\s*([^|]+)").matcher(partitionManifest == null ? "" : partitionManifest);
        while (fm.find()) {
            partitionFiles.add(ensureCsExtension(fm.group(1).trim()).toLowerCase(Locale.ROOT));
        }
        if (partitionFiles.isEmpty()) return latestPlan;

        String general = extractBetween(latestPlan, "GENERAL_PLAN:", "TARGETS_TO_MODIFY:");
        String targets = extractBlockAfter(latestPlan, "TARGETS_TO_MODIFY:");
        StringBuilder keptTargets = new StringBuilder();
        Pattern targetFilePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        for (String line : targets.split("\\r?\\n")) {
            String trimmed = line.trim();
            Matcher tm = targetFilePat.matcher(trimmed);
            if (tm.find()) {
                String f = ensureCsExtension(tm.group(1).trim()).toLowerCase(Locale.ROOT);
                if (partitionFiles.contains(f)) {
                    keptTargets.append(trimmed).append("\n");
                }
            }
        }
        return "GENERAL_PLAN:\n" + general + "\n\nTARGETS_TO_MODIFY:\n"
                + (keptTargets.isEmpty() ? "(None for this partition)" : keptTargets.toString().trim());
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

        String planUnderstanding = ledger.getPlanUnderstandingSlice();
        String planGuidance = ledger.getLatestPlanGuidance();
        String basePlanContext = ledger.buildPlanContext(relevantItemsManifest, contextLatestPlan, planGuidance);
        if (inheritedExactNames != null && !inheritedExactNames.isBlank()) {
            basePlanContext += "\n\n=== ALREADY DEFINED EXACT_NAMES FROM OTHER FILES (MUST MATCH EXACTLY) ===\n"
                    + inheritedExactNames;
        }

        String planSysPrompt = """
            Formulate or update a concrete, atomic modification plan to satisfy APPROVED UNDERSTANDING.
            - DO NOT write full C# code implementations.
            - NEVER target .summary files or SummarizedCS files; always use the exact full `.cs` filename including multi-dot suffixes (e.g., `ClassName.Designer.cs` vs `ClassName.cs`, never shorten to `ClassName`).
            - Split work into small, independent steps where each step edits ONE narrow target or inserts at ONE exact anchor line.
            - Every step's GOAL must be self-contained and explicitly state exact field names, method signatures, and values from GENERAL_PLAN so Execute needs no other context.
            - Never rewrite an entire existing function just to add a call or a few lines inside it; inspect the function's internal structure first and use INSERT_BEFORE, INSERT_AFTER, or a narrow MODIFY on the exact lines that change.
            - For INSERT_BEFORE and INSERT_AFTER, LINES MUST be the single exact anchor line (e.g., LINES: 685-685).
            - For MODIFY, LINES MUST strictly lie inside the actual lines of TARGET.
            - If GUIDANCE FOR LATEST PLAN is present, it is MANDATORY and OVERRIDES any conflicting detail in LATEST PLAN or APPROVED UNDERSTANDING.
            - Fold ALL constraints and acceptance criteria from CONSTRAINTS_AND_ACCEPTANCE into GENERAL_PLAN.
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
            STAGE_ACTION: FINAL_OUTPUT
            GUIDANCE_APPLIED: <exact mapping of how GUIDANCE FOR LATEST PLAN is implemented in TARGETS_TO_MODIFY, or NONE if no guidance was given>
            GENERAL_PLAN:
            EXACT_NAMES: <comma-separated list of every exact new/modified field, control, and method name>
            SUMMARY: <concise architectural goal, cross-file rules, and constraints>
            TARGETS_TO_MODIFY:
            - ACTION: <MODIFY|INSERT_BEFORE|INSERT_AFTER|CREATE_FILE> | FILE: <File.cs> | TARGET: <ExactMethodOrAnchor> | LINES: <start>-<end> | GOAL: <complete, explicit list of every line/item to add or change strictly for LINES using EXACT_NAMES>
            """;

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

            String notesBlock = formatInspectionNotesIfNeeded(planSysPrompt, basePlanContext, inspectionNotes, false);
            StringBuilder currentContext = new StringBuilder(basePlanContext);
            if (!notesBlock.isBlank()) {
                currentContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
            }

            String response;
            try {
                response = llamaClient.chatCompletion(planSysPrompt, currentContext.toString());
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (!inspectionNotes.isEmpty()) {
                    String condensed = formatInspectionNotesIfNeeded(planSysPrompt, basePlanContext, inspectionNotes, true);
                    String retryCtx = basePlanContext + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + condensed;
                    response = llamaClient.chatCompletion(planSysPrompt, retryCtx);
                } else {
                    throw cle;
                }
            }

            Matcher outlineMatch = INSPECT_OUTLINE_PATTERN.matcher(response);
            if (outlineMatch.find()) {
                String fileName = ensureCsExtension(outlineMatch.group(1).trim());
                int s = Integer.parseInt(outlineMatch.group(2));
                int e = Integer.parseInt(outlineMatch.group(3));
                int start = Math.min(s, e);
                int end = Math.max(s, e);
                String key = "OUTLINE:" + fileName + ":" + start + "-" + end;

                if (!alreadyInspected.add(key)) {
                    inspectionNotes.add("[" + fileName + ":" + start + "-" + end + "] Outline already inspected. Proceed with final plan.");
                    continue;
                }

                Path filePath = workspaceDir.resolve(fileName);
                String outline = buildDeterministicOutline(filePath, start, end);
                inspectedSpans.add(new InspectedSpan(fileName, start, end));
                inspectionNotes.add("=== OUTLINE (" + fileName + ":" + start + "-" + end + ") ===\n" + outline);
                inspectionCount--;
                continue;
            }

            Matcher lineMatch = INSPECT_LINES_PATTERN.matcher(response);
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
                        planUnderstanding, relevantItemsManifest, planGuidance, fileName, start, end, reason);
                inspectedSpans.add(new InspectedSpan(fileName, start, end));
                inspectionNotes.add("=== FINDING (" + fileName + ":" + start + "-" + end + ") ===\n" + finding);
                continue;
            }

            Matcher sumMatch = INSPECT_SUMMARY_PATTERN.matcher(response);
            if (sumMatch.find()) {
                String fileName = ensureCsExtension(sumMatch.group(1).trim());
                String key = "SUMMARY:" + fileName;
                String reason = extractField(response, "INSPECT_REASON:");

                if (!alreadyInspected.add(key)) {
                    inspectionNotes.add("[Summary " + fileName + "] Already inspected. Proceed with final plan.");
                    continue;
                }

                String finding = inspectSingleSummary(
                        planUnderstanding, relevantItemsManifest, planGuidance, fileName, reason);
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
                String missingGuidance = verifyPlanAppliesGuidanceWithRecovery(planGuidance, rawTargets, 0);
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
        String notesBlock = formatInspectionNotesIfNeeded(planSysPrompt, basePlanContext, inspectionNotes, false);
        if (!notesBlock.isBlank()) {
            forcedContext.append("\n\n=== EXTRACTED INSPECTION NOTES ===\n").append(notesBlock);
        }
        forcedContext.append("\n\n[SYSTEM: Do NOT request further inspections. Output STAGE_ACTION: FINAL_OUTPUT with GENERAL_PLAN and TARGETS_TO_MODIFY now.]");
        try {
            return llamaClient.chatCompletion(planSysPrompt, forcedContext.toString());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (!inspectionNotes.isEmpty()) {
                String condensed = formatInspectionNotesIfNeeded(planSysPrompt, basePlanContext, inspectionNotes, true);
                String retryForced = basePlanContext
                        + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + condensed
                        + "\n\n[SYSTEM: Do NOT request further inspections. Output STAGE_ACTION: FINAL_OUTPUT with GENERAL_PLAN and TARGETS_TO_MODIFY now.]";
                return llamaClient.chatCompletion(planSysPrompt, retryForced);
            }
            throw cle;
        }
    }

    private String formatInspectionNotesIfNeeded(
            String sysPrompt,
            String basePrompt,
            List<String> inspectionNotes,
            boolean force) {
        if (inspectionNotes.isEmpty()) return "";
        String combined = String.join("\n\n", inspectionNotes);
        int maxNotesChars = limits.getMaxInspectionNotesChars();
        String fullCandidate = basePrompt + "\n\n=== EXTRACTED INSPECTION NOTES ===\n" + combined;

        if (!force && (combined.length() <= maxNotesChars || !llamaClient.wouldExceedContextBudget(sysPrompt, fullCandidate))) {
            return combined;
        }
        System.out.println("  [Plan Inspector] Condensing accumulated inspection notes to fit context budget ("
                + maxNotesChars + " chars threshold)...");
        String condensed = llamaClient.summarizeInternalContext(
                "EXTRACTED INSPECTION NOTES", combined, limits.getMaxContextSplitDepth());
        inspectionNotes.clear();
        inspectionNotes.add(condensed);
        return condensed;
    }

    private String buildDeterministicOutline(Path filePath, int startLine, int endLine) throws IOException {
        if (filePath == null || !Files.exists(filePath)) {
            return "File not found: " + (filePath == null ? "null" : filePath.getFileName());
        }
        List<String> allLines = Files.readAllLines(filePath);
        if (allLines.isEmpty()) {
            return "File is empty.";
        }
        int boundedStart = Math.max(1, Math.min(startLine, allLines.size()));
        int boundedEnd = Math.min(allLines.size(), Math.max(startLine, endLine));
        System.out.printf("  [Plan Inspector] Deterministic outline for %s:%d-%d (0 LLM calls)...%n",
                filePath.getFileName(), boundedStart, boundedEnd);

        List<String> landmarks = new ArrayList<>();
        try {
            CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(filePath);
            for (CsStructuralParser.ParsedEnum e : parsed.topEnums()) {
                if (e.endLine() >= boundedStart && e.startLine() <= boundedEnd) {
                    landmarks.add(String.format("- [Lines %d-%d] enum %s", e.startLine(), e.endLine(), e.name()));
                }
            }
            for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                collectOutlineStructures(cls, boundedStart, boundedEnd, landmarks, "");
            }
        } catch (Exception ignored) {
        }

        int headEnd = Math.min(boundedEnd, boundedStart + 2);
        for (int ln = boundedStart; ln <= headEnd; ln++) {
            String t = allLines.get(ln - 1).trim();
            if (!t.isEmpty()) {
                landmarks.add(String.format("- Line %d (start): %s", ln, truncateLine(t, 120)));
            }
        }

        Pattern controlInitPat = Pattern.compile("\\bthis\\.[A-Za-z_][A-Za-z0-9_]*\\s*=\\s*new\\s+");
        for (int ln = boundedStart; ln <= boundedEnd; ln++) {
            String raw = allLines.get(ln - 1);
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) continue;

            boolean match = trimmed.startsWith("#region")
                    || trimmed.startsWith("#endregion")
                    || trimmed.contains("SuspendLayout(")
                    || trimmed.contains("ResumeLayout(")
                    || trimmed.contains("PerformLayout(")
                    || trimmed.contains("Controls.Add(")
                    || trimmed.contains("Controls.AddRange(")
                    || trimmed.contains("BeginInit(")
                    || trimmed.contains("EndInit(")
                    || trimmed.contains("InitializeComponent(")
                    || trimmed.contains("Dispose(")
                    || trimmed.contains(" += ")
                    || trimmed.contains(" -= ")
                    || controlInitPat.matcher(trimmed).find();

            if (match) {
                landmarks.add(String.format("- Line %d: %s", ln, truncateLine(trimmed, 120)));
            }
        }

        int tailStart = Math.max(headEnd + 1, boundedEnd - 2);
        for (int ln = tailStart; ln <= boundedEnd; ln++) {
            String t = allLines.get(ln - 1).trim();
            if (!t.isEmpty()) {
                landmarks.add(String.format("- Line %d (end): %s", ln, truncateLine(t, 120)));
            }
        }

        LinkedHashSet<String> unique = new LinkedHashSet<>(landmarks);
        List<String> finalList = new ArrayList<>(unique);
        if (finalList.size() > MAX_OUTLINE_LANDMARKS) {
            List<String> sampled = new ArrayList<>(MAX_OUTLINE_LANDMARKS + 2);
            int half = MAX_OUTLINE_LANDMARKS / 2;
            sampled.addAll(finalList.subList(0, half));
            sampled.add(String.format("- ... (%d intermediate landmarks omitted; use INSPECT_LINES on narrower range) ...",
                    finalList.size() - MAX_OUTLINE_LANDMARKS));
            sampled.addAll(finalList.subList(finalList.size() - half, finalList.size()));
            finalList = sampled;
        }

        return finalList.isEmpty()
                ? "No structural landmarks found in lines " + boundedStart + "-" + boundedEnd + "."
                : String.join("\n", finalList);
    }

    private void collectOutlineStructures(
            CsStructuralParser.ParsedClass cls,
            int rangeStart,
            int rangeEnd,
            List<String> out,
            String indent) {
        if (cls.endLine() < rangeStart || cls.startLine() > rangeEnd) return;
        out.add(String.format("- %s[Lines %d-%d] %s %s", indent, cls.startLine(), cls.endLine(), cls.type(), cls.name()));
        for (CsStructuralParser.ParsedVariable v : cls.variables()) {
            if (v.line() >= rangeStart && v.line() <= rangeEnd) {
                out.add(String.format("- %s  [Line %d] %s %s", indent, v.line(), v.type(), truncateLine(v.name(), 60)));
            }
        }
        for (CsStructuralParser.ParsedEnum e : cls.enums()) {
            if (e.endLine() >= rangeStart && e.startLine() <= rangeEnd) {
                out.add(String.format("- %s  [Lines %d-%d] enum %s", indent, e.startLine(), e.endLine(), e.name()));
            }
        }
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            if (fn.endLine() >= rangeStart && fn.startLine() <= rangeEnd) {
                out.add(String.format("- %s  [Lines %d-%d] %s(%s)",
                        indent, fn.startLine(), fn.endLine(), fn.name(), truncateLine(fn.params(), 60)));
            }
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            collectOutlineStructures(nested, rangeStart, rangeEnd, out, indent + "  ");
        }
    }

    private String truncateLine(String text, int maxLen) {
        if (text == null) return "";
        if (text.length() <= maxLen) return text;
        return text.substring(0, maxLen) + "...";
    }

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
        boolean condensedContext = false;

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
                    String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt, limits.getMaxTokens());
                    String findings = extractBlockAfter(response, "FINDINGS:");
                    String resolved = findings.isBlank() ? response.trim() : findings.trim();
                    if (!resolved.isBlank() && !resolved.toUpperCase(Locale.ROOT).startsWith("NONE")) {
                        combinedFindings.append(resolved).append("\n");
                    }
                } catch (LlamaClient.ContextLimitExceededException cle) {
                    if (maxLines > 1 && splitAttempts < limits.getMaxContextSplitDepth()) {
                        maxLines = Math.max(1, maxLines / 2);
                        activeMaxInspectChunkLines = Math.min(activeMaxInspectChunkLines, maxLines);
                        splitAttempts++;
                        System.out.printf("  [Plan Inspector] Context limit hit; shrinking max snippet chunk to %d lines.%n", maxLines);
                        overflowed = true;
                        break;
                    }
                    if (!condensedContext) {
                        condensedContext = true;
                        snippetContext = llamaClient.summarizeInternalContext(
                                "SNIPPET-SPECIFIC CONTEXT", snippetContext, limits.getMaxContextSplitDepth());
                        overflowed = true;
                        break;
                    }
                    throw cle;
                }
            }

            if (!overflowed) {
                if (!combinedFindings.isEmpty()) {
                    return combinedFindings.toString().trim();
                }
                return "No relevant details found in " + fileName + " lines " + boundedStart + "-" + boundedEnd + ". Proceed with the information already available.";
            }
        }
    }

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
        boolean condensedContext = false;
        while (true) {
            try {
                List<String> chunks = SummarizerEngine.chunkSummaryFile(summaryPath, chunkBudget);
                StringBuilder combinedFindings = new StringBuilder();
                for (int i = 0; i < chunks.size(); i++) {
                    String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + snippetContext
                            + "\n\n=== SUMMARY CHUNK " + (i + 1) + "/" + chunks.size() + " ===\n" + chunks.get(i);
                    String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt, limits.getMaxTokens());
                    String findings = extractBlockAfter(response, "FINDINGS:");
                    if (!findings.isBlank() && !findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                        combinedFindings.append(findings.trim()).append("\n");
                    }
                }
                if (!combinedFindings.isEmpty()) {
                    return combinedFindings.toString().trim();
                }
                return "No relevant entries found in " + summaryPath.getFileName() + ". Proceed with the information already available.";
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (chunkBudget > 200 && splitAttempts < limits.getMaxContextSplitDepth()) {
                    chunkBudget = Math.max(1, chunkBudget / 2);
                    splitAttempts++;
                    System.out.printf("  [Plan Inspector] Context limit hit; shrinking max summary chunk to %d chars.%n", chunkBudget);
                } else if (!condensedContext) {
                    condensedContext = true;
                    snippetContext = llamaClient.summarizeInternalContext(
                            "SNIPPET-SPECIFIC CONTEXT", snippetContext, limits.getMaxContextSplitDepth());
                } else {
                    throw cle;
                }
            }
        }
    }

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
        Set<String> queryTokens = extractSearchTokens((inspectReason == null ? "" : inspectReason) + " " + (planGuidance == null ? "" : planGuidance));

        List<Path> prioritized = new ArrayList<>();
        List<Path> remaining = new ArrayList<>();
        for (Path sumPath : otherSummaries) {
            String stem = sumPath.getFileName().toString().replaceAll("(?i)\\.summary$", "").toLowerCase(Locale.ROOT);
            if (stem.equals(excludeStem)) continue;
            String textLower = Files.readString(sumPath).toLowerCase(Locale.ROOT);
            int hits = 0;
            for (String tok : queryTokens) {
                if (textLower.contains(tok)) hits++;
            }
            if (hits > 0) {
                prioritized.add(sumPath);
            } else {
                remaining.add(sumPath);
            }
        }

        StringBuilder crossFileFindings = new StringBuilder();
        scanSummaryListForFallback(prioritized, approvedUnderstanding, relevantItemsManifest, planGuidance, inspectReason, crossFileFindings);

        if (crossFileFindings.isEmpty() && !remaining.isEmpty()) {
            scanSummaryListForFallback(remaining, approvedUnderstanding, relevantItemsManifest, planGuidance, inspectReason, crossFileFindings);
        }

        return crossFileFindings.isEmpty()
                ? "Cross-file summary check found no additional relevant entries."
                : "Cross-file summary findings:\n" + crossFileFindings.toString().trim();
    }

    private void scanSummaryListForFallback(
            List<Path> summaryPaths,
            String approvedUnderstanding,
            String relevantItemsManifest,
            String planGuidance,
            String inspectReason,
            StringBuilder crossFileFindings) throws IOException {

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

        for (Path sumPath : summaryPaths) {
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

            if (fullText.length() <= chunkBudget) {
                String findings = callDetailSummaryExtractWithRecovery(detailSysPrompt, brief, sumPath.getFileName().toString(), fullText, 0);
                if (!findings.isBlank()) {
                    crossFileFindings.append("[").append(parsed.sourceFileName()).append("]\n")
                                     .append(findings).append("\n");
                }
                continue;
            }

            Set<String> matchedClasses = triageFallbackOverviewWithRecovery(
                    overviewSysPrompt, brief, parsed.fileHeader(), parsed.topEnumBlocks(), parsed.classes(), 0);
            if (matchedClasses.isEmpty()) {
                continue;
            }

            boolean checkAll = matchedClasses.contains("ALL");
            List<SummarizerEngine.ParsedSummaryClass> matchingClasses = new ArrayList<>();
            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                if (checkAll || matchedClasses.contains(cls.name().toLowerCase(Locale.ROOT))) {
                    matchingClasses.add(cls);
                }
            }

            List<String> memberChunks = SummarizerEngine.chunkFlaggedClassesMembersOnly(
                    parsed.fileHeader(), matchingClasses, chunkBudget);
            for (String mc : memberChunks) {
                String findings = callDetailSummaryExtractWithRecovery(detailSysPrompt, brief, parsed.sourceFileName(), mc, 0);
                if (!findings.isBlank()) {
                    crossFileFindings.append("[").append(parsed.sourceFileName()).append("]\n")
                                     .append(findings).append("\n");
                }
            }
        }
    }

    private Set<String> triageFallbackOverviewWithRecovery(
            String overviewSysPrompt,
            String brief,
            String fileHeader,
            List<String> topEnumBlocks,
            List<SummarizerEngine.ParsedSummaryClass> classes,
            int depth) {
        if (classes.isEmpty() && topEnumBlocks.isEmpty()) return Set.of();

        StringBuilder overview = new StringBuilder(fileHeader).append("\n\n");
        for (String eb : topEnumBlocks) {
            overview.append(eb).append("\n\n");
        }
        for (SummarizerEngine.ParsedSummaryClass cls : classes) {
            overview.append(cls.headerAndSummary()).append("\n\n");
        }

        try {
            String ovResp = llamaClient.chatCompletion(
                    overviewSysPrompt,
                    "=== SNIPPET-SPECIFIC CONTEXT ===\n" + brief + "\n\n=== SUMMARY OVERVIEW ===\n" + overview.toString().trim());
            String relField = extractField(ovResp, "RELEVANT_CLASSES:");
            if (relField.isBlank() || relField.equalsIgnoreCase("NONE")) {
                return Set.of();
            }
            Set<String> result = new LinkedHashSet<>();
            if (relField.equalsIgnoreCase("ALL")) {
                result.add("ALL");
                return result;
            }
            for (String part : relField.split(",")) {
                if (!part.trim().isEmpty()) result.add(part.trim().toLowerCase(Locale.ROOT));
            }
            return result;
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            if (classes.size() >= 2) {
                int mid = classes.size() / 2;
                Set<String> merged = new LinkedHashSet<>();
                merged.addAll(triageFallbackOverviewWithRecovery(overviewSysPrompt, brief, fileHeader, topEnumBlocks, classes.subList(0, mid), depth + 1));
                merged.addAll(triageFallbackOverviewWithRecovery(overviewSysPrompt, brief, fileHeader, List.of(), classes.subList(mid, classes.size()), depth + 1));
                return merged;
            }
            Set<String> fallback = new LinkedHashSet<>();
            for (SummarizerEngine.ParsedSummaryClass cls : classes) {
                fallback.add(cls.name().toLowerCase(Locale.ROOT));
            }
            return fallback;
        }
    }

    private String callDetailSummaryExtractWithRecovery(
            String detailSysPrompt,
            String brief,
            String label,
            String summaryText,
            int depth) {
        String userPrompt = "=== SNIPPET-SPECIFIC CONTEXT ===\n" + brief
                + "\n\n=== SUMMARY SECTION (" + label + ") ===\n" + summaryText;
        try {
            String resp = llamaClient.chatCompletion(detailSysPrompt, userPrompt);
            String findings = extractBlockAfter(resp, "FINDINGS:");
            if (findings.isBlank() || findings.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                return "";
            }
            return findings.trim();
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            List<String> halves = splitTextInHalfLossless(summaryText);
            if (halves.size() < 2) {
                String condensedBrief = llamaClient.summarizeInternalContext(
                        "SNIPPET-SPECIFIC CONTEXT", brief, limits.getMaxContextSplitDepth());
                return callDetailSummaryExtractWithRecovery(detailSysPrompt, condensedBrief, label, summaryText, depth + 1);
            }
            String left = callDetailSummaryExtractWithRecovery(detailSysPrompt, brief, label + " [1/2]", halves.get(0), depth + 1);
            String right = callDetailSummaryExtractWithRecovery(detailSysPrompt, brief, label + " [2/2]", halves.get(1), depth + 1);
            return (left + "\n" + right).trim();
        }
    }

    private Set<String> extractSearchTokens(String text) {
        Set<String> tokens = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return tokens;
        Set<String> stopWords = Set.of(
                "the", "and", "for", "that", "this", "with", "from", "into", "where", "which", "need",
                "find", "check", "exact", "line", "lines", "file", "method", "class", "code", "anchor", "what"
        );
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{2,}").matcher(text);
        while (m.find()) {
            String tok = m.group().toLowerCase(Locale.ROOT);
            if (!stopWords.contains(tok)) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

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

    private String verifyPlanAppliesGuidanceWithRecovery(String planGuidance, String rawTargetsBlock, int depth) {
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

        try {
            String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt,limits.getMaxTokens());
            String met = extractField(response, "GUIDANCE_MET:").toUpperCase(Locale.ROOT);
            if (met.contains("YES") && !met.contains("NO")) {
                return "";
            }
            String missing = extractBlockAfter(response, "MISSING:");
            return (missing.isBlank() || missing.equalsIgnoreCase("NONE"))
                    ? "TARGETS_TO_MODIFY did not apply: " + planGuidance
                    : missing;
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= limits.getMaxContextSplitDepth()) {
                throw cle;
            }
            if (planGuidance.length() >= rawTargetsBlock.length()) {
                List<String> halves = splitTextInHalfLossless(planGuidance);
                if (halves.size() == 2) {
                    String m1 = verifyPlanAppliesGuidanceWithRecovery(halves.get(0), rawTargetsBlock, depth + 1);
                    String m2 = verifyPlanAppliesGuidanceWithRecovery(halves.get(1), rawTargetsBlock, depth + 1);
                    return (m1 + "\n" + m2).trim();
                }
            } else {
                List<String> halves = splitTextInHalfLossless(rawTargetsBlock);
                if (halves.size() == 2) {
                    String m1 = verifyPlanAppliesGuidanceWithRecovery(planGuidance, halves.get(0), depth + 1);
                    if (m1.isBlank()) return "";
                    String m2 = verifyPlanAppliesGuidanceWithRecovery(planGuidance, halves.get(1), depth + 1);
                    if (m2.isBlank()) return "";
                    return m1.length() <= m2.length() ? m1 : m2;
                }
            }
            throw cle;
        }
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

    private String combineCsvNames(String a, String b) {
        Set<String> unique = new LinkedHashSet<>();
        for (String src : List.of(a == null ? "" : a, b == null ? "" : b)) {
            for (String part : src.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !trimmed.equalsIgnoreCase("NONE")) {
                    unique.add(trimmed);
                }
            }
        }
        return String.join(", ", unique);
    }

    private String extractRelevantItemsForFile(String manifest, String fileName) {
        if (manifest == null || manifest.isBlank()) return "(None listed)";
        String targetLower = ensureCsExtension(fileName.trim()).toLowerCase(Locale.ROOT);
        Pattern filePat = Pattern.compile("(?i)FILE:\\s*([^|]+)");
        Set<String> uniqueLines = new LinkedHashSet<>();
        for (String line : manifest.split("\\r?\\n")) {
            String trimmed = line.trim();
            Matcher m = filePat.matcher(trimmed);
            if (m.find()) {
                String entryFile = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
                if (entryFile.equals(targetLower)) {
                    uniqueLines.add(trimmed);
                }
            }
        }
        return uniqueLines.isEmpty() ? "(None listed)" : String.join("\n", uniqueLines);
    }

    public static List<DiffAndPatchManager.PlanStep> parseTargetManifest(String rawTargets) {
        List<DiffAndPatchManager.PlanStep> rawList = new ArrayList<>();
        if (rawTargets == null || rawTargets.isBlank()) return rawList;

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

                String file = ensureCsExtension(m.group(2).trim());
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

        List<DiffAndPatchManager.PlanStep> folded = new ArrayList<>();
        for (DiffAndPatchManager.PlanStep candidate : merged) {
            if (candidate.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE
                    || candidate.actionType == DiffAndPatchManager.ActionType.INSERT_AFTER) {
                int enclosingIdx = -1;
                for (int i = 0; i < folded.size(); i++) {
                    DiffAndPatchManager.PlanStep mStep = folded.get(i);
                    if (mStep.actionType == DiffAndPatchManager.ActionType.MODIFY && mStep.file.equals(candidate.file)) {
                        boolean insideBefore = candidate.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE
                                && candidate.startLine > mStep.startLine && candidate.startLine <= mStep.endLine;
                        boolean insideAfter = candidate.actionType == DiffAndPatchManager.ActionType.INSERT_AFTER
                                && candidate.endLine >= mStep.startLine && candidate.endLine < mStep.endLine;
                        if (insideBefore || insideAfter) {
                            enclosingIdx = i;
                            break;
                        }
                    }
                }
                if (enclosingIdx != -1) {
                    DiffAndPatchManager.PlanStep mStep = folded.get(enclosingIdx);
                    String placement = candidate.actionType == DiffAndPatchManager.ActionType.INSERT_BEFORE
                            ? "before line " + candidate.startLine
                            : "after line " + candidate.endLine;
                    String combinedGoal = mStep.conceptualChange.contains(candidate.conceptualChange)
                            ? mStep.conceptualChange
                            : mStep.conceptualChange + " | Also insert " + placement + " (" + candidate.targetName + "): " + candidate.conceptualChange;
                    folded.set(enclosingIdx, new DiffAndPatchManager.PlanStep(
                            0, DiffAndPatchManager.ActionType.MODIFY, mStep.file, mStep.targetName, mStep.startLine, mStep.endLine, combinedGoal));
                    continue;
                }
            }
            folded.add(candidate);
        }

        List<DiffAndPatchManager.PlanStep> deduped = new ArrayList<>();
        Map<String, Integer> seenStepIndex = new HashMap<>();
        for (DiffAndPatchManager.PlanStep s : folded) {
            String key = s.actionType + "|" + s.file.toLowerCase(Locale.ROOT) + "|"
                    + s.startLine + "-" + s.endLine + "|" + s.targetName.toLowerCase(Locale.ROOT);
            Integer existingIdx = seenStepIndex.get(key);
            if (existingIdx == null) {
                seenStepIndex.put(key, deduped.size());
                deduped.add(s);
            } else {
                DiffAndPatchManager.PlanStep prev = deduped.get(existingIdx);
                if (!prev.conceptualChange.equalsIgnoreCase(s.conceptualChange)
                        && !prev.conceptualChange.contains(s.conceptualChange)) {
                    String mergedGoal = prev.conceptualChange + " | Also: " + s.conceptualChange;
                    deduped.set(existingIdx, new DiffAndPatchManager.PlanStep(
                            0, prev.actionType, prev.file, prev.targetName, prev.startLine, prev.endLine, mergedGoal));
                }
            }
        }

        List<DiffAndPatchManager.PlanStep> numbered = new ArrayList<>();
        for (int i = 0; i < deduped.size(); i++) {
            DiffAndPatchManager.PlanStep s = deduped.get(i);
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