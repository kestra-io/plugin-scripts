package io.kestra.plugin.scripts.jbang;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableMap;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.property.Property;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.exec.scripts.models.ScriptOutput;

import jakarta.inject.Inject;
import jakarta.inject.Named;
import reactor.core.publisher.Flux;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

@KestraTest
class ScriptTest {
    @Inject
    RunContextFactory runContextFactory;

    @Inject
    @Named(QueueFactoryInterface.WORKERTASKLOG_NAMED)
    private QueueInterface<LogEntry> logQueue;

    @Test
    void script() throws Exception {
        List<LogEntry> logs = new CopyOnWriteArrayList<>();
        Flux<LogEntry> receive = TestsUtils.receive(logQueue, l -> logs.add(l.getLeft()));

        Script jbangScript = Script.builder()
            .id("jbang-script-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(
                Property.ofValue(
                    """
                        class helloworld {
                            public static void main(String[] args) {
                                if(args.length==0) {
                                    System.out.println("Hello World!");
                                } else {
                                    System.out.println("Hello " + args[0]);
                                }
                            }
                        }"""
                )
            )
            .build();

        RunContext runContext = TestsUtils.mockRunContext(runContextFactory, jbangScript, ImmutableMap.of());
        ScriptOutput run = jbangScript.run(runContext);

        assertThat(run.getExitCode(), is(0));
        assertThat(run.getStdOutLineCount(), is(1));

        TestsUtils.awaitLog(logs, log -> log.getMessage() != null && log.getMessage().contains("Hello World"));
        receive.blockLast();
        assertThat(List.copyOf(logs).stream().filter(logEntry -> logEntry.getMessage() != null && logEntry.getMessage().contains("World!")).count(), is(1L));
    }

    @Test
    void shouldRenderScriptOnlyOnce() throws Exception {
        var logs = new CopyOnWriteArrayList<LogEntry>();
        var receive = TestsUtils.receive(logQueue, l -> logs.add(l.getLeft()));

        var jbangScript = Script.builder()
            .id("jbang-script-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(
                Property.ofValue(
                    """
                        class payload {
                            public static void main(String[] args) {
                                System.out.println("payload={{ inputs.payload }}");
                            }
                        }"""
                )
            )
            .build();

        var runContext = TestsUtils.mockRunContext(runContextFactory, jbangScript, ImmutableMap.of("payload", "{{ 1 + 1 }}"));
        var run = jbangScript.run(runContext);

        assertThat(run.getExitCode(), is(0));
        TestsUtils.awaitLog(logs, log -> log.getMessage() != null && log.getMessage().contains("payload="));
        receive.blockLast();
        assertThat(List.copyOf(logs).stream().anyMatch(logEntry -> logEntry.getMessage() != null && logEntry.getMessage().contains("payload={{ 1 + 1 }}")), is(true));
    }
}
