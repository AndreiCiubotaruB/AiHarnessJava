import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Optional;
import java.util.Scanner;

public class MainCli {

    private static final String DEFAULT_SERVER_URL = "http://127.0.0.1:8080";
    private static final String DEFAULT_MODEL_NAME = "local-model";

    public static void main(String[] args) {
        String serverUrl = System.getenv().getOrDefault("LLAMA_SERVER_URL", DEFAULT_SERVER_URL);
        String modelName = System.getenv().getOrDefault("LLAMA_MODEL_NAME", DEFAULT_MODEL_NAME);

        LlamaClient llamaClient = new LlamaClient(serverUrl, modelName);
        SummarizerEngine summarizer = new SummarizerEngine(llamaClient);

        try (Scanner scanner = new Scanner(System.in)) {
            if (args.length > 0) {
                handleCliFlags(args, llamaClient, summarizer, scanner);
            } else {
                runInteractiveMenu(llamaClient, summarizer, scanner);
            }
        } catch (LlamaClient.ContextLimitExceededException e) {
            System.err.println("\n[STOPPED - CONTEXT LIMIT EXCEEDED]: " + e.getMessage());
            InteractionController.ping("Stopped: context limit exceeded.");
        } catch (Exception e) {
            System.err.println("\n[FATAL ERROR]: " + e.getMessage());
            e.printStackTrace();
            InteractionController.pingOnce("Fatal error: " + e.getMessage());
        }
    }

    private static void handleCliFlags(String[] args, LlamaClient llamaClient,
                                       SummarizerEngine summarizer, Scanner scanner) throws IOException {
        String mode = args[0];
        switch (mode) {
            case "--summarize-all" -> {
                if (args.length < 2) {
                    System.err.println("Usage: java MainCli --summarize-all <folder_path>");
                    return;
                }
                Path folder = Paths.get(args[1]).toAbsolutePath().normalize();
                System.out.println("Starting zero-input Summarizer workflow for folder: " + folder);
                summarizer.summarizeFolder(folder);
                System.out.println("All .cs files summarized in: " + folder.resolve("SummarizedCS"));
                InteractionController.pingOnce("All .cs files summarized.");
            }
            case "--summarize-file" -> {
                if (args.length < 2) {
                    System.err.println("Usage: java MainCli --summarize-file <cs_file_path>");
                    return;
                }
                Path csFile = Paths.get(args[1]).toAbsolutePath().normalize();
                if (!Files.exists(csFile) || !csFile.toString().toLowerCase().endsWith(".cs")) {
                    System.err.println("Invalid .cs file: " + csFile);
                    InteractionController.pingOnce("Invalid .cs file.");
                    return;
                }
                System.out.println("Summarizing single file: " + csFile);
                summarizer.summarizeFile(csFile);
                System.out.println("Summary written to: " + csFile.getParent().resolve("SummarizedCS"));
                InteractionController.pingOnce("Finished summarizing " + csFile.getFileName());
            }
            case "--agent" -> {
                Path workspace = (args.length >= 2)
                        ? Paths.get(args[1]).toAbsolutePath().normalize()
                        : Paths.get(".").toAbsolutePath().normalize();
                launchAgentWorkflow(workspace, llamaClient, scanner);
            }
            default -> printHelp();
        }
    }

    private static void runInteractiveMenu(LlamaClient llamaClient,
                                           SummarizerEngine summarizer, Scanner scanner) throws IOException {
        System.out.println("====================================================");
        System.out.println("   15k-Context Local LLM C# Code Harness (Java 21)  ");
        System.out.println("====================================================");
        System.out.println("1. Workflow 1: Summarize all .cs files in a folder (0 further input)");
        System.out.println("2. Workflow 1: Summarize a single .cs file (0 further input)");
        System.out.println("3. Workflow 2: Run 4-Stage Interactive Agentic Workflow");

        InteractionController.ping("Select a workflow (1/2/3).");
        System.out.print("\nSelect workflow (1/2/3): ");

        String choice = scanner.nextLine().trim();
        InteractionController.stopPing();
        switch (choice) {
            case "1" -> {
                InteractionController.ping("Enter target folder path.");
                System.out.print("Enter target folder path: ");
                Path folder = Paths.get(scanner.nextLine().trim()).toAbsolutePath().normalize();
                InteractionController.stopPing();
                InteractionController ic = new InteractionController(scanner);
                WorkflowLimits limits = ic.askAllLimits(WorkflowLimits.defaults(llamaClient.getMaxTokens()));
                llamaClient.setMaxTokens(limits.getMaxTokens());
                summarizer.setMaxCharsForLlmSlice(limits.getMaxSummarizerSliceChars());
                summarizer.summarizeFolder(folder);
                System.out.println("Done! Summaries saved to " + folder.resolve("SummarizedCS"));
                InteractionController.pingOnce("Folder summarization complete.");
            }
            case "2" -> {
                InteractionController.ping("Enter .cs file path.");
                System.out.print("Enter .cs file path: ");
                Path file = Paths.get(scanner.nextLine().trim()).toAbsolutePath().normalize();
                InteractionController.stopPing();
                InteractionController ic = new InteractionController(scanner);
                WorkflowLimits limits = ic.askAllLimits(WorkflowLimits.defaults(llamaClient.getMaxTokens()));
                llamaClient.setMaxTokens(limits.getMaxTokens());
                summarizer.setMaxCharsForLlmSlice(limits.getMaxSummarizerSliceChars());
                summarizer.summarizeFile(file);
                System.out.println("Done! Summary saved to " + file.getParent().resolve("SummarizedCS"));
                InteractionController.pingOnce("File summarization complete.");
            }
            case "3" -> {
                InteractionController.ping("Enter C# workspace folder path.");
                System.out.print("Enter C# workspace folder path (default '.'): ");
                String rawPath = scanner.nextLine().trim();
                InteractionController.stopPing();
                Path workspace = rawPath.isEmpty()
                        ? Paths.get(".").toAbsolutePath().normalize()
                        : Paths.get(rawPath).toAbsolutePath().normalize();
                launchAgentWorkflow(workspace, llamaClient, scanner);
            }
            default -> {
                System.out.println("Unknown option. Exiting.");
                InteractionController.pingOnce("Unknown option. Exiting.");
            }
        }
    }

    private static void launchAgentWorkflow(Path workspace, LlamaClient llamaClient, Scanner scanner) throws IOException {
        System.out.println("\nWorkspace: " + workspace);

        InteractionController interaction = new InteractionController(scanner);
        AgentWorkflowEngine engine = new AgentWorkflowEngine(workspace, llamaClient, scanner);

        Optional<StageCheckpointManager.CheckpointData> interruptedCurrent = engine.detectInterruptedCurrentStage();
        List<Integer> availableStages = engine.detectAvailableResumeStages();

        // If no interrupted Stage 4 checkpoint exists, check for orphaned diffs immediately
        if (interruptedCurrent.isEmpty() || interruptedCurrent.get().stageNumber() != 4) {
            engine.checkAndHandleOrphanedDiffs();
        }

        if (interruptedCurrent.isPresent() || !availableStages.isEmpty()) {
            System.out.println("\nDetected saved resume option(s):");
            System.out.println("  0 - Start Fresh (clear saved state & configure limits)");
            if (interruptedCurrent.isPresent()) {
                StageCheckpointManager.CheckpointData cur = interruptedCurrent.get();
                String spot = cur.spotSummary().isBlank() ? "" : (" — " + cur.spotSummary());
                System.out.printf("  c - Resume Interrupted Current Stage (Stage %d: %s%s)%n",
                        cur.stageNumber(), engine.getStageDisplayName(cur.stageNumber()), spot);
            }
            for (int stageNum : availableStages) {
                System.out.printf("  %d - %s (from stage start)%n", stageNum, engine.getStageDisplayName(stageNum));
            }

            boolean resumeCurrentSelected = false;
            int selectedStage = -1;

            while (!resumeCurrentSelected && selectedStage != 0 && !availableStages.contains(selectedStage)) {
                InteractionController.ping("Choose resume option ('c', stage number, or 0 to start fresh).");
                System.out.print(interruptedCurrent.isPresent()
                        ? "Enter 'c' to continue interrupted stage, a stage number, or 0 to start fresh: "
                        : "Enter stage number to proceed from (or 0 to start fresh): ");
                String rawChoice = scanner.nextLine().trim();
                InteractionController.stopPing();

                if (interruptedCurrent.isPresent()
                        && (rawChoice.equalsIgnoreCase("c") || rawChoice.equalsIgnoreCase("current"))) {
                    resumeCurrentSelected = true;
                    break;
                }
                try {
                    selectedStage = Integer.parseInt(rawChoice);
                } catch (NumberFormatException ignored) {
                    selectedStage = -1;
                }
                if (selectedStage != 0 && !availableStages.contains(selectedStage)) {
                    System.out.println("Invalid selection. Choose 0"
                            + (interruptedCurrent.isPresent() ? ", 'c'" : "")
                            + (availableStages.isEmpty() ? "." : ", or one of: " + availableStages));
                }
            }

            if (resumeCurrentSelected) {
                Optional<WorkflowLimits> savedLimits = engine.loadSavedLimits();
                WorkflowLimits limits;
                if (savedLimits.isPresent()) {
                    limits = savedLimits.get();
                    System.out.println("\nRestored saved workflow limits:");
                    System.out.println(limits.formatSummary());
                } else {
                    System.out.println("\nNo saved limits found for this state. Please configure limits:");
                    limits = interaction.askAllLimits(WorkflowLimits.defaults(llamaClient.getMaxTokens()));
                }
                engine.resumeFromCurrent(limits);
                return;
            }

            // User chose NOT to resume an interrupted Stage 4 checkpoint — check any leftover diffs now
            if (interruptedCurrent.isPresent() && interruptedCurrent.get().stageNumber() == 4) {
                engine.checkAndHandleOrphanedDiffs();
            }

            if (selectedStage != 0) {
                Optional<WorkflowLimits> savedLimits = engine.loadSavedLimits();
                WorkflowLimits limits;
                if (savedLimits.isPresent()) {
                    limits = savedLimits.get();
                    System.out.println("\nRestored saved workflow limits:");
                    System.out.println(limits.formatSummary());
                } else {
                    System.out.println("\nNo saved limits found for this state. Please configure limits:");
                    limits = interaction.askAllLimits(WorkflowLimits.defaults(llamaClient.getMaxTokens()));
                }
                engine.resumeWorkflow(selectedStage, limits);
                return;
            }
        }

        WorkflowLimits limits = interaction.askAllLimits(WorkflowLimits.defaults(llamaClient.getMaxTokens()));

        InteractionController.ping("Enter your initial Stage 1 prompt.");
        System.out.print("\n[Stage 1] Enter your initial code change prompt:\n> ");
        String initialPrompt = scanner.nextLine().trim();
        InteractionController.stopPing();
        if (initialPrompt.isEmpty()) {
            interaction.notifyWorkflowEnded("Empty prompt. Aborting.");
            return;
        }

        engine.runWorkflow(initialPrompt, limits);
    }

    private static void printHelp() {
        System.out.println("""
            Usage:
              java MainCli --summarize-all <folder_path>
              java MainCli --summarize-file <cs_file_path>
              java MainCli --agent [workspace_folder_path]
              java MainCli                                (Interactive Menu)

            Environment Variables:
              LLAMA_SERVER_URL        (default: http://127.0.0.1:8080)
              LLAMA_MODEL_NAME        (default: local-model)
              LLAMA_MAX_TOKENS        (default: 15000)
              LLAMA_CONTEXT_SIZE      (optional: total server context budget in tokens)
              LLAMA_REASONING_BUDGET  (optional: reasoning token budget; unset/0 = unlimited)
            """);
    }
}