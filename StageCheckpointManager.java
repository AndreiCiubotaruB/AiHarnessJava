import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

public class StageCheckpointManager {

    public static final String CURRENT_FILE_NAME = "stage_current.txt";

    public record CheckpointData(
            int stageNumber,
            String stageName,
            String spotSummary,
            String interruptReason,
            Map<String, String> state) {}

    private record LiveSnapshot(
            int stageNumber,
            String stageName,
            String spotSummary,
            Map<String, String> state) {}

    private final Path currentFile;
    private final Object ioLock = new Object();
    private final AtomicReference<LiveSnapshot> liveSnapshot = new AtomicReference<>();
    private final AtomicReference<CheckpointData> pendingResume = new AtomicReference<>();

    public StageCheckpointManager(Path stateDir) {
        this.currentFile = stateDir.resolve(CURRENT_FILE_NAME);
    }

    public Path getCurrentFilePath() {
        return currentFile;
    }

    public boolean hasSavedCurrent() {
        return Files.exists(currentFile);
    }

    public int getActiveStageNumber() {
        LiveSnapshot snap = liveSnapshot.get();
        return snap == null ? 0 : snap.stageNumber();
    }

    /**
     * Updates the in-memory live snapshot of the currently running stage.
     * Does NOT write to disk — disk persistence happens strictly on interruption.
     */
    public void updateLiveSnapshot(int stageNumber, String stageName, String spotSummary, Map<String, String> state) {
        Map<String, String> copy = (state == null)
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(state));
        liveSnapshot.set(new LiveSnapshot(
                stageNumber,
                stageName == null ? "" : stageName,
                spotSummary == null ? "" : spotSummary,
                copy));
    }

    /**
     * Flushes the latest in-memory live snapshot to HarnessState/stage_current.txt.
     * Safe to invoke from both catch blocks and the JVM forced-exit shutdown hook.
     */
    public boolean saveCurrentOnInterrupt(String interruptReason) {
        LiveSnapshot snap = liveSnapshot.get();
        if (snap == null) {
            return false;
        }
        synchronized (ioLock) {
            try {
                if (currentFile.getParent() != null) {
                    Files.createDirectories(currentFile.getParent());
                }
                StringBuilder sb = new StringBuilder();
                sb.append("STAGE_NUMBER=").append(snap.stageNumber()).append('\n');
                sb.append("STAGE_NAME=").append(sanitizeHeader(snap.stageName())).append('\n');
                sb.append("SPOT_SUMMARY=").append(sanitizeHeader(snap.spotSummary())).append('\n');
                sb.append("INTERRUPT_REASON=").append(sanitizeHeader(interruptReason)).append('\n');
                sb.append("---STATE---\n");
                for (var entry : snap.state().entrySet()) {
                    sb.append(entry.getKey()).append('=').append(encodeString(entry.getValue())).append('\n');
                }
                Files.writeString(currentFile, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                return true;
            } catch (IOException e) {
                System.err.println("[Checkpoint] Failed to write " + currentFile.getFileName() + ": " + e.getMessage());
                return false;
            }
        }
    }

    /**
     * Clears the in-memory live snapshot and deletes any stage_current.txt on disk.
     * Called when a stage completes normally, when changes are reverted, or when starting fresh.
     */
    public void clearActiveStage() {
        liveSnapshot.set(null);
        pendingResume.set(null);
        synchronized (ioLock) {
            try {
                Files.deleteIfExists(currentFile);
            } catch (IOException ignored) {
            }
        }
    }

    public void setPendingResume(CheckpointData data) {
        pendingResume.set(data);
    }

    public Optional<CheckpointData> consumePendingResumeForStage(int stageNumber) {
        CheckpointData data = pendingResume.get();
        if (data != null && data.stageNumber() == stageNumber && pendingResume.compareAndSet(data, null)) {
            return Optional.of(data);
        }
        return Optional.empty();
    }

    public Optional<CheckpointData> loadCurrent() {
        synchronized (ioLock) {
            if (!Files.exists(currentFile)) {
                return Optional.empty();
            }
            try {
                List<String> lines = Files.readAllLines(currentFile, StandardCharsets.UTF_8);
                int stageNumber = 0;
                String stageName = "";
                String spotSummary = "";
                String interruptReason = "";
                Map<String, String> state = new LinkedHashMap<>();
                boolean inState = false;

                for (String line : lines) {
                    if (!inState) {
                        if ("---STATE---".equals(line.trim())) {
                            inState = true;
                            continue;
                        }
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String k = line.substring(0, eq).trim();
                        String v = line.substring(eq + 1).trim();
                        switch (k) {
                            case "STAGE_NUMBER" -> {
                                try {
                                    stageNumber = Integer.parseInt(v);
                                } catch (NumberFormatException ignored) {
                                }
                            }
                            case "STAGE_NAME" -> stageName = v;
                            case "SPOT_SUMMARY" -> spotSummary = v;
                            case "INTERRUPT_REASON" -> interruptReason = v;
                            default -> { }
                        }
                    } else {
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String k = line.substring(0, eq);
                        String v = line.substring(eq + 1);
                        state.put(k, decodeString(v));
                    }
                }
                if (stageNumber <= 0) {
                    return Optional.empty();
                }
                return Optional.of(new CheckpointData(stageNumber, stageName, spotSummary, interruptReason, state));
            } catch (IOException e) {
                return Optional.empty();
            }
        }
    }

    // =========================================================================
    // LOSSLESS BASE64 SERIALIZATION HELPERS (ZERO DELIMITER COLLISIONS)
    // =========================================================================

    private static String sanitizeHeader(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\r\\n]+", " ").trim();
    }

    public static String encodeString(String value) {
        if (value == null) return "NULL";
        return "B64:" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeString(String encoded) {
        if (encoded == null || encoded.equals("NULL")) return null;
        if (encoded.startsWith("B64:")) {
            byte[] bytes = Base64.getDecoder().decode(encoded.substring(4));
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return encoded;
    }

    public static String encodeStringCollection(Collection<String> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            sb.append(encodeString(item)).append('\n');
        }
        return sb.toString();
    }

    public static List<String> decodeStringList(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isEmpty()) continue;
            out.add(decodeString(line));
        }
        return out;
    }

    public static String encodeIntCollection(Collection<Integer> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Integer i : items) {
            if (i == null) continue;
            if (!sb.isEmpty()) sb.append(',');
            sb.append(i);
        }
        return sb.toString();
    }

    public static Set<Integer> decodeIntSet(String raw) {
        Set<Integer> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return out;
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            try {
                out.add(Integer.parseInt(t));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static String encodeIntStringMap(Map<Integer, String> map) {
        if (map == null || map.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (var e : map.entrySet()) {
            sb.append(e.getKey()).append('=').append(encodeString(e.getValue())).append('\n');
        }
        return sb.toString();
    }

    public static Map<Integer, String> decodeIntStringMap(String raw) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            try {
                int k = Integer.parseInt(line.substring(0, eq).trim());
                out.put(k, decodeString(line.substring(eq + 1)));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static String encodeIntStringListMap(Map<Integer, List<String>> map) {
        if (map == null || map.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (var e : map.entrySet()) {
            sb.append(e.getKey()).append('=').append(encodeString(encodeStringCollection(e.getValue()))).append('\n');
        }
        return sb.toString();
    }

    public static Map<Integer, List<String>> decodeIntStringListMap(String raw) {
        Map<Integer, List<String>> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            try {
                int k = Integer.parseInt(line.substring(0, eq).trim());
                String inner = decodeString(line.substring(eq + 1));
                out.put(k, decodeStringList(inner));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static boolean parseBoolOrDefault(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return Boolean.parseBoolean(raw.trim());
    }
}