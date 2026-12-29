import java.awt.AWTException;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

public class InteractionController {

    /**
     * Seconds to wait between repeating attention alerts while waiting for user input.
     * Set to 0 or negative to disable repeating (play once per prompt).
     */
    public static final int PING_REPEAT_INTERVAL_SECONDS = 15;

    private static final String APP_NOTIFICATION_TITLE = "C# Coding Harness";
    private static final Object AUDIO_LOCK = new Object();
    private static final Object TRAY_LOCK = new Object();
    private static final AtomicLong PING_GENERATION = new AtomicLong(0);
    private static final AtomicReference<Thread> ACTIVE_PING_THREAD = new AtomicReference<>();
    private static final AtomicReference<SourceDataLine> ACTIVE_LINE = new AtomicReference<>();
    private static TrayIcon activeTrayIcon = null;

    static {
        // Ensure no stale icon lingers in the Windows system tray when the JVM exits
        Runtime.getRuntime().addShutdownHook(new Thread(InteractionController::removeTrayIcon, "harness-tray-cleanup"));
    }

    public record AmbiguityOptionItem(
            String question,
            String targetPhrase,
            String targetSection,
            List<String> options) {}

    public enum InitialDecisionType {
        YES,
        RETRY,
        GUIDANCE,
        RESOLVE_AMBIGUITIES
    }

    public record InitialDecision(
            InitialDecisionType type,
            String guidanceText,
            Map<Integer, Integer> selectedAmbiguityOptions) {
        public InitialDecision(InitialDecisionType type, String guidanceText) {
            this(type, guidanceText, Collections.emptyMap());
        }
    }

    public enum StageGateType {
        YES,
        RETRY,
        GUIDANCE
    }

    public record StageGateDecision(StageGateType type, String guidanceText) {}

    public enum PlanGateType {
        YES,
        RETRY,
        PREVIOUS,
        GUIDANCE
    }

    public record PlanGateDecision(PlanGateType type, String guidanceText) {}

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

    public enum BacktrackDecisionType {
        YES_REVERT,
        NO_KEEP_AND_CONTINUE,
        REVERT_WITH_GUIDANCE
    }

    public record BacktrackDecision(BacktrackDecisionType type, String guidance) {}

    public enum CascadeDecisionType {
        PROCEED,
        CHANGE_GUIDANCE,
        CANCEL
    }

    public record CascadeDecision(CascadeDecisionType type, String revisedGuidance) {}

    public enum PlanRevisionDecisionType {
        YES,
        RETRY,
        CANCEL,
        REVISE_GUIDANCE
    }

    public record PlanRevisionDecision(PlanRevisionDecisionType type, String guidance) {}

    private final Scanner scanner;

    public InteractionController(Scanner scanner) {
        this.scanner = scanner;
    }

    // =========================================================================
    // ATTENTION ALERTS (CHIME + WINDOWS DESKTOP NOTIFICATION + REPEAT LOOP)
    // =========================================================================

    public static void ping() {
        ping("Action required — waiting for your input.", TrayIcon.MessageType.INFO);
    }

    public static void ping(String message) {
        ping(message, TrayIcon.MessageType.INFO);
    }

    public static void ping(String message, TrayIcon.MessageType messageType) {
        stopPing();
        long gen = PING_GENERATION.incrementAndGet();
        String notice = (message == null || message.isBlank()) ? "Action required." : message;
        TrayIcon.MessageType level = (messageType == null) ? TrayIcon.MessageType.INFO : messageType;

        Thread repeatThread = new Thread(() -> {
            while (PING_GENERATION.get() == gen) {
                emitTerminalAlert(notice);
                showOrUpdateDesktopNotification(APP_NOTIFICATION_TITLE, notice, level);
                playAttentionChime(gen);

                if (PING_REPEAT_INTERVAL_SECONDS <= 0 || PING_GENERATION.get() != gen) {
                    break;
                }
                try {
                    Thread.sleep(PING_REPEAT_INTERVAL_SECONDS * 1000L);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }, "harness-ping-loop");
        repeatThread.setDaemon(true);
        ACTIVE_PING_THREAD.set(repeatThread);
        repeatThread.start();
    }

    public static void pingOnce(String message) {
        pingOnce(message, TrayIcon.MessageType.INFO);
    }

    public static void pingOnce(String message, TrayIcon.MessageType messageType) {
        stopPing();
        long gen = PING_GENERATION.incrementAndGet();
        String notice = (message == null || message.isBlank()) ? "Workflow notification." : message;
        TrayIcon.MessageType level = (messageType == null) ? TrayIcon.MessageType.INFO : messageType;

        emitTerminalAlert(notice);
        showOrUpdateDesktopNotification(APP_NOTIFICATION_TITLE, notice, level);
        playAttentionChime(gen);

        Thread cleanup = new Thread(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
            }
            if (PING_GENERATION.get() == gen) {
                removeTrayIcon();
            }
        }, "harness-toast-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    public static void stopPing() {
        PING_GENERATION.incrementAndGet();

        Thread running = ACTIVE_PING_THREAD.getAndSet(null);
        if (running != null && running != Thread.currentThread()) {
            running.interrupt();
        }

        SourceDataLine line = ACTIVE_LINE.getAndSet(null);
        if (line != null) {
            try {
                line.stop();
                line.flush();
                line.close();
            } catch (Throwable ignored) {
            }
        }

        removeTrayIcon();
    }

    private static void emitTerminalAlert(String notice) {
        System.out.print("\007\u001B]9;" + Utils.collapseWhitespace(notice) + "\007");
        System.out.flush();
    }

    private static void showOrUpdateDesktopNotification(String title, String message, TrayIcon.MessageType type) {
        synchronized (TRAY_LOCK) {
            try {
                if (!SystemTray.isSupported()) {
                    return;
                }
                if (activeTrayIcon == null) {
                    BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
                    Graphics2D g = img.createGraphics();
                    g.setColor(type == TrayIcon.MessageType.WARNING
                            ? new Color(0xE67E22)
                            : new Color(0x2E86DE));
                    g.fillOval(1, 1, 14, 14);
                    g.dispose();

                    PopupMenu popup = new PopupMenu();
                    MenuItem dismissItem = new MenuItem("Dismiss Alert");
                    dismissItem.addActionListener(e -> stopPing());
                    popup.add(dismissItem);

                    TrayIcon icon = new TrayIcon(img, title + " (click to stop alert)", popup);
                    icon.setImageAutoSize(true);

                    icon.addActionListener(e -> stopPing());
                    icon.addMouseListener(new MouseAdapter() {
                        @Override
                        public void mouseClicked(MouseEvent e) {
                            if (e.getButton() == MouseEvent.BUTTON1) {
                                stopPing();
                            }
                        }
                    });

                    SystemTray.getSystemTray().add(icon);
                    activeTrayIcon = icon;
                }
                activeTrayIcon.displayMessage(title, message, type);
            } catch (AWTException | SecurityException | UnsupportedOperationException ignored) {
            } catch (Throwable ignored) {
            }
        }
    }

    private static void removeTrayIcon() {
        synchronized (TRAY_LOCK) {
            if (activeTrayIcon == null) {
                return;
            }
            try {
                if (SystemTray.isSupported()) {
                    SystemTray.getSystemTray().remove(activeTrayIcon);
                }
            } catch (Throwable ignored) {
            } finally {
                activeTrayIcon = null;
            }
        }
    }

    private static void playAttentionChime(long gen) {
        synchronized (AUDIO_LOCK) {
            if (PING_GENERATION.get() != gen) {
                return;
            }
            final float sampleRate = 44100f;
            AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
            try (SourceDataLine line = AudioSystem.getSourceDataLine(format)) {
                ACTIVE_LINE.set(line);
                try {
                    line.open(format);
                    line.start();

                    if (PING_GENERATION.get() == gen) writeTone(line, sampleRate, 880.0, 110, 0.85);
                    if (PING_GENERATION.get() == gen) writeSilence(line, sampleRate, 35);
                    if (PING_GENERATION.get() == gen) writeTone(line, sampleRate, 1174.66, 110, 0.85);
                    if (PING_GENERATION.get() == gen) writeSilence(line, sampleRate, 35);
                    if (PING_GENERATION.get() == gen) writeTone(line, sampleRate, 1318.51, 200, 0.90);

                    if (PING_GENERATION.get() == gen) {
                        line.drain();
                    }
                    line.stop();
                } finally {
                    ACTIVE_LINE.compareAndSet(line, null);
                }
            } catch (Throwable ignored) {
                if (PING_GENERATION.get() == gen) {
                    try {
                        Toolkit.getDefaultToolkit().beep();
                    } catch (Throwable ignoredAgain) {
                    }
                }
            }
        }
    }

    private static void writeTone(SourceDataLine line, float sampleRate,
                                  double freqHz, int durationMs, double volume) {
        int totalSamples = (int) ((durationMs / 1000.0) * sampleRate);
        int fadeSamples = Math.min(totalSamples / 4, (int) (0.010 * sampleRate));
        byte[] buf = new byte[totalSamples * 2];
        for (int i = 0; i < totalSamples; i++) {
            double env = 1.0;
            if (i < fadeSamples) {
                env = (double) i / fadeSamples;
            } else if (i > totalSamples - fadeSamples) {
                env = (double) (totalSamples - i) / fadeSamples;
            }
            double angle = 2.0 * Math.PI * i * freqHz / sampleRate;
            short sample = (short) (Math.sin(angle) * Short.MAX_VALUE * volume * env);
            buf[2 * i] = (byte) (sample & 0xFF);
            buf[2 * i + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        line.write(buf, 0, buf.length);
    }

    private static void writeSilence(SourceDataLine line, float sampleRate, int durationMs) {
        int totalSamples = (int) ((durationMs / 1000.0) * sampleRate);
        line.write(new byte[totalSamples * 2], 0, totalSamples * 2);
    }

    private String readLine() {
        try {
            if (!scanner.hasNextLine()) {
                return "";
            }
            return scanner.nextLine().trim();
        } finally {
            stopPing();
        }
    }

    // =========================================================================
    // INTERACTIVE GATES
    // =========================================================================

    public static void printDelimiter() {
        System.out.print("\n----------------\n\n");
    }

    public void notifyWorkflowEnded(String message) {
        if (message != null && !message.isBlank()) {
            System.out.println("\n" + message);
        }
        pingOnce(message == null || message.isBlank() ? "Workflow ended." : message);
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
                "2. Max Automatic Per-Step Execute -> Verify Iterations",
                "How many times each step in Stage 4 automatically retries semantic verification failures before asking you (continue with optional feedback, revert, or keep).",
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
                "Maximum C# source lines opened in a single Stage 4 task execution call before falling back to deterministic narrowing, chunked search, or a structural outline.",
                defaults.getMaxInspectChunkLines(), 1));

        limits.setMaxExecuteReadOnlyPaddingLines(askLimit(
                "9. Max Execute Read-Only Context Padding (lines)",
                "Maximum surrounding read-only lines shown before and after the target slice during Stage 4 (Execute & Verify) for indentation/context matching. Automatically reduced on context overflow.",
                defaults.getMaxExecuteReadOnlyPaddingLines(), 0));

        limits.setMaxVerifyChunkChars(askLimit(
                "10. Max Verify Diff Chunk Size (characters)",
                "Maximum characters of diffs verified in a single Stage 4 verification or feedback call. Larger diffs are split on hunk boundaries.",
                defaults.getMaxVerifyChunkChars(), 1));

        limits.setMaxReasoningChunks(askLimit(
                "11. Max Reasoning Chunks Before Fallback (0 = unlimited)",
                "Maximum reasoning chunks allowed with 0 output chunks before aborting a stuck <think> loop and retrying once with enable_thinking=false. Set to 0 to disable.",
                defaults.getMaxReasoningChunks(), 0));

        limits.setMaxLandmarksPerChunk(askLimit(
                "12. Max Landmarks Per Chunk (oversized symbol anchors/outlines)",
                "Maximum structural/section landmarks included per Stage 3 anchor-search chunk or Stage 4 oversized-target outline before splitting.",
                defaults.getMaxLandmarksPerChunk(), 6));

        limits.setMaxSectionAnchorChunkChars(askLimit(
                "13. Max Section Anchor Chunk Size (characters)",
                "Maximum characters of section anchor landmarks sent in a single Stage 3 anchor-search or planning prompt.",
                defaults.getMaxSectionAnchorChunkChars(), 600));

        limits.setMaxReferenceContextChars(askLimit(
                "14. Max Reference Context Size (characters)",
                "Maximum characters of read-only reference context (earlier step signatures, DEPS snippets, and manifest items) attached per Stage 4 execution call.",
                defaults.getMaxReferenceContextChars(), 800));

        limits.setMaxDepSnippetLines(askLimit(
                "15. Max Lines Per Inline DEPS Snippet",
                "Maximum source lines shown inline for each referenced symbol in DEPS during Stage 4 before falling back to a summary and head slice.",
                defaults.getMaxDepSnippetLines(), 5));

        limits.setMaxFeedbackContextChars(askLimit(
                "16. Max Feedback / Migration Diff Context Size (characters)",
                "Maximum characters of rolled-back faulty diffs or canceled-step migration diffs passed into Stage 4 fix/replacement steps.",
                defaults.getMaxFeedbackContextChars(), 600));

        return limits;
    }

    private int askLimit(String title, String description, int defaultVal, int minVal) {
        System.out.printf("%n[%s]%n  %s%n", title, description);
        ping("Configure limit: " + title);
        System.out.printf("  Value (default %d): ", defaultVal);
        String input = readLine();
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
            ping("Revert confirmation required: " + reason, TrayIcon.MessageType.WARNING);
            System.out.printf("%n[Revert Confirmation Required]%nReason: %s%n", reason);
            System.out.print("Revert all modified files to pre-Execute state? (y = revert changes, n = keep current changes):\n> ");
            if (!scanner.hasNextLine()) {
                stopPing();
                return false;
            }
            String input = readLine();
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
        return awaitInitialStageGate(
                iteration, latestUnderstanding, ambiguities, Collections.emptyList(), proposedUnderstanding);
    }

    public InitialDecision awaitInitialStageGate(
            int iteration,
            String latestUnderstanding,
            String ambiguities,
            List<AmbiguityOptionItem> ambiguityItems,
            String proposedUnderstanding) {

        List<AmbiguityOptionItem> items = (ambiguityItems == null) ? Collections.emptyList() : ambiguityItems;
        boolean hasSelectable = !items.isEmpty();

        while (true) {
            ping("Stage 1 (Initial Understanding) ready for review.");
            System.out.printf("%n[Stage 1: Initial Understanding (Iteration %d)]%n", iteration);
            System.out.println("  Previous Understanding: " + latestUnderstanding);

            if (hasSelectable) {
                System.out.println("\n  Detected Ambiguities (0-LLM quick resolution available):");
                for (int i = 0; i < items.size(); i++) {
                    AmbiguityOptionItem item = items.get(i);
                    System.out.printf("    [A%d] %s%n", i + 1, item.question());
                    if (item.targetPhrase() != null && !item.targetPhrase().isBlank()) {
                        System.out.printf("         Replaces: \"%s\"%n", item.targetPhrase());
                    }
                    for (int optIdx = 0; optIdx < item.options().size(); optIdx++) {
                        System.out.printf("         %d) %s%n", optIdx + 1, item.options().get(optIdx));
                    }
                }
            } else if (ambiguities != null && !ambiguities.isBlank() && !ambiguities.equalsIgnoreCase("NONE")) {
                System.out.println("  Detected Ambiguities: " + ambiguities);
            }

            printDelimiter();
            System.out.println("  Proposed Understanding ('y'): " + proposedUnderstanding);

            if (hasSelectable && items.size() == 1) {
                int optCount = items.get(0).options().size();
                System.out.printf("Action (y = proceed to Prepare, r = retry with same context, 1-%d = select ambiguity option, or type guidance text):%n> ",
                        optCount);
            } else if (hasSelectable) {
                System.out.print("Action (y = proceed to Prepare, r = retry with same context, a = pick ambiguity options 1-N, or type guidance text):\n> ");
            } else {
                System.out.print("Action (y = proceed to Prepare, r = retry with same context, or type guidance text):\n> ");
            }

            String input = readLine();
            if (input.isEmpty()) {
                System.out.println("Please enter 'y', 'r'" + (hasSelectable ? ", an ambiguity option" : "") + ", or guidance text.");
                continue;
            }
            if (input.equalsIgnoreCase("y")) {
                return new InitialDecision(InitialDecisionType.YES, "");
            }
            if (input.equalsIgnoreCase("r")) {
                return new InitialDecision(InitialDecisionType.RETRY, "");
            }

            if (hasSelectable && items.size() == 1 && input.matches("\\d+")) {
                try {
                    int choice = Integer.parseInt(input);
                    int optCount = items.get(0).options().size();
                    if (choice >= 1 && choice <= optCount) {
                        Map<Integer, Integer> selected = new LinkedHashMap<>();
                        selected.put(0, choice - 1);
                        return new InitialDecision(InitialDecisionType.RESOLVE_AMBIGUITIES, "", selected);
                    }
                    System.out.printf("Please enter an option between 1 and %d (or 'y', 'r', or guidance text).%n", optCount);
                    continue;
                } catch (NumberFormatException ignored) {
                }
            }

            if (hasSelectable && input.equalsIgnoreCase("a")) {
                Map<Integer, Integer> selected = new LinkedHashMap<>();
                for (int i = 0; i < items.size(); i++) {
                    AmbiguityOptionItem item = items.get(i);
                    int optCount = item.options().size();
                    System.out.printf("%n  [A%d/%d] %s%n", i + 1, items.size(), item.question());
                    for (int optIdx = 0; optIdx < optCount; optIdx++) {
                        System.out.printf("    %d) %s%n", optIdx + 1, item.options().get(optIdx));
                    }
                    while (true) {
                        System.out.printf("  Choose option (1-%d, or press Enter to skip): ", optCount);
                        String pick = readLine();
                        if (pick.isEmpty()) {
                            break;
                        }
                        try {
                            int choice = Integer.parseInt(pick);
                            if (choice >= 1 && choice <= optCount) {
                                selected.put(i, choice - 1);
                                break;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                        System.out.printf("  Invalid choice. Enter 1-%d or press Enter to skip.%n", optCount);
                    }
                }
                if (!selected.isEmpty()) {
                    return new InitialDecision(InitialDecisionType.RESOLVE_AMBIGUITIES, "", selected);
                }
                System.out.println("  No ambiguity options selected. Returning to Stage 1 gate.");
                continue;
            }

            return new InitialDecision(InitialDecisionType.GUIDANCE, input);
        }
    }

    public StageGateDecision awaitStageGate(String stageName, String nextStageName) {
        while (true) {
            ping(stageName + " complete — ready to review before " + nextStageName + ".");
            System.out.printf("%n[%s Gate] Action (y = proceed to %s, r = retry with same context, or type guidance):%n> ",
                    stageName, nextStageName);
            String input = readLine();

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

    public PlanGateDecision awaitPlanStageGate(boolean allowPrevious) {
        while (true) {
            ping("Stage 3 (Plan) ready for approval.");
            if (allowPrevious) {
                System.out.print("\n[Plan Gate] Action (y = proceed to Execute & Verify, r = retry with same context, p = show previous plan before guidance, or type guidance):\n> ");
            } else {
                System.out.print("\n[Plan Gate] Action (y = proceed to Execute & Verify, r = retry with same context, or type guidance):\n> ");
            }
            String input = readLine();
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
            ping("Stage 4 verification passed — ready to finalize.");
            System.out.print("\n[Stage 4: Verify Gate] Action (y = finalize changes and update summaries, n = revert all changes and exit, or type feedback to revise):\n> ");
            String input = readLine();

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
        return awaitVerifyLimitGate("", attemptsDone);
    }

    public VerifyLimitDecision awaitVerifyLimitGate(String contextTitle, int attemptsDone) {
        while (true) {
            String label = (contextTitle == null || contextTitle.isBlank())
                    ? ""
                    : (" — " + contextTitle);
            ping("Verification limit reached" + label + ".", TrayIcon.MessageType.WARNING);
            System.out.printf("%n[Verification Limit Reached%s: %d attempt(s) completed]%n", label, attemptsDone);
            System.out.println("Choose an option:");
            System.out.println("  c = continue with extra verification iterations (and optional feedback)");
            System.out.println("  r = revert all file changes (each file in one action) and exit");
            System.out.println("  k = keep current changes as-is and exit");
            System.out.print("> ");

            String input = readLine().toLowerCase(Locale.ROOT);
            if (input.equals("r")) {
                return new VerifyLimitDecision(VerifyLimitType.REVERT, 0, "");
            }
            if (input.equals("k")) {
                return new VerifyLimitDecision(VerifyLimitType.KEEP_AND_EXIT, 0, "");
            }
            if (input.equals("c")) {
                int extra = askPositiveInt("How many extra verification iterations for this step/stage only? (e.g., 2): ");
                System.out.println("Optional feedback/guidance on the current generated changes (press Enter to skip):");
                System.out.print("> ");
                String feedback = readLine();
                return new VerifyLimitDecision(VerifyLimitType.CONTINUE, extra, feedback);
            }
            System.out.println("Please enter 'c', 'r', or 'k'.");
        }
    }

    public BacktrackDecision awaitBacktrackApprovalGate(
            int currentStepNumber,
            Set<Integer> targetEarlierSteps,
            Set<Integer> dependentSteps,
            String reason) {
        while (true) {
            printDelimiter();
            ping("Approval needed: Step " + currentStepNumber + " requested backtracking to step(s) " + targetEarlierSteps + ".",
                    TrayIcon.MessageType.WARNING);
            System.out.printf("[WARNING: Backtrack to Earlier Step Requested (during Step %d)]%n", currentStepNumber);
            System.out.println("  Earlier step(s) requested to revert: " + targetEarlierSteps);
            if (dependentSteps != null && !dependentSteps.isEmpty()) {
                System.out.println("  Additional dependent step(s) that would also revert: " + dependentSteps);
            }
            System.out.println("  Reason:\n  " + (reason == null || reason.isBlank() ? "(No reason provided)" : reason.trim()));
            System.out.println("\nChoose an option:");
            System.out.println("  y = yes, continue with revert and re-execute from the earlier step");
            System.out.println("  n = no, do not revert (earlier step is correct) and continue");
            System.out.println("  c = revert and retry (with optional guidance)");
            System.out.print("> ");

            String input = readLine().toLowerCase(Locale.ROOT);
            if (input.equals("y") || input.equals("yes")) {
                return new BacktrackDecision(BacktrackDecisionType.YES_REVERT, "");
            }
            if (input.equals("n") || input.equals("no")) {
                return new BacktrackDecision(BacktrackDecisionType.NO_KEEP_AND_CONTINUE, "");
            }
            if (input.equals("c")) {
                System.out.println("Optional guidance for retrying the reverted step(s) (press Enter to skip):");
                System.out.print("> ");
                String guidance = readLine();
                return new BacktrackDecision(BacktrackDecisionType.REVERT_WITH_GUIDANCE, guidance);
            }
            System.out.println("Please enter 'y', 'n', or 'c'.");
        }
    }

    public CascadeDecision awaitCascadeConfirmationGate(
            Set<Integer> mentionedSteps,
            Set<Integer> cascadedSteps,
            String cascadeReason) {
        return awaitCascadeConfirmationGate(
                mentionedSteps,
                Collections.emptySet(),
                Collections.emptySet(),
                cascadedSteps,
                Collections.emptySet(),
                0,
                cascadeReason);
    }

    public CascadeDecision awaitCascadeConfirmationGate(
            Set<Integer> mentionedSteps,
            Set<Integer> keepUntouchedSteps,
            Set<Integer> inPlaceRefineSteps,
            Set<Integer> revertAndReapplySteps,
            Set<Integer> cancelSteps,
            int extraTasksCount,
            String cascadeReason) {
        while (true) {
            printDelimiter();
            ping("Confirmation needed: your feedback requires reverting affected step(s).", TrayIcon.MessageType.WARNING);
            System.out.println("[WARNING: Selective Impact Evaluation — Rollback Required]");
            System.out.println("  Directly referenced step(s):          "
                    + (mentionedSteps == null || mentionedSteps.isEmpty() ? "(None)" : mentionedSteps));
            System.out.println("  Keep untouched on disk:               "
                    + (keepUntouchedSteps == null || keepUntouchedSteps.isEmpty() ? "(None)" : keepUntouchedSteps));
            System.out.println("  Refine / extend in-place (NO revert): "
                    + (inPlaceRefineSteps == null || inPlaceRefineSteps.isEmpty() ? "(None)" : inPlaceRefineSteps));
            System.out.println("  Revert & re-apply:                    "
                    + (revertAndReapplySteps == null || revertAndReapplySteps.isEmpty() ? "(None)" : revertAndReapplySteps));
            if (cancelSteps != null && !cancelSteps.isEmpty()) {
                System.out.println("  Cancel & drop:                        " + cancelSteps);
            }
            if (extraTasksCount > 0) {
                System.out.println("  New additive extra task(s):           " + extraTasksCount);
            }
            System.out.println("  Why rollback is needed:\n  "
                    + (cascadeReason == null || cascadeReason.isBlank()
                        ? "(Existing diff lines must be removed/rewritten or physically overlap a reverted hunk)"
                        : cascadeReason.trim()));
            System.out.println("\nChoose an option:");
            System.out.println("  y = proceed with selective rollback & chronological update");
            System.out.println("  g = add follow-up / revise guidance (layers onto earlier feedback; overrides only conflicts)");
            System.out.println("  n = cancel feedback and keep current changes untouched");
            System.out.print("> ");

            String input = readLine().toLowerCase(Locale.ROOT);
            if (input.equals("y") || input.equals("yes")) {
                return new CascadeDecision(CascadeDecisionType.PROCEED, "");
            }
            if (input.equals("n") || input.equals("no")) {
                return new CascadeDecision(CascadeDecisionType.CANCEL, "");
            }
            if (input.equals("g")) {
                System.out.println("Enter follow-up or revised guidance (adds to earlier feedback; overrides only conflicts):");
                System.out.print("> ");
                String revised = readLine();
                if (revised.isEmpty()) {
                    System.out.println("Guidance cannot be empty. Choose 'n' to cancel or enter follow-up guidance.");
                    continue;
                }
                return new CascadeDecision(CascadeDecisionType.CHANGE_GUIDANCE, revised);
            }
            System.out.println("Please enter 'y', 'g', or 'n'.");
        }
    }

    public PlanRevisionDecision awaitPlanRevisionApprovalGate(String planDiffDisplay) {
        while (true) {
            printDelimiter();
            ping("Revised Stage 4 plan ready for approval.");
            System.out.println("[Proposed Stage 4 Plan Update (Old Plan vs. New Plan)]");
            System.out.println(planDiffDisplay == null || planDiffDisplay.isBlank()
                    ? "(No differences detected)"
                    : planDiffDisplay);
            System.out.print("\n[Plan Update Gate] Action (y = accept revised plan, r = retry integration, n = cancel & keep current plan, or type follow-up/revised guidance):\n> ");

            String input = readLine();
            if (input.isEmpty()) {
                System.out.println("Please enter 'y', 'r', 'n', or follow-up guidance text.");
                continue;
            }
            if (input.equalsIgnoreCase("y") || input.equalsIgnoreCase("yes")) {
                return new PlanRevisionDecision(PlanRevisionDecisionType.YES, "");
            }
            if (input.equalsIgnoreCase("r") || input.equalsIgnoreCase("retry")) {
                return new PlanRevisionDecision(PlanRevisionDecisionType.RETRY, "");
            }
            if (input.equalsIgnoreCase("n") || input.equalsIgnoreCase("no") || input.equalsIgnoreCase("cancel")) {
                return new PlanRevisionDecision(PlanRevisionDecisionType.CANCEL, "");
            }
            return new PlanRevisionDecision(PlanRevisionDecisionType.REVISE_GUIDANCE, input);
        }
    }

    public int awaitStepRetryIncreaseGate(String stepDescription, int currentLimit) {
        while (true) {
            ping("Local validation retry limit reached: " + stepDescription, TrayIcon.MessageType.WARNING);
            System.out.printf("%n[Local Validation Limit Reached: %s (%d)]%n", stepDescription, currentLimit);
            System.out.print("Enter a positive number of additional retries for this step only, or 'a' to abort:\n> ");
            String input = readLine();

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
            String raw = readLine();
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
            ping("Iteration limit reached: " + limitDescription, TrayIcon.MessageType.WARNING);
            System.out.printf("%n[Iteration Limit Reached: %s (%d)]%n", limitDescription, currentLimit);
            System.out.print("Enter a positive number of additional iterations for this stage only, or 'c' to continue with current output:\n> ");
            String input = readLine();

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
        ping(message);
        System.out.print(message + " (default '" + defaultPath + "'): ");
        String raw = readLine();
        return Paths.get(raw.isEmpty() ? defaultPath : raw).toAbsolutePath().normalize();
    }
}