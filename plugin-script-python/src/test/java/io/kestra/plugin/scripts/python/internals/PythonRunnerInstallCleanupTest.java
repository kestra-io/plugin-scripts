package io.kestra.plugin.scripts.python.internals;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.TargetOS;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.python.Script;
import io.kestra.plugin.scripts.python.internals.PythonEnvironmentManager.ResolvedPythonEnvironment;
import io.kestra.plugin.scripts.python.internals.PythonRunnerInstaller.PendingInstall;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class PythonRunnerInstallCleanupTest {

    @Inject
    RunContextFactory runContextFactory;

    @BeforeEach
    @AfterEach
    void resetStub() {
        StubTaskRunner.reset();
    }

    private record Setup(RunContext runContext, Script task, CommandsWrapper commands, StubTaskRunner runner, ResolvedPythonEnvironment environment) {
    }

    private Setup setup() {
        var task = Script.builder()
            .id("python-install-cleanup-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .dependencies(Property.ofValue(List.of("six")))
            .dependencyCacheEnabled(Property.ofValue(false))
            .build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        var runner = new StubTaskRunner();
        var commands = new CommandsWrapper(runContext).withTaskRunner(runner).withTargetOS(TargetOS.LINUX);
        var pending = new PendingInstall(List.of("six"), "abc", "3.13", runContext.workingDir().path().resolve(".kestra_additional_python_lib"));
        return new Setup(runContext, task, commands, runner, new ResolvedPythonEnvironment(false, null, "python", pending));
    }

    private static PythonEnvironmentManager failingCleanup(Setup setup) throws Exception {
        return new PythonEnvironmentManager(setup.runContext(), setup.task()) {
            @Override
            void cleanUpWorkingDirectory() throws IOException {
                throw new FileSystemException(setup.runContext().workingDir().path().resolve("sub/file.txt").toString());
            }
        };
    }

    @Test
    void shouldFailWithAClearMessageAndRestoreNothingWhenTheCleanupFails() throws Exception {
        var setup = setup();

        var e = assertThrows(KestraRuntimeException.class, () -> failingCleanup(setup).installInRunner(setup.environment(), setup.commands(), runner -> {}));

        assertThat(e.getMessage(), containsString("Could not clean up the working directory"));
        assertThat(e.getMessage(), containsString("sub/file.txt"));
        assertThat(e.getMessage(), containsString("file permissions"));
        assertThat(e.getCause(), instanceOf(FileSystemException.class));
        assertThat(Files.exists(setup.runContext().workingDir().path().resolve(".kestra_additional_python_lib/pkg/mod.py")), is(false));
    }

    @Test
    void shouldKeepTheInstallErrorWhenTheCleanupAlsoFails() throws Exception {
        var setup = setup();
        StubTaskRunner.exitCode = 1;

        var e = assertThrows(KestraRuntimeException.class, () -> failingCleanup(setup).installInRunner(setup.environment(), setup.commands(), runner -> {}));

        assertThat(e.getMessage(), containsString("failed (exit 1)"));
        assertThat(e.getSuppressed().length, is(1));
        assertThat(e.getSuppressed()[0], instanceOf(FileSystemException.class));
    }

    @Test
    void shouldRemoveLinksLeftByTheInstallRunBeforeRestoring() throws Exception {
        var setup = setup();
        var workingDir = setup.runContext().workingDir().path();
        var outside = Files.writeString(Files.createTempFile("python-install-outside", ".py"), "untouched");
        StubTaskRunner.linkName = "script.py";
        StubTaskRunner.linkTarget = outside;
        var registered = new ArrayList<TaskRunner<?>>();

        var environment = new PythonEnvironmentManager(setup.runContext(), setup.task()).installInRunner(setup.environment(), setup.commands(), registered::add);

        assertThat(Files.exists(workingDir.resolve("script.py"), LinkOption.NOFOLLOW_LINKS), is(false));
        assertThat(Files.readString(outside), is("untouched"));
        assertThat(Files.readString(environment.packages().path().resolve("pkg/mod.py")), is("X = 1\n"));
        // the install ran on a copy of the runner, and the registration was cleared once it ended
        assertThat(registered.size(), is(2));
        assertThat(registered.getFirst(), instanceOf(StubTaskRunner.class));
        assertThat(registered.getFirst(), is(not(sameInstance(setup.runner()))));
        assertThat(registered.getLast(), is(nullValue()));
    }
}
