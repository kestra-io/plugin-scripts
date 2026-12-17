package io.kestra.plugin.scripts.python;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.plugin.scripts.exec.AbstractExecScript;
import io.kestra.plugin.scripts.python.internals.PackageManagerType;
import io.kestra.plugin.scripts.python.internals.PythonBasedPlugin;

import io.swagger.v3.oas.annotations.media.Schema;

import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;
import io.kestra.core.models.annotations.PluginProperty;

@SuperBuilder
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractPythonExecScript extends AbstractExecScript implements PythonBasedPlugin {

    @Schema(
        title = "The container image to use for the script",
        description = "Defaults to `" + DEFAULT_IMAGE + "`. The Python version is auto-detected from the image tag when it matches the pattern `python:<version>` (e.g. `python:3.12`, `" + DEFAULT_IMAGE + "`). Tags like `latest` or custom images will not be detected.\n" +
            "If version inference fails, Kestra uses Python " + DEFAULT_PYTHON_VERSION + " for dependency resolution and cache key computation, while the interpreter available in the container may differ. Set `pythonVersion` explicitly or use a versioned Python image tag to avoid mismatches."
    )
    @Builder.Default
    @PluginProperty(group = "execution")
    protected Property<String> containerImage = Property.ofValue(DEFAULT_IMAGE);

    protected Property<List<String>> dependencies;

    protected Property<String> requirementsFile;

    protected Property<String> pythonVersion;

    @Builder.Default
    protected Property<Boolean> dependencyCacheEnabled = Property.ofValue(true);

    @Builder.Default
    protected Property<PackageManagerType> packageManager = Property.ofValue(PackageManagerType.UV);

    @Builder.Default
    protected Property<Boolean> uvAutoInstallEnabled = Property.ofValue(true);

    protected Property<String> uvInstallerVersion;

    protected Property<String> uvInstallerSha256;

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final AtomicReference<TaskRunner<?>> installRunner = new AtomicReference<>();

    @JsonIgnore
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final AtomicBoolean killed = new AtomicBoolean(false);

    /**
     * Registers the runner of the install run, or {@code null} once that run is over.
     */
    protected void registerInstallRunner(final TaskRunner<?> runner) {
        installRunner.set(runner);
        if (runner != null && killed.get()) {
            runner.kill();
        }
    }

    @Override
    public void kill() {
        killed.set(true);
        super.kill();
        final var runner = installRunner.get();
        if (runner != null) {
            runner.kill();
        }
    }
}
