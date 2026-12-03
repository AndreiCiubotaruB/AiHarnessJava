import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;

public class InteractionController {

    public enum InitialDecisionType {
        YES,
        RETRY,
        GUIDANCE
    }

    public record InitialDecision(InitialDecisionType type, String guidanceText) {}

    public enum StageGateType {
        YES,
        RETRY,
        GUIDANCE
    }

    public record StageGateDecision(StageGateType type, String guidanceText) {}

    public enum VerifyFinalType {
        YES,
        NO
    }

    public enum VerifyLimitType {
        REVERT,
        KEEP_AND_EXIT,
        CONTINUE
    }

    public record VerifyLimitDecision(VerifyLimitType type, int extraIterations) {}

    private final Scanner scanner;

    public InteractionController(Scanner scanner) {
        this.scanner = scanner;
    }

    public static void ping() {
        System.out.print("\007");
        System.out.flush();
    }

    public static void printDelimiter() {
        System.out.print("\n-----------------------------\n\n");
    }

    public void notifyWorkflowEnded(String message) {
        if (message != null && !message.isBlank()) {
            System.out.println("\n" + message);
        }
        ping();
    }

    public WorkflowLimits askAllLimits(WorkflowLimits defaults) {
        System.out.println("\n================================================================");
        System.out.println("  Configure Workflow Limits (press Enter to accept any default) ");
        System.out.println("  Note: All chunk sizes are MAXIMUM ceilings. Content smaller   ");
        System.out.println("  than the max is passed whole without unnecessary splitting.   ");
        System.out.println("================================================================");

        WorkflowLimits limits = new WorkflowLimits();

        limits.setMaxThinkSteps(askLimit(
                "1. Max Think / Execute Step Retries",
                "How many internal reasoning turns (ThinkLoop) a stage may take per call, and how many retries Stage 4 (Execute) gets per step before passing the candidate to Verify.",
                defaults.getMaxThinkSteps(), 1));

        limits.setMaxVerifyIterations(askLimit(
                "2. Max Automatic Execute -> Verify -> Revert Iterations",
                "How many times Stage 4+5 automatically revert and retry without asking you. On the final failed attempt, you are prompted BEFORE reverting (revert, keep, or add more cycles).",
                defaults.getMaxVerifyIterations(), 1));

        limits.setMaxPlanInspections(askLimit(
                "3. Max Plan Inspections",
                "How many single-target snippet/outline/summary inspections Stage 3 (Plan) can run before asking if you want to allow more.",
                defaults.getMaxPlanInspections(), 1));

        limits.setMaxPlanValidationRetries(askLimit(
                "4. Max Plan Validation Retries",
                "How many automatic self-correction retries Stage 3 (Plan) performs when line ranges or user guidance checks fail, before asking if you want to allow more.",
                defaults.getMaxPlanValidationRetries(), 1));

        limits.setMaxContextSplitDepth(askLimit(
                "5. Max Context-Overflow Split Depth",
                "How many recursive halving splits any stage may perform automatically if llama-server returns a Context Limit Exceeded error (e.g., depth 4 = up to 16 parts) before asking you to increase.",
                defaults.getMaxContextSplitDepth(), 1));

        limits.setMaxTokens(askLimit(
                "6. LLM Max Tokens per Request",
                "The max_tokens output cap sent to llama-server on each request. Must fit comfortably within your local llama-server context window.",
                defaults.getMaxTokens(), 1));

        limits.setMaxSummaryChunkChars(askLimit(
                "7. Max Summary Chunk Size (characters)",
                "Maximum characters of a .summary file (or class member list) sent per Prepare/Plan call. Splits happen cleanly between classes/members; smaller summaries fit in one call.",
                defaults.getMaxSummaryChunkChars(), 1));

        limits.setMaxSummarizerSliceChars(askLimit(
                "8. Max Summarizer Code Slice (characters)",
                "Maximum characters of a single C# function or class overview sent to the summarizer when regenerating .summary files. Cuts at a clean line boundary if exceeded.",
                defaults.getMaxSummarizerSliceChars(), 1));

        limits.setMaxAccumulatedThoughtChars(askLimit(
                "9. Max Accumulated Internal Thoughts (characters)",
                "Maximum characters of prior ThinkLoop thoughts kept across steps before they are condensed via LLM (never applies to user-written text).",
                defaults.getMaxAccumulatedThoughtChars(), 1));

        limits.setMaxInspectionNotesChars(askLimit(
                "10. Max Plan Inspection Notes Buffer (characters)",
                "Maximum characters of extracted inspection findings held during Stage 3 (Plan) before condensing older notes to keep context small.",
                defaults.getMaxInspectionNotesChars(), 1));

        limits.setMaxInspectChunkLines(askLimit(
                "11. Max Plan Code Inspection Chunk (lines)",
                "Maximum C# source lines opened in a single Plan inspection call. Chunks break BEFORE function boundaries; if a whole class exceeds this, its .summary is passed instead.",
                defaults.getMaxInspectChunkLines(), 1));

        limits.setMaxExecuteReadOnlyPaddingLines(askLimit(
                "12. Max Execute Read-Only Context Padding (lines)",
                "Maximum surrounding read-only lines shown before and after the target slice during Stage 4 (Execute) for indentation/context matching. Automatically reduced on context overflow.",
                defaults.getMaxExecuteReadOnlyPaddingLines(), 0));

        limits.setMaxVerifyChunkChars(askLimit(
                "13. Max Verify Chunk Size (characters)",
                "Maximum characters for a single-pass Verify call or a per-step diff hunk block. Smaller diffs verify in one call; larger diffs switch to per-step + cross-file integration verify.",
                defaults.getMaxVerifyChunkChars(), 1));

        limits.setMaxReasoningChunks(askLimit(
                "14. Max Reasoning Chunks Before Fallback (0 = unlimited)",
                "Maximum reasoning chunks allowed with 0 output chunks before aborting a stuck <think> loop and retrying once with enable_thinking=false. Set to 0 to disable.",
                defaults.getMaxReasoningChunks(), 0));

        return limits;
    }

    private int askLimit(String title, String description, int defaultVal, int minVal) {
        System.out.printf("%n[%s]%n  %s%n", title, description);
        ping();
        System.out.printf("  Value (default %d): ", defaultVal);
        String input = scanner.nextLine().trim();
        if (input.isEmpty()) {
            return defaultVal;
        }
        try {
            return Math.max(minVal, Integer.parseInt(input));
        } catch (NumberFormatException e) {
            System.out.printf("  Invalid number, using default %d.%n", defaultVal);
            return defaultVal;
        }
    }

    public boolean awaitConfirmRevertGate(String reason) {
        while (true) {
            ping();
            System.out.printf("%n[Revert Confirmation Required]%nReason: %s%n", reason);
            System.out.print("Revert all modified files to pre-Execute state? (y = revert changes, n = keep current changes):\n> ");
            if (!scanner.hasNextLine()) {
                return false;
            }
            String input = scanner.nextLine().trim();
            if (input.equalsIgnoreCase("y")) {
                return true;
            }
            if (input.equalsIgnoreCase("n")) {
                return false;
            }
            System.out.println("Please enter 'y' or 'n'.");
        }
    }

    public InitialDecision awaitInitialStageGate(
            int iteration,
            String latestUnderstanding,
            String ambiguities,
            String proposedUnderstanding) {

        while (true) {
            ping();
            System.out.printf("%n[Stage 1: Initial Understanding (Iteration %d)]%n", iteration);
            System.out.println("  Previous Understanding: " + latestUnderstanding);
            if (ambiguities != null && !ambiguities.isBlank() && !ambiguities.equalsIgnoreCase("NONE")) {
                System.out.println("  Detected Ambiguities: " + ambiguities);
            }
            printDelimiter();
            System.out.println("  Proposed Understanding ('y'): " + proposedUnderstanding);
            System.out.print("Action (y = proceed to Prepare, r = retry with same context, or type guidance text):\n> ");

            String input = scanner.nextLine().trim();
            if (input.isEmpty()) {
                System.out.println("Please enter 'y', 'r', or guidance text.");
                continue;
            }
            if (input.equalsIgnoreCase("y")) {
                return new InitialDecision(InitialDecisionType.YES, "");
            }
            if (input.equalsIgnoreCase("r")) {
                return new InitialDecision(InitialDecisionType.RETRY, "");
            }
            return new InitialDecision(InitialDecisionType.GUIDANCE, input);
        }
    }

    public StageGateDecision awaitStageGate(String stageName, String nextStageName) {
        while (true) {
            ping();
            System.out.printf("%n[%s Gate] Action (y = proceed to %s, r = retry with same context, or type guidance):%n> ",
                    stageName, nextStageName);
            String input = scanner.nextLine().trim();

            if (input.isEmpty()) {
                System.out.println("Please enter 'y', 'r', or guidance text.");
                continue;
            }
            if (input.equalsIgnoreCase("y")) {
                return new StageGateDecision(StageGateType.YES, "");
            }
            if (input.equalsIgnoreCase("r")) {
                return new StageGateDecision(StageGateType.RETRY, "");
            }
            return new StageGateDecision(StageGateType.GUIDANCE, input);
        }
    }

    public VerifyFinalType awaitVerifyFinalGate() {
        while (true) {
            ping();
            System.out.print("\n[Stage 5: Verify Gate] Action (y = finalize changes and update summaries, n = revert all changes and exit):\n> ");
            String input = scanner.nextLine().trim();

            if (input.equalsIgnoreCase("y")) {
                return VerifyFinalType.YES;
            }
            if (input.equalsIgnoreCase("n")) {
                return VerifyFinalType.NO;
            }
            System.out.println("Please enter 'y' or 'n'.");
        }
    }

    public VerifyLimitDecision awaitVerifyLimitGate(int completedAttempts) {
        while (true) {
            ping();
            System.out.printf("%n[Stage 5: Verify Iteration Limit Reached (%d attempt(s) failed)]%n", completedAttempts);
            System.out.print("Changes are still on disk (not yet reverted). Action (r = revert all changes and exit, k = keep changes and exit, or enter a number of additional Execute/Verify retries):\n> ");
            String input = scanner.nextLine().trim();

            if (input.equalsIgnoreCase("r")) {
                return new VerifyLimitDecision(VerifyLimitType.REVERT, 0);
            }
            if (input.equalsIgnoreCase("k")) {
                return new VerifyLimitDecision(VerifyLimitType.KEEP_AND_EXIT, 0);
            }
            try {
                int extra = Integer.parseInt(input);
                if (extra > 0) {
                    return new VerifyLimitDecision(VerifyLimitType.CONTINUE, extra);
                }
            } catch (NumberFormatException ignored) {
            }
            System.out.println("Please enter 'r', 'k', or a positive integer.");
        }
    }

    public int awaitLimitIncreaseGate(String limitDescription, int currentLimit) {
        while (true) {
            ping();
            System.out.printf("%n[Iteration Limit Reached: %s (%d)]%n", limitDescription, currentLimit);
            System.out.print("Enter a positive number of additional iterations to allow, or 'c' to continue with current output:\n> ");
            String input = scanner.nextLine().trim();

            if (input.equalsIgnoreCase("c") || input.equals("0")) {
                return 0;
            }
            try {
                int extra = Integer.parseInt(input);
                if (extra > 0) {
                    return extra;
                }
            } catch (NumberFormatException ignored) {
            }
            System.out.println("Please enter 'c' or a positive integer.");
        }
    }

    public Path askPath(String message, String defaultPath) {
        ping();
        System.out.print(message + " (default '" + defaultPath + "'): ");
        String raw = scanner.nextLine().trim();
        return Paths.get(raw.isEmpty() ? defaultPath : raw).toAbsolutePath().normalize();
    }
}