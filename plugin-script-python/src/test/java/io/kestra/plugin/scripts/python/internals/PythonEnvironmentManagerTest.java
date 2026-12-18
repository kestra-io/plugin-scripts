package io.kestra.plugin.scripts.python.internals;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.plugin.scripts.python.Script;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verifyNoInteractions;

@KestraTest
class PythonEnvironmentManagerTest {

    @Inject
    RunContextFactory runContextFactory;

    @Test
    void shouldResolveARunnableInterpreterForProcessRunnerWithoutExplicitPythonVersion() throws Exception {
        // Regression test: without an explicit pythonVersion, the Process runner used to default the
        // interpreter to the literal "python", which doesn't exist on python3-only hosts (Debian/Ubuntu,
        // the standard Kestra worker image), causing "/bin/sh: python: not found" (exit code 127).
        Script task = Script.builder()
            .id("python-env-manager-test-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .build();
        RunContext runContext = mockRunContext(runContextFactory, task, Map.of());

        PythonEnvironmentManager manager = new PythonEnvironmentManager(runContext, task);
        PythonEnvironmentManager.ResolvedPythonEnvironment environment = manager.setup(task.getContainerImage(), new io.kestra.plugin.core.runner.Process());

        assertThat(environment.interpreter(), is(not("python")));

        Process process = new ProcessBuilder(environment.interpreter(), "--version").start();
        assertThat(process.waitFor(), is(0));
    }

    @Test
    void shouldNotProbeTheLocalPythonForProcessRunnerWithoutDependenciesOrPythonVersion() throws Exception {
        Script task = Script.builder()
            .id("python-env-manager-test-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .build();
        RunContext runContext = mockRunContext(runContextFactory, task, Map.of());

        try (MockedConstruction<PythonDependenciesResolver> resolvers = mockConstruction(PythonDependenciesResolver.class)) {
            new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), new io.kestra.plugin.core.runner.Process());

            verifyNoInteractions(resolvers.constructed().getFirst());
        }
    }

    @Test
    void shouldResolveTheManagedInterpreterForProcessRunnerWithDependenciesAndNoExplicitPythonVersion() throws Exception {
        // Regression test for #397: with dependencies declared but no explicit pythonVersion, the
        // interpreter used to be resolved via a hardcoded local PATH probe (PackageManagerType.PIP),
        // regardless of the package manager that actually installed the dependencies. On a worker whose
        // only Python is 'uv'-managed (no local python/python3 binary), that probe fails to find any
        // interpreter at all, causing the script execution to fail ("python: not found", exit code 127).
        // The interpreter must instead be resolved through the same package manager (UV here) that
        // installed the dependencies, which returns the absolute path to the managed interpreter
        // rather than a bare command name looked up on the local PATH.
        Script task = Script.builder()
            .id("python-env-manager-test-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .packageManager(Property.ofValue(PackageManagerType.UV))
            .dependencies(Property.ofValue(List.of("six")))
            .build();
        RunContext runContext = mockRunContext(runContextFactory, task, Map.of());

        PythonEnvironmentManager manager = new PythonEnvironmentManager(runContext, task);
        PythonEnvironmentManager.ResolvedPythonEnvironment environment = manager.setup(task.getContainerImage(), new io.kestra.plugin.core.runner.Process());

        assertThat(environment.interpreter(), is(not("python")));
        // A bare PATH-looked-up command name (e.g. "python3") is relative; the UV-managed interpreter is
        // always resolved to an absolute path, proving the resolution went through the package manager.
        assertThat(environment.interpreter(), startsWith("/"));

        Process process = new ProcessBuilder(environment.interpreter(), "--version").start();
        assertThat(process.waitFor(), is(0));
    }

    private PythonEnvironmentManager.ResolvedPythonEnvironment setupWithRequirementsFile(String fileContent, List<String> dependencies) throws Exception {
        var builder = Script.builder()
            .id("python-env-manager-test-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .packageManager(Property.ofValue(PackageManagerType.UV))
            .pythonVersion(Property.ofValue("3.13"))
            .requirementsFile(Property.ofValue("requirements.txt"));
        if (dependencies != null) {
            builder.dependencies(Property.ofValue(dependencies));
        }
        var task = builder.build();
        var runContext = mockRunContext(runContextFactory, task, Map.of());
        runContext.workingDir().createFile("requirements.txt", fileContent.getBytes(StandardCharsets.UTF_8));

        return new PythonEnvironmentManager(runContext, task).setup(task.getContainerImage(), new io.kestra.plugin.core.runner.Process());
    }

    @Test
    void shouldInstallFromARequirementsFileOnly() throws Exception {
        var environment = setupWithRequirementsFile("# deps\nsix\n", null);

        assertThat(environment.packages().packagesToString(), containsString("six"));
    }

    @Test
    void shouldMergeTheRequirementsFileWithDependencies() throws Exception {
        var environment = setupWithRequirementsFile("six\n", List.of("idna"));

        assertThat(environment.packages().packagesToString(), allOf(containsString("six"), containsString("idna")));
    }

    @Test
    void shouldKeepTheCacheKeyStableUntilTheFileContentChanges() throws Exception {
        var first = setupWithRequirementsFile("six\n", null).packages().hash();
        var same = setupWithRequirementsFile("six\n", null).packages().hash();
        var changed = setupWithRequirementsFile("six\nidna\n", null).packages().hash();

        assertThat(same, is(first));
        assertThat(changed, is(not(first)));
    }

    @Test
    void shouldFailOnUnsupportedDirective() {
        var e = assertThrows(IllegalArgumentException.class, () -> setupWithRequirementsFile("six\n-r other.txt\n", null));

        assertThat(e.getMessage(), containsString("line 2"));
        assertThat(e.getMessage(), containsString("-r"));
    }
}
