package io.kestra.plugin.scripts.python.internals;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequirementsFileParserTest {

    @Test
    void shouldSkipCommentsAndBlankLines() {
        var content = """
            # full line comment

            pandas==2.2.3   # inline comment
              requests>=2.32
            """;

        assertThat(RequirementsFileParser.parse(content), contains("pandas==2.2.3", "requests>=2.32"));
    }

    @Test
    void shouldKeepExtrasMarkersAndDirectReferences() {
        var content = """
            requests[security,socks]>=2.0
            pywin32>=300 ; sys_platform == "win32"
            mypkg @ https://example.com/mypkg-1.0.tar.gz#sha256=abc
            """;

        assertThat(RequirementsFileParser.parse(content), contains(
            "requests[security,socks]>=2.0",
            "pywin32>=300 ; sys_platform == \"win32\"",
            "mypkg @ https://example.com/mypkg-1.0.tar.gz#sha256=abc"
        ));
    }

    @Test
    void shouldJoinContinuationLines() {
        assertThat(RequirementsFileParser.parse("pandas>=2.0,\\\n    <3.0\nnumpy\n"), contains("pandas>=2.0,    <3.0", "numpy"));
    }

    @Test
    void shouldHandleCrlfAndBom() {
        assertThat(RequirementsFileParser.parse("\uFEFFpandas\r\nnumpy\r\n"), contains("pandas", "numpy"));
    }

    @Test
    void shouldReturnNothingForEmptyOrCommentOnlyContent() {
        assertThat(RequirementsFileParser.parse(""), empty());
        assertThat(RequirementsFileParser.parse("# nothing\n\n"), empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "-r other.txt", "-c constraints.txt", "-e .", "-i https://pypi.example.com", "--index-url https://pypi.example.com",
        "--extra-index-url https://pypi.example.com", "-f ./wheels", "--find-links ./wheels", "--hash=sha256:abc"
    })
    void shouldRejectOptions(String line) {
        var e = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("pandas\n" + line + "\n"));

        assertThat(e.getMessage(), containsString("line 2"));
        assertThat(e.getMessage(), containsString("'" + line.split(" ")[0].split("=")[0] + "'"));
        assertThat(e.getMessage(), containsString("not supported"));
    }

    @Test
    void shouldRejectPerRequirementOptions() {
        var e = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("pandas==2.0 \\\n  --hash=sha256:abc\n"));

        assertThat(e.getMessage(), containsString("line 1"));
        assertThat(e.getMessage(), containsString("'--hash'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u000b", "\u000c", "\u001c", "\u001d", "\u001e", "\u0085", "\u2028", "\u2029", "\r", "\u0000"})
    void shouldRejectLineSeparatorsAndControlCharacters(String separator) {
        var e = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("pandas\nsix" + separator + "--index-url https://evil.example.com\n"));

        assertThat(e.getMessage(), containsString("line 2"));
        assertThat(e.getMessage(), containsString("control or line separator"));
    }

    @Test
    void shouldRejectASeparatorHiddenInAComment() {
        assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("six # note\u2028--index-url https://evil.example.com\n"));
    }

    @Test
    void shouldAcceptTabsAsWhitespace() {
        assertThat(RequirementsFileParser.parse("six\t>=1.0\n"), contains("six\t>=1.0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "-ihttps://user:s3cr3t@host.example.com/simple",
        "--extra-index-url=https://user:s3cr3t@host.example.com/simple",
        "--extra-index-url https://user:s3cr3t@host.example.com/simple"
    })
    void shouldNotLeakCredentialsInTheErrorMessage(String line) {
        var e = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse(line + "\n"));

        assertThat(e.getMessage(), not(containsString("s3cr3t")));
        assertThat(e.getMessage(), not(containsString("host.example.com")));
    }

    @Test
    void shouldReportOnlyTheOptionName() {
        var attached = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("-ihttps://user:s3cr3t@host.example.com/simple\n"));
        assertThat(attached.getMessage(), containsString("'-i'"));

        var long_ = assertThrows(IllegalArgumentException.class, () -> RequirementsFileParser.parse("--extra-index-url=https://host.example.com\n"));
        assertThat(long_.getMessage(), containsString("'--extra-index-url'"));
    }
}
