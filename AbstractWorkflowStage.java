import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public abstract class AbstractWorkflowStage<I, O> {

    public static class StageAbortException extends RuntimeException {
        public StageAbortException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    protected final Path workspaceDir;
    protected final LlamaClient llamaClient;
    protected final ThinkLoopExecutor thinkLoop;
    protected final DiffAndPatchManager diffManager;
    protected final InteractionController interaction;
    protected final WorkflowLimits limits;
    protected final Set<Path> activeTrackedFiles;
    protected final Path limitsFilePath;
    protected int activeMaxContextSplitDepth;
    protected boolean lastTurnFellBackToNoThink = false;

    protected AbstractWorkflowStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        this.workspaceDir = workspaceDir;
        this.llamaClient = llamaClient;
        this.thinkLoop = thinkLoop;
        this.diffManager = diffManager;
        this.interaction = interaction;
        this.limits = limits;
        this.activeTrackedFiles = activeTrackedFiles;
        this.limitsFilePath = limitsFilePath;
        this.activeMaxContextSplitDepth = limits.getMaxContextSplitDepth();
    }

    public abstract int getStageNumber();

    public abstract String getStageName();

    protected int getActiveMaxContextSplitDepth() {
        return activeMaxContextSplitDepth;
    }

    protected void resetThinkFallbackFlag() {
        this.lastTurnFellBackToNoThink = false;
    }

    protected boolean didTurnFallbackToNoThink() {
        return this.lastTurnFellBackToNoThink;
    }

    protected void recordThinkFallbackIfOccurred() {
        if (llamaClient.didLastCompletionFallbackToNoThink()) {
            this.lastTurnFellBackToNoThink = true;
        }
    }

    protected String callThinkTracked(String systemPrompt, String userPrompt) {
        String response = llamaClient.chatCompletion(systemPrompt, userPrompt);
        recordThinkFallbackIfOccurred();
        return response;
    }

    protected String callThinkTracked(String systemPrompt, String userPrompt, int customMaxTokens) {
        String response = llamaClient.chatCompletion(systemPrompt, userPrompt, customMaxTokens);
        recordThinkFallbackIfOccurred();
        return response;
    }

    protected String callThinkCodeTracked(String systemPrompt, String userPrompt) {
        String response = llamaClient.chatCompletionCode(systemPrompt, userPrompt);
        recordThinkFallbackIfOccurred();
        return response;
    }

    /**
     * Checks whether {@code currentDepth} is within the stage-local split depth limit.
     * If exceeded, prompts the user for additional stage-local split depth without mutating limits.txt.
     */
    protected boolean ensureSplitDepthAllowed(int currentDepth) {
        if (currentDepth <= activeMaxContextSplitDepth) {
            return true;
        }
        int extra = interaction.awaitLimitIncreaseGate(
                "Stage " + getStageNumber() + " (" + getStageName() + ") Context Split Depth",
                activeMaxContextSplitDepth);
        if (extra > 0) {
            // Stage-local only: do NOT mutate limits or limits.txt
            activeMaxContextSplitDepth += extra;
            return true;
        }
        return false;
    }

    protected abstract O runStageLogic(I input) throws IOException;

    protected abstract O handleContextLimitExceeded(
            I input,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException;

    public final O execute(I input) throws IOException {
        this.activeMaxContextSplitDepth = limits.getMaxContextSplitDepth();
        int splitDepth = 0;
        LlamaClient.ContextLimitExceededException lastContextEx = null;

        while (true) {
            try {
                if (splitDepth == 0) {
                    return runStageLogic(input);
                }
                return handleContextLimitExceeded(input, lastContextEx, splitDepth);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                splitDepth++;
                if (ensureSplitDepthAllowed(splitDepth)) {
                    System.err.printf(
                            "%n[Stage %d: %s] Context limit exceeded (%s). Running stage-specific split recovery (depth %d/%d)...%n",
                            getStageNumber(), getStageName(), cle.getMessage(), splitDepth, activeMaxContextSplitDepth);
                    lastContextEx = cle;
                    continue;
                }
                return handleError(input, cle);
            } catch (StageAbortException sae) {
                throw sae;
            } catch (Throwable t) {
                return handleError(input, t);
            }
        }
    }

    protected O handleError(I input, Throwable error) throws IOException {
        if (error instanceof LlamaClient.ContextLimitExceededException cle
                && activeMaxContextSplitDepth > 0) {
            System.err.printf("%n[Stage %d: %s] Context limit could not be resolved within split depth %d: %s%n",
                    getStageNumber(), getStageName(), activeMaxContextSplitDepth, cle.getMessage());
        } else {
            System.err.printf("%n[Stage %d: %s - ERROR]: %s%n",
                    getStageNumber(), getStageName(),
                    (error.getMessage() != null && !error.getMessage().isBlank())
                            ? error.getMessage()
                            : error.getClass().getSimpleName());
        }

        Set<Path> toCheck = new LinkedHashSet<>(activeTrackedFiles);
        try {
            toCheck.addAll(diffManager.findOrphanedDiffFiles(workspaceDir));
        } catch (IOException ignored) {
        }

        if (!toCheck.isEmpty() && hasActiveDiffs(toCheck)) {
            String reason = String.format("Stage %d (%s) stopped due to error: %s",
                    getStageNumber(), getStageName(),
                    (error.getMessage() != null && !error.getMessage().isBlank())
                            ? error.getMessage()
                            : error.getClass().getSimpleName());
            boolean shouldRevert = interaction.awaitConfirmRevertGate(reason);
            if (shouldRevert) {
                diffManager.rollback(toCheck);
            } else {
                System.out.println("User chose not to revert. Current file changes retained.");
            }
            activeTrackedFiles.clear();
        }

        interaction.notifyWorkflowEnded(String.format("Stage %d (%s) ended due to error.", getStageNumber(), getStageName()));
        throw new StageAbortException("Stage " + getStageNumber() + " (" + getStageName() + ") aborted.", error);
    }

    protected boolean hasActiveDiffs(Set<Path> files) {
        for (Path f : files) {
            if (Files.exists(diffManager.getDiffPath(f))) {
                return true;
            }
        }
        return false;
    }

    private int findNearestBoundary(String text, String delim, int lo, int hi, int target) {
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        int idx = text.indexOf(delim, lo);
        while (idx != -1 && idx <= hi) {
            int candidate = idx + delim.length();
            int dist = Math.abs(candidate - target);
            if (dist < bestDist) {
                bestDist = dist;
                best = candidate;
            }
            idx = text.indexOf(delim, idx + 1);
        }
        return best;
    }

    public static String stripMarkdownLabels(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (String line : text.split("\\r?\\n", -1)) {
            String cleaned = line
                    .replaceAll("^\\s*#{1,6}\\s*", "")
                    .replace("**", "")
                    .replace("`", "");
            sb.append(cleaned).append("\n");
        }
        return sb.toString();
    }

    protected String extractField(String text, String prefix) {
        if (text == null) return "";
        String result = "";
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(prefix)) {
                result = trimmed.substring(prefix.length()).trim();
            }
        }
        return result;
    }

    protected String extractBlockAfter(String text, String header) {
        if (text == null) return "";
        int bestIdx = -1;
        int searchFrom = 0;
        while (searchFrom < text.length()) {
            int idx = text.indexOf(header, searchFrom);
            if (idx == -1) break;
            if (idx == 0 || text.charAt(idx - 1) == '\n' || text.charAt(idx - 1) == '\r') {
                bestIdx = idx;
            }
            searchFrom = idx + header.length();
        }
        if (bestIdx == -1) {
            bestIdx = text.lastIndexOf(header);
        }
        if (bestIdx == -1) return "";
        return text.substring(bestIdx + header.length()).trim();
    }

    protected String extractBetween(String text, String startMarker, String endMarker) {
        if (text == null) return "";
        int s = text.indexOf(startMarker);
        int e = text.indexOf(endMarker);
        if (s == -1 || e == -1 || e <= s) return text.trim();
        return text.substring(s + startMarker.length(), e).trim();
    }

    protected static String stripLastExtension(String fileName) {
        if (fileName == null) return "";
        String trimmed = fileName.trim();
        int lastDot = trimmed.lastIndexOf('.');
        int lastSep = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (lastDot > lastSep) {
            return trimmed.substring(0, lastDot);
        }
        return trimmed;
    }

    protected static String ensureCsExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".cs") || lower.endsWith(".summary")) {
            return fileName;
        }
        return fileName + ".cs";
    }

    protected static boolean isSummaryPath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".summary") || lower.contains("summarizedcs");
    }

    protected String readLinesSlice(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file)) return "";
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty()) return "";

        int minLine = Math.min(startLine, endLine);
        int maxLine = Math.max(startLine, endLine);
        if (minLine > all.size()) return "";

        int s = Math.max(0, Math.min(minLine - 1, all.size() - 1));
        int e = Math.max(s + 1, Math.min(all.size(), maxLine));
        return String.join("\n", all.subList(s, e));
    }

    protected String readNumberedLinesSlice(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file)) return "[File not found: " + file.getFileName() + "]";
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty()) return "[File is empty]";

        int minLine = Math.max(1, Math.min(startLine, endLine));
        int maxLine = Math.min(all.size(), Math.max(startLine, endLine));
        if (minLine > all.size()) {
            return "[Requested lines exceed EOF (" + all.size() + " lines)]";
        }

        StringBuilder sb = new StringBuilder();
        for (int lineNum = minLine; lineNum <= maxLine; lineNum++) {
            sb.append(lineNum).append(": ").append(all.get(lineNum - 1)).append("\n");
        }
        return sb.toString().trim();
    }

    protected String readContextWindow(Path file, int startLine, int endLine) throws IOException {
        if (!Files.exists(file) || endLine < 1 || endLine < startLine) return "";
        List<String> all = Files.readAllLines(file);
        if (all.isEmpty() || startLine > all.size()) return "";
        int s = Math.max(0, startLine - 1);
        int e = Math.min(all.size(), endLine);
        if (s >= e) return "";
        return String.join("\n", all.subList(s, e));
    }

    protected List<String> splitTextInHalfLossless(String text) {
        if (text == null || text.length() < 2) {
            return List.of(text == null ? "" : text);
        }
        int mid = text.length() / 2;
        int searchRadius = Math.max(20, text.length() / 4);
        int lo = Math.max(1, mid - searchRadius);
        int hi = Math.min(text.length() - 1, mid + searchRadius);

        int splitIdx = findNearestBoundary(text, "\n\n", lo, hi, mid);
        if (splitIdx == -1) splitIdx = findNearestBoundary(text, "\n", lo, hi, mid);
        if (splitIdx == -1) splitIdx = findNearestBoundary(text, ". ", lo, hi, mid);
        if (splitIdx == -1) splitIdx = findNearestBoundary(text, " ", lo, hi, mid);
        if (splitIdx == -1) splitIdx = mid;

        String left = text.substring(0, splitIdx).trim();
        String right = text.substring(splitIdx).trim();
        if (left.isEmpty() || right.isEmpty()) {
            left = text.substring(0, mid);
            right = text.substring(mid);
        }

        int overlapStart = Math.max(0, splitIdx - Math.min(160, splitIdx / 3));
        int cleanOverlap = text.indexOf(' ', overlapStart);
        if (cleanOverlap != -1 && cleanOverlap < splitIdx) {
            overlapStart = cleanOverlap + 1;
        }
        String overlapSnippet = text.substring(overlapStart, splitIdx).trim();
        if (!overlapSnippet.isEmpty() && overlapSnippet.length() < right.length()) {
            right = "[...continued after: \"" + overlapSnippet + "\"]\n" + right;
        }

        return List.of(left, right);
    }

    protected int findCodeCutBeforeFunction(List<String> lines, int startIdx, int maxEndIdx) {
        int boundedEnd = Math.min(lines.size() - 1, maxEndIdx);
        if (boundedEnd <= startIdx) {
            return boundedEnd;
        }

        int depth = 0;
        Deque<Integer> openHeaderLineStack = new ArrayDeque<>();
        int lastDeclCandidate = startIdx;

        for (int i = startIdx; i <= boundedEnd; i++) {
            String raw = lines.get(i);
            String trimmed = raw.trim();
            String masked = CsStructuralParser.maskCommentsAndStrings(raw);

            if (depth <= 1 && !trimmed.isEmpty() && !trimmed.startsWith("{") && !trimmed.startsWith("}")) {
                if (trimmed.contains("(") && !trimmed.endsWith(";")) {
                    lastDeclCandidate = i;
                }
            }

            for (int c = 0; c < masked.length(); c++) {
                char ch = masked.charAt(c);
                if (ch == '{') {
                    depth++;
                    openHeaderLineStack.push(lastDeclCandidate);
                } else if (ch == '}') {
                    depth = Math.max(0, depth - 1);
                    if (!openHeaderLineStack.isEmpty()) {
                        openHeaderLineStack.pop();
                    }
                    lastDeclCandidate = i + 1;
                }
            }
        }

        if (!openHeaderLineStack.isEmpty()) {
            int enclosingFuncStart = openHeaderLineStack.peekLast();
            if (enclosingFuncStart > startIdx) {
                return enclosingFuncStart - 1;
            }

            for (int i = boundedEnd; i > startIdx; i--) {
                String t = lines.get(i).trim();
                if (t.equals("}") || t.endsWith(";")) {
                    return i;
                }
            }
            return -1;
        }

        return boundedEnd;
    }
}