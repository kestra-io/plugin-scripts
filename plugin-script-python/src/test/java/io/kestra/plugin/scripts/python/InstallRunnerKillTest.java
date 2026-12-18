package io.kestra.plugin.scripts.python;

import org.junit.jupiter.api.Test;

import io.kestra.core.models.property.Property;
import io.kestra.plugin.scripts.python.internals.StubTaskRunner;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class InstallRunnerKillTest {

    private static Script task() {
        return Script.builder().id("python-kill").type(Script.class.getName()).script(Property.ofValue("print('hello')")).build();
    }

    @Test
    void shouldKillTheInstallRunnerThatRegistersAfterTheKill() {
        var task = task();
        var installRunner = new StubTaskRunner();

        task.kill();
        task.registerInstallRunner(installRunner);

        assertThat(installRunner.kills(), is(1));
    }

    @Test
    void shouldKillTheInstallRunnerWhileItRuns() {
        var task = task();
        var installRunner = new StubTaskRunner();

        task.registerInstallRunner(installRunner);
        task.kill();

        assertThat(installRunner.kills(), is(1));
    }

    @Test
    void shouldNotKillAnInstallRunnerThatIsOver() {
        var task = task();
        var installRunner = new StubTaskRunner();

        task.registerInstallRunner(installRunner);
        task.registerInstallRunner(null);
        task.kill();

        assertThat(installRunner.kills(), is(0));
    }

    @Test
    void shouldKillTheInstallRunnerOnlyOnce() {
        var task = task();
        var installRunner = new StubTaskRunner();

        task.registerInstallRunner(installRunner);
        task.kill();
        task.kill();

        assertThat(installRunner.kills(), is(1));
    }

    @Test
    void shouldNotThrowWhenTheInstallRunnerFailsToKill() {
        var task = task();
        var failing = new StubTaskRunner();
        StubTaskRunner.killFailure = true;
        try {
            task.registerInstallRunner(failing);
            assertDoesNotThrow(task::kill);
            assertDoesNotThrow(() -> task.registerInstallRunner(failing));
        } finally {
            StubTaskRunner.reset();
        }
    }
}
