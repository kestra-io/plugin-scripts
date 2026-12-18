package io.kestra.plugin.scripts.python.internals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.ScriptService;
import io.kestra.core.models.tasks.runners.TargetOS;
import io.kestra.core.runners.FilesService;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.exec.scripts.models.RunnerType;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.python.Script;
import io.kestra.plugin.scripts.runner.docker.Docker;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@KestraTest
class PythonRunnerInstallTest {

    @Inject
    RunContextFactory runContextFactory;

    private final List<RunContext> dockerRunContexts = new CopyOnWriteArrayList<>();

    private void track(RunContext runContext) {
        dockerRunContexts.add(runContext);
    }

    // A runner configured to keep its containers, or a failed run, leaves them (and their volumes) on the machine.
    // Best effort: the cleanup never fails or hangs a test.
    @AfterEach
    void removeDockerResources() {
        for (var runContext : dockerRunContexts) {
            var filters = new ArrayList<String>();
            ScriptService.labels(runContext, "kestra.io/").forEach((key, value) -> {
                filters.add("--filter");
                filters.add("label=" + key + "=" + value);
            });
            removeAll(List.of("docker", "ps", "-aq"), filters, List.of("docker", "rm", "-f"));
            removeAll(List.of("docker", "volume", "ls", "-q"), filters, List.of("docker", "volume", "rm", "-f"));
        }
        dockerRunContexts.clear();
    }

    private static void removeAll(List<String> list, List<String> filters, List<String> remove) {
        // Without a filter the listing would match every container of the machine
        if (filters.isEmpty()) {
            return;
        }
        try {
            var listCommand = new ArrayList<>(list);
            listCommand.addAll(filters);
            var listing = run(listCommand);
            if (listing == null) {
                return;
            }
            var ids = listing.lines().filter(line -> !line.isBlank()).toList();
            if (!ids.isEmpty()) {
                var removeCommand = new ArrayList<>(remove);
                removeCommand.addAll(ids);
                run(removeCommand);
            }
        } catch (Exception e) {
            System.err.println("Could not clean up the Docker resources of the test: " + e.getMessage());
        }
    }

    // Returns stdout, or null when the command failed or timed out. Stderr is discarded.
    private static String run(List<String> command) throws Exception {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        var stdout = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return null;
        }
        return process.exitValue() == 0 ? stdout.get(5, TimeUnit.SECONDS) : null;
    }

    private Script.ScriptBuilder<?, ?> task() {
        return Script.builder()
            .id("python-runner-install-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .dependencies(Property.ofValue(List.of("six")))
            .pythonVersion(Property.ofValue("3.13"));
    }

    @Test
    void shouldStartNoProcessOnTheWorkerForADockerRunner() throws Exception {
        var task = task().dependencyCacheEnabled(Property.ofValue(false)).build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());

        try (MockedConstruction<PythonDependenciesResolver> resolvers = Mockito.mockConstruction(PythonDependenciesResolver.class, Mockito.withSettings().defaultAnswer(Mockito.CALLS_REAL_METHODS))) {
            var environment = new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), Docker.builder().type(Docker.class.getName()).build());

            var resolver = resolvers.constructed().getFirst();
            verify(resolver, never()).execCommandAndGetStdOut(any());
            verify(resolver, never()).findLocalPythonVersion();
            verify(resolver, never()).getPythonPath(any());
            assertThat(environment.interpreter(), is("python"));
            assertThat(environment.packages(), is(nullValue()));
            assertThat(environment.pendingInstall(), is(notNullValue()));
            assertThat(environment.pendingInstall().requirements(), is(List.of("six")));
        }
    }

    @Test
    void shouldInstallInTheRunnerWhenTheDeprecatedProcessRunnerIsCombinedWithADockerTaskRunner() throws Exception {
        var task = task().dependencyCacheEnabled(Property.ofValue(false)).build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        var commands = new CommandsWrapper(runContext)
            .withRunnerType(RunnerType.PROCESS)
            .withTaskRunner(Docker.builder().type(Docker.class.getName()).build());

        try (MockedConstruction<PythonDependenciesResolver> resolvers = Mockito.mockConstruction(PythonDependenciesResolver.class, Mockito.withSettings().defaultAnswer(Mockito.CALLS_REAL_METHODS))) {
            var environment = new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), commands.getTaskRunner());

            verify(resolvers.constructed().getFirst(), never()).execCommandAndGetStdOut(any());
            assertThat(environment.pendingInstall(), is(notNullValue()));
        }
    }

    @Test
    void shouldSeparateWorkerAndRunnerCacheEntries() {
        assertThat(PythonEnvironmentManager.cacheKey("a.Script", true, "python:3.12-slim"), is(not(PythonEnvironmentManager.cacheKey("a.Script", false, null))));
        assertThat(PythonEnvironmentManager.cacheKey("a.Script", true, "python:3.12-slim"), containsString("-v1-"));
        assertThat(PythonEnvironmentManager.cacheKey("a.Script", true, "python:3.12-slim"), is(not(PythonEnvironmentManager.cacheKey("a.Script", true, "python:3.12-alpine"))));
    }

    @Test
    void shouldBuildAnUvInstallThatFallsBackToPip() {
        var command = PythonRunnerInstaller.buildCommands(TargetOS.LINUX, true, "/w/.s", "/w/r.in", "/w/a.py", "/w/out.tar.gz");

        assertThat(command.subList(0, 2), is(List.of("/bin/sh", "-c")));
        assertThat(command.get(2), containsString("command -v uv"));
        assertThat(command.get(2), containsString("uv pip compile"));
        assertThat(command.get(2), containsString("uv pip install"));
        assertThat(command.get(2), containsString("-m pip install"));
        assertThat(command.get(2), containsString("SCRATCH='/w/.s'"));
    }

    @Test
    void shouldBuildAPipOnlyInstall() {
        var command = PythonRunnerInstaller.buildCommands(TargetOS.LINUX, false, "/w/.s", "/w/it's.in", "/w/a.py", "/w/out.tar.gz");

        assertThat(command.get(2), containsString("if false; then"));
        assertThat(command.get(2), containsString("REQ_IN='/w/it'\\''s.in'"));
    }

    @Test
    void shouldBuildAWindowsInstallWithPip() {
        var command = PythonRunnerInstaller.buildCommands(TargetOS.WINDOWS, true, "C:/w/.s", "C:/w/r.in", "C:/w/a.py", "C:/w/out.tar.gz");

        assertThat(command.subList(0, 2), is(List.of("powershell", "-Command")));
        assertThat(command.get(2), containsString("python -m pip install"));
        assertThat(command.get(2), not(containsString("uv pip")));
    }

    // VOLUME only: MOUNT needs a Docker daemon that sees the worker temporary directory at the same path.
    @Test
    void shouldInstallASourcePackageInTheDockerRunnerNotOnTheWorker() throws Exception {
        var strategy = Docker.FileHandlingStrategy.VOLUME;
        var marker = "/tmp/kestra-install-marker-" + UUID.randomUUID();
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        track(runContext);
        var workingDir = runContext.workingDir().path();
        writeLocalPackage(workingDir.resolve("localpkg-src"), marker);
        Supplier<Script> newTask = () -> task()
            .taskRunner(Docker.builder().type(Docker.class.getName()).fileHandlingStrategy(Property.ofValue(strategy)).build())
            .containerImage(Property.ofValue("python:3.13-slim"))
            .dependencies(Property.ofValue(List.of("localpkg @ file://" + workingDir.resolve("localpkg-src"))))
            .script(Property.ofValue("import localpkg\nprint(localpkg.VALUE)\nprint('::{\"outputs\": {\"value\": \"' + localpkg.VALUE + '\"}}::')"))
            .build();
        var task = newTask.get();

        var first = new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), task.getTaskRunner());
        assertThat(first.cached(), is(false));

        var output = task.run(runContext);

        assertThat(output.getExitCode(), is(0));
        assertThat(output.getVars().get("value"), is("installed-in-runner"));
        assertThat("the package build must not run on the worker", Files.exists(Path.of(marker)), is(false));
        assertThat(output.getOutputFiles().isEmpty(), is(true));

        var second = new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), task.getTaskRunner());
        assertThat(second.cached(), is(true));
        assertThat(second.pendingInstall(), is(nullValue()));
        // a task instance runs once: its runner kills itself at the end of a run
        assertThat(newTask.get().run(runContext).getExitCode(), is(0));
    }

    @Test
    void shouldForceDeleteOnTheInstallCopyOfTheRunnerOnly() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var docker = Docker.builder().type(Docker.class.getName()).delete(Property.ofValue(false)).build();

        var copy = (Docker) PythonRunnerInstaller.copy(docker, runContext.logger());

        assertThat(copy, is(not(sameInstance(docker))));
        assertThat(runContext.render(copy.getDelete()).as(Boolean.class).orElseThrow(), is(true));
        assertThat(runContext.render(docker.getDelete()).as(Boolean.class).orElseThrow(), is(false));

        var process = Process.builder().type(Process.class.getName()).build();
        var processCopy = PythonRunnerInstaller.copy(process, runContext.logger());
        var mapper = JacksonMapper.ofJson();
        assertThat(mapper.valueToTree(processCopy), equalTo(mapper.valueToTree(process)));
        assertThat(mapper.valueToTree(processCopy).has("delete"), is(false));
    }

    @Test
    void shouldRunTheScriptWhenTheRunnerKeepsItsContainers() throws Exception {
        var task = task()
            .taskRunner(Docker.builder().type(Docker.class.getName()).delete(Property.ofValue(false)).build())
            .containerImage(Property.ofValue("python:3.13-slim"))
            .script(Property.ofValue("import six\nprint('::{\"outputs\": {\"only_the_script\": \"yes\"}}::')"))
            .build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        track(runContext);

        var output = task.run(runContext);

        assertThat(output.getVars().get("only_the_script"), is("yes"));
    }

    @Test
    void shouldFailWithAClearMessageWhenTheInstallFails() throws Exception {
        var task = task()
            .taskRunner(Docker.builder().type(Docker.class.getName()).build())
            .containerImage(Property.ofValue("python:3.13-slim"))
            .dependencies(Property.ofValue(List.of("this-package-does-not-exist-kestra-0000==9.9.9")))
            .build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        track(runContext);

        var e = assertThrows(Exception.class, () -> task.run(runContext));

        assertThat(e.getMessage(), containsString("inside the task runner failed"));
    }

    @Test
    void shouldKeepInstallingOnTheWorkerForTheProcessRunner() throws Exception {
        var task = task().taskRunner(Process.builder().type(Process.class.getName()).build()).build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());

        var environment = new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), new Process());

        assertThat(environment.pendingInstall(), is(nullValue()));
        assertThat(environment.packages(), is(notNullValue()));
    }

    @Test
    void shouldRestoreOnlyRegularEntriesInsideTheLibDir() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var workingDir = runContext.workingDir().path();
        var archive = archive(
            file("requirements.txt", "six==1.16.0\n"),
            file("pkg/mod.py", "X = 1\n"),
            file("../outside.txt", "no"),
            link("pkg/link", "/tmp/some-target")
        );

        var packages = resolver(runContext).getPythonLibs("3.13", "abc", new ByteArrayInputStream(archive));

        assertThat(Files.readString(packages.path().resolve("pkg/mod.py")), is("X = 1\n"));
        assertThat(Files.exists(packages.path().resolve("pkg/link"), LinkOption.NOFOLLOW_LINKS), is(false));
        // "../outside.txt" would be written next to the packages directory if the entry was not skipped
        assertThat(Files.exists(workingDir.resolve("outside.txt")), is(false));
        assertThat(packages.packagesToString(), is("six==1.16.0"));
    }

    @Test
    void shouldNotWriteThroughLinksAlreadyInTheWorkingDirectory() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var workingDir = runContext.workingDir().path();
        var outside = Files.createTempDirectory("python-restore-outside");
        var outsideLock = Files.writeString(outside.resolve("lock.txt"), "untouched");
        // a link as the packages directory, a link as a sub-directory of it, and a link as the lock file
        var libDir = workingDir.resolve(".kestra_additional_python_lib");
        Files.createSymbolicLink(libDir, outside);
        Files.createSymbolicLink(workingDir.resolve("abc-requirements.txt"), outsideLock);
        var archive = archive(file("requirements.txt", "six==1.16.0\n"), file("pkg/mod.py", "X = 1\n"));

        var packages = resolver(runContext).getPythonLibs("3.13", "abc", new ByteArrayInputStream(archive));

        assertThat(Files.isSymbolicLink(libDir), is(false));
        assertThat(Files.readString(packages.path().resolve("pkg/mod.py")), is("X = 1\n"));
        assertThat(Files.readString(outsideLock), is("untouched"));
        try (var listing = Files.list(outside)) {
            assertThat(listing.map(path -> path.getFileName().toString()).toList(), is(List.of("lock.txt")));
        }

        // a link as a sub-directory of the packages directory
        var other = Files.createTempDirectory("python-restore-outside");
        Files.createDirectories(libDir.resolve("pkg").getParent());
        Files.delete(libDir.resolve("pkg/mod.py"));
        Files.delete(libDir.resolve("pkg"));
        Files.createSymbolicLink(libDir.resolve("pkg"), other);

        resolver(runContext).getPythonLibs("3.13", "abc", new ByteArrayInputStream(archive));

        assertThat(Files.isSymbolicLink(libDir.resolve("pkg")), is(false));
        try (var listing = Files.list(other)) {
            assertThat(listing.toList().isEmpty(), is(true));
        }
    }

    @Test
    void shouldRejectAnArchiveThatIsALink() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var target = Files.writeString(Files.createTempFile("python-archive", ".tar.gz"), "x");
        var link = Files.createSymbolicLink(runContext.workingDir().path().resolve("archive.tar.gz"), target);

        var e = assertThrows(KestraRuntimeException.class, () -> PythonRunnerInstaller.requireRegularFile(link));

        assertThat(e.getMessage(), containsString("did not return the installed Python packages"));
    }

    @Test
    void shouldNotPackLinksIntoTheCache() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var workingDir = runContext.workingDir();
        var outside = Files.writeString(Files.createTempFile("python-cache-outside", ".txt"), "outside content");
        var libDir = Files.createDirectories(workingDir.path().resolve(".kestra_additional_python_lib"));
        Files.writeString(libDir.resolve("mod.py"), "X = 1\n");
        Files.createSymbolicLink(libDir.resolve("link.py"), outside);
        var lock = Files.writeString(workingDir.path().resolve("abc-requirements.txt"), "six==1.16.0\n");

        var zipped = new ResolvedPythonPackages(libDir, lock, "abc", "3.13").toZippedArchive(workingDir);

        var names = new ArrayList<String>();
        try (var tar = new TarArchiveInputStream(new GzipCompressorInputStream(Files.newInputStream(zipped.toPath())))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        assertThat(names, containsInAnyOrder("requirements.txt", "mod.py"));
    }

    @Test
    void shouldKeepResumeOnTheInstallCopy() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());

        var copy = (Docker) PythonRunnerInstaller.copy(Docker.builder().type(Docker.class.getName()).build(), runContext.logger());

        assertThat(runContext.render(copy.getResume()).as(Boolean.class).orElseThrow(), is(true));
    }

    @Test
    void shouldRemoveLinksLeftByTheInstallBeforeTheWorkerWritesInTheWorkingDirectory() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var workingDir = runContext.workingDir();
        var outsideDir = Files.createTempDirectory("python-install-outside");
        var outsideFile = Files.writeString(Files.createTempFile("python-install-outside", ".py"), "untouched");

        // the script file name is known before the install, like in Script
        var script = workingDir.createTempFile(".py");
        Files.delete(script);
        Files.createSymbolicLink(script, outsideFile);
        Files.createSymbolicLink(workingDir.path().resolve("inputs"), outsideDir);
        Files.createDirectories(workingDir.path().resolve("nested"));
        Files.createSymbolicLink(workingDir.path().resolve("nested/link"), outsideDir);
        Files.writeString(workingDir.path().resolve("kept.txt"), "kept");

        PythonDependenciesResolver.removeNonRegularEntries(workingDir.path());

        assertThat(Files.exists(script, LinkOption.NOFOLLOW_LINKS), is(false));
        assertThat(Files.exists(workingDir.path().resolve("inputs"), LinkOption.NOFOLLOW_LINKS), is(false));
        assertThat(Files.exists(workingDir.path().resolve("nested/link"), LinkOption.NOFOLLOW_LINKS), is(false));
        assertThat(Files.readString(workingDir.path().resolve("kept.txt")), is("kept"));

        // what Script and Commands do next
        FilesService.inputFiles(
            runContext,
            Map.of(),
            Map.of(workingDir.path().relativize(script).toString(), "print('hello')", "inputs/data.txt", "data")
        );

        assertThat(Files.readString(outsideFile), is("untouched"));
        try (var listing = Files.list(outsideDir)) {
            assertThat(listing.toList().isEmpty(), is(true));
        }
        assertThat(Files.readString(script), is("print('hello')"));
    }

    @Test
    void shouldStopTheRestoreWhenTheArchiveHasTooManyEntries() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var archive = archive(file("a.py", "1"), file("b.py", "2"));

        var e = assertThrows(IOException.class, () -> resolver(runContext).getPythonLibs("3.13", "abc", new ByteArrayInputStream(archive), 1, 1000));

        assertThat(e.getMessage(), containsString("more than 1 entries"));
        assertThat(e.getMessage(), containsString("pre-installed"));
    }

    @Test
    void shouldStopTheRestoreWhenTheArchiveIsTooLargeOnceExtracted() throws Exception {
        var runContext = mockRunContext(runContextFactory, task().build(), Map.of());
        var archive = archive(file("a.py", "0123456789"));

        var e = assertThrows(IOException.class, () -> resolver(runContext).getPythonLibs("3.13", "abc", new ByteArrayInputStream(archive), 10, 5));

        assertThat(e.getMessage(), containsString("larger than 5 bytes"));
    }

    @Test
    void shouldSplitTheTimeoutBetweenTheInstallAndTheMainRun() {
        assertThat(PythonEnvironmentManager.remainingTimeout(Duration.ofMinutes(10), Duration.ofMinutes(4)), is(Duration.ofMinutes(6)));
        assertThrows(IllegalStateException.class, () -> PythonEnvironmentManager.remainingTimeout(Duration.ofMinutes(1), Duration.ofMinutes(1)));
    }

    private PythonDependenciesResolver resolver(RunContext runContext) {
        return new PythonDependenciesResolver(runContext.logger(), runContext.workingDir(), runContext.workingDir().path().getParent(), PackageManagerType.PIP);
    }

    private static byte[] archive(Consumer<TarArchiveOutputStream>... entries) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(bytes))) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (var entry : entries) {
                entry.accept(tar);
            }
        }
        return bytes.toByteArray();
    }

    private static Consumer<TarArchiveOutputStream> file(String name, String content) {
        return tar -> {
            try {
                var entry = new TarArchiveEntry(name);
                var data = content.getBytes(StandardCharsets.UTF_8);
                entry.setSize(data.length);
                tar.putArchiveEntry(entry);
                tar.write(data);
                tar.closeArchiveEntry();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static Consumer<TarArchiveOutputStream> link(String name, String target) {
        return tar -> {
            try {
                var entry = new TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK);
                entry.setLinkName(target);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    private static void writeLocalPackage(Path dir, String marker) throws Exception {
        Files.createDirectories(dir.resolve("localpkg"));
        Files.writeString(dir.resolve("localpkg/__init__.py"), "VALUE = 'installed-in-runner'\n", StandardCharsets.UTF_8);
        Files.writeString(
            dir.resolve("setup.py"),
            "from setuptools import setup\nopen('" + marker + "', 'w').write('built')\nsetup(name='localpkg', version='0.0.1', packages=['localpkg'])\n",
            StandardCharsets.UTF_8
        );
    }
}
