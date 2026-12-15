package io.kestra.plugin.scripts.python.internals;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.executions.metrics.Timer;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.exec.scripts.models.RunnerType;

import static io.kestra.plugin.scripts.python.internals.PythonBasedPlugin.DEFAULT_PYTHON_VERSION;

public class PythonEnvironmentManager {

    /**
     * 0: TAR+GZIP
     */
    private static final int CACHE_FORMAT_VERSION = 0; // Increment the value when changing the cache format to avoid cache restoration error

    private final PythonBasedPlugin plugin;
    private final RunContext runContext;
    private final boolean isDependencyCacheEnabled;
    private final String pythonVersion;
    private final PackageManagerType packageManager;
    private final boolean uvAutoInstallEnabled;
    private final String uvInstallerVersion;
    private final String uvInstallerSha256;

    public PythonEnvironmentManager(final RunContext runContext,
        final PythonBasedPlugin plugin) throws IllegalVariableEvaluationException {
        this(runContext, plugin, runContext.render(plugin.getPackageManager()).as(PackageManagerType.class).orElse(PackageManagerType.UV));
    }

    /**
     * Creates a new {@link PythonBasedPlugin} instance.
     *
     * @param plugin The plugin for which the environment will be managed.
     */
    public PythonEnvironmentManager(final RunContext runContext,
        final PythonBasedPlugin plugin, final PackageManagerType packageManager) throws IllegalVariableEvaluationException {
        this.plugin = plugin;
        this.runContext = runContext;
        this.isDependencyCacheEnabled = runContext.render(this.plugin.getDependencyCacheEnabled()).as(Boolean.class).orElse(true);
        this.pythonVersion = runContext.render(this.plugin.getPythonVersion()).as(String.class).orElse(null);
        this.packageManager = packageManager != null ? packageManager : PackageManagerType.PIP;
        this.uvAutoInstallEnabled = runContext.render(this.plugin.getUvAutoInstallEnabled()).as(Boolean.class).orElse(true);
        this.uvInstallerVersion = runContext.render(this.plugin.getUvInstallerVersion()).as(String.class).orElse(PythonDependenciesResolver.DEFAULT_UV_INSTALLER_VERSION);
        this.uvInstallerSha256 = runContext.render(this.plugin.getUvInstallerSha256()).as(String.class).orElse(PythonDependenciesResolver.DEFAULT_UV_INSTALLER_SHA256);
    }

    public ResolvedPythonEnvironment setup(final Property<String> containerImage, final TaskRunner<?> taskRunner, final RunnerType runnerType)
        throws IllegalVariableEvaluationException, IOException {
        return setup(containerImage, taskRunner, runnerType, true);
    }

    /**
     * @param resolveInterpreter whether to resolve the interpreter; when {@code false}, the returned interpreter is {@code null}.
     */
    public ResolvedPythonEnvironment setup(final Property<String> containerImage, final TaskRunner<?> taskRunner, final RunnerType runnerType,
        final boolean resolveInterpreter) throws IllegalVariableEvaluationException, IOException {
        List<String> requirements = new ArrayList<>(runContext.render(plugin.getDependencies()).asList(String.class));
        final var rRequirementsFile = runContext.render(plugin.getRequirementsFile()).as(String.class).orElse(null);
        if (rRequirementsFile != null) {
            requirements.addAll(RequirementsFileParser.parse(new RequirementsFileLoader(runContext).load(rRequirementsFile)));
        }

        final Path localCacheDir = getLocalCacheDir();

        final PythonDependenciesResolver resolver = new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            localCacheDir,
            packageManager,
            uvInstallerVersion,
            uvInstallerSha256,
            uvAutoInstallEnabled
        );

        // Probing the local Python spawns several processes, so only do it when the version is used.
        final boolean needsTargetPythonVersion = pythonVersion != null || !requirements.isEmpty();
        final String targetPythonVersion = needsTargetPythonVersion
            ? getTargetPythonVersion(containerImage, taskRunner, runnerType)
                .or(resolver::findLocalPythonVersion)
                .orElseGet(this::logAndGetPythonDefaultVersion)
            : null;

        boolean cached = false;
        ResolvedPythonPackages resolvedPythonPackages = null;
        if (!requirements.isEmpty()) {
            final String hash = resolver.getRequirementsHashKey(targetPythonVersion, requirements);
            final long metricCacheDownloadStart = System.currentTimeMillis();

            Optional<InputStream> cacheFile = isDependencyCacheEnabled ? runContext.storage().getCacheFile(getCacheKey(), hash) : Optional.empty();

            if (cacheFile.isPresent()) {
                runContext.logger().debug("Restoring python dependencies cache for key: {}", hash);
                resolvedPythonPackages = resolver.getPythonLibs(targetPythonVersion, hash, cacheFile.get());
                runContext.logger().debug("Cache restored successfully");
                runContext.metric(Timer.of("deps.cache.download.duration", Duration.ofMillis(System.currentTimeMillis() - metricCacheDownloadStart)));
                cached = true;
            } else {
                if (isDependencyCacheEnabled) {
                    runContext.logger().debug("Could not find python dependencies cache for key: {}", hash);
                }
                resolvedPythonPackages = resolver.getPythonLibs(targetPythonVersion, hash, requirements);
            }
            runContext.logger().debug("Installed dependencies: {}", resolvedPythonPackages.packagesToString());
        }

        if (!resolveInterpreter) {
            return new ResolvedPythonEnvironment(cached, resolvedPythonPackages, null);
        }

        String pythonInterpreter = "python";
        if (taskRunner instanceof Process || RunnerType.PROCESS.equals(runnerType)) {
            // The Process runner executes commands directly on the worker host, which may only ship
            // 'python3' (Debian/Ubuntu, the standard Kestra worker image) and not the bare 'python'
            // literal. Key this on whether dependencies were actually installed, not just on whether
            // pythonVersion was explicitly set: dependencies may have just been installed against a
            // managed interpreter (e.g. uv-managed) that has no relation to whatever 'python'/'python3'
            // is on the local PATH, so the script must run with that same interpreter. Only fall back to
            // probing for an already-installed local interpreter when there is truly nothing else to go
            // on (no explicit version and no dependencies), to avoid forcing a managed-Python download
            // just to run a dependency-free script.
            pythonInterpreter = needsTargetPythonVersion
                ? resolver.getPythonPath(targetPythonVersion)
                : PackageManagerType.PIP.getPythonPath(resolver, null);
        }

        return new ResolvedPythonEnvironment(cached, resolvedPythonPackages, pythonInterpreter);
    }

    private String getCacheKey() {
        return "python-dependencies-v" + CACHE_FORMAT_VERSION + "-" + plugin.getType();
    }

    private String logAndGetPythonDefaultVersion() {
        runContext.logger().warn(
            "Could not determine Python version automatically. Using fallback version '{}' for dependency resolution and cache key computation. Set 'pythonVersion' explicitly if needed.",
            DEFAULT_PYTHON_VERSION
        );
        return DEFAULT_PYTHON_VERSION;
    }

    private String logAndGetPythonDefaultVersionForContainer(final String containerImage) {
        runContext.logger().warn(
            "Could not infer Python version from container image '{}'. Using fallback version '{}' for dependency resolution and cache key computation; container runtime Python may differ. Set 'pythonVersion' explicitly or use a versioned Python image tag.",
            containerImage,
            DEFAULT_PYTHON_VERSION
        );
        return DEFAULT_PYTHON_VERSION;
    }

    private Path getLocalCacheDir() {
        // get the parent of the working dir to avoid cleaning the cache when cleaning the working dir
        return runContext.workingDir().path().getParent();
    }

    public boolean isCacheEnabled() {
        return isDependencyCacheEnabled;
    }

    public void uploadCache(final RunContext runContext, final ResolvedPythonPackages resolvedPythonPackages) {
        try {
            final long start = System.currentTimeMillis();
            runContext.logger().debug("Uploading python dependencies cache for key: {}", resolvedPythonPackages.hash());
            File cache = resolvedPythonPackages.toZippedArchive(runContext.workingDir());
            runContext.storage().putCacheFile(cache, getCacheKey(), resolvedPythonPackages.hash());
            runContext.logger().debug("Cache uploaded successfully (size: {} bytes)", cache.length());
            runContext.metric(Timer.of("deps.cache.upload.duration", Duration.ofMillis(System.currentTimeMillis() - start)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Optional<String> getTargetPythonVersion(final Property<String> containerImage, final TaskRunner<?> taskRunner, final RunnerType runnerType)
        throws IllegalVariableEvaluationException {
        String pyVersion = null;
        if (pythonVersion != null) {
            pyVersion = pythonVersion;
        } else if (!(taskRunner instanceof Process || RunnerType.PROCESS.equals(runnerType))) {
            String container = runContext.render(containerImage).as(String.class).orElse(null);
            pyVersion = PythonVersionParser.parsePyVersionFromDockerImage(container)
                .filter(PythonEnvironmentManager::looksLikePythonVersion)
                .orElse(null);
            if (pyVersion == null) {
                pyVersion = logAndGetPythonDefaultVersionForContainer(container);
            }
        }
        return Optional.ofNullable(pyVersion);
    }

    /**
     * Returns true if the version looks like a real Python version (single-digit major from 2, so future majors keep working).
     * This filters out non-Python version tags (e.g. "0.0.10" from a custom image)
     * that the parser extracted because the image name contained "python".
     */
    static boolean looksLikePythonVersion(String version) {
        try {
            var major = Integer.parseInt(version.split("\\.")[0]);
            return major >= 2 && major <= 9;
        } catch (NumberFormatException e) {
            // Timestamp tags overflow an int, they are not Python versions
            return false;
        }
    }

    /**
     * Resolved Python Environment with Interpreter and Packages.
     *
     * @param cached whether the python packages was resolved from cache.
     * @param packages the python packages
     * @param interpreter the python interpreter, {@code null} when setup was asked not to resolve one.
     */
    public record ResolvedPythonEnvironment(
        boolean cached,
        ResolvedPythonPackages packages,
        String interpreter) {
    }
}
