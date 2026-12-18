import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class PrepareStage extends AbstractWorkflowStage<PrepareStage.Input, String> {

    public record Input(PromptLedger ledger) {}

    private record VerbatimSummaryEntry(
            String type,
            String name,
            String bareName,
            int startLine,
            int endLine,
            String fullText) {}

    private record WorkspaceSummaryIndex(
            Map<String, Path> lowerFileToSummary,
            Map<String, String> lowerFileToCanonicalName,
            Map<String, SummarizerEngine.ParsedSummaryFile> lowerFileToParsed,
            Map<String, String> lowerFileToRawSummary,
            Map<String, List<VerbatimSummaryEntry>> lowerFileToVerbatimEntries,
            Map<String, Set<String>> lowerTypeToFiles) {}

    private record VarDeclInfo(String simpleType, String varName) {}

    private record TriageResult(
            boolean allRelevant,
            Set<String> detailedClassNames,
            Set<String> summaryOnlyClassNames,
            Set<String> relevantEnumNames) {}

    private record SelectedItem(
            String file,
            String type,
            String name,
            int startLine,
            int endLine,
            String extraInfo) {}

    private record MemberScanResult(
            List<String> items,
            Set<String> referencedNames) {}

    private record FileScanOutput(
            List<String> items,
            Set<String> discoveredReferences) {}

    private enum FileActionMode { KEEP, DROP, ADD, REPLACE }

    private record FilePlan(
            FileActionMode mode,
            String canonicalFile,
            String instruction) {}

    private record GuidanceRoute(
            Map<String, FilePlan> filePlansByLower,
            Set<String> dropItemsLower,
            Set<String> findUsagesOfTokens,
            Set<String> usageScopeFiles) {}

    private static final Pattern CS_FILE_MENTION_PATTERN = Pattern.compile(
            "(?i)\\b([A-Za-z_][A-Za-z0-9_.-]*\\.cs)\\b"
    );
    private static final Pattern SUMMARY_HEADER_ENTRY_PATTERN = Pattern.compile(
            "^(?:[-*•]\\s*)?\\[(FUNCTION|METHOD|PROPERTY|CONSTRUCTOR|VARIABLE|FIELD|ENUM|CLASS|STRUCT|INTERFACE|RECORD)\\]\\s+(.+?)\\s+\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\](.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SUMMARY_FUNCTION_LINE_PATTERN = Pattern.compile(
            "^-\\s+(.+?)\\s+\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\]\\s*:\\s*(.*)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SUMMARY_VARIABLE_ITEM_PATTERN = Pattern.compile(
            "(.+?)\\s*\\[Line\\s+(\\d+)\\](?:,\\s*|$)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern VARIABLES_LINE_PATTERN = Pattern.compile(
            "^(\\s*(?:\\[(?:PUBLIC|PROTECTED|PRIVATE)\\]\\s+)?)VARIABLES:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RAW_ITEM_FALLBACK_PATTERN = Pattern.compile(
            "^(.+?)\\s*\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\](?:\\s*:\\s*(.*))?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FILE_ACTION_LINE_PATTERN = Pattern.compile(
            "(?i)^(RESCAN_REPLACE|RESCAN_ADD|REPLACE|FILTER|KEEP|DROP|REMOVE|ADD)\\b\\s*(?:\\||:|->|—|-)?\\s*(.*)$"
    );
    private static final Pattern USAGE_ENTRY_PATTERN = Pattern.compile(
            "^([^:]+?)\\s*::\\s*(.+?)\\s*\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\]$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern EXPLICIT_NONE_LINE_PATTERN = Pattern.compile(
            "(?i)^(?:[-*•]\\s*)?NONE\\.?$"
    );
    private static final Pattern QUALIFIED_TYPE_SEGMENT_PATTERN = Pattern.compile(
            "\\b(?:[A-Za-z_][A-Za-z0-9_]*\\.)+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Set<String> CSHARP_MODIFIERS = Set.of(
            "public", "private", "protected", "internal", "static", "readonly",
            "const", "volatile", "new", "override", "virtual", "sealed", "extern",
            "unsafe", "ref", "event", "required", "partial", "fixed"
    );
    private static final Set<String> IGNORED_BCL_TYPES = Set.of(
            "object", "string", "int", "int32", "int64", "long", "double", "float", "decimal", "bool",
            "boolean", "byte", "char", "void", "var", "dynamic", "datetime", "timespan", "guid",
            "list", "dictionary", "hashset", "queue", "stack", "array", "ienumerable", "icollection",
            "ilist", "task", "action", "func", "eventhandler", "eventargs", "exception", "math",
            "console", "file", "path", "directory", "stream", "stringbuilder", "regex", "color",
            "point", "size", "rectangle", "font", "pen", "brush", "graphics", "bitmap", "image",
            "form", "control", "button", "label", "textbox", "picturebox", "panel", "timer",
            "painteventargs", "mouseeventargs", "keyeventargs", "messagebox", "dialogresult",
            "system", "none", "null", "true", "false"
    );

    private int activeMaxSummaryChunkChars;
    private StageCheckpointManager checkpointManager;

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

    public void setCheckpointManager(StageCheckpointManager checkpointManager) {
        this.checkpointManager = checkpointManager;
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
        String latestTurnGuidance = "";
        boolean isGuidedTurn = false;
        boolean atGate = false;
        String finalManifest = "";
        boolean resumingMidScan = false;
        boolean fellBackToNoThink = false;

        Set<String> restoredMissing = new LinkedHashSet<>();
        Set<String> restoredSeeds = new LinkedHashSet<>();
        ArrayDeque<String> restoredQueue = new ArrayDeque<>();
        Set<String> restoredVisited = new LinkedHashSet<>();
        String restoredAggregated = "";
        Map<String, FilePlan> restoredFilePlans = new LinkedHashMap<>();
        Set<String> restoredDropItems = new LinkedHashSet<>();
        Set<String> restoredFindUsages = new LinkedHashSet<>();
        Set<String> restoredUsageScopeFiles = new LinkedHashSet<>();
        Map<String, String> restoredInitialHints = new LinkedHashMap<>();

        if (checkpointManager != null) {
            Optional<StageCheckpointManager.CheckpointData> resumed =
                    checkpointManager.consumePendingResumeForStage(getStageNumber());
            if (resumed.isPresent()) {
                Map<String, String> st = resumed.get().state();
                contextRelevantItems = st.getOrDefault("contextRelevantItems", "");
                latestTurnGuidance = st.getOrDefault("latestTurnGuidance", "");
                isGuidedTurn = StageCheckpointManager.parseBoolOrDefault(st.get("isGuidedTurn"), !latestTurnGuidance.isBlank());
                ledger.setMergedPrepareGuidance(st.getOrDefault("mergedPrepareGuidance", ""));
                activeMaxSummaryChunkChars = StageCheckpointManager.parseIntOrDefault(
                        st.get("activeMaxSummaryChunkChars"), activeMaxSummaryChunkChars);
                atGate = StageCheckpointManager.parseBoolOrDefault(st.get("atGate"), false);
                finalManifest = st.getOrDefault("finalManifest", "");
                fellBackToNoThink = StageCheckpointManager.parseBoolOrDefault(st.get("fellBackToNoThink"), false);

                restoredMissing.addAll(StageCheckpointManager.decodeStringList(st.get("missingSummaries")));
                restoredSeeds.addAll(StageCheckpointManager.decodeStringList(st.get("seedFiles")));
                restoredQueue.addAll(StageCheckpointManager.decodeStringList(st.get("queue")));
                restoredVisited.addAll(StageCheckpointManager.decodeStringList(st.get("visitedFiles")));
                restoredAggregated = st.getOrDefault("aggregatedRelevantItems", "");
                restoredFilePlans.putAll(decodeFilePlans(StageCheckpointManager.decodeStringList(st.get("routeFilePlans"))));
                restoredDropItems.addAll(StageCheckpointManager.decodeStringList(st.get("routeDropItems")));
                restoredFindUsages.addAll(StageCheckpointManager.decodeStringList(st.get("routeFindUsages")));
                restoredUsageScopeFiles.addAll(StageCheckpointManager.decodeStringList(st.get("routeUsageScopeFiles")));
                restoredInitialHints.putAll(decodeInitialHints(StageCheckpointManager.decodeStringList(st.get("initialTriageHints"))));

                resumingMidScan = !atGate && (!restoredVisited.isEmpty() || !restoredQueue.isEmpty());
                System.out.printf("[Resume] Restored Stage 2 (%s).%n",
                        atGate ? "awaiting user approval at Prepare Gate"
                                : (resumingMidScan
                                    ? ("mid-scan: " + restoredVisited.size() + " file(s) done, " + restoredQueue.size() + " queued")
                                    : "starting scan"));
            }
        }

        while (true) {
            Set<String> missingSummaries;

            if (atGate) {
                missingSummaries = new LinkedHashSet<>(restoredMissing);
            } else {
                System.out.println("\n--- STAGE 2: PREPARE ---");

                Set<String> seedFiles;
                ArrayDeque<String> queue;
                Set<String> visitedFiles;
                StringBuilder aggregatedRelevantItems;
                Set<String> globalItemKeys = new HashSet<>();

                Map<String, FilePlan> filePlansByLower;
                Set<String> dropItemsLower;
                Set<String> findUsagesTokens;
                Set<String> usageScopeFiles;
                Map<String, String> initialHintsByFileLower;

                if (resumingMidScan) {
                    resetThinkFallbackFlag();
                    missingSummaries = new LinkedHashSet<>(restoredMissing);
                    seedFiles = new LinkedHashSet<>(restoredSeeds);
                    queue = new ArrayDeque<>(restoredQueue);
                    visitedFiles = new LinkedHashSet<>(restoredVisited);
                    aggregatedRelevantItems = new StringBuilder(restoredAggregated);
                    filePlansByLower = new LinkedHashMap<>(restoredFilePlans);
                    dropItemsLower = new LinkedHashSet<>(restoredDropItems);
                    findUsagesTokens = new LinkedHashSet<>(restoredFindUsages);
                    usageScopeFiles = new LinkedHashSet<>(restoredUsageScopeFiles);
                    initialHintsByFileLower = new LinkedHashMap<>(restoredInitialHints);

                    for (String line : restoredAggregated.split("\\r?\\n")) {
                        String t = line.trim();
                        if (t.startsWith("- FILE:")) {
                            globalItemKeys.add(extractItemKey(t));
                        }
                    }
                    resumingMidScan = false;
                    System.out.printf("[Prepare Resume] Continuing scan with %d remaining file(s) in queue...%n", queue.size());
                } else {
                    resetThinkFallbackFlag();
                    fellBackToNoThink = false;
                    missingSummaries = new LinkedHashSet<>();
                    queue = new ArrayDeque<>();
                    visitedFiles = new LinkedHashSet<>();
                    aggregatedRelevantItems = new StringBuilder();
                    filePlansByLower = new LinkedHashMap<>();
                    dropItemsLower = new LinkedHashSet<>();
                    findUsagesTokens = new LinkedHashSet<>();
                    usageScopeFiles = new LinkedHashSet<>();
                    initialHintsByFileLower = new LinkedHashMap<>();

                    if (isGuidedTurn && !latestTurnGuidance.isBlank()) {
                        System.out.println("[Prepare Guided] Routing user guidance per file (think)...");
                        GuidanceRoute route = routePrepareGuidanceWithRecovery(
                                ledger.getPrepareUnderstandingSlice(),
                                ledger.getMergedPrepareGuidance(),
                                latestTurnGuidance,
                                contextRelevantItems,
                                index,
                                missingSummaries);

                        filePlansByLower.putAll(route.filePlansByLower());
                        dropItemsLower.addAll(route.dropItemsLower());
                        findUsagesTokens.addAll(route.findUsagesOfTokens());
                        usageScopeFiles.addAll(route.usageScopeFiles());

                        seedFiles = new LinkedHashSet<>();
                        List<String> keepLog = new ArrayList<>();
                        List<String> dropLog = new ArrayList<>();
                        List<String> addLog = new ArrayList<>();
                        List<String> replaceLog = new ArrayList<>();

                        for (FilePlan fp : filePlansByLower.values()) {
                            switch (fp.mode()) {
                                case KEEP -> keepLog.add(fp.canonicalFile());
                                case DROP -> dropLog.add(fp.canonicalFile());
                                case ADD -> {
                                    seedFiles.add(fp.canonicalFile());
                                    addLog.add(fp.canonicalFile());
                                }
                                case REPLACE -> {
                                    seedFiles.add(fp.canonicalFile());
                                    replaceLog.add(fp.canonicalFile());
                                }
                            }
                        }
                        queue.addAll(seedFiles);

                        System.out.printf("[Prepare Guided] Route: KEEP=%s | DROP=%s | DROP_ITEMS=%d | ADD=%s | REPLACE=%s | FIND_USAGES=%s%n",
                                keepLog.isEmpty() ? "NONE" : keepLog,
                                dropLog.isEmpty() ? "NONE" : dropLog,
                                dropItemsLower.size(),
                                addLog.isEmpty() ? "NONE" : addLog,
                                replaceLog.isEmpty() ? "NONE" : replaceLog,
                                findUsagesTokens.isEmpty() ? "NONE" : findUsagesTokens);
                    } else {
                        Set<String> mentionedSeeds = detectMentionedFilesNoLlm(
                                ledger.getPrepareUnderstandingSlice(), index, missingSummaries);
                        List<String> candidateFiles;
                        if (!mentionedSeeds.isEmpty()) {
                            System.out.println("[Prepare] Detected specific mentioned file(s) (no-LLM): " + mentionedSeeds);
                            candidateFiles = new ArrayList<>(mentionedSeeds);
                        } else {
                            System.out.println("[Prepare] No specific files mentioned. Running upfront triage across all workspace summaries...");
                            candidateFiles = new ArrayList<>(index.lowerFileToCanonicalName().values());
                        }

                        // Single upfront think triage on compact overview: filters files & generates concrete scan hints
                        System.out.printf("[Prepare] Running upfront overview triage on %d candidate file(s) (think)...%n",
                                candidateFiles.size());
                        Map<String, String> triagedHints = runUpfrontInitialTriageWithRecovery(
                                ledger.getPrepareUnderstandingSlice(), candidateFiles, index, 0);

                        seedFiles = new LinkedHashSet<>();
                        if (!triagedHints.isEmpty()) {
                            initialHintsByFileLower.putAll(triagedHints);
                            for (String lowerFile : triagedHints.keySet()) {
                                String canonical = index.lowerFileToCanonicalName().get(lowerFile);
                                if (canonical != null) {
                                    seedFiles.add(canonical);
                                }
                            }
                            System.out.println("[Prepare] Upfront triage selected file(s): " + seedFiles);
                        } else {
                            System.out.println("[Prepare] Upfront triage returned no specific selection; falling back to scanning candidate file(s).");
                            seedFiles.addAll(candidateFiles);
                            for (String f : candidateFiles) {
                                initialHintsByFileLower.put(f.toLowerCase(Locale.ROOT), "");
                            }
                        }
                        queue.addAll(seedFiles);
                    }
                }

                Set<String> keepFilesLower = collectFilesByMode(filePlansByLower, FileActionMode.KEEP);
                Set<String> dropFilesLower = collectFilesByMode(filePlansByLower, FileActionMode.DROP);
                Set<String> replaceFilesLower = collectFilesByMode(filePlansByLower, FileActionMode.REPLACE);

                fellBackToNoThink = fellBackToNoThink || didTurnFallbackToNoThink();
                publishCheckpoint(
                        "Scanning workspace summaries (" + visitedFiles.size() + " scanned, " + queue.size() + " queued)",
                        contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                        false, "", fellBackToNoThink, missingSummaries, seedFiles, queue, visitedFiles,
                        aggregatedRelevantItems.toString(), filePlansByLower, dropItemsLower,
                        findUsagesTokens, usageScopeFiles, initialHintsByFileLower);

                while (!queue.isEmpty()) {
                    String canonicalFile = queue.poll();
                    String lowerKey = canonicalFile.toLowerCase(Locale.ROOT);
                    if (!visitedFiles.add(lowerKey)) {
                        continue;
                    }

                    boolean isSeedFile = seedFiles.stream().anyMatch(s -> s.equalsIgnoreCase(canonicalFile));
                    FilePlan filePlan = filePlansByLower.get(lowerKey);
                    boolean isReplaceFile = isGuidedTurn && filePlan != null && filePlan.mode() == FileActionMode.REPLACE;
                    String fileInstruction = isGuidedTurn
                            ? ((filePlan != null && !filePlan.instruction().isBlank()) ? filePlan.instruction() : latestTurnGuidance)
                            : initialHintsByFileLower.getOrDefault(lowerKey, "");
                    int itemsBeforeFile = globalItemKeys.size();

                    Path sumPath = index.lowerFileToSummary().get(lowerKey);
                    SummarizerEngine.ParsedSummaryFile parsed = index.lowerFileToParsed().get(lowerKey);
                    if (sumPath == null || parsed == null) {
                        missingSummaries.add(canonicalFile);
                        fellBackToNoThink = fellBackToNoThink || didTurnFallbackToNoThink();
                        publishCheckpoint(
                                "Scanned " + visitedFiles.size() + " file(s), " + queue.size() + " queued",
                                contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                                false, "", fellBackToNoThink, missingSummaries, seedFiles, queue, visitedFiles,
                                aggregatedRelevantItems.toString(), filePlansByLower, dropItemsLower,
                                findUsagesTokens, usageScopeFiles, initialHintsByFileLower);
                        continue;
                    }

                    String fullSummaryText = index.lowerFileToRawSummary().getOrDefault(lowerKey, Files.readString(sumPath).trim());

                    FileScanOutput scanOut = scanSingleFileForItems(
                            ledger, isGuidedTurn, isReplaceFile, false, fileInstruction,
                            contextRelevantItems, canonicalFile, parsed, fullSummaryText, index);

                    // Targeted bounded escalation: if a file explicitly selected by Turn 1 upfront triage
                    // returned 0 items in no-think mode, retry THAT file once in think mode.
                    if (!isGuidedTurn && scanOut.items().isEmpty() && initialHintsByFileLower.containsKey(lowerKey)) {
                        System.out.printf("  -> [Prepare Escalation] Triage-selected %s returned 0 items in no-think; retrying once in think mode...%n",
                                canonicalFile);
                        scanOut = scanSingleFileForItems(
                                ledger, false, false, true, fileInstruction,
                                contextRelevantItems, canonicalFile, parsed, fullSummaryText, index);
                    }

                    for (String item : scanOut.items()) {
                        if (globalItemKeys.add(extractItemKey(item))) {
                            aggregatedRelevantItems.append(item).append("\n");
                        }
                    }

                    if (!isGuidedTurn && (isSeedFile || globalItemKeys.size() > itemsBeforeFile)) {
                        enqueueReferencedFiles(
                                scanOut.discoveredReferences(), index, visitedFiles, queue, missingSummaries,
                                canonicalFile, keepFilesLower, dropFilesLower);
                    }

                    fellBackToNoThink = fellBackToNoThink || didTurnFallbackToNoThink();
                    publishCheckpoint(
                            "Scanned " + canonicalFile + " (" + visitedFiles.size() + " done, " + queue.size() + " queued)",
                            contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                            false, "", fellBackToNoThink, missingSummaries, seedFiles, queue, visitedFiles,
                            aggregatedRelevantItems.toString(), filePlansByLower, dropItemsLower,
                            findUsagesTokens, usageScopeFiles, initialHintsByFileLower);
                }

                // Deterministically assemble final manifest (0 post-list LLM calls)
                String rawScannedManifest = aggregatedRelevantItems.toString().trim();
                String combinedManifest = isGuidedTurn
                        ? assembleGuidedManifestNoLlm(
                                contextRelevantItems,
                                rawScannedManifest,
                                dropFilesLower,
                                dropItemsLower,
                                replaceFilesLower)
                        : rawScannedManifest;

                // Run 0-LLM AST symbol usage lookup ONLY when explicitly requested by the LLM Guidance Router
                if (isGuidedTurn && !findUsagesTokens.isEmpty() && !combinedManifest.isBlank()) {
                    combinedManifest = supplementWithWorkspaceSymbolUsagesNoLlm(
                            combinedManifest,
                            findUsagesTokens,
                            usageScopeFiles,
                            dropFilesLower,
                            dropItemsLower,
                            index);
                }

                String cleanedManifest = filterRedundantClassSpans(combinedManifest);
                finalManifest = enrichManifestWithCompactSnippets(cleanedManifest);
                restoredMissing = new LinkedHashSet<>(missingSummaries);
                fellBackToNoThink = fellBackToNoThink || didTurnFallbackToNoThink();
                atGate = true;
            }

            publishCheckpoint(
                    "Awaiting user approval at Prepare Gate",
                    contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                    true, finalManifest, fellBackToNoThink, missingSummaries, Collections.emptySet(), Collections.emptyList(),
                    Collections.emptySet(), "", Collections.emptyMap(), Collections.emptySet(),
                    Collections.emptySet(), Collections.emptySet(), Collections.emptyMap());

            InteractionController.printDelimiter();
            System.out.println("[Prepare Complete]");
            printRelevantItemsStructured(finalManifest);

            if (!missingSummaries.isEmpty()) {
                System.out.println("\n[Notice - No Summary File Found]");
                System.out.println("The following mentioned or referenced file(s)/type(s) have no .summary file in SummarizedCS");
                System.out.println("(they may be external libraries, plugins, or unsummarized files):");
                for (String missing : missingSummaries) {
                    System.out.println("  - " + missing);
                }
            }

            if (fellBackToNoThink) {
                System.out.println("\n[Notice] Stage 2 (Prepare) hit maxReasoningChunks and fell back to no-think mode on one or more thinking calls.");
                System.out.println("         Review the relevant items list carefully, press 'r' to retry, or increase maxReasoningChunks.");
            }

            InteractionController.StageGateDecision decision = interaction.awaitStageGate("Prepare", "Plan");
            switch (decision.type()) {
                case YES -> {
                    return finalManifest;
                }
                case RETRY -> {
                    atGate = false;
                    finalManifest = "";
                    fellBackToNoThink = false;
                    resetThinkFallbackFlag();
                    publishCheckpoint(
                            "Retrying Prepare scan",
                            contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                            false, "", false, Collections.emptySet(), Collections.emptySet(), Collections.emptyList(),
                            Collections.emptySet(), "", Collections.emptyMap(), Collections.emptySet(),
                            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap());
                }
                case GUIDANCE -> {
                    if (!finalManifest.isBlank()) {
                        contextRelevantItems = finalManifest;
                    }
                    latestTurnGuidance = decision.guidanceText().trim();
                    String prior = ledger.getMergedPrepareGuidance();
                    ledger.setMergedPrepareGuidance(prior.isBlank()
                            ? latestTurnGuidance
                            : (prior + "\n- " + latestTurnGuidance));
                    isGuidedTurn = true;
                    atGate = false;
                    finalManifest = "";
                    fellBackToNoThink = false;
                    resetThinkFallbackFlag();
                    publishCheckpoint(
                            "Re-scanning with updated Prepare guidance",
                            contextRelevantItems, latestTurnGuidance, isGuidedTurn, ledger.getMergedPrepareGuidance(),
                            false, "", false, Collections.emptySet(), Collections.emptySet(), Collections.emptyList(),
                            Collections.emptySet(), "", Collections.emptyMap(), Collections.emptySet(),
                            Collections.emptySet(), Collections.emptySet(), Collections.emptyMap());
                }
            }
        }
    }

    @Override
    protected String handleContextLimitExceeded(
            Input input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.activeMaxSummaryChunkChars = Math.max(1500, limits.getMaxSummaryChunkChars() >> splitDepth);
        System.out.printf("  [Stage 2 Split Recovery] Reduced activeMaxSummaryChunkChars to %d (depth %d).%n",
                activeMaxSummaryChunkChars, splitDepth);
        return runStageLogic(input);
    }

    // =========================================================================
    // TURN 1: SINGLE UPFRONT OVERVIEW TRIAGE + CONCRETE PER-FILE SCAN HINTS
    // =========================================================================

    private Map<String, String> runUpfrontInitialTriageWithRecovery(
            String approvedUnderstanding,
            List<String> candidateFiles,
            WorkspaceSummaryIndex index,
            int depth) {
        if (candidateFiles == null || candidateFiles.isEmpty()) {
            return Collections.emptyMap();
        }

        String sysPrompt = """
            Review APPROVED UNDERSTANDING against WORKSPACE OVERVIEW and decide which `.cs` files need member-level scanning, translating any abstract requirements into CONCRETE C# scan hints for each selected file.
            Rules:
            - Skip files that are clearly unrelated to APPROVED UNDERSTANDING.
            - For each selected file, write ONE concrete hint naming the specific C# field types (e.g., `PictureBox`, `Button`, `Label`, `TextBox`, `CheckBox`), method names, or categories to SELECT and to EXCLUDE based on the overview's `Field types:` and `Methods:` breakdown.
              * Example: if APPROVED UNDERSTANDING says "visual control instances excluding standard UI elements like buttons, labels, and input fields" and the file shows `Field types: PictureBox(5), Button(8), Label(17), TextBox(15), CheckBox(2)`, emit:
                `- Form1.Designer.cs | Select PictureBox fields and InitializeComponent; EXCLUDE Button, Label, TextBox, CheckBox, and IContainer fields.`
            - Use exact full `.cs` filenames from WORKSPACE OVERVIEW (including dots like `Form1.Designer.cs`).
            - Output plain text ONLY (no preamble, no THOUGHT section, no ** bold or ### headings):
            SCAN_FILES:
            - <ExactFileName.cs> | <concrete C# types/methods/categories to select and exclude>
            (or NONE)
            """;

        String overview = buildCompactWorkspaceOverview(candidateFiles, index);
        String userPrompt = "=== APPROVED UNDERSTANDING ===\n" + approvedUnderstanding
                + "\n\n=== WORKSPACE OVERVIEW ===\n" + overview;

        if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt)) {
            if (candidateFiles.size() >= 2 && depth < getActiveMaxContextSplitDepth()) {
                int mid = candidateFiles.size() / 2;
                System.out.printf("  [Prepare Triage Split] Splitting upfront overview into 2 halves (depth %d)...%n", depth + 1);
                Map<String, String> merged = new LinkedHashMap<>();
                merged.putAll(runUpfrontInitialTriageWithRecovery(
                        approvedUnderstanding, candidateFiles.subList(0, mid), index, depth + 1));
                merged.putAll(runUpfrontInitialTriageWithRecovery(
                        approvedUnderstanding, candidateFiles.subList(mid, candidateFiles.size()), index, depth + 1));
                return merged;
            }
            return Collections.emptyMap();
        }

        try {
            String raw = callThinkTracked(sysPrompt, userPrompt);
            return parseUpfrontTriageHints(raw, index);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (candidateFiles.size() >= 2 && depth < getActiveMaxContextSplitDepth()) {
                int mid = candidateFiles.size() / 2;
                System.out.printf("  [Prepare Triage Split] Context limit hit; splitting upfront overview (depth %d)...%n", depth + 1);
                Map<String, String> merged = new LinkedHashMap<>();
                merged.putAll(runUpfrontInitialTriageWithRecovery(
                        approvedUnderstanding, candidateFiles.subList(0, mid), index, depth + 1));
                merged.putAll(runUpfrontInitialTriageWithRecovery(
                        approvedUnderstanding, candidateFiles.subList(mid, candidateFiles.size()), index, depth + 1));
                return merged;
            }
            return Collections.emptyMap();
        }
    }

    private String buildCompactWorkspaceOverview(List<String> candidateFiles, WorkspaceSummaryIndex index) {
        StringBuilder sb = new StringBuilder();
        for (String canonicalFile : candidateFiles) {
            String lower = canonicalFile.toLowerCase(Locale.ROOT);
            SummarizerEngine.ParsedSummaryFile parsed = index.lowerFileToParsed().get(lower);
            List<VerbatimSummaryEntry> entries = index.lowerFileToVerbatimEntries().getOrDefault(lower, Collections.emptyList());

            sb.append("FILE: ").append(canonicalFile).append('\n');
            if (parsed != null) {
                if (!parsed.topEnumNames().isEmpty()) {
                    sb.append("  Enums: ").append(String.join(", ", parsed.topEnumNames())).append('\n');
                }
                for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                    sb.append(String.format("  [%s] %s (Lines %d-%d): %s%n",
                            cls.type(), cls.name(), cls.startLine(), cls.endLine(),
                            Utils.collapseWhitespace(cls.summaryText())));
                }
            }

            Map<String, Integer> fieldTypeCounts = new LinkedHashMap<>();
            List<String> methodNames = new ArrayList<>();
            for (VerbatimSummaryEntry e : entries) {
                if ("VARIABLE".equals(e.type())) {
                    VarDeclInfo info = parseVarDeclInfo(e.name());
                    String typeLabel = info.simpleType().isBlank() ? "(untyped)" : info.simpleType();
                    fieldTypeCounts.merge(typeLabel, 1, Integer::sum);
                } else if ("FUNCTION".equals(e.type())) {
                    if (!e.bareName().isBlank() && !methodNames.contains(e.bareName())) {
                        methodNames.add(e.bareName());
                    }
                }
            }

            if (!fieldTypeCounts.isEmpty()) {
                List<String> formattedCounts = new ArrayList<>();
                for (var tc : fieldTypeCounts.entrySet()) {
                    formattedCounts.add(tc.getKey() + "(" + tc.getValue() + ")");
                }
                sb.append("  Field types: ").append(String.join(", ", formattedCounts)).append('\n');
            }
            if (!methodNames.isEmpty()) {
                sb.append("  Methods (").append(methodNames.size()).append("): ")
                  .append(String.join(", ", methodNames)).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private Map<String, String> parseUpfrontTriageHints(String raw, WorkspaceSummaryIndex index) {
        Map<String, String> hintsByLower = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return hintsByLower;

        String norm = stripMarkdownLabels(raw);
        String block = extractLineStartSection(norm, "SCAN_FILES:", List.of("SCAN_FILES:"));
        String source = block.isBlank() ? norm : block;

        for (String rawLine : source.split("\\r?\\n")) {
            String line = rawLine.trim().replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "").trim();
            if (line.isEmpty() || EXPLICIT_NONE_LINE_PATTERN.matcher(line).matches()) continue;

            String filePart;
            String hintPart = "";
            if (line.contains("|")) {
                String[] parts = line.split("\\|", 2);
                filePart = parts[0].trim();
                hintPart = parts[1].trim();
            } else {
                Matcher fm = CS_FILE_MENTION_PATTERN.matcher(line);
                if (!fm.find()) continue;
                filePart = fm.group(1).trim();
                hintPart = line.substring(fm.end()).replaceFirst("^[\\s:|—\\->]+", "").trim();
            }

            Set<String> resolved = resolveFileTokens(filePart, index, null, false);
            for (String canonicalFile : resolved) {
                String lower = canonicalFile.toLowerCase(Locale.ROOT);
                String existing = hintsByLower.get(lower);
                if (existing == null || existing.isBlank()) {
                    hintsByLower.put(lower, hintPart);
                } else if (!hintPart.isBlank() && !existing.contains(hintPart)) {
                    hintsByLower.put(lower, existing + " " + hintPart);
                }
            }
        }
        return hintsByLower;
    }

    // =========================================================================
    // SINGLE-FILE SCAN ORCHESTRATION (SUPPORTS BOUNDED THINK ESCALATION)
    // =========================================================================

    private FileScanOutput scanSingleFileForItems(
            PromptLedger ledger,
            boolean isGuidedTurn,
            boolean isReplaceFile,
            boolean forceThink,
            String fileInstruction,
            String contextRelevantItems,
            String canonicalFile,
            SummarizerEngine.ParsedSummaryFile parsed,
            String fullSummaryText,
            WorkspaceSummaryIndex index) {

        boolean useThink = isGuidedTurn || forceThink;
        List<String> collectedItems = new ArrayList<>();
        Set<String> localKeys = new HashSet<>();
        Set<String> discoveredReferences = new LinkedHashSet<>();

        if (fullSummaryText.length() <= activeMaxSummaryChunkChars) {
            String modeTag = isGuidedTurn
                    ? (isReplaceFile ? " [guided-replace, think]" : " [guided-add, think]")
                    : (forceThink ? " [think retry]" : " [no-think]");
            System.out.printf("%n[Prepare] Full summary for %s fits in budget (%d <= %d chars). Selecting items in one pass%s...%n",
                    canonicalFile, fullSummaryText.length(), activeMaxSummaryChunkChars, modeTag);

            MemberScanResult wholeRes = scanClassChunkWithRecovery(
                    ledger, isGuidedTurn, isReplaceFile, useThink, fileInstruction,
                    contextRelevantItems, canonicalFile, "ALL", fullSummaryText, index, 0);

            for (String item : wholeRes.items()) {
                if (localKeys.add(extractItemKey(item))) {
                    collectedItems.add(item);
                }
            }
            discoveredReferences.addAll(wholeRes.referencedNames());
            return new FileScanOutput(collectedItems, discoveredReferences);
        }

        System.out.printf("%n[Prepare] Evaluating %s (%d > %d chars; Phase 1: Class/Enum summary triage%s)...%n",
                canonicalFile, fullSummaryText.length(), activeMaxSummaryChunkChars,
                useThink ? ", think" : ", no-think");

        String triageContext = buildTriageContext(
                ledger, isGuidedTurn, isReplaceFile, fileInstruction, contextRelevantItems, canonicalFile, index);

        TriageResult triage = triageFileSummariesWithRecovery(
                triageContext, isGuidedTurn, useThink,
                parsed.fileHeader(), parsed.topEnumBlocks(), parsed.classes(), 0);
        if (!triage.allRelevant()
                && triage.detailedClassNames().isEmpty()
                && triage.summaryOnlyClassNames().isEmpty()
                && triage.relevantEnumNames().isEmpty()) {
            System.out.printf("  -> [Skipped] No class or enum in %s matches current criteria.%n", canonicalFile);
            return new FileScanOutput(collectedItems, discoveredReferences);
        }

        for (int eIdx = 0; eIdx < parsed.topEnumBlocks().size(); eIdx++) {
            String enumName = parsed.topEnumNames().get(eIdx);
            if (triage.allRelevant() || Utils.containsIgnoreCase(triage.relevantEnumNames(), enumName)) {
                String enumBlock = parsed.topEnumBlocks().get(eIdx);
                Matcher em = Pattern.compile("\\[ENUM\\]\\s+(\\S+)\\s+\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\]").matcher(enumBlock);
                if (em.find()) {
                    int sLine = Integer.parseInt(em.group(2));
                    int eLine = em.group(3) != null ? Integer.parseInt(em.group(3)) : sLine;
                    String entry = formatManifestEntry(
                            canonicalFile, "ENUM", em.group(1), sLine, eLine,
                            formatEnumVerbatimSummary(enumBlock), "");
                    if (localKeys.add(extractItemKey(entry))) {
                        collectedItems.add(entry);
                    }
                }
            }
        }

        List<SummarizerEngine.ParsedSummaryClass> classesNeedingDetail = new ArrayList<>();
        for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
            boolean needsSummaryOnly = Utils.containsIgnoreCase(triage.summaryOnlyClassNames(), cls.name())
                    && !Utils.containsIgnoreCase(triage.detailedClassNames(), cls.name());
            boolean needsDetail = triage.allRelevant()
                    || Utils.containsIgnoreCase(triage.detailedClassNames(), cls.name());

            if (needsSummaryOnly) {
                System.out.printf("  -> [Class Summary Only] %s [%s Lines %d-%d]%n",
                        cls.name(), cls.type(), cls.startLine(), cls.endLine());
                String verbatimClassSummary = lookupVerbatimSummary(
                        index, canonicalFile, cls.type(), cls.name(), cls.startLine(), cls.endLine());
                if (verbatimClassSummary.isBlank()) {
                    verbatimClassSummary = Utils.collapseWhitespace(cls.summaryText());
                }
                String entry = formatManifestEntry(
                        canonicalFile, cls.type(), cls.name(), cls.startLine(), cls.endLine(),
                        verbatimClassSummary, "");
                if (localKeys.add(extractItemKey(entry))) {
                    collectedItems.add(entry);
                }
            } else if (needsDetail) {
                classesNeedingDetail.add(cls);
            }
        }

        if (!classesNeedingDetail.isEmpty()) {
            List<String> memberChunks = SummarizerEngine.chunkFlaggedClassesMembersOnly(
                    parsed.fileHeader(), classesNeedingDetail, activeMaxSummaryChunkChars);

            for (int c = 0; c < memberChunks.size(); c++) {
                String modeTag = isGuidedTurn
                        ? (isReplaceFile ? ", guided-replace" : ", guided-add")
                        : (forceThink ? ", think retry" : "");
                System.out.printf("  -> [Phase 2: Members Batch %d/%d] %s (%d flagged class(es)%s)...%n",
                        c + 1, memberChunks.size(), canonicalFile, classesNeedingDetail.size(), modeTag);
                MemberScanResult scanRes = scanClassChunkWithRecovery(
                        ledger, isGuidedTurn, isReplaceFile, useThink, fileInstruction,
                        contextRelevantItems, canonicalFile, "FlaggedMembers", memberChunks.get(c), index, 0);

                for (String item : scanRes.items()) {
                    if (localKeys.add(extractItemKey(item))) {
                        collectedItems.add(item);
                    }
                }
                discoveredReferences.addAll(scanRes.referencedNames());
            }
        }

        return new FileScanOutput(collectedItems, discoveredReferences);
    }

    // =========================================================================
    // PRE-SCAN PER-FILE LLM GUIDANCE ROUTER (THINK — TYPE-AWARE & TOLERANT)
    // =========================================================================

    private GuidanceRoute routePrepareGuidanceWithRecovery(
            String approvedUnderstanding,
            String priorGuidanceHistory,
            String latestTurnGuidance,
            String contextRelevantItems,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries) {

        String sysPrompt = """
            Route LATEST USER GUIDANCE for Stage 2 (Prepare) by assigning a per-file action for each affected workspace `.cs` file.
            CRITICAL RULES:
            - HIGHEST AUTHORITY: LATEST USER GUIDANCE overrides APPROVED UNDERSTANDING and PRIOR GUIDANCE wherever they conflict.
            - DEFAULT IS KEEP (NEVER DROP UNMENTIONED FILES): Every file currently in CURRENT RELEVANT ITEMS that is NOT affected by LATEST USER GUIDANCE MUST stay `KEEP`.
            - INSPECT VARIABLE TYPES IN CURRENT RELEVANT ITEMS: Each `[VARIABLE]` shows its C# type (e.g., `TextBox`, `Label`, `Button`, `CheckBox`, `PictureBox`). If LATEST USER GUIDANCE asks to remove or filter a category (e.g., "remove texts, labels, and input fields") without naming a file, identify which file(s) in CURRENT RELEVANT ITEMS hold those `TextBox`/`Label`/etc. items and assign `REPLACE` to those file(s).
            - CHOOSE THE RIGHT MODE PER FILE (use exact full `.cs` filenames from WORKSPACE FILES & TYPES CATALOG, including all dots like `Form1.Designer.cs`):
              * `KEEP | <File.cs>` — Keep all current items in this file untouched (0 scans).
              * `DROP | <File.cs>` — Remove ALL items from this file (ONLY when user explicitly excludes the whole file or restricts the entire list to other files).
              * `ADD | <File.cs> | <focused instruction for ONLY the new item(s) to find>` — Keep all current items in this file AND scan it ONLY for the additional item(s) requested.
              * `REPLACE | <File.cs> | <self-contained rule stating BOTH concrete C# types/categories to KEEP/SELECT and concrete C# types/categories to EXCLUDE>` — Re-scan this file and REPLACE all of its prior items with ONLY items matching the rule (ALWAYS use `REPLACE` when removing categories/groups of items like labels/textboxes/variables, narrowing criteria, or changing what is relevant in that file).
            - PARTIAL CLASSES: If a class spans multiple files in the catalog (e.g., `Form1.cs` and `Form1.Designer.cs`) and user names the class without specifying one file, emit an action line for EACH affected file containing that class.
            - DROP_ITEMS: Reserve ONLY for removing 1-5 individually named `File.cs::SymbolName` entries (NEVER try to list a whole category of variables here — use `REPLACE` on that file instead). Otherwise `NONE`.
            - FIND_USAGES_OF: Populate ONLY when LATEST USER GUIDANCE asks to find methods/callers that interact with, use, access, read, write, reference, or call existing found items. Output comma-separated exact symbol names, `ALL_CURRENT_VARIABLES`, `ALL_CURRENT_ITEMS`, or `NONE`.
            - USAGE_SCOPE_FILES: Comma-separated `.cs` filenames to search for those usages, `ALL`, or `NONE`.
            - Output ONLY the 4 sections below in plain text (NO preamble, NO THOUGHT section, NO ** bold or ### headings):
            FILE_ACTIONS:
            - <KEEP|DROP|ADD|REPLACE> | <ExactFileName.cs> | <concrete rule for ADD/REPLACE, or omit for KEEP/DROP>
            DROP_ITEMS: <comma-separated File.cs::SymbolName, or NONE>
            FIND_USAGES_OF: <comma-separated exact symbol names, ALL_CURRENT_VARIABLES, ALL_CURRENT_ITEMS, or NONE>
            USAGE_SCOPE_FILES: <comma-separated .cs filenames, ALL, or NONE>
            """;

        String workspaceCatalog = buildWorkspaceCatalog(index, true);
        String compactItemsByFile = formatCompactIndexByFile(contextRelevantItems, index);

        String userPrompt = buildRouterUserPrompt(
                latestTurnGuidance, priorGuidanceHistory, approvedUnderstanding,
                compactItemsByFile, workspaceCatalog);

        if (llamaClient.wouldExceedContextBudget(sysPrompt, userPrompt)) {
            String slimCatalog = buildWorkspaceCatalog(index, false);
            userPrompt = buildRouterUserPrompt(
                    latestTurnGuidance, "", approvedUnderstanding, compactItemsByFile, slimCatalog);
        }

        try {
            String raw = callThinkTracked(sysPrompt, userPrompt);
            return parseGuidanceRoute(raw, latestTurnGuidance, contextRelevantItems, index, missingSummaries);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            System.out.println("  [Prepare Guided] WARNING: Guidance router hit context budget; using fallback route.");
            return buildFallbackGuidanceRoute(latestTurnGuidance, contextRelevantItems, index, missingSummaries);
        }
    }

    private String buildRouterUserPrompt(
            String latestTurnGuidance,
            String priorGuidanceHistory,
            String approvedUnderstanding,
            String compactItemsByFile,
            String workspaceCatalog) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== LATEST USER GUIDANCE (HIGHEST PRIORITY — OVERRIDES CONFLICTS) ===\n")
          .append(latestTurnGuidance).append("\n\n");
        if (priorGuidanceHistory != null && !priorGuidanceHistory.isBlank()
                && !priorGuidanceHistory.trim().equals(latestTurnGuidance.trim())) {
            sb.append("=== EARLIER GUIDANCE HISTORY (MAY BE OVERRIDDEN BY LATEST USER GUIDANCE) ===\n")
              .append(priorGuidanceHistory).append("\n\n");
        }
        if (approvedUnderstanding != null && !approvedUnderstanding.isBlank()) {
            sb.append("=== APPROVED UNDERSTANDING (BASELINE — MAY BE OVERRIDDEN BY LATEST USER GUIDANCE) ===\n")
              .append(approvedUnderstanding).append("\n\n");
        }
        sb.append("=== CURRENT RELEVANT ITEMS (GROUPED BY FILE, WITH C# VARIABLE TYPES) ===\n")
          .append(compactItemsByFile.isBlank() ? "(None)" : compactItemsByFile).append("\n\n");
        sb.append("=== WORKSPACE FILES & TYPES CATALOG ===\n")
          .append(workspaceCatalog.isBlank() ? "(None)" : workspaceCatalog);
        return sb.toString();
    }

    private GuidanceRoute parseGuidanceRoute(
            String raw,
            String latestTurnGuidance,
            String contextRelevantItems,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries) {

        String norm = stripMarkdownLabels(raw);
        List<String> routerHeaders = List.of(
                "FILE_ACTIONS:", "DROP_ITEMS:", "FIND_USAGES_OF:", "USAGE_SCOPE_FILES:");

        String actionsBlock = extractLineStartSection(norm, "FILE_ACTIONS:", routerHeaders);
        String dropItemsRaw = extractLineStartSection(norm, "DROP_ITEMS:", routerHeaders);
        String usagesRaw = extractLineStartSection(norm, "FIND_USAGES_OF:", routerHeaders);
        String usageScopeRaw = extractLineStartSection(norm, "USAGE_SCOPE_FILES:", routerHeaders);

        boolean usedHeaderFallback = false;
        if (actionsBlock.isBlank()) {
            actionsBlock = norm;
            usedHeaderFallback = true;
        }

        Map<String, FilePlan> plansByLower = new LinkedHashMap<>();

        for (String rawLine : actionsBlock.split("\\r?\\n")) {
            String line = rawLine.trim().replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "").trim();
            if (line.isEmpty() || EXPLICIT_NONE_LINE_PATTERN.matcher(line).matches()) {
                continue;
            }
            if (usedHeaderFallback && (line.toUpperCase(Locale.ROOT).startsWith("DROP_ITEMS:")
                    || line.toUpperCase(Locale.ROOT).startsWith("FIND_USAGES_OF:")
                    || line.toUpperCase(Locale.ROOT).startsWith("USAGE_SCOPE_FILES:"))) {
                continue;
            }

            Matcher am = FILE_ACTION_LINE_PATTERN.matcher(line);
            if (!am.matches()) {
                if (!usedHeaderFallback) {
                    System.out.println("  [Prepare Guided] Ignored unparsed FILE_ACTIONS line: " + rawLine.trim());
                }
                continue;
            }

            FileActionMode mode = parseFileActionMode(am.group(1));
            if (mode == null) continue;
            String rest = am.group(2).trim();
            if (rest.isEmpty()) continue;

            String fileToken;
            String instruction = "";
            if (rest.contains("|")) {
                String[] parts = rest.split("\\|", 2);
                fileToken = parts[0].trim();
                instruction = parts[1].trim();
            } else if (mode == FileActionMode.KEEP || mode == FileActionMode.DROP) {
                fileToken = rest;
            } else {
                Matcher fm = CS_FILE_MENTION_PATTERN.matcher(rest);
                if (fm.find()) {
                    fileToken = fm.group(1).trim();
                    instruction = rest.substring(fm.end())
                            .replaceFirst("^\\s*\\([^)]*\\)", "")
                            .replaceFirst("^[\\s:|—\\->]+", "")
                            .trim();
                } else {
                    String[] parts = rest.split("\\s*(?::|->|—|\\s-\\s)\\s*", 2);
                    fileToken = parts[0].trim();
                    instruction = parts.length >= 2 ? parts[1].trim() : "";
                }
            }

            if (instruction.equalsIgnoreCase("NONE")) instruction = "";
            String cleanedFileToken = fileToken.replaceAll("\\([^)]*\\)", "").trim();

            Set<String> matchedFiles = resolveFileTokens(
                    cleanedFileToken, index,
                    (mode == FileActionMode.ADD || mode == FileActionMode.REPLACE) ? missingSummaries : null,
                    mode == FileActionMode.ADD || mode == FileActionMode.REPLACE);

            if (matchedFiles.isEmpty()) {
                if (!usedHeaderFallback) {
                    System.out.println("  [Prepare Guided] FILE_ACTIONS target did not match any workspace summary: " + rawLine.trim());
                }
                continue;
            }

            for (String canonicalFile : matchedFiles) {
                String lower = canonicalFile.toLowerCase(Locale.ROOT);
                FilePlan existing = plansByLower.get(lower);
                if (existing == null || modePriority(mode) > modePriority(existing.mode())) {
                    String effectiveInstr = instruction.isBlank() && (mode == FileActionMode.ADD || mode == FileActionMode.REPLACE)
                            ? latestTurnGuidance
                            : instruction;
                    plansByLower.put(lower, new FilePlan(mode, canonicalFile, effectiveInstr));
                }
            }
        }

        // Default every existing file in contextRelevantItems not explicitly routed to KEEP
        for (Utils.ManifestEntry entry : Utils.parseManifestItems(contextRelevantItems)) {
            String canonical = index.lowerFileToCanonicalName()
                    .getOrDefault(ensureCsExtension(entry.file()).toLowerCase(Locale.ROOT), ensureCsExtension(entry.file()));
            String fl = canonical.toLowerCase(Locale.ROOT);
            plansByLower.putIfAbsent(fl, new FilePlan(FileActionMode.KEEP, canonical, ""));
        }

        Set<String> dropFilesLower = collectFilesByMode(plansByLower, FileActionMode.DROP);

        Set<String> dropItemsLower = new LinkedHashSet<>();
        for (String tok : Utils.splitLineOrCsvNames(dropItemsRaw)) {
            if (tok.contains("::")) {
                String[] parts = tok.split("::", 2);
                String fLower = ensureCsExtension(parts[0].trim()).toLowerCase(Locale.ROOT);
                String sym = parts[1].trim();
                String bare = Utils.extractBareIdentifier(sym);
                if (!sym.isEmpty()) dropItemsLower.add(fLower + "::" + sym.toLowerCase(Locale.ROOT));
                if (!bare.isEmpty()) dropItemsLower.add(fLower + "::" + bare.toLowerCase(Locale.ROOT));
            } else {
                String bare = Utils.extractBareIdentifier(tok);
                dropItemsLower.add(tok.toLowerCase(Locale.ROOT));
                if (!bare.isEmpty()) dropItemsLower.add(bare.toLowerCase(Locale.ROOT));
            }
        }

        Set<String> findUsagesTokens = new LinkedHashSet<>();
        for (String tok : Utils.splitLineOrCsvNames(usagesRaw)) {
            String upper = tok.trim().toUpperCase(Locale.ROOT);
            if (upper.equals("ALL_CURRENT_VARIABLES") || upper.equals("ALL_CURRENT_ITEMS")) {
                findUsagesTokens.add(upper);
            } else {
                String bare = Utils.extractBareIdentifier(tok);
                if (!bare.isEmpty()) findUsagesTokens.add(bare);
            }
        }

        Set<String> usageScopeFiles = new LinkedHashSet<>();
        if (!findUsagesTokens.isEmpty()) {
            if (usageScopeRaw.isBlank() || containsAllToken(usageScopeRaw)
                    || usageScopeRaw.trim().equalsIgnoreCase("NONE")) {
                for (String f : index.lowerFileToCanonicalName().values()) {
                    if (!dropFilesLower.contains(f.toLowerCase(Locale.ROOT))) {
                        usageScopeFiles.add(f);
                    }
                }
            } else {
                usageScopeFiles.addAll(resolveFileTokens(usageScopeRaw, index, null, false));
                usageScopeFiles.removeIf(f -> dropFilesLower.contains(f.toLowerCase(Locale.ROOT)));
            }
        }

        boolean anyConcreteAction = !dropItemsLower.isEmpty() || !findUsagesTokens.isEmpty();
        if (!anyConcreteAction) {
            for (FilePlan fp : plansByLower.values()) {
                if (fp.mode() != FileActionMode.KEEP) {
                    anyConcreteAction = true;
                    break;
                }
            }
        }
        if (!anyConcreteAction) {
            System.out.println("  [Prepare Guided] WARNING: Router produced no concrete action; falling back to REPLACE scan on targeted file(s).");
            return buildFallbackGuidanceRoute(latestTurnGuidance, contextRelevantItems, index, missingSummaries);
        }

        return new GuidanceRoute(plansByLower, dropItemsLower, findUsagesTokens, usageScopeFiles);
    }

    private GuidanceRoute buildFallbackGuidanceRoute(
            String latestTurnGuidance,
            String contextRelevantItems,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries) {
        Map<String, FilePlan> plans = new LinkedHashMap<>();
        Set<String> targeted = detectMentionedFilesNoLlm(latestTurnGuidance, index, missingSummaries);
        if (targeted.isEmpty()) {
            for (Utils.ManifestEntry e : Utils.parseManifestItems(contextRelevantItems)) {
                String canonical = index.lowerFileToCanonicalName().get(ensureCsExtension(e.file()).toLowerCase(Locale.ROOT));
                if (canonical != null) targeted.add(canonical);
            }
        }
        if (targeted.isEmpty()) {
            targeted.addAll(index.lowerFileToCanonicalName().values());
        }

        FileActionMode fallbackMode = (contextRelevantItems == null || contextRelevantItems.isBlank())
                ? FileActionMode.ADD
                : FileActionMode.REPLACE;

        for (String f : targeted) {
            plans.put(f.toLowerCase(Locale.ROOT), new FilePlan(fallbackMode, f, latestTurnGuidance));
        }
        for (Utils.ManifestEntry e : Utils.parseManifestItems(contextRelevantItems)) {
            String canonical = index.lowerFileToCanonicalName()
                    .getOrDefault(ensureCsExtension(e.file()).toLowerCase(Locale.ROOT), ensureCsExtension(e.file()));
            plans.putIfAbsent(canonical.toLowerCase(Locale.ROOT), new FilePlan(FileActionMode.KEEP, canonical, ""));
        }
        return new GuidanceRoute(plans, Collections.emptySet(), Collections.emptySet(), Collections.emptySet());
    }

    private FileActionMode parseFileActionMode(String token) {
        if (token == null) return null;
        String upper = token.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("KEEP")) return FileActionMode.KEEP;
        if (upper.startsWith("DROP") || upper.startsWith("REMOVE")) return FileActionMode.DROP;
        if (upper.startsWith("REPLACE") || upper.startsWith("RESCAN_REPLACE") || upper.startsWith("FILTER")) return FileActionMode.REPLACE;
        if (upper.startsWith("ADD") || upper.startsWith("RESCAN_ADD")) return FileActionMode.ADD;
        return null;
    }

    private int modePriority(FileActionMode mode) {
        return switch (mode) {
            case REPLACE -> 4;
            case ADD -> 3;
            case DROP -> 2;
            case KEEP -> 1;
        };
    }

    private Set<String> collectFilesByMode(Map<String, FilePlan> plansByLower, FileActionMode targetMode) {
        Set<String> out = new LinkedHashSet<>();
        if (plansByLower == null) return out;
        for (var entry : plansByLower.entrySet()) {
            if (entry.getValue().mode() == targetMode) {
                out.add(entry.getKey());
            }
        }
        return out;
    }

    private String extractLineStartSection(String text, String targetHeader, List<String> allHeaders) {
        if (text == null || text.isBlank() || targetHeader == null || targetHeader.isBlank()) {
            return "";
        }
        String normTarget = targetHeader.trim().toUpperCase(Locale.ROOT);
        if (!normTarget.endsWith(":")) normTarget += ":";

        Set<String> stopSet = new HashSet<>();
        if (allHeaders != null) {
            for (String h : allHeaders) {
                if (h == null || h.isBlank()) continue;
                String nh = h.trim().toUpperCase(Locale.ROOT);
                if (!nh.endsWith(":")) nh += ":";
                stopSet.add(nh);
            }
        }
        stopSet.add(normTarget);

        String[] lines = text.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder();
        boolean capturing = false;

        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            String strippedLead = trimmed.replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "").trim();
            String upperLead = strippedLead.toUpperCase(Locale.ROOT);

            if (!capturing) {
                if (upperLead.startsWith(normTarget)) {
                    capturing = true;
                    String tail = strippedLead.substring(normTarget.length()).trim();
                    if (!tail.isEmpty()) {
                        out.append(tail).append('\n');
                    }
                }
            } else {
                boolean hitStop = false;
                for (String stop : stopSet) {
                    if (upperLead.startsWith(stop)) {
                        hitStop = true;
                        break;
                    }
                }
                if (hitStop) {
                    break;
                }
                out.append(rawLine).append('\n');
            }
        }
        return out.toString().trim();
    }

    private boolean containsAllToken(String raw) {
        if (raw == null || raw.isBlank()) return false;
        for (String tok : Utils.splitLineOrCsvNames(raw)) {
            if (tok.equalsIgnoreCase("ALL")) return true;
        }
        return false;
    }

    private Set<String> resolveFileTokens(
            String rawBlock,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries,
            boolean allowAllKeyword) {
        Set<String> resolved = new LinkedHashSet<>();
        if (rawBlock == null || rawBlock.isBlank()) return resolved;

        for (String rawTok : Utils.splitLineOrCsvNames(rawBlock)) {
            String cleaned = rawTok.trim().replaceAll("^[`'\"(]+|[`'\"),.;:]+$", "");
            if (cleaned.isEmpty() || cleaned.equalsIgnoreCase("NONE")) continue;
            if (cleaned.equalsIgnoreCase("ALL")) {
                if (allowAllKeyword) {
                    resolved.addAll(index.lowerFileToCanonicalName().values());
                }
                continue;
            }
            if (isSummaryPath(cleaned)) continue;

            String lower = cleaned.toLowerCase(Locale.ROOT);
            String asCsLower = ensureCsExtension(cleaned).toLowerCase(Locale.ROOT);
            String canonical = index.lowerFileToCanonicalName().get(asCsLower);
            if (canonical != null) {
                resolved.add(canonical);
                continue;
            }

            Set<String> byType = index.lowerTypeToFiles().get(lower);
            if (byType != null && !byType.isEmpty()) {
                resolved.addAll(byType);
                continue;
            }

            if (missingSummaries != null && lower.endsWith(".cs")) {
                missingSummaries.add(cleaned);
            }
        }
        return resolved;
    }

    private String buildWorkspaceCatalog(WorkspaceSummaryIndex index, boolean includeTypeNames) {
        StringBuilder sb = new StringBuilder();
        for (var entry : index.lowerFileToCanonicalName().entrySet()) {
            String lowerFile = entry.getKey();
            String canonicalFile = entry.getValue();
            sb.append("- ").append(canonicalFile);
            if (includeTypeNames) {
                SummarizerEngine.ParsedSummaryFile parsed = index.lowerFileToParsed().get(lowerFile);
                if (parsed != null) {
                    List<String> classNames = new ArrayList<>();
                    for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                        classNames.add(cls.name());
                    }
                    List<String> enumNames = parsed.topEnumNames();
                    if (!classNames.isEmpty() || !enumNames.isEmpty()) {
                        sb.append(" (");
                        if (!classNames.isEmpty()) {
                            sb.append("Classes: ").append(String.join(", ", classNames));
                        }
                        if (!enumNames.isEmpty()) {
                            if (!classNames.isEmpty()) sb.append(" | ");
                            sb.append("Enums: ").append(String.join(", ", enumNames));
                        }
                        sb.append(')');
                    }
                }
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    private String formatCompactIndexByFile(String manifest, WorkspaceSummaryIndex index) {
        List<Utils.ManifestEntry> items = Utils.parseManifestItems(manifest);
        if (items.isEmpty()) return "";
        Map<String, List<String>> byFile = new LinkedHashMap<>();
        for (Utils.ManifestEntry item : items) {
            String typePrefix = "VARIABLE".equals(item.type())
                    ? lookupVariableSimpleType(item, index)
                    : "";
            String displayName = (!typePrefix.isBlank() && !item.name().contains(" "))
                    ? (typePrefix + " " + item.name())
                    : item.name();
            String linesText = (item.startLine() == item.endLine())
                    ? ("Line " + item.startLine())
                    : ("Lines " + item.startLine() + "-" + item.endLine());
            String label = String.format("[%s] %s (%s)", item.type(), displayName, linesText);
            byFile.computeIfAbsent(item.file(), k -> new ArrayList<>()).add(label);
        }
        StringBuilder sb = new StringBuilder();
        for (var entry : byFile.entrySet()) {
            sb.append("- ").append(entry.getKey()).append(" (").append(entry.getValue().size()).append("): ")
              .append(String.join("; ", entry.getValue())).append('\n');
        }
        return sb.toString().trim();
    }

    private String formatCompactIndexForFileSplit(
            String manifest,
            String targetFile,
            boolean matchingFileOnly,
            WorkspaceSummaryIndex index) {
        List<Utils.ManifestEntry> items = Utils.parseManifestItems(manifest);
        if (items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Utils.ManifestEntry item : items) {
            boolean sameFile = item.file().equalsIgnoreCase(targetFile);
            if (sameFile != matchingFileOnly) continue;
            String typePrefix = "VARIABLE".equals(item.type())
                    ? lookupVariableSimpleType(item, index)
                    : "";
            String displayName = (!typePrefix.isBlank() && !item.name().contains(" "))
                    ? (typePrefix + " " + item.name())
                    : item.name();
            sb.append("- ").append(item.file())
              .append(" | ").append(item.type())
              .append(" | ").append(displayName)
              .append(" | Lines ").append(item.startLine()).append("-").append(item.endLine())
              .append('\n');
        }
        return sb.toString().trim();
    }

    private String lookupVariableSimpleType(Utils.ManifestEntry item, WorkspaceSummaryIndex index) {
        if (item == null) return "";
        if (index != null) {
            String fileLower = ensureCsExtension(item.file()).toLowerCase(Locale.ROOT);
            List<VerbatimSummaryEntry> entries = index.lowerFileToVerbatimEntries()
                    .getOrDefault(fileLower, Collections.emptyList());
            for (VerbatimSummaryEntry e : entries) {
                if (!"VARIABLE".equals(e.type())) continue;
                if (e.bareName().equalsIgnoreCase(item.bareName())
                        && linesOverlapOrClose(e.startLine(), e.endLine(), item.startLine(), item.endLine(), 2)) {
                    String st = parseVarDeclInfo(e.name()).simpleType();
                    if (!st.isBlank()) return st;
                }
            }
            for (VerbatimSummaryEntry e : entries) {
                if ("VARIABLE".equals(e.type()) && e.bareName().equalsIgnoreCase(item.bareName())) {
                    String st = parseVarDeclInfo(e.name()).simpleType();
                    if (!st.isBlank()) return st;
                }
            }
        }
        if (!item.codeSnippet().isBlank()) {
            return parseVarDeclInfo(item.codeSnippet()).simpleType();
        }
        return parseVarDeclInfo(item.name()).simpleType();
    }

    private static VarDeclInfo parseVarDeclInfo(String decl) {
        if (decl == null || decl.isBlank()) {
            return new VarDeclInfo("", "");
        }
        String lhs = decl.trim();
        int eqIdx = lhs.indexOf('=');
        if (eqIdx >= 0) {
            lhs = lhs.substring(0, eqIdx).trim();
        }
        if (lhs.endsWith(";")) {
            lhs = lhs.substring(0, lhs.length() - 1).trim();
        }

        while (true) {
            int sp = lhs.indexOf(' ');
            if (sp <= 0) break;
            String first = lhs.substring(0, sp).trim().toLowerCase(Locale.ROOT);
            if (CSHARP_MODIFIERS.contains(first)) {
                lhs = lhs.substring(sp + 1).trim();
            } else {
                break;
            }
        }

        Matcher tailIdent = Pattern.compile("^(.*?)\\s+(@?[A-Za-z_][A-Za-z0-9_]*)$").matcher(lhs);
        if (tailIdent.matches()) {
            String rawType = tailIdent.group(1).trim();
            String varName = tailIdent.group(2).trim();
            String simpleType = QUALIFIED_TYPE_SEGMENT_PATTERN.matcher(rawType).replaceAll("$1").trim();
            return new VarDeclInfo(simpleType, varName);
        }

        String bare = Utils.extractBareIdentifier(lhs);
        return new VarDeclInfo("", bare.isBlank() ? lhs : bare);
    }

    // =========================================================================
    // STRUCTURED CONSOLE PRESENTATION FOR PREPARE GATE (SECTIONED BY FILE)
    // =========================================================================

    private void printRelevantItemsStructured(String manifest) {
        List<Utils.ManifestEntry> items = Utils.parseManifestItems(manifest);
        if (items.isEmpty()) {
            System.out.println("Relevant Items Found:\n  (None)");
            return;
        }

        Map<String, List<Utils.ManifestEntry>> byFile = new LinkedHashMap<>();
        for (Utils.ManifestEntry item : items) {
            byFile.computeIfAbsent(item.file(), k -> new ArrayList<>()).add(item);
        }

        System.out.printf("Relevant Items Found (%d item(s) across %d file(s)):%n", items.size(), byFile.size());
        for (var entry : byFile.entrySet()) {
            System.out.printf("%n=== %s (%d item(s)) ===%n", entry.getKey(), entry.getValue().size());
            int idx = 1;
            for (Utils.ManifestEntry item : entry.getValue()) {
                String linesLabel = (item.startLine() == item.endLine())
                        ? ("Line " + item.startLine())
                        : ("Lines " + item.startLine() + "-" + item.endLine());
                System.out.printf("  %d. [%s] %s (%s)%n", idx++, item.type(), item.name(), linesLabel);
                if (!item.summary().isBlank()) {
                    System.out.printf("       Summary:    %s%n", item.summary());
                }
                if (!item.extraInfo().isBlank()) {
                    System.out.printf("       Extra Info: %s%n", item.extraInfo());
                }
                if (!item.codeSnippet().isBlank()) {
                    System.out.printf("       Snippet:    %s%n", item.codeSnippet());
                }
            }
        }
    }

    // =========================================================================
    // DETERMINISTIC ASSEMBLY & ROUTER-TRIGGERED AST USAGE SCAN (0 LLM CALLS)
    // =========================================================================

    private boolean isItemExplicitlyDropped(
            String file,
            String symbolName,
            Set<String> dropFilesLower,
            Set<String> dropItemsLower) {
        String fileLower = ensureCsExtension(file).toLowerCase(Locale.ROOT);
        if (dropFilesLower != null && dropFilesLower.contains(fileLower)) {
            return true;
        }
        if (dropItemsLower == null || dropItemsLower.isEmpty()) {
            return false;
        }
        String rawLower = symbolName.trim().toLowerCase(Locale.ROOT);
        String bareLower = Utils.extractBareIdentifier(symbolName).toLowerCase(Locale.ROOT);
        return dropItemsLower.contains(fileLower + "::" + rawLower)
                || (!bareLower.isEmpty() && dropItemsLower.contains(fileLower + "::" + bareLower))
                || dropItemsLower.contains(rawLower)
                || (!bareLower.isEmpty() && dropItemsLower.contains(bareLower));
    }

    private String assembleGuidedManifestNoLlm(
            String previousManifest,
            String newlyScannedManifest,
            Set<String> dropFilesLower,
            Set<String> dropItemsLower,
            Set<String> rescanReplaceFilesLower) {

        Map<String, String> mergedByKey = new LinkedHashMap<>();
        Map<String, String> priorReplaceExtraByKey = new LinkedHashMap<>();
        Set<String> priorManifestBareNamesLower = new HashSet<>();

        if (previousManifest != null && !previousManifest.isBlank()) {
            for (String rawLine : previousManifest.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || !line.contains("FILE:")) continue;
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
                if (!m.find()) continue;

                String file = ensureCsExtension(m.group(1).trim());
                String fileLower = file.toLowerCase(Locale.ROOT);
                String name = m.group(3).trim();
                String bareLower = Utils.extractBareIdentifier(name).toLowerCase(Locale.ROOT);
                if (!bareLower.isEmpty()) {
                    priorManifestBareNamesLower.add(bareLower);
                }

                if (isItemExplicitlyDropped(file, name, dropFilesLower, dropItemsLower)) continue;

                if (rescanReplaceFilesLower != null && rescanReplaceFilesLower.contains(fileLower)) {
                    String priorExtra = Utils.extractManifestField(line, "EXTRA_INFO");
                    if (!priorExtra.isBlank()) {
                        priorReplaceExtraByKey.putIfAbsent(extractItemKey(line), priorExtra);
                    }
                    continue;
                }
                mergedByKey.putIfAbsent(extractItemKey(line), line);
            }
        }

        if (newlyScannedManifest != null && !newlyScannedManifest.isBlank()) {
            for (String rawLine : newlyScannedManifest.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || !line.contains("FILE:")) continue;
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
                if (!m.find()) continue;

                String file = ensureCsExtension(m.group(1).trim());
                String name = m.group(3).trim();
                if (isItemExplicitlyDropped(file, name, dropFilesLower, dropItemsLower)) continue;

                String key = extractItemKey(line);
                String existing = mergedByKey.get(key);
                if (existing == null) {
                    mergedByKey.put(key, line);
                } else {
                    mergedByKey.put(key, mergeManifestEntryExtraInfo(existing, line));
                }
            }
        }

        // Preserve non-stale EXTRA_INFO on surviving REPLACE items when the fresh scan left EXTRA_INFO empty
        if (!priorReplaceExtraByKey.isEmpty() && !mergedByKey.isEmpty()) {
            Set<String> survivingBareNamesLower = new HashSet<>();
            for (String line : mergedByKey.values()) {
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
                if (!m.find()) continue;
                String bareLower = Utils.extractBareIdentifier(m.group(3).trim()).toLowerCase(Locale.ROOT);
                if (!bareLower.isEmpty()) {
                    survivingBareNamesLower.add(bareLower);
                }
            }

            Set<String> removedManifestBareNamesLower = new HashSet<>(priorManifestBareNamesLower);
            removedManifestBareNamesLower.removeAll(survivingBareNamesLower);

            for (var entry : mergedByKey.entrySet()) {
                String priorExtra = priorReplaceExtraByKey.get(entry.getKey());
                if (priorExtra == null || priorExtra.isBlank()) continue;

                String currentLine = entry.getValue();
                if (!Utils.extractManifestField(currentLine, "EXTRA_INFO").isBlank()) continue;

                String prunedExtra = pruneStaleUsesInExtraInfo(
                        priorExtra, removedManifestBareNamesLower, dropItemsLower);
                if (prunedExtra.isBlank()) continue;

                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(currentLine);
                if (m.find()) {
                    int s = Integer.parseInt(m.group(4));
                    int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;
                    String existingSummary = Utils.extractManifestField(currentLine, "SUMMARY");
                    if (existingSummary.isBlank()) {
                        existingSummary = Utils.extractManifestField(currentLine, "SUMMARY_EXCERPT");
                    }
                    entry.setValue(formatManifestEntry(
                            m.group(1).trim(), m.group(2).trim(), m.group(3).trim(),
                            s, e, existingSummary, prunedExtra));
                }
            }
        }

        return String.join("\n", mergedByKey.values());
    }

    private String pruneStaleUsesInExtraInfo(
            String priorExtra,
            Set<String> removedManifestBareNamesLower,
            Set<String> dropItemsLower) {
        if (priorExtra == null || priorExtra.isBlank()) return "";
        List<String> keptClauses = new ArrayList<>();
        for (String rawClause : priorExtra.split(";")) {
            String clause = rawClause.trim();
            if (clause.isEmpty()) continue;
            if (clause.toLowerCase(Locale.ROOT).startsWith("uses:")) {
                String body = clause.substring("uses:".length()).trim();
                List<String> keptSyms = new ArrayList<>();
                for (String sym : body.split(",")) {
                    String s = sym.trim();
                    if (s.isEmpty()) continue;
                    String bareLower = Utils.extractBareIdentifier(s).toLowerCase(Locale.ROOT);
                    boolean removed = (!bareLower.isEmpty() && removedManifestBareNamesLower.contains(bareLower))
                            || (!bareLower.isEmpty() && dropItemsLower != null && dropItemsLower.contains(bareLower))
                            || (dropItemsLower != null && dropItemsLower.contains(s.toLowerCase(Locale.ROOT)));
                    if (!removed) {
                        keptSyms.add(s);
                    }
                }
                if (!keptSyms.isEmpty()) {
                    keptClauses.add("Uses: " + String.join(", ", keptSyms));
                }
            } else {
                keptClauses.add(clause);
            }
        }
        return String.join("; ", keptClauses);
    }

    private String supplementWithWorkspaceSymbolUsagesNoLlm(
            String currentManifest,
            Set<String> findUsagesTokens,
            Set<String> usageScopeFiles,
            Set<String> dropFilesLower,
            Set<String> dropItemsLower,
            WorkspaceSummaryIndex index) {

        List<Utils.ManifestEntry> currentEntries = Utils.parseManifestItems(currentManifest);
        Set<String> symbolCandidates = new LinkedHashSet<>();

        for (String tok : findUsagesTokens) {
            if ("ALL_CURRENT_VARIABLES".equalsIgnoreCase(tok)) {
                for (Utils.ManifestEntry entry : currentEntries) {
                    if ("VARIABLE".equals(entry.type()) && entry.bareName().length() >= 2) {
                        symbolCandidates.add(entry.bareName());
                    }
                }
            } else if ("ALL_CURRENT_ITEMS".equalsIgnoreCase(tok)) {
                for (Utils.ManifestEntry entry : currentEntries) {
                    if (!isTypeDeclaration(entry.type()) && entry.bareName().length() >= 2) {
                        symbolCandidates.add(entry.bareName());
                    }
                }
            } else if (tok.length() >= 2 && !IGNORED_BCL_TYPES.contains(tok.toLowerCase(Locale.ROOT))) {
                symbolCandidates.add(tok);
            }
        }

        if (symbolCandidates.isEmpty()) {
            return currentManifest;
        }

        Set<String> targetFiles = new LinkedHashSet<>();
        if (usageScopeFiles != null && !usageScopeFiles.isEmpty()) {
            targetFiles.addAll(usageScopeFiles);
        } else {
            for (String f : index.lowerFileToCanonicalName().values()) {
                if (dropFilesLower == null || !dropFilesLower.contains(f.toLowerCase(Locale.ROOT))) {
                    targetFiles.add(f);
                }
            }
        }
        if (targetFiles.isEmpty()) {
            return currentManifest;
        }

        Map<String, List<String>> usagesBySymbol = DiffAndPatchManager.scanSymbolUsagesInWorkspace(
                workspaceDir, targetFiles, symbolCandidates);
        if (usagesBySymbol.isEmpty()) {
            return currentManifest;
        }

        Map<String, Set<String>> locationToUsedSymbols = new LinkedHashMap<>();
        for (var entry : usagesBySymbol.entrySet()) {
            String sym = entry.getKey();
            for (String loc : entry.getValue()) {
                locationToUsedSymbols.computeIfAbsent(loc, k -> new LinkedHashSet<>()).add(sym);
            }
        }

        Map<String, String> byKey = new LinkedHashMap<>();
        for (String rawLine : currentManifest.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (!line.isEmpty() && line.contains("FILE:")) {
                byKey.putIfAbsent(extractItemKey(line), line);
            }
        }

        int addedCount = 0;
        for (var locEntry : locationToUsedSymbols.entrySet()) {
            Matcher um = USAGE_ENTRY_PATTERN.matcher(locEntry.getKey().trim());
            if (!um.matches()) continue;

            String file = ensureCsExtension(um.group(1).trim());
            String methodName = um.group(2).trim();
            int startLine = Integer.parseInt(um.group(3));
            int endLine = um.group(4) != null ? Integer.parseInt(um.group(4)) : startLine;

            if (isItemExplicitlyDropped(file, methodName, dropFilesLower, dropItemsLower)) {
                continue;
            }

            String key = buildItemKey(file, "FUNCTION", methodName);
            String interactionNote = "Uses: " + String.join(", ", locEntry.getValue());

            String existing = byKey.get(key);
            if (existing != null) {
                String existingSummary = Utils.extractManifestField(existing, "SUMMARY");
                String existingExtra = Utils.extractManifestField(existing, "EXTRA_INFO");
                boolean alreadyMentioned = true;
                for (String usedSym : locEntry.getValue()) {
                    if (!Utils.containsWholeIdentifier(existingSummary + " " + existingExtra, usedSym, false)) {
                        alreadyMentioned = false;
                        break;
                    }
                }
                if (!alreadyMentioned) {
                    String newExtra = existingExtra.isBlank() ? interactionNote : (existingExtra + "; " + interactionNote);
                    Matcher em = Utils.MANIFEST_ITEM_PATTERN.matcher(existing);
                    if (em.find()) {
                        int s = Integer.parseInt(em.group(4));
                        int e = em.group(5) != null ? Integer.parseInt(em.group(5)) : s;
                        byKey.put(key, formatManifestEntry(file, "FUNCTION", em.group(3).trim(), s, e, existingSummary, newExtra));
                    }
                }
                continue;
            }

            String verbatimSummary = lookupVerbatimSummary(index, file, "FUNCTION", methodName, startLine, endLine);
            boolean summaryMentionsAll = true;
            for (String usedSym : locEntry.getValue()) {
                if (!Utils.containsWholeIdentifier(verbatimSummary, usedSym, false)) {
                    summaryMentionsAll = false;
                    break;
                }
            }
            String formatted = formatManifestEntry(
                    file, "FUNCTION", methodName, startLine, endLine,
                    verbatimSummary, summaryMentionsAll ? "" : interactionNote);
            byKey.put(key, formatted);
            addedCount++;
        }

        if (addedCount > 0) {
            System.out.printf("  -> [Symbol Usage Scan] Added %d interacting method(s) referencing %s (0 LLM calls).%n",
                    addedCount, symbolCandidates);
        }
        return String.join("\n", byKey.values());
    }

    // =========================================================================
    // WORKSPACE SUMMARY INDEX & VERBATIM ITEM SUMMARY EXTRACTION (0 LLM CALLS)
    // =========================================================================

    private WorkspaceSummaryIndex buildWorkspaceSummaryIndex(Path summaryDir) throws IOException {
        Map<String, Path> lowerFileToSummary = new LinkedHashMap<>();
        Map<String, String> lowerFileToCanonicalName = new LinkedHashMap<>();
        Map<String, SummarizerEngine.ParsedSummaryFile> lowerFileToParsed = new LinkedHashMap<>();
        Map<String, String> lowerFileToRawSummary = new LinkedHashMap<>();
        Map<String, List<VerbatimSummaryEntry>> lowerFileToVerbatimEntries = new LinkedHashMap<>();
        Map<String, Set<String>> lowerTypeToFiles = new LinkedHashMap<>();

        List<Path> summaryFiles;
        try (Stream<Path> s = Files.list(summaryDir)) {
            summaryFiles = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".summary"))
                    .sorted(PrepareStage::compareSummaryPathsBaseFirst)
                    .toList();
        }

        for (Path sumPath : summaryFiles) {
            String sumName = sumPath.getFileName().toString();
            String withoutSummary = sumName.substring(0, sumName.length() - ".summary".length());
            String canonicalFile = ensureCsExtension(withoutSummary);
            String lowerFile = canonicalFile.toLowerCase(Locale.ROOT);

            String rawSummary = Files.readString(sumPath).trim();
            SummarizerEngine.ParsedSummaryFile parsed = SummarizerEngine.parseSummaryFile(sumPath);
            List<VerbatimSummaryEntry> verbatimEntries = extractVerbatimEntries(rawSummary, parsed);

            lowerFileToSummary.put(lowerFile, sumPath);
            lowerFileToCanonicalName.put(lowerFile, canonicalFile);
            lowerFileToParsed.put(lowerFile, parsed);
            lowerFileToRawSummary.put(lowerFile, rawSummary);
            lowerFileToVerbatimEntries.put(lowerFile, verbatimEntries);

            if (parsed != null) {
                for (String enumName : parsed.topEnumNames()) {
                    if (enumName != null && !enumName.isBlank()) {
                        lowerTypeToFiles.computeIfAbsent(enumName.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>())
                                .add(canonicalFile);
                    }
                }
                for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                    if (cls.name() != null && !cls.name().isBlank()) {
                        lowerTypeToFiles.computeIfAbsent(cls.name().toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>())
                                .add(canonicalFile);
                    }
                }
            }
        }

        return new WorkspaceSummaryIndex(
                lowerFileToSummary,
                lowerFileToCanonicalName,
                lowerFileToParsed,
                lowerFileToRawSummary,
                lowerFileToVerbatimEntries,
                lowerTypeToFiles);
    }

    private static int compareSummaryPathsBaseFirst(Path a, Path b) {
        String sa = a.getFileName().toString().toLowerCase(Locale.ROOT);
        String sb = b.getFileName().toString().toLowerCase(Locale.ROOT);
        String stemA = sa.endsWith(".summary") ? sa.substring(0, sa.length() - ".summary".length()) : sa;
        String stemB = sb.endsWith(".summary") ? sb.substring(0, sb.length() - ".summary".length()) : sb;

        String rootA = stemA.contains(".") ? stemA.substring(0, stemA.indexOf('.')) : stemA;
        String rootB = stemB.contains(".") ? stemB.substring(0, stemB.indexOf('.')) : stemB;
        int rootCmp = rootA.compareTo(rootB);
        if (rootCmp != 0) return rootCmp;

        boolean dottedA = stemA.contains(".");
        boolean dottedB = stemB.contains(".");
        if (dottedA != dottedB) {
            return dottedA ? 1 : -1;
        }
        return stemA.compareTo(stemB);
    }

    private List<VerbatimSummaryEntry> extractVerbatimEntries(
            String rawSummary,
            SummarizerEngine.ParsedSummaryFile parsed) {
        List<VerbatimSummaryEntry> entries = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        if (rawSummary != null && !rawSummary.isBlank()) {
            String[] lines = rawSummary.split("\\r?\\n", -1);
            String currentVisibility = "";
            int i = 0;

            while (i < lines.length) {
                String trimmed = lines[i].trim();
                if (trimmed.isEmpty()) {
                    i++;
                    continue;
                }

                if (trimmed.equals("[PUBLIC]") || trimmed.equals("[PROTECTED]") || trimmed.equals("[PRIVATE]")) {
                    currentVisibility = trimmed.substring(1, trimmed.length() - 1).toLowerCase(Locale.ROOT);
                    i++;
                    continue;
                }

                if (trimmed.toUpperCase(Locale.ROOT).startsWith("VARIABLES:")) {
                    String varsBody = trimmed.substring("VARIABLES:".length()).trim();
                    Matcher vm = SUMMARY_VARIABLE_ITEM_PATTERN.matcher(varsBody);
                    while (vm.find()) {
                        String decl = Utils.collapseWhitespace(vm.group(1));
                        int lineNum = Integer.parseInt(vm.group(2));
                        if (decl.isEmpty()) continue;

                        String bareName = parseVarDeclInfo(decl).varName();
                        String verbatimText = currentVisibility.isEmpty()
                                ? decl
                                : (currentVisibility + " " + decl);
                        String key = "VARIABLE|" + bareName.toLowerCase(Locale.ROOT) + "|" + lineNum + "-" + lineNum;
                        if (seenKeys.add(key)) {
                            entries.add(new VerbatimSummaryEntry(
                                    "VARIABLE", decl, bareName, lineNum, lineNum, verbatimText));
                        }
                    }
                    i++;
                    continue;
                }

                Matcher fm = SUMMARY_FUNCTION_LINE_PATTERN.matcher(trimmed);
                if (fm.matches()) {
                    String sig = fm.group(1).trim();
                    int startLine = Integer.parseInt(fm.group(2));
                    int endLine = fm.group(3) != null ? Integer.parseInt(fm.group(3)) : startLine;
                    String fnSummary = Utils.collapseWhitespace(fm.group(4));
                    String bareName = Utils.extractBareIdentifier(sig);
                    String key = "FUNCTION|" + bareName.toLowerCase(Locale.ROOT) + "|" + startLine + "-" + endLine;
                    if (seenKeys.add(key)) {
                        entries.add(new VerbatimSummaryEntry(
                                "FUNCTION", sig, bareName, startLine, endLine, fnSummary));
                    }
                    i++;
                    continue;
                }

                Matcher hm = SUMMARY_HEADER_ENTRY_PATTERN.matcher(trimmed);
                if (hm.matches()) {
                    String type = Utils.normalizeItemType(hm.group(1));
                    String name = hm.group(2).trim();
                    int startLine = Integer.parseInt(hm.group(3));
                    int endLine = hm.group(4) != null ? Integer.parseInt(hm.group(4)) : startLine;
                    String sameLineTail = hm.group(5) == null ? "" : hm.group(5).trim();
                    if (sameLineTail.startsWith(":")) {
                        sameLineTail = sameLineTail.substring(1).trim();
                    }

                    StringBuilder fullSb = new StringBuilder();
                    if (!sameLineTail.isEmpty()) {
                        fullSb.append(sameLineTail);
                    }

                    int j = i + 1;
                    if ("ENUM".equals(type)) {
                        List<String> options = new ArrayList<>();
                        while (j < lines.length) {
                            String nextTrim = lines[j].trim();
                            if (!nextTrim.startsWith("- ")) break;
                            options.add(nextTrim.substring(2).trim());
                            j++;
                        }
                        if (!options.isEmpty()) {
                            if (!fullSb.isEmpty()) fullSb.append(": ");
                            fullSb.append("Values: ").append(String.join(", ", options));
                        }
                    } else if (isTypeDeclaration(type)) {
                        if (j < lines.length && lines[j].trim().toUpperCase(Locale.ROOT).startsWith("SUMMARY:")) {
                            String sumText = lines[j].trim().substring("SUMMARY:".length()).trim();
                            if (!sumText.isEmpty()) {
                                if (!fullSb.isEmpty()) fullSb.append(' ');
                                fullSb.append(sumText);
                            }
                            j++;
                        }
                    } else {
                        while (j < lines.length) {
                            String nextTrim = lines[j].trim();
                            if (nextTrim.isEmpty()
                                    || nextTrim.startsWith("===")
                                    || nextTrim.startsWith("---")
                                    || nextTrim.startsWith("[")
                                    || SUMMARY_FUNCTION_LINE_PATTERN.matcher(nextTrim).matches()
                                    || nextTrim.toUpperCase(Locale.ROOT).startsWith("VARIABLES:")
                                    || nextTrim.equalsIgnoreCase("FUNCTIONS:")) {
                                break;
                            }
                            if (!fullSb.isEmpty()) fullSb.append(' ');
                            fullSb.append(nextTrim);
                            j++;
                        }
                    }

                    String fullText = fullSb.isEmpty()
                            ? Utils.collapseWhitespace(trimmed)
                            : Utils.collapseWhitespace(fullSb.toString());
                    String bareName = "VARIABLE".equals(type)
                            ? parseVarDeclInfo(name).varName()
                            : Utils.extractBareIdentifier(name);
                    String key = type + "|" + bareName.toLowerCase(Locale.ROOT) + "|" + startLine + "-" + endLine;
                    if (seenKeys.add(key)) {
                        entries.add(new VerbatimSummaryEntry(type, name, bareName, startLine, endLine, fullText));
                    }
                    i = j;
                    continue;
                }

                i++;
            }
        }

        if (parsed != null) {
            for (String enumBlock : parsed.topEnumBlocks()) {
                Matcher em = Pattern.compile("\\[ENUM\\]\\s+(\\S+)\\s+\\[Lines?\\s+(\\d+)(?:-(\\d+))?\\]").matcher(enumBlock);
                if (em.find()) {
                    String name = em.group(1).trim();
                    int s = Integer.parseInt(em.group(2));
                    int e = em.group(3) != null ? Integer.parseInt(em.group(3)) : s;
                    String bareName = Utils.extractBareIdentifier(name);
                    String key = "ENUM|" + bareName.toLowerCase(Locale.ROOT) + "|" + s + "-" + e;
                    if (seenKeys.add(key)) {
                        entries.add(new VerbatimSummaryEntry(
                                "ENUM", name, bareName, s, e, formatEnumVerbatimSummary(enumBlock)));
                    }
                }
            }
            for (SummarizerEngine.ParsedSummaryClass cls : parsed.classes()) {
                String type = Utils.normalizeItemType(cls.type());
                String bareName = Utils.extractBareIdentifier(cls.name());
                String key = type + "|" + bareName.toLowerCase(Locale.ROOT)
                        + "|" + cls.startLine() + "-" + cls.endLine();
                if (seenKeys.add(key)) {
                    entries.add(new VerbatimSummaryEntry(
                            type, cls.name(), bareName,
                            cls.startLine(), cls.endLine(), Utils.collapseWhitespace(cls.summaryText())));
                }
            }
        }

        return entries;
    }

    private String formatEnumVerbatimSummary(String enumBlock) {
        if (enumBlock == null || enumBlock.isBlank()) return "";
        List<String> options = new ArrayList<>();
        for (String line : enumBlock.split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("- ")) {
                options.add(t.substring(2).trim());
            }
        }
        return options.isEmpty()
                ? Utils.collapseWhitespace(enumBlock)
                : ("Values: " + String.join(", ", options));
    }

    private String lookupVerbatimSummary(
            WorkspaceSummaryIndex index,
            String canonicalFile,
            String type,
            String name,
            int startLine,
            int endLine) {
        String normType = Utils.normalizeItemType(type);
        if ("VARIABLE".equals(normType)) {
            return "";
        }

        String lowerFile = canonicalFile.toLowerCase(Locale.ROOT);
        List<VerbatimSummaryEntry> entries = index.lowerFileToVerbatimEntries().getOrDefault(lowerFile, Collections.emptyList());
        String bareTarget = Utils.extractBareIdentifier(name);

        for (VerbatimSummaryEntry e : entries) {
            if (e.bareName().equalsIgnoreCase(bareTarget)
                    && typesCompatible(e.type(), normType)
                    && linesOverlapOrClose(e.startLine(), e.endLine(), startLine, endLine, 3)) {
                return e.fullText();
            }
        }

        for (VerbatimSummaryEntry e : entries) {
            if (e.bareName().equalsIgnoreCase(bareTarget)
                    && linesOverlapOrClose(e.startLine(), e.endLine(), startLine, endLine, 3)) {
                return e.fullText();
            }
        }

        for (VerbatimSummaryEntry e : entries) {
            if ((e.name().equalsIgnoreCase(name.trim()) || e.bareName().equalsIgnoreCase(bareTarget))
                    && typesCompatible(e.type(), normType)) {
                return e.fullText();
            }
        }

        if (startLine > 0) {
            for (VerbatimSummaryEntry e : entries) {
                if (e.startLine() == startLine && e.endLine() == endLine && typesCompatible(e.type(), normType)) {
                    return e.fullText();
                }
            }
        }

        for (VerbatimSummaryEntry e : entries) {
            if (e.bareName().equalsIgnoreCase(bareTarget)) {
                return e.fullText();
            }
        }

        String rawSummary = index.lowerFileToRawSummary().getOrDefault(lowerFile, "");
        if (!rawSummary.isBlank() && !bareTarget.isBlank()) {
            Pattern wholeWord = Utils.wholeIdentifierPattern(bareTarget, true);
            for (String line : rawSummary.split("\\r?\\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.toUpperCase(Locale.ROOT).startsWith("VARIABLES:")) continue;
                if (wholeWord.matcher(t).find()
                        && (startLine <= 0 || t.contains(String.valueOf(startLine)))) {
                    Matcher fm = SUMMARY_FUNCTION_LINE_PATTERN.matcher(t);
                    if (fm.matches()) {
                        return Utils.collapseWhitespace(fm.group(4));
                    }
                    return Utils.collapseWhitespace(t);
                }
            }
        }

        return "";
    }

    // =========================================================================
    // PHASE 1 TRIAGE & PHASE 2 SELECTION (VERTICAL VARIABLES + CONCRETE HINTS)
    // =========================================================================

    private String formatSummaryChunkForLlm(String summaryChunk) {
        if (summaryChunk == null || summaryChunk.isBlank()) return "";
        StringBuilder sb = new StringBuilder(summaryChunk.length() + 256);
        String[] lines = summaryChunk.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher m = VARIABLES_LINE_PATTERN.matcher(line);
            if (m.matches()) {
                String prefix = m.group(1);
                String varsBody = m.group(2).trim();
                Matcher vm = SUMMARY_VARIABLE_ITEM_PATTERN.matcher(varsBody);
                List<String> expanded = new ArrayList<>();
                while (vm.find()) {
                    String decl = Utils.collapseWhitespace(vm.group(1));
                    String lineNum = vm.group(2);
                    if (!decl.isEmpty()) {
                        expanded.add(decl + " [Line " + lineNum + "]");
                    }
                }
                if (!expanded.isEmpty()) {
                    String leadingWs = prefix.replaceFirst("\\S.*$", "");
                    sb.append(prefix).append("VARIABLES:\n");
                    for (String v : expanded) {
                        sb.append(leadingWs).append("  - ").append(v).append('\n');
                    }
                    continue;
                }
            }
            sb.append(line);
            if (i < lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    private String buildTriageContext(
            PromptLedger ledger,
            boolean isGuidedTurn,
            boolean isReplaceMode,
            String fileInstruction,
            String contextRelevantItems,
            String canonicalFile,
            WorkspaceSummaryIndex index) {
        if (!isGuidedTurn) {
            StringBuilder sb = new StringBuilder();
            sb.append("=== APPROVED UNDERSTANDING ===\n").append(ledger.getPrepareUnderstandingSlice());
            if (fileInstruction != null && !fileInstruction.isBlank()) {
                sb.append("\n\n=== CONCRETE SCAN HINT FOR ").append(canonicalFile).append(" ===\n")
                  .append(fileInstruction);
            }
            return sb.toString().trim();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("=== FILE-SPECIFIC GUIDANCE FOR ").append(canonicalFile)
          .append(" (HIGHEST PRIORITY — OVERRIDES APPROVED UNDERSTANDING ON CONFLICT) ===\n")
          .append(fileInstruction).append("\n\n");
        sb.append("SCAN MODE: ")
          .append(isReplaceMode
                  ? "REPLACE (select classes/enums whose members should be in the final list for this file)"
                  : "ADD (select classes/enums that may contain the additional item(s) requested above)")
          .append("\n\n");
        sb.append("=== APPROVED UNDERSTANDING (BACKGROUND REFERENCE) ===\n")
          .append(ledger.getPrepareUnderstandingSlice());
        if (!isReplaceMode) {
            String currentInFile = formatCompactIndexForFileSplit(contextRelevantItems, canonicalFile, true, index);
            if (!currentInFile.isBlank()) {
                sb.append("\n\n=== ALREADY KEPT ITEMS IN ").append(canonicalFile).append(" ===\n")
                  .append(currentInFile);
            }
        }
        return sb.toString().trim();
    }

    private TriageResult triageFileSummariesWithRecovery(
            String triageContext,
            boolean isGuidedTurn,
            boolean useThink,
            String fileHeader,
            List<String> topEnumBlocks,
            List<SummarizerEngine.ParsedSummaryClass> classes,
            int depth) {
        try {
            return triageFileSummaries(triageContext, isGuidedTurn, useThink, fileHeader, topEnumBlocks, classes);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth() || classes.size() < 2) {
                throw cle;
            }
            int mid = classes.size() / 2;
            System.out.printf("  [Stage 2 Split Recovery] Splitting Phase 1 triage into 2 halves (depth %d)...%n", depth + 1);
            TriageResult left = triageFileSummariesWithRecovery(
                    triageContext, isGuidedTurn, useThink, fileHeader, topEnumBlocks, classes.subList(0, mid), depth + 1);
            TriageResult right = triageFileSummariesWithRecovery(
                    triageContext, isGuidedTurn, useThink, fileHeader, Collections.emptyList(), classes.subList(mid, classes.size()), depth + 1);

            Set<String> detailed = new LinkedHashSet<>(left.detailedClassNames());
            detailed.addAll(right.detailedClassNames());
            Set<String> summaryOnly = new LinkedHashSet<>(left.summaryOnlyClassNames());
            summaryOnly.addAll(right.summaryOnlyClassNames());
            Set<String> enums = new LinkedHashSet<>(left.relevantEnumNames());
            enums.addAll(right.relevantEnumNames());
            return new TriageResult(left.allRelevant() && right.allRelevant(), detailed, summaryOnly, enums);
        }
    }

    private TriageResult triageFileSummaries(
            String triageContext,
            boolean isGuidedTurn,
            boolean useThink,
            String fileHeader,
            List<String> topEnumBlocks,
            List<SummarizerEngine.ParsedSummaryClass> classes) {

        String sysPrompt = isGuidedTurn
                ? """
                  Decide which classes/structs/enums in this C# file summary match FILE-SPECIFIC GUIDANCE (with APPROVED UNDERSTANDING as background reference).
                  Rules:
                  - Output DETAILED_CLASSES for classes whose individual members (methods/fields) must be scanned.
                  - Output SUMMARY_ONLY_CLASSES for classes where ONLY the high-level class summary is needed.
                  - Output RELEVANT_ENUMS for relevant top-level enums.
                  - Output NONE for any field with no matches. Do NOT summarize anything.
                  Output plain text ONLY (no ** bold or ### headings):
                  DETAILED_CLASSES: <comma-separated class names, ALL, or NONE>
                  SUMMARY_ONLY_CLASSES: <comma-separated class names, or NONE>
                  RELEVANT_ENUMS: <comma-separated enum names, ALL, or NONE>
                  """
                : """
                  Decide which classes/structs/enums in this C# file summary are relevant to APPROVED UNDERSTANDING and CONCRETE SCAN HINT.
                  Rules:
                  - Be selective: skip unrelated classes/enums.
                  - Output DETAILED_CLASSES for classes whose individual members (methods/fields) need to be inspected.
                  - Output SUMMARY_ONLY_CLASSES for classes where only the high-level class summary is needed as context.
                  - Output RELEVANT_ENUMS for relevant top-level enums.
                  - Output NONE if nothing in this file is relevant. Do NOT summarize anything.
                  Output plain text ONLY (no ** bold or ### headings):
                  DETAILED_CLASSES: <comma-separated class names, ALL, or NONE>
                  SUMMARY_ONLY_CLASSES: <comma-separated class names, or NONE>
                  RELEVANT_ENUMS: <comma-separated enum names, ALL, or NONE>
                  """;

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append(triageContext).append("\n\n=== FILE OVERVIEW ===\n");
        if (fileHeader != null && !fileHeader.isBlank()) {
            userPrompt.append(fileHeader).append("\n\n");
        }
        if (topEnumBlocks != null && !topEnumBlocks.isEmpty()) {
            userPrompt.append("Top-Level Enums:\n");
            for (String eb : topEnumBlocks) {
                userPrompt.append("- ").append(Utils.collapseWhitespace(eb)).append("\n");
            }
            userPrompt.append("\n");
        }
        userPrompt.append("Classes / Structs / Interfaces:\n");
        for (SummarizerEngine.ParsedSummaryClass cls : classes) {
            userPrompt.append(String.format("- [%s] %s [Lines %d-%d]: %s%n",
                    cls.type(), cls.name(), cls.startLine(), cls.endLine(), Utils.collapseWhitespace(cls.summaryText())));
        }

        String raw = useThink
                ? callThinkTracked(sysPrompt, userPrompt.toString())
                : llamaClient.chatCompletionNoThink(sysPrompt, userPrompt.toString());
        String normalized = stripMarkdownLabels(raw);

        List<String> triageHeaders = List.of("DETAILED_CLASSES:", "SUMMARY_ONLY_CLASSES:", "RELEVANT_ENUMS:");
        String detRaw = extractLineStartSection(normalized, "DETAILED_CLASSES:", triageHeaders);
        String sumRaw = extractLineStartSection(normalized, "SUMMARY_ONLY_CLASSES:", triageHeaders);
        String enumRaw = extractLineStartSection(normalized, "RELEVANT_ENUMS:", triageHeaders);

        boolean allRel = containsAllToken(detRaw);
        Set<String> detailed = Utils.splitLineOrCsvNames(detRaw);
        Set<String> summaryOnly = Utils.splitLineOrCsvNames(sumRaw);
        Set<String> enums = containsAllToken(enumRaw) ? parseAllEnumNamesFromBlocks(topEnumBlocks) : Utils.splitLineOrCsvNames(enumRaw);
        return new TriageResult(allRel, detailed, summaryOnly, enums);
    }

    private MemberScanResult scanClassChunkWithRecovery(
            PromptLedger ledger,
            boolean isGuidedTurn,
            boolean isReplaceMode,
            boolean useThink,
            String fileInstruction,
            String contextRelevantItems,
            String canonicalFile,
            String scopeLabel,
            String summaryChunk,
            WorkspaceSummaryIndex index,
            int depth) {
        try {
            return scanClassChunk(
                    ledger, isGuidedTurn, isReplaceMode, useThink, fileInstruction,
                    contextRelevantItems, canonicalFile, scopeLabel, summaryChunk, index);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            if (depth >= getActiveMaxContextSplitDepth() || summaryChunk == null || !summaryChunk.contains("\n")) {
                throw cle;
            }
            List<String> halves = splitTextInHalfLossless(summaryChunk);
            if (halves.size() < 2) {
                throw cle;
            }
            System.out.printf("  [Stage 2 Split Recovery] Splitting %s (%s) chunk in half (depth %d)...%n",
                    canonicalFile, scopeLabel, depth + 1);
            MemberScanResult left = scanClassChunkWithRecovery(
                    ledger, isGuidedTurn, isReplaceMode, useThink, fileInstruction,
                    contextRelevantItems, canonicalFile, scopeLabel, halves.get(0), index, depth + 1);
            MemberScanResult right = scanClassChunkWithRecovery(
                    ledger, isGuidedTurn, isReplaceMode, useThink, fileInstruction,
                    contextRelevantItems, canonicalFile, scopeLabel, halves.get(1), index, depth + 1);

            List<String> mergedItems = new ArrayList<>(left.items());
            Set<String> seen = new HashSet<>();
            for (String item : mergedItems) seen.add(extractItemKey(item));
            for (String item : right.items()) {
                if (seen.add(extractItemKey(item))) mergedItems.add(item);
            }
            Set<String> mergedRefs = new LinkedHashSet<>(left.referencedNames());
            mergedRefs.addAll(right.referencedNames());
            return new MemberScanResult(mergedItems, mergedRefs);
        }
    }

    private MemberScanResult scanClassChunk(
            PromptLedger ledger,
            boolean isGuidedTurn,
            boolean isReplaceMode,
            boolean useThink,
            String fileInstruction,
            String contextRelevantItems,
            String canonicalFile,
            String scopeLabel,
            String summaryChunk,
            WorkspaceSummaryIndex index) {

        String formattedChunk = formatSummaryChunkForLlm(summaryChunk);
        String sysPrompt;
        StringBuilder userPromptSb = new StringBuilder();

        if (isGuidedTurn) {
            if (isReplaceMode) {
                sysPrompt = """
                    Select ONLY the items from FILE SUMMARY CHUNK that belong in the final list for this file, obeying FILE-SPECIFIC GUIDANCE (highest priority — overrides APPROVED UNDERSTANDING wherever they conflict).
                    Rules:
                    - REPLACE MODE: Your ITEMS output will REPLACE all prior items for this file. Evaluate FILE SUMMARY CHUNK freshly against FILE-SPECIFIC GUIDANCE, include ONLY matching items, and STRICTLY OMIT every type, category, or symbol excluded by FILE-SPECIFIC GUIDANCE (output `NONE` if nothing in this chunk matches).
                    - Check each variable's C# type (e.g., `PictureBox` vs `TextBox` vs `Label` vs `Button` vs `CheckBox`) carefully before selecting it.
                    - DO NOT co-select unrelated helpers, boilerplate, or excluded variables merely because a selected function mentions them.
                    - DO NOT summarize, paraphrase, or repeat any item's existing summary text — Java attaches verbatim summaries automatically.
                    - Use the exact full filename (including all dots, e.g., `Form1.Designer.cs`) and exact symbol names/line ranges shown in FILE SUMMARY CHUNK.
                    - EXTRA_INFO: Keep ultra-concise (<= 12 words) ONLY when adding a fact NOT in the .summary file. Otherwise `NONE`.
                    - Output plain text ONLY (no ** bold or ### headings):
                    ITEMS:
                    - FILE: <ExactFileName.cs> | TYPE: <FUNCTION|VARIABLE|ENUM|CLASS|STRUCT|INTERFACE|RECORD> | NAME: <ExactSymbolName> | LINES: <start>-<end> | EXTRA_INFO: <short note or NONE>
                    (or NONE)
                    REFERENCED: NONE
                    """;

                userPromptSb.append("=== FILE-SPECIFIC GUIDANCE FOR ").append(canonicalFile)
                            .append(" (HIGHEST PRIORITY — OVERRIDES APPROVED UNDERSTANDING ON CONFLICT) ===\n")
                            .append(fileInstruction).append("\n\n");
                userPromptSb.append("=== APPROVED UNDERSTANDING (BACKGROUND REFERENCE — IGNORE ANY PART CONTRADICTED ABOVE) ===\n")
                            .append(ledger.getPrepareUnderstandingSlice()).append("\n\n");
            } else {
                sysPrompt = """
                    Find ONLY the NEW / ADDITIONAL item(s) in FILE SUMMARY CHUNK that specifically match ADD-SEARCH INSTRUCTION below.
                    Rules:
                    - ADD MODE: All existing items listed under ALREADY KEPT are automatically preserved by Java — DO NOT repeat them and DO NOT dump unrelated items from this file.
                    - Output ONLY the specific item(s) in FILE SUMMARY CHUNK that match ADD-SEARCH INSTRUCTION (output `NONE` if nothing in this chunk matches).
                    - DO NOT summarize, paraphrase, or repeat any item's existing summary text — Java attaches verbatim summaries automatically.
                    - Use the exact full filename (including all dots, e.g., `Form1.Designer.cs`) and exact symbol names/line ranges shown in FILE SUMMARY CHUNK.
                    - EXTRA_INFO: Keep ultra-concise (<= 12 words) ONLY when adding a fact NOT in the .summary file. Otherwise `NONE`.
                    - Output plain text ONLY (no ** bold or ### headings):
                    ITEMS:
                    - FILE: <ExactFileName.cs> | TYPE: <FUNCTION|VARIABLE|ENUM|CLASS|STRUCT|INTERFACE|RECORD> | NAME: <ExactSymbolName> | LINES: <start>-<end> | EXTRA_INFO: <short note or NONE>
                    (or NONE)
                    REFERENCED: NONE
                    """;

                userPromptSb.append("=== ADD-SEARCH INSTRUCTION FOR ").append(canonicalFile)
                            .append(" (FIND ONLY ITEMS MATCHING THIS) ===\n")
                            .append(fileInstruction).append("\n\n");

                String currentInThisFile = formatCompactIndexForFileSplit(contextRelevantItems, canonicalFile, true, index);
                if (!currentInThisFile.isBlank()) {
                    userPromptSb.append("=== ALREADY KEPT IN ").append(canonicalFile)
                                .append(" (PRESERVED AUTOMATICALLY — DO NOT REPEAT) ===\n")
                                .append(currentInThisFile).append("\n\n");
                }
            }

            String currentInOtherFiles = formatCompactIndexForFileSplit(contextRelevantItems, canonicalFile, false, index);
            if (!currentInOtherFiles.isBlank()) {
                userPromptSb.append("=== CURRENT ITEMS IN OTHER FILES (CROSS-REFERENCE ONLY) ===\n")
                            .append(currentInOtherFiles).append("\n\n");
            }
        } else {
            sysPrompt = """
                Select ONLY the items (functions, methods, properties, variables/fields, enums, or classes) from FILE SUMMARY CHUNK that match APPROVED UNDERSTANDING and CONCRETE SCAN HINT.
                Rules:
                - Follow CONCRETE SCAN HINT closely (especially which C# field types or methods to include vs. exclude).
                - Omit unrelated helpers, boilerplate lifecycle methods (such as Dispose), and any item types explicitly excluded by the criteria.
                - DO NOT summarize, paraphrase, or repeat any item's existing summary text — Java attaches verbatim summaries automatically.
                - Use the exact full filename (including all dots, e.g., `Form1.Designer.cs`) and exact symbol names/line ranges shown in FILE SUMMARY CHUNK.
                - EXTRA_INFO: Keep ultra-concise (<= 12 words) ONLY when adding a fact NOT in the .summary file (e.g., `Called by Form1.cs::Init`). Otherwise `NONE`.
                - REFERENCED: List ONLY external `.cs` filenames or custom class/enum type names directly needed for APPROVED UNDERSTANDING; NEVER list variables, fields, properties, UI controls, or method names. Otherwise `NONE`.
                - Output plain text ONLY (no ** bold or ### headings):
                ITEMS:
                - FILE: <ExactFileName.cs> | TYPE: <FUNCTION|VARIABLE|ENUM|CLASS|STRUCT|INTERFACE|RECORD> | NAME: <ExactSymbolName> | LINES: <start>-<end> | EXTRA_INFO: <short note or NONE>
                (or NONE)
                REFERENCED: <comma-separated external .cs filenames or custom class/enum names ONLY, or NONE>
                """;
            userPromptSb.append("=== APPROVED UNDERSTANDING ===\n")
                        .append(ledger.getPrepareUnderstandingSlice()).append("\n\n");
            if (fileInstruction != null && !fileInstruction.isBlank()) {
                userPromptSb.append("=== CONCRETE SCAN HINT FOR ").append(canonicalFile)
                            .append(" (FOLLOW CLOSELY) ===\n")
                            .append(fileInstruction).append("\n\n");
            }
        }

        userPromptSb.append("=== FILE SUMMARY CHUNK (").append(canonicalFile).append(" — ").append(scopeLabel).append(") ===\n")
                    .append(formattedChunk);

        String raw = useThink
                ? callThinkTracked(sysPrompt, userPromptSb.toString())
                : llamaClient.chatCompletionNoThink(sysPrompt, userPromptSb.toString());
        String normalized = stripMarkdownLabels(raw);

        List<String> scanHeaders = List.of("ITEMS:", "REFERENCED:");
        String itemsBlock = extractLineStartSection(normalized, "ITEMS:", scanHeaders);
        String referencedRaw = extractLineStartSection(normalized, "REFERENCED:", scanHeaders);

        String parseSource;
        if (!itemsBlock.isBlank()) {
            parseSource = EXPLICIT_NONE_LINE_PATTERN.matcher(itemsBlock.trim()).matches() ? "" : itemsBlock;
        } else {
            parseSource = normalized;
        }

        List<SelectedItem> selected = parseSelectedItems(parseSource, canonicalFile);
        List<String> enrichedManifestEntries = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        for (SelectedItem sel : selected) {
            String verbatimSummary = "VARIABLE".equals(sel.type())
                    ? ""
                    : lookupVerbatimSummary(
                            index, sel.file(), sel.type(), sel.name(), sel.startLine(), sel.endLine());
            String entry = formatManifestEntry(
                    sel.file(), sel.type(), sel.name(), sel.startLine(), sel.endLine(),
                    verbatimSummary, sel.extraInfo());
            if (seenKeys.add(extractItemKey(entry))) {
                enrichedManifestEntries.add(entry);
            }
        }

        Set<String> refs = Utils.splitLineOrCsvNames(referencedRaw);
        return new MemberScanResult(enrichedManifestEntries, refs);
    }

    // =========================================================================
    // DETERMINISTIC MANIFEST CLEANUP, COMPACT SNIPPETS & FILE ROUTING (0 LLM)
    // =========================================================================

    private Set<String> detectMentionedFilesNoLlm(
            String text,
            WorkspaceSummaryIndex index,
            Set<String> missingSummaries) {
        Set<String> seeds = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return seeds;
        }

        StringBuilder strippedExplicitCs = new StringBuilder();
        Matcher fm = CS_FILE_MENTION_PATTERN.matcher(text);
        while (fm.find()) {
            String rawFile = fm.group(1).trim();
            if (!isSummaryPath(rawFile)) {
                String lower = rawFile.toLowerCase(Locale.ROOT);
                String canonical = index.lowerFileToCanonicalName().get(lower);
                if (canonical != null) {
                    seeds.add(canonical);
                } else if (missingSummaries != null) {
                    missingSummaries.add(rawFile);
                }
            }
            fm.appendReplacement(strippedExplicitCs, " ");
        }
        fm.appendTail(strippedExplicitCs);
        String remainingText = strippedExplicitCs.toString();

        var stemEntries = new ArrayList<Map.Entry<String, String>>();
        for (var entry : index.lowerFileToCanonicalName().entrySet()) {
            String stem = stripLastExtension(entry.getKey());
            if (stem.length() >= 4 && !IGNORED_BCL_TYPES.contains(stem)) {
                stemEntries.add(Map.entry(stem, entry.getValue()));
            }
        }
        stemEntries.sort((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()));

        for (var stemEntry : stemEntries) {
            String stem = stemEntry.getKey();
            Pattern stemPat = Pattern.compile(
                    "(?i)(?<![A-Za-z0-9_.])" + Pattern.quote(stem) + "(?![A-Za-z0-9_]|\\.[A-Za-z_])"
            );
            Matcher sm = stemPat.matcher(remainingText);
            if (sm.find()) {
                seeds.add(stemEntry.getValue());
                if (stem.contains(".")) {
                    remainingText = stemPat.matcher(remainingText).replaceAll(" ");
                }
            }
        }

        for (var entry : index.lowerTypeToFiles().entrySet()) {
            String typeLower = entry.getKey();
            if (typeLower.length() < 4 || IGNORED_BCL_TYPES.contains(typeLower)) continue;
            if (Utils.containsWholeIdentifier(remainingText, typeLower, true)) {
                seeds.addAll(entry.getValue());
            }
        }
        return seeds;
    }

    private void enqueueReferencedFiles(
            Set<String> discoveredRefs,
            WorkspaceSummaryIndex index,
            Set<String> visitedFiles,
            ArrayDeque<String> queue,
            Set<String> missingSummaries,
            String currentFile,
            Set<String> keepFilesLower,
            Set<String> dropFilesLower) {
        if (discoveredRefs == null || discoveredRefs.isEmpty()) return;

        for (String ref : discoveredRefs) {
            String cleaned = ref.trim().replaceAll("^[`'\"(]+|[`'\"),.;:]+$", "");
            if (cleaned.isEmpty() || cleaned.equalsIgnoreCase("NONE")) continue;
            if (isSummaryPath(cleaned)) continue;
            if (cleaned.contains("::") || cleaned.contains("(") || cleaned.contains(" ")) continue;

            String lower = cleaned.toLowerCase(Locale.ROOT);
            if (IGNORED_BCL_TYPES.contains(lower)) continue;

            String asCsLower = ensureCsExtension(cleaned).toLowerCase(Locale.ROOT);
            String canonical = index.lowerFileToCanonicalName().get(asCsLower);
            if (canonical != null) {
                String canonicalLower = canonical.toLowerCase(Locale.ROOT);
                if (!canonical.equalsIgnoreCase(currentFile)
                        && !visitedFiles.contains(canonicalLower)
                        && (keepFilesLower == null || !keepFilesLower.contains(canonicalLower))
                        && (dropFilesLower == null || !dropFilesLower.contains(canonicalLower))
                        && !Utils.containsIgnoreCase(queue, canonical)) {
                    queue.add(canonical);
                }
                continue;
            }

            Set<String> byType = index.lowerTypeToFiles().get(lower);
            if (byType != null && !byType.isEmpty()) {
                for (String f : byType) {
                    String fl = f.toLowerCase(Locale.ROOT);
                    if (!f.equalsIgnoreCase(currentFile)
                            && !visitedFiles.contains(fl)
                            && (keepFilesLower == null || !keepFilesLower.contains(fl))
                            && (dropFilesLower == null || !dropFilesLower.contains(fl))
                            && !Utils.containsIgnoreCase(queue, f)) {
                        queue.add(f);
                    }
                }
                continue;
            }

            if (lower.endsWith(".cs")) {
                missingSummaries.add(cleaned);
            }
        }
    }

    private String filterRedundantClassSpans(String manifest) {
        if (manifest == null || manifest.isBlank()) return "";
        List<String> lines = new ArrayList<>();
        Map<String, List<int[]>> memberSpansByFile = new HashMap<>();

        for (String rawLine : manifest.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            lines.add(line);
            Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
            if (!m.find()) continue;
            String fileLower = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
            String type = Utils.normalizeItemType(m.group(2));
            int s = Integer.parseInt(m.group(4));
            int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;
            if (!isTypeDeclaration(type)) {
                memberSpansByFile.computeIfAbsent(fileLower, k -> new ArrayList<>()).add(new int[]{s, e});
            }
        }

        List<String> kept = new ArrayList<>(lines.size());
        for (String line : lines) {
            Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
            if (m.find()) {
                String fileLower = ensureCsExtension(m.group(1).trim()).toLowerCase(Locale.ROOT);
                String type = Utils.normalizeItemType(m.group(2));
                int s = Integer.parseInt(m.group(4));
                int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;
                String extraInfo = Utils.extractManifestField(line, "EXTRA_INFO");

                if (isTypeDeclaration(type) && extraInfo.isBlank()) {
                    List<int[]> members = memberSpansByFile.getOrDefault(fileLower, Collections.emptyList());
                    boolean enclosesMember = false;
                    for (int[] ms : members) {
                        if (ms[0] >= s && ms[1] <= e) {
                            enclosesMember = true;
                            break;
                        }
                    }
                    if (enclosesMember) {
                        continue;
                    }
                }
            }
            kept.add(line);
        }
        return String.join("\n", kept);
    }

    private String enrichManifestWithCompactSnippets(String manifest) {
        if (manifest == null || manifest.isBlank()) return "";
        int maxSnippetLines = Math.min(2, limits.getMaxDepSnippetLines());
        int maxSnippetChars = Math.min(180, Math.max(60, limits.getMaxReferenceContextChars() / 16));
        StringBuilder out = new StringBuilder();
        String[] lines = manifest.split("\\r?\\n", -1);

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;

            if (!line.toUpperCase(Locale.ROOT).contains("| CODE_SNIPPET:")) {
                Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(line);
                if (m.find()) {
                    String file = ensureCsExtension(m.group(1).trim());
                    int s = Integer.parseInt(m.group(4));
                    int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;
                    int span = e - s + 1;
                    if (span >= 1 && span <= maxSnippetLines) {
                        Path csFile = workspaceDir.resolve(file).toAbsolutePath().normalize();
                        if (Files.exists(csFile)) {
                            try {
                                String code = readLinesSlice(csFile, s, e);
                                String compact = Utils.collapseWhitespace(code);
                                if (!compact.isBlank() && compact.length() <= maxSnippetChars) {
                                    line = line + " | CODE_SNIPPET: " + compact;
                                }
                            } catch (IOException ignored) {
                            }
                        }
                    }
                }
            }

            if (!out.isEmpty()) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    // =========================================================================
    // CHECKPOINT & PARSING HELPERS
    // =========================================================================

    private List<String> encodeFilePlans(Map<String, FilePlan> plansByLower) {
        List<String> out = new ArrayList<>();
        if (plansByLower == null) return out;
        for (FilePlan fp : plansByLower.values()) {
            String cleanInstr = fp.instruction() == null ? "" : fp.instruction().replaceAll("[\\r\\n]+", " ").trim();
            out.add(fp.mode().name() + "|" + fp.canonicalFile() + "|" + cleanInstr);
        }
        return out;
    }

    private Map<String, FilePlan> decodeFilePlans(Collection<String> encoded) {
        Map<String, FilePlan> out = new LinkedHashMap<>();
        if (encoded == null) return out;
        for (String line : encoded) {
            if (line == null || !line.contains("|")) continue;
            String[] parts = line.split("\\|", 3);
            if (parts.length < 2) continue;
            FileActionMode mode = parseFileActionMode(parts[0].trim());
            String file = parts[1].trim();
            String instr = parts.length >= 3 ? parts[2].trim() : "";
            if (mode != null && !file.isEmpty()) {
                out.put(file.toLowerCase(Locale.ROOT), new FilePlan(mode, file, instr));
            }
        }
        return out;
    }

    private List<String> encodeInitialHints(Map<String, String> hintsByLower) {
        List<String> out = new ArrayList<>();
        if (hintsByLower == null) return out;
        for (var e : hintsByLower.entrySet()) {
            String cleanHint = e.getValue() == null ? "" : e.getValue().replaceAll("[\\r\\n]+", " ").trim();
            out.add(e.getKey() + "|" + cleanHint);
        }
        return out;
    }

    private Map<String, String> decodeInitialHints(Collection<String> encoded) {
        Map<String, String> out = new LinkedHashMap<>();
        if (encoded == null) return out;
        for (String line : encoded) {
            if (line == null || !line.contains("|")) continue;
            String[] parts = line.split("\\|", 2);
            String key = parts[0].trim().toLowerCase(Locale.ROOT);
            if (!key.isEmpty()) {
                out.put(key, parts.length >= 2 ? parts[1].trim() : "");
            }
        }
        return out;
    }

    private void publishCheckpoint(
            String spotSummary,
            String contextRelevantItems,
            String latestTurnGuidance,
            boolean isGuidedTurn,
            String mergedPrepareGuidance,
            boolean atGate,
            String finalManifest,
            boolean fellBackToNoThink,
            Collection<String> missingSummaries,
            Collection<String> seedFiles,
            Collection<String> queue,
            Collection<String> visitedFiles,
            String aggregatedRelevantItems,
            Map<String, FilePlan> filePlansByLower,
            Collection<String> routeDropItems,
            Collection<String> routeFindUsages,
            Collection<String> routeUsageScopeFiles,
            Map<String, String> initialHintsByFileLower) {
        if (checkpointManager == null) return;
        Map<String, String> st = new LinkedHashMap<>();
        st.put("contextRelevantItems", contextRelevantItems == null ? "" : contextRelevantItems);
        st.put("latestTurnGuidance", latestTurnGuidance == null ? "" : latestTurnGuidance);
        st.put("isGuidedTurn", String.valueOf(isGuidedTurn));
        st.put("mergedPrepareGuidance", mergedPrepareGuidance == null ? "" : mergedPrepareGuidance);
        st.put("activeMaxSummaryChunkChars", String.valueOf(activeMaxSummaryChunkChars));
        st.put("atGate", String.valueOf(atGate));
        st.put("finalManifest", finalManifest == null ? "" : finalManifest);
        st.put("fellBackToNoThink", String.valueOf(fellBackToNoThink));
        st.put("missingSummaries", StageCheckpointManager.encodeStringCollection(missingSummaries));
        st.put("seedFiles", StageCheckpointManager.encodeStringCollection(seedFiles));
        st.put("queue", StageCheckpointManager.encodeStringCollection(queue));
        st.put("visitedFiles", StageCheckpointManager.encodeStringCollection(visitedFiles));
        st.put("aggregatedRelevantItems", aggregatedRelevantItems == null ? "" : aggregatedRelevantItems);
        st.put("routeFilePlans", StageCheckpointManager.encodeStringCollection(encodeFilePlans(filePlansByLower)));
        st.put("routeDropItems", StageCheckpointManager.encodeStringCollection(routeDropItems));
        st.put("routeFindUsages", StageCheckpointManager.encodeStringCollection(routeFindUsages));
        st.put("routeUsageScopeFiles", StageCheckpointManager.encodeStringCollection(routeUsageScopeFiles));
        st.put("initialTriageHints", StageCheckpointManager.encodeStringCollection(encodeInitialHints(initialHintsByFileLower)));
        checkpointManager.updateLiveSnapshot(getStageNumber(), getStageName(), spotSummary, st);
    }

    private List<SelectedItem> parseSelectedItems(String rawBlock, String defaultFile) {
        List<SelectedItem> items = new ArrayList<>();
        if (rawBlock == null || rawBlock.isBlank()) return items;
        String pinnedFile = (defaultFile != null && !defaultFile.isBlank())
                ? ensureCsExtension(defaultFile)
                : "";

        for (String rawLine : rawBlock.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || EXPLICIT_NONE_LINE_PATTERN.matcher(line).matches()) continue;
            line = line.replaceFirst("^(?:[-*•]|\\d+[.)])\\s*", "").trim();

            if (!line.contains("|")) {
                if (!pinnedFile.isEmpty()) {
                    Matcher rm = RAW_ITEM_FALLBACK_PATTERN.matcher(line);
                    if (rm.matches()) {
                        String lhs = rm.group(1).trim();
                        int s = Integer.parseInt(rm.group(2));
                        int e = rm.group(3) != null ? Integer.parseInt(rm.group(3)) : s;
                        if (lhs.startsWith("[") && lhs.contains("]")) {
                            int close = lhs.indexOf(']');
                            String tag = Utils.normalizeItemType(lhs.substring(1, close));
                            String sym = lhs.substring(close + 1).trim();
                            if (!sym.isEmpty()) {
                                items.add(new SelectedItem(pinnedFile, tag, sym, Math.min(s, e), Math.max(s, e), ""));
                            }
                        } else if (lhs.contains("(")) {
                            items.add(new SelectedItem(pinnedFile, "FUNCTION", lhs, Math.min(s, e), Math.max(s, e), ""));
                        } else {
                            String varName = parseVarDeclInfo(lhs).varName();
                            if (!varName.isEmpty()) {
                                items.add(new SelectedItem(pinnedFile, "VARIABLE", varName, Math.min(s, e), Math.max(s, e), ""));
                            }
                        }
                    }
                }
                continue;
            }

            String file = pinnedFile;
            String type = "FUNCTION";
            String name = "";
            int startLine = 1;
            int endLine = 1;
            String extraInfo = "";

            for (String part : Utils.MANIFEST_FIELD_SPLIT_PATTERN.split(line)) {
                String p = part.trim();
                int colon = p.indexOf(':');
                if (colon <= 0) continue;
                String key = p.substring(0, colon).trim().toUpperCase(Locale.ROOT);
                String val = p.substring(colon + 1).trim();
                switch (key) {
                    case "FILE" -> {
                        if (pinnedFile.isEmpty()) {
                            file = ensureCsExtension(val);
                        }
                    }
                    case "TYPE" -> type = Utils.normalizeItemType(val);
                    case "NAME" -> name = val;
                    case "LINES" -> {
                        Matcher lm = Pattern.compile("(\\d+)(?:\\s*-\\s*(\\d+))?").matcher(val);
                        if (lm.find()) {
                            startLine = Integer.parseInt(lm.group(1));
                            endLine = lm.group(2) != null ? Integer.parseInt(lm.group(2)) : startLine;
                        }
                    }
                    case "EXTRA_INFO" -> {
                        if (!val.isBlank() && !val.equalsIgnoreCase("NONE")) {
                            extraInfo = compactLlmExtraInfo(val);
                        }
                    }
                    default -> { }
                }
            }

            if (file.isBlank() || name.isBlank() || isSummaryPath(file)) continue;
            items.add(new SelectedItem(file, type, name, Math.min(startLine, endLine), Math.max(startLine, endLine), extraInfo));
        }
        return items;
    }

    private String compactLlmExtraInfo(String raw) {
        String collapsed = Utils.collapseWhitespace(raw);
        int maxExtraChars = Math.max(80, limits.getMaxReferenceContextChars() / 16);
        if (collapsed.length() <= maxExtraChars) {
            return collapsed;
        }
        int cut = collapsed.lastIndexOf(' ', maxExtraChars);
        if (cut < maxExtraChars / 2) cut = maxExtraChars;
        return collapsed.substring(0, cut).trim() + "...";
    }

    private String formatManifestEntry(
            String file,
            String type,
            String name,
            int startLine,
            int endLine,
            String fullVerbatimSummary,
            String extraInfo) {
        StringBuilder sb = new StringBuilder();
        sb.append("- FILE: ").append(ensureCsExtension(file))
          .append(" | TYPE: ").append(Utils.normalizeItemType(type))
          .append(" | NAME: ").append(name.trim())
          .append(" | LINES: ").append(startLine).append("-").append(endLine);
        if (fullVerbatimSummary != null && !fullVerbatimSummary.isBlank()) {
            sb.append(" | SUMMARY: ").append(Utils.collapseWhitespace(fullVerbatimSummary));
        }
        if (extraInfo != null && !extraInfo.isBlank()
                && !extraInfo.equalsIgnoreCase("NONE")
                && !extraInfo.equalsIgnoreCase("KEEP")) {
            sb.append(" | EXTRA_INFO: ").append(Utils.collapseWhitespace(extraInfo));
        }
        return sb.toString();
    }

    private String mergeManifestEntryExtraInfo(String existingEntry, String newEntry) {
        String existingExtra = Utils.extractManifestField(existingEntry, "EXTRA_INFO");
        String newExtra = Utils.extractManifestField(newEntry, "EXTRA_INFO");
        if (newExtra.isBlank()) return existingEntry;
        if (existingExtra.isBlank()) return newEntry;
        if (existingExtra.contains(newExtra)) return existingEntry;
        String existingSummary = Utils.extractManifestField(existingEntry, "SUMMARY");
        if (existingSummary.isBlank()) existingSummary = Utils.extractManifestField(existingEntry, "SUMMARY_EXCERPT");
        Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(existingEntry);
        if (!m.find()) return newEntry;
        int s = Integer.parseInt(m.group(4));
        int e = m.group(5) != null ? Integer.parseInt(m.group(5)) : s;
        return formatManifestEntry(m.group(1).trim(), m.group(2).trim(), m.group(3).trim(),
                s, e, existingSummary, existingExtra + "; " + newExtra);
    }

    private String extractItemKey(String manifestLine) {
        Matcher m = Utils.MANIFEST_ITEM_PATTERN.matcher(manifestLine == null ? "" : manifestLine.trim());
        if (m.find()) {
            return buildItemKey(m.group(1).trim(), m.group(2).trim(), m.group(3).trim());
        }
        return manifestLine == null ? "" : manifestLine.trim().toLowerCase(Locale.ROOT);
    }

    private String buildItemKey(String file, String type, String name) {
        return ensureCsExtension(file).toLowerCase(Locale.ROOT)
                + "|" + Utils.normalizeItemType(type)
                + "|" + Utils.extractBareIdentifier(name).toLowerCase(Locale.ROOT);
    }

    private boolean isTypeDeclaration(String normType) {
        return "CLASS".equals(normType) || "STRUCT".equals(normType)
                || "INTERFACE".equals(normType) || "RECORD".equals(normType);
    }

    private boolean typesCompatible(String a, String b) {
        return Utils.normalizeItemType(a).equals(Utils.normalizeItemType(b));
    }

    private boolean linesOverlapOrClose(int s1, int e1, int s2, int e2, int tolerance) {
        return s1 <= e2 + tolerance && s2 <= e1 + tolerance;
    }

    private Set<String> parseAllEnumNamesFromBlocks(List<String> enumBlocks) {
        Set<String> names = new LinkedHashSet<>();
        if (enumBlocks == null) return names;
        for (String eb : enumBlocks) {
            Matcher em = Pattern.compile("\\[ENUM\\]\\s+(\\S+)").matcher(eb);
            if (em.find()) names.add(em.group(1).trim());
        }
        return names;
    }
}