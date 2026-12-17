package io.kestra.plugin.scripts.python.internals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.TargetOS;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.exec.scripts.models.RunnerType;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.python.Script;
import io.kestra.plugin.scripts.runner.docker.Docker;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@KestraTest
class PythonRunnerInstallTest {

    @Inject
    RunContextFactory runContextFactory;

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
        assertThat(PythonEnvironmentManager.cacheKey("a.Script", true), is(not(PythonEnvironmentManager.cacheKey("a.Script", false))));
        assertThat(PythonEnvironmentManager.cacheKey("a.Script", true), containsString("-v1-"));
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

        var copy = (Docker) PythonRunnerInstaller.copy(docker);

        assertThat(copy, is(not(org.hamcrest.Matchers.sameInstance(docker))));
        assertThat(runContext.render(copy.getDelete()).as(Boolean.class).orElseThrow(), is(true));
        assertThat(runContext.render(docker.getDelete()).as(Boolean.class).orElseThrow(), is(false));

        var process = Process.builder().type(Process.class.getName()).build();
        var processCopy = PythonRunnerInstaller.copy(process);
        var mapper = io.kestra.core.serializers.JacksonMapper.ofJson();
        assertThat(mapper.valueToTree(processCopy), org.hamcrest.Matchers.equalTo(mapper.valueToTree(process)));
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

        var e = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> task.run(runContext));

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
    void shouldRestoreAnArchiveWithoutLinksOrEscapingEntries() throws Exception {
        var task = task().build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        var bytes = new java.io.ByteArrayOutputStream();
        try (var tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(new org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream(bytes))) {
            tar.setLongFileMode(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream.LONGFILE_POSIX);
            putFile(tar, "requirements.txt", "six==1.16.0\n");
            putFile(tar, "pkg/mod.py", "X = 1\n");
            putFile(tar, "../escaped.txt", "no");
            var link = new org.apache.commons.compress.archivers.tar.TarArchiveEntry("pkg/link", org.apache.commons.compress.archivers.tar.TarArchiveEntry.LF_SYMLINK);
            link.setLinkName("/etc/passwd");
            tar.putArchiveEntry(link);
            tar.closeArchiveEntry();
        }

        var resolver = new PythonDependenciesResolver(runContext.logger(), runContext.workingDir(), runContext.workingDir().path().getParent(), PackageManagerType.PIP);
        var packages = resolver.getPythonLibs("3.13", "abc", new java.io.ByteArrayInputStream(bytes.toByteArray()));

        assertThat(Files.readString(packages.path().resolve("pkg/mod.py")), is("X = 1\n"));
        assertThat(Files.exists(packages.path().resolve("pkg/link"), java.nio.file.LinkOption.NOFOLLOW_LINKS), is(false));
        assertThat(Files.exists(runContext.workingDir().path().resolve("../escaped.txt").normalize()), is(false));
        assertThat(packages.packagesToString(), is("six==1.16.0"));
    }

    private static void putFile(org.apache.commons.compress.archivers.tar.TarArchiveOutputStream tar, String name, String content) throws Exception {
        var entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry(name);
        var data = content.getBytes(StandardCharsets.UTF_8);
        entry.setSize(data.length);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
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
