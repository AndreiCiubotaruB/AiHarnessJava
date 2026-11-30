import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class LlamaClient implements SummarizerEngine.LlamaSummarizer {

    private static final int DEFAULT_MAX_TOKENS = 15000;
    private static final int MAX_HTTP_RETRIES = 6;
    private static final long INITIAL_BACKOFF_MS = 1000;

    private final HttpClient client;
    private final String serverUrl;
    private final String modelName;
    private int maxTokens;

    public LlamaClient(String serverUrl, String modelName) {
        this(serverUrl, modelName, parseDefaultMaxTokens());
    }

    public LlamaClient(String serverUrl, String modelName, int maxTokens) {
        String cleanUrl = serverUrl.trim();
        if (cleanUrl.endsWith("/v1")) cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 3);
        if (cleanUrl.endsWith("/v1/")) cleanUrl = cleanUrl.substring(0, cleanUrl.length() - 4);
        this.serverUrl = cleanUrl.endsWith("/") ? cleanUrl : cleanUrl + "/";
        this.modelName = modelName;
        this.maxTokens = Math.max(1024, maxTokens);
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1) // llama-server embeds cpp-httplib (HTTP/1.1 only)
                .connectTimeout(Duration.ofSeconds(30))
                .build();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> clearLlamaCache(true)));
    }

    private static int parseDefaultMaxTokens() {
        String env = System.getenv("LLAMA_MAX_TOKENS");
        if (env != null && !env.isBlank()) {
            try {
                return Math.max(1024, Integer.parseInt(env.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return DEFAULT_MAX_TOKENS;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = Math.max(1024, maxTokens);
    }

    public static class ContextLimitExceededException extends RuntimeException {
        public ContextLimitExceededException(String message) {
            super(message);
        }
    }

    @Override
    public String summarize(String signature, String prompt) {
        String system = "You are a C# summarizer. Output a single short sentence explaining what the code does. Do not output code or thinking steps.";
        // Pass enableThinking=false so Qwen3.5 doesn't burn thousands of tokens inside <think>
        String raw = chatCompletionInternal(system, prompt, 20000, 0.0, false);
        return cleanSummaryOutput(raw, signature);
    }

    /**
     * Condenses internal LLM-generated notes or thoughts (never user-written prompts)
     * while preserving exact file names, line numbers, symbol names, and constraints.
     */
    public String summarizeInternalContext(String label, String content) {
        String system = """
            Condense these internal agent notes into compact factual bullet points.
            Rules:
            - Preserve EVERY exact file name, line number, line range, symbol name, and concrete constraint.
            - Remove repetition and verbose reasoning only.
            - Do not output thinking steps.
            """;
        String userPrompt = "=== " + label + " ===\n" + content;
        String raw = chatCompletionInternal(system, userPrompt, Math.min(4096, maxTokens), 0.0, false);
        String cleaned = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
        return cleaned.isBlank() ? content : cleaned;
    }

    @Override
    public void clearCache() {
        clearLlamaCache(false);
    }

    public String chatCompletion(String systemPrompt, String userPrompt) {
        return chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.1, true);
    }

    private String chatCompletionInternal(String systemPrompt, String userPrompt,
                                          int requestMaxTokens, double temperature, boolean enableThinking) {
        String jsonPayload = buildChatJson(systemPrompt, userPrompt, requestMaxTokens, temperature, enableThinking);
        long backoffMs = INITIAL_BACKOFF_MS;

        for (int attempt = 1; attempt <= MAX_HTTP_RETRIES; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(serverUrl + "v1/chat/completions"))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofMinutes(15))
                        .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                        .build();

                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

                if (response.statusCode() == 200) {
                    return extractContentFromJson(response.body());
                }

                if (response.statusCode() == 400 && isContextLimitError(response.body())) {
                    throw new ContextLimitExceededException("LLM context limit exceeded (HTTP 400): " + response.body());
                }

                System.err.printf("%n[LlamaClient] HTTP %d on attempt %d/%d (%s).%n",
                        response.statusCode(), attempt, MAX_HTTP_RETRIES, response.body());

            } catch (ContextLimitExceededException e) {
                throw e;
            } catch (IOException e) {
                System.err.printf("%n[LlamaClient] Connection error on attempt %d/%d: %s%n",
                        attempt, MAX_HTTP_RETRIES, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for llama-server", e);
            } finally {
                clearLlamaCache(true);
            }

            if (attempt < MAX_HTTP_RETRIES) {
                System.out.printf("[LlamaClient] Waiting %d ms for single slot to free up before retry...%n", backoffMs);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Retry sleep interrupted", ie);
                }
                backoffMs = Math.min(backoffMs * 2, 16000);
            }
        }

        throw new RuntimeException("Failed to communicate with llama-server after " + MAX_HTTP_RETRIES + " attempts.");
    }

    private String buildChatJson(String systemPrompt, String userPrompt,
                                 int requestMaxTokens, double temperature, boolean enableThinking) {
        String sysEscaped = escapeJson(systemPrompt);
        String usrEscaped = escapeJson(userPrompt);

        return String.format(java.util.Locale.US, """
            {
              "model": "%s",
              "temperature": %.1f,
              "frequency_penalty": 0.8,
              "presence_penalty": 0.5,
              "max_tokens": %d,
              "chat_template_kwargs": {"enable_thinking": %s},
              "messages": [
                {"role": "system", "content": "%s"},
                {"role": "user", "content": "%s"}
              ]
            }
            """, modelName, temperature, requestMaxTokens, enableThinking ? "true" : "false", sysEscaped, usrEscaped);
    }

    private boolean isContextLimitError(String body) {
        if (body == null) return false;
        String lower = body.toLowerCase();
        return lower.contains("exceeds the available context size")
                || lower.contains("exceed_context_size")
                || lower.contains("context size")
                || lower.contains("n_ctx");
    }

    private String extractContentFromJson(String json) {
        System.out.println("\n=== RAW LLM JSON PAYLOAD ===");

        if (json.contains("\"finish_reason\":\"length\"") || json.contains("\"finish_reason\": \"length\"")) {
            throw new ContextLimitExceededException("LLM answer stopped because context/token limit was reached (finish_reason=length).");
        }

        if (json.length() > 1500) {
            System.out.println(json.substring(0, 750) + "\n...[TRUNCATED]...\n" + json.substring(json.length() - 750));
        } else {
            System.out.println(json);
        }
        System.out.println("============================\n");

        String search = "\"content\"";
        int startIdx = 0;
        String lastMatch = null;

        while (true) {
            int contentIdx = json.indexOf(search, startIdx);
            if (contentIdx == -1) break;

            int colonIdx = json.indexOf(':', contentIdx + search.length());
            if (colonIdx != -1) {
                int quoteIdx = json.indexOf('"', colonIdx);
                if (quoteIdx != -1) {
                    StringBuilder sb = new StringBuilder();
                    boolean escaped = false;
                    for (int i = quoteIdx + 1; i < json.length(); i++) {
                        char c = json.charAt(i);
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
            startIdx = contentIdx + search.length();
        }

        if (lastMatch != null) {
            return unescapeJson(lastMatch);
        }
        return "";
    }

    private String cleanSummaryOutput(String rawSummary, String signature) {
        if (rawSummary == null) rawSummary = "";
        String clean = rawSummary.replaceAll("(?s)<think>.*?</think>", "").trim();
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
                System.out.print("\n[System] Sending cache clear signal to llama-server to free RAM... ");
            }
            String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
            for (int slotId = 0; slotId < 8; slotId++) {
                sendSlotAction(base + "/slots/" + slotId + "?action=cancel", "POST");
                sendSlotAction(base + "/slots/" + slotId + "?action=erase", "POST");
                sendSlotAction(base + "/slots/" + slotId + "?action=clear", "DELETE");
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

    private void sendSlotAction(String url, String method) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(1));
            if ("POST".equals(method)) {
                b.POST(HttpRequest.BodyPublishers.noBody());
            } else {
                b.DELETE();
            }
            client.send(b.build(), HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignored) {}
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
                    default -> sb.append(next);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}