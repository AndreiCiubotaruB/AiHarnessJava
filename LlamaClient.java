import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LlamaClient implements SummarizerEngine.LlamaSummarizer {

    private static final int DEFAULT_MAX_TOKENS = 8192;
    private static final int MAX_HTTP_RETRIES = 6;
    private static final long INITIAL_BACKOFF_MS = 1000;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 15 * 60 * 1000;

    private final String serverUrl;
    private final String modelName;
    private int maxTokens;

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

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = Math.max(1, maxTokens);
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

    /**
     * Immediately aborts any in-flight streaming request (closing the TCP socket so llama-server
     * stops on the next token) and synchronously sends slot cancel/erase signals.
     */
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
        String raw = chatCompletionInternal(system, prompt, Math.min(2048, this.maxTokens), 0.0, false);
        return cleanSummaryOutput(raw, signature);
    }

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
        String cleaned = stripThinkBlocks(raw);
        return cleaned.isBlank() ? content : cleaned;
    }

    @Override
    public void clearCache() {
        clearLlamaCache(false);
    }

    public String chatCompletion(String systemPrompt, String userPrompt) {
        String raw = chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.1, true);
        return stripThinkBlocks(raw);
    }

    public String chatCompletionNoThink(String systemPrompt, String userPrompt) {
        String raw = chatCompletionInternal(systemPrompt, userPrompt, this.maxTokens, 0.0, false);
        return stripThinkBlocks(raw);
    }

    private String chatCompletionInternal(String systemPrompt, String userPrompt,
                                          int requestMaxTokens, double temperature, boolean enableThinking) {
        if (shuttingDown) {
            throw new UserCancelledException("JVM shutting down.");
        }
        cancelRequested = false;

        // Print the exact context sent to the LLM instead of the raw JSON response payload
        System.out.println("\n=== CONTEXT SENT TO LLM (enable_thinking=" + enableThinking + ", max_tokens=" + requestMaxTokens + ") ===");
        System.out.println("--- SYSTEM PROMPT ---");
        System.out.println(systemPrompt);
        System.out.println("--- USER CONTEXT ---");
        System.out.println(userPrompt);
        System.out.println("===========================================================================\n");

        String jsonPayload = buildChatJson(systemPrompt, userPrompt, requestMaxTokens, temperature, enableThinking, true);
        byte[] payloadBytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
        long backoffMs = INITIAL_BACKOFF_MS;

        Thread stopWatcher = startConsoleStopWatcher();

        try {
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
                        return readStreamingResponse(conn);
                    }

                    String errorBody = readStreamFully(conn.getErrorStream());
                    if (statusCode == 400 && isContextLimitError(errorBody)) {
                        throw new ContextLimitExceededException("LLM context limit exceeded (HTTP 400): " + errorBody);
                    }

                    System.err.printf("%n[LlamaClient] HTTP %d on attempt %d/%d (%s).%n",
                            statusCode, attempt, MAX_HTTP_RETRIES, errorBody);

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
        } finally {
            if (stopWatcher != null) {
                stopWatcher.interrupt();
            }
        }

        throw new RuntimeException("Failed to communicate with llama-server after " + MAX_HTTP_RETRIES + " attempts.");
    }

    /**
     * Reads SSE chunks from llama-server. Because streaming is active, disconnecting the socket
     * on Ctrl+C or typing 'stop' makes llama-server detect broken pipe on the very next token.
     */
    private String readStreamingResponse(HttpURLConnection conn) throws IOException {
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        boolean hitLengthLimit = false;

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
                if (deltaContent != null) {
                    contentBuilder.append(deltaContent);
                }

                String deltaReasoning = extractJsonStringField(data, "\"reasoning_content\"");
                if (deltaReasoning != null) {
                    reasoningBuilder.append(deltaReasoning);
                }
            }
        }

        if (hitLengthLimit) {
            throw new ContextLimitExceededException(
                    "LLM answer stopped because context/token limit was reached (finish_reason=length).");
        }

        return contentBuilder.toString();
    }

    /**
     * Allows the user to type 'stop' + Enter during any active LLM call to immediately
     * abort llama-server generation and trigger the stage revert flow cleanly.
     */
    private Thread startConsoleStopWatcher() {
        Thread watcher = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted() && !cancelRequested && !shuttingDown) {
                    if (System.in.available() > 0) {
                        StringBuilder line = new StringBuilder();
                        while (System.in.available() > 0) {
                            int b = System.in.read();
                            if (b == -1 || b == '\n') break;
                            if (b != '\r') line.append((char) b);
                        }
                        String cmd = line.toString().trim();
                        if (cmd.equalsIgnoreCase("stop") || cmd.equalsIgnoreCase("cancel")) {
                            System.out.println("\n[User Stop Requested] Sending stop signal to llama-server...");
                            cancelActiveTask();
                            return;
                        }
                    }
                    Thread.sleep(150);
                }
            } catch (Exception ignored) {
            }
        }, "console-stop-watcher");
        watcher.setDaemon(true);
        watcher.start();
        return watcher;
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

    private String buildChatJson(String systemPrompt, String userPrompt,
                                 int requestMaxTokens, double temperature,
                                 boolean enableThinking, boolean stream) {
        String sysEscaped = escapeJson(systemPrompt);
        String usrEscaped = escapeJson(userPrompt);

        return String.format(Locale.US, """
            {
              "model": "%s",
              "stream": %s,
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
            """, modelName, stream ? "true" : "false", temperature, requestMaxTokens,
                enableThinking ? "true" : "false", sysEscaped, usrEscaped);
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

    /**
     * Synchronously queries active slots and sends stop/erase signals (works when llama-server
     * is started with --slots, and completes reliably inside JVM shutdown hooks).
     */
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