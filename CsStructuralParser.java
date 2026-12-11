import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CsStructuralParser {

    public enum Visibility { PUBLIC, PROTECTED, PRIVATE }

    public record ParsedVariable(Visibility visibility, String type, String name, int line) {}
    public record ParsedFunction(Visibility visibility, String kind, String name, String params,
                                 int startLine, int endLine, String rawBody, String xmlDoc) {}
    public record ParsedEnum(Visibility visibility, String name, int startLine, int endLine, List<String> options) {}
    public record ParsedClass(Visibility visibility, String type, String name, int startLine, int endLine,
                              String rawBody, String xmlDoc,
                              List<ParsedVariable> variables, List<ParsedFunction> functions,
                              List<ParsedEnum> enums, List<ParsedClass> nestedClasses) {}
    public record ParsedFile(List<ParsedClass> classes, List<ParsedEnum> topEnums, int totalLines) {}

    private record StatementSlice(int startOffset, int endOffset, String termKind) {}

    private static final Pattern CLASS_HEADER_PATTERN = Pattern.compile(
            "\\b(?<mods>(?:(?:public|private|protected|internal|static|abstract|sealed|partial|readonly|unsafe|new)\\s+)*)" +
            "(?<kind>class|struct|record|interface)\\s+(?<name>[A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern ENUM_HEADER_PATTERN = Pattern.compile(
            "\\b(?<mods>(?:(?:public|private|protected|internal|new)\\s+)*)enum\\s+(?<name>[A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern FUNC_DECL_PATTERN = Pattern.compile(
            "\\b(?<mods>(?:(?:public|private|protected|internal|static|virtual|override|abstract|async|extern|unsafe|new|sealed|partial)\\s+)*)" +
            "(?<retAndName>[A-Za-z_~][A-Za-z0-9_<>,.\\[\\]?\\s]*?)\\s*\\((?<params>.*)\\)$",
            Pattern.DOTALL
    );
    private static final Pattern PROP_DECL_PATTERN = Pattern.compile(
            "\\b(?<mods>(?:(?:public|private|protected|internal|static|virtual|override|abstract|new|required)\\s+)*)" +
            "(?<typeAndName>[A-Za-z_][A-Za-z0-9_<>,.\\[\\]?\\s]+)$"
    );
    private static final Pattern AUTO_PROP_BODY_PATTERN = Pattern.compile(
            "^\\{\\s*(?:(?:public|private|protected|internal)?\\s*(?:get|set|init)\\s*;\\s*)+\\}$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );
    private static final Pattern FIELD_DECL_PATTERN = Pattern.compile(
            "\\b(?<mods>(?:(?:public|private|protected|internal|static|readonly|const|volatile|new|event)\\s+)*)" +
            "(?<type>[A-Za-z_][A-Za-z0-9_<>,.\\[\\]?]*?)\\s+" +
            "(?<vars>[A-Za-z_][A-Za-z0-9_]*(?:\\s*=[^;]+)?(?:\\s*,\\s*[A-Za-z_][A-Za-z0-9_]*(?:\\s*=[^;]+)?)*)$",
            Pattern.DOTALL
    );

    public static ParsedFile parse(Path filePath) throws IOException {
        String rawCode = Files.readString(filePath);
        if (rawCode.startsWith("\uFEFF")) {
            rawCode = rawCode.substring(1); // Strip UTF-8 BOM if present
        }
        String maskedCode = maskCommentsAndStrings(rawCode);
        List<String> rawLines = Arrays.asList(rawCode.split("\\r?\\n", -1));

        List<ParsedClass> topClasses = new ArrayList<>();
        List<ParsedEnum> topEnums = new ArrayList<>();

        walkScope(rawCode, maskedCode, rawLines, 0, rawCode.length(), topClasses, topEnums);
        return new ParsedFile(topClasses, topEnums, rawLines.size());
    }

    /**
     * Exact port of Python's mask_comments_and_strings: replaces comments, preprocessor directives,
     * and strings with spaces while strictly preserving character offsets and '\n' newlines.
     */
    public static String maskCommentsAndStrings(String code) {
        char[] result = code.toCharArray();
        int i = 0;
        int n = result.length;

        while (i < n) {
            char c = code.charAt(i);
            char next = (i + 1 < n) ? code.charAt(i + 1) : '\0';
            char next2 = (i + 2 < n) ? code.charAt(i + 2) : '\0';

            if (c == '#') {
                while (i < n && code.charAt(i) != '\n') {
                    if (code.charAt(i) != '\r') result[i] = ' ';
                    i++;
                }
            } else if (c == '/' && next == '/') {
                while (i < n && code.charAt(i) != '\n') {
                    if (code.charAt(i) != '\r') result[i] = ' ';
                    i++;
                }
            } else if (c == '/' && next == '*') {
                result[i] = ' ';
                result[i + 1] = ' ';
                i += 2;
                while (i < n && !(code.charAt(i) == '*' && (i + 1 < n && code.charAt(i + 1) == '/'))) {
                    if (code.charAt(i) != '\n' && code.charAt(i) != '\r') result[i] = ' ';
                    i++;
                }
                if (i + 1 < n) {
                    result[i] = ' ';
                    result[i + 1] = ' ';
                    i += 2;
                }
            } else if ((c == '@' && next == '"') || ((c == '@' && next == '$' || c == '$' && next == '@') && next2 == '"')) {
                if (c == '@' && next == '"') {
                    result[i] = ' ';
                    result[i + 1] = ' ';
                    i += 2;
                } else {
                    result[i] = ' ';
                    result[i + 1] = ' ';
                    result[i + 2] = ' ';
                    i += 3;
                }
                while (i < n) {
                    if (code.charAt(i) == '"' && (i + 1 < n && code.charAt(i + 1) == '"')) {
                        result[i] = ' ';
                        result[i + 1] = ' ';
                        i += 2;
                    } else if (code.charAt(i) == '"') {
                        result[i] = ' ';
                        i++;
                        break;
                    } else {
                        if (code.charAt(i) != '\n' && code.charAt(i) != '\r') result[i] = ' ';
                        i++;
                    }
                }
            } else if (c == '"' || c == '\'') {
                char quote = c;
                result[i] = ' ';
                i++;
                while (i < n && code.charAt(i) != quote) {
                    if (code.charAt(i) == '\\' && i + 1 < n) {
                        if (code.charAt(i) != '\n' && code.charAt(i) != '\r') result[i] = ' ';
                        if (code.charAt(i + 1) != '\n' && code.charAt(i + 1) != '\r') result[i + 1] = ' ';
                        i += 2;
                    } else {
                        if (code.charAt(i) != '\n' && code.charAt(i) != '\r') result[i] = ' ';
                        i++;
                    }
                }
                if (i < n) {
                    result[i] = ' ';
                    i++;
                }
            } else {
                i++;
            }
        }
        return new String(result);
    }

    private static void walkScope(String rawCode, String maskedCode, List<String> rawLines,
                                  int startOff, int endOff,
                                  List<ParsedClass> outClasses, List<ParsedEnum> outEnums) {
        List<StatementSlice> blocks = splitTopLevelStatements(maskedCode, startOff, endOff);
        for (StatementSlice block : blocks) {
            int bStart = block.startOffset();
            int bEnd = block.endOffset();
            while (bStart < bEnd && Character.isWhitespace(rawCode.charAt(bStart))) bStart++;
            if (bStart >= bEnd || !block.termKind().equals("{}")) continue;

            int bPos = maskedCode.indexOf('{', bStart);
            if (bPos == -1 || bPos >= bEnd) continue;

            String headerClean = cleanDeclaration(rawCode.substring(bStart, bPos));

            if (headerClean.matches("(?s).*\\bnamespace\\s+.*")) {
                walkScope(rawCode, maskedCode, rawLines, bPos + 1, bEnd - 1, outClasses, outEnums);
            } else if (CLASS_HEADER_PATTERN.matcher(headerClean).find()) {
                ParsedClass pc = parseClassOrStruct(rawCode, maskedCode, rawLines, bStart, bEnd);
                if (pc != null) outClasses.add(pc);
            } else {
                Matcher em = ENUM_HEADER_PATTERN.matcher(headerClean);
                if (em.find()) {
                    outEnums.add(new ParsedEnum(
                            extractPrivacy(em.group("mods"), Visibility.PRIVATE),
                            em.group("name"),
                            offsetToLine(rawCode, bStart),
                            offsetToLine(rawCode, bEnd - 1),
                            parseEnumValues(rawCode.substring(bPos, bEnd))
                    ));
                }
            }
        }
    }

    private static ParsedClass parseClassOrStruct(String rawCode, String maskedCode, List<String> rawLines,
                                                  int headerStart, int blockEnd) {
        int openBrace = maskedCode.indexOf('{', headerStart);
        if (openBrace == -1 || openBrace >= blockEnd) return null;

        String headerClean = cleanDeclaration(rawCode.substring(headerStart, openBrace));
        Matcher m = CLASS_HEADER_PATTERN.matcher(headerClean);
        if (!m.find()) return null;

        String kind = m.group("kind").toUpperCase();
        Visibility defaultPriv = kind.equals("INTERFACE") ? Visibility.PUBLIC : Visibility.PRIVATE;
        Visibility clsPriv = extractPrivacy(m.group("mods"), Visibility.PRIVATE);
        String name = m.group("name").trim();

        int startLine = offsetToLine(rawCode, headerStart);
        int endLine = offsetToLine(rawCode, blockEnd - 1);
        String xmlDoc = extractXmlDoc(rawLines, startLine);

        List<ParsedVariable> variables = new ArrayList<>();
        List<ParsedFunction> functions = new ArrayList<>();
        List<ParsedEnum> enums = new ArrayList<>();
        List<ParsedClass> nestedClasses = new ArrayList<>();

        int innerStart = openBrace + 1;
        int innerEnd = blockEnd - 1;
        List<StatementSlice> members = splitTopLevelStatements(maskedCode, innerStart, innerEnd);

        for (StatementSlice member : members) {
            int mStart = member.startOffset();
            int mEnd = member.endOffset();
            while (mStart < mEnd && Character.isWhitespace(rawCode.charAt(mStart))) mStart++;
            if (mStart >= mEnd) continue;

            String memberRaw = rawCode.substring(mStart, mEnd);
            String memberMasked = maskedCode.substring(mStart, mEnd);
            int mStartLine = offsetToLine(rawCode, mStart);
            int mEndLine = offsetToLine(rawCode, mEnd - 1);

            if (member.termKind().equals("{}")) {
                int bPos = memberMasked.indexOf('{');
                if (bPos == -1) continue;
                String declClean = cleanDeclaration(memberRaw.substring(0, bPos));

                // 1. Nested Class / Struct / Record / Interface
                if (CLASS_HEADER_PATTERN.matcher(declClean).find()) {
                    ParsedClass nested = parseClassOrStruct(rawCode, maskedCode, rawLines, mStart, mEnd);
                    if (nested != null) nestedClasses.add(nested);
                    continue;
                }

                // 2. Nested Enum
                Matcher enumMatch = ENUM_HEADER_PATTERN.matcher(declClean);
                if (enumMatch.find()) {
                    enums.add(new ParsedEnum(
                            extractPrivacy(enumMatch.group("mods"), defaultPriv),
                            enumMatch.group("name"),
                            mStartLine, mEndLine,
                            parseEnumValues(memberRaw.substring(bPos))
                    ));
                    continue;
                }

                // 3. Method / Constructor with {...}
                if (declClean.contains("(") && declClean.contains(")")) {
                    Matcher fnMatch = FUNC_DECL_PATTERN.matcher(declClean);
                    if (fnMatch.find()) {
                        Visibility fPriv = extractPrivacy(fnMatch.group("mods"), defaultPriv);
                        String fName = fnMatch.group("retAndName").trim();
                        String fParams = fnMatch.group("params").trim();
                        String fXml = extractXmlDoc(rawLines, mStartLine);
                        functions.add(new ParsedFunction(fPriv, "function", fName, fParams, mStartLine, mEndLine, memberRaw, fXml));
                    }
                } else {
                    // 4. Property or Indexer with {...}
                    Matcher propMatch = PROP_DECL_PATTERN.matcher(declClean);
                    if (propMatch.find()) {
                        Visibility pPriv = extractPrivacy(propMatch.group("mods"), defaultPriv);
                        String typeAndName = propMatch.group("typeAndName").trim();
                        String bodyText = memberRaw.substring(bPos).trim();

                        if (AUTO_PROP_BODY_PATTERN.matcher(bodyText).matches()) {
                            int lastSpace = typeAndName.lastIndexOf(' ');
                            String vType = (lastSpace != -1) ? typeAndName.substring(0, lastSpace).trim() : "property";
                            String vName = (lastSpace != -1) ? typeAndName.substring(lastSpace + 1).trim() : typeAndName;
                            variables.add(new ParsedVariable(pPriv, vType, vName + " { get; set; }", mStartLine));
                        } else {
                            String pXml = extractXmlDoc(rawLines, mStartLine);
                            functions.add(new ParsedFunction(pPriv, "getter/property", typeAndName, "", mStartLine, mEndLine, memberRaw, pXml));
                        }
                    }
                }
            } else if (member.termKind().equals(";")) {
                String stmtClean = cleanDeclaration(memberRaw);
                if (stmtClean.endsWith(";")) {
                    stmtClean = stmtClean.substring(0, stmtClean.length() - 1).trim();
                }

                // 1. Expression-bodied method or property (=>)
                if (stmtClean.contains("=>") && !stmtClean.matches(".*=[^>]+\\b=>.*")) {
                    String lhs = stmtClean.split("=>", 2)[0].trim();
                    Visibility priv = extractPrivacy(lhs, defaultPriv);
                    String mXml = extractXmlDoc(rawLines, mStartLine);
                    if (lhs.contains("(") && lhs.contains(")")) {
                        int openParen = lhs.indexOf('(');
                        int closeParen = lhs.lastIndexOf(')');
                        String sigPart = lhs.substring(0, openParen).replaceAll("^(?:(?:public|private|protected|internal|static|virtual|override|async|new)\\s+)*", "").trim();
                        String paramsPart = (closeParen > openParen) ? lhs.substring(openParen + 1, closeParen).trim() : "";
                        functions.add(new ParsedFunction(priv, "function (=>)", sigPart, paramsPart, mStartLine, mEndLine, memberRaw, mXml));
                    } else {
                        String sigClean = lhs.replaceAll("^(?:(?:public|private|protected|internal|static|virtual|override|new)\\s+)*", "").trim();
                        functions.add(new ParsedFunction(priv, "getter (=>)", sigClean, "", mStartLine, mEndLine, memberRaw, mXml));
                    }
                    continue;
                }

                // 2. Abstract / Interface method definition ending with ';'
                if (stmtClean.contains("(") && stmtClean.contains(")") && !stmtClean.startsWith("delegate ")) {
                    Matcher fnMatch = FUNC_DECL_PATTERN.matcher(stmtClean);
                    if (fnMatch.find()) {
                        Visibility fPriv = extractPrivacy(fnMatch.group("mods"), defaultPriv);
                        functions.add(new ParsedFunction(fPriv, "abstract/interface", fnMatch.group("retAndName").trim(),
                                fnMatch.group("params").trim(), mStartLine, mEndLine, memberRaw, extractXmlDoc(rawLines, mStartLine)));
                        continue;
                    }
                }

                // 3. Standard field / variable
                Matcher fieldMatch = FIELD_DECL_PATTERN.matcher(stmtClean);
                if (fieldMatch.find()) {
                    Visibility fPriv = extractPrivacy(fieldMatch.group("mods"), defaultPriv);
                    variables.add(new ParsedVariable(fPriv, fieldMatch.group("type").trim(), fieldMatch.group("vars").trim(), mStartLine));
                }
            }
        }

        return new ParsedClass(clsPriv, kind, name, startLine, endLine,
                rawCode.substring(headerStart, blockEnd), xmlDoc,
                variables, functions, enums, nestedClasses);
    }

    private static List<StatementSlice> splitTopLevelStatements(String maskedCode, int startOff, int endOff) {
        List<StatementSlice> items = new ArrayList<>();
        int stmtStart = startOff;
        int parenDepth = 0;

        for (int i = startOff; i < endOff; i++) {
            char ch = maskedCode.charAt(i);
            if (ch == '(') {
                parenDepth++;
            } else if (ch == ')') {
                parenDepth = Math.max(0, parenDepth - 1);
            } else if (ch == ';' && parenDepth == 0) {
                items.add(new StatementSlice(stmtStart, i + 1, ";"));
                stmtStart = i + 1;
            } else if (ch == '{' && parenDepth == 0) {
                int closeBrace = findMatchingBrace(maskedCode, i, endOff);
                items.add(new StatementSlice(stmtStart, closeBrace + 1, "{}"));
                stmtStart = closeBrace + 1;
                i = closeBrace;
            }
        }
        return items;
    }

    private static int findMatchingBrace(String masked, int openPos, int maxEnd) {
        int depth = 0;
        for (int i = openPos; i < maxEnd; i++) {
            char c = masked.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return maxEnd - 1;
    }

    private static String cleanDeclaration(String rawStr) {
        String noPreproc = rawStr.replaceAll("(?m)^\\s*#.*$", "");
        String noLineComments = noPreproc.replaceAll("(?m)//.*$", "");
        String noBlockComments = noLineComments.replaceAll("(?s)/\\*.*?\\*/", "");

        StringBuilder result = new StringBuilder();
        int i = 0, n = noBlockComments.length();
        boolean inString = false;
        while (i < n) {
            char ch = noBlockComments.charAt(i);
            if (ch == '"' && (i == 0 || noBlockComments.charAt(i - 1) != '\\')) {
                inString = !inString;
                result.append(ch);
                i++;
            } else if (ch == '[' && !inString) {
                // Distinguish C# [Attribute] from array types like int[] or string[,]
                String sub = noBlockComments.substring(i);
                if (sub.matches("^(?s)\\[[,\\s]*\\].*")) {
                    int closeIdx = noBlockComments.indexOf(']', i);
                    result.append(noBlockComments, i, closeIdx + 1);
                    i = closeIdx + 1;
                } else {
                    int depth = 1;
                    i++;
                    while (i < n && depth > 0) {
                        char c2 = noBlockComments.charAt(i);
                        if (c2 == '"' && noBlockComments.charAt(i - 1) != '\\') inString = !inString;
                        else if (c2 == '[' && !inString) depth++;
                        else if (c2 == ']' && !inString) depth--;
                        i++;
                    }
                }
            } else {
                result.append(ch);
                i++;
            }
        }
        return result.toString().trim().replaceAll("\\s+", " ");
    }

    private static List<String> parseEnumValues(String rawBody) {
        String inner = rawBody.trim();
        if (inner.startsWith("{") && inner.endsWith("}")) {
            inner = inner.substring(1, inner.length() - 1);
        }
        inner = inner.replaceAll("(?m)//.*$", "").replaceAll("(?s)/\\*.*?\\*/", "");
        List<String> values = new ArrayList<>();
        for (String part : inner.split(",")) {
            String cleaned = part.trim().replaceAll("\\s+", " ").replaceAll("^\\[.*?\\]\\s*", "");
            if (!cleaned.isEmpty()) values.add(cleaned);
        }
        return values;
    }

    private static Visibility extractPrivacy(String modifiersStr, Visibility defaultVis) {
        if (modifiersStr == null || modifiersStr.isBlank()) return defaultVis;
        Set<String> mods = new HashSet<>(Arrays.asList(modifiersStr.trim().split("\\s+")));
        if (mods.contains("public")) return Visibility.PUBLIC;
        if (mods.contains("protected")) return Visibility.PROTECTED;
        return Visibility.PRIVATE;
    }

    private static String extractXmlDoc(List<String> rawLines, int startLine) {
        return null; // Always ignore XML documentation comments
    }

    /**
     * Strips all // line comments, /* block comments * /, and #region/#pragma directives
     * while preserving '//' or '/*' inside C# string/char literals, then collapses blank lines.
     */
    public static String stripCommentsAndRegions(String code) {
        StringBuilder sb = new StringBuilder(code.length());
        int i = 0, n = code.length();

        while (i < n) {
            char c = code.charAt(i);
            char next = (i + 1 < n) ? code.charAt(i + 1) : '\0';
            char next2 = (i + 2 < n) ? code.charAt(i + 2) : '\0';

            // 1. Preprocessor directives (#region, #endregion, #pragma, etc.)
            if (c == '#') {
                while (i < n && code.charAt(i) != '\n') i++;
            }
            // 2. Single-line comments (// ... including ///)
            else if (c == '/' && next == '/') {
                while (i < n && code.charAt(i) != '\n') i++;
            }
            // 3. Multi-line block comments (/* ... */)
            else if (c == '/' && next == '*') {
                i += 2;
                while (i < n && !(code.charAt(i) == '*' && (i + 1 < n && code.charAt(i + 1) == '/'))) {
                    if (code.charAt(i) == '\n') sb.append('\n');
                    i++;
                }
                if (i + 1 < n) i += 2;
            }
            // 4. Verbatim & interpolated verbatim strings (@"...", $@"...", @$"...")
            else if ((c == '@' && next == '"') || ((c == '@' && next == '$' || c == '$' && next == '@') && next2 == '"')) {
                if (c == '@' && next == '"') {
                    sb.append(c).append(next);
                    i += 2;
                } else {
                    sb.append(c).append(next).append(next2);
                    i += 3;
                }
                while (i < n) {
                    if (code.charAt(i) == '"' && (i + 1 < n && code.charAt(i + 1) == '"')) {
                        sb.append("\"\"");
                        i += 2;
                    } else if (code.charAt(i) == '"') {
                        sb.append('"');
                        i++;
                        break;
                    } else {
                        sb.append(code.charAt(i));
                        i++;
                    }
                }
            }
            // 5. Normal string or char literals ("..." or '...')
            else if (c == '"' || c == '\'') {
                char quote = c;
                sb.append(c);
                i++;
                while (i < n && code.charAt(i) != quote) {
                    if (code.charAt(i) == '\\' && i + 1 < n) {
                        sb.append(code.charAt(i)).append(code.charAt(i + 1));
                        i += 2;
                    } else {
                        sb.append(code.charAt(i));
                        i++;
                    }
                }
                if (i < n) {
                    sb.append(code.charAt(i));
                    i++;
                }
            } else {
                sb.append(c);
                i++;
            }
        }

        // Remove blank/whitespace-only lines left behind by stripped comments
        return sb.toString().replaceAll("(?m)^[ \\t]*\\r?\\n", "").trim();
    }

    private static int offsetToLine(String text, int offset) {
        int lines = 1;
        int limit = Math.min(offset, text.length());
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        return lines;
    }
}