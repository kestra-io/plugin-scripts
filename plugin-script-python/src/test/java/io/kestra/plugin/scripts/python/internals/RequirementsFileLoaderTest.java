package io.kestra.plugin.scripts.python.internals;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.storages.StorageInterface;
import io.kestra.core.tenant.TenantService;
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
    void shouldLoadFromNsfileUriWithEmptyAuthority() throws Exception {
        var runContext = newRunContext();
        var name = "nsfile-" + UUID.randomUUID() + ".txt";
        runContext.storage().namespace().putFile(Path.of(name), bytes("certifi\n"));

        assertThat(new RequirementsFileLoader(runContext).load("nsfile:///" + name), is("certifi\n"));
    }

    @Test
    void shouldLoadFromKestraUri() throws Exception {
        var runContext = newRunContext();
        URI uri = storageInterface.put(TenantService.MAIN_TENANT, null, new URI("/file/storage/tests/requirements-" + UUID.randomUUID() + ".txt"), bytes("six\n"));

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
}
