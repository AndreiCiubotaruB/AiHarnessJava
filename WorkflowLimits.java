import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public class WorkflowLimits {

    private int maxThinkSteps = 3;
    private int maxVerifyIterations = 3;
    private int maxContextSplitDepth = 4;
    private int maxTokens = 15000;
    private int maxSummaryChunkChars = 10000;
    private int maxSummarizerSliceChars = 12000;
    private int maxAccumulatedThoughtChars = 3500;
    private int maxInspectChunkLines = 120;
    private int maxExecuteReadOnlyPaddingLines = 5;
    private int maxVerifyChunkChars = 9000;
    private int maxReasoningChunks = 3500;
    private int maxLandmarksPerChunk = 40;
    private int maxSectionAnchorChunkChars = 3000;
    private int maxReferenceContextChars = 3500;
    private int maxDepSnippetLines = 30;
    private int maxFeedbackContextChars = 2500;

    public static WorkflowLimits defaults(int defaultMaxTokens) {
        WorkflowLimits limits = new WorkflowLimits();
        limits.setMaxTokens(defaultMaxTokens);
        return limits;
    }

    public int getMaxThinkSteps() { return maxThinkSteps; }
    public void setMaxThinkSteps(int v) { this.maxThinkSteps = Math.max(1, v); }

    public int getMaxVerifyIterations() { return maxVerifyIterations; }
    public void setMaxVerifyIterations(int v) { this.maxVerifyIterations = Math.max(1, v); }

    public int getMaxContextSplitDepth() { return maxContextSplitDepth; }
    public void setMaxContextSplitDepth(int v) { this.maxContextSplitDepth = Math.max(1, v); }

    public int getMaxTokens() { return maxTokens; }
    public void setMaxTokens(int v) { this.maxTokens = Math.max(1, v); }

    public int getMaxSummaryChunkChars() { return maxSummaryChunkChars; }
    public void setMaxSummaryChunkChars(int v) { this.maxSummaryChunkChars = Math.max(1, v); }

    public int getMaxSummarizerSliceChars() { return maxSummarizerSliceChars; }
    public void setMaxSummarizerSliceChars(int v) { this.maxSummarizerSliceChars = Math.max(1, v); }

    public int getMaxAccumulatedThoughtChars() { return maxAccumulatedThoughtChars; }
    public void setMaxAccumulatedThoughtChars(int v) { this.maxAccumulatedThoughtChars = Math.max(1, v); }

    public int getMaxInspectChunkLines() { return maxInspectChunkLines; }
    public void setMaxInspectChunkLines(int v) { this.maxInspectChunkLines = Math.max(1, v); }

    public int getMaxExecuteReadOnlyPaddingLines() { return maxExecuteReadOnlyPaddingLines; }
    public void setMaxExecuteReadOnlyPaddingLines(int v) { this.maxExecuteReadOnlyPaddingLines = Math.max(0, v); }

    public int getMaxVerifyChunkChars() { return maxVerifyChunkChars; }
    public void setMaxVerifyChunkChars(int v) { this.maxVerifyChunkChars = Math.max(1, v); }

    public int getMaxReasoningChunks() { return maxReasoningChunks; }
    public void setMaxReasoningChunks(int v) { this.maxReasoningChunks = Math.max(0, v); }

    public int getMaxLandmarksPerChunk() { return maxLandmarksPerChunk; }
    public void setMaxLandmarksPerChunk(int v) { this.maxLandmarksPerChunk = Math.max(6, v); }

    public int getMaxSectionAnchorChunkChars() { return maxSectionAnchorChunkChars; }
    public void setMaxSectionAnchorChunkChars(int v) { this.maxSectionAnchorChunkChars = Math.max(600, v); }

    public int getMaxReferenceContextChars() { return maxReferenceContextChars; }
    public void setMaxReferenceContextChars(int v) { this.maxReferenceContextChars = Math.max(800, v); }

    public int getMaxDepSnippetLines() { return maxDepSnippetLines; }
    public void setMaxDepSnippetLines(int v) { this.maxDepSnippetLines = Math.max(5, v); }

    public int getMaxFeedbackContextChars() { return maxFeedbackContextChars; }
    public void setMaxFeedbackContextChars(int v) { this.maxFeedbackContextChars = Math.max(600, v); }

    public void save(Path file) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        String content = String.join("\n",
                "maxThinkSteps=" + maxThinkSteps,
                "maxVerifyIterations=" + maxVerifyIterations,
                "maxContextSplitDepth=" + maxContextSplitDepth,
                "maxTokens=" + maxTokens,
                "maxSummaryChunkChars=" + maxSummaryChunkChars,
                "maxSummarizerSliceChars=" + maxSummarizerSliceChars,
                "maxAccumulatedThoughtChars=" + maxAccumulatedThoughtChars,
                "maxInspectChunkLines=" + maxInspectChunkLines,
                "maxExecuteReadOnlyPaddingLines=" + maxExecuteReadOnlyPaddingLines,
                "maxVerifyChunkChars=" + maxVerifyChunkChars,
                "maxReasoningChunks=" + maxReasoningChunks,
                "maxLandmarksPerChunk=" + maxLandmarksPerChunk, 
                "maxSectionAnchorChunkChars=" + maxSectionAnchorChunkChars,
                "maxReferenceContextChars=" + maxReferenceContextChars,
                "maxDepSnippetLines=" + maxDepSnippetLines,
                "maxFeedbackContextChars=" + maxFeedbackContextChars
        ) + "\n";
        Files.writeString(file, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    public static Optional<WorkflowLimits> load(Path file) throws IOException {
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        WorkflowLimits limits = new WorkflowLimits();
        for (String line : Files.readAllLines(file)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || !trimmed.contains("=")) continue;
            String[] parts = trimmed.split("=", 2);
            String key = parts[0].trim();
            try {
                int val = Integer.parseInt(parts[1].trim());
                switch (key) {
                    case "maxThinkSteps" -> limits.setMaxThinkSteps(val);
                    case "maxVerifyIterations" -> limits.setMaxVerifyIterations(val);
                    case "maxContextSplitDepth" -> limits.setMaxContextSplitDepth(val);
                    case "maxTokens" -> limits.setMaxTokens(val);
                    case "maxSummaryChunkChars", "summaryChunkChars" -> limits.setMaxSummaryChunkChars(val);
                    case "maxSummarizerSliceChars", "summarizerSliceChars" -> limits.setMaxSummarizerSliceChars(val);
                    case "maxAccumulatedThoughtChars" -> limits.setMaxAccumulatedThoughtChars(val);
                    case "maxInspectChunkLines", "inspectLineChunkSize" -> limits.setMaxInspectChunkLines(val);
                    case "maxExecuteReadOnlyPaddingLines", "executeReadOnlyPaddingLines" -> limits.setMaxExecuteReadOnlyPaddingLines(val);
                    case "maxVerifyChunkChars", "verifyChunkChars" -> limits.setMaxVerifyChunkChars(val);
                    case "maxReasoningChunks" -> limits.setMaxReasoningChunks(val);
                    case "maxLandmarksPerChunk"       -> limits.setMaxLandmarksPerChunk(val);
                    case "maxSectionAnchorChunkChars" -> limits.setMaxSectionAnchorChunkChars(val);
                    case "maxReferenceContextChars"   -> limits.setMaxReferenceContextChars(val);
                    case "maxDepSnippetLines"         -> limits.setMaxDepSnippetLines(val);
                    case "maxFeedbackContextChars"    -> limits.setMaxFeedbackContextChars(val);
                    default -> { }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return Optional.of(limits);
    }

    public String formatSummary() {
        return String.format(
                "  - Max Think/Step Retries:                    %d%n" +
                "  - Max Execute/Verify Loops:                  %d%n" +
                "  - Max Context Split Depth:                   %d%n" +
                "  - LLM Max Tokens per Request:                %d%n" +
                "  - Max Summary Chunk Size (chars):            %d%n" +
                "  - Max Summarizer Code Slice (chars):         %d%n" +
                "  - Max Accumulated Thoughts (chars):          %d%n" +
                "  - Max Execute Code Slice (lines):            %d%n" +
                "  - Max Execute Padding (lines):               %d%n" +
                "  - Max Verify Diff Chunk (chars):             %d%n" +
                "  - Max Reasoning Chunks (0=off):              %d%n" + 
                "  - Max Landmarks Per Chunk (lines):           %d%n" +
                "  - Max Section Anchor Chunk Chars (chars):    %d%n" +
                "  - Max Reference Context Chars (chars):       %d%n" +
                "  - Max Dep Snippet Lines (lines):             %d%n" +
                "  - Max Feedback Context Chars (chars):        %d",
                maxThinkSteps, maxVerifyIterations, maxContextSplitDepth, maxTokens,
                maxSummaryChunkChars, maxSummarizerSliceChars, maxAccumulatedThoughtChars,
                maxInspectChunkLines, maxExecuteReadOnlyPaddingLines,
                maxVerifyChunkChars, maxReasoningChunks, maxLandmarksPerChunk, maxSectionAnchorChunkChars,
                maxReferenceContextChars, maxDepSnippetLines, maxFeedbackContextChars);
    }
}