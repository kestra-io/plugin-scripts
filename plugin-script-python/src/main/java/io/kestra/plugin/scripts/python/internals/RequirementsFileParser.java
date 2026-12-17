package io.kestra.plugin.scripts.python.internals;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class RequirementsFileParser {

    private static final Pattern INLINE_COMMENT = Pattern.compile("(^|\\s)#.*$");
    private static final Pattern LINE_BREAK = Pattern.compile("\\r?\\n");
    private static final Pattern OPTION_NAME = Pattern.compile("^(--[A-Za-z0-9-]+|-[A-Za-z0-9])");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    // pip splits lines with Python's splitlines(), which breaks on more characters than '\n': none may reach it.
    private static final Pattern FORBIDDEN_CHARACTER = Pattern.compile("[\\p{Cc}\\u2028\\u2029&&[^\\t]]");

    private RequirementsFileParser() {
    }

    /**
     * @throws IllegalArgumentException when a line holds an option (any token starting with {@code -}) or a control character.
     */
    public static List<String> parse(final String content) {
        var text = content.startsWith("\uFEFF") ? content.substring(1) : content;
        var requirements = new ArrayList<String>();
        var current = new StringBuilder();
        var startLine = 0;
        var lineNumber = 0;

        for (var rawLine : LINE_BREAK.split(text, -1)) {
            lineNumber++;
            if (FORBIDDEN_CHARACTER.matcher(rawLine).find()) {
                throw new IllegalArgumentException(
                    "Unsupported control or line separator character at line " + lineNumber + " of the requirements file. Remove it from `requirementsFile`."
                );
            }
            var line = INLINE_COMMENT.matcher(rawLine).replaceFirst("");
            var continued = line.stripTrailing().endsWith("\\");
            if (continued) {
                line = line.stripTrailing();
                line = line.substring(0, line.length() - 1);
            }
            if (current.isEmpty()) {
                startLine = lineNumber;
            }
            current.append(line);

            if (!continued) {
                addRequirement(requirements, current.toString().strip(), startLine);
                current.setLength(0);
            }
        }
        addRequirement(requirements, current.toString().strip(), startLine);

        return requirements;
    }

    private static void addRequirement(final List<String> requirements, final String line, final int lineNumber) {
        if (line.isEmpty()) {
            return;
        }
        for (var token : WHITESPACE.split(line)) {
            if (token.startsWith("-")) {
                // Only the option name: the value may hold credentials (e.g. an index URL with a token).
                var matcher = OPTION_NAME.matcher(token);
                var name = matcher.find() ? matcher.group() : "-";
                throw new IllegalArgumentException(
                    "Unsupported directive '" + name + "' at line " + lineNumber
                        + " of the requirements file. Options starting with '-' are not supported in `requirementsFile`; only package specifiers are."
                );
            }
        }
        requirements.add(line);
    }
}
