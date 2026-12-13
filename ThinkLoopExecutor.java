import java.nio.file.Path;

public class ThinkLoopExecutor {

    private final LlamaClient llamaClient;
    private final WorkflowLimits limits;
    private final InteractionController interaction;

    public ThinkLoopExecutor(LlamaClient llamaClient, WorkflowLimits limits) {
        this(llamaClient, limits, null, null);
    }

    public ThinkLoopExecutor(
            LlamaClient llamaClient,
            WorkflowLimits limits,
            InteractionController interaction,
            Path limitsFilePath) {
        this.llamaClient = llamaClient;
        this.limits = limits;
        this.interaction = interaction;
    }

    public String executeLoop(String systemPrompt, String initialContext, int maxSteps) {
        return executeLoop(systemPrompt, initialContext, maxSteps, false, false, limits.getMaxContextSplitDepth());
    }

    public String executeLoop(
            String systemPrompt,
            String initialContext,
            int maxSteps,
            int activeMaxContextSplitDepth) {
        return executeLoop(systemPrompt, initialContext, maxSteps, false, false, activeMaxContextSplitDepth);
    }

    public String executeLoop(
            String systemPrompt,
            String initialContext,
            int maxSteps,
            boolean codeMode,
            boolean allowLimitPrompt) {
        return executeLoop(systemPrompt, initialContext, maxSteps, codeMode, allowLimitPrompt, limits.getMaxContextSplitDepth());
    }

    public String executeLoop(
            String systemPrompt,
            String initialContext,
            int maxSteps,
            boolean codeMode,
            boolean allowLimitPrompt,
            int activeMaxContextSplitDepth) {
        StringBuilder accumulatedThoughts = new StringBuilder();
        String currentContext = initialContext;
        String lastResponse = "";
        int effectiveSteps = Math.max(1, maxSteps);
        int effectiveSplitDepth = Math.max(1, activeMaxContextSplitDepth);
        int maxThoughtChars = limits.getMaxAccumulatedThoughtChars();

        for (int step = 1; step <= effectiveSteps; step++) {
            System.out.println("  [Think Loop] Step " + step + "/" + effectiveSteps + "...");

            String prompt = buildStepPrompt(currentContext, accumulatedThoughts);
            if (accumulatedThoughts.length() > maxThoughtChars
                    && llamaClient.wouldExceedContextBudget(systemPrompt, prompt)) {
                condenseThoughts(accumulatedThoughts, maxThoughtChars, effectiveSplitDepth);
                prompt = buildStepPrompt(currentContext, accumulatedThoughts);
            }

            String response;
            try {
                response = codeMode
                        ? llamaClient.chatCompletionCode(systemPrompt, prompt)
                        : llamaClient.chatCompletion(systemPrompt, prompt);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                if (step > 1 && accumulatedThoughts.length() > 0) {
                    System.out.println("  [Think Loop] Context limit hit on step " + step + ". Condensing prior thoughts and retrying...");
                    condenseThoughts(accumulatedThoughts, maxThoughtChars, effectiveSplitDepth);
                    String retryPrompt = buildStepPrompt(currentContext, accumulatedThoughts);
                    response = codeMode
                            ? llamaClient.chatCompletionCode(systemPrompt, retryPrompt)
                            : llamaClient.chatCompletion(systemPrompt, retryPrompt);
                } else {
                    throw cle;
                }
            }
            lastResponse = response;

            System.out.println("\n=== PARSED LLM RESPONSE (Step " + step + ") ===");
            System.out.println(response);
            System.out.println("========================================\n");

            String action = "FINAL_OUTPUT";
            int actionIdx = response.lastIndexOf("STAGE_ACTION:");
            if (actionIdx != -1) {
                int endLine = response.indexOf('\n', actionIdx);
                if (endLine == -1) endLine = response.length();
                String actionLine = response.substring(actionIdx + 13, endLine).trim();
                if (actionLine.contains("CONTINUE_THINKING") && !actionLine.contains("FINAL_OUTPUT")) {
                    action = "CONTINUE_THINKING";
                }
            }

            String thought = extractThought(response);

            if ("CONTINUE_THINKING".equals(action)) {
                if (step >= effectiveSteps) {
                    if (allowLimitPrompt && interaction != null) {
                        int extra = interaction.awaitLimitIncreaseGate("Think Loop Steps", effectiveSteps);
                        if (extra > 0) {
                            // Stage-local only: do NOT mutate limits or limits.txt
                            effectiveSteps += extra;
                        } else {
                            System.out.println("  [Think Loop] Continuing with current output.");
                            return response;
                        }
                    } else {
                        System.out.println("  [Think Loop] Reached configured step limit.");
                        return response;
                    }
                }

                System.out.println("  [Think Loop] LLM requested to continue thinking.");
                if (!thought.isBlank()) {
                    accumulatedThoughts.append("Step ").append(step).append(" Thought: ").append(thought).append("\n");
                }

                if (step == effectiveSteps - 1) {
                    currentContext = initialContext
                            + "\n\n[SYSTEM WARNING: Next step is your final step. You MUST output STAGE_ACTION: FINAL_OUTPUT and the requested payload.]";
                }
            } else {
                System.out.println("  [Think Loop] LLM reached final output.");
                return response;
            }
        }

        return lastResponse;
    }

    private String buildStepPrompt(String baseContext, StringBuilder accumulatedThoughts) {
        if (accumulatedThoughts.length() == 0) {
            return baseContext;
        }
        return baseContext + "\n\n=== PREVIOUS INTERNAL THOUGHTS ===\n" + accumulatedThoughts;
    }

    private void condenseThoughts(StringBuilder accumulatedThoughts, int maxThoughtChars, int splitDepth) {
        System.out.println("  [Think Loop] Condensing accumulated internal thoughts to stay within context budget ("
                + maxThoughtChars + " chars threshold)...");
        String condensed = llamaClient.summarizeInternalContext(
                "PREVIOUS INTERNAL THOUGHTS",
                accumulatedThoughts.toString(),
                splitDepth
        );
        accumulatedThoughts.setLength(0);
        accumulatedThoughts.append(condensed).append("\n");
    }

    private String extractThought(String response) {
        int thoughtIdx = response.indexOf("THOUGHT:");
        if (thoughtIdx == -1) {
            return "";
        }
        int contentStart = thoughtIdx + "THOUGHT:".length();
        int actionIdx = response.indexOf("STAGE_ACTION:", contentStart);
        String raw = (actionIdx != -1) ? response.substring(contentStart, actionIdx) : response.substring(contentStart);
        return raw.trim();
    }
}