package io.kestra.plugin.scripts.python.internals;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.node.TextNode;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.models.executions.metrics.Timer;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.core.runner.Process;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.python.internals.PythonRunnerInstaller.PendingInstall;
import io.kestra.plugin.scripts.runner.docker.Docker;

import static io.kestra.plugin.scripts.python.internals.PythonBasedPlugin.DEFAULT_PYTHON_VERSION;

public class PythonEnvironmentManager {

    /**
     * 0: TAR+GZIP
     * 1: the install location (worker or task runner) is part of the key
     */
    private static final int CACHE_FORMAT_VERSION = 1; // Increment the value when changing the cache format to avoid cache restoration error

    private final PythonBasedPlugin plugin;
    private final RunContext runContext;
    private final boolean isDependencyCacheEnabled;
    private final String pythonVersion;
    private final PackageManagerType packageManager;
    private final boolean uvAutoInstallEnabled;
    private final String uvInstallerVersion;
    private final String uvInstallerSha256;
    private boolean installedInRunner;
    private String cacheImage;
    private Duration installElapsed = Duration.ZERO;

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

    public ResolvedPythonEnvironment setup(final Property<String> containerImage, final TaskRunner<?> effectiveRunner)
        throws IllegalVariableEvaluationException, IOException {
        return setup(containerImage, effectiveRunner, true);
    }

    /**
     * Resolves the dependencies from the cache, or installs them on the worker for the Process runner; any other runner gets a {@link PendingInstall} on a cache miss.
     *
     * @param effectiveRunner the runner the script will run on, as returned by {@link CommandsWrapper#getTaskRunner()}.
     * @param resolveInterpreter whether to resolve the interpreter; when {@code false}, the returned interpreter is {@code null}.
     */
    public ResolvedPythonEnvironment setup(final Property<String> containerImage, final TaskRunner<?> effectiveRunner,
        final boolean resolveInterpreter) throws IllegalVariableEvaluationException, IOException {
        final var onWorker = effectiveRunner instanceof Process;
        this.installedInRunner = !onWorker;
        this.cacheImage = onWorker ? null : imageOf(effectiveRunner, containerImage);

        var requirements = new ArrayList<>(runContext.render(plugin.getDependencies()).asList(String.class));
        final var rRequirementsFile = runContext.render(plugin.getRequirementsFile()).as(String.class).orElse(null);
        if (rRequirementsFile != null) {
            requirements.addAll(RequirementsFileParser.parse(new RequirementsFileLoader(runContext).load(rRequirementsFile)));
        }

        final var resolver = newResolver();

        // Probing the local Python spawns several processes, so only do it when the version is used.
        final var needsTargetPythonVersion = pythonVersion != null || !requirements.isEmpty();
        String targetPythonVersion = null;
        if (needsTargetPythonVersion) {
            final var declared = getTargetPythonVersion(containerImage, onWorker);
            targetPythonVersion = onWorker
                ? declared.or(resolver::findLocalPythonVersion).orElseGet(this::logAndGetPythonDefaultVersion)
                : declared.orElseGet(this::logAndGetPythonDefaultVersion);
        }

        boolean cached = false;
        ResolvedPythonPackages resolvedPythonPackages = null;
        PendingInstall pendingInstall = null;
        if (!requirements.isEmpty()) {
            final var hash = resolver.getRequirementsHashKey(targetPythonVersion, requirements);
            final var metricCacheDownloadStart = System.currentTimeMillis();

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
                if (onWorker) {
                    resolvedPythonPackages = resolver.getPythonLibs(targetPythonVersion, hash, requirements);
                } else {
                    pendingInstall = new PendingInstall(
                        List.copyOf(requirements),
                        hash,
                        targetPythonVersion,
                        runContext.workingDir().path().resolve(PythonDependenciesResolver.WORKING_DIR_ADDITIONAL_PYTHON_LIB)
                    );
                }
            }
            if (resolvedPythonPackages != null) {
                runContext.logger().debug("Installed dependencies: {}", resolvedPythonPackages.packagesToString());
            }
        }

        if (!resolveInterpreter) {
            return new ResolvedPythonEnvironment(cached, resolvedPythonPackages, null, pendingInstall);
        }

        String pythonInterpreter = "python";
        if (onWorker) {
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

        return new ResolvedPythonEnvironment(cached, resolvedPythonPackages, pythonInterpreter, pendingInstall);
    }

    /** Runs the pending install in the task runner, restores the packages on the worker and fills the cache; does nothing without a pending install. */
    public ResolvedPythonEnvironment installInRunner(final ResolvedPythonEnvironment environment, final CommandsWrapper commands,
        final Consumer<TaskRunner<?>> onInstallRunner) throws Exception {
        final var pending = environment.pendingInstall();
        if (pending == null) {
            return environment;
        }

        final var start = System.currentTimeMillis();
        final Path archive;
        try {
            archive = new PythonRunnerInstaller(runContext).install(commands, pending, packageManager, onInstallRunner);
        } catch (Exception installError) {
            // The install error stays the one reported; the task fails either way, before anything is restored or written.
            try {
                cleanUpWorkingDirectory();
            } catch (IOException cleanUpError) {
                installError.addSuppressed(cleanUpError);
            }
            throw installError;
        }
        try {
            cleanUpWorkingDirectory();
        } catch (IOException e) {
            throw new KestraRuntimeException(
                "Could not clean up the working directory after installing Python dependencies inside the task runner: " + relativePath(e)
                    + ". Check that the task runner image does not change file permissions in the working directory.",
                e
            );
        }
        final ResolvedPythonPackages packages;
        try (var in = Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)) {
            packages = newResolver().getPythonLibs(pending.version(), pending.hash(), in);
        } finally {
            Files.deleteIfExists(archive);
        }
        installElapsed = Duration.ofMillis(System.currentTimeMillis() - start);
        runContext.logger().debug("Installed dependencies: {}", packages.packagesToString());

        if (isDependencyCacheEnabled) {
            uploadCache(runContext, packages);
        }
        return new ResolvedPythonEnvironment(false, packages, environment.interpreter(), null);
    }

    // The install run may leave links in a mounted working directory, where the worker writes next
    void cleanUpWorkingDirectory() throws IOException {
        PythonDependenciesResolver.removeNonRegularEntries(runContext.workingDir().path());
    }

    private String relativePath(final IOException e) {
        final var workingDir = runContext.workingDir().path();
        if (e instanceof FileSystemException fileException && fileException.getFile() != null) {
            final var file = Path.of(fileException.getFile());
            return file.startsWith(workingDir) ? workingDir.relativize(file).toString() : file.getFileName().toString();
        }
        return workingDir.getFileName().toString();
    }

    // The task timeout covers the install run and the main run together
    public CommandsWrapper withRemainingTimeout(final CommandsWrapper commands) {
        final var timeout = commands.getTimeout();
        if (timeout == null || installElapsed.isZero()) {
            return commands;
        }
        return commands.withTimeout(remainingTimeout(timeout, installElapsed));
    }

    static Duration remainingTimeout(final Duration timeout, final Duration elapsed) {
        final var remaining = timeout.minus(elapsed);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new IllegalStateException("The task timeout (" + timeout + ") was used up by the installation of the Python dependencies. Increase `timeout`.");
        }
        return remaining;
    }

    private PythonDependenciesResolver newResolver() {
        return new PythonDependenciesResolver(
            runContext.logger(),
            runContext.workingDir(),
            getLocalCacheDir(),
            packageManager,
            uvInstallerVersion,
            uvInstallerSha256,
            uvAutoInstallEnabled
        );
    }

    private String getCacheKey() {
        return cacheKey(plugin.getType(), installedInRunner, cacheImage);
    }

    // Packages built on the worker, in a runner or in a given image target different interpreters: they never share an entry
    static String cacheKey(final String pluginType, final boolean installedInRunner, final String image) {
        final var location = installedInRunner ? "runner" + (image == null ? "" : "-" + sha256Prefix(image)) : "worker";
        return "python-dependencies-v" + CACHE_FORMAT_VERSION + "-" + location + "-" + pluginType;
    }

    private static String sha256Prefix(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // The image of the runner itself wins over the task one, like when the runner starts.
    private String imageOf(final TaskRunner<?> runner, final Property<String> containerImage) throws IllegalVariableEvaluationException {
        final var runnerImage = runnerImage(runner);
        if (runnerImage != null && !runnerImage.isBlank()) {
            return runContext.render(runnerImage);
        }
        return runContext.render(containerImage).as(String.class).orElse(null);
    }

    // Runners that are not on the classpath (cloud runners) are only known by their serialized form.
    private String runnerImage(final TaskRunner<?> runner) {
        if (runner instanceof Docker docker) {
            return docker.getImage();
        }
        if (runner != null && JacksonMapper.ofJson().valueToTree(runner).path("image") instanceof TextNode image) {
            return image.asText();
        }
        runContext.logger().debug("The task runner has no `image` property: the container image of the task is used for the dependency cache key");
        return null;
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

    // Packages installed in the runner are uploaded right after the install instead
    public void uploadCacheAfterRun(final ResolvedPythonEnvironment environment) {
        if (isDependencyCacheEnabled && environment.packages() != null && !environment.cached() && !installedInRunner) {
            uploadCache(runContext, environment.packages());
        }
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

    private Optional<String> getTargetPythonVersion(final Property<String> containerImage, final boolean onWorker)
        throws IllegalVariableEvaluationException {
        String pyVersion = null;
        if (pythonVersion != null) {
            pyVersion = pythonVersion;
        } else if (!onWorker) {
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
     * @param pendingInstall the install still to run in the task runner, {@code null} when there is none.
     */
    public record ResolvedPythonEnvironment(
        boolean cached,
        ResolvedPythonPackages packages,
        String interpreter,
        PendingInstall pendingInstall) {

        public ResolvedPythonEnvironment(boolean cached, ResolvedPythonPackages packages, String interpreter) {
            this(cached, packages, interpreter, null);
        }

        /** @return where the packages are, or will be once installed; {@code null} without dependencies. */
        public Path packagesPath() {
            if (packages != null) {
                return packages.path();
            }
            return pendingInstall != null ? pendingInstall.libDir() : null;
        }
    }
}
