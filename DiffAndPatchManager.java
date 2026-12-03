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

    private record DiffEntry(String op, int oldIdxBefore, int newIdxBefore) {}
    private record FileFormat(boolean hasBom, String lineSeparator) {}
    private record OriginalSnapshot(boolean existed, List<String> lines) {}

    private final Map<Path, OriginalSnapshot> originalSnapshots = new LinkedHashMap<>();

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
        originalSnapshots.clear();
        for (Path csFile : csFiles) {
            Path normalized = csFile.toAbsolutePath().normalize();
            Path diffPath = getDiffPath(normalized);
            Files.deleteIfExists(diffPath);
            boolean exists = Files.exists(normalized);
            List<String> origLines = exists ? readNormalizedLines(normalized) : Collections.emptyList();
            originalSnapshots.put(normalized, new OriginalSnapshot(exists, List.copyOf(origLines)));
        }
    }

    public void rollback(Set<Path> csFiles) throws IOException {
        Set<Path> touchedDiffDirs = new LinkedHashSet<>();
        for (Path csFile : csFiles) {
            Path normalized = csFile.toAbsolutePath().normalize();
            Path diffPath = getDiffPath(normalized);
            if (Files.exists(diffPath)) {
                reverseApplyDiffFile(normalized, diffPath);
                Files.deleteIfExists(diffPath);
                if (diffPath.getParent() != null) {
                    touchedDiffDirs.add(diffPath.getParent());
                }
            }
            originalSnapshots.remove(normalized);
        }
        deleteEmptyDiffDirs(touchedDiffDirs);
        System.out.println("Rollback complete: Reversed git diffs to restore exact pre-Execute state.");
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

    public record StepApplyResult(String stepDiff, int anchorLine, int delta) {}

   public StepApplyResult applyStepAndGenerateDiff(Path csFile, PlanStep currentStep,List<String> newLines, List<PlanStep> remainingSteps) throws IOException {
        Path normalized = csFile.toAbsolutePath().normalize();
        String lowerPath = normalized.toString().toLowerCase(Locale.ROOT);
        if (lowerPath.endsWith(".summary") || lowerPath.contains("summarizedcs")) {
            throw new IllegalArgumentException("Security violation: Agent is strictly forbidden from modifying .summary files.");
        }

        boolean fileExists = Files.exists(normalized);
        FileFormat format = detectFileFormat(normalized);
        List<String> beforeStepLines = fileExists ? readNormalizedLines(normalized) : Collections.emptyList();

        if (!originalSnapshots.containsKey(normalized)) {
            originalSnapshots.put(normalized, new OriginalSnapshot(fileExists, List.copyOf(beforeStepLines)));
        }

        String stepDiffText;
        List<String> updatedFileLines = new ArrayList<>();
        int delta;
        int anchorLineForShift;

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
            stepDiffText = generateInsertionDiff(normalized.getFileName().toString(), beforeStepLines, insertIdx, newLines);
            updatedFileLines.addAll(beforeStepLines.subList(0, insertIdx));
            updatedFileLines.addAll(newLines);
            updatedFileLines.addAll(beforeStepLines.subList(insertIdx, beforeStepLines.size()));
            delta = newLines.size();
            anchorLineForShift = currentStep.startLine;
        } else if (currentStep.actionType == ActionType.INSERT_AFTER) {
            int insertIdx = Math.max(0, Math.min(currentStep.endLine, beforeStepLines.size()));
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

        shiftSubsequentSteps(currentStep.file, currentStep.actionType, anchorLineForShift, delta, remainingSteps);
        return new StepApplyResult(stepDiffText.trim(), anchorLineForShift, delta);
    }

    private static final Pattern INLINE_LINE_REF_PATTERN = Pattern.compile(
        "(?i)\\b(lines?)\\s+(\\d+)(?:\\s*-\\s*(\\d+))?\\b"
    );
    private static final Pattern MANIFEST_FILE_PATTERN = Pattern.compile("(?i)FILE:\\s*([^|]+)");
    private static final Pattern MANIFEST_LINES_PATTERN = Pattern.compile("(?i)(LINES:\\s*)(\\d+)(?:-(\\d+))?");

    private static String normalizeFileKey(String pathOrName) {
        if (pathOrName == null) return "";
        String cleaned = pathOrName.trim().replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        int slash = cleaned.lastIndexOf('/');
        String base = (slash >= 0) ? cleaned.substring(slash + 1) : cleaned;
        return base.toLowerCase(Locale.ROOT);
    }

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

        String editedKey = normalizeFileKey(fileName);

        for (PlanStep step : remainingSteps) {
            boolean sameFile = normalizeFileKey(step.file).equals(editedKey);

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
            if (otherFileCheck.find() && !normalizeFileKey(otherFileCheck.group(1)).equals(normalizeFileKey(editedFileName))) {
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
        String editedKey = normalizeFileKey(editedFileName);
        String[] lines = manifest.split("\\r?\\n", -1);
        StringBuilder rebuilt = new StringBuilder();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            Matcher fileMatch = MANIFEST_FILE_PATTERN.matcher(line);
            if (fileMatch.find() && normalizeFileKey(fileMatch.group(1)).equals(editedKey)) {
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