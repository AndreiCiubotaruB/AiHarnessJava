import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class DiffAndPatchManager {

    private static final String DIFF_DIR = "Diffs";
    private static final int MAX_MYERS_EDIT_DISTANCE = 2500;
    private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@$");
    private static final Pattern LINE_ANCHOR_PATTERN = Pattern.compile(
            "(?i)^(?:lines?|l)\\s*(\\d+)(?:\\s*-\\s*(\\d+))?(?:\\s*(?:::|\\||—|-)\\s*(.+))?$"
    );
    private static final Pattern CONTROL_PROP_ASSIGN_PATTERN = Pattern.compile(
            "^this\\.([A-Za-z_][A-Za-z0-9_]*)\\.[A-Za-z_][A-Za-z0-9_]*\\s*(?:=|\\+=)"
    );
    private static final Set<String> IGNORED_WALK_DIRS = Set.of(
            "HarnessState", "SummarizedCS", ".git", "bin", "obj", ".vs", "node_modules"
    );

    public enum ActionType {
        MODIFY,
        INSERT_BEFORE,
        INSERT_AFTER,
        CREATE_FILE
    }

    public static class PlanStep {
        public final int stepNumber;
        public final ActionType actionType;
        public final String file;
        public final String targetName;
        public int startLine;
        public int endLine;
        public String conceptualChange;

        public PlanStep(int stepNumber, ActionType actionType, String file, String targetName,
                        int startLine, int endLine, String conceptualChange) {
            this.stepNumber = stepNumber;
            this.actionType = actionType;
            this.file = file;
            this.targetName = targetName;
            this.startLine = startLine;
            this.endLine = endLine;
            this.conceptualChange = conceptualChange;
        }
    }

    public record StepApplyResult(String stepDiff, int anchorLine, int delta) {}
    public record LiveLineSpan(int startLine, int endLine) {}
    public record AnchorResolution(LiveLineSpan span, boolean ambiguous, String pinnedAnchorText, String detail) {}
    public record SelectiveRollbackResult(
            Set<Integer> removedStepNumbers,
            Map<Integer, LiveLineSpan> keptStepSpans) {}

    public record SimulatedFileState(
            boolean exists,
            List<String> lines,
            List<AppliedStepRecord> keptHistory,
            Set<Integer> removedStepNumbers) {}

    public record AppliedStepRecord(
            int stepNumber,
            ActionType actionType,
            String file,
            String targetName,
            int startLine,
            int endLine,
            List<String> generatedLines,
            List<String> replacedLines,
            String anchorLineText) {}

    private record DiffEntry(String op, int oldIdxBefore, int newIdxBefore) {}
    private record FileFormat(boolean hasBom, String lineSeparator) {}
    private record OriginalSnapshot(boolean existed, List<String> lines, FileFormat format) {}
    private record RollbackSimulation(
            boolean fileExistsInRebuilt,
            List<String> rebuiltLines,
            List<AppliedStepRecord> keptHistory,
            Set<Integer> actuallyRemoved,
            Map<Integer, LiveLineSpan> keptSpans) {}

    private final Map<Path, OriginalSnapshot> originalSnapshots = new LinkedHashMap<>();
    private final Map<Path, List<AppliedStepRecord>> appliedHistory = new LinkedHashMap<>();

    private volatile boolean rolledBackAll = false;

    public boolean wasRolledBack() {
        return rolledBackAll;
    }

    private FileFormat detectFileFormat(Path file) throws IOException {
        if (!Files.exists(file)) {
            return new FileFormat(true, "\r\n");
        }
        byte[] bytes = Files.readAllBytes(file);
        boolean hasBom = bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF;
        String raw = new String(bytes, StandardCharsets.UTF_8);
        String lineSep = raw.contains("\r\n") ? "\r\n" : (raw.contains("\n") ? "\n" : "\r\n");
        return new FileFormat(hasBom, lineSep);
    }

    private List<String> readNormalizedLines(Path file) throws IOException {
        if (!Files.exists(file)) {
            return new ArrayList<>();
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.startsWith("\uFEFF")) {
            raw = raw.substring(1);
        }
        if (raw.isEmpty()) {
            return new ArrayList<>();
        }
        String[] split = raw.split("\\r?\\n", -1);
        List<String> lines = new ArrayList<>(Arrays.asList(split));
        if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty() && (raw.endsWith("\n") || raw.endsWith("\r\n"))) {
            lines.remove(lines.size() - 1);
        }
        return lines;
    }

    private void writeFormattedLines(Path file, List<String> lines, FileFormat format) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (format.hasBom()) {
            sb.append('\uFEFF');
        }
        for (int i = 0; i < lines.size(); i++) {
            sb.append(lines.get(i));
            if (i < lines.size() - 1 || !lines.isEmpty()) {
                sb.append(format.lineSeparator());
            }
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public void initDiffTracking(Set<Path> csFiles) throws IOException {
        rolledBackAll = false;
        originalSnapshots.clear();
        appliedHistory.clear();
        for (Path csFile : csFiles) {
            trackFileIfAbsent(csFile);
        }
    }

    public String exportTrackingState() {
        StringBuilder sb = new StringBuilder();
        for (var entry : originalSnapshots.entrySet()) {
            Path p = entry.getKey();
            OriginalSnapshot snap = entry.getValue();
            sb.append("SNAP|")
              .append(StageCheckpointManager.encodeString(p.toString())).append('|')
              .append(snap.existed()).append('|')
              .append(snap.format().hasBom()).append('|')
              .append(StageCheckpointManager.encodeString(snap.format().lineSeparator())).append('|')
              .append(StageCheckpointManager.encodeString(
                      StageCheckpointManager.encodeStringCollection(snap.lines())))
              .append('\n');
        }
        for (var entry : appliedHistory.entrySet()) {
            Path p = entry.getKey();
            for (AppliedStepRecord rec : entry.getValue()) {
                sb.append("HIST|")
                  .append(StageCheckpointManager.encodeString(p.toString())).append('|')
                  .append(rec.stepNumber()).append('|')
                  .append(rec.actionType().name()).append('|')
                  .append(StageCheckpointManager.encodeString(rec.file())).append('|')
                  .append(StageCheckpointManager.encodeString(rec.targetName())).append('|')
                  .append(rec.startLine()).append('|')
                  .append(rec.endLine()).append('|')
                  .append(StageCheckpointManager.encodeString(
                          StageCheckpointManager.encodeStringCollection(rec.generatedLines()))).append('|')
                  .append(StageCheckpointManager.encodeString(
                          StageCheckpointManager.encodeStringCollection(rec.replacedLines()))).append('|')
                  .append(StageCheckpointManager.encodeString(rec.anchorLineText()))
                  .append('\n');
            }
        }
        return sb.toString();
    }

    public void restoreTrackingState(String serialized) {
        rolledBackAll = false;
        originalSnapshots.clear();
        appliedHistory.clear();
        if (serialized == null || serialized.isBlank()) {
            return;
        }
        for (String line : serialized.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\|", -1);
            if (parts.length == 6 && "SNAP".equals(parts[0])) {
                Path p = Paths.get(StageCheckpointManager.decodeString(parts[1])).toAbsolutePath().normalize();
                boolean existed = Boolean.parseBoolean(parts[2]);
                boolean hasBom = Boolean.parseBoolean(parts[3]);
                String lineSep = StageCheckpointManager.decodeString(parts[4]);
                List<String> lines = StageCheckpointManager.decodeStringList(
                        StageCheckpointManager.decodeString(parts[5]));
                originalSnapshots.put(p, new OriginalSnapshot(existed, List.copyOf(lines), new FileFormat(hasBom, lineSep)));
                appliedHistory.computeIfAbsent(p, k -> new ArrayList<>());
            } else if (parts.length == 11 && "HIST".equals(parts[0])) {
                Path p = Paths.get(StageCheckpointManager.decodeString(parts[1])).toAbsolutePath().normalize();
                int stepNumber = Integer.parseInt(parts[2]);
                ActionType actionType = ActionType.valueOf(parts[3]);
                String file = StageCheckpointManager.decodeString(parts[4]);
                String targetName = StageCheckpointManager.decodeString(parts[5]);
                int startLine = Integer.parseInt(parts[6]);
                int endLine = Integer.parseInt(parts[7]);
                List<String> genLines = StageCheckpointManager.decodeStringList(
                        StageCheckpointManager.decodeString(parts[8]));
                List<String> repLines = StageCheckpointManager.decodeStringList(
                        StageCheckpointManager.decodeString(parts[9]));
                String anchorLineText = StageCheckpointManager.decodeString(parts[10]);
                appliedHistory.computeIfAbsent(p, k -> new ArrayList<>()).add(new AppliedStepRecord(
                        stepNumber, actionType, file, targetName, startLine, endLine,
                        List.copyOf(genLines), List.copyOf(repLines), anchorLineText));
            }
        }
    }

    public void trackFileIfAbsent(Path csFile) throws IOException {
        Path normalized = csFile.toAbsolutePath().normalize();
        if (originalSnapshots.containsKey(normalized)) {
            return;
        }
        Path diffPath = getDiffPath(normalized);
        Files.deleteIfExists(diffPath);
        boolean exists = Files.exists(normalized);
        FileFormat format = detectFileFormat(normalized);
        List<String> origLines = exists ? readNormalizedLines(normalized) : Collections.emptyList();
        originalSnapshots.put(normalized, new OriginalSnapshot(exists, List.copyOf(origLines), format));
        appliedHistory.put(normalized, new ArrayList<>());
    }

    public List<Integer> getAppliedStepNumbers(Path csFile) {
        if (csFile == null) return Collections.emptyList();
        Path normalized = csFile.toAbsolutePath().normalize();
        List<AppliedStepRecord> history = appliedHistory.getOrDefault(normalized, Collections.emptyList());
        List<Integer> nums = new ArrayList<>(history.size());
        for (AppliedStepRecord r : history) {
            nums.add(r.stepNumber());
        }
        return nums;
    }

    /**
     * Deterministically computes the exact current 1-based live line span owned by {@code stepNumber}
     * on disk by replaying {@code appliedHistory} onto {@code originalSnapshots} (0 LLM calls).
     */
    public Optional<LiveLineSpan> getLiveSpanOfAppliedStep(Path csFile, int stepNumber) {
        if (csFile == null || stepNumber <= 0) {
            return Optional.empty();
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        List<AppliedStepRecord> history = appliedHistory.get(normalized);
        if (snapshot == null || history == null || history.isEmpty()) {
            return Optional.empty();
        }

        List<Integer> lineOwners = new ArrayList<>(snapshot.existed() ? snapshot.lines().size() : 0);
        if (snapshot.existed()) {
            for (int i = 0; i < snapshot.lines().size(); i++) {
                lineOwners.add(-1);
            }
        }

        for (AppliedStepRecord rec : history) {
            int newCount = rec.generatedLines().size();
            List<Integer> owned = Collections.nCopies(newCount, rec.stepNumber());
            if (rec.actionType() == ActionType.CREATE_FILE) {
                lineOwners = new ArrayList<>(owned);
            } else if (rec.actionType() == ActionType.INSERT_BEFORE) {
                int insertIdx = Math.max(0, Math.min(rec.startLine() - 1, lineOwners.size()));
                lineOwners.addAll(insertIdx, owned);
            } else if (rec.actionType() == ActionType.INSERT_AFTER) {
                int insertIdx = Math.max(0, Math.min(rec.endLine(), lineOwners.size()));
                lineOwners.addAll(insertIdx, owned);
            } else {
                int startIdx = Math.max(0, Math.min(rec.startLine() - 1, lineOwners.size()));
                int endIdx = Math.max(startIdx - 1, Math.min(rec.endLine() - 1, lineOwners.size() - 1));
                if (endIdx >= startIdx) {
                    lineOwners.subList(startIdx, endIdx + 1).clear();
                }
                lineOwners.addAll(startIdx, owned);
            }
        }

        int firstIdx = -1;
        int lastIdx = -1;
        for (int i = 0; i < lineOwners.size(); i++) {
            if (lineOwners.get(i) == stepNumber) {
                if (firstIdx == -1) firstIdx = i;
                lastIdx = i;
            }
        }
        if (firstIdx == -1) {
            return Optional.empty();
        }
        return Optional.of(new LiveLineSpan(firstIdx + 1, lastIdx + 1));
    }

    /**
     * Undoes ONLY the most recently applied patch record on {@code csFile} when it belongs to
     * {@code expectedStepNumber}, replaying the remaining history cleanly from {@code originalSnapshots}
     * (0 LLM calls, preserves all other steps and any earlier accepted records for the same step).
     */
    public boolean popLastAppliedRecord(Path csFile, int expectedStepNumber) throws IOException {
        if (csFile == null) return false;
        Path normalized = csFile.toAbsolutePath().normalize();
        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        List<AppliedStepRecord> history = appliedHistory.get(normalized);
        if (snapshot == null || history == null || history.isEmpty()) {
            return false;
        }
        AppliedStepRecord last = history.get(history.size() - 1);
        if (last.stepNumber() != expectedStepNumber) {
            return false;
        }

        List<AppliedStepRecord> remaining = new ArrayList<>(history.subList(0, history.size() - 1));
        boolean fileExists = snapshot.existed();
        List<String> rebuiltLines = fileExists ? new ArrayList<>(snapshot.lines()) : new ArrayList<>();

        for (AppliedStepRecord rec : remaining) {
            if (rec.actionType() == ActionType.CREATE_FILE) {
                rebuiltLines = new ArrayList<>(rec.generatedLines());
                fileExists = true;
            } else if (rec.actionType() == ActionType.INSERT_BEFORE) {
                int insertIdx = Math.max(0, Math.min(rec.startLine() - 1, rebuiltLines.size()));
                rebuiltLines.addAll(insertIdx, rec.generatedLines());
            } else if (rec.actionType() == ActionType.INSERT_AFTER) {
                int insertIdx = Math.max(0, Math.min(rec.endLine(), rebuiltLines.size()));
                rebuiltLines.addAll(insertIdx, rec.generatedLines());
            } else {
                int startIdx = Math.max(0, Math.min(rec.startLine() - 1, rebuiltLines.size()));
                int endIdx = Math.max(startIdx - 1, Math.min(rec.endLine() - 1, rebuiltLines.size() - 1));
                if (endIdx >= startIdx) {
                    rebuiltLines.subList(startIdx, endIdx + 1).clear();
                }
                rebuiltLines.addAll(startIdx, rec.generatedLines());
            }
        }

        writeRebuiltStateToDisk(normalized, snapshot, fileExists, rebuiltLines);
        appliedHistory.put(normalized, remaining);
        return true;
    }

    /**
     * Maps a pre-Stage-4 original 1-based line span to its exact current live 1-based line span
     * by deterministically replaying the file's active {@code appliedHistory} onto its
     * {@code originalSnapshots} baseline (0 LLM calls).
     */
    public Optional<LiveLineSpan> mapOriginalLineSpanToLive(Path csFile, int origStartLine, int origEndLine) {
        if (csFile == null) {
            return Optional.empty();
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        List<AppliedStepRecord> history = appliedHistory.getOrDefault(normalized, Collections.emptyList());
        return mapOriginalLineSpanAcrossHistory(normalized, origStartLine, origEndLine, history);
    }

    /**
     * Maps a pre-Stage-4 original 1-based line span across an explicit {@code customHistory}
     * (such as the kept history of a simulated post-rollback file state) without mutating disk.
     */
    public Optional<LiveLineSpan> mapOriginalLineSpanAcrossHistory(
            Path csFile,
            int origStartLine,
            int origEndLine,
            List<AppliedStepRecord> customHistory) {
        if (csFile == null || origStartLine < 1) {
            return Optional.empty();
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        int safeStart = Math.min(origStartLine, Math.max(origStartLine, origEndLine));
        int safeEnd = Math.max(origStartLine, origEndLine);

        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        if (snapshot == null || !snapshot.existed()) {
            return Optional.of(new LiveLineSpan(safeStart, safeEnd));
        }

        int origSize = snapshot.lines().size();
        if (origSize == 0) {
            return Optional.empty();
        }

        int sIdx = Math.max(0, Math.min(safeStart - 1, origSize - 1));
        int eIdx = Math.max(sIdx, Math.min(safeEnd - 1, origSize - 1));
        int curSize = origSize;

        List<AppliedStepRecord> history = customHistory == null ? Collections.emptyList() : customHistory;
        for (AppliedStepRecord rec : history) {
            int newCount = rec.generatedLines().size();
            if (rec.actionType() == ActionType.CREATE_FILE) {
                curSize = newCount;
                continue;
            }
            if (rec.actionType() == ActionType.INSERT_BEFORE) {
                int insertIdx = Math.max(0, Math.min(rec.startLine() - 1, curSize));
                if (sIdx >= insertIdx) sIdx += newCount;
                if (eIdx >= insertIdx) eIdx += newCount;
                curSize += newCount;
            } else if (rec.actionType() == ActionType.INSERT_AFTER) {
                int insertIdx = Math.max(0, Math.min(rec.endLine(), curSize));
                if (sIdx >= insertIdx) sIdx += newCount;
                if (eIdx >= insertIdx) eIdx += newCount;
                curSize += newCount;
            } else {
                int startIdx = Math.max(0, Math.min(rec.startLine() - 1, curSize));
                int endIdx = Math.max(startIdx - 1, Math.min(rec.endLine() - 1, curSize - 1));
                int oldCount = (endIdx >= startIdx) ? (endIdx - startIdx + 1) : 0;
                int delta = newCount - oldCount;
                int nextSize = Math.max(0, curSize + delta);

                sIdx = mapPointAcrossModify(sIdx, startIdx, endIdx, newCount, delta, nextSize);
                eIdx = mapPointAcrossModify(eIdx, startIdx, endIdx, newCount, delta, nextSize);
                if (eIdx < sIdx) eIdx = sIdx;
                curSize = nextSize;
            }
        }

        if (curSize <= 0) {
            return Optional.empty();
        }
        int liveStart = Math.max(1, Math.min(sIdx + 1, curSize));
        int liveEnd = Math.max(liveStart, Math.min(eIdx + 1, curSize));
        return Optional.of(new LiveLineSpan(liveStart, liveEnd));
    }

    private static int mapPointAcrossModify(
            int p, int startIdx, int endIdx, int newCount, int delta, int nextSize) {
        if (p > endIdx) {
            return Math.max(0, p + delta);
        }
        if (p >= startIdx) {
            if (newCount <= 0) {
                return nextSize == 0 ? 0 : Math.max(0, Math.min(startIdx, nextSize - 1));
            }
            return Math.min(p, startIdx + newCount - 1);
        }
        return p;
    }

    public void rollback(Set<Path> csFiles) throws IOException {
        Set<Path> touchedDiffDirs = new LinkedHashSet<>();
        for (Path csFile : csFiles) {
            Path normalized = csFile.toAbsolutePath().normalize();
            Path diffPath = getDiffPath(normalized);
            OriginalSnapshot snapshot = originalSnapshots.get(normalized);

            if (snapshot != null) {
                if (!snapshot.existed()) {
                    Files.deleteIfExists(normalized);
                } else {
                    if (normalized.getParent() != null) {
                        Files.createDirectories(normalized.getParent());
                    }
                    writeFormattedLines(normalized, snapshot.lines(), snapshot.format());
                }
                if (Files.deleteIfExists(diffPath) && diffPath.getParent() != null) {
                    touchedDiffDirs.add(diffPath.getParent());
                }
            } else if (Files.exists(diffPath)) {
                reverseApplyDiffFile(normalized, diffPath);
                Files.deleteIfExists(diffPath);
                if (diffPath.getParent() != null) {
                    touchedDiffDirs.add(diffPath.getParent());
                }
            }

            originalSnapshots.remove(normalized);
            appliedHistory.remove(normalized);
        }
        rolledBackAll = true;
        deleteEmptyDiffDirs(touchedDiffDirs);
        System.out.println("Rollback complete: Restored each modified file to its exact pre-Execute state in one action.");
    }

    /**
     * Read-only 0-LLM simulation of the exact in-memory file contents and kept step history
     * that would exist on disk after removing {@code stepsToRemove} (without writing to disk
     * or mutating {@code appliedHistory}).
     */
    public Optional<SimulatedFileState> simulateFileAfterRemovingSteps(Path csFile, Set<Integer> stepsToRemove) {
        if (csFile == null || stepsToRemove == null || stepsToRemove.isEmpty()) {
            return Optional.empty();
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        RollbackSimulation sim = simulateRollbackRemovingSteps(normalized, stepsToRemove);
        if (sim == null) {
            return Optional.empty();
        }
        return Optional.of(new SimulatedFileState(
                sim.fileExistsInRebuilt(),
                List.copyOf(sim.rebuiltLines()),
                List.copyOf(sim.keptHistory()),
                Set.copyOf(sim.actuallyRemoved())));
    }

    /**
     * Read-only 0-LLM dry-run of {@link #rollbackFileRemovingSteps(Path, Set)}: predicts exactly which
     * steps would be removed (including any same-file anchor/overlap cascades) without writing to disk
     * or mutating {@code appliedHistory}.
     */
    public SelectiveRollbackResult previewRollbackFileRemovingSteps(Path csFile, Set<Integer> stepsToRemove) {
        if (csFile == null || stepsToRemove == null || stepsToRemove.isEmpty()) {
            return new SelectiveRollbackResult(Collections.emptySet(), Collections.emptyMap());
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        RollbackSimulation sim = simulateRollbackRemovingSteps(normalized, stepsToRemove);
        if (sim == null) {
            return new SelectiveRollbackResult(Collections.emptySet(), Collections.emptyMap());
        }
        return new SelectiveRollbackResult(sim.actuallyRemoved(), sim.keptSpans());
    }

    public SelectiveRollbackResult rollbackFileRemovingSteps(Path csFile, Set<Integer> stepsToRemove) throws IOException {
        if (csFile == null || stepsToRemove == null || stepsToRemove.isEmpty()) {
            return new SelectiveRollbackResult(Collections.emptySet(), Collections.emptyMap());
        }
        Path normalized = csFile.toAbsolutePath().normalize();
        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        RollbackSimulation sim = simulateRollbackRemovingSteps(normalized, stepsToRemove);
        if (snapshot == null || sim == null) {
            return new SelectiveRollbackResult(Collections.emptySet(), Collections.emptyMap());
        }

        if (sim.actuallyRemoved().isEmpty()) {
            return new SelectiveRollbackResult(Collections.emptySet(), sim.keptSpans());
        }

        writeRebuiltStateToDisk(normalized, snapshot, sim.fileExistsInRebuilt(), sim.rebuiltLines());
        appliedHistory.put(normalized, sim.keptHistory());
        System.out.printf("  [Selective Rollback] %s: reverted step(s) %s; preserved %d passing step record(s) untouched (0 LLM calls).%n",
                normalized.getFileName(), sim.actuallyRemoved(), sim.keptHistory().size());
        return new SelectiveRollbackResult(sim.actuallyRemoved(), sim.keptSpans());
    }

    private RollbackSimulation simulateRollbackRemovingSteps(Path normalized, Set<Integer> stepsToRemove) {
        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        if (snapshot == null || stepsToRemove == null || stepsToRemove.isEmpty()) {
            return null;
        }

        List<AppliedStepRecord> history = appliedHistory.getOrDefault(normalized, Collections.emptyList());
        if (history.isEmpty()) {
            return null;
        }

        List<String> rebuiltLines = snapshot.existed()
                ? new ArrayList<>(snapshot.lines())
                : new ArrayList<>();
        boolean fileExistsInRebuilt = snapshot.existed();

        List<Integer> origToRebuilt = new ArrayList<>(rebuiltLines.size());
        for (int i = 0; i < rebuiltLines.size(); i++) {
            origToRebuilt.add(i);
        }

        List<AppliedStepRecord> keptHistory = new ArrayList<>();
        Set<Integer> actuallyRemoved = new LinkedHashSet<>();
        Map<Integer, LiveLineSpan> keptSpans = new LinkedHashMap<>();

        for (AppliedStepRecord rec : history) {
            int origSize = origToRebuilt.size();
            int origStartIdx;
            int origOldCount;

            if (rec.actionType() == ActionType.CREATE_FILE) {
                origStartIdx = 0;
                origOldCount = origSize;
            } else if (rec.actionType() == ActionType.INSERT_BEFORE) {
                origStartIdx = Math.max(0, Math.min(rec.startLine() - 1, origSize));
                origOldCount = 0;
            } else if (rec.actionType() == ActionType.INSERT_AFTER) {
                origStartIdx = Math.max(0, Math.min(rec.endLine(), origSize));
                origOldCount = 0;
            } else {
                origStartIdx = Math.max(0, Math.min(rec.startLine() - 1, origSize));
                int origEndIdx = Math.max(origStartIdx - 1, Math.min(rec.endLine() - 1, origSize - 1));
                origOldCount = (origEndIdx >= origStartIdx) ? (origEndIdx - origStartIdx + 1) : 0;
            }

            boolean requestedRemoval = stepsToRemove.contains(rec.stepNumber());
            boolean canKeep = !requestedRemoval;
            int rebuiltInsertOrReplaceStart = -1;
            int adjustedStartLine = rec.startLine();
            int adjustedEndLine = rec.endLine();
            int keptSpanEndLine = rec.endLine();

            if (canKeep) {
                if (rec.actionType() == ActionType.CREATE_FILE) {
                    if (fileExistsInRebuilt) {
                        canKeep = false;
                    } else {
                        rebuiltInsertOrReplaceStart = 0;
                        adjustedStartLine = 1;
                        adjustedEndLine = Math.max(1, rec.generatedLines().size());
                        keptSpanEndLine = adjustedEndLine;
                    }
                } else if (!fileExistsInRebuilt) {
                    canKeep = false;
                } else if (rec.actionType() == ActionType.INSERT_BEFORE) {
                    int anchorOrigIdx = rec.startLine() - 1;
                    if (anchorOrigIdx >= 0 && anchorOrigIdx < origSize) {
                        int mapped = origToRebuilt.get(anchorOrigIdx);
                        if (mapped == -1 || mapped >= rebuiltLines.size()
                                || (rec.anchorLineText() != null && !rebuiltLines.get(mapped).equals(rec.anchorLineText()))) {
                            canKeep = false;
                        } else {
                            rebuiltInsertOrReplaceStart = mapped;
                            adjustedStartLine = mapped + 1;
                            adjustedEndLine = mapped + 1;
                            keptSpanEndLine = Math.max(adjustedStartLine, adjustedStartLine + Math.max(0, rec.generatedLines().size() - 1));
                        }
                    } else if (anchorOrigIdx == origSize) {
                        if (origSize > 0 && origToRebuilt.get(origSize - 1) == -1) {
                            canKeep = false;
                        } else {
                            rebuiltInsertOrReplaceStart = rebuiltLines.size();
                            adjustedStartLine = rebuiltLines.size() + 1;
                            adjustedEndLine = adjustedStartLine;
                            keptSpanEndLine = Math.max(adjustedStartLine, adjustedStartLine + Math.max(0, rec.generatedLines().size() - 1));
                        }
                    } else {
                        canKeep = false;
                    }
                } else if (rec.actionType() == ActionType.INSERT_AFTER) {
                    int anchorOrigIdx = rec.endLine() - 1;
                    if (anchorOrigIdx >= 0 && anchorOrigIdx < origSize) {
                        int mapped = origToRebuilt.get(anchorOrigIdx);
                        if (mapped == -1 || mapped >= rebuiltLines.size()
                                || (rec.anchorLineText() != null && !rebuiltLines.get(mapped).equals(rec.anchorLineText()))) {
                            canKeep = false;
                        } else {
                            rebuiltInsertOrReplaceStart = mapped + 1;
                            adjustedStartLine = mapped + 1;
                            adjustedEndLine = mapped + 1;
                            int insertedStart = mapped + 2;
                            keptSpanEndLine = rec.generatedLines().isEmpty()
                                    ? adjustedStartLine
                                    : (insertedStart + rec.generatedLines().size() - 1);
                        }
                    } else {
                        canKeep = false;
                    }
                } else {
                    if (origOldCount == 0) {
                        if (origStartIdx >= 0 && origStartIdx < origSize) {
                            int mapped = origToRebuilt.get(origStartIdx);
                            if (mapped == -1 || mapped > rebuiltLines.size()) {
                                canKeep = false;
                            } else {
                                rebuiltInsertOrReplaceStart = mapped;
                                adjustedStartLine = mapped + 1;
                                adjustedEndLine = adjustedStartLine - 1;
                                keptSpanEndLine = Math.max(adjustedStartLine, adjustedStartLine + Math.max(0, rec.generatedLines().size() - 1));
                            }
                        } else if (origStartIdx == origSize) {
                            if (origSize > 0 && origToRebuilt.get(origSize - 1) == -1) {
                                canKeep = false;
                            } else {
                                rebuiltInsertOrReplaceStart = rebuiltLines.size();
                                adjustedStartLine = rebuiltLines.size() + 1;
                                adjustedEndLine = adjustedStartLine - 1;
                                keptSpanEndLine = Math.max(adjustedStartLine, adjustedStartLine + Math.max(0, rec.generatedLines().size() - 1));
                            }
                        } else {
                            canKeep = false;
                        }
                    } else {
                        int firstMapped = origToRebuilt.get(origStartIdx);
                        if (firstMapped == -1 || firstMapped + origOldCount > rebuiltLines.size()) {
                            canKeep = false;
                        } else {
                            for (int k = 0; k < origOldCount; k++) {
                                int mapped = origToRebuilt.get(origStartIdx + k);
                                if (mapped != firstMapped + k) {
                                    canKeep = false;
                                    break;
                                }
                            }
                            if (canKeep && rec.replacedLines() != null && !rec.replacedLines().isEmpty()) {
                                List<String> candidateSlice = rebuiltLines.subList(firstMapped, firstMapped + origOldCount);
                                if (!candidateSlice.equals(rec.replacedLines())) {
                                    canKeep = false;
                                }
                            }
                            if (canKeep) {
                                rebuiltInsertOrReplaceStart = firstMapped;
                                adjustedStartLine = firstMapped + 1;
                                adjustedEndLine = firstMapped + origOldCount;
                                keptSpanEndLine = Math.max(adjustedStartLine, adjustedStartLine + Math.max(0, rec.generatedLines().size() - 1));
                            }
                        }
                    }
                }
            }

            int newCount = rec.generatedLines().size();

            if (!canKeep) {
                actuallyRemoved.add(rec.stepNumber());
                replaceOriginRangeWithMarkers(origToRebuilt, origStartIdx, origOldCount, newCount, -1);
            } else {
                if (rec.actionType() == ActionType.CREATE_FILE) {
                    rebuiltLines = new ArrayList<>(rec.generatedLines());
                    fileExistsInRebuilt = true;
                    origToRebuilt.clear();
                    for (int i = 0; i < newCount; i++) {
                        origToRebuilt.add(i);
                    }
                } else {
                    int replaceOldCount = (rec.actionType() == ActionType.MODIFY) ? origOldCount : 0;
                    int delta = newCount - replaceOldCount;
                    int threshold = rebuiltInsertOrReplaceStart + replaceOldCount;

                    List<String> updated = new ArrayList<>(rebuiltLines.size() + delta);
                    updated.addAll(rebuiltLines.subList(0, rebuiltInsertOrReplaceStart));
                    updated.addAll(rec.generatedLines());
                    if (threshold < rebuiltLines.size()) {
                        updated.addAll(rebuiltLines.subList(threshold, rebuiltLines.size()));
                    }
                    rebuiltLines = updated;

                    if (delta != 0) {
                        for (int i = 0; i < origToRebuilt.size(); i++) {
                            int v = origToRebuilt.get(i);
                            if (v >= threshold) {
                                origToRebuilt.set(i, v + delta);
                            }
                        }
                    }

                    List<Integer> newMappedIndices = new ArrayList<>(newCount);
                    for (int i = 0; i < newCount; i++) {
                        newMappedIndices.add(rebuiltInsertOrReplaceStart + i);
                    }
                    replaceOriginRange(origToRebuilt, origStartIdx, origOldCount, newMappedIndices);
                }

                AppliedStepRecord updatedRec = new AppliedStepRecord(
                        rec.stepNumber(),
                        rec.actionType(),
                        rec.file(),
                        rec.targetName(),
                        adjustedStartLine,
                        adjustedEndLine,
                        rec.generatedLines(),
                        rec.replacedLines(),
                        rec.anchorLineText()
                );
                keptHistory.add(updatedRec);
                keptSpans.put(rec.stepNumber(), new LiveLineSpan(adjustedStartLine, Math.max(adjustedStartLine, keptSpanEndLine)));
            }
        }

        return new RollbackSimulation(fileExistsInRebuilt, rebuiltLines, keptHistory, actuallyRemoved, keptSpans);
    }

    private void writeRebuiltStateToDisk(
            Path normalized,
            OriginalSnapshot snapshot,
            boolean fileExistsInRebuilt,
            List<String> rebuiltLines) throws IOException {
        Path diffPath = getDiffPath(normalized);
        if (!fileExistsInRebuilt) {
            Files.deleteIfExists(normalized);
            if (Files.deleteIfExists(diffPath) && diffPath.getParent() != null) {
                deleteEmptyDiffDirs(Set.of(diffPath.getParent()));
            }
        } else {
            if (normalized.getParent() != null) {
                Files.createDirectories(normalized.getParent());
            }
            writeFormattedLines(normalized, rebuiltLines, snapshot.format());

            String cumulativeDiff = !snapshot.existed()
                    ? generateNewFileDiff(normalized.getFileName().toString(), rebuiltLines)
                    : generateFullFileUnifiedDiff(normalized.getFileName().toString(), snapshot.lines(), rebuiltLines);

            if (cumulativeDiff.isBlank()) {
                if (Files.deleteIfExists(diffPath) && diffPath.getParent() != null) {
                    deleteEmptyDiffDirs(Set.of(diffPath.getParent()));
                }
            } else {
                Files.createDirectories(diffPath.getParent());
                Files.writeString(diffPath, cumulativeDiff, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
        }
    }

    private void replaceOriginRangeWithMarkers(
            List<Integer> origToRebuilt, int startIdx, int oldCount, int newCount, int markerValue) {
        List<Integer> markers = new ArrayList<>(newCount);
        for (int i = 0; i < newCount; i++) {
            markers.add(markerValue);
        }
        replaceOriginRange(origToRebuilt, startIdx, oldCount, markers);
    }

    private void replaceOriginRange(
            List<Integer> origToRebuilt, int startIdx, int oldCount, List<Integer> replacement) {
        int safeStart = Math.max(0, Math.min(startIdx, origToRebuilt.size()));
        int safeEnd = Math.max(safeStart, Math.min(safeStart + oldCount, origToRebuilt.size()));
        if (safeEnd > safeStart) {
            origToRebuilt.subList(safeStart, safeEnd).clear();
        }
        origToRebuilt.addAll(safeStart, replacement);
    }

    public void rollbackFileToPrefix(Path csFile, int failedStepNumber) throws IOException {
        Path normalized = csFile.toAbsolutePath().normalize();
        List<AppliedStepRecord> history = appliedHistory.getOrDefault(normalized, Collections.emptyList());
        Set<Integer> toRemove = new LinkedHashSet<>();
        for (AppliedStepRecord rec : history) {
            if (rec.stepNumber() >= failedStepNumber) {
                toRemove.add(rec.stepNumber());
            }
        }
        if (!toRemove.isEmpty()) {
            rollbackFileRemovingSteps(normalized, toRemove);
        }
    }

    public void cleanupDiffs(Set<Path> csFiles) throws IOException {
        Set<Path> touchedDiffDirs = new LinkedHashSet<>();
        for (Path csFile : csFiles) {
            Path normalized = csFile.toAbsolutePath().normalize();
            Path diffPath = getDiffPath(normalized);
            if (Files.deleteIfExists(diffPath) && diffPath.getParent() != null) {
                touchedDiffDirs.add(diffPath.getParent());
            }
            originalSnapshots.remove(normalized);
            appliedHistory.remove(normalized);
        }
        deleteEmptyDiffDirs(touchedDiffDirs);
    }

    private void deleteEmptyDiffDirs(Set<Path> diffDirs) {
        for (Path dir : diffDirs) {
            if (dir == null || !Files.isDirectory(dir)) continue;
            try (Stream<Path> entries = Files.list(dir)) {
                if (entries.findAny().isEmpty()) {
                    Files.deleteIfExists(dir);
                }
            } catch (IOException ignored) {
            }
        }
    }

    public Set<Path> findOrphanedDiffFiles(Path workspaceDir) throws IOException {
        Set<Path> targets = new LinkedHashSet<>();
        Path root = workspaceDir.toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return targets;
        }
        List<Path> diffDirs = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                if (!dir.equals(root)) {
                    String name = dir.getFileName().toString();
                    if (IGNORED_WALK_DIRS.contains(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (DIFF_DIR.equals(name)) {
                        diffDirs.add(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });

        diffDirs.sort(Comparator.naturalOrder());
        for (Path diffDir : diffDirs) {
            Path parentDir = diffDir.getParent();
            if (parentDir == null) continue;
            try (Stream<Path> stream = Files.list(diffDir)) {
                for (Path diffFile : stream.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".diff"))
                        .sorted()
                        .toList()) {
                    String name = diffFile.getFileName().toString();
                    String targetFileName = name.substring(0, name.length() - ".diff".length());
                    targets.add(parentDir.resolve(targetFileName).toAbsolutePath().normalize());
                }
            }
        }
        return targets;
    }

    public String readDiffFile(Path csFile) throws IOException {
        Path diffPath = getDiffPath(csFile);
        if (!Files.exists(diffPath)) {
            return "";
        }
        return Files.readString(diffPath).trim();
    }

    public Path getDiffPath(Path csFile) {
        Path normalized = csFile.toAbsolutePath().normalize();
        return normalized.getParent().resolve(DIFF_DIR).resolve(normalized.getFileName().toString() + ".diff");
    }

    private void reverseApplyDiffFile(Path csFile, Path diffPath) throws IOException {
        List<String> diffLines = Files.readAllLines(diffPath);

        boolean createdNewFile = false;
        for (String line : diffLines) {
            if (line.equals("--- /dev/null")) {
                createdNewFile = true;
                break;
            }
            if (line.startsWith("--- ")) {
                break;
            }
        }

        if (createdNewFile) {
            Files.deleteIfExists(csFile);
            return;
        }

        if (!Files.exists(csFile)) {
            return;
        }

        FileFormat format = detectFileFormat(csFile);
        List<String> currentLines = readNormalizedLines(csFile);
        List<List<String>> hunks = new ArrayList<>();
        List<String> currentHunk = null;

        for (String line : diffLines) {
            if (line.startsWith("--- ") || line.startsWith("+++ ")) {
                continue;
            }
            if (line.startsWith("@@ ")) {
                currentHunk = new ArrayList<>();
                currentHunk.add(line);
                hunks.add(currentHunk);
            } else if (currentHunk != null && (!line.isEmpty() || currentHunk.size() > 1)) {
                if (line.startsWith(" ") || line.startsWith("+") || line.startsWith("-")) {
                    currentHunk.add(line);
                }
            }
        }

        for (int h = hunks.size() - 1; h >= 0; h--) {
            List<String> hunk = hunks.get(h);
            Matcher m = HUNK_HEADER.matcher(hunk.get(0));
            if (!m.matches()) continue;

            int newHunkStart = Integer.parseInt(m.group(3));
            int newHunkLen = m.group(4) != null ? Integer.parseInt(m.group(4)) : 1;

            List<String> restoredSegment = new ArrayList<>();
            for (int i = 1; i < hunk.size(); i++) {
                String dl = hunk.get(i);
                if (dl.startsWith(" ") || dl.startsWith("-")) {
                    restoredSegment.add(dl.substring(1));
                }
            }

            int replaceStartIdx = (newHunkLen == 0)
                    ? Math.max(0, Math.min(newHunkStart, currentLines.size()))
                    : Math.max(0, newHunkStart - 1);
            int replaceEndIdx = Math.min(currentLines.size(), replaceStartIdx + newHunkLen);

            List<String> rebuilt = new ArrayList<>(currentLines.subList(0, replaceStartIdx));
            rebuilt.addAll(restoredSegment);
            if (replaceEndIdx < currentLines.size()) {
                rebuilt.addAll(currentLines.subList(replaceEndIdx, currentLines.size()));
            }
            currentLines = rebuilt;
        }

        writeFormattedLines(csFile, currentLines, format);
    }

    public StepApplyResult applyStepAndGenerateDiff(
            Path csFile,
            PlanStep currentStep,
            List<String> newLines,
            List<PlanStep> remainingSteps) throws IOException {
        Path normalized = csFile.toAbsolutePath().normalize();
        String lowerPath = normalized.toString().toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(".summary") || lowerPath.contains("summarizedcs")) {
            throw new IllegalArgumentException("Security violation: Agent is strictly forbidden from modifying .summary files.");
        }

        boolean fileExists = Files.exists(normalized);
        FileFormat format = detectFileFormat(normalized);
        List<String> beforeStepLines = fileExists ? readNormalizedLines(normalized) : Collections.emptyList();

        if (!originalSnapshots.containsKey(normalized)) {
            originalSnapshots.put(normalized, new OriginalSnapshot(fileExists, List.copyOf(beforeStepLines), format));
            appliedHistory.put(normalized, new ArrayList<>());
        }

        String stepDiffText;
        List<String> updatedFileLines = new ArrayList<>();
        int delta;
        int anchorLineForShift;
        List<String> replacedLines = Collections.emptyList();
        String anchorLineText = null;

        if (currentStep.actionType == ActionType.CREATE_FILE) {
            if (fileExists) {
                throw new IllegalStateException("CREATE_FILE failed: Target file already exists: " + normalized.getFileName());
            }
            stepDiffText = generateNewFileDiff(normalized.getFileName().toString(), newLines);
            updatedFileLines.addAll(newLines);
            delta = newLines.size();
            anchorLineForShift = 1;
        } else if (currentStep.actionType == ActionType.INSERT_BEFORE) {
            int insertIdx = Math.max(0, Math.min(currentStep.startLine - 1, beforeStepLines.size()));
            if (insertIdx < beforeStepLines.size()) {
                anchorLineText = beforeStepLines.get(insertIdx);
            }
            stepDiffText = generateInsertionDiff(normalized.getFileName().toString(), beforeStepLines, insertIdx, newLines);
            updatedFileLines.addAll(beforeStepLines.subList(0, insertIdx));
            updatedFileLines.addAll(newLines);
            updatedFileLines.addAll(beforeStepLines.subList(insertIdx, beforeStepLines.size()));
            delta = newLines.size();
            anchorLineForShift = currentStep.startLine;
        } else if (currentStep.actionType == ActionType.INSERT_AFTER) {
            int insertIdx = Math.max(0, Math.min(currentStep.endLine, beforeStepLines.size()));
            int anchorIdx = currentStep.endLine - 1;
            if (anchorIdx >= 0 && anchorIdx < beforeStepLines.size()) {
                anchorLineText = beforeStepLines.get(anchorIdx);
            }
            stepDiffText = generateInsertionDiff(normalized.getFileName().toString(), beforeStepLines, insertIdx, newLines);
            updatedFileLines.addAll(beforeStepLines.subList(0, insertIdx));
            updatedFileLines.addAll(newLines);
            updatedFileLines.addAll(beforeStepLines.subList(insertIdx, beforeStepLines.size()));
            delta = newLines.size();
            anchorLineForShift = currentStep.endLine;
        } else {
            int startIdx = Math.max(0, Math.min(currentStep.startLine - 1, beforeStepLines.size()));
            int endIdx = Math.max(startIdx - 1, Math.min(currentStep.endLine - 1, beforeStepLines.size() - 1));
            int oldLen = (endIdx >= startIdx) ? (endIdx - startIdx + 1) : 0;
            delta = newLines.size() - oldLen;
            if (oldLen > 0) {
                replacedLines = List.copyOf(beforeStepLines.subList(startIdx, endIdx + 1));
            }

            stepDiffText = generateUnifiedDiffForRange(normalized.getFileName().toString(), beforeStepLines, startIdx, endIdx, newLines);

            updatedFileLines.addAll(beforeStepLines.subList(0, startIdx));
            updatedFileLines.addAll(newLines);
            if (endIdx + 1 < beforeStepLines.size()) {
                updatedFileLines.addAll(beforeStepLines.subList(endIdx + 1, beforeStepLines.size()));
            }
            anchorLineForShift = currentStep.endLine;
        }

        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }
        writeFormattedLines(normalized, updatedFileLines, format);

        appliedHistory.computeIfAbsent(normalized, k -> new ArrayList<>()).add(
                new AppliedStepRecord(
                        currentStep.stepNumber,
                        currentStep.actionType,
                        currentStep.file,
                        currentStep.targetName,
                        currentStep.startLine,
                        currentStep.endLine,
                        List.copyOf(newLines),
                        replacedLines,
                        anchorLineText
                ));

        OriginalSnapshot snapshot = originalSnapshots.get(normalized);
        String cumulativeDiff = !snapshot.existed()
                ? generateNewFileDiff(normalized.getFileName().toString(), updatedFileLines)
                : generateFullFileUnifiedDiff(normalized.getFileName().toString(), snapshot.lines(), updatedFileLines);

        Path diffPath = getDiffPath(normalized);
        Files.createDirectories(diffPath.getParent());
        if (cumulativeDiff.isBlank()) {
            Files.deleteIfExists(diffPath);
        } else {
            Files.writeString(diffPath, cumulativeDiff, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }

        if (remainingSteps != null && !remainingSteps.isEmpty()) {
            shiftSubsequentSteps(currentStep.file, currentStep.actionType, anchorLineForShift, delta, remainingSteps);
        }
        return new StepApplyResult(stepDiffText.trim(), anchorLineForShift, delta);
    }

    // =========================================================================
    // HUNK-PRESERVING DIFF CHUNKER (0 LLM CALLS)
    // =========================================================================

    public static List<String> chunkDiffsByHunkBoundary(Map<String, String> fileNameToDiff, int maxChunkChars) {
        if (fileNameToDiff == null || fileNameToDiff.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.max(600, maxChunkChars);
        List<String> chunks = new ArrayList<>();
        StringBuilder currentChunk = new StringBuilder();

        for (var entry : fileNameToDiff.entrySet()) {
            String fileName = entry.getKey();
            String diffText = entry.getValue();
            if (diffText == null || diffText.isBlank()) continue;

            List<String> lines = Arrays.asList(diffText.split("\\r?\\n", -1));
            StringBuilder fileHeaderSb = new StringBuilder();
            List<String> hunks = new ArrayList<>();
            StringBuilder currentHunk = null;

            for (String line : lines) {
                if (line.startsWith("@@ ")) {
                    if (currentHunk != null) {
                        hunks.add(currentHunk.toString().trim());
                    }
                    currentHunk = new StringBuilder(line).append("\n");
                } else if (currentHunk == null) {
                    if (!line.isBlank()) {
                        fileHeaderSb.append(line).append("\n");
                    }
                } else {
                    currentHunk.append(line).append("\n");
                }
            }
            if (currentHunk != null) {
                hunks.add(currentHunk.toString().trim());
            }

            if (hunks.isEmpty()) {
                String block = "=== CUMULATIVE DIFF: " + fileName + " ===\n" + diffText.trim() + "\n\n";
                if (currentChunk.length() + block.length() > limit && !currentChunk.isEmpty()) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                }
                currentChunk.append(block);
                continue;
            }

            String headerText = fileHeaderSb.toString().trim();
            boolean startedFileInCurrentChunk = false;

            for (int hIdx = 0; hIdx < hunks.size(); hIdx++) {
                String hunk = hunks.get(hIdx);
                String prefix = startedFileInCurrentChunk
                        ? ""
                        : ("=== CUMULATIVE DIFF: " + fileName
                           + (hIdx > 0 ? " (continued)" : "") + " ===\n"
                           + (headerText.isEmpty() ? "" : headerText + "\n"));
                String piece = prefix + hunk + "\n";

                if (currentChunk.length() + piece.length() > limit && !currentChunk.isEmpty()) {
                    chunks.add(currentChunk.toString().trim());
                    currentChunk = new StringBuilder();
                    startedFileInCurrentChunk = false;
                    prefix = "=== CUMULATIVE DIFF: " + fileName
                            + (hIdx > 0 ? " (continued)" : "") + " ===\n"
                            + (headerText.isEmpty() ? "" : headerText + "\n");
                    piece = prefix + hunk + "\n";
                }

                currentChunk.append(piece);
                startedFileInCurrentChunk = true;
            }
            currentChunk.append("\n");
        }

        if (!currentChunk.isEmpty()) {
            chunks.add(currentChunk.toString().trim());
        }
        return chunks;
    }

    // =========================================================================
    // LOSSLESS LANDMARK EXTRACTION, LANDMARK CHUNKING & CODE CHUNKING (0 LLM)
    // =========================================================================

    public static List<String> extractAllSectionLandmarks(Path csFile, int startLine, int endLine) {
        List<String> landmarks = new ArrayList<>();
        if (csFile == null || !Files.exists(csFile)) return landmarks;
        try {
            List<String> allLines = Files.readAllLines(csFile);
            if (allLines.isEmpty()) return landmarks;
            int s = Math.max(1, Math.min(startLine, allLines.size()));
            int e = Math.min(allLines.size(), Math.max(s, endLine));

            Pattern controlInitPat = Pattern.compile("\\bthis\\.[A-Za-z_][A-Za-z0-9_]*\\s*=\\s*new\\s+");
            for (int ln = s; ln <= e; ln++) {
                String t = allLines.get(ln - 1).trim();
                if (t.isEmpty() || t.equals("{") || t.equals("}") || isRegularCommentLine(t)) {
                    continue;
                }
                String lower = t.toLowerCase(Locale.ROOT);
                boolean interesting = (ln == s
                        || lower.startsWith("#region") || lower.startsWith("#endregion")
                        || t.contains("SuspendLayout(") || t.contains("ResumeLayout(") || t.contains("PerformLayout(")
                        || t.contains("Controls.Add(") || t.contains(" += ")
                        || t.startsWith("this.Size =") || t.startsWith("this.ClientSize =")
                        || controlInitPat.matcher(t).find()
                        || isLastStatementOfControlBlock(allLines, ln, e, t));
                if (interesting) {
                    String compact = t.length() > 115 ? t.substring(0, 115) : t;
                    landmarks.add("LINE " + ln + " :: " + compact);
                }
            }
        } catch (Exception ignored) {
        }
        return landmarks;
    }

    private static boolean isRegularCommentLine(String trimmedLine) {
        if (trimmedLine == null || trimmedLine.isEmpty()) return false;
        return trimmedLine.startsWith("//")
                || trimmedLine.startsWith("/*")
                || trimmedLine.startsWith("*")
                || trimmedLine.startsWith("*/");
    }

    private static boolean isLastStatementOfControlBlock(
            List<String> allLines, int lineNum, int endLine, String trimmedLine) {
        if (!trimmedLine.endsWith(";")) return false;
        Matcher m = CONTROL_PROP_ASSIGN_PATTERN.matcher(trimmedLine);
        if (!m.find()) return false;
        String ctrlName = m.group(1);
        if ("Controls".equals(ctrlName)) return false;
        if (lineNum >= endLine) return true;

        String nextTrimmed = allLines.get(lineNum).trim();
        return nextTrimmed.isEmpty() || !nextTrimmed.startsWith("this." + ctrlName + ".");
    }

    private static int snapLineOutOfCommentBlock(List<String> lines, int lineNum, ActionType action) {
        int idx = Math.max(0, Math.min(lineNum - 1, lines.size() - 1));
        if (action == ActionType.INSERT_BEFORE) {
            while (idx > 0 && isRegularCommentLine(lines.get(idx - 1).trim())) {
                idx--;
            }
        } else if (action == ActionType.INSERT_AFTER) {
            while (idx + 1 < lines.size() && isRegularCommentLine(lines.get(idx + 1).trim())) {
                idx++;
            }
        }
        return idx + 1;
    }

    public static List<List<String>> chunkLandmarks(List<String> landmarks, int maxPerChunk, int maxChars) {
        List<List<String>> chunks = new ArrayList<>();
        if (landmarks == null || landmarks.isEmpty()) return chunks;
        int itemCap = Math.max(4, maxPerChunk);
        int charCap = Math.max(400, maxChars);

        List<String> current = new ArrayList<>();
        int currentChars = 0;

        for (String lm : landmarks) {
            int entryChars = lm.length() + 6;
            if (!current.isEmpty() && (current.size() >= itemCap || currentChars + entryChars > charCap)) {
                chunks.add(current);
                current = new ArrayList<>();
                currentChars = 0;
            }
            current.add(lm);
            currentChars += entryChars;
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    public static List<LiveLineSpan> splitLineRangeIntoCodeChunks(
            Path csFile, int startLine, int endLine, int maxChunkLines) {
        List<LiveLineSpan> chunks = new ArrayList<>();
        if (csFile == null || !Files.exists(csFile) || startLine > endLine) return chunks;
        int cap = Math.max(15, maxChunkLines);
        try {
            List<String> lines = Files.readAllLines(csFile);
            if (lines.isEmpty()) return chunks;
            int s = Math.max(1, Math.min(startLine, lines.size()));
            int e = Math.min(lines.size(), Math.max(s, endLine));

            int cursor = s;
            while (cursor <= e) {
                int idealEnd = Math.min(e, cursor + cap - 1);
                if (idealEnd == e) {
                    chunks.add(new LiveLineSpan(cursor, e));
                    break;
                }
                int searchFloor = Math.max(cursor + (cap * 3) / 4, cursor);
                int chosenEnd = idealEnd;
                for (int ln = idealEnd; ln >= searchFloor; ln--) {
                    String t = lines.get(ln - 1).trim();
                    if (t.isEmpty() || t.equals("}") || t.endsWith(";")
                            || t.toLowerCase(Locale.ROOT).startsWith("#endregion")) {
                        chosenEnd = ln;
                        break;
                    }
                }
                chunks.add(new LiveLineSpan(cursor, chosenEnd));
                cursor = chosenEnd + 1;
            }
        } catch (Exception ignored) {
        }
        return chunks;
    }

    public static Map<String, List<String>> scanSymbolUsagesInWorkspace(
            Path workspaceDir,
            Set<String> targetFileNames,
            Set<String> symbolNames) {
        Map<String, List<String>> usages = new LinkedHashMap<>();
        if (workspaceDir == null || targetFileNames == null || targetFileNames.isEmpty()
                || symbolNames == null || symbolNames.isEmpty()) {
            return usages;
        }

        Map<String, Pattern> symbolPatterns = new LinkedHashMap<>();
        for (String sym : symbolNames) {
            String bare = Utils.extractBareIdentifier(sym);
            if (bare.length() >= 3 && bare.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                symbolPatterns.putIfAbsent(bare, Utils.wholeIdentifierPattern(bare, false));
            }
        }
        if (symbolPatterns.isEmpty()) return usages;

        for (String fileName : targetFileNames) {
            Path csFile = workspaceDir.resolve(fileName).toAbsolutePath().normalize();
            if (!Files.exists(csFile)) continue;
            try {
                CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
                for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                    collectSymbolUsagesInClass(fileName, cls, symbolPatterns, usages);
                }
            } catch (Exception ignored) {
            }
        }
        return usages;
    }

    private static void collectSymbolUsagesInClass(
            String fileName,
            CsStructuralParser.ParsedClass cls,
            Map<String, Pattern> symbolPatterns,
            Map<String, List<String>> usages) {
        for (CsStructuralParser.ParsedFunction fn : cls.functions()) {
            String maskedBody = CsStructuralParser.maskCommentsAndStrings(fn.rawBody());
            String bareFn = Utils.extractBareIdentifier(fn.name());
            String entry = String.format("%s :: %s [Lines %d-%d]", fileName, bareFn, fn.startLine(), fn.endLine());
            for (var symEntry : symbolPatterns.entrySet()) {
                if (symEntry.getValue().matcher(maskedBody).find()) {
                    List<String> list = usages.computeIfAbsent(symEntry.getKey(), k -> new ArrayList<>());
                    if (!list.contains(entry)) {
                        list.add(entry);
                    }
                }
            }
        }
        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            collectSymbolUsagesInClass(fileName, nested, symbolPatterns, usages);
        }
    }

    // =========================================================================
    // DETERMINISTIC LIVE SECTION / ANCHOR & SYMBOL RESOLUTION (0 LLM CALLS)
    // =========================================================================

    public Optional<LiveLineSpan> resolveLiveSectionAnchor(
            Path csFile,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        return resolveLiveSectionAnchorDetailed(csFile, targetType, targetName, anchorHint, suggestedAction, contextHint)
                .map(AnchorResolution::span);
    }

    public Optional<AnchorResolution> resolveLiveSectionAnchorDetailed(
            Path csFile,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        return resolveSectionAnchorInternal(
                this, csFile, csFile, null, null,
                targetType, targetName, anchorHint, suggestedAction, contextHint);
    }

    /**
     * Resolves a section anchor against an in-memory simulated post-rollback file state
     * without mutating the actual file on disk.
     */
    public Optional<AnchorResolution> resolveSectionAnchorAgainstSimulatedState(
            Path originalCsFile,
            Path simulatedTempFile,
            List<String> simulatedLines,
            List<AppliedStepRecord> simulatedHistory,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        return resolveSectionAnchorInternal(
                this, originalCsFile, simulatedTempFile, simulatedLines, simulatedHistory,
                targetType, targetName, anchorHint, suggestedAction, contextHint);
    }

    public static Optional<AnchorResolution> resolveStaticSectionAnchorDetailed(
            Path csFile,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        return resolveSectionAnchorInternal(
                null, csFile, csFile, null, null,
                targetType, targetName, anchorHint, suggestedAction, contextHint);
    }

    public static Optional<LiveLineSpan> resolveLiveSectionAnchorStatic(
            Path csFile,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        return resolveStaticSectionAnchorDetailed(csFile, targetType, targetName, anchorHint, suggestedAction, contextHint)
                .map(AnchorResolution::span);
    }

    private static Optional<AnchorResolution> resolveSectionAnchorInternal(
            DiffAndPatchManager tracker,
            Path originalCsFile,
            Path parseFile,
            List<String> preloadedLines,
            List<AppliedStepRecord> customHistory,
            String targetType,
            String targetName,
            String anchorHint,
            ActionType suggestedAction,
            String contextHint) {
        if (anchorHint == null || anchorHint.isBlank() || anchorHint.trim().equalsIgnoreCase("NONE")) {
            return Optional.empty();
        }
        try {
            List<String> lines;
            if (preloadedLines != null) {
                lines = preloadedLines;
            } else {
                if (parseFile == null || !Files.exists(parseFile)) return Optional.empty();
                lines = Files.readAllLines(parseFile);
            }
            if (lines.isEmpty()) return Optional.empty();

            int scopeStart = 1;
            int scopeEnd = lines.size();
            boolean hasNarrowScope = false;

            if (targetName != null && !targetName.isBlank() && parseFile != null && Files.exists(parseFile)) {
                Optional<LiveLineSpan> enclosing = resolveLiveSymbolSpan(parseFile, targetType, targetName, contextHint);
                if (enclosing.isPresent()) {
                    scopeStart = Math.max(1, enclosing.get().startLine());
                    scopeEnd = Math.min(lines.size(), enclosing.get().endLine());
                    hasNarrowScope = (scopeStart > 1 || scopeEnd < lines.size());
                }
            }

            String rawHint = anchorHint.trim();

            Matcher lm = LINE_ANCHOR_PATTERN.matcher(rawHint);
            if (lm.matches()) {
                int origStart = Integer.parseInt(lm.group(1));
                int origEnd = lm.group(2) != null ? Integer.parseInt(lm.group(2)) : origStart;
                String markerText = lm.group(3) == null ? "" : stripAnchorNoise(lm.group(3));

                if (origStart < 1) return Optional.empty();
                if (tracker == null && origStart > lines.size()) {
                    return Optional.empty();
                }

                LiveLineSpan mappedSpan;
                if (tracker != null && originalCsFile != null) {
                    Optional<LiveLineSpan> mapped = (customHistory != null)
                            ? tracker.mapOriginalLineSpanAcrossHistory(originalCsFile, origStart, origEnd, customHistory)
                            : tracker.mapOriginalLineSpanToLive(originalCsFile, origStart, origEnd);
                    if (mapped.isEmpty()) return Optional.empty();
                    mappedSpan = mapped.get();
                } else {
                    int clampedS = Math.max(1, Math.min(origStart, lines.size()));
                    int clampedE = Math.max(clampedS, Math.min(origEnd, lines.size()));
                    mappedSpan = new LiveLineSpan(clampedS, clampedE);
                }

                if (mappedSpan.startLine() > lines.size()) {
                    return Optional.empty();
                }
                if (mappedSpan.endLine() > lines.size()) {
                    mappedSpan = new LiveLineSpan(mappedSpan.startLine(), lines.size());
                }

                if (!markerText.isBlank() && mappedSpan.startLine() == mappedSpan.endLine()) {
                    int expected = mappedSpan.startLine();
                    if (!lineMatchesHint(lines.get(expected - 1), markerText)) {
                        int winLo = Math.max(hasNarrowScope ? scopeStart : 1, expected - 10);
                        int winHi = Math.min(hasNarrowScope ? scopeEnd : lines.size(), expected + 10);
                        int bestLine = findClosestMatchingLine(lines, winLo, winHi, expected, markerText);
                        if (bestLine != -1) {
                            mappedSpan = new LiveLineSpan(bestLine, bestLine);
                        } else if (customHistory != null) {
                            // Under post-rollback simulation, if the pinned marker text no longer exists near the mapped line,
                            // the anchor belonged to a reverted step and must be rejected.
                            return Optional.empty();
                        }
                    }
                }

                String detail = "pinned line anchor";
                if (tracker != null
                        && mappedSpan.startLine() == mappedSpan.endLine()
                        && (suggestedAction == ActionType.INSERT_BEFORE || suggestedAction == ActionType.INSERT_AFTER)
                        && isRegularCommentLine(lines.get(mappedSpan.startLine() - 1).trim())) {
                    int snapped = snapLineOutOfCommentBlock(lines, mappedSpan.startLine(), suggestedAction);
                    if (snapped != mappedSpan.startLine()) {
                        mappedSpan = new LiveLineSpan(snapped, snapped);
                        detail = "pinned line anchor (snapped past comment block)";
                    }
                }

                String pinned = formatPinnedAnchor(mappedSpan, lines);
                return Optional.of(new AnchorResolution(mappedSpan, false, pinned, detail));
            }

            boolean preferEnd = rawHint.toLowerCase(Locale.ROOT).startsWith("end of ")
                    || rawHint.toLowerCase(Locale.ROOT).contains("#endregion")
                    || suggestedAction == ActionType.INSERT_AFTER;
            boolean preferStart = rawHint.toLowerCase(Locale.ROOT).startsWith("start of ")
                    || suggestedAction == ActionType.INSERT_BEFORE;

            String cleanedHint = stripAnchorNoise(rawHint);
            if (cleanedHint.isBlank()) {
                return Optional.empty();
            }
            String lowerHint = cleanedHint.toLowerCase(Locale.ROOT);

            if (lowerHint.equals("using") || lowerHint.equals("usings")
                    || lowerHint.equals("using directives") || lowerHint.equals("using block")
                    || lowerHint.equals("imports")) {
                Optional<LiveLineSpan> usingSpan = findUsingBlockSpan(lines);
                if (usingSpan.isPresent()) {
                    LiveLineSpan span = usingSpan.get();
                    String pinned = "LINES " + span.startLine() + "-" + span.endLine() + " :: using directives";
                    return Optional.of(new AnchorResolution(span, false, pinned, "using directives block"));
                }
            }

            if (lowerHint.startsWith("#region") || lowerHint.startsWith("region ")) {
                String regionName = cleanedHint.replaceFirst("(?i)^#?region\\s*", "").trim();
                Optional<LiveLineSpan> regSpan = findRegionSpan(lines, scopeStart, scopeEnd, regionName);
                if (regSpan.isEmpty() && hasNarrowScope) {
                    regSpan = findRegionSpan(lines, 1, lines.size(), regionName);
                }
                if (regSpan.isPresent()) {
                    LiveLineSpan span = regSpan.get();
                    if (rawHint.toLowerCase(Locale.ROOT).contains("#endregion")
                            || rawHint.toLowerCase(Locale.ROOT).startsWith("end of ")) {
                        LiveLineSpan endOnly = new LiveLineSpan(span.endLine(), span.endLine());
                        return Optional.of(new AnchorResolution(endOnly, false, formatPinnedAnchor(endOnly, lines), "#endregion anchor"));
                    }
                    String pinned = "LINES " + span.startLine() + "-" + span.endLine() + " :: " + lines.get(span.startLine() - 1).trim();
                    return Optional.of(new AnchorResolution(span, false, pinned, "#region block"));
                }
            }

            List<Integer> matches = findAllMarkerLinesInRange(lines, scopeStart, scopeEnd, cleanedHint);
            if (matches.isEmpty() && hasNarrowScope) {
                matches = findAllMarkerLinesInRange(lines, 1, lines.size(), cleanedHint);
            }
            if (matches.isEmpty()) {
                return Optional.empty();
            }

            boolean ambiguous = matches.size() > 1;
            int chosen = (preferEnd && !preferStart) ? matches.get(matches.size() - 1) : matches.get(0);
            boolean snappedComment = false;
            if (tracker != null
                    && (suggestedAction == ActionType.INSERT_BEFORE || suggestedAction == ActionType.INSERT_AFTER)
                    && isRegularCommentLine(lines.get(chosen - 1).trim())) {
                int snapped = snapLineOutOfCommentBlock(lines, chosen, suggestedAction);
                if (snapped != chosen) {
                    chosen = snapped;
                    snappedComment = true;
                }
            }
            LiveLineSpan chosenSpan = new LiveLineSpan(chosen, chosen);
            String pinned = formatPinnedAnchor(chosenSpan, lines);
            String detail = ambiguous
                    ? "matched " + matches.size() + " lines " + matches + " (add LINE <n> or narrow TARGET to disambiguate)"
                    : (snappedComment ? "unique marker match (snapped past comment block)" : "unique marker match");
            return Optional.of(new AnchorResolution(chosenSpan, ambiguous, pinned, detail));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static String formatPinnedAnchor(LiveLineSpan span, List<String> lines) {
        if (span.startLine() == span.endLine()) {
            String text = lines.get(span.startLine() - 1).trim();
            if (text.length() > 100) text = text.substring(0, 100);
            return "LINE " + span.startLine() + " :: " + text;
        }
        String text = lines.get(span.startLine() - 1).trim();
        if (text.length() > 80) text = text.substring(0, 80);
        return "LINES " + span.startLine() + "-" + span.endLine() + " :: " + text;
    }

    private static boolean lineMatchesHint(String rawLine, String cleanedHint) {
        String normHint = cleanedHint.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        String normLine = rawLine.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        if (normHint.isEmpty() || normLine.isEmpty()) return false;
        return normLine.equals(normHint) || normLine.contains(normHint);
    }

    private static int findClosestMatchingLine(
            List<String> lines, int lo, int hi, int expectedLine, String cleanedHint) {
        List<Integer> candidates = findAllMarkerLinesInRange(lines, lo, hi, cleanedHint);
        if (candidates.isEmpty()) return -1;
        int best = candidates.get(0);
        int bestDist = Math.abs(best - expectedLine);
        for (int ln : candidates) {
            int dist = Math.abs(ln - expectedLine);
            if (dist < bestDist) {
                bestDist = dist;
                best = ln;
            }
        }
        return best;
    }

    private static String stripAnchorNoise(String raw) {
        String s = raw.trim();
        s = s.replaceFirst("(?i)^(?:insert\\s+)?(?:after|before|at|end\\s+of|start\\s+of|section|marker|line)\\s*[:\\-]?\\s*", "").trim();
        if ((s.startsWith("`") && s.endsWith("`"))
                || (s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'"))) {
            if (s.length() >= 2) {
                s = s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    private static Optional<LiveLineSpan> findUsingBlockSpan(List<String> lines) {
        int first = -1;
        int last = -1;
        for (int i = 0; i < lines.size(); i++) {
            String t = lines.get(i).trim();
            if (t.isEmpty() || t.startsWith("//") || t.startsWith("/*") || t.startsWith("*") || t.startsWith("#")) {
                continue;
            }
            if (t.startsWith("using ") && t.endsWith(";")) {
                if (first == -1) first = i + 1;
                last = i + 1;
            } else if (t.startsWith("namespace ") || t.contains(" class ") || t.contains(" struct ")
                    || t.contains(" interface ") || t.contains(" enum ") || t.contains(" record ")) {
                break;
            }
        }
        return (first != -1) ? Optional.of(new LiveLineSpan(first, last)) : Optional.empty();
    }

    private static Optional<LiveLineSpan> findRegionSpan(List<String> lines, int startLine, int endLine, String regionName) {
        String nameLower = regionName == null ? "" : regionName.toLowerCase(Locale.ROOT);
        int matchedStart = -1;
        boolean exactMatchFound = false;

        for (int ln = startLine; ln <= endLine; ln++) {
            String t = lines.get(ln - 1).trim();
            if (!t.toLowerCase(Locale.ROOT).startsWith("#region")) continue;
            String label = t.substring("#region".length()).trim().toLowerCase(Locale.ROOT);
            if (!nameLower.isEmpty() && label.equals(nameLower)) {
                matchedStart = ln;
                exactMatchFound = true;
                break;
            }
            if (!exactMatchFound && (nameLower.isEmpty() || label.contains(nameLower) || nameLower.contains(label))) {
                if (matchedStart == -1) {
                    matchedStart = ln;
                }
            }
        }
        if (matchedStart == -1) return Optional.empty();

        int depth = 0;
        for (int ln = matchedStart; ln <= lines.size(); ln++) {
            String t = lines.get(ln - 1).trim().toLowerCase(Locale.ROOT);
            if (t.startsWith("#region")) {
                depth++;
            } else if (t.startsWith("#endregion")) {
                depth--;
                if (depth <= 0) {
                    return Optional.of(new LiveLineSpan(matchedStart, ln));
                }
            }
        }
        return Optional.of(new LiveLineSpan(matchedStart, Math.min(endLine, lines.size())));
    }

    private static List<Integer> findAllMarkerLinesInRange(
            List<String> lines, int startLine, int endLine, String cleanedHint) {
        String normHint = cleanedHint.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        if (normHint.isEmpty()) return Collections.emptyList();

        List<Integer> exactMatches = new ArrayList<>();
        List<Integer> substringMatches = new ArrayList<>();

        for (int ln = startLine; ln <= endLine; ln++) {
            String normLine = lines.get(ln - 1).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
            if (normLine.isEmpty()) continue;
            if (normLine.equals(normHint)) {
                exactMatches.add(ln);
            } else if (normLine.contains(normHint)) {
                substringMatches.add(ln);
            }
        }

        if (!exactMatches.isEmpty()) {
            return exactMatches;
        }
        if (!substringMatches.isEmpty()) {
            return substringMatches;
        }

        List<String> tokens = new ArrayList<>();
        Matcher tm = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*").matcher(cleanedHint);
        while (tm.find()) {
            String tok = tm.group().toLowerCase(Locale.ROOT);
            if (tok.length() >= 2) tokens.add(tok);
        }
        if (tokens.isEmpty() || (tokens.size() == 1 && tokens.get(0).length() < 4)) {
            return Collections.emptyList();
        }

        List<Integer> tokenMatches = new ArrayList<>();
        for (int ln = startLine; ln <= endLine; ln++) {
            String lowerLine = lines.get(ln - 1).toLowerCase(Locale.ROOT);
            int pos = 0;
            boolean allFoundInOrder = true;
            for (String tok : tokens) {
                int idx = lowerLine.indexOf(tok, pos);
                if (idx == -1) {
                    allFoundInOrder = false;
                    break;
                }
                pos = idx + tok.length();
            }
            if (allFoundInOrder) {
                tokenMatches.add(ln);
            }
        }
        return tokenMatches;
    }

    public static Optional<LiveLineSpan> resolveLiveSymbolSpan(Path csFile, String itemType, String symbolName) {
        return resolveLiveSymbolSpan(csFile, itemType, symbolName, "");
    }

    public static Optional<LiveLineSpan> resolveLiveSymbolSpan(
            Path csFile, String itemType, String symbolName, String contextHint) {
        if (csFile == null || !Files.exists(csFile) || symbolName == null || symbolName.isBlank()) {
            return Optional.empty();
        }
        try {
            CsStructuralParser.ParsedFile parsed = CsStructuralParser.parse(csFile);
            String cleanTarget = Utils.extractBareIdentifier(symbolName);
            String typeUpper = itemType == null ? "" : itemType.trim().toUpperCase(Locale.ROOT);
            String hint = contextHint == null ? "" : contextHint;

            for (CsStructuralParser.ParsedEnum e : parsed.topEnums()) {
                if (e.name().equalsIgnoreCase(cleanTarget) || e.name().equalsIgnoreCase(symbolName.trim())) {
                    return Optional.of(new LiveLineSpan(e.startLine(), e.endLine()));
                }
            }
            for (CsStructuralParser.ParsedClass cls : parsed.classes()) {
                Optional<LiveLineSpan> found = searchClassLive(cls, typeUpper, symbolName.trim(), cleanTarget, hint);
                if (found.isPresent()) {
                    return found;
                }
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static Optional<LiveLineSpan> searchClassLive(
            CsStructuralParser.ParsedClass cls,
            String typeUpper,
            String rawTarget,
            String cleanTarget,
            String contextHint) {

        boolean preferVar = typeUpper.contains("VAR") || typeUpper.contains("FIELD");
        boolean preferFunc = typeUpper.contains("FUNC") || typeUpper.contains("METHOD") || typeUpper.contains("PROP");
        boolean preferClass = typeUpper.equals("CLASS") || typeUpper.equals("STRUCT")
                || typeUpper.equals("INTERFACE") || typeUpper.equals("RECORD");

        if (preferClass && cls.name().equalsIgnoreCase(cleanTarget)) {
            return Optional.of(new LiveLineSpan(cls.startLine(), cls.endLine()));
        }

        if (preferVar || !preferFunc) {
            for (CsStructuralParser.ParsedVariable v : cls.variables()) {
                String bareVar = Utils.extractBareIdentifier(v.name());
                if (v.name().equalsIgnoreCase(rawTarget) || bareVar.equalsIgnoreCase(cleanTarget)) {
                    return Optional.of(new LiveLineSpan(v.line(), v.line()));
                }
            }
        }

        Optional<LiveLineSpan> matchedFn = matchBestFunctionOverload(cls.functions(), rawTarget, cleanTarget, contextHint);
        if (matchedFn.isPresent()) {
            return matchedFn;
        }

        for (CsStructuralParser.ParsedEnum e : cls.enums()) {
            if (e.name().equalsIgnoreCase(cleanTarget) || e.name().equalsIgnoreCase(rawTarget)) {
                return Optional.of(new LiveLineSpan(e.startLine(), e.endLine()));
            }
        }

        for (CsStructuralParser.ParsedClass nested : cls.nestedClasses()) {
            Optional<LiveLineSpan> found = searchClassLive(nested, typeUpper, rawTarget, cleanTarget, contextHint);
            if (found.isPresent()) {
                return found;
            }
        }

        if (!preferClass && cls.name().equalsIgnoreCase(cleanTarget)) {
            return Optional.of(new LiveLineSpan(cls.startLine(), cls.endLine()));
        }
        return Optional.empty();
    }

    private static Optional<LiveLineSpan> matchBestFunctionOverload(
            List<CsStructuralParser.ParsedFunction> functions,
            String rawTarget,
            String cleanTarget,
            String contextHint) {

        if (functions == null || functions.isEmpty()) {
            return Optional.empty();
        }

        String normRawTarget = normalizeSignature(rawTarget);
        boolean targetHasParens = rawTarget.contains("(") && rawTarget.contains(")");
        String targetParams = targetHasParens
                ? rawTarget.substring(rawTarget.indexOf('(') + 1, rawTarget.lastIndexOf(')')).trim()
                : "";
        int targetParamCount = targetHasParens ? countSignatureParams(targetParams) : -1;

        List<CsStructuralParser.ParsedFunction> bareMatches = new ArrayList<>();

        for (CsStructuralParser.ParsedFunction fn : functions) {
            String bareFn = Utils.extractBareIdentifier(fn.name());
            String fullSig = fn.name() + "(" + fn.params() + ")";
            String bareSig = bareFn + "(" + fn.params() + ")";

            if (normalizeSignature(fullSig).equalsIgnoreCase(normRawTarget)
                    || normalizeSignature(bareSig).equalsIgnoreCase(normRawTarget)) {
                return Optional.of(new LiveLineSpan(fn.startLine(), fn.endLine()));
            }
            if (fn.name().equalsIgnoreCase(rawTarget) || bareFn.equalsIgnoreCase(cleanTarget)) {
                bareMatches.add(fn);
            }
        }

        if (bareMatches.isEmpty()) {
            return Optional.empty();
        }
        if (bareMatches.size() == 1) {
            CsStructuralParser.ParsedFunction only = bareMatches.get(0);
            return Optional.of(new LiveLineSpan(only.startLine(), only.endLine()));
        }

        if (targetHasParens) {
            List<CsStructuralParser.ParsedFunction> countMatches = new ArrayList<>();
            for (CsStructuralParser.ParsedFunction fn : bareMatches) {
                if (countSignatureParams(fn.params()) == targetParamCount) {
                    countMatches.add(fn);
                }
            }
            if (countMatches.size() == 1) {
                CsStructuralParser.ParsedFunction match = countMatches.get(0);
                return Optional.of(new LiveLineSpan(match.startLine(), match.endLine()));
            }
            if (!countMatches.isEmpty()) {
                CsStructuralParser.ParsedFunction best = pickBestByHint(countMatches, targetParams + " " + contextHint);
                return Optional.of(new LiveLineSpan(best.startLine(), best.endLine()));
            }
        }

        if (contextHint != null && !contextHint.isBlank()) {
            CsStructuralParser.ParsedFunction best = pickBestByHint(bareMatches, contextHint);
            return Optional.of(new LiveLineSpan(best.startLine(), best.endLine()));
        }

        CsStructuralParser.ParsedFunction first = bareMatches.get(0);
        return Optional.of(new LiveLineSpan(first.startLine(), first.endLine()));
    }

    private static CsStructuralParser.ParsedFunction pickBestByHint(
            List<CsStructuralParser.ParsedFunction> candidates,
            String hint) {
        String normHint = normalizeSignature(hint).toLowerCase(Locale.ROOT);
        CsStructuralParser.ParsedFunction best = candidates.get(0);
        int bestScore = Integer.MIN_VALUE;

        for (CsStructuralParser.ParsedFunction fn : candidates) {
            int score = 0;
            String bareSig = normalizeSignature(Utils.extractBareIdentifier(fn.name()) + "(" + fn.params() + ")").toLowerCase(Locale.ROOT);
            if (!fn.params().isBlank() && normHint.contains(bareSig)) {
                score += 50;
            }
            String normParams = normalizeSignature(fn.params()).toLowerCase(Locale.ROOT);
            if (!normParams.isBlank() && normHint.contains(normParams)) {
                score += 25;
            }
            for (String token : extractParamTokens(fn.params())) {
                if (token.length() >= 2 && Utils.containsWholeIdentifier(hint, token, true)) {
                    score += 3;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = fn;
            }
        }
        return best;
    }

    private static String normalizeSignature(String s) {
        if (s == null) return "";
        return s.trim()
                .replaceAll("\\s+", " ")
                .replaceAll("\\s*\\(\\s*", "(")
                .replaceAll("\\s*\\)\\s*", ")")
                .replaceAll("\\s*,\\s*", ",");
    }

    private static int countSignatureParams(String params) {
        if (params == null || params.isBlank()) return 0;
        int count = 1;
        int angleDepth = 0;
        int parenDepth = 0;
        for (int i = 0; i < params.length(); i++) {
            char c = params.charAt(i);
            if (c == '<') angleDepth++;
            else if (c == '>') angleDepth = Math.max(0, angleDepth - 1);
            else if (c == '(') parenDepth++;
            else if (c == ')') parenDepth = Math.max(0, parenDepth - 1);
            else if (c == ',' && angleDepth == 0 && parenDepth == 0) count++;
        }
        return count;
    }

    private static List<String> extractParamTokens(String params) {
        List<String> tokens = new ArrayList<>();
        if (params == null || params.isBlank()) return tokens;
        Set<String> ignored = Set.of("ref", "out", "in", "params", "this", "null", "true", "false");
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*").matcher(params);
        while (m.find()) {
            String tok = m.group();
            if (!ignored.contains(tok.toLowerCase(Locale.ROOT))) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

    public static String refreshManifestLinesLive(Path workspaceDir, String manifest, String editedFileName) {
        if (manifest == null || manifest.isBlank() || editedFileName == null || editedFileName.isBlank()) {
            return manifest;
        }
        Path csFile = workspaceDir.resolve(editedFileName).toAbsolutePath().normalize();
        if (!Files.exists(csFile)) {
            return manifest;
        }
        String editedKey = Utils.normalizeFileKey(editedFileName);
        Pattern fullEntryPat = Pattern.compile(
                "(?i)FILE:\\s*([^|]+)\\|\\s*TYPE:\\s*([^|]+)\\|\\s*NAME:\\s*([^|]+)\\|\\s*(LINES:\\s*)(\\d+)(?:-(\\d+))?");

        String[] lines = manifest.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher m = fullEntryPat.matcher(line);
            if (m.find() && Utils.normalizeFileKey(m.group(1)).equals(editedKey)) {
                String type = m.group(2).trim();
                String name = m.group(3).trim();
                Optional<LiveLineSpan> live = resolveLiveSymbolSpan(csFile, type, name);
                if (live.isPresent()) {
                    String replacement = m.group(4) + live.get().startLine() + "-" + live.get().endLine();
                    int spanStart = m.start(4);
                    int spanEnd = m.group(6) != null ? m.end(6) : m.end(5);
                    line = line.substring(0, spanStart) + replacement + line.substring(spanEnd);
                }
            }
            out.append(line);
            if (i < lines.length - 1) out.append("\n");
        }
        return out.toString();
    }

    private static final Pattern INLINE_LINE_REF_PATTERN = Pattern.compile(
            "(?i)\\b(lines?)\\s+(\\d+)(?:\\s*-\\s*(\\d+))?\\b"
    );
    private static final Pattern MANIFEST_FILE_PATTERN = Pattern.compile("(?i)FILE:\\s*([^|]+)");
    private static final Pattern MANIFEST_LINES_PATTERN = Pattern.compile("(?i)(LINES:\\s*)(\\d+)(?:-(\\d+))?");

    private static int shiftPoint(int line, ActionType completedAction, int anchorLine, int delta) {
        if (completedAction == ActionType.INSERT_BEFORE || completedAction == ActionType.CREATE_FILE) {
            return line >= anchorLine ? Math.max(1, line + delta) : line;
        }
        return line > anchorLine ? Math.max(1, line + delta) : line;
    }

    private static int[] shiftRange(int start, int end, ActionType completedAction, int anchorLine, int delta) {
        int newStart = shiftPoint(start, completedAction, anchorLine, delta);
        int newEnd;
        if (completedAction == ActionType.MODIFY && start <= anchorLine && end >= anchorLine) {
            newEnd = Math.max(newStart, end + delta);
        } else {
            newEnd = Math.max(newStart, shiftPoint(end, completedAction, anchorLine, delta));
        }
        return new int[]{newStart, newEnd};
    }

    private void shiftSubsequentSteps(
            String fileName,
            ActionType completedAction,
            int anchorLine,
            int delta,
            List<PlanStep> remainingSteps) {
        if (delta == 0) return;

        String editedKey = Utils.normalizeFileKey(fileName);

        for (PlanStep step : remainingSteps) {
            boolean sameFile = Utils.normalizeFileKey(step.file).equals(editedKey);

            if (sameFile) {
                boolean shiftStart;
                boolean shiftEnd;

                if (completedAction == ActionType.INSERT_BEFORE || completedAction == ActionType.CREATE_FILE) {
                    shiftStart = step.startLine >= anchorLine;
                    shiftEnd = step.endLine >= anchorLine;
                } else if (completedAction == ActionType.MODIFY) {
                    boolean insertAfterModifiedEnd = (step.actionType == ActionType.INSERT_AFTER && step.startLine == anchorLine);
                    shiftStart = (step.startLine > anchorLine) || insertAfterModifiedEnd;
                    shiftEnd = (step.endLine > anchorLine) || insertAfterModifiedEnd;
                } else {
                    boolean sameLineInsertAfter = (step.actionType == ActionType.INSERT_AFTER && step.startLine == anchorLine);
                    shiftStart = (step.startLine > anchorLine) || sameLineInsertAfter;
                    shiftEnd = (step.endLine > anchorLine) || sameLineInsertAfter;
                }

                if (shiftStart) {
                    step.startLine += delta;
                    step.endLine += delta;
                } else if (shiftEnd) {
                    step.endLine += delta;
                }
            }

            step.conceptualChange = shiftLineNumbersInGoal(
                    step.conceptualChange, sameFile, fileName, completedAction, anchorLine, delta);
        }
    }

    private String shiftLineNumbersInGoal(
            String goal,
            boolean sameFile,
            String editedFileName,
            ActionType completedAction,
            int anchorLine,
            int delta) {
        if (goal == null || goal.isBlank() || delta == 0) return goal;

        String baseName = Paths.get(editedFileName).getFileName().toString();
        Pattern explicitFileColonRef = Pattern.compile(
                "(?i)\\b(" + Pattern.quote(baseName) + ":)(\\d+)(?:-(\\d+))?\\b");
        Matcher fm = explicitFileColonRef.matcher(goal);
        StringBuilder afterFileRef = new StringBuilder();
        while (fm.find()) {
            int s = Integer.parseInt(fm.group(2));
            if (fm.group(3) != null) {
                int e = Integer.parseInt(fm.group(3));
                int[] shifted = shiftRange(s, e, completedAction, anchorLine, delta);
                fm.appendReplacement(afterFileRef, Matcher.quoteReplacement(fm.group(1) + shifted[0] + "-" + shifted[1]));
            } else {
                int newS = shiftPoint(s, completedAction, anchorLine, delta);
                fm.appendReplacement(afterFileRef, Matcher.quoteReplacement(fm.group(1) + newS));
            }
        }
        fm.appendTail(afterFileRef);
        String updated = afterFileRef.toString();

        if (!sameFile) {
            return updated;
        }

        Matcher lm = INLINE_LINE_REF_PATTERN.matcher(updated);
        StringBuilder out = new StringBuilder();
        while (lm.find()) {
            String prefixBefore = updated.substring(Math.max(0, lm.start() - 40), lm.start());
            Matcher otherFileCheck = Pattern.compile("([A-Za-z_][A-Za-z0-9_.-]*\\.cs)\\s*$").matcher(prefixBefore);
            if (otherFileCheck.find() && !Utils.normalizeFileKey(otherFileCheck.group(1)).equals(Utils.normalizeFileKey(editedFileName))) {
                lm.appendReplacement(out, Matcher.quoteReplacement(lm.group(0)));
                continue;
            }

            int s = Integer.parseInt(lm.group(2));
            if (lm.group(3) != null) {
                int e = Integer.parseInt(lm.group(3));
                int[] shifted = shiftRange(s, e, completedAction, anchorLine, delta);
                lm.appendReplacement(out, Matcher.quoteReplacement(lm.group(1) + " " + shifted[0] + "-" + shifted[1]));
            } else {
                int newS = shiftPoint(s, completedAction, anchorLine, delta);
                lm.appendReplacement(out, Matcher.quoteReplacement(lm.group(1) + " " + newS));
            }
        }
        lm.appendTail(out);
        return out.toString();
    }

    public String shiftManifestLines(
            String manifest,
            String editedFileName,
            ActionType completedAction,
            int anchorLine,
            int delta) {
        if (manifest == null || manifest.isBlank() || delta == 0) {
            return manifest;
        }
        String editedKey = Utils.normalizeFileKey(editedFileName);
        String[] lines = manifest.split("\\r?\\n", -1);
        StringBuilder rebuilt = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher fileMatch = MANIFEST_FILE_PATTERN.matcher(line);
            if (fileMatch.find() && Utils.normalizeFileKey(fileMatch.group(1)).equals(editedKey)) {
                Matcher lineMatch = MANIFEST_LINES_PATTERN.matcher(line);
                if (lineMatch.find()) {
                    int s = Integer.parseInt(lineMatch.group(2));
                    String replacement;
                    if (lineMatch.group(3) != null) {
                        int e = Integer.parseInt(lineMatch.group(3));
                        int[] shifted = shiftRange(s, e, completedAction, anchorLine, delta);
                        replacement = lineMatch.group(1) + shifted[0] + "-" + shifted[1];
                    } else {
                        int newS = shiftPoint(s, completedAction, anchorLine, delta);
                        replacement = lineMatch.group(1) + newS;
                    }
                    line = line.substring(0, lineMatch.start()) + replacement + line.substring(lineMatch.end());
                }
            }
            rebuilt.append(line);
            if (i < lines.length - 1) rebuilt.append("\n");
        }
        return rebuilt.toString();
    }

    private String generateNewFileDiff(String fileName, List<String> newLines) {
        StringBuilder diff = new StringBuilder();
        diff.append("--- /dev/null\n");
        diff.append("+++ b/").append(fileName).append("\n");
        int newStart = newLines.isEmpty() ? 0 : 1;
        diff.append(String.format("@@ -0,0 +%d,%d @@\n", newStart, newLines.size()));
        for (String line : newLines) {
            diff.append("+").append(line).append("\n");
        }
        return diff.toString();
    }

    private String generateInsertionDiff(String fileName, List<String> oldContent, int insertIdx, List<String> newLines) {
        if (newLines.isEmpty()) {
            return "";
        }
        StringBuilder diff = new StringBuilder();
        diff.append("--- a/").append(fileName).append("\n");
        diff.append("+++ b/").append(fileName).append("\n");

        int ctxLines = 3;
        int preCtxStart = Math.max(0, insertIdx - ctxLines);
        int postCtxEnd = Math.min(oldContent.size(), insertIdx + ctxLines);

        int oldHunkLen = (insertIdx - preCtxStart) + (postCtxEnd - insertIdx);
        int newHunkLen = oldHunkLen + newLines.size();

        int oldHunkStart = (oldHunkLen == 0) ? 0 : preCtxStart + 1;
        int newHunkStart = (newHunkLen == 0) ? 0 : preCtxStart + 1;

        diff.append(String.format("@@ -%d,%d +%d,%d @@\n", oldHunkStart, oldHunkLen, newHunkStart, newHunkLen));

        for (int i = preCtxStart; i < insertIdx; i++) {
            diff.append(" ").append(oldContent.get(i)).append("\n");
        }
        for (String added : newLines) {
            diff.append("+").append(added).append("\n");
        }
        for (int i = insertIdx; i < postCtxEnd; i++) {
            diff.append(" ").append(oldContent.get(i)).append("\n");
        }

        return diff.toString();
    }

    private String generateUnifiedDiffForRange(String fileName, List<String> oldContent, int startIdx, int endIdx, List<String> newLines) {
        int ctxLines = 3;
        int preCtxStart = Math.max(0, startIdx - ctxLines);
        int postStart = Math.max(startIdx, endIdx + 1);
        int postCtxEnd = Math.min(oldContent.size(), postStart + ctxLines);

        List<String> oldSlice = (endIdx >= startIdx && startIdx < oldContent.size())
                ? oldContent.subList(startIdx, Math.min(oldContent.size(), endIdx + 1))
                : Collections.emptyList();

        List<String> bodyDiff = computeLineDiffMyers(oldSlice, newLines);

        List<String> fullWindowOps = new ArrayList<>();
        for (int i = preCtxStart; i < startIdx; i++) {
            fullWindowOps.add(" " + oldContent.get(i));
        }
        fullWindowOps.addAll(bodyDiff);
        for (int i = postStart; i < postCtxEnd; i++) {
            fullWindowOps.add(" " + oldContent.get(i));
        }

        return formatUnifiedDiffFromOps(fileName, fullWindowOps, preCtxStart, preCtxStart, ctxLines);
    }

    private String generateFullFileUnifiedDiff(String fileName, List<String> oldContent, List<String> newContent) {
        List<String> ops = computeLineDiffMyers(oldContent, newContent);
        return formatUnifiedDiffFromOps(fileName, ops, 0, 0, 3);
    }

    private String formatUnifiedDiffFromOps(String fileName, List<String> ops, int startOldIdx, int startNewIdx, int ctxLines) {
        List<DiffEntry> entries = new ArrayList<>(ops.size());
        List<Integer> changedIndices = new ArrayList<>();
        int curOldIdx = startOldIdx;
        int curNewIdx = startNewIdx;

        for (int k = 0; k < ops.size(); k++) {
            String op = ops.get(k);
            entries.add(new DiffEntry(op, curOldIdx, curNewIdx));
            if (op.startsWith(" ")) {
                curOldIdx++;
                curNewIdx++;
            } else if (op.startsWith("-")) {
                changedIndices.add(k);
                curOldIdx++;
            } else if (op.startsWith("+")) {
                changedIndices.add(k);
                curNewIdx++;
            }
        }

        if (changedIndices.isEmpty()) {
            return "";
        }

        List<int[]> clusters = new ArrayList<>();
        int clusterStart = changedIndices.get(0);
        int prevChange = clusterStart;

        for (int idx = 1; idx < changedIndices.size(); idx++) {
            int curChange = changedIndices.get(idx);
            if (curChange - prevChange <= (2 * ctxLines) + 1) {
                prevChange = curChange;
            } else {
                clusters.add(new int[]{clusterStart, prevChange});
                clusterStart = curChange;
                prevChange = curChange;
            }
        }
        clusters.add(new int[]{clusterStart, prevChange});

        StringBuilder diff = new StringBuilder();
        diff.append("--- a/").append(fileName).append("\n");
        diff.append("+++ b/").append(fileName).append("\n");

        for (int[] cluster : clusters) {
            int hunkStartEntry = Math.max(0, cluster[0] - ctxLines);
            int hunkEndEntry = Math.min(entries.size() - 1, cluster[1] + ctxLines);

            int oldStart0 = entries.get(hunkStartEntry).oldIdxBefore();
            int newStart0 = entries.get(hunkStartEntry).newIdxBefore();
            int oldLen = 0;
            int newLen = 0;

            for (int k = hunkStartEntry; k <= hunkEndEntry; k++) {
                String op = entries.get(k).op();
                if (op.startsWith(" ")) {
                    oldLen++;
                    newLen++;
                } else if (op.startsWith("-")) {
                    oldLen++;
                } else if (op.startsWith("+")) {
                    newLen++;
                }
            }

            int oldHunkStart = (oldLen == 0) ? oldStart0 : oldStart0 + 1;
            int newHunkStart = (newLen == 0) ? newStart0 : newStart0 + 1;

            diff.append(String.format("@@ -%d,%d +%d,%d @@\n", oldHunkStart, oldLen, newHunkStart, newLen));
            for (int k = hunkStartEntry; k <= hunkEndEntry; k++) {
                diff.append(entries.get(k).op()).append("\n");
            }
        }

        return diff.toString();
    }

    private List<String> computeLineDiffMyers(List<String> a, List<String> b) {
        int prefix = 0;
        int maxPrefix = Math.min(a.size(), b.size());
        while (prefix < maxPrefix && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        int maxSuffix = Math.min(a.size() - prefix, b.size() - prefix);
        while (suffix < maxSuffix && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }

        List<String> result = new ArrayList<>(a.size() + b.size());
        for (int i = 0; i < prefix; i++) {
            result.add(" " + a.get(i));
        }

        List<String> subA = a.subList(prefix, a.size() - suffix);
        List<String> subB = b.subList(prefix, b.size() - suffix);
        int n = subA.size();
        int m = subB.size();

        if (n == 0) {
            for (String line : subB) result.add("+" + line);
        } else if (m == 0) {
            for (String line : subA) result.add("-" + line);
        } else {
            int maxD = Math.min(n + m, MAX_MYERS_EDIT_DISTANCE);
            int offset = maxD;
            int[] v = new int[2 * maxD + 1];
            List<int[]> trace = new ArrayList<>();
            boolean found = false;

            for (int d = 0; d <= maxD; d++) {
                trace.add(v.clone());
                for (int k = -d; k <= d; k += 2) {
                    int x;
                    if (k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])) {
                        x = v[offset + k + 1];
                    } else {
                        x = v[offset + k - 1] + 1;
                    }
                    int y = x - k;
                    while (x < n && y < m && subA.get(x).equals(subB.get(y))) {
                        x++;
                        y++;
                    }
                    v[offset + k] = x;
                    if (x >= n && y >= m) {
                        found = true;
                        break;
                    }
                }
                if (found) break;
            }

            if (!found) {
                for (String line : subA) result.add("-" + line);
                for (String line : subB) result.add("+" + line);
            } else {
                List<String> middleOps = new ArrayList<>();
                int x = n;
                int y = m;
                for (int d = trace.size() - 1; d > 0; d--) {
                    int[] prevV = trace.get(d);
                    int k = x - y;
                    int prevK;
                    if (k == -d || (k != d && prevV[offset + k - 1] < prevV[offset + k + 1])) {
                        prevK = k + 1;
                    } else {
                        prevK = k - 1;
                    }
                    int prevX = prevV[offset + prevK];
                    int prevY = prevX - prevK;

                    while (x > prevX && y > prevY) {
                        middleOps.add(" " + subA.get(x - 1));
                        x--;
                        y--;
                    }
                    if (x == prevX) {
                        middleOps.add("+" + subB.get(prevY));
                    } else {
                        middleOps.add("-" + subA.get(prevX));
                    }
                    x = prevX;
                    y = prevY;
                }
                while (x > 0 && y > 0) {
                    middleOps.add(" " + subA.get(x - 1));
                    x--;
                    y--;
                }
                Collections.reverse(middleOps);
                result.addAll(middleOps);
            }
        }

        for (int i = a.size() - suffix; i < a.size(); i++) {
            result.add(" " + a.get(i));
        }

        return result;
    }
}