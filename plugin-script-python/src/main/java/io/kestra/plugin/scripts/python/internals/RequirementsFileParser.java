package io.kestra.plugin.scripts.python.internals;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns the content of a {@code requirements.txt} into a list of package specifiers.
 */
public final class RequirementsFileParser {

    private static final Pattern INLINE_COMMENT = Pattern.compile("(^|\\s)#.*$");
    private static final Pattern LINE_BREAK = Pattern.compile("\\r?\\n");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private RequirementsFileParser() {
    }

    /**
     * @throws IllegalArgumentException when a line holds an option (any token starting with {@code -}).
     */
    public static List<String> parse(final String content) {
        var text = content.startsWith("﻿") ? content.substring(1) : content;
        var requirements = new ArrayList<String>();
        var current = new StringBuilder();
        var startLine = 0;
        var lineNumber = 0;

        for (var rawLine : LINE_BREAK.split(text, -1)) {
            lineNumber++;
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
                throw new IllegalArgumentException(
                    "Unsupported directive '" + token + "' at line " + lineNumber + " of the requirements file: '" + line
                        + "'. Options starting with '-' are not supported in `requirementsFile`; only package specifiers are."
                );
            }
        }
        requirements.add(line);
    }
}
