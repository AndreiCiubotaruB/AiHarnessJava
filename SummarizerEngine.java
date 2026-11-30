import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

public class SummarizerEngine {

    private static final String SUMMARY_DIR = "SummarizedCS";
    private static final int MAX_CHARS_PER_CHUNK = 10000;
    private static final int MAX_CHARS_FOR_LLM_SLICE = 12000; 

    public interface LlamaSummarizer {
        String summarize(String signature, String prompt);
        void clearCache();
    }

    private final LlamaSummarizer llm;

    public SummarizerEngine(LlamaSummarizer llm) {
        this.llm = llm;
    }

    public void summarizeFolder(Path folderPath) throws IOException {
        Files.createDirectories(folderPath.resolve(SUMMARY_DIR));
        List<Path> csFiles;
        try (Stream<Path> paths = Files.list(folderPath)) {
            csFiles = paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".cs"))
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
        String outFileName = fileName.substring(0, fileName.length() - 3) + ".summary";
        Path outFile = outDir.resolve(outFileName);

        StringBuilder sb = new StringBuilder();
        sb.append("=== FILE: ").append(fileName)
          .append(" (Total Lines: ").append(parsedFile.totalLines()).append(") ===\n\n");

        // Top-level Enums (outside classes)
        for (CsStructuralParser.ParsedEnum e : parsedFile.topEnums()) {
            System.out.printf("  Found Top-Level Enum: %s [Lines %d-%d]%n", e.name(), e.startLine(), e.endLine());
            sb.append(String.format("[ENUM] %s [Lines %d-%d]\n", e.name(), e.startLine(), e.endLine()));
            for (String opt : e.options()) {
                sb.append("  - ").append(opt).append("\n");
            }
            sb.append("\n");
        }

        // Classes / Structs / Interfaces (including nested)
        for (CsStructuralParser.ParsedClass c : parsedFile.classes()) {
            renderClassSummary(sb, c, "");
        }

        Files.writeString(outFile, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private void renderClassSummary(StringBuilder sb, CsStructuralParser.ParsedClass c, String indent) {
        System.out.printf("%s  Found %s: %s [Lines %d-%d] (Vars: %d, Funcs: %d, Enums: %d)%n",
                indent, c.type(), c.name(), c.startLine(), c.endLine(),
                c.variables().size(), c.functions().size(), c.enums().size());

        // 1. Summarize all functions/getters bottom-up
        Map<String, String> funcSummaries = new LinkedHashMap<>();
        for (CsStructuralParser.ParsedFunction f : c.functions()) {
            String key = f.name() + "@" + f.startLine();
            String sum = generateFunctionSummary(f);
            funcSummaries.put(key, sum);
        }

        // 2. Summarize class using only aggregated member summaries
        String classSummary = generateClassSummary(c, funcSummaries);

        // 3. Write class header & 2-sentence summary
        sb.append(String.format("%s[%s] %s [Lines %d-%d]\n", indent, c.type(), c.name(), c.startLine(), c.endLine()));
        sb.append(indent).append("SUMMARY: ").append(classSummary).append("\n\n");

        // 4. Write Enums inside class
        for (CsStructuralParser.ParsedEnum e : c.enums()) {
            System.out.printf("%s    Found Enum: %s [Lines %d-%d]%n", indent, e.name(), e.startLine(), e.endLine());
            sb.append(String.format("%s  [ENUM] %s [Lines %d-%d]\n", indent, e.name(), e.startLine(), e.endLine()));
            for (String opt : e.options()) {
                sb.append(indent).append("    - ").append(opt).append("\n");
            }
            sb.append("\n");
        }

        // 5. Write PUBLIC / PROTECTED / PRIVATE sections
        appendVisibilitySection(sb, indent, "PUBLIC", CsStructuralParser.Visibility.PUBLIC, c, funcSummaries);
        appendVisibilitySection(sb, indent, "PROTECTED", CsStructuralParser.Visibility.PROTECTED, c, funcSummaries);
        appendVisibilitySection(sb, indent, "PRIVATE", CsStructuralParser.Visibility.PRIVATE, c, funcSummaries);

        // 6. Recurse into nested classes/structs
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
            sb.append(indent).append("    VARIABLES:\n");
            for (var v : vars) {
                sb.append(String.format("%s      - %s %s [Lines %d-%d]\n", indent, v.type(), v.name(), v.line(), v.line()));
            }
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

    /**
     * Ports all Zero-Token Bypasses from your Python script before falling back to the LLM.
     */
    private String generateFunctionSummary(CsStructuralParser.ParsedFunction f) {
        String sig = f.name() + "(" + f.params() + ")";

        // Strip all comments (#region, //, ///, /* */) upfront before any checks or LLM calls
        String contentClean = CsStructuralParser.stripCommentsAndRegions(f.rawBody());

        // 1A. Expression bodies (=>) not ending in '}'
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

        // 1B. Abstract / interface definitions (no body, ends with ';')
        if (bodyStart == -1 && contentClean.endsWith(";")) {
            System.out.printf("    -> [Abstract/No Body] %s [Lines %d-%d]%n", sig, f.startLine(), f.endLine());
            return "Method definition (no body).";
        }

        if (bodyStart != -1 && bodyStart < bodyEnd) {
            String innerNoComments = contentClean.substring(bodyStart + 1, bodyEnd).trim();

            // 1C. Empty body (including methods that only contained comments)
            if (innerNoComments.isEmpty()) {
                System.out.printf("    -> [Empty] %s [Lines %d-%d]%n", sig, f.startLine(), f.endLine());
                return "Empty method body.";
            }

            // 1D. Single-statement method (1 semicolon, no nested braces)
            long semiCount = innerNoComments.chars().filter(ch -> ch == ';').count();
            if (semiCount == 1 && innerNoComments.endsWith(";") && !innerNoComments.contains("{") && !innerNoComments.contains("}")) {
                String statement = innerNoComments.replaceAll("\\s+", " ").trim();
                System.out.printf("    -> [1-Line Statement] %s [Lines %d-%d]: %s%n", sig, f.startLine(), f.endLine(), statement);
                return statement;
            }
        }

        // 2. Multi-statement LLM Summarization (pure comment-free code)
        String preview = contentClean;
        boolean truncated = false;
        if (preview.length() > MAX_CHARS_FOR_LLM_SLICE) {
            preview = preview.substring(0, MAX_CHARS_FOR_LLM_SLICE) + "\n}";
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

    private boolean TrueOrFalse(boolean b) { return b; }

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
        if (overviewStr.length() > MAX_CHARS_FOR_LLM_SLICE) {
            overviewStr = overviewStr.substring(0, MAX_CHARS_FOR_LLM_SLICE) + "\n    // ... members truncated ...";
        }

        String classPseudoCode = c.type().toLowerCase() + " " + c.name() + " {\n" + overviewStr + "}";
        System.out.printf("    -> [LLM] Class Summary for %s [Lines %d-%d] (%d chars sent)... ",
                c.name(), c.startLine(), c.endLine(), classPseudoCode.length());

        String prompt = String.format(
                "Provide a maximum 2-sentence summary of the functionality and usage of this C# %s (%s) based on its members.\n```csharp\n%s\n```",
                c.type().toLowerCase(), c.name(), classPseudoCode
        );

        String summary = llm.summarize(c.type() + " " + c.name(), prompt);
        System.out.println("Done: " + summary);
        return summary;
    }

    public static List<String> chunkSummaryFile(Path summaryFile) throws IOException {
        List<String> lines = Files.readAllLines(summaryFile);
        List<String> chunks = new ArrayList<>();

        StringBuilder currentChunk = new StringBuilder();
        String fileHeader = lines.isEmpty() ? "" : lines.get(0) + "\n\n";
        currentChunk.append(fileHeader);

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (currentChunk.length() + line.length() > MAX_CHARS_PER_CHUNK &&
                !line.trim().startsWith("-") &&
                !line.trim().endsWith(":")) {

                chunks.add(currentChunk.toString().trim());
                currentChunk = new StringBuilder();
                currentChunk.append(fileHeader);
            }
            currentChunk.append(line).append("\n");
        }

        if (currentChunk.length() > fileHeader.length()) {
            chunks.add(currentChunk.toString().trim());
        }

        return chunks;
    }
}