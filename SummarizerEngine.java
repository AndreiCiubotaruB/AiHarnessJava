import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class SummarizerEngine {

    private static final String SUMMARY_DIR = "SummarizedCS";
    private static final int DEFAULT_CHARS_PER_CHUNK = 10000;
    private static final int DEFAULT_CHARS_FOR_LLM_SLICE = 12000;

    private static final Pattern FILE_HEADER_PATTERN = Pattern.compile("^=== FILE:\\s*([^\\s(]+)");
    private static final Pattern TOP_CLASS_HEADER_PATTERN = Pattern.compile("^\\[(CLASS|STRUCT|RECORD|INTERFACE)\\]\\s+(\\S+)\\s+\\[Lines\\s+(\\d+)-(\\d+)\\]");
    private static final Pattern ANY_CLASS_HEADER_PATTERN = Pattern.compile("^\\s*\\[(CLASS|STRUCT|RECORD|INTERFACE)\\]\\s+(\\S+)\\s+\\[Lines\\s+(\\d+)-(\\d+)\\]");
    private static final Pattern TOP_ENUM_HEADER_PATTERN = Pattern.compile("^\\[ENUM\\]\\s+(\\S+)\\s+\\[Lines\\s+(\\d+)-(\\d+)\\]");

    public record ParsedSummaryClass(
            String type,
            String name,
            int startLine,
            int endLine,
            String summaryText,
            String headerAndSummary,
            String fullClassText,
            List<String> memberEntries,
            List<String> nestedSymbolNames) {}

    public interface LlamaSummarizer {
        String summarize(String signature, String prompt);
        void clearCache();
    }

    public record ParsedSummaryFile(
            String fileHeader,
            String sourceFileName,
            List<String> topEnumBlocks,
            List<String> topEnumNames,
            List<ParsedSummaryClass> classes) {}

    private final LlamaSummarizer llm;
    private int maxCharsForLlmSlice;

    public SummarizerEngine(LlamaSummarizer llm) {
        this(llm, DEFAULT_CHARS_FOR_LLM_SLICE);
    }

    public SummarizerEngine(LlamaSummarizer llm, int maxCharsForLlmSlice) {
        this.llm = llm;
        this.maxCharsForLlmSlice = Math.max(1, maxCharsForLlmSlice);
    }

    public void setMaxCharsForLlmSlice(int maxCharsForLlmSlice) {
        this.maxCharsForLlmSlice = Math.max(1, maxCharsForLlmSlice);
    }

    public void summarizeFolder(Path folderPath) throws IOException {
        Files.createDirectories(folderPath.resolve(SUMMARY_DIR));
        List<Path> csFiles;
        try (Stream<Path> paths = Files.list(folderPath)) {
            csFiles = paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".cs"))
                    .filter(p -> !p.toString().contains(SUMMARY_DIR))
                    .sorted()
                    .toList();
        }
        for (Path csFile : csFiles) {
            summarizeFileSafe(csFile);
        }
    }

    public void summarizeFileSafe(Path csFile) {
        try {
            System.out.println("\n========================================================");
            System.out.println("[Processing] " + csFile.getFileName());
            summarizeFile(csFile);
            System.out.println("[Done] Finished " + csFile.getFileName());
            llm.clearCache();
        } catch (Exception e) {
            System.err.println("Failed to summarize " + csFile.getFileName() + ": " + e.getMessage());
            e.printStackTrace();
        }
    }

    public void summarizeFile(Path csFile) throws IOException {
        CsStructuralParser.ParsedFile parsedFile = CsStructuralParser.parse(csFile);
        Path outDir = csFile.getParent().resolve(SUMMARY_DIR);
        Files.createDirectories(outDir);

        String fileName = csFile.getFileName().toString();
        int lastDot = fileName.lastIndexOf('.');
        String stem = (lastDot > 0) ? fileName.substring(0, lastDot) : fileName;
        String outFileName = stem + ".summary";
        Path outFile = outDir.resolve(outFileName);

        StringBuilder sb = new StringBuilder();
        sb.append("=== FILE: ").append(fileName)
          .append(" (Total Lines: ").append(parsedFile.totalLines()).append(") ===\n\n");

        for (CsStructuralParser.ParsedEnum e : parsedFile.topEnums()) {
            System.out.printf("  Found Top-Level Enum: %s [Lines %d-%d]%n", e.name(), e.startLine(), e.endLine());
            sb.append(String.format("[ENUM] %s [Lines %d-%d]\n", e.name(), e.startLine(), e.endLine()));
            for (String opt : e.options()) {
                sb.append("  - ").append(opt).append("\n");
            }
            sb.append("\n");
        }

        for (CsStructuralParser.ParsedClass c : parsedFile.classes()) {
            renderClassSummary(sb, c, "");
        }

        Files.writeString(outFile, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void renderClassSummary(StringBuilder sb, CsStructuralParser.ParsedClass c, String indent) {
        System.out.printf("%s  Found %s: %s [Lines %d-%d] (Vars: %d, Funcs: %d, Enums: %d)%n",
                indent, c.type(), c.name(), c.startLine(), c.endLine(),
                c.variables().size(), c.functions().size(), c.enums().size());

        Map<String, String> funcSummaries = new LinkedHashMap<>();
        for (CsStructuralParser.ParsedFunction f : c.functions()) {
            String key = f.name() + "@" + f.startLine();
            String sum = generateFunctionSummary(f);
            funcSummaries.put(key, sum);
        }

        String classSummary = generateClassSummary(c, funcSummaries);

        sb.append(String.format("%s[%s] %s [Lines %d-%d]\n", indent, c.type(), c.name(), c.startLine(), c.endLine()));
        sb.append(indent).append("SUMMARY: ").append(classSummary).append("\n\n");

        for (CsStructuralParser.ParsedEnum e : c.enums()) {
            System.out.printf("%s    Found Enum: %s [Lines %d-%d]%n", indent, e.name(), e.startLine(), e.endLine());
            sb.append(String.format("%s  [ENUM] %s [Lines %d-%d]\n", indent, e.name(), e.startLine(), e.endLine()));
            for (String opt : e.options()) {
                sb.append(indent).append("    - ").append(opt).append("\n");
            }
            sb.append("\n");
        }

        appendVisibilitySection(sb, indent, "PUBLIC", CsStructuralParser.Visibility.PUBLIC, c, funcSummaries);
        appendVisibilitySection(sb, indent, "PROTECTED", CsStructuralParser.Visibility.PROTECTED, c, funcSummaries);
        appendVisibilitySection(sb, indent, "PRIVATE", CsStructuralParser.Visibility.PRIVATE, c, funcSummaries);

        for (CsStructuralParser.ParsedClass nested : c.nestedClasses()) {
            renderClassSummary(sb, nested, indent + "  ");
        }
    }

    private void appendVisibilitySection(StringBuilder sb, String indent, String label,
                                         CsStructuralParser.Visibility vis,
                                         CsStructuralParser.ParsedClass c,
                                         Map<String, String> funcSummaries) {
        List<CsStructuralParser.ParsedVariable> vars = c.variables().stream().filter(v -> v.visibility() == vis).toList();
        List<CsStructuralParser.ParsedFunction> funcs = c.functions().stream().filter(f -> f.visibility() == vis).toList();

        if (vars.isEmpty() && funcs.isEmpty()) return;

        sb.append(indent).append("  [").append(label).append("]\n");
        if (!vars.isEmpty()) {
            String varList = vars.stream()
                    .map(v -> v.type() + " " + v.name() + " [Line " + v.line() + "]")
                    .collect(java.util.stream.Collectors.joining(", "));
            sb.append(indent).append("    VARIABLES: ").append(varList).append("\n");
        }
        if (!funcs.isEmpty()) {
            sb.append(indent).append("    FUNCTIONS:\n");
            for (var f : funcs) {
                String sum = funcSummaries.get(f.name() + "@" + f.startLine());
                sb.append(String.format("%s      - %s(%s) [Lines %d-%d]: %s\n",
                        indent, f.name(), f.params(), f.startLine(), f.endLine(), sum));
            }
        }
        sb.append("\n");
    }

    private String generateFunctionSummary(CsStructuralParser.ParsedFunction f) {
        String sig = f.name() + "(" + f.params() + ")";
        String contentClean = CsStructuralParser.stripCommentsAndRegions(f.rawBody());

        if (contentClean.contains("=>") && !contentClean.endsWith("}")) {
            String afterArrow = contentClean.substring(contentClean.indexOf("=>") + 2).trim();
            if (afterArrow.endsWith(";")) afterArrow = afterArrow.substring(0, afterArrow.length() - 1).trim();
            afterArrow = afterArrow.replaceAll("\\s+", " ");
            if (afterArrow.length() < 150) {
                System.out.printf("    -> [1-Line =>] %s [Lines %d-%d]: %s%n", sig, f.startLine(), f.endLine(), afterArrow);
                return afterArrow;
            }
        }

        int bodyStart = contentClean.indexOf('{');
        int bodyEnd = contentClean.lastIndexOf('}');

        if (bodyStart == -1 && contentClean.endsWith(";")) {
            System.out.printf("    -> [Abstract/No Body] %s [Lines %d-%d]%n", sig, f.startLine(), f.endLine());
            return "Method definition (no body).";
        }

        if (bodyStart != -1 && bodyStart < bodyEnd) {
            String innerNoComments = contentClean.substring(bodyStart + 1, bodyEnd).trim();

            if (innerNoComments.isEmpty()) {
                System.out.printf("    -> [Empty] %s [Lines %d-%d]%n", sig, f.startLine(), f.endLine());
                return "Empty method body.";
            }

            long semiCount = innerNoComments.chars().filter(ch -> ch == ';').count();
            if (semiCount == 1 && innerNoComments.endsWith(";") && !innerNoComments.contains("{") && !innerNoComments.contains("}")) {
                String statement = innerNoComments.replaceAll("\\s+", " ").trim();
                System.out.printf("    -> [1-Line Statement] %s [Lines %d-%d]: %s%n", sig, f.startLine(), f.endLine(), statement);
                return statement;
            }
        }

        String preview = contentClean;
        boolean truncated = false;
        if (preview.length() > maxCharsForLlmSlice) {
            preview = cutBeforeLineBoundary(preview, maxCharsForLlmSlice) + "\n}";
            truncated = true;
        }

        System.out.printf("    -> [LLM] Summarizing %s [Lines %d-%d] (%d chars sent)... ",
                sig, f.startLine(), f.endLine(), preview.length());

        String prompt = String.format(
                "Provide a 1-sentence summary of this C# block (%s).\n```csharp\n%s\n```",
                sig, preview
        );

        String summary = llm.summarize(sig, prompt);
        if (truncated) summary += " | truncated";
        System.out.println("Done: " + summary);
        return summary;
    }

    private String generateClassSummary(CsStructuralParser.ParsedClass c, Map<String, String> funcSummaries) {
        StringBuilder overview = new StringBuilder();
        for (var v : c.variables()) {
            overview.append("    ").append(v.type()).append(" ").append(v.name()).append("\n");
        }
        for (var e : c.enums()) {
            overview.append("    enum ").append(e.name()).append("\n");
        }
        for (var f : c.functions()) {
            String fSum = funcSummaries.get(f.name() + "@" + f.startLine());
            overview.append("    ").append(f.name()).append("(").append(f.params()).append(") // ").append(fSum).append("\n");
        }

        String overviewStr = overview.toString();
        if (overviewStr.length() > maxCharsForLlmSlice) {
            overviewStr = cutBeforeLineBoundary(overviewStr, maxCharsForLlmSlice) + "\n    // ... members truncated ...";
        }

        String classPseudoCode = c.type().toLowerCase(Locale.ROOT) + " " + c.name() + " {\n" + overviewStr + "}";
        System.out.printf("    -> [LLM] Class Summary for %s [Lines %d-%d] (%d chars sent)... ",
                c.name(), c.startLine(), c.endLine(), classPseudoCode.length());

        String prompt = String.format(
                "Provide a maximum 2-sentence summary of the functionality and usage of this C# %s (%s) based on its members.\n```csharp\n%s\n```",
                c.type().toLowerCase(Locale.ROOT), c.name(), classPseudoCode
        );

        String summary = llm.summarize(c.type() + " " + c.name(), prompt);
        System.out.println("Done: " + summary);
        return summary;
    }

    private static String cutBeforeLineBoundary(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        int lastNewline = text.lastIndexOf('\n', maxChars);
        String candidate = (lastNewline > 0) ? text.substring(0, lastNewline) : text.substring(0, maxChars);

        String[] lines = candidate.split("\\r?\\n");
        int depth = 0;
        int lastCleanLine = -1;
        for (int i = 0; i < lines.length; i++) {
            String masked = CsStructuralParser.maskCommentsAndStrings(lines[i]);
            for (int c = 0; c < masked.length(); c++) {
                if (masked.charAt(c) == '{') depth++;
                else if (masked.charAt(c) == '}') depth = Math.max(0, depth - 1);
            }
            String trimmed = lines[i].trim();
            if (depth <= 1 && (trimmed.equals("}") || trimmed.endsWith(";"))) {
                lastCleanLine = i;
            }
        }

        if (lastCleanLine > 0) {
            return String.join("\n", Arrays.copyOfRange(lines, 0, lastCleanLine + 1));
        }
        return candidate;
    }

    public static ParsedSummaryFile parseSummaryFile(Path summaryFile) throws IOException {
        List<String> lines = Files.readAllLines(summaryFile);
        String fileHeader = lines.isEmpty() ? "" : lines.get(0).trim();
        String sourceFileName = summaryFile.getFileName().toString().replaceAll("(?i)\\.summary$", ".cs");

        Matcher fm = FILE_HEADER_PATTERN.matcher(fileHeader);
        if (fm.find()) {
            sourceFileName = fm.group(1).trim();
        }

        List<String> topEnumBlocks = new ArrayList<>();
        List<String> topEnumNames = new ArrayList<>();
        List<ParsedSummaryClass> classes = new ArrayList<>();

        int i = 1;
        while (i < lines.size()) {
            String line = lines.get(i);
            Matcher cm = TOP_CLASS_HEADER_PATTERN.matcher(line);
            Matcher em = TOP_ENUM_HEADER_PATTERN.matcher(line);

            if (cm.find()) {
                String type = cm.group(1).trim();
                String name = cm.group(2).trim();
                int startLine = Integer.parseInt(cm.group(3));
                int endLine = Integer.parseInt(cm.group(4));

                StringBuilder fullBlock = new StringBuilder(line).append("\n");
                String summaryText = "";
                StringBuilder headerAndSum = new StringBuilder(line).append("\n");
                List<String> memberEntries = new ArrayList<>();
                List<String> nestedSymbols = new ArrayList<>();
                String currentVisLabel = "";
                String currentKindLabel = "";

                i++;
                if (i < lines.size() && lines.get(i).trim().startsWith("SUMMARY:")) {
                    String sumLine = lines.get(i);
                    summaryText = sumLine.trim().substring("SUMMARY:".length()).trim();
                    headerAndSum.append(sumLine).append("\n");
                    fullBlock.append(sumLine).append("\n");
                    i++;
                }

                while (i < lines.size()) {
                    String cur = lines.get(i);
                    // Stop ONLY at another unindented top-level class/struct/interface or top-level enum
                    if (TOP_CLASS_HEADER_PATTERN.matcher(cur).find() || TOP_ENUM_HEADER_PATTERN.matcher(cur).find()) {
                        break;
                    }

                    fullBlock.append(cur).append("\n");
                    String trimmed = cur.trim();

                    // Nested class/struct/record/interface inside this top-level class:
                    // capture the entire nested block as one atomic member entry so it is never split mid-struct
                    Matcher nestedClsMatch = ANY_CLASS_HEADER_PATTERN.matcher(cur);
                    if (cur.startsWith(" ") && nestedClsMatch.find()) {
                        int baseIndent = cur.indexOf('[');
                        nestedSymbols.add(nestedClsMatch.group(2).trim());
                        StringBuilder nestedBlock = new StringBuilder(cur).append("\n");
                        while (i + 1 < lines.size()) {
                            String next = lines.get(i + 1);
                            if (TOP_CLASS_HEADER_PATTERN.matcher(next).find() || TOP_ENUM_HEADER_PATTERN.matcher(next).find()) {
                                break;
                            }
                            if (!next.isBlank()) {
                                int nextIndent = 0;
                                while (nextIndent < next.length() && next.charAt(nextIndent) == ' ') nextIndent++;
                                if (nextIndent <= baseIndent) {
                                    break;
                                }
                            }
                            i++;
                            fullBlock.append(lines.get(i)).append("\n");
                            nestedBlock.append(lines.get(i)).append("\n");
                        }
                        memberEntries.add(nestedBlock.toString().trim());
                    } else if (trimmed.equals("[PUBLIC]") || trimmed.equals("[PROTECTED]") || trimmed.equals("[PRIVATE]")) {
                        currentVisLabel = trimmed;
                    } else if (trimmed.startsWith("VARIABLES:")) {
                        String varEntry = currentVisLabel.isEmpty() ? trimmed : (currentVisLabel + " " + trimmed);
                        memberEntries.add(varEntry);
                    } else if (trimmed.equals("FUNCTIONS:")) {
                        currentKindLabel = trimmed;
                    } else if (trimmed.startsWith("[ENUM]")) {
                        Matcher nestedEnumMatch = Pattern.compile("\\[ENUM\\]\\s+(\\S+)").matcher(trimmed);
                        if (nestedEnumMatch.find()) {
                            nestedSymbols.add(nestedEnumMatch.group(1).trim());
                        }
                        StringBuilder nestedEnum = new StringBuilder(cur).append("\n");
                        while (i + 1 < lines.size() && lines.get(i + 1).trim().startsWith("- ")) {
                            i++;
                            fullBlock.append(lines.get(i)).append("\n");
                            nestedEnum.append(lines.get(i)).append("\n");
                        }
                        memberEntries.add(nestedEnum.toString().trim());
                    } else if (trimmed.startsWith("- ")) {
                        String prefix = (!currentVisLabel.isEmpty() && !currentKindLabel.isEmpty())
                                ? (currentVisLabel + " " + currentKindLabel + " ")
                                : "";
                        memberEntries.add(prefix + trimmed);
                    }
                    i++;
                }

                classes.add(new ParsedSummaryClass(
                        type, name, startLine, endLine,
                        summaryText,
                        headerAndSum.toString().trim(),
                        fullBlock.toString().trim(),
                        memberEntries,
                        nestedSymbols
                ));
            } else if (em.find()) {
                topEnumNames.add(em.group(1).trim());
                StringBuilder enumBlock = new StringBuilder(line).append("\n");
                i++;
                while (i < lines.size() && lines.get(i).trim().startsWith("- ")) {
                    enumBlock.append(lines.get(i)).append("\n");
                    i++;
                }
                topEnumBlocks.add(enumBlock.toString().trim());
            } else {
                i++;
            }
        }

        return new ParsedSummaryFile(fileHeader, sourceFileName, topEnumBlocks, topEnumNames, classes);
    }

    /**
     * Packs ONLY the non-summary member elements (variables, functions, enums, nested types)
     * of all flagged classes into chunks up to maxChars—omitting the already-evaluated SUMMARY:
     * paragraph and batching multiple classes together instead of sending one class at a time.
     */
    public static List<String> chunkFlaggedClassesMembersOnly(
            String fileHeader,
            List<ParsedSummaryClass> flaggedClasses,
            int maxChars) {

        int limit = Math.max(1, maxChars);
        List<String> chunks = new ArrayList<>();
        String filePrefix = fileHeader + "\n\n";
        StringBuilder current = new StringBuilder(filePrefix);

        for (ParsedSummaryClass cls : flaggedClasses) {
            if (cls.memberEntries().isEmpty()) {
                continue;
            }
            
            String classTag = String.format("[%s] %s [Lines %d-%d]\n",
                    cls.type(), cls.name(), cls.startLine(), cls.endLine());

            if (current.length() + classTag.length() > limit && current.length() > filePrefix.length()) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(filePrefix);
            }
            current.append(classTag);

            for (String entry : cls.memberEntries()) {
                if (entry.contains("VARIABLES: ") && filePrefix.length() + classTag.length() + entry.length() + 1 > limit) {
                    int colonIdx = entry.indexOf("VARIABLES: ") + "VARIABLES: ".length();
                    String varHeader = entry.substring(0, colonIdx);
                    String[] varItems = entry.substring(colonIdx).split(",\\s*");
                    StringBuilder varLine = new StringBuilder(varHeader);
                    for (int vIdx = 0; vIdx < varItems.length; vIdx++) {
                        String token = (vIdx == 0 ? "" : ", ") + varItems[vIdx];
                        if (current.length() + varLine.length() + token.length() + 1 > limit
                                && varLine.length() > varHeader.length()) {
                            current.append(varLine).append("\n");
                            chunks.add(current.toString().trim());
                            current = new StringBuilder(filePrefix).append(classTag);
                            varLine = new StringBuilder(varHeader).append(varItems[vIdx]);
                        } else {
                            varLine.append(token);
                        }
                    }
                    if (varLine.length() > varHeader.length()) {
                        current.append(varLine).append("\n");
                    }
                    continue;
                }

                String entryLine = entry + "\n";
                if (current.length() + entryLine.length() > limit && current.length() > filePrefix.length() + classTag.length()) {
                    chunks.add(current.toString().trim());
                    current = new StringBuilder(filePrefix).append(classTag);
                }
                current.append(entryLine);
            }
            current.append("\n");
        }

        if (current.length() > filePrefix.length()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    /**
     * Chunks a single class's member list cleanly at member boundaries, repeating the file header
     * and class summary on every chunk so context is never broken mid-member.
     * If the entire class fits within maxChars, returns it as a single chunk.
     */
    public static List<String> chunkClassMembersByBoundary(
            String fileHeader,
            ParsedSummaryClass cls,
            int maxChars) {

        int limit = Math.max(1, maxChars);
        String fullWithHeader = fileHeader + "\n\n" + cls.fullClassText();
        if (fullWithHeader.length() <= limit) {
            return List.of(fullWithHeader.trim());
        }

        String prefix = fileHeader + "\n\n" + cls.headerAndSummary() + "\n";
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder(prefix);

        for (String entry : cls.memberEntries()) {
            if (current.length() + entry.length() + 1 > limit && current.length() > prefix.length()) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(prefix);
            }
            current.append(entry).append("\n");
        }

        if (current.length() > prefix.length() || chunks.isEmpty()) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    public static List<String> chunkSummaryFile(Path summaryFile) throws IOException {
        return chunkSummaryFile(summaryFile, DEFAULT_CHARS_PER_CHUNK);
    }

    /**
     * Boundary-aware summary chunker: never splits mid-member or separates a class header
     * from its SUMMARY. If the entire file fits within maxCharsPerChunk, returns it whole.
     */
    public static List<String> chunkSummaryFile(Path summaryFile, int maxCharsPerChunk) throws IOException {
        int limit = Math.max(1, maxCharsPerChunk);
        String fullText = Files.readString(summaryFile).trim();
        if (fullText.length() <= limit) {
            return List.of(fullText);
        }

        ParsedSummaryFile parsed = parseSummaryFile(summaryFile);
        List<String> chunks = new ArrayList<>();
        String filePrefix = parsed.fileHeader() + "\n\n";
        StringBuilder current = new StringBuilder(filePrefix);

        for (String enumBlock : parsed.topEnumBlocks()) {
            if (current.length() + enumBlock.length() + 2 > limit && current.length() > filePrefix.length()) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(filePrefix);
            }
            current.append(enumBlock).append("\n\n");
        }

        for (ParsedSummaryClass cls : parsed.classes()) {
            String block = cls.fullClassText();
            if (filePrefix.length() + block.length() <= limit) {
                if (current.length() + block.length() + 2 > limit && current.length() > filePrefix.length()) {
                    chunks.add(current.toString().trim());
                    current = new StringBuilder(filePrefix);
                }
                current.append(block).append("\n\n");
            } else {
                if (current.length() > filePrefix.length()) {
                    chunks.add(current.toString().trim());
                    current = new StringBuilder(filePrefix);
                }
                chunks.addAll(chunkClassMembersByBoundary(parsed.fileHeader(), cls, limit));
            }
        }

        if (current.length() > filePrefix.length()) {
            chunks.add(current.toString().trim());
        }
        return chunks.isEmpty() ? List.of(fullText) : chunks;
    }
}