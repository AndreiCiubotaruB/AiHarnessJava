import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LlamaClient implements SummarizerEngine.LlamaSummarizer {

    private static final Integer OPTIONAL_REASONING_BUDGET = parseOptionalPositiveEnvInt("LLAMA_REASONING_BUDGET");

    private int maxReasoningChunksNoOutput = parseEnvInt("LLAMA_MAX_REASONING_CHUNKS", 3500);
    private int maxContextSplitDepth = 4;
    private volatile boolean lastCompletionFellBackToNoThink = false;

    public int getMaxReasoningChunksNoOutput() {
        return maxReasoningChunksNoOutput;
    }

    public void setMaxReasoningChunksNoOutput(int maxReasoningChunksNoOutput) {
        this.maxReasoningChunksNoOutput = Math.max(0, maxReasoningChunksNoOutput);
    }

    public int getMaxContextSplitDepth() {
        return maxContextSplitDepth;
    }

    public void setMaxContextSplitDepth(int maxContextSplitDepth) {
        this.maxContextSplitDepth = Math.max(1, maxContextSplitDepth);
    }

    public boolean didLastCompletionFallbackToNoThink() {
        return lastCompletionFellBackToNoThink;
    }

    private static int parseEnvInt(String envName, int fallback) {
        String env = System.getenv(envName);
        if (env != null && !env.isBlank()) {
            try {
                return Math.max(0, Integer.parseInt(env.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static Integer parseOptionalPositiveEnvInt(String envName) {
        String env = System.getenv(envName);
        if (env != null && !env.isBlank()) {
            try {
                int parsed = Integer.parseInt(env.trim());
                return parsed > 0 ? parsed : null;
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    private static final int DEFAULT_MAX_TOKENS = 15000;
    private static final int MAX_HTTP_RETRIES = 6;
    private static final long INITIAL_BACKOFF_MS = 1000;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 15 * 60 * 1000;

    private final String serverUrl;
    private final String modelName;
    private int maxTokens;
    private final Integer configuredContextSize;

    private final AtomicReference<HttpURLConnection> activeConnection = new AtomicReference<>();
    private final AtomicReference<Thread> activeRequestThread = new AtomicReference<>();
    private volatile boolean cancelRequested = false;
    private volatile boolean shuttingDown = false;

    public LlamaClient(String serverUrl, String modelName) {
        this(serverUrl, modelName, parseDefaultMaxTokens());
    }

    public LlamaClient(String serverUrl, String modelName, int maxTokens) {
        String cleanUrl = serverUrl.trim();
        if (cleanUrl.endsWith("/v1")) cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 3);
        if (cleanUrl.endsWith("/v1/")) cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 4);
        this.serverUrl = cleanUrl.endsWith("/") ? cleanUrl : cleanUrl + "/";
        this.modelName = modelName;
        this.maxTokens = Math.max(1, maxTokens);
        this.configuredContextSize = parseOptionalContextSize();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shuttingDown = true;
            cancelActiveTask();
        }, "llama-cancel-hook"));
    }

    private static int parseDefaultMaxTokens() {
        String env = System.getenv("LLAMA_MAX_TOKENS");
        if (env != null && !env.isBlank()) {
            try {
                return Math.max(1, Integer.parseInt(env.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return DEFAULT_MAX_TOKENS;
    }

    private static Integer parseOptionalContextSize() {
        String env = System.getenv("LLAMA_CONTEXT_SIZE");
        if (env != null && !env.isBlank()) {
            try {
                return Math.max(1, Integer.parseInt(env.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return null;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = Math.max(1, maxTokens);
    }

    public int getContextBudgetTokens() {
        return configuredContextSize != null ? configuredContextSize : maxTokens;
    }

    public int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (int) Math.ceil(text.length() / 3.2) + 8;
    }

    public boolean wouldExceedContextBudget(String systemPrompt, String userPrompt) {
        int reserve = Math.min(this.maxTokens, Math.min(2048, Math.max(512, getContextBudgetTokens() / 8)));
        return wouldExceedContextBudget(systemPrompt, userPrompt, reserve);
    }

    public boolean wouldExceedContextBudget(String systemPrompt, String userPrompt, int reserveOutputTokens) {
        int totalEstimated = estimateTokens(systemPrompt)
                + estimateTokens(userPrompt)
                + Math.max(0, reserveOutputTokens);
        return totalEstimated > getContextBudgetTokens();
    }

    public static class ContextLimitExceededException extends RuntimeException {
        public ContextLimitExceededException(String message) {
            super(message);
        }
    }

    public static class UserCancelledException extends RuntimeException {
        public UserCancelledException(String message) {
            super(message);
        }
    }

    public static class ReasoningRunawayException extends RuntimeException {
        public ReasoningRunawayException(String message) {
            super(message);
        }
    }

    public void cancelActiveTask() {
        cancelRequested = true;

        HttpURLConnection conn = activeConnection.getAndSet(null);
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }

        Thread reqThread = activeRequestThread.getAndSet(null);
        if (reqThread != null && reqThread != Thread.currentThread()) {
            reqThread.interrupt();
        }

        clearLlamaCache(true);
    }

    @Override
    public String summarize(String signature, String prompt) {
        String system = "You are a C# summarizer. Output a single short sentence explaining what the code does. Do not output code or thinking steps.";
        String raw = chatCompletionInternal(system, prompt, this.maxTokens, 0.0, 0.0, 0.0, 1.01, false, false);
        return cleanSummaryOutput(raw, signature);
    }

    private static final String PART_SUMMARIZER_SYSTEM_PROMPT =
            "You are a C# code analyzer summarizing one part of a larger method or class. "
            + "Output concise, dense factual bullet points covering all key operations, controls, fields, method calls, and side effects in this part so they can be merged into a complete summary. "
            + "Do not output code or thinking steps.";

    @Override
    public String summarizePart(String signature, String prompt) {
        String raw = chatCompletionInternal(PART_SUMMARIZER_SYSTEM_PROMPT, prompt, this.maxTokens, 0.0, 0.0, 0.0, 1.01, false, false);
        String cleaned = stripThinkBlocks(raw).trim();
        return cleaned.isEmpty() ? cleanSummaryOutput(raw, signature) : cleaned;
    }

    @Override
    public boolean wouldExceedSummaryBudget(String prompt) {
        return wouldExceedContextBudget(PART_SUMMARIZER_SYSTEM_PROMPT, prompt);
    }

    @Override
    public int getSummarySliceCharBudget() {
        return Math.max(1, (int) Math.floor(getContextBudgetTokens() * 2.0));
    }

    public String summarizeInternalContext(String label, String content) {
        return summarizeInternalContext(label, content, this.maxContextSplitDepth);
    }

    public String summarizeInternalContext(String label, String content, int maxSplitDepth) {
        if (content == null || content.isBlank()) {
            return "";
        }
        return summarizeInternalContextRecursive(label, content, 0, Math.max(1, maxSplitDepth));
    }

    private String summarizeInternalContextRecursive(String label, String content, int depth, int maxSplitDepth) {
        String system = """
            Condense these internal agent notes into compact factual bullet points.
            Rules:
            - Preserve EVERY exact file name, line number, line range, symbol name, and concrete constraint.
            - Remove repetition and verbose reasoning only.
            - Do not output thinking steps.
            """;
        String userPrompt = "=== " + label + " ===\n" + content;
        try {
            String raw = chatCompletionInternal(system, userPrompt, this.maxTokens, 0.0, 0.0, 0.0, 1.00, false, false);
            String cleaned = stripThinkBlocks(raw);
            return cleaned.isBlank() ? content : cleaned;
        } catch (ContextLimitExceededException cle) {
            if (depth >= maxSplitDepth) {
                throw cle;
            }
            List<String> halves = splitTextInHalfAtBoundary(content);
            if (halves.size() < 2) {
                throw cle;
            }
            String left = summarizeInternalContextRecursive(label + " [Part 1/2]", halves.get(0), depth + 1, maxSplitDepth);
            String right = summarizeInternalContextRecursive(label + " [Part 2/2]", halves.get(1), depth + 1, maxSplitDepth);
            return (left.trim() + "\n" + right.trim()).trim();
        }
    }

    private List<String> splitTextInHalfAtBoundary(String text) {
        if (text == null || text.length() < 4) {
            return List.of(text == null ? "" : text);
        }
        int mid = text.length() / 2;
        int radius = Math.max(20, text.length() / 4);
        int lo = Math.max(1, mid - radius);
        int hi = Math.min(text.length() - 1, mid + radius);

        int splitIdx = findNearestSplit(text, "\n\n", lo, hi, mid);
        if (splitIdx == -1) splitIdx = findNearestSplit(text, "\n", lo, hi, mid);
        if (splitIdx == -1) splitIdx = findNearestSplit(text, " ", lo, hi, mid);
        if (splitIdx == -1) splitIdx = mid;

        String left = text.substring(0, splitIdx).trim();
        String right = text.substring(splitIdx).trim();
        if (left.isEmpty() || right.isEmpty()) {
            left = text.substring(0, mid);
            right = text.substring(mid);
        }
        return List.of(left, right);
    }

    private int findNearestSplit(String text, String delim, int lo, int hi, int target) {
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        int idx = text.indexOf(delim, lo);
        while (idx != -1 && idx <= hi) {
            int candidate = idx + delim.length();
            int dist = Math.abs(candidate - target);
            if (dist < bestDist) {
                bestDist = dist;
                best = candidate;
            }
            idx = text.indexOf(delim, idx + 1);
        }
        return best;
    }

    @Override
    public void clearCache() {
        clearLlamaCache(false);
    }

    public String chatCompletion(String systemPrompt, String userPrompt) {
        String raw = chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.1, 0.05, 0.05, 1.10, true, false);
        return stripThinkBlocks(raw);
    }

    public String chatCompletion(String systemPrompt, String userPrompt, int customMaxTokens) {
        int capped = Math.max(1, Math.min(customMaxTokens, this.maxTokens));
        String raw = chatCompletionInternal(systemPrompt, userPrompt, capped, 0.1, 0.05, 0.05, 1.10, true, false);
        return stripThinkBlocks(raw);
    }

    public String chatCompletionCode(String systemPrompt, String userPrompt) {
        String raw = chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.1, 0.0, 0.0, 1.00, true, false);
        return stripThinkBlocks(raw);
    }

    public String chatCompletionNoThink(String systemPrompt, String userPrompt) {
        String raw = chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.0, 0.0, 0.0, 1.00, false, false);
        return stripThinkBlocks(raw);
    }

    public String chatCompletionNoThink(String systemPrompt, String userPrompt, int customMaxTokens) {
        int capped = Math.max(1, Math.min(customMaxTokens, this.maxTokens));
        String raw = chatCompletionInternal(systemPrompt, userPrompt, capped, 0.0, 0.0, 0.0, 1.00, false, false);
        return stripThinkBlocks(raw);
    }

    private String chatCompletionInternal(
            String systemPrompt,
            String userPrompt,
            int requestMaxTokens,
            double temperature,
            double frequencyPenalty,
            double presencePenalty,
            double repeatPenalty,
            boolean enableThinking,
            boolean isFallbackRetry) {
        if (shuttingDown) {
            throw new UserCancelledException("JVM shutting down.");
        }
        cancelRequested = false;
        this.lastCompletionFellBackToNoThink = isFallbackRetry;

        System.out.println("\n=== CONTEXT SENT TO LLM (enable_thinking=" + enableThinking + ", max_tokens=" + requestMaxTokens + ") ===");
        System.out.println("--- SYSTEM PROMPT ---");
        System.out.println(systemPrompt);
        System.out.println("--- USER CONTEXT ---");
        System.out.println(userPrompt);
        System.out.println("===========================================================================\n");

        String jsonPayload = buildChatJson(
                systemPrompt, userPrompt, requestMaxTokens, temperature, frequencyPenalty, presencePenalty, repeatPenalty, enableThinking, true);
        byte[] payloadBytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
        long backoffMs = INITIAL_BACKOFF_MS;

        for (int attempt = 1; attempt <= MAX_HTTP_RETRIES; attempt++) {
            if (cancelRequested || shuttingDown || Thread.currentThread().isInterrupted()) {
                throw new UserCancelledException("LLM request cancelled by user.");
            }

            HttpURLConnection conn = null;
            activeRequestThread.set(Thread.currentThread());
            try {
                conn = (HttpURLConnection) URI.create(serverUrl + "v1/chat/completions").toURL().openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("Accept", "text/event-stream");
                conn.setRequestProperty("Connection", "close");
                conn.setDoOutput(true);
                activeConnection.set(conn);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payloadBytes);
                    os.flush();
                }

                int statusCode = conn.getResponseCode();
                if (statusCode == 200) {
                    return readStreamingResponse(conn, enableThinking);
                }

                String errorBody = readStreamFully(conn.getErrorStream());
                if (statusCode == 400 && isContextLimitError(errorBody)) {
                    throw new ContextLimitExceededException("LLM context limit exceeded (HTTP 400): " + errorBody);
                }

                System.err.printf("%n[LlamaClient] HTTP %d on attempt %d/%d (%s).%n",
                        statusCode, attempt, MAX_HTTP_RETRIES, errorBody);

            } catch (ReasoningRunawayException rre) {
                // Close runaway connection and free the server slot BEFORE issuing the fallback call
                activeConnection.compareAndSet(conn, null);
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {
                    }
                    conn = null;
                }
                clearLlamaCache(true);

                if (enableThinking) {
                    System.err.printf("%n[LlamaClient] %s Retrying once with enable_thinking=false (no context split)...%n",
                            rre.getMessage());
                    return chatCompletionInternal(
                            systemPrompt, userPrompt, requestMaxTokens, 0.0, frequencyPenalty, presencePenalty, repeatPenalty, false, true);
                }
                throw rre;
            } catch (ContextLimitExceededException | UserCancelledException e) {
                throw e;
            } catch (IOException e) {
                if (cancelRequested || shuttingDown || Thread.currentThread().isInterrupted()) {
                    throw new UserCancelledException("LLM request cancelled by user.");
                }
                System.err.printf("%n[LlamaClient] Connection error on attempt %d/%d: %s%n",
                        attempt, MAX_HTTP_RETRIES, e.getMessage());
            } finally {
                activeConnection.compareAndSet(conn, null);
                activeRequestThread.compareAndSet(Thread.currentThread(), null);
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Exception ignored) {
                    }
                }
            }

            if (cancelRequested || shuttingDown) {
                throw new UserCancelledException("LLM request cancelled by user.");
            }

            if (attempt < MAX_HTTP_RETRIES) {
                System.out.printf("[LlamaClient] Waiting %d ms before retry...%n", backoffMs);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new UserCancelledException("Retry sleep interrupted by user.");
                }
                backoffMs = Math.min(backoffMs * 2, 16000);
            }
        }

        throw new RuntimeException("Failed to communicate with llama-server after " + MAX_HTTP_RETRIES + " attempts.");
    }

    private String readStreamingResponse(HttpURLConnection conn, boolean enableThinking) throws IOException {
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        boolean hitLengthLimit = false;
        boolean inInlineThink = false;
        int reasoningChunks = 0;
        int visibleContentChunks = 0;
        long startMs = System.currentTimeMillis();

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelRequested || shuttingDown || Thread.currentThread().isInterrupted()) {
                    throw new UserCancelledException("LLM request cancelled by user.");
                }
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) {
                    continue;
                }
                String data = trimmed.substring(5).trim();
                if (data.equals("[DONE]")) {
                    break;
                }

                if (data.contains("\"finish_reason\":\"length\"") || data.contains("\"finish_reason\": \"length\"")) {
                    hitLengthLimit = true;
                }

                String deltaContent = extractJsonStringField(data, "\"content\"");
                if (deltaContent != null && !deltaContent.isEmpty()) {
                    contentBuilder.append(deltaContent);
                    String soFar = contentBuilder.toString();
                    int lastOpen = soFar.lastIndexOf("<think>");
                    int lastClose = soFar.lastIndexOf("</think>");
                    inInlineThink = (lastOpen != -1 && lastOpen > lastClose);

                    if (inInlineThink) {
                        reasoningChunks++;
                        if (reasoningChunks % 100 == 0) {
                            System.out.print(".");
                            System.out.flush();
                        }
                    } else if (hasSubstantiveVisibleOutput(soFar)) {
                        visibleContentChunks++;
                    }
                }

                String deltaReasoning = extractJsonStringField(data, "\"reasoning_content\"");
                if (deltaReasoning != null && !deltaReasoning.isEmpty()) {
                    reasoningBuilder.append(deltaReasoning);
                    reasoningChunks++;
                    if (reasoningChunks % 100 == 0) {
                        System.out.print(".");
                        System.out.flush();
                    }
                }

                if (enableThinking
                        && !hasSubstantiveVisibleOutput(contentBuilder.toString())
                        && maxReasoningChunksNoOutput > 0
                        && reasoningChunks >= maxReasoningChunksNoOutput) {
                    System.out.println();
                    throw new ReasoningRunawayException(
                            "Reasoning runaway aborted at " + reasoningChunks + " reasoning chunks with 0 output chunks.");
                }
            }
        }

        long elapsedSec = Math.max(1, (System.currentTimeMillis() - startMs) / 1000);
        if (reasoningChunks >= 100) {
            System.out.println();
        }
        System.out.printf("[LlamaClient] Completed in %ds (reasoning chunks: %d, output chunks: %d)%n",
                elapsedSec, reasoningChunks, visibleContentChunks);

        if (hitLengthLimit) {
            if (enableThinking
                    && !hasSubstantiveVisibleOutput(contentBuilder.toString())
                    && (reasoningChunks > 0 || inInlineThink)) {
                throw new ReasoningRunawayException(
                        "Hit token limit inside reasoning (" + reasoningChunks + " reasoning chunks, 0 output chunks).");
            }
            throw new ContextLimitExceededException(
                    "LLM answer stopped because context/token limit was reached (finish_reason=length).");
        }

        return contentBuilder.toString();
    }

    private boolean hasSubstantiveVisibleOutput(String rawSoFar) {
        String stripped = stripThinkBlocks(rawSoFar);
        if (stripped.isEmpty()) {
            return false;
        }
        // Ignore partial prefixes of "<think>" when the opening tag is split across SSE tokens
        if (stripped.length() < "<think>".length() && "<think>".startsWith(stripped)) {
            return false;
        }
        return true;
    }

    private String readStreamFully(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString().trim();
        }
    }

    private String buildChatJson(
            String systemPrompt,
            String userPrompt,
            int requestMaxTokens,
            double temperature,
            double frequencyPenalty,
            double presencePenalty,
            double repeatPenalty,
            boolean enableThinking,
            boolean stream) {
        String sysEscaped = escapeJson(systemPrompt);
        String usrEscaped = escapeJson(userPrompt);
        String reasoningBudgetLine = (enableThinking && OPTIONAL_REASONING_BUDGET != null)
                ? String.format(Locale.US, "  \"reasoning_budget\": %d,\n", OPTIONAL_REASONING_BUDGET)
                : "";

        return String.format(Locale.US, """
            {
              "model": "%s",
              "stream": %s,
              "cache_prompt": true,
              "temperature": %.2f,
              "repeat_penalty":  %.2f,
              "frequency_penalty": %.2f,
              "presence_penalty": %.2f,
              "max_tokens": %d,
            %s  "chat_template_kwargs": {"enable_thinking": %s},
              "messages": [
                {"role": "system", "content": "%s"},
                {"role": "user", "content": "%s"}
              ]
            }
            """, modelName, stream ? "true" : "false", temperature, repeatPenalty, frequencyPenalty, presencePenalty,
                requestMaxTokens, reasoningBudgetLine, enableThinking ? "true" : "false", sysEscaped, usrEscaped);
    }

    private boolean isContextLimitError(String body) {
        if (body == null) return false;
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("exceeds the available context size")
                || lower.contains("exceed_context_size")
                || lower.contains("context size")
                || lower.contains("n_ctx");
    }

    private String extractJsonStringField(String json, String fieldKey) {
        int startIdx = 0;
        String lastMatch = null;

        while (true) {
            int keyIdx = json.indexOf(fieldKey, startIdx);
            if (keyIdx == -1) break;

            int colonIdx = json.indexOf(':', keyIdx + fieldKey.length());
            if (colonIdx != -1) {
                int i = colonIdx + 1;
                while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
                if (i < json.length() && json.charAt(i) == '"') {
                    StringBuilder sb = new StringBuilder();
                    boolean escaped = false;
                    for (int j = i + 1; j < json.length(); j++) {
                        char c = json.charAt(j);
                        if (escaped) {
                            sb.append(c);
                            escaped = false;
                        } else if (c == '\\') {
                            sb.append(c);
                            escaped = true;
                        } else if (c == '"') {
                            lastMatch = sb.toString();
                            break;
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            startIdx = keyIdx + fieldKey.length();
        }

        return (lastMatch != null) ? unescapeJson(lastMatch) : null;
    }

    private String stripThinkBlocks(String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("(?s)<think>.*?</think>", "");
        int closingThinkIdx = cleaned.lastIndexOf("</think>");
        if (closingThinkIdx != -1) {
            cleaned = cleaned.substring(closingThinkIdx + "</think>".length());
        }
        int unclosedThinkIdx = cleaned.indexOf("<think>");
        if (unclosedThinkIdx != -1) {
            cleaned = cleaned.substring(0, unclosedThinkIdx);
        }
        return cleaned.trim();
    }

    private String cleanSummaryOutput(String rawSummary, String signature) {
        if (rawSummary == null) rawSummary = "";
        String clean = stripThinkBlocks(rawSummary);
        clean = clean.replaceAll("(?si)Thinking Process:.*?(?=\\n\\n|\\z)", "").trim();
        clean = clean.replaceFirst("^(\"?.*?\"?\\s*:\\s*)", "").trim();
        clean = clean.replaceAll("^[\"']+|[\"']+$", "").trim();
        clean = clean.replaceFirst("(?i)^(Summary:|This method|The method|This property|The property|This constructor|The constructor|This class|The class)\\s*", "").trim();
        clean = clean.replaceAll("\\s+", " ").trim();

        if (!clean.isEmpty()) {
            clean = Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
            if (!clean.endsWith(".")) clean += ".";
            return clean;
        }
        String fallbackName = signature.contains("(") ? signature.substring(0, signature.indexOf('(')).trim() : signature;
        return "Executes " + fallbackName + " logic.";
    }

    public void clearLlamaCache(boolean silent) {
        try {
            if (!silent) {
                System.out.print("\n[System] Sending stop/cache-clear signal to llama-server... ");
            }
            String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
            List<Integer> slotIds = querySlotIds(base);
            if (slotIds.isEmpty()) {
                slotIds = List.of(0, 1);
            }

            for (int slotId : slotIds) {
                sendSlotAction(base + "/slots/" + slotId + "?action=erase", "POST");
                sendSlotAction(base + "/slots/" + slotId + "?action=cancel", "POST");
            }

            if (!silent) {
                System.out.println("Done.");
            }
        } catch (Exception e) {
            if (!silent) {
                System.out.println("Skipped.");
            }
        }
    }

    private List<Integer> querySlotIds(String base) {
        List<Integer> ids = new ArrayList<>();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(base + "/slots").toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(400);
            conn.setReadTimeout(500);
            if (conn.getResponseCode() == 200) {
                String body = readStreamFully(conn.getInputStream());
                Matcher m = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(body);
                Set<Integer> unique = new LinkedHashSet<>();
                while (m.find()) {
                    unique.add(Integer.parseInt(m.group(1)));
                }
                ids.addAll(unique);
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
        return ids;
    }

    private void sendSlotAction(String url, String method) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(400);
            conn.setReadTimeout(500);
            if ("POST".equals(method)) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(0);
                conn.getOutputStream().close();
            }
            conn.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception ignored) {}
            }
        }
    }

    private String escapeJson(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "\\r")
                    .replace("\t", "\\t");
    }

    private String unescapeJson(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '\\' && i + 1 < input.length()) {
                char next = input.charAt(++i);
                switch (next) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'u' -> {
                        if (i + 4 < input.length()) {
                            String hex = input.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException e) {
                                sb.append("\\u");
                            }
                        } else {
                            sb.append("\\u");
                        }
                    }
                    default -> sb.append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}