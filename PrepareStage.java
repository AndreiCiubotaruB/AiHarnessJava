import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class PrepareStage extends AbstractWorkflowStage<PrepareStage.Input, String> {

    public record Input(PromptLedger ledger) {}

    private record WorkspaceSummaryIndex(
            Map<String, Path> lowerFileToSummary,
            Map<String, String> lowerFileToCanonicalName,
            Map<String, Set<String>> lowerSymbolToCanonicalFiles,
            Map<String, SummarizerEngine.ParsedSummaryFile> lowerFileToParsed) {}

    private record TriageResult(
            boolean allRelevant,
            Set<String> detailedClassNames,
            Set<String> summaryOnlyClassNames,
            Set<String> relevantEnumNames) {}

    private record MemberScanResult(Set<String> items, Set<String> referencedNames) {}

    private static final Pattern EXPLICIT_CS_PATTERN = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_.-]*\\.cs)\\b", Pattern.CASE_INSENSITIVE);

    private static final Set<String> BUILTIN_IGNORED_TYPES = Set.of(
            "object", "string", "int", "int32", "int64", "long", "float", "double", "decimal", "bool", "boolean",
            "byte", "char", "void", "var", "dynamic", "list", "dictionary", "hashset", "ienumerable", "array",
            "task", "action", "func", "eventargs", "eventhandler", "exception", "datetime", "timespan", "guid",
            "form", "control", "button", "label", "textbox", "panel", "picturebox", "combobox", "checkbox",
            "radiobutton", "groupbox", "tabcontrol", "tabpage", "datagridview", "listview", "treeview",
            "point", "size", "rectangle", "color", "font", "graphics", "bitmap", "image", "icon",
            "system", "windows", "forms", "drawing", "componentmodel", "icontainer", "container", "none"
    );

    private int activeMaxSummaryChunkChars;

    public PrepareStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
        this.activeMaxSummaryChunkChars = limits.getMaxSummaryChunkChars();
    }

    @Override
    public int getStageNumber() {
        return 2;
    }

    @Override
    public String getStageName() {
        return "Prepare Stage";
    }

    @Override
    protected String runStageLogic(Input input) throws IOException {
        PromptLedger ledger = input.ledger();
        Path summaryDir = workspaceDir.resolve("SummarizedCS");
        if (!Files.exists(summaryDir)) {
            throw new IllegalStateException("SummarizedCS folder not found. Run summarizer first.");
        }

        WorkspaceSummaryIndex index = buildWorkspaceSummaryIndex(summaryDir);
        String contextRelevantItems = "";

        while (true) {
            System.out.println("\n--- STAGE 2: PREPARE ---");

            String combinedPromptText = ledger.getPrepareUnderstandingSlice()
                    + (ledger.getMergedPrepareGuidance().isBlank() ? "" : "\n" + ledger.getMergedPrepareGuidance());

            Set<String> missingSummaries = new LinkedHashSet<>();
            Set<String> seedFiles = detectMentionedFilesNoLlm(combinedPromptText, index, missingSummaries);

            ArrayDeque<String> queue = new ArrayDeque<>();
            Set<String> visitedFiles = new HashSet<>();

            if (!seedFiles.isEmpty()) {
                System.out.println("[Prepare] Detected specific mentioned file(s) (no-LLM): " + seedFiles);
                System.out.println("[Prepare] Scanning mentioned file(s) first; other files will only be checked if referenced.");
                queue.addAll(seedFiles);
            } else {
                System.out.println("[Prepare] No specific files mentioned. Scanning all workspace summaries...");
                queue.addAll(index.lowerFileToCanonicalName().values());
            }

            StringBuilder aggregatedRelevantItems = new StringBuilder();
            Set<String> globalItemKeys = new HashSet<>();

            while (!queue.isEmpty()) {
                String canonicalFile = queue.poll();
                String lowerKey = canonicalFile.toLowerCase(Locale.ROOT);
                if (!visitedFiles.add(lowerKey)) {
                    continue;
                }

                boolean isSeedFile = seedFiles.stream().anyMatch(s -> s.equalsIgnoreCase(canonicalFile));
                int itemsBeforeFile = globalItemKeys.size();

                Path sumPath = index.lowerFileToSummary().get(lowerKey);
                SummarizerEngine.ParsedSummaryFile parsed = index.lowerFileToParsed().get(lowerKey);
                if (sumPath == null || parsed == null) {
                    missingSummaries.add(canonicalFile);
                    continue;
                }

                String fullSummaryText = Files.readString(sumPath).trim();
                Set<String> discoveredReferences = new LinkedHashSet<>();

                if (fullSummaryText.length() <= activeMaxSummaryChunkChars) {
                    System.out.printf("%n[Prepare] Full summary for %s fits in budget (%d <= %d chars). Skipping triage and scanning in one pass...%n",
                            canonicalFile, fullSummaryText.length(), activeMaxSummaryChunkChars);

                    MemberScanResult wholeRes = scanClassChunkWithRecovery(
                            ledger, contextRelevantItems, canonicalFile, "ALL", fullSummaryText, 0);

                    for (String item : wholeRes.items()) {
                        if (globalItemKeys.add(extractItemKey(item))) {
                            aggregatedRelevantItems.append(item).append("\n");
                        }
                    }
                    discoveredReferences.addAll(wholeRes.referencedNames());
                    if (isSeedFile || globalItemKeys.size() > itemsBeforeFile) {
                        enqueueReferencedFiles(discoveredReferences, index, visitedFiles, queue, missingSummaries, canonicalFile);
                    }
                    continue;
                }

                System.out.printf("%n[Prepare] Evaluating %s (%d > %d chars; Phase 1: Class/Enum summary triage)...%n",
                        canonicalFile, fullSummaryText.length(), activeMaxSummaryChunkChars);
                String baseContext = ledger.buildPrepareContext(contextRelevantItems, ledger.getMergedPrepareGuidance());

                TriageResult triage = triageFileSummariesWithRecovery(
                        baseContext, parsed.fileHeader(), parsed.topEnumBlocks(), parsed.classes(), 0);
                if (!triage.allRelevant()
                        && triage.detailedClassNames().isEmpty()
                        && triage.summaryOnlyClassNames().isEmpty()
                        && triage.relevantEnumNames().isEmpty()) {
                    System.out.printf("  -> [Skipped] No class or enum in %s appears related.%n", canonicalFile);
                    continue;
                }

                for (int eIdx = 0; eIdx < parsed.topEnumBlocks().size(); eIdx++) {
                    String enumName = parsed.topEnumNames().get(eIdx);
                    if (triage.allRelevant() || containsIgnoreCase(triage.relevantEnumNames(), enumName)) {
                        String enumBlock = parsed.topEnumBlocks().get(eIdx);
                        Matcher em = Pattern.compile("\\[ENUM\\]\\s+(\\S+)\\s+\\[Lines\\s+(\\d+)-(\\d+)\\]").matcher(enumBlock);
                        if (em.find()) {
                            String entry = String.format("- FILE: %s | TYPE: ENUM | NAME: %s | LINES: %s-%s | SUMMARY_EXCERPT: %s",
                                    canonicalFile, em.group(1), em.group(2), em.group(3),
                                    enumBlock.replaceAll("\\s+", " "));
                            if (globalItemKeys.add(extractItemKey(entry))) {
                                aggregatedRelevantItems.append(entry).append("\n");
                            }
                        }
                    }
                }

                List<SummarizerEngine.ParsedSummaryClass> classesNeedingDetail = new ArrayList<>();
                for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                    boolean needsSummaryOnly = containsIgnoreCase(triage.summaryOnlyClassNames(), cls.name())
                            && !containsIgnoreCase(triage.detailedClassNames(), cls.name());
                    boolean needsDetail = triage.allRelevant()
                            || containsIgnoreCase(triage.detailedClassNames(), cls.name());

                    if (needsSummaryOnly) {
                        System.out.printf("  -> [Class Summary Only] %s [%s Lines %d-%d]%n",
                                cls.name(), cls.type(), cls.startLine(), cls.endLine());
                        String entry = String.format("- FILE: %s | TYPE: %s | NAME: %s | LINES: %d-%d | SUMMARY_EXCERPT: %s",
                                canonicalFile, cls.type(), cls.name(), cls.startLine(), cls.endLine(), cls.summaryText());
                        if (globalItemKeys.add(extractItemKey(entry))) {
                            aggregatedRelevantItems.append(entry).append("\n");
                        }
                    } else if (needsDetail) {
                        classesNeedingDetail.add(cls);
                    }
                }

                if (!classesNeedingDetail.isEmpty()) {
                    List<String> memberChunks = SummarizerEngine.chunkFlaggedClassesMembersOnly(
                            parsed.fileHeader(), classesNeedingDetail, activeMaxSummaryChunkChars);

                    for (int c = 0; c < memberChunks.size(); c++) {
                        System.out.printf("  -> [Phase 2: Members Batch %d/%d] %s (%d flagged class(es))...%n",
                                c + 1, memberChunks.size(), canonicalFile, classesNeedingDetail.size());
                        MemberScanResult scanRes = scanClassChunkWithRecovery(
                                ledger, contextRelevantItems, canonicalFile, "FlaggedMembers", memberChunks.get(c), 0);

                        for (String item : scanRes.items()) {
                            if (globalItemKeys.add(extractItemKey(item))) {
                                aggregatedRelevantItems.append(item).append("\n");
                            }
                        }
                        discoveredReferences.addAll(scanRes.referencedNames());
                    }
                }

                if (isSeedFile || globalItemKeys.size() > itemsBeforeFile) {
                    enqueueReferencedFiles(discoveredReferences, index, visitedFiles, queue, missingSummaries, canonicalFile);
                }
            }

            String rawScannedManifest = aggregatedRelevantItems.toString().trim();
            String combinedManifest = contextRelevantItems.isBlank()
                    ? rawScannedManifest
                    : reconcileRelevantItemsWithGuidance(
                            ledger.getPrepareUnderstandingSlice(),
                            contextRelevantItems,
                            rawScannedManifest,
                            ledger.getMergedPrepareGuidance(),
                            0
                    );

            String cleanedManifest = filterRedundantClassSpans(combinedManifest);
            String finalManifest = enrichManifestWithShortSnippets(cleanedManifest);

            InteractionController.printDelimiter();
            System.out.println("[Prepare Complete]");
            System.out.println("Relevant Items Found:\n" + (finalManifest.isEmpty() ? "(None)" : finalManifest));

            if (!missingSummaries.isEmpty()) {
                System.out.println("\n[Notice - No Summary File Found]");
                System.out.println("The following mentioned or referenced file(s)/type(s) have no .summary file in SummarizedCS");
                System.out.println("(they may be external libraries, plugins, or unsummarized files):");
                for (String missing : missingSummaries) {
                    System.out.println("  - " + missing);
                }
            }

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
                        String merged = mergePrepareGuidanceWithRecovery(existingGuidance, decision.guidanceText(), 0);
                        ledger.setMergedPrepareGuidance(merged);
                    }
                }
            }
        }
    }

    private String reconcileRelevantItemsWithGuidance(
            String prepareUnderstanding,
            String previousItems,
            String newlyScannedItems,
            String guidance,
            int depth) {

        String prev = previousItems == null ? "" : previousItems.trim();
        String scanned = newlyScannedItems == null ? "" : newlyScannedItems.trim();

        if (prev.isBlank()) {
            return scanned;
        }
        if (guidance == null || guidance.isBlank()) {
            return mergeItemLinesDeduplicated(prev, scanned);
        }

        String sysPrompt = """
            Produce the final consolidated RELEVANT_ITEMS list by combining PREVIOUS RELEVANT ITEMS and NEWLY SCANNED ITEMS according to GUIDANCE FOR RELEVANT ITEMS LIST.
            Rules:
            - If GUIDANCE asks to ADD or ALSO INCLUDE items (without asking to remove previous ones), KEEP all items from PREVIOUS RELEVANT ITEMS and ADD the new items from NEWLY SCANNED ITEMS.
            - If GUIDANCE asks to KEEP ONLY a subset of previous items, REMOVE/EXCLUDE specific items, or REPLACE the list, filter PREVIOUS RELEVANT ITEMS accordingly and include the matching items from NEWLY SCANNED ITEMS.
            - Preserve the exact '- FILE: ... | TYPE: ... | NAME: ... | LINES: ... | SUMMARY_EXCERPT: ...' formatting of every retained item without altering line numbers or names.
            - Deduplicate identical entries.
            Output strictly in this format:
            THOUGHT: <concise reasoning on which previous items are kept/filtered and which new items are added>
            STAGE_ACTION: FINAL_OUTPUT
            RELEVANT_ITEMS:
            <final consolidated '- FILE: ...' lines, or NONE>
            """;

        String userPrompt = "=== APPROVED UNDERSTANDING ===\n" + prepareUnderstanding
                + "\n\n=== GUIDANCE FOR RELEVANT ITEMS LIST ===\n" + guidance
                + "\n\n=== PREVIOUS RELEVANT ITEMS ===\n" + prev
                + "\n\n=== NEWLY SCANNED ITEMS ===\n" + (scanned.isBlank() ? "(None)" : scanned);

        try {
            String response = thinkLoop.executeLoop(sysPrompt, userPrompt, 1, getActiveMaxContextSplitDepth());
            String block = extractBlockAfter(response, "RELEVANT_ITEMS:");
            if (block.isBlank()) {
                return mergeItemLinesDeduplicated(prev, scanned);
            }
            if (block.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
                return "";
            }
            StringBuilder validLines = new StringBuilder();
            for (String line : block.split("\\r?\\n")) {
                String t = line.trim();
                if (t.startsWith("- FILE:")) {
                    validLines.append(t).append("\n");
                }
            }
            return validLines.isEmpty()
                    ? mergeItemLinesDeduplicated(prev, scanned)
                    : validLines.toString().trim();
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()) {
                throw cle;
            }
            if (prev.length() >= scanned.length() && prev.contains("\n")) {
                List<String> prevHalves = splitTextInHalfLossless(prev);
                if (prevHalves.size() == 2) {
                    System.out.printf("  [Stage 2 Split Recovery] Splitting previous items during reconciliation (depth %d)...%n", depth + 1);
                    String left = reconcileRelevantItemsWithGuidance(prepareUnderstanding, prevHalves.get(0), scanned, guidance, depth + 1);
                    String right = reconcileRelevantItemsWithGuidance(prepareUnderstanding, prevHalves.get(1), "", guidance, depth + 1);
                    return mergeItemLinesDeduplicated(left, right);
                }
            }
            if (scanned.contains("\n")) {
                List<String> scanHalves = splitTextInHalfLossless(scanned);
                if (scanHalves.size() == 2) {
                    System.out.printf("  [Stage 2 Split Recovery] Splitting newly scanned items during reconciliation (depth %d)...%n", depth + 1);
                    String afterLeft = reconcileRelevantItemsWithGuidance(prepareUnderstanding, prev, scanHalves.get(0), guidance, depth + 1);
                    return reconcileRelevantItemsWithGuidance(prepareUnderstanding, afterLeft, scanHalves.get(1), guidance, depth + 1);
                }
            }
            throw cle;
        }
    }

    private String mergeItemLinesDeduplicated(String firstList, String secondList) {
        Set<String> seenKeys = new HashSet<>();
        StringBuilder merged = new StringBuilder();
        for (String block : List.of(firstList == null ? "" : firstList, secondList == null ? "" : secondList)) {
            for (String line : block.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("- FILE:")) continue;
                if (seenKeys.add(extractItemKey(t))) {
                    merged.append(t).append("\n");
                }
            }
        }
        return merged.toString().trim();
    }

    private TriageResult triageFileSummariesWithRecovery(
            String baseContext,
            String fileHeader,
            List<String> topEnumBlocks,
            List<SummarizerEngine.ParsedSummaryClass> classes,
            int depth) {
        if (classes.isEmpty() && topEnumBlocks.isEmpty()) {
            return new TriageResult(false, Set.of(), Set.of(), Set.of());
        }

        StringBuilder overview = new StringBuilder();
        overview.append(fileHeader).append("\n\n");
        for (String eb : topEnumBlocks) {
            String firstLine = eb.split("\\r?\\n", 2)[0];
            overview.append(firstLine).append("\n");
        }
        for (SummarizerEngine.ParsedSummaryClass cls : classes) {
            overview.append(cls.headerAndSummary()).append("\n");
            if (!cls.nestedSymbolNames().isEmpty()) {
                overview.append("NESTED TYPES: ").append(String.join(", ", cls.nestedSymbolNames())).append("\n");
            }
            overview.append("\n");
        }

        String sysPrompt = """
            Decide which classes or enums in this file summary overview are even REMOTELY related to the APPROVED UNDERSTANDING (and any GUIDANCE).
            - Err on the side of inclusion: if a class might be modified, referenced, or hold controls/helpers needed, include it under INSPECT_MEMBERS.
            - If only a class's high-level role/summary is needed without inspecting its internal members, list it under SUMMARY_ONLY.
            Output strictly in this format:
            INSPECT_MEMBERS: <comma-separated class names, ALL, or NONE>
            SUMMARY_ONLY: <comma-separated class names, or NONE>
            RELEVANT_ENUMS: <comma-separated top-level enum names, or NONE>
            """;

        String userPrompt = baseContext + "\n\n=== FILE CLASS/ENUM SUMMARY OVERVIEW ===\n" + overview.toString().trim();
        try {
            String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt, Math.min(1024, limits.getMaxTokens()));
            String inspectField = extractField(response, "INSPECT_MEMBERS:");
            String summaryOnlyField = extractField(response, "SUMMARY_ONLY:");
            String enumField = extractField(response, "RELEVANT_ENUMS:");

            boolean allRel = inspectField.equalsIgnoreCase("ALL");
            Set<String> detailed = parseCsvNames(inspectField);
            Set<String> summaryOnly = parseCsvNames(summaryOnlyField);
            Set<String> enums = parseCsvNames(enumField);

            if (inspectField.isBlank() && summaryOnlyField.isBlank() && enumField.isBlank()) {
                return new TriageResult(true, Set.of(), Set.of(), Set.of());
            }
            return new TriageResult(allRel, detailed, summaryOnly, enums);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()) {
                throw cle;
            }
            if (classes.size() >= 2) {
                int mid = classes.size() / 2;
                System.out.printf("  [Stage 2 Split Recovery] Splitting class overview triage into 2 halves (depth %d)...%n", depth + 1);
                TriageResult left = triageFileSummariesWithRecovery(
                        baseContext, fileHeader, topEnumBlocks, classes.subList(0, mid), depth + 1);
                TriageResult right = triageFileSummariesWithRecovery(
                        baseContext, fileHeader, List.of(), classes.subList(mid, classes.size()), depth + 1);
                return unionTriageResults(left, right, classes.subList(0, mid), classes.subList(mid, classes.size()));
            }
            if (topEnumBlocks.size() >= 2) {
                int mid = topEnumBlocks.size() / 2;
                System.out.printf("  [Stage 2 Split Recovery] Splitting enum overview triage into 2 halves (depth %d)...%n", depth + 1);
                TriageResult left = triageFileSummariesWithRecovery(
                        baseContext, fileHeader, topEnumBlocks.subList(0, mid), classes, depth + 1);
                TriageResult right = triageFileSummariesWithRecovery(
                        baseContext, fileHeader, topEnumBlocks.subList(mid, topEnumBlocks.size()), List.of(), depth + 1);
                return unionTriageResults(left, right, classes, List.of());
            }
            Set<String> forcedClasses = new LinkedHashSet<>();
            for (SummarizerEngine.ParsedSummaryClass cls : classes) {
                forcedClasses.add(cls.name());
            }
            Set<String> forcedEnums = new LinkedHashSet<>();
            for (String eb : topEnumBlocks) {
                Matcher em = Pattern.compile("\\[ENUM\\]\\s+(\\S+)").matcher(eb);
                if (em.find()) forcedEnums.add(em.group(1).trim());
            }
            return new TriageResult(false, forcedClasses, Set.of(), forcedEnums);
        }
    }

    private TriageResult unionTriageResults(
            TriageResult left,
            TriageResult right,
            List<SummarizerEngine.ParsedSummaryClass> leftClasses,
            List<SummarizerEngine.ParsedSummaryClass> rightClasses) {
        Set<String> detailed = new LinkedHashSet<>();
        Set<String> summaryOnly = new LinkedHashSet<>();
        Set<String> enums = new LinkedHashSet<>();

        if (left.allRelevant()) {
            for (SummarizerEngine.ParsedSummaryClass c : leftClasses) detailed.add(c.name());
        } else {
            detailed.addAll(left.detailedClassNames());
            summaryOnly.addAll(left.summaryOnlyClassNames());
        }
        if (right.allRelevant()) {
            for (SummarizerEngine.ParsedSummaryClass c : rightClasses) detailed.add(c.name());
        } else {
            detailed.addAll(right.detailedClassNames());
            summaryOnly.addAll(right.summaryOnlyClassNames());
        }
        enums.addAll(left.relevantEnumNames());
        enums.addAll(right.relevantEnumNames());
        return new TriageResult(left.allRelevant() && right.allRelevant(), detailed, summaryOnly, enums);
    }

    @Override
    protected String handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.activeMaxSummaryChunkChars = Math.max(1, limits.getMaxSummaryChunkChars() >> splitDepth);
        System.out.printf("  [Stage 2 Split Recovery] Reduced max summary chunk size to %d chars.%n", activeMaxSummaryChunkChars);
        return runStageLogic(input);
    }

    private WorkspaceSummaryIndex buildWorkspaceSummaryIndex(Path summaryDir) throws IOException {
        Map<String, Path> lowerFileToSummary = new LinkedHashMap<>();
        Map<String, String> lowerFileToCanonicalName = new LinkedHashMap<>();
        Map<String, Set<String>> lowerSymbolToFiles = new LinkedHashMap<>();
        Map<String, SummarizerEngine.ParsedSummaryFile> lowerFileToParsed = new LinkedHashMap<>();

        List<Path> summaryFiles;
        try (Stream<Path> s = Files.list(summaryDir)) {
            summaryFiles = s.filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".summary")).sorted().toList();
        }

        for (Path sumFile : summaryFiles) {
            SummarizerEngine.ParsedSummaryFile parsed = SummarizerEngine.parseSummaryFile(sumFile);
            String canonical = parsed.sourceFileName();
            String lower = canonical.toLowerCase(Locale.ROOT);

            lowerFileToSummary.put(lower, sumFile);
            lowerFileToCanonicalName.put(lower, canonical);
            lowerFileToParsed.put(lower, parsed);

            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                lowerSymbolToFiles.computeIfAbsent(cls.name().toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(canonical);
                for (String nestedSym : cls.nestedSymbolNames()) {
                    lowerSymbolToFiles.computeIfAbsent(nestedSym.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(canonical);
                }
            }
            for (String enumName : parsed.topEnumNames()) {
                lowerSymbolToFiles.computeIfAbsent(enumName.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(canonical);
            }
        }

        return new WorkspaceSummaryIndex(lowerFileToSummary, lowerFileToCanonicalName, lowerSymbolToFiles, lowerFileToParsed);
    }

    private Set<String> detectMentionedFilesNoLlm(
            String text,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries) {

        Set<String> matchedFiles = new LinkedHashSet<>();
        if (text == null || text.isBlank()) return matchedFiles;

        StringBuilder textWithoutExplicitCs = new StringBuilder();
        Matcher m = EXPLICIT_CS_PATTERN.matcher(text);
        int lastEnd = 0;
        while (m.find()) {
            textWithoutExplicitCs.append(text, lastEnd, m.start()).append(" ");
            lastEnd = m.end();

            String rawFile = m.group(1).trim();
            String lower = rawFile.toLowerCase(Locale.ROOT);
            if (index.lowerFileToCanonicalName().containsKey(lower)) {
                matchedFiles.add(index.lowerFileToCanonicalName().get(lower));
            } else {
                missingSummaries.add(rawFile);
            }
        }
        textWithoutExplicitCs.append(text.substring(lastEnd));

        String remaining = textWithoutExplicitCs.toString();
        for (var entry : index.lowerSymbolToCanonicalFiles().entrySet()) {
            String sym = entry.getKey();
            if (sym.length() < 3) continue;
            Pattern wordPat = Pattern.compile("(?i)(?<![A-Za-z0-9_])" + Pattern.quote(sym) + "(?![A-Za-z0-9_])");
            if (wordPat.matcher(remaining).find()) {
                matchedFiles.addAll(entry.getValue());
            }
        }

        return matchedFiles;
    }

    private MemberScanResult scanClassChunkWithRecovery(
            PromptLedger ledger,
            String contextRelevantItems,
            String sourceFileName,
            String className,
            String chunkText,
            int depth) {

        String baseContext = ledger.buildPrepareContext(contextRelevantItems, ledger.getMergedPrepareGuidance());
        try {
            return scanSingleClassChunk(baseContext, chunkText);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()) {
                throw cle;
            }

            List<String> chunkHalves = splitClassChunkAtMemberBoundary(chunkText);
            if (chunkHalves.size() == 2) {
                activeMaxSummaryChunkChars = Math.max(1, Math.min(activeMaxSummaryChunkChars, chunkText.length() / 2));
                System.out.printf("  [Stage 2 Split Recovery] Splitting %s::%s at member boundary into 2 halves (depth %d)...%n",
                        sourceFileName, className, depth + 1);
                Set<String> mergedItems = new LinkedHashSet<>();
                Set<String> seenKeys = new HashSet<>();
                Set<String> mergedRefs = new LinkedHashSet<>();
                for (String half : chunkHalves) {
                    MemberScanResult sub = scanClassChunkWithRecovery(ledger, contextRelevantItems, sourceFileName, className, half, depth + 1);
                    for (String item : sub.items()) {
                        if (seenKeys.add(extractItemKey(item))) mergedItems.add(item);
                    }
                    mergedRefs.addAll(sub.referencedNames());
                }
                return new MemberScanResult(mergedItems, mergedRefs);
            }

            if (contextRelevantItems != null && contextRelevantItems.contains("\n")) {
                List<String> itemHalves = splitTextInHalfLossless(contextRelevantItems);
                if (itemHalves.size() == 2) {
                    System.out.printf("  [Stage 2 Split Recovery] Splitting relevant-items context into 2 halves (depth %d)...%n",
                            depth + 1);
                    Set<String> mergedItems = new LinkedHashSet<>();
                    Set<String> seenKeys = new HashSet<>();
                    Set<String> mergedRefs = new LinkedHashSet<>();
                    for (String itemHalf : itemHalves) {
                        MemberScanResult sub = scanClassChunkWithRecovery(ledger, itemHalf, sourceFileName, className, chunkText, depth + 1);
                        for (String item : sub.items()) {
                            if (seenKeys.add(extractItemKey(item))) mergedItems.add(item);
                        }
                        mergedRefs.addAll(sub.referencedNames());
                    }
                    return new MemberScanResult(mergedItems, mergedRefs);
                }
            }

            throw cle;
        }
    }

    private MemberScanResult scanSingleClassChunk(String baseContext, String chunkText) {
        Set<String> chunkItems = new LinkedHashSet<>();
        Set<String> chunkItemKeys = new HashSet<>();
        Set<String> referencedNames = new LinkedHashSet<>();

        String sysPrompt = """
            You are analyzing a C# class summary chunk to identify ALL relevant variables, functions, enums, and line ranges for the APPROVED UNDERSTANDING in a single exhaustive pass.
            - Scan every VARIABLES, FUNCTIONS, and [ENUM] line in CURRENT CLASS SUMMARY CHUNK once and emit ALL matching items together.
            - If CURRENT RELEVANT ITEMS LIST and GUIDANCE FOR RELEVANT ITEMS LIST are present:
              * Do NOT omit previously discovered items from this chunk just because they already appear in CURRENT RELEVANT ITEMS LIST—re-emit all items from this chunk that should remain in the final list, PLUS any newly discovered items requested by the guidance.
              * Only omit a previously discovered item if GUIDANCE FOR RELEVANT ITEMS LIST explicitly excludes or replaces it.
            - Variables in summary chunks appear as a single comma-separated line with exact line numbers (e.g., VARIABLES: int _x [Line 14], string _y [Line 18]). When a variable is relevant, emit TYPE: VARIABLE with its exact name and its exact single line number (e.g., LINES: 14-14, NOT the enclosing class line range), and also select the functions that initialize, modify, or use it.
            - NEVER select .summary files; FILE must always be the exact full source .cs filename from the `=== FILE: ... ===` header (including multi-dot names like `Form1.Designer.cs` vs `Form1.cs` — never shorten to `Form1` or `Form1.cs`).
            - Do NOT select TYPE: CLASS when specific FUNCTION or VARIABLE entries exist inside it, UNLESS only the high-level class summary is needed.
            - Under REFERENCED_FILES_OR_TYPES, list ONLY other project .cs files or non-System custom classes/types referenced here that MUST also be checked to complete the task (or write NONE).
            Output strictly in this format:
            THOUGHT: <concise reasoning>
            STAGE_ACTION: FINAL_OUTPUT
            REFERENCED_FILES_OR_TYPES: <comma-separated file names or custom type names, or NONE>
            RELEVANT_ITEMS:
            - FILE: <File.cs> | TYPE: <FUNCTION|VARIABLE|ENUM|SLICE|CLASS> | NAME: <Name> | LINES: <start>-<end> | SUMMARY_EXCERPT: <summary>
            (Write NONE under RELEVANT_ITEMS if nothing in this chunk belongs in the list)
            """;

        String passPrompt = baseContext + "\n\n=== CURRENT CLASS SUMMARY CHUNK ===\n" + chunkText;
        String response = thinkLoop.executeLoop(sysPrompt, passPrompt, 1, getActiveMaxContextSplitDepth());

        String refField = extractField(response, "REFERENCED_FILES_OR_TYPES:");
        referencedNames.addAll(parseCsvNames(refField));

        String itemsBlock = extractBlockAfter(response, "RELEVANT_ITEMS:");
        if (!itemsBlock.isBlank() && !itemsBlock.trim().toUpperCase(Locale.ROOT).startsWith("NONE")) {
            for (String line : itemsBlock.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.startsWith("- FILE:")) continue;
                String key = extractItemKey(trimmed);
                if (chunkItemKeys.add(key)) {
                    chunkItems.add(trimmed);
                }
            }
        }

        return new MemberScanResult(chunkItems, referencedNames);
    }

    private void enqueueReferencedFiles(
            Set<String> referencedNames,
            WorkspaceSummaryIndex index,
            Set<String> visitedFiles,
            ArrayDeque<String> queue,
            Set<String> missingSummaries,
            String sourceFile) {

        for (String ref : referencedNames) {
            String cleaned = ref.replaceAll("[\"'`<>\\[\\]]", "").trim();
            if (cleaned.isEmpty()) continue;
            String lower = cleaned.toLowerCase(Locale.ROOT);
            if (BUILTIN_IGNORED_TYPES.contains(lower)) continue;

            if (lower.endsWith(".cs")) {
                if (index.lowerFileToCanonicalName().containsKey(lower)) {
                    String canonical = index.lowerFileToCanonicalName().get(lower);
                    if (!visitedFiles.contains(lower) && !queue.contains(canonical)) {
                        System.out.printf("  -> [Reference Follow] %s references %s; queuing for scan.%n", sourceFile, canonical);
                        queue.add(canonical);
                    }
                } else {
                    missingSummaries.add(cleaned + " (referenced from " + sourceFile + ")");
                }
            } else {
                boolean matched = false;
                String asCs = lower + ".cs";
                if (index.lowerFileToCanonicalName().containsKey(asCs)) {
                    String canonical = index.lowerFileToCanonicalName().get(asCs);
                    if (!visitedFiles.contains(asCs) && !queue.contains(canonical)) {
                        System.out.printf("  -> [Reference Follow] %s references %s; queuing %s.%n", sourceFile, cleaned, canonical);
                        queue.add(canonical);
                    }
                    matched = true;
                }
                if (index.lowerSymbolToCanonicalFiles().containsKey(lower)) {
                    for (String canonical : index.lowerSymbolToCanonicalFiles().get(lower)) {
                        String cLower = canonical.toLowerCase(Locale.ROOT);
                        if (!visitedFiles.contains(cLower) && !queue.contains(canonical)) {
                            System.out.printf("  -> [Reference Follow] %s references type %s; queuing %s.%n", sourceFile, cleaned, canonical);
                            queue.add(canonical);
                        }
                    }
                    matched = true;
                }
                if (!matched) {
                    missingSummaries.add(cleaned + " (referenced from " + sourceFile + ")");
                }
            }
        }
    }

    private List<String> splitClassChunkAtMemberBoundary(String chunkText) {
        String[] lines = chunkText.split("\\r?\\n");
        if (lines.length < 4) return List.of(chunkText);

        String fileHeader = lines[0].startsWith("=== FILE:") ? lines[0] + "\n\n" : "";
        int bodyStart = fileHeader.isEmpty() ? 0 : 1;
        while (bodyStart < lines.length && lines[bodyStart].isBlank()) {
            bodyStart++;
        }

        int bodyCount = lines.length - bodyStart;
        if (bodyCount < 2) return List.of(chunkText);

        int mid = bodyStart + (bodyCount / 2);
        while (mid > bodyStart + 1 && !isMemberOrSectionStart(lines[mid]) && !isClassHeaderLine(lines[mid])) {
            mid--;
        }
        if (mid <= bodyStart) {
            mid = bodyStart + (bodyCount / 2);
        }

        String activeClassHeader = "";
        if (!isClassHeaderLine(lines[mid])) {
            for (int k = mid - 1; k >= bodyStart; k--) {
                if (isClassHeaderLine(lines[k])) {
                    activeClassHeader = lines[k] + "\n";
                    break;
                }
            }
        }

        StringBuilder first = new StringBuilder(fileHeader);
        for (int i = bodyStart; i < mid; i++) first.append(lines[i]).append("\n");

        StringBuilder second = new StringBuilder(fileHeader).append(activeClassHeader);
        for (int i = mid; i < lines.length; i++) second.append(lines[i]).append("\n");

        return List.of(first.toString().trim(), second.toString().trim());
    }

    private boolean isClassHeaderLine(String line) {
        String t = line.trim();
        return t.startsWith("[CLASS]") || t.startsWith("[STRUCT]")
                || t.startsWith("[INTERFACE]") || t.startsWith("[RECORD]");
    }

    private boolean isMemberOrSectionStart(String line) {
        String t = line.trim();
        return t.startsWith("- ") || t.startsWith("[PUBLIC]") || t.startsWith("[PROTECTED]")
                || t.startsWith("[PRIVATE]") || t.startsWith("[ENUM]")
                || t.startsWith("VARIABLES:") || t.startsWith("FUNCTIONS:");
    }

    private Set<String> parseCsvNames(String raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw == null || raw.isBlank() || raw.equalsIgnoreCase("NONE") || raw.equalsIgnoreCase("ALL")) {
            return result;
        }
        for (String part : raw.split(",")) {
            String cleaned = part.trim();
            if (!cleaned.isEmpty() && !cleaned.equalsIgnoreCase("NONE")) {
                result.add(cleaned);
            }
        }
        return result;
    }

    private boolean containsIgnoreCase(Set<String> set, String target) {
        for (String s : set) {
            if (s.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private String mergePrepareGuidanceWithRecovery(String existingGuidance, String newGuidance, int depth) {
        String existing = existingGuidance == null ? "" : existingGuidance.trim();
        String incoming = newGuidance == null ? "" : newGuidance.trim();
        if (existing.isEmpty()) return incoming;
        if (incoming.isEmpty()) return existing;

        String sysPrompt = """
            Merge the EXISTING GUIDANCE and NEW GUIDANCE into one compact guidance block for finding relevant code items.
            Rules:
            - Do NOT lose any concrete requirement, file name, variable name, function name, or exclusion rule from either guidance unless the NEW GUIDANCE explicitly overrides or contradicts it.
            - Keep the wording concise and direct. Do not output thinking steps.
            Output strictly in this format:
            MERGED_GUIDANCE:
            <merged guidance text>
            """;

        String userPrompt = "=== EXISTING GUIDANCE ===\n" + existing
                + "\n\n=== NEW GUIDANCE ===\n" + incoming;

        try {
            String response = llamaClient.chatCompletionNoThink(sysPrompt, userPrompt);
            String merged = extractBlockAfter(response, "MERGED_GUIDANCE:");
            return merged.isBlank() ? (existing + "\n" + incoming) : merged;
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth()) {
                return existing + "\n" + incoming;
            }
            if (incoming.length() >= existing.length()) {
                List<String> halves = splitTextInHalfLossless(incoming);
                if (halves.size() == 2) {
                    String intermediate = mergePrepareGuidanceWithRecovery(existing, halves.get(0), depth + 1);
                    return mergePrepareGuidanceWithRecovery(intermediate, halves.get(1), depth + 1);
                }
            } else {
                List<String> halves = splitTextInHalfLossless(existing);
                if (halves.size() == 2) {
                    String left = mergePrepareGuidanceWithRecovery(halves.get(0), incoming, depth + 1);
                    String right = mergePrepareGuidanceWithRecovery(halves.get(1), incoming, depth + 1);
                    return (left.trim() + "\n" + right.trim()).trim();
                }
            }
            return existing + "\n" + incoming;
        }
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
                if (isSummaryPath(file)) continue;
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

    private String enrichManifestWithShortSnippets(String manifest) throws IOException {
        if (manifest.isBlank()) return "";

        int maxSnippetLen = Math.max(80, limits.getMaxSummaryChunkChars() / 60);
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
                    if (!snippet.isEmpty() && snippet.length() <= maxSnippetLen) {
                        enriched.append(trimmed).append(" | SNIPPET: ").append(snippet).append("\n");
                        continue;
                    }
                }
            }
            enriched.append(trimmed).append("\n");
        }
        return enriched.toString().trim();
    }
}