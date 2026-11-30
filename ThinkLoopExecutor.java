public class ThinkLoopExecutor {

    private final LlamaClient llamaClient;
    private final WorkflowLimits limits;

    public ThinkLoopExecutor(LlamaClient llamaClient, WorkflowLimits limits) {
        this.llamaClient = llamaClient;
        this.limits = limits;
    }

    public String executeLoop(String systemPrompt, String initialContext, int maxSteps) {
        StringBuilder accumulatedThoughts = new StringBuilder();
        String currentContext = initialContext;
        String lastResponse = "";
        int effectiveSteps = Math.max(1, maxSteps);
        int maxThoughtChars = limits.getMaxAccumulatedThoughtChars();

        for (int step = 1; step <= effectiveSteps; step++) {
            System.out.println("  [Think Loop] Step " + step + "/" + effectiveSteps + "...");

            String prompt = currentContext;
            if (accumulatedThoughts.length() > 0) {
                prompt += "\n\n=== PREVIOUS INTERNAL THOUGHTS ===\n" + accumulatedThoughts;
            }

            String response = llamaClient.chatCompletion(systemPrompt, prompt);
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

            if ("CONTINUE_THINKING".equals(action) && step < effectiveSteps) {
                System.out.println("  [Think Loop] LLM requested to continue thinking.");
                if (!thought.isBlank()) {
                    accumulatedThoughts.append("Step ").append(step).append(" Thought: ").append(thought).append("\n");
                }

                if (accumulatedThoughts.length() > maxThoughtChars) {
                    System.out.println("  [Think Loop] Condensing accumulated internal thoughts to respect user limit ("
                            + maxThoughtChars + " chars)...");
                    String condensed = llamaClient.summarizeInternalContext(
                            "PREVIOUS INTERNAL THOUGHTS",
                            accumulatedThoughts.toString()
                    );
                    accumulatedThoughts.setLength(0);
                    accumulatedThoughts.append(condensed).append("\n");
                }

                if (step == effectiveSteps - 1) {
                    currentContext += "\n\n[SYSTEM WARNING: Next step is your final step. You MUST output STAGE_ACTION: FINAL_OUTPUT and the requested payload.]";
                }
            } else {
                System.out.println("  [Think Loop] LLM reached final output.");
                return response;
            }
        }

        return lastResponse;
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