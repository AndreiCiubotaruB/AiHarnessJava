import java.io.IOException;
import java.nio.file.*;
import java.util.*;

public class WorkflowLimits {

    private int maxThinkSteps = 3;
    private int maxVerifyIterations = 3;
    private int maxPlanInspections = 8;
    private int maxPlanValidationRetries = 3;
    private int maxContextSplitDepth = 4;
    private int maxTokens = 24000;
    private int maxSummaryChunkChars = 10000;
    private int maxSummarizerSliceChars = 12000;
    private int maxAccumulatedThoughtChars = 3500;
    private int maxInspectionNotesChars = 4500;
    private int maxInspectChunkLines = 120;
    private int maxExecuteReadOnlyPaddingLines = 5;
    private int maxVerifyChunkChars = 9000;
    private int maxReasoningChunks = 3500;

    public static WorkflowLimits defaults(int defaultMaxTokens) {
        WorkflowLimits limits = new WorkflowLimits();
        limits.setMaxTokens(defaultMaxTokens);
        return limits;
    }

    public int getMaxThinkSteps() { return maxThinkSteps; }
    public void setMaxThinkSteps(int v) { this.maxThinkSteps = Math.max(1, v); }

    public int getMaxVerifyIterations() { return maxVerifyIterations; }
    public void setMaxVerifyIterations(int v) { this.maxVerifyIterations = Math.max(1, v); }

    public int getMaxPlanInspections() { return maxPlanInspections; }
    public void setMaxPlanInspections(int v) { this.maxPlanInspections = Math.max(1, v); }

    public int getMaxPlanValidationRetries() { return maxPlanValidationRetries; }
    public void setMaxPlanValidationRetries(int v) { this.maxPlanValidationRetries = Math.max(1, v); }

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

    public int getMaxInspectionNotesChars() { return maxInspectionNotesChars; }
    public void setMaxInspectionNotesChars(int v) { this.maxInspectionNotesChars = Math.max(1, v); }

    public int getMaxInspectChunkLines() { return maxInspectChunkLines; }
    public void setMaxInspectChunkLines(int v) { this.maxInspectChunkLines = Math.max(1, v); }

    public int getMaxExecuteReadOnlyPaddingLines() { return maxExecuteReadOnlyPaddingLines; }
    public void setMaxExecuteReadOnlyPaddingLines(int v) { this.maxExecuteReadOnlyPaddingLines = Math.max(0, v); }

    public int getMaxVerifyChunkChars() { return maxVerifyChunkChars; }
    public void setMaxVerifyChunkChars(int v) { this.maxVerifyChunkChars = Math.max(1, v); }

    public int getMaxReasoningChunks() { return maxReasoningChunks; }
    public void setMaxReasoningChunks(int v) { this.maxReasoningChunks = Math.max(0, v); }

    public void save(Path file) throws IOException {
        if (file.getParent() != null) {
            Files.createDirectories(file.getParent());
        }
        String content = String.join("\n",
                "maxThinkSteps=" + maxThinkSteps,
                "maxVerifyIterations=" + maxVerifyIterations,
                "maxPlanInspections=" + maxPlanInspections,
                "maxPlanValidationRetries=" + maxPlanValidationRetries,
                "maxContextSplitDepth=" + maxContextSplitDepth,
                "maxTokens=" + maxTokens,
                "maxSummaryChunkChars=" + maxSummaryChunkChars,
                "maxSummarizerSliceChars=" + maxSummarizerSliceChars,
                "maxAccumulatedThoughtChars=" + maxAccumulatedThoughtChars,
                "maxInspectionNotesChars=" + maxInspectionNotesChars,
                "maxInspectChunkLines=" + maxInspectChunkLines,
                "maxExecuteReadOnlyPaddingLines=" + maxExecuteReadOnlyPaddingLines,
                "maxVerifyChunkChars=" + maxVerifyChunkChars,
                "maxReasoningChunks=" + maxReasoningChunks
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
                    case "maxPlanInspections" -> limits.setMaxPlanInspections(val);
                    case "maxPlanValidationRetries" -> limits.setMaxPlanValidationRetries(val);
                    case "maxContextSplitDepth" -> limits.setMaxContextSplitDepth(val);
                    case "maxTokens" -> limits.setMaxTokens(val);
                    case "maxSummaryChunkChars", "summaryChunkChars" -> limits.setMaxSummaryChunkChars(val);
                    case "maxSummarizerSliceChars", "summarizerSliceChars" -> limits.setMaxSummarizerSliceChars(val);
                    case "maxAccumulatedThoughtChars" -> limits.setMaxAccumulatedThoughtChars(val);
                    case "maxInspectionNotesChars" -> limits.setMaxInspectionNotesChars(val);
                    case "maxInspectChunkLines", "inspectLineChunkSize" -> limits.setMaxInspectChunkLines(val);
                    case "maxExecuteReadOnlyPaddingLines", "executeReadOnlyPaddingLines" -> limits.setMaxExecuteReadOnlyPaddingLines(val);
                    case "maxVerifyChunkChars", "verifyChunkChars" -> limits.setMaxVerifyChunkChars(val);
                    case "maxReasoningChunks" -> limits.setMaxReasoningChunks(val);
                    default -> { }
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return Optional.of(limits);
    }

    public String formatSummary() {
        return String.format(
                "  - Max Think/Step Retries:            %d%n" +
                "  - Max Execute/Verify Loops:          %d%n" +
                "  - Max Plan Inspections:              %d%n" +
                "  - Max Plan Validation Retries:       %d%n" +
                "  - Max Context Split Depth:           %d%n" +
                "  - LLM Max Tokens per Request:        %d%n" +
                "  - Max Summary Chunk Size (chars):    %d%n" +
                "  - Max Summarizer Code Slice (chars): %d%n" +
                "  - Max Accumulated Thoughts (chars):  %d%n" +
                "  - Max Plan Notes Buffer (chars):     %d%n" +
                "  - Max Plan Inspect Chunk (lines):    %d%n" +
                "  - Max Execute Padding (lines):       %d%n" +
                "  - Max Verify Chunk Size (chars):     %d%n" + 
                "  - Max Reasoning Chunks (0=off):      %d",
                maxThinkSteps, maxVerifyIterations, maxPlanInspections,
                maxPlanValidationRetries, maxContextSplitDepth, maxTokens,
                maxSummaryChunkChars, maxSummarizerSliceChars, maxAccumulatedThoughtChars,
                maxInspectionNotesChars, maxInspectChunkLines, maxExecuteReadOnlyPaddingLines,
                maxVerifyChunkChars, maxReasoningChunks);
    }
}