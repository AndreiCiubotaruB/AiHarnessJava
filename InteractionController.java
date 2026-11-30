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

    public void notifyWorkflowEnded(String message) {
        if (message != null && !message.isBlank()) {
            System.out.println("\n" + message);
        }
        ping();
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

    /**
     * Allows the user to increase an internal iteration limit or proceed with current results.
     * Returns 0 to proceed/stop, or a positive integer for additional iterations.
     */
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

    public int askMaxSteps(int defaultMaxSteps) {
        ping();
        System.out.print("Enter Max Internal Think/Retry Steps & Execute/Verify Iterations (default " + defaultMaxSteps + "): ");
        String input = scanner.nextLine().trim();
        if (input.isEmpty()) {
            return defaultMaxSteps;
        }
        try {
            return Math.max(1, Integer.parseInt(input));
        } catch (NumberFormatException e) {
            System.out.println("Invalid number. Defaulting to " + defaultMaxSteps + ".");
            return defaultMaxSteps;
        }
    }

    public Path askPath(String message, String defaultPath) {
        ping();
        System.out.print(message + " (default '" + defaultPath + "'): ");
        String raw = scanner.nextLine().trim();
        return Paths.get(raw.isEmpty() ? defaultPath : raw).toAbsolutePath().normalize();
    }
}