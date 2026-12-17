package io.kestra.plugin.scripts.python.internals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.Await;
import io.kestra.plugin.scripts.python.Script;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class PythonDependenciesResolverTest {

    private static final String FAKE_INSTALLER_URL = "https://astral.sh/uv/1.2.3/install.sh";

    @Test
    void shouldResolveHomeFromHomeEnvWhenSet() {
        Function<String, String> env = Map.of(
            "HOME", "/home/kestra",
            "USERPROFILE", "C:\\Users\\kestra"
        )::get;

        assertThat(PythonDependenciesResolver.resolveHomeDirectory(env), is("/home/kestra"));
    }

    @Test
    void shouldResolveHomeFromUserProfileOnWindowsWhereHomeIsNotDefined() {
        // Windows does not define HOME; reading it alone yields null, which then fails as an NPE
        // both in getUvCmd() and when passed to a ProcessBuilder environment.
        Function<String, String> env = Map.of("USERPROFILE", "C:\\Users\\kestra")::get;

        assertThat(PythonDependenciesResolver.resolveHomeDirectory(env), is("C:\\Users\\kestra"));
    }

    @Test
    void shouldFallBackToUserHomePropertyWhenNoEnvIsSet() {
        Function<String, String> env = name -> null;

        assertThat(
            PythonDependenciesResolver.resolveHomeDirectory(env),
            is(System.getProperty("user.home"))
        );
    }

    @Test
    void shouldIgnoreBlankHomeAndNeverReturnNull() {
        Function<String, String> env = Map.of("HOME", "  ")::get;

        assertThat(PythonDependenciesResolver.resolveHomeDirectory(env), is(notNullValue()));
        assertThat(PythonDependenciesResolver.resolveHomeDirectory(env), is(not("  ")));
    }

    @Inject
    RunContextFactory runContextFactory;

    @Test
    void shouldFailWhenInstallerChecksumMismatches() throws Exception {
        RunContext runContext = buildRunContext();
        byte[] tamperedInstaller = "echo 'malicious payload'".getBytes(StandardCharsets.UTF_8);

        FakeResolver resolver = new FakeResolver(runContext, tamperedInstaller, sha256Hex("not-the-real-content".getBytes(StandardCharsets.UTF_8)));

        UvSecurityException exception = assertThrows(UvSecurityException.class, resolver::getUvCmd);
        assertThat(exception.getMessage(), containsString("Integrity check failed"));
        assertThat(exception.getMessage(), containsString(FAKE_INSTALLER_URL));
    }

    @Test
    void shouldProceedWhenInstallerChecksumMatches() throws Exception {
        RunContext runContext = buildRunContext();
        byte[] validInstaller = ("""
            #!/bin/sh
            mkdir -p "$UV_INSTALL_DIR"
            printf '#!/bin/sh\\necho "uv 1.2.3"\\n' > "$UV_INSTALL_DIR/uv"
            chmod +x "$UV_INSTALL_DIR/uv"
            """).getBytes(StandardCharsets.UTF_8);

        FakeResolver resolver = new FakeResolver(runContext, validInstaller, sha256Hex(validInstaller));

        String uvCmd = resolver.getUvCmd();

        assertThat(uvCmd, is(runContext.workingDir().resolve(Path.of("uv")).toString()));
    }

    @Test
    void defaultUvInstallerShaShouldBeAWellFormedSha256Hex() {
        // Regression guard: a single dropped/extra hex digit in this hand-maintained constant
        // silently breaks every 'uv' auto-install on workers without 'uv' pre-installed.
        assertThat(PythonDependenciesResolver.DEFAULT_UV_INSTALLER_SHA256, matchesPattern("[0-9a-f]{64}"));
    }

    @Test
    void shouldFailFastWhenAutoInstallDisabledAndUvNotFound() throws Exception {
        RunContext runContext = buildRunContext();

        PythonDependenciesResolver resolver = new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            runContext.workingDir().path().getParent(),
            PackageManagerType.UV,
            "1.2.3",
            "irrelevant-when-disabled",
            false
        ) {
            @Override
            protected boolean isUvInstalled(String uvCmd) {
                return false;
            }
        };

        UvSecurityException exception = assertThrows(UvSecurityException.class, resolver::getUvCmd);
        assertThat(exception.getMessage(), containsString("automatic installation is disabled"));
        assertThat(exception.getMessage(), containsString("UV_PATH"));
    }

    @Test
    void shouldHardFailThroughGetPythonLibsWhenInstallerChecksumMismatches() throws Exception {
        // Reproduces the real task path (Script/Commands task with 'dependencies'), which goes through
        // getPythonLibs() -> PackageManagerType.UV.isAvailable(), not getUvCmd() directly. Before the fix,
        // isAvailable() swallowed this exception and silently fell back to PIP instead of failing the task.
        RunContext runContext = buildRunContext();
        byte[] tamperedInstaller = "echo 'malicious payload'".getBytes(StandardCharsets.UTF_8);

        FakeResolver resolver = new FakeResolver(runContext, tamperedInstaller, sha256Hex("not-the-real-content".getBytes(StandardCharsets.UTF_8)));

        UvSecurityException exception = assertThrows(
            UvSecurityException.class,
            () -> resolver.getPythonLibs("3.13", "some-hash", List.of("requests"))
        );
        assertThat(exception.getMessage(), containsString("Integrity check failed"));
    }

    @Test
    void shouldHardFailThroughGetPythonLibsWhenAutoInstallDisabledAndUvNotFound() throws Exception {
        RunContext runContext = buildRunContext();

        PythonDependenciesResolver resolver = new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            runContext.workingDir().path().getParent(),
            PackageManagerType.UV,
            "1.2.3",
            "irrelevant-when-disabled",
            false
        ) {
            @Override
            protected boolean isUvInstalled(String uvCmd) {
                return false;
            }
        };

        UvSecurityException exception = assertThrows(
            UvSecurityException.class,
            () -> resolver.getPythonLibs("3.13", "some-hash", List.of("requests"))
        );
        assertThat(exception.getMessage(), containsString("automatic installation is disabled"));
    }

    @Test
    void shouldTrimAndUppercaseConfiguredChecksumWithoutFailingIntegrityCheck() throws Exception {
        RunContext runContext = buildRunContext();
        byte[] validInstaller = ("""
            #!/bin/sh
            mkdir -p "$UV_INSTALL_DIR"
            printf '#!/bin/sh\\necho "uv 1.2.3"\\n' > "$UV_INSTALL_DIR/uv"
            chmod +x "$UV_INSTALL_DIR/uv"
            """).getBytes(StandardCharsets.UTF_8);
        // Simulates a checksum rendered from a templated secret/file with stray casing/whitespace.
        String untrimmedExpectedSha256 = "  " + sha256Hex(validInstaller).toUpperCase(Locale.ROOT) + "\n";

        FakeResolver resolver = new FakeResolver(runContext, validInstaller, untrimmedExpectedSha256);

        String uvCmd = resolver.getUvCmd();

        assertThat(uvCmd, is(runContext.workingDir().resolve(Path.of("uv")).toString()));
    }

    @Test
    void shouldRejectOversizedDownloadResponse() {
        InputStream in = new ByteArrayInputStream(new byte[10]);

        IOException exception = assertThrows(
            IOException.class,
            () -> PythonDependenciesResolver.readAtMost(in, 5, "https://astral.sh/uv/1.2.3/install.sh")
        );
        assertThat(exception.getMessage(), containsString("exceeded"));
    }

    @Test
    @Timeout(60)
    void shouldCaptureAllStdoutWhenBothStreamsExceedThePipeBuffer() throws Exception {
        var resolver = buildResolver();

        var status = resolver.execCommandAndGetStdOut(List.of("sh", "-c", "seq 1 20000 >&2 & seq 1 20000; wait"));

        assertThat(status.isSuccess(), is(true));
        assertThat(status.stdOuts(), hasSize(20000));
        assertThat(status.stdOuts().getLast(), is("20000"));
    }

    // Virtual threads are not listed by Thread.getAllStackTraces(), so this fails if the readers go back to virtual threads.
    @Test
    @Timeout(60)
    void shouldDrainCommandOutputOnPlatformDaemonThreads() throws Exception {
        var resolver = buildResolver();
        var status = new AtomicReference<PythonDependenciesResolver.ExecExitStatus>();
        var thrown = new AtomicReference<Exception>();
        var runner = new Thread(() -> {
            try {
                status.set(resolver.execCommandAndGetStdOut(List.of("sh", "-c", "echo started; sleep 3")));
            } catch (Exception e) {
                thrown.set(e);
            }
        }, "python-dep-resolver-platform-readers-test");
        runner.start();

        try {
            Await.until(
                () -> {
                    var readers = Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> t.isDaemon() && !t.isVirtual())
                        .map(Thread::getName)
                        .toList();
                    return readers.contains("python-dep-resolver-log-out") && readers.contains("python-dep-resolver-log-err");
                },
                Duration.ofMillis(50),
                Duration.ofSeconds(20)
            );
        } finally {
            runner.join(Duration.ofSeconds(15).toMillis());
        }

        assertThat(thrown.get(), is(nullValue()));
        assertThat(status.get().stdOuts(), contains("started"));
    }

    @Test
    void shouldRedactUrlCredentials() {
        var redacted = PythonDependenciesResolver.redactCredentials(
            "error: https://user:s3cret@pypi.example.com/simple/six and git+ssh://token@host/repo.git failed; https://pypi.org/simple is fine"
        );

        assertThat(redacted, not(containsString("s3cret")));
        assertThat(redacted, not(containsString("user:")));
        assertThat(redacted, not(containsString("token@")));
        assertThat(redacted, containsString("https://***@pypi.example.com/simple/six"));
        assertThat(redacted, containsString("https://pypi.org/simple is fine"));
    }

    @Test
    void shouldRedactPasswordsContainingAtSign() {
        assertThat(PythonDependenciesResolver.redactCredentials("https://user:p@ss@host/simple"), is("https://***@host/simple"));
        assertThat(PythonDependenciesResolver.redactCredentials("https://host/simple"), is("https://host/simple"));
    }

    @Test
    void shouldFailWithRedactedOutputOnNonZeroExit() {
        var status = new PythonDependenciesResolver.ExecExitStatus(2, List.of(), List.of("no match for https://u:p@host/x"));

        var e = assertThrows(KestraRuntimeException.class, () -> PythonDependenciesResolver.requireSuccess(status, "uv pip install"));

        assertThat(e.getMessage(), containsString("'uv pip install' failed with exit code 2"));
        assertThat(e.getMessage(), containsString("https://***@host/x"));
        assertThat(e.getMessage(), not(containsString("u:p")));
    }

    @Test
    void shouldPassUvProxyAndTlsSettingsThroughTheClearedEnvironment() {
        Map<String, String> env = new HashMap<>();
        env.put("HOME", "/root");

        PythonDependenciesResolver.applyUvPassthroughEnvironment(
            env,
            Map.of(
                "UV_NATIVE_TLS", "true",
                "UV_SYSTEM_CERTS", "true",
                "SSL_CERT_FILE", "/etc/ssl/certs/proxy-ca.pem",
                "HTTPS_PROXY", "http://proxy:3128",
                "no_proxy", "localhost,127.0.0.1",
                "UNRELATED_SECRET", "must-not-leak"
            )
        );

        assertThat(env.get("UV_NATIVE_TLS"), is("true"));
        assertThat(env.get("UV_SYSTEM_CERTS"), is("true"));
        assertThat(env.get("SSL_CERT_FILE"), is("/etc/ssl/certs/proxy-ca.pem"));
        assertThat(env.get("HTTPS_PROXY"), is("http://proxy:3128"));
        assertThat(env.get("no_proxy"), is("localhost,127.0.0.1"));
        assertThat(env.containsKey("UNRELATED_SECRET"), is(false));
        assertThat(env.get("HOME"), is("/root"));
    }

    @Test
    void shouldIgnoreBlankPassthroughValues() {
        Map<String, String> env = new HashMap<>();

        PythonDependenciesResolver.applyUvPassthroughEnvironment(
            env,
            Map.of("UV_NATIVE_TLS", "  ", "HTTPS_PROXY", "http://proxy:3128")
        );

        assertThat(env.containsKey("UV_NATIVE_TLS"), is(false));
        assertThat(env.get("HTTPS_PROXY"), is("http://proxy:3128"));
    }

    @Test
    @Timeout(60)
    void shouldPassTheWorkerEnvironmentToUvAndReportTheInstallFailure() throws Exception {
        // A failing fake 'uv' proves what the map-level tests cannot: the worker environment reaches the uv
        // process, and an install failure surfaces the output uv wrote.
        var runContext = buildRunContext();
        var fakeUv = runContext.workingDir().resolve(Path.of("fake-uv"));
        var seenEnvironment = runContext.workingDir().resolve(Path.of("fake-uv-environment.txt"));

        Files.writeString(
            fakeUv,
            """
                #!/bin/sh
                printf '%%s|%%s|%%s\n' "$HTTPS_PROXY" "$UV_SYSTEM_CERTS" "$UNRELATED_SECRET" >> "%s"
                echo 'error sending request' >&2
                echo '  Caused by: invalid peer certificate: UnknownIssuer' >&2
                exit 1
                """.formatted(seenEnvironment),
            StandardCharsets.UTF_8
        );
        assertThat(fakeUv.toFile().setExecutable(true), is(true));

        PythonDependenciesResolver resolver = new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            runContext.workingDir().path().getParent(),
            PackageManagerType.UV,
            "1.2.3",
            "irrelevant-with-install-disabled",
            false
        ) {
            @Override
            protected String getUvCmd() {
                return fakeUv.toString();
            }

            @Override
            protected Map<String, String> workerEnvironment() {
                return Map.of(
                    "HTTPS_PROXY", "http://proxy:3128",
                    "UV_SYSTEM_CERTS", "true",
                    "UNRELATED_SECRET", "must-not-leak"
                );
            }
        };

        var exception = assertThrows(
            KestraRuntimeException.class,
            () -> PackageManagerType.UV.getPythonPath(resolver, "3.11")
        );

        assertThat(exception.getMessage(), containsString("'uv python install' failed with exit code 1"));
        assertThat(exception.getMessage(), containsString("invalid peer certificate: UnknownIssuer"));

        var seen = Files.readAllLines(seenEnvironment);
        assertThat(seen, not(empty()));
        assertThat(seen, everyItem(is("http://proxy:3128|true|")));
    }

    @Test
    @Timeout(60)
    void shouldPassTheWorkerEnvironmentToTheUvInstaller() throws Exception {
        // The installer runs as its own process with a cleared environment, so it needs the proxy too.
        var runContext = buildRunContext();
        var seenEnvironment = runContext.workingDir().resolve(Path.of("installer-environment.txt"));
        byte[] installer = ("""
            #!/bin/sh
            printf '%%s' "$HTTPS_PROXY" > "%s"
            mkdir -p "$UV_INSTALL_DIR"
            printf '#!/bin/sh\necho "uv 1.2.3"\n' > "$UV_INSTALL_DIR/uv"
            chmod +x "$UV_INSTALL_DIR/uv"
            """).formatted(seenEnvironment).getBytes(StandardCharsets.UTF_8);

        PythonDependenciesResolver resolver = new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            runContext.workingDir().path().getParent(),
            PackageManagerType.UV,
            "1.2.3",
            sha256Hex(installer),
            true
        ) {
            @Override
            protected boolean isUvInstalled(String uvCmd) {
                return false;
            }

            @Override
            protected byte[] downloadInstaller(String url) {
                return installer;
            }

            @Override
            protected Map<String, String> workerEnvironment() {
                return Map.of("HTTPS_PROXY", "http://proxy:3128");
            }
        };

        resolver.getUvCmd();

        assertThat(Files.readString(seenEnvironment), is("http://proxy:3128"));
    }

    private PythonDependenciesResolver buildResolver() throws Exception {
        var runContext = buildRunContext();
        return new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            runContext.workingDir().path().getParent(),
            PackageManagerType.UV
        );
    }

    private RunContext buildRunContext() throws Exception {
        Script task = Script.builder().id("uv-installer-test-" + UUID.randomUUID()).type(Script.class.getName()).build();
        return mockRunContext(runContextFactory, task, Map.of());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(bytes));
    }

    /**
     * Test double that forces 'uv' to be reported as absent and returns a canned installer
     * instead of downloading from astral.sh, so tests are deterministic and offline.
     */
    private static class FakeResolver extends PythonDependenciesResolver {
        private final byte[] installerContent;

        FakeResolver(RunContext runContext, byte[] installerContent, String expectedSha256) {
            super(
                runContext.logger(),
                runContext.workingDir(),
                runContext.workingDir().path().getParent(),
                PackageManagerType.UV,
                "1.2.3",
                expectedSha256,
                true
            );
            this.installerContent = installerContent;
        }

        @Override
        protected boolean isUvInstalled(String uvCmd) {
            return false;
        }

        @Override
        protected byte[] downloadInstaller(String url) {
            assertThat(url, is(FAKE_INSTALLER_URL));
            return installerContent;
        }
    }
}
