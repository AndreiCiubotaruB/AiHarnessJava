import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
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
        NO,
        FEEDBACK
    }

    public record VerifyFinalDecision(VerifyFinalType type, String feedback) {}

    public enum VerifyLimitType {
        REVERT,
        KEEP_AND_EXIT,
        CONTINUE
    }

    public record VerifyLimitDecision(VerifyLimitType type, int extraIterations, String feedback) {}

    private final Scanner scanner;

    public InteractionController(Scanner scanner) {
        this.scanner = scanner;
    }

    public static void ping() {
        try {
            java.awt.Toolkit.getDefaultToolkit().beep();
        } catch (Throwable ignored) {
        }
        System.out.print("\007");
        System.out.flush();
    }

    public static void printDelimiter() {
        System.out.print("\n----------------\n\n");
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
                "1. Max Think / Validation / Execute Step Retries",
                "How many internal reasoning turns (ThinkLoop) a stage may take per call, how many validation retries Stage 3 (Plan) gets, and how many local validation retries Stage 4 (Execute & Verify) gets per task before asking to allow more.",
                defaults.getMaxThinkSteps(), 1));

        limits.setMaxVerifyIterations(askLimit(
                "2. Max Automatic Execute -> Verify Iterations",
                "How many times Stage 4 automatically retries verification failures before asking you (continue with optional feedback, revert, or keep).",
                defaults.getMaxVerifyIterations(), 1));

        limits.setMaxContextSplitDepth(askLimit(
                "3. Max Context-Overflow Split Depth",
                "How many recursive halving splits any stage may perform automatically if llama-server returns a Context Limit Exceeded error (e.g., depth 4 = up to 16 parts) before asking you to increase.",
                defaults.getMaxContextSplitDepth(), 1));

        limits.setMaxTokens(askLimit(
                "4. LLM Max Tokens per Request",
                "The max_tokens output cap sent to llama-server on each request. Must fit comfortably within your local llama-server context window.",
                defaults.getMaxTokens(), 1));

        limits.setMaxSummaryChunkChars(askLimit(
                "5. Max Summary Chunk Size (characters)",
                "Maximum characters of a .summary file (or class member list) sent per Stage 2 (Prepare) call. Splits happen cleanly between classes/members; smaller summaries fit in one call.",
                defaults.getMaxSummaryChunkChars(), 1));

        limits.setMaxSummarizerSliceChars(askLimit(
                "6. Max Summarizer Code Slice (characters)",
                "Maximum characters of a single C# function or class overview sent to the summarizer when regenerating .summary files. Cuts at a clean line boundary if exceeded.",
                defaults.getMaxSummarizerSliceChars(), 1));

        limits.setMaxAccumulatedThoughtChars(askLimit(
                "7. Max Accumulated Internal Thoughts (characters)",
                "Maximum characters of prior ThinkLoop thoughts kept across steps before they are condensed via LLM (never applies to user-written text).",
                defaults.getMaxAccumulatedThoughtChars(), 1));

        limits.setMaxInspectChunkLines(askLimit(
                "8. Max Execute Code Slice (lines)",
                "Maximum C# source lines opened in a single Stage 4 task execution call before falling back to a structural outline + summary slice.",
                defaults.getMaxInspectChunkLines(), 1));

        limits.setMaxExecuteReadOnlyPaddingLines(askLimit(
                "9. Max Execute Read-Only Context Padding (lines)",
                "Maximum surrounding read-only lines shown before and after the target slice during Stage 4 (Execute & Verify) for indentation/context matching. Automatically reduced on context overflow.",
                defaults.getMaxExecuteReadOnlyPaddingLines(), 0));

        limits.setMaxVerifyChunkChars(askLimit(
                "10. Max Verify Diff Chunk Size (characters)",
                "Maximum characters of diffs verified in a single Stage 4 Phase 2 call. Larger diffs are verified in size-bounded batches before the holistic cross-file check.",
                defaults.getMaxVerifyChunkChars(), 1));

        limits.setMaxReasoningChunks(askLimit(
                "11. Max Reasoning Chunks Before Fallback (0 = unlimited)",
                "Maximum reasoning chunks allowed with 0 output chunks before aborting a stuck <think> loop and retrying once with enable_thinking=false. Set to 0 to disable.",
                defaults.getMaxReasoningChunks(), 0));

        limits.setMaxLandmarksPerChunk(askLimit(
                "12. Max landmarks per chunk (oversized symbol anchors/outlines)", 
                "",
                defaults.getMaxLandmarksPerChunk(), 1));

        limits.setMaxSectionAnchorChunkChars(askLimit(
                "13. Max section anchor chunk chars", 
                "", 
                defaults.getMaxSectionAnchorChunkChars(), 1));

        limits.setMaxReferenceContextChars(askLimit(
                "14. Max reference context chars (Stage 4 DEPS & manifest)", 
                "", 
                defaults.getMaxReferenceContextChars(), 1));

        limits.setMaxDepSnippetLines(askLimit(
                "15. Max lines per inline DEPS snippet", 
                "", 
                defaults.getMaxDepSnippetLines(), 1));

        limits.setMaxFeedbackContextChars(askLimit(
                "16. Max feedback/migration diff context chars",  
                "",
                defaults.getMaxFeedbackContextChars(), 1));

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

    public enum PlanGateType {
        YES,
        RETRY,
        PREVIOUS,
        GUIDANCE
    }

    public record PlanGateDecision(PlanGateType type, String guidanceText) {}

    public PlanGateDecision awaitPlanStageGate(boolean allowPrevious) {
        while (true) {
            if (allowPrevious) {
                System.out.print("\n[Plan Gate] Action (y = proceed to Execute & Verify, r = retry with same context, p = show previous plan before guidance, or type guidance):\n> ");
            } else {
                System.out.print("\n[Plan Gate] Action (y = proceed to Execute & Verify, r = retry with same context, or type guidance):\n> ");
            }
            String input = scanner.nextLine().trim();
            if (input.isEmpty()) {
                continue;
            }
            if (input.equalsIgnoreCase("y") || input.equalsIgnoreCase("yes")) {
                return new PlanGateDecision(PlanGateType.YES, "");
            }
            if (input.equalsIgnoreCase("r") || input.equalsIgnoreCase("retry")) {
                return new PlanGateDecision(PlanGateType.RETRY, "");
            }
            if (allowPrevious && (input.equalsIgnoreCase("p") || input.equalsIgnoreCase("prev") || input.equalsIgnoreCase("previous"))) {
                return new PlanGateDecision(PlanGateType.PREVIOUS, "");
            }
            return new PlanGateDecision(PlanGateType.GUIDANCE, input);
        }
    }

    public VerifyFinalDecision awaitVerifyFinalGate() {
        while (true) {
            ping();
            System.out.print("\n[Stage 4: Verify Gate] Action (y = finalize changes and update summaries, n = revert all changes and exit, or type feedback to revise):\n> ");
            String input = scanner.nextLine().trim();

            if (input.isEmpty()) {
                System.out.println("Please enter 'y', 'n', or feedback text.");
                continue;
            }
            if (input.equalsIgnoreCase("y")) {
                return new VerifyFinalDecision(VerifyFinalType.YES, "");
            }
            if (input.equalsIgnoreCase("n")) {
                return new VerifyFinalDecision(VerifyFinalType.NO, "");
            }
            return new VerifyFinalDecision(VerifyFinalType.FEEDBACK, input);
        }
    }

    public VerifyLimitDecision awaitVerifyLimitGate(int attemptsDone) {
        while (true) {
            ping();
            System.out.printf("%n[Verification Limit Reached: %d attempt(s) completed]%n", attemptsDone);
            System.out.println("Choose an option:");
            System.out.println("  c = continue with extra verification iterations (and optional feedback)");
            System.out.println("  r = revert all file changes (each file in one action) and exit");
            System.out.println("  k = keep current changes as-is and exit");
            System.out.print("> ");

            String input = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
            if (input.equals("r")) {
                return new VerifyLimitDecision(VerifyLimitType.REVERT, 0, "");
            }
            if (input.equals("k")) {
                return new VerifyLimitDecision(VerifyLimitType.KEEP_AND_EXIT, 0, "");
            }
            if (input.equals("c")) {
                int extra = askPositiveInt("How many extra verification iterations for this stage only? (e.g., 2): ");
                System.out.println("Optional feedback/guidance on the current generated changes (press Enter to skip):");
                System.out.print("> ");
                String feedback = scanner.nextLine().trim();
                return new VerifyLimitDecision(VerifyLimitType.CONTINUE, extra, feedback);
            }
            System.out.println("Please enter 'c', 'r', or 'k'.");
        }
    }

    public int awaitStepRetryIncreaseGate(String stepDescription, int currentLimit) {
        while (true) {
            ping();
            System.out.printf("%n[Local Validation Limit Reached: %s (%d)]%n", stepDescription, currentLimit);
            System.out.print("Enter a positive number of additional retries for this step only, or 'a' to abort:\n> ");
            String input = scanner.nextLine().trim();

            if (input.equalsIgnoreCase("a") || input.equals("0")) {
                return 0;
            }
            try {
                int extra = Integer.parseInt(input);
                if (extra > 0) {
                    return extra;
                }
            } catch (NumberFormatException ignored) {
            }
            System.out.println("Please enter 'a' or a positive integer.");
        }
    }

    private int askPositiveInt(String prompt) {
        while (true) {
            System.out.print(prompt);
            String raw = scanner.nextLine().trim();
            try {
                int val = Integer.parseInt(raw);
                if (val > 0) return val;
            } catch (NumberFormatException ignored) {
            }
            System.out.println("Please enter a positive integer.");
        }
    }

    public int awaitLimitIncreaseGate(String limitDescription, int currentLimit) {
        while (true) {
            ping();
            System.out.printf("%n[Iteration Limit Reached: %s (%d)]%n", limitDescription, currentLimit);
            System.out.print("Enter a positive number of additional iterations for this stage only, or 'c' to continue with current output:\n> ");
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