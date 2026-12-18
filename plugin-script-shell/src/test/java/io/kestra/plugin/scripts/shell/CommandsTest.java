package io.kestra.plugin.scripts.shell;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.common.collect.ImmutableMap;
import com.google.common.io.CharStreams;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.RunnableTaskException;
import io.kestra.core.queues.DispatchQueueInterface;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.plugin.scripts.runner.docker.Docker;
import io.kestra.plugin.core.runner.Process;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.storages.StorageInterface;
import io.kestra.core.tenant.TenantService;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;
import io.kestra.plugin.scripts.runner.docker.PullPolicy;

import jakarta.inject.Inject;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class CommandsTest {
    @Inject
    RunContextFactory runContextFactory;

    @Inject
    StorageInterface storageInterface;

    @Inject
    private DispatchQueueInterface<LogEntry> logQueue;

    static Stream<Arguments> source() {
        return Stream.of(
            Arguments.of(Docker.builder().type(Docker.class.getName()).image("ubuntu").build()),
            Arguments.of(Process.builder().type(Process.class.getName()).build())
        );
    }

    @ParameterizedTest
    @MethodSource("source")
    void task(TaskRunner<?> taskRunner) throws Exception {
        Commands bash = Commands.builder()
            .id("shell-commands-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .commands(Property.ofValue(List.of("echo 0", "echo 1", ">&2 echo 2", ">&2 echo 3")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);

        assertThat(run.getExitCode(), is(0));
        assertThat(run.getStdOutLineCount(), is(2));
        assertThat(run.getStdErrLineCount(), is(2));
    }

    @ParameterizedTest
    @MethodSource("source")
    void failed(TaskRunner<?> taskRunner) throws Exception {
        Commands bash = Commands.builder()
            .id("shell-commands-failed" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .commands(Property.ofValue(List.of("echo 1 1>&2", "exit 66", "echo 2")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        RunnableTaskException TaskException = assertThrows(RunnableTaskException.class, () ->
        {
            bash.run(runContext);
        });

        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getExitCode(), is(66));
        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getStdOutLineCount(), is(0));
        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getStdErrLineCount(), is(1));
    }

    @ParameterizedTest
    @MethodSource("source")
    void stopOnFirstFailed(TaskRunner<?> taskRunner) {
        Commands bash = Commands.builder()
            .id("shell-commands-first-fail" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .failFast(Property.ofValue(true))
            .commands(Property.ofValue(List.of("unknown", "echo 1")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        RunnableTaskException TaskException = assertThrows(RunnableTaskException.class, () ->
        {
            bash.run(runContext);
        });

        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getExitCode(), is(127));
        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getStdOutLineCount(), is(0));
        assertThat(((io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput) TaskException.getOutput()).getStdErrLineCount(), is(1));
    }

    @ParameterizedTest
    @MethodSource("source")
    void dontStopOnFirstFailed(TaskRunner<?> taskRunner) throws Exception {
        Commands bash = Commands.builder()
            .id("shell-no-stop-fail-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .failFast(Property.ofValue(false))
            .commands(Property.ofValue(List.of("unknown", "echo 1")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);

        assertThat(run.getExitCode(), is(0));
        assertThat(run.getStdOutLineCount(), is(1));
        assertThat(run.getStdErrLineCount(), is(1));
    }

    @ParameterizedTest
    @MethodSource("source")
    void files(TaskRunner<?> taskRunner) throws Exception {
        URI put = storageInterface.put(
            TenantService.MAIN_TENANT,
            null,
            new URI("/file/storage/tests/scripts/shell/get.yml"),
            IOUtils.toInputStream("I'm here", StandardCharsets.UTF_8)
        );

        Commands bash = Commands.builder()
            .id("shell-commands-files-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .outputDirectory(Property.ofValue(true))
            .commands(
                TestsUtils.propertyFromList(
                    List.of(
                        "mkdir -p {{ outputDir}}/sub/dir/",
                        "echo '::{\"outputs\": {\"extract\":\"'$(cat " + put.toString() + ")'\"}}::'",
                        "echo 1 >> {{ outputDir}}/file.xml",
                        "echo 2 >> {{ outputDir}}/sub/dir/file.csv",
                        "echo 3 >> {{ outputDir}}/file.xml"
                    )
                )
            )
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);

        assertThat(run.getExitCode(), is(0));
        assertThat(run.getStdErrLineCount(), is(0));

        assertThat(run.getStdOutLineCount(), is(1));
        assertThat(run.getVars().get("extract"), is("I'm here"));
        assertThat(run.getOutputFiles().size(), is(2));

        InputStream get = storageInterface.get(TenantService.MAIN_TENANT, null, run.getOutputFiles().get("file.xml"));

        assertThat(
            CharStreams.toString(new InputStreamReader(get)),
            is("1\n3\n")
        );

        get = storageInterface.get(TenantService.MAIN_TENANT, null, run.getOutputFiles().get("sub/dir/file.csv"));

        assertThat(
            CharStreams.toString(new InputStreamReader(get)),
            is("2\n")
        );
    }

    @ParameterizedTest
    @MethodSource("source")
    void nullOutputs(TaskRunner<?> taskRunner) throws Exception {
        Commands bash = Commands.builder()
            .id("shell-commands-null-outputs-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .commands(
                Property.ofValue(
                    List.of(
                        "echo '::{\"outputs\": {\"extract\":null}}::'"
                    )
                )
            )
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);

        assertThat(run.getExitCode(), is(0));
        assertThat(run.getStdErrLineCount(), is(0));

        assertThat(run.getStdOutLineCount(), is(1));
        assertThat(run.getVars().get("extract"), is(nullValue()));
        assertThat(run.getVars().containsKey("extract"), is(true));
    }

    @Test
    void pull() throws Exception {
        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        logQueue.addListener(logs::add);

        Supplier<Commands> newTask = () -> Commands.builder()
            .id("shell-commands-pull-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(
                Docker.builder()
                    .type(Docker.class.getName())
                    .pullPolicy(Property.ofValue(PullPolicy.ALWAYS))
                    .image("alpine:3.15.6")
                    .build()
            )
            .commands(Property.ofValue(List.of("pwd")))
            .build();

        var bash = newTask.get();
        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);
        assertThat(run.getExitCode(), is(0));

        // A task runner instance that completed a run cannot be reused in Kestra 2.0.
        var secondTask = newTask.get();
        var secondRunContext = TestsUtils.mockRunContext(runContextFactory, secondTask, ImmutableMap.of());
        run = secondTask.run(secondRunContext);
        assertThat(run.getExitCode(), is(0));

        TestsUtils.awaitLog(logs, log -> log.getMessage() != null && log.getMessage().contains("Image pulled"));
        assertThat(List.copyOf(logs).stream().filter(m -> m.getMessage().contains("pulled")).count(), greaterThan(1L));
    }

    @Test
    void invalidImage() {
        Commands bash = Commands.builder()
            .id("shell-commands-invalid-image-" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(
                Docker.builder()
                    .type(Docker.class.getName())
                    .pullPolicy(Property.ofValue(PullPolicy.IF_NOT_PRESENT))
                    .image("alpine:999.15.6")
                    .build()
            )
            .commands(Property.ofValue(List.of("pwd")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        Exception exception = assertThrows(Exception.class, () -> bash.run(runContext));

        assertThat(
            exception.getMessage(), allOf(
                containsString("alpine:999.15.6"),
                containsString("not found")
            )
        );
    }

    @ParameterizedTest
    @MethodSource("source")
    void workingDir(TaskRunner<?> taskRunner) throws Exception {
        Commands bash = Commands.builder()
            .id("shell-working-dir" + UUID.randomUUID())
            .type(Commands.class.getName())
            .taskRunner(taskRunner)
            .commands(TestsUtils.propertyFromList(List.of("echo {{ workingDir }}")))
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, bash, ImmutableMap.of());
        ScriptOutput run = bash.run(runContext);

        assertThat(run.getExitCode(), is(0));
    }
}
