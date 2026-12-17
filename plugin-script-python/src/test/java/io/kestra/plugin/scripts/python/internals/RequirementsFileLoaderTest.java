package io.kestra.plugin.scripts.python.internals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.flows.Flow;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.storages.StorageInterface;
import io.kestra.core.tenant.TenantService;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.scripts.python.Script;

import jakarta.inject.Inject;

import static io.kestra.core.utils.TestsUtils.mockRunContext;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
class RequirementsFileLoaderTest {

    @Inject
    RunContextFactory runContextFactory;

    @Inject
    StorageInterface storageInterface;

    private RunContext newRunContext() throws Exception {
        var task = Script.builder()
            .id("requirements-loader-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .build();
        return mockRunContext(runContextFactory, task, Map.of());
    }

    private static ByteArrayInputStream bytes(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void shouldLoadFromWorkingDirectory() throws Exception {
        var runContext = newRunContext();
        runContext.workingDir().createFile("sub/requirements.txt", "six\n".getBytes(StandardCharsets.UTF_8));

        assertThat(new RequirementsFileLoader(runContext).load("sub/requirements.txt"), is("six\n"));
    }

    @Test
    void shouldFallBackToNamespaceFilesOfTheFlowNamespace() throws Exception {
        var runContext = newRunContext();
        runContext.storage().namespace().putFile(Path.of("requirements-" + runContext.flowInfo().id() + ".txt"), bytes("idna\n"));

        assertThat(new RequirementsFileLoader(runContext).load("requirements-" + runContext.flowInfo().id() + ".txt"), is("idna\n"));
    }

    @Test
    void shouldLoadNamespaceFileWhenTheNamespaceContainsAnUnderscore() throws Exception {
        var task = Script.builder()
            .id("requirements-loader-" + UUID.randomUUID())
            .type(Script.class.getName())
            .script(Property.ofValue("print('hello')"))
            .build();
        var flow = Flow.builder()
            .id("underscore")
            .namespace("my_team." + UUID.randomUUID().toString().replace("-", ""))
            .tenantId(TenantService.MAIN_TENANT)
            .revision(1)
            .tasks(List.of(task))
            .build();
        var execution = TestsUtils.mockExecution(flow, Map.of(), null);
        var runContext = runContextFactory.of(flow, task, execution, TestsUtils.mockTaskRun(execution, task));
        var name = "requirements-" + UUID.randomUUID() + ".txt";
        runContext.storage().namespace().putFile(Path.of(name), bytes("underscore\n"));

        assertThat(new RequirementsFileLoader(runContext).load(name), is("underscore\n"));
    }

    @Test
    void shouldLoadFromNsfileUriWithEmptyAuthority() throws Exception {
        var runContext = newRunContext();
        var name = "nsfile-" + UUID.randomUUID() + ".txt";
        runContext.storage().namespace().putFile(Path.of(name), bytes("certifi\n"));

        assertThat(new RequirementsFileLoader(runContext).load("nsfile:///" + name), is("certifi\n"));
    }

    @Test
    void shouldLoadFromNsfileUriOfAnotherNamespace() throws Exception {
        var runContext = newRunContext();
        var name = "nsfile-other-" + UUID.randomUUID() + ".txt";
        var other = "other." + UUID.randomUUID().toString().replace("-", "");
        runContext.storage().namespace().putFile(Path.of(name), bytes("own-namespace\n"));
        runContext.storage().namespace(other).putFile(Path.of(name), bytes("other-namespace\n"));

        assertThat(new RequirementsFileLoader(runContext).load("nsfile://" + other + "/" + name), is("other-namespace\n"));
        assertThat(new RequirementsFileLoader(runContext).load("nsfile:///" + name), is("own-namespace\n"));
    }

    @Test
    void shouldNameTheNamespaceWhenTheNsfileIsMissing() throws Exception {
        var e = assertThrows(
            IllegalArgumentException.class,
            () -> new RequirementsFileLoader(newRunContext()).load("nsfile://other.ns/missing-" + UUID.randomUUID() + ".txt")
        );

        assertThat(e.getMessage(), containsString("other.ns"));
    }

    @Test
    void shouldLoadFromKestraUri() throws Exception {
        var runContext = newRunContext();
        var uri = storageInterface.put(TenantService.MAIN_TENANT, null, new URI("/file/storage/tests/requirements-" + UUID.randomUUID() + ".txt"), bytes("six\n"));

        assertThat(new RequirementsFileLoader(runContext).load(uri.toString()), is("six\n"));
    }

    @Test
    void shouldFailWhenTheFileIsMissingNamingBothLocations() throws Exception {
        var e = assertThrows(IllegalArgumentException.class, () -> new RequirementsFileLoader(newRunContext()).load("missing.txt"));

        assertThat(e.getMessage(), containsString("working directory"));
        assertThat(e.getMessage(), containsString("namespace files"));
    }

    @Test
    void shouldRejectPathsEscapingTheWorkingDirectory() throws Exception {
        var loader = new RequirementsFileLoader(newRunContext());

        var e = assertThrows(IllegalArgumentException.class, () -> loader.load("../requirements.txt"));
        assertThat(e.getMessage(), containsString("outside the task working directory"));
    }

    @Test
    void shouldRejectAbsolutePathsAndFileUris() throws Exception {
        var loader = new RequirementsFileLoader(newRunContext());

        var absolute = assertThrows(IllegalArgumentException.class, () -> loader.load("/etc/passwd"));
        assertThat(absolute.getMessage(), containsString("absolute paths are not allowed"));

        var fileUri = assertThrows(IllegalArgumentException.class, () -> loader.load("file:///etc/passwd"));
        assertThat(fileUri.getMessage(), containsString("Unsupported"));
    }

    @Test
    void shouldRejectASymlinkedFilePointingOutsideTheWorkingDirectory() throws Exception {
        var runContext = newRunContext();
        var outside = Files.createTempFile("outside-requirements", ".txt");
        try {
            Files.writeString(outside, "six\n");
            assumeSymlinkCreated(runContext.workingDir().path().resolve("link.txt"), outside);

            var e = assertThrows(IllegalArgumentException.class, () -> new RequirementsFileLoader(runContext).load("link.txt"));
            assertThat(e.getMessage(), containsString("outside the task working directory"));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void shouldRejectAFileBehindASymlinkedDirectoryPointingOutsideTheWorkingDirectory() throws Exception {
        var runContext = newRunContext();
        var outsideDir = Files.createTempDirectory("outside-requirements");
        try {
            Files.writeString(outsideDir.resolve("requirements.txt"), "six\n");
            assumeSymlinkCreated(runContext.workingDir().path().resolve("linked-dir"), outsideDir);

            var e = assertThrows(IllegalArgumentException.class, () -> new RequirementsFileLoader(runContext).load("linked-dir/requirements.txt"));
            assertThat(e.getMessage(), containsString("outside the task working directory"));
        } finally {
            Files.deleteIfExists(outsideDir.resolve("requirements.txt"));
            Files.deleteIfExists(outsideDir);
        }
    }

    @Test
    void shouldRejectAFileLargerThanTheLimit() throws Exception {
        var runContext = newRunContext();
        runContext.workingDir().createFile("big.txt", ("a".repeat(1024) + "\n").repeat(1025).getBytes(StandardCharsets.UTF_8));

        var e = assertThrows(IllegalArgumentException.class, () -> new RequirementsFileLoader(runContext).load("big.txt"));
        assertThat(e.getMessage(), containsString("1 MiB"));
    }

    private static void assumeSymlinkCreated(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this filesystem");
        }
    }
}
