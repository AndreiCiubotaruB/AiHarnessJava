import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

public class InitialStage extends AbstractWorkflowStage<String, String> {

    private int initialSplitDepth = 0;

    public InitialStage(
            Path workspaceDir,
            LlamaClient llamaClient,
            ThinkLoopExecutor thinkLoop,
            DiffAndPatchManager diffManager,
            InteractionController interaction,
            WorkflowLimits limits,
            Set<Path> activeTrackedFiles,
            Path limitsFilePath) {
        super(workspaceDir, llamaClient, thinkLoop, diffManager, interaction, limits, activeTrackedFiles, limitsFilePath);
    }

    @Override
    public int getStageNumber() {
        return 1;
    }

    @Override
    public String getStageName() {
        return "Initial Stage";
    }

    private record UnderstandingOutput(String ambiguities, String understanding) {}

    @Override
    protected String runStageLogic(String rawInitialPrompt) throws IOException {
        String latestUnderstanding = rawInitialPrompt.trim();
        String latestGuidance = "";
        int iteration = 1;

        while (true) {
            System.out.printf("%n--- STAGE 1: INITIAL UNDERSTANDING (Iteration %d) ---%n", iteration);

            UnderstandingOutput result = generateUnderstandingWithRecovery(
                    latestUnderstanding, latestGuidance, initialSplitDepth);

            String proposedUnderstanding = result.understanding().isBlank()
                    ? latestUnderstanding
                    : result.understanding();

            InteractionController.InitialDecision decision = interaction.awaitInitialStageGate(
                    iteration,
                    latestUnderstanding,
                    result.ambiguities(),
                    proposedUnderstanding
            );

            switch (decision.type()) {
                case YES -> {
                    return proposedUnderstanding;
                }
                case RETRY -> {
                    iteration++;
                }
                case GUIDANCE -> {
                    latestUnderstanding = proposedUnderstanding;
                    latestGuidance = decision.guidanceText();
                    iteration++;
                }
            }
        }
    }

    @Override
    protected String handleContextLimitExceeded(
            String rawInitialPrompt,
            LlamaClient.ContextLimitExceededException ex,
            int splitDepth) throws IOException {
        this.initialSplitDepth = splitDepth;
        return runStageLogic(rawInitialPrompt);
    }

    private UnderstandingOutput generateUnderstandingWithRecovery(
            String latestUnderstanding,
            String latestGuidance,
            int splitDepth) {

        if (splitDepth == 0) {
            try {
                return callUnderstandingDirect(latestUnderstanding, latestGuidance);
            } catch (LlamaClient.ContextLimitExceededException cle) {
                System.out.println("  [Stage 1 Split Recovery] Prompt exceeded context limit. Splitting input losslessly...");
                return generateUnderstandingSplit(latestUnderstanding, latestGuidance, 1);
            }
        }
        return generateUnderstandingSplit(latestUnderstanding, latestGuidance, splitDepth);
    }

    private UnderstandingOutput callUnderstandingDirect(String latestUnderstanding, String latestGuidance) {
        String sysPrompt;
        StringBuilder userPayload = new StringBuilder();

        if (latestGuidance == null || latestGuidance.isBlank()) {
            sysPrompt = """
                You are a Technical Understanding Assistant for a C# coding agent.
                Analyze the user prompt and translate it into a clear, concise, numbered technical specification so downstream stages only receive exact, actionable requirements.
                Rules:
                - Check for colloquialisms, coordinate-system shortcuts, or imprecise terms (such as calling a child control a window) and translate them to accurate C# terminology while noting any real ambiguities.
                - Preserve EVERY explicit user requirement, naming rule, calculation, and target file without summarizing away details.
                - Keep each numbered item concise, concrete, and self-contained (avoid verbose narrative paragraphs).
                Output strictly in this format:
                AMBIGUITIES: <NONE, or concise bullet list of technical ambiguities>
                UNDERSTANDING:
                Summary: <1-sentence goal naming the target C# files>
                1. **<Step/Aspect Title>:** <concise technical requirement>
                2. **<Step/Aspect Title>:** <concise technical requirement>
                (continue numbering for each distinct operation, layout/logic rule, and file responsibility)
                """;
            userPayload.append("USER PROMPT:\n").append(latestUnderstanding);
        } else {
            sysPrompt = """
                You are a Technical Understanding Assistant for a C# coding agent.
                Update the PREVIOUS UNDERSTANDING using the LATEST GUIDANCE PROMPT.
                Rules:
                - Keep all unaffected numbered items from PREVIOUS UNDERSTANDING intact.
                - Apply the LATEST GUIDANCE PROMPT accurately without dropping or summarizing away any requirement.
                - Maintain the concise numbered technical specification format (avoid verbose narrative paragraphs).
                Output strictly in this format:
                AMBIGUITIES: <NONE, or any remaining technical ambiguities>
                UNDERSTANDING:
                Summary: <1-sentence goal naming the target C# files>
                1. **<Step/Aspect Title>:** <concise technical requirement>
                2. **<Step/Aspect Title>:** <concise technical requirement>
                (continue numbering for each distinct operation, layout/logic rule, and file responsibility)
                """;
            userPayload.append("PREVIOUS UNDERSTANDING:\n").append(latestUnderstanding).append("\n\n")
                       .append("LATEST GUIDANCE PROMPT:\n").append(latestGuidance);
        }

        String response = llamaClient.chatCompletion(sysPrompt, userPayload.toString());
        String ambiguities = extractField(response, "AMBIGUITIES:");
        String understanding = extractBlockAfter(response, "UNDERSTANDING:");
        int trailingAmbIdx = understanding.indexOf("\nAMBIGUITIES:");
        if (trailingAmbIdx != -1) {
            understanding = understanding.substring(0, trailingAmbIdx).trim();
        }
        return new UnderstandingOutput(ambiguities, understanding);
    }

    private UnderstandingOutput generateUnderstandingSplit(
            String latestUnderstanding,
            String latestGuidance,
            int depth) {

        if (depth > limits.getMaxContextSplitDepth()) {
            throw new LlamaClient.ContextLimitExceededException(
                    "Stage 1 exceeded max context split depth (" + limits.getMaxContextSplitDepth() + ").");
        }

        if (latestGuidance == null || latestGuidance.isBlank()) {
            List<String> halves = splitTextInHalfLossless(latestUnderstanding);
            if (halves.size() < 2) {
                throw new LlamaClient.ContextLimitExceededException("Stage 1 prompt cannot be split further.");
            }
            System.out.printf("  [Stage 1 Split Recovery] Processing prompt in 2 sequential halves (depth %d)...%n", depth);
            UnderstandingOutput first = processPromptChunk(halves.get(0), depth);
            return integrateChunk(first, halves.get(1), depth);
        } else {
            if (latestGuidance.length() >= latestUnderstanding.length()) {
                List<String> guidanceHalves = splitTextInHalfLossless(latestGuidance);
                if (guidanceHalves.size() < 2) {
                    throw new LlamaClient.ContextLimitExceededException("Stage 1 guidance cannot be split further.");
                }
                System.out.printf("  [Stage 1 Split Recovery] Applying guidance in 2 sequential halves (depth %d)...%n", depth);
                UnderstandingOutput afterFirst = applyGuidanceSafely(latestUnderstanding, guidanceHalves.get(0), depth);
                return applyGuidanceSafely(afterFirst.understanding(), guidanceHalves.get(1), depth);
            } else {
                List<String> understandingHalves = splitTextInHalfLossless(latestUnderstanding);
                if (understandingHalves.size() < 2) {
                    throw new LlamaClient.ContextLimitExceededException("Stage 1 understanding cannot be split further.");
                }
                System.out.printf("  [Stage 1 Split Recovery] Updating split understanding halves with guidance (depth %d)...%n", depth);
                UnderstandingOutput left = applyGuidanceSafely(understandingHalves.get(0), latestGuidance, depth);
                UnderstandingOutput right = applyGuidanceSafely(understandingHalves.get(1), latestGuidance, depth);
                return mergeUnderstandings(left, right);
            }
        }
    }

    private UnderstandingOutput processPromptChunk(String chunk, int depth) {
        try {
            return callUnderstandingDirect(chunk, "");
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return generateUnderstandingSplit(chunk, "", depth + 1);
        }
    }

    private UnderstandingOutput applyGuidanceSafely(String understanding, String guidance, int depth) {
        try {
            return callUnderstandingDirect(understanding, guidance);
        } catch (LlamaClient.ContextLimitExceededException cle) {
            return generateUnderstandingSplit(understanding, guidance, depth + 1);
        }
    }

    private UnderstandingOutput integrateChunk(UnderstandingOutput existing, String nextChunk, int depth) {
        String integrateGuidance = "Also incorporate ALL requirements from this continuation of the user prompt as additional numbered items without dropping any earlier detail:\n" + nextChunk;
        try {
            UnderstandingOutput merged = callUnderstandingDirect(existing.understanding(), integrateGuidance);
            String combinedAmb = combineAmbiguities(existing.ambiguities(), merged.ambiguities());
            return new UnderstandingOutput(combinedAmb, merged.understanding());
        } catch (LlamaClient.ContextLimitExceededException cle) {
            UnderstandingOutput nextOut = processPromptChunk(nextChunk, depth + 1);
            return mergeUnderstandings(existing, nextOut);
        }
    }

    private UnderstandingOutput mergeUnderstandings(UnderstandingOutput first, UnderstandingOutput second) {
        String combinedAmb = combineAmbiguities(first.ambiguities(), second.ambiguities());
        String combinedUnderstanding = (first.understanding().trim() + "\n\n" + second.understanding().trim()).trim();
        return new UnderstandingOutput(combinedAmb, combinedUnderstanding);
    }

    private String combineAmbiguities(String a, String b) {
        boolean aEmpty = (a == null || a.isBlank() || a.equalsIgnoreCase("NONE"));
        boolean bEmpty = (b == null || b.isBlank() || b.equalsIgnoreCase("NONE"));
        if (aEmpty && bEmpty) return "NONE";
        if (aEmpty) return b.trim();
        if (bEmpty) return a.trim();
        return a.trim() + "; " + b.trim();
    }
}