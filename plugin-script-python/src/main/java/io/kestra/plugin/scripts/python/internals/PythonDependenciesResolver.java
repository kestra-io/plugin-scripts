package io.kestra.plugin.scripts.python.internals;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.slf4j.Logger;

import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.runners.WorkingDir;

/**
 * Service for resolving python and installing packages.
 */
public class PythonDependenciesResolver {

    private static final String HOME_ENV = resolveHomeDirectory(System::getenv);
    private static final String PATH_ENV = System.getenv("PATH");
    static final String WORKING_DIR_ADDITIONAL_PYTHON_LIB = ".kestra_additional_python_lib";

    // Bounds the extraction of an archive built outside the worker.
    static final int MAX_ARCHIVE_ENTRIES = 500_000;
    static final long MAX_ARCHIVE_EXTRACTED_BYTES = 16L * 1024 * 1024 * 1024;

    // Worker variables uv needs to reach the network: these commands clear the environment first, so a proxy or CA would not reach uv.
    static final List<String> UV_ENV_PASSTHROUGH = List.of(
        "UV_NATIVE_TLS",
        "UV_SYSTEM_CERTS",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "CURL_CA_BUNDLE",
        "HTTPS_PROXY",
        "https_proxy",
        "HTTP_PROXY",
        "http_proxy",
        "ALL_PROXY",
        "all_proxy",
        "NO_PROXY",
        "no_proxy"
    );

    /**
     * Resolves the user home directory in an OS-independent way.
     * <p>
     * Windows does not define {@code HOME} — it uses {@code USERPROFILE} — so reading {@code HOME}
     * alone yields {@code null} there, which then fails as a {@link NullPointerException} both when
     * building the default uv path and when passing the value to a {@link ProcessBuilder}
     * environment, which rejects null values.
     *
     * @param env the environment lookup, {@code System::getenv} in production.
     * @return the home directory; never {@code null}, as {@code user.home} is always set by the JVM.
     */
    static String resolveHomeDirectory(final Function<String, String> env) {
        return firstNonBlank(env.apply("HOME"))
            .or(() -> firstNonBlank(env.apply("USERPROFILE")))
            .orElseGet(() -> System.getProperty("user.home"));
    }

    private static Optional<String> firstNonBlank(final String value) {
        return Optional.ofNullable(value).filter(candidate -> !candidate.isBlank());
    }

    static void applyUvPassthroughEnvironment(final Map<String, String> env, final Map<String, String> source) {
        for (var name : UV_ENV_PASSTHROUGH) {
            firstNonBlank(source.get(name)).ifPresent(value -> env.put(name, value));
        }
    }

    void applyUvPassthroughEnvironment(final Map<String, String> env) {
        applyUvPassthroughEnvironment(env, workerEnvironment());
    }

    protected Map<String, String> workerEnvironment() {
        return System.getenv();
    }

    /**
     * Finds an executable file on the worker's {@code PATH} without starting it, which would cost a process per task.
     */
    static Optional<Path> findExecutableOnPath(final String command) {
        if (PATH_ENV == null) {
            return Optional.empty();
        }

        List<String> names = File.separatorChar == '\\' ? List.of(command, command + ".exe") : List.of(command);
        for (String dir : PATH_ENV.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String name : names) {
                try {
                    Path candidate = Path.of(dir, name);
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        return Optional.of(candidate);
                    }
                } catch (InvalidPathException | SecurityException ignored) {
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Pinned version of the uv installer downloaded when 'uv' is not already available on the worker.
     * The rolling URL 'https://astral.sh/uv/install.sh' always serves the latest installer, so pinning
     * a version and verifying its checksum against a compile-time constant would be meaningless there.
     * Instead, we use the immutable per-version URL 'https://astral.sh/uv/&lt;version&gt;/install.sh',
     * which redirects to a stable GitHub release asset.
     * <p>
     * Both the version and the expected hash below can be overridden via {@link PythonBasedPlugin}
     * properties so operators can bump 'uv' without waiting for a plugin release.
     */
    protected static final String DEFAULT_UV_INSTALLER_VERSION = "0.11.26";

    /**
     * SHA-256 of 'https://astral.sh/uv/0.11.26/install.sh', obtained by running:
     * {@code curl -sL https://astral.sh/uv/0.11.26/install.sh | sha256sum}
     * on 2026-07-03. Update alongside {@link #DEFAULT_UV_INSTALLER_VERSION} when bumping the pinned version.
     */
    protected static final String DEFAULT_UV_INSTALLER_SHA256 = "92fa9085d24c214bb4445cc1da8c15ca9cca8cffb34726240fa08c5302e94ccc";

    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 10_000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 30_000;
    // setReadTimeout only bounds silence between individual reads, not the whole transfer, so a slow
    // trickle could otherwise hold the worker thread well past DOWNLOAD_READ_TIMEOUT_MS. This caps the
    // total wall-clock time of the download regardless of how the bytes trickle in.
    private static final long DOWNLOAD_TOTAL_TIMEOUT_MS = 60_000;
    // The real 'uv' installer is ~70KB; this is a generous safety cap against a slow or malicious endpoint
    // streaming an unbounded response, not an expected size.
    private static final long MAX_INSTALLER_SIZE_BYTES = 5L * 1024 * 1024;

    protected final Logger logger;
    protected final WorkingDir workingDir;
    private final Path localCacheDir;
    private String uvCmd;
    private final PackageManagerType packageManagerType;
    private final String uvInstallerVersion;
    private final String uvInstallerSha256;
    private final boolean uvAutoInstallEnabled;

    /**
     * Creates a new {@link PythonDependenciesResolver} instance.
     *
     * @param logger The logger instance.
     * @param workingDir The {@link WorkingDir}.
     * @param localCacheDir The local cache directory.
     * @param packageManagerType The package manager type to use.
     */
    public PythonDependenciesResolver(final Logger logger, final WorkingDir workingDir, final Path localCacheDir, final PackageManagerType packageManagerType) {
        this(logger, workingDir, localCacheDir, packageManagerType, DEFAULT_UV_INSTALLER_VERSION, DEFAULT_UV_INSTALLER_SHA256, true);
    }

    /**
     * Creates a new {@link PythonDependenciesResolver} instance.
     *
     * @param logger The logger instance.
     * @param workingDir The {@link WorkingDir}.
     * @param localCacheDir The local cache directory.
     * @param packageManagerType The package manager type to use.
     * @param uvInstallerVersion The pinned 'uv' version whose installer will be downloaded and verified, if needed.
     * @param uvInstallerSha256 The expected SHA-256 of the versioned 'uv' installer script.
     * @param uvAutoInstallEnabled Whether 'uv' may be downloaded and installed automatically when absent from the worker.
     */
    public PythonDependenciesResolver(final Logger logger, final WorkingDir workingDir, final Path localCacheDir, final PackageManagerType packageManagerType,
        final String uvInstallerVersion, final String uvInstallerSha256, final boolean uvAutoInstallEnabled) {
        this.workingDir = Objects.requireNonNull(workingDir, "workingDir cannot be null");
        this.logger = Objects.requireNonNull(logger, "logger cannot be null");
        this.localCacheDir = Objects.requireNonNull(localCacheDir, "localCacheDir cannot be null");
        this.packageManagerType = Objects.requireNonNull(packageManagerType, "packageManagerType cannot be null");
        this.uvInstallerVersion = Objects.requireNonNull(uvInstallerVersion, "uvInstallerVersion cannot be null");
        this.uvInstallerSha256 = Objects.requireNonNull(uvInstallerSha256, "uvInstallerSha256 cannot be null").trim().toLowerCase(Locale.ROOT);
        this.uvAutoInstallEnabled = uvAutoInstallEnabled;
    }

    /**
     * Gets the path for the Python interpreter.
     *
     * Uses different logic based on the `packageManager` property.
     * - If packageManager is 'UV': attempts to find and install the specified Python version.
     * - If packageManager is 'PIP': tries to find a system-wide Python interpreter.
     *
     * @param version The desired Python version (may be null).
     * @return The path to the Python interpreter.
     * @throws KestraRuntimeException If a suitable interpreter cannot be found or installed.
     */
    public String getPythonPath(final String version) {
        return packageManagerType.getPythonPath(this, version);
    }

    /**
     * Finds the version of the local Python installation.
     *
     * @return an {@link Optional} containing the version string (e.g., {@code "3.12.3"})
     *         if Python is installed and the version can be determined; otherwise, an empty {@link Optional}
     */
    public Optional<String> findLocalPythonVersion() {
        if (packageManagerType == PackageManagerType.PIP) {
            logger.debug("Find local python version using system python");
            try {
                ExecExitStatus execExitStatus = execCommandAndGetStdOut(List.of("python3", "--version"));
                if (execExitStatus.isSuccess()) {
                    return execExitStatus.stdOuts().stream().findFirst()
                        .map(version -> version.replaceFirst("Python ", ""));
                }
                return Optional.empty();
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                logger.debug("Failed to get python version", e);
                return Optional.empty();
            }
        }

        Optional<String> python = findPython(null);
        if (python.isPresent()) {
            logger.debug("Find local python version");
            try {
                ExecExitStatus execExitStatus = execCommandAndGetStdOut(List.of(python.get(), "--version"));
                if (execExitStatus.isSuccess()) {
                    return execExitStatus.stdOuts().stream().findFirst()
                        .map(version -> version.replaceFirst("Python ", ""));
                }
                return Optional.empty();
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new KestraRuntimeException("Failed to wait for '" + python.get() + " --version' command. Error " + e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * Restores and get the resolved pythons packages from the given input stream.
     *
     * @param version The python version.
     * @param hash The versioned requirement hash.
     * @param stream The {@link InputStream}.
     * @return The {@link ResolvedPythonPackages}.
     * @throws IOException if an error occurred while reading the {@code stream}.
     */
    public ResolvedPythonPackages getPythonLibs(final String version, final String hash, final InputStream stream) throws IOException {
        return getPythonLibs(version, hash, stream, MAX_ARCHIVE_ENTRIES, MAX_ARCHIVE_EXTRACTED_BYTES);
    }

    ResolvedPythonPackages getPythonLibs(final String version, final String hash, final InputStream stream,
        final int maxEntries, final long maxExtractedBytes) throws IOException {
        final var workingDirPath = workingDir.path();
        final var libDirPath = workingDirPath.resolve(WORKING_DIR_ADDITIONAL_PYTHON_LIB).normalize();
        final var lockFilePath = workingDirPath.resolve(getRequirementTxtFilename(hash)).normalize();
        var totalBytes = 0L;
        var entries = 0;

        // Whatever is already at these paths is removed first, without following links, so only entries created here are used
        deleteWithoutFollowingLinks(libDirPath);
        deleteWithoutFollowingLinks(lockFilePath);
        deleteWithoutFollowingLinks(workingDirPath.resolve(PythonRunnerInstaller.SCRATCH_DIR));
        Files.createDirectories(libDirPath);

        try (
            var gzis = new GzipCompressorInputStream(stream);
            var tais = new TarArchiveInputStream(gzis)
        ) {
            TarArchiveEntry entry;
            while ((entry = tais.getNextEntry()) != null) {
                if (++entries > maxEntries) {
                    throw new IOException(
                        "The Python dependencies archive has more than " + maxEntries + " entries. "
                            + "Reduce the number of dependencies, or use an image with the packages pre-installed."
                    );
                }

                final var entryName = entry.getName();
                final var lockFile = entryName.equals(ResolvedPythonPackages.REQUIREMENTS_TXT);
                final var outputPath = lockFile ? lockFilePath : libDirPath.resolve(entryName).normalize();

                // Only regular files and directories are restored, never links
                if (entry.isSymbolicLink() || entry.isLink() || entry.isCharacterDevice() || entry.isBlockDevice() || entry.isFIFO()) {
                    logger.trace("Skipping non-regular entry '{}'", entryName);
                    continue;
                }

                // The entry must stay inside the working directory (the lock file) or the packages directory
                if (!(lockFile ? outputPath.startsWith(workingDirPath) : outputPath.startsWith(libDirPath))) {
                    logger.trace("Skipping entry '{}'", entryName);
                    continue;
                }

                if (entry.isDirectory()) {
                    createDirectoriesWithoutLinks(workingDirPath, outputPath);
                } else {
                    createDirectoriesWithoutLinks(workingDirPath, outputPath.getParent());
                    try (var os = Files.newOutputStream(outputPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        totalBytes += copyAtMost(tais, os, maxExtractedBytes - totalBytes, maxExtractedBytes);
                    }
                    try {
                        final var view = Files.getFileAttributeView(outputPath, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                        if (view != null) {
                            view.setPermissions(UnixModeToPosixFilePermissions.toPosixPermissions(entry.getMode()));
                        }
                    } catch (UnsupportedOperationException | IOException e) {
                        // File system does not support POSIX permissions (e.g., Windows)
                    }
                }
            }
        }

        return new ResolvedPythonPackages(
            workingDir.resolve(Path.of(WORKING_DIR_ADDITIONAL_PYTHON_LIB)),
            workingDir.resolve(Path.of(getRequirementTxtFilename(hash))),
            hash,
            version
        );
    }

    static void deleteWithoutFollowingLinks(final Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        // walkFileTree does not follow links: a link is deleted itself, never its target
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path dir, final IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void removeNonRegularEntries(final Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) {
                    Files.delete(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    // Creates the missing directories one level at a time, and refuses any existing link on the way down from the root.
    private static void createDirectoriesWithoutLinks(final Path root, final Path directory) throws IOException {
        var current = root;
        for (final var name : root.relativize(directory)) {
            current = current.resolve(name);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Cannot restore the Python dependencies: '" + current + "' is not a plain directory.");
                }
            } else {
                Files.createDirectory(current);
            }
        }
    }

    private static long copyAtMost(final InputStream in, final OutputStream out, final long limit, final long maxExtractedBytes) throws IOException {
        final var buffer = new byte[8192];
        var copied = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            copied += read;
            if (copied > limit) {
                throw new IOException(
                    "The Python dependencies archive is larger than " + (maxExtractedBytes >= (1L << 30) ? (maxExtractedBytes >> 30) + " GiB" : maxExtractedBytes + " bytes") + " once extracted. "
                        + "Reduce the size of the dependencies, or use an image with the packages pre-installed."
                );
            }
            out.write(buffer, 0, read);
        }
        return copied;
    }

    protected static String getRequirementTxtFilename(String hash) {
        // Prefix with 'hash' to avoid file name collision
        return hash + "-" + ResolvedPythonPackages.REQUIREMENTS_TXT;
    }

    public ResolvedPythonPackages getPythonLibs(final String version, final String hash, final List<String> requirements) throws IOException {
        final Path pythonLibDir = workingDir.resolve(Path.of(WORKING_DIR_ADDITIONAL_PYTHON_LIB));

        if (!packageManagerType.isAvailable(this)) {
            if (packageManagerType == PackageManagerType.UV) {
                logger.warn("UV not available, falling back to PIP");
                PackageManagerType fallback = PackageManagerType.PIP;
                String pythonPath = fallback.getPythonPath(this, version);
                return fallback.installPackages(this, pythonPath, version, hash, requirements, pythonLibDir);
            }
        }

        String pythonPath = getPythonPath(version);
        return packageManagerType.installPackages(this, pythonPath, version, hash, requirements, pythonLibDir);
    }

    public Path createRequirementInFileAndGetPath(String version, String hash, List<String> requirements) throws IOException {
        // prefix with hash to avoid file name collision
        Path in = workingDir.createFile(hash + "-" + ResolvedPythonPackages.REQUIREMENTS_IN);
        Files.write(in, normalizeRequirements(version, requirements), StandardCharsets.UTF_8);
        return in;
    }

    /**
     * Computes the lower-case hex-encoded SHA-256 digest of the given bytes.
     *
     * @param bytes The bytes to hash.
     * @return the SHA-256 hash, hex-encoded and lower-cased.
     */
    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes)).toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new KestraRuntimeException(e);
        }
    }

    /**
     * Computes the SHA-256 hash for the given python version and dependencies requirements.
     * <p>
     * The returned hash key can be used as cached-key.
     *
     * @param version The python version.
     * @param requirements The python package requirements.
     * @return the SHA-256 hash.
     */
    public String getRequirementsHashKey(final String version, final List<String> requirements) {
        List<String> inReqList = normalizeRequirements(version, requirements);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String line : inReqList) {
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            byte[] bytes = digest.digest();
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new KestraRuntimeException(e);
        }
    }

    private List<String> normalizeRequirements(String version, List<String> requirements) {
        List<String> inReqList = new ArrayList<>(requirements);
        Collections.sort(requirements);
        inReqList.addFirst("#pyversion: " + version);
        return inReqList;
    }

    protected ExecExitStatus execCommandAndGetStdOut(List<String> command) throws IOException, InterruptedException {
        return execCommandAndGetStdOut(command, null);
    }

    private ExecExitStatus execCommandAndGetStdOut(List<String> command, Function<ProcessBuilder, ProcessBuilder> modifier) throws IOException, InterruptedException {
        logger.debug("Executing command: {}", String.join(" ", command));
        // nosemgrep: java.lang.security.audit.command-injection-process-builder.command-injection-process-builder -- argument list, no shell
        ProcessBuilder builder = new ProcessBuilder(command)
            .redirectErrorStream(false); // keep stderr separate for error handling

        if (modifier != null) {
            builder = modifier.apply(builder);
        }

        Process process = builder.start();

        List<String> outs = new ArrayList<>();
        List<String> errs = Collections.synchronizedList(new ArrayList<>());
        // A blocking read on a process pipe pins a virtual thread's carrier for the whole install
        Thread stdoutLogger = Thread.ofPlatform().daemon().name("python-dep-resolver-log-out")
            .start(() -> logStream(process.getInputStream(), false, outs::add));

        Thread stderrLogger = Thread.ofPlatform().daemon().name("python-dep-resolver-log-err")
            .start(() -> logStream(process.getErrorStream(), true, errs::add));

        int exitCode = process.waitFor();

        stdoutLogger.join();
        stderrLogger.join();

        return new ExecExitStatus(exitCode, outs, errs);
    }

    protected String getUvCmd() {
        if (this.uvCmd != null) {
            return this.uvCmd;
        }

        this.uvCmd = "uv";
        try {
            String uvPath = Optional.ofNullable(System.getenv("UV_PATH"))
                .orElseGet(() -> "$HOME/.local/bin/uv".replace("$HOME", HOME_ENV));
            if (Files.exists(Path.of(uvPath))) {
                this.uvCmd = uvPath;
            }
        } catch (SecurityException ignore) {
            // Failed to check the path of 'uv'.
            // Ignore the exception because 'uv' will be installed below if necessary.
        }

        logger.debug("Finding uv command");
        boolean installed = isUvInstalled(uvCmd);
        if (!installed) {
            if (!uvAutoInstallEnabled) {
                throw new UvSecurityException(
                    "'uv' command could not be found and automatic installation is disabled. " +
                        "Please install 'uv' on the worker (or set the 'UV_PATH' environment variable), " +
                        "or enable automatic installation via the 'uvAutoInstallEnabled' property."
                );
            }

            String installerUrl = "https://astral.sh/uv/" + uvInstallerVersion + "/install.sh";
            logger.warn(
                "Unable to detect an installed version of 'uv'. " +
                    "Attempting to install 'uv' from: {}. " +
                    "Please make sure 'uv' is installed and available on all Kestra workers.",
                installerUrl
            );
            Path script = null;
            try {
                script = workingDir.createFile("install-uv.sh");
                byte[] installerContent;
                try {
                    installerContent = downloadInstaller(installerUrl);
                } catch (IOException e) {
                    throw new KestraRuntimeException("Failed to download the 'uv' installer from '" + installerUrl + "'. Error: " + e.getMessage(), e);
                }

                verifyInstallerChecksum(installerContent, installerUrl);

                Files.write(script, installerContent, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                execCommandAndGetStdOut(List.of("chmod", "+x", script.toString()));
                execCommandAndGetStdOut(List.of("sh", script.toString()), builder ->
                {
                    Map<String, String> env = builder.environment();
                    env.clear();
                    env.put("HOME", HOME_ENV);
                    env.put("PATH", PATH_ENV);
                    env.put("UV_INSTALL_DIR", workingDir.path().toString());
                    env.put("UV_NO_MODIFY_PATH", "true");
                    applyUvPassthroughEnvironment(env);
                    return builder;
                }
                );
                this.uvCmd = workingDir.resolve(Path.of("uv")).toString();
                installed = getUvVersion(uvCmd) != null;
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                logger.debug("Failed to install uv", e);
            } finally {
                if (script != null) {
                    try {
                        Files.deleteIfExists(script);
                    } catch (IOException ignore) {
                    }
                }
            }
        }

        if (installed) {
            logger.debug("Use uv: {}", uvCmd);
            return this.uvCmd;
        } else {
            throw new KestraRuntimeException(
                "'uv' command could not be found or installed. " +
                    "Please ensure 'uv' is available in PATH or installable on this worker."
            );
        }
    }

    protected String getUvVersion(String uvCmd) throws IOException, InterruptedException {
        ExecExitStatus execStatus = execCommandAndGetStdOut(List.of(uvCmd, "--version"), null);
        return execStatus.isSuccess() ? execStatus.stdOuts.getFirst() : null;
    }

    /**
     * Whether an already available 'uv' command exists, looked up on disk first so that only a missing 'uv' costs a
     * process. Extracted so tests can force a "not found" state deterministically, regardless of whether 'uv' happens
     * to be installed on the host.
     */
    protected boolean isUvInstalled(String uvCmd) {
        try {
            Path path = Path.of(uvCmd);
            boolean found = path.getParent() == null
                ? findExecutableOnPath(uvCmd).isPresent()
                : Files.isRegularFile(path) && Files.isExecutable(path);
            if (found) {
                return true;
            }
        } catch (InvalidPathException | SecurityException ignored) {
        }

        try {
            return getUvVersion(uvCmd) != null;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }

    /**
     * Downloads the content of the given URL. Extracted so tests can mock the download rather than hitting astral.sh.
     */
    protected byte[] downloadInstaller(String url) throws IOException {
        URLConnection connection = URI.create(url).toURL().openConnection();
        connection.setConnectTimeout(DOWNLOAD_CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(DOWNLOAD_READ_TIMEOUT_MS);

        return downloadWithDeadline(connection, url);
    }

    /**
     * Runs the download on a bounded executor so the total transfer time is capped by
     * {@link #DOWNLOAD_TOTAL_TIMEOUT_MS}, on top of the per-read {@link #DOWNLOAD_READ_TIMEOUT_MS} already
     * set on the connection. On timeout, the connection is force-closed so the stalled read unblocks.
     */
    private static byte[] downloadWithDeadline(URLConnection connection, String url) throws IOException {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<byte[]> future = executor.submit(() -> {
            try (InputStream in = connection.getInputStream()) {
                return readAtMost(in, MAX_INSTALLER_SIZE_BYTES, url);
            }
        });

        try {
            return future.get(DOWNLOAD_TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            if (connection instanceof HttpURLConnection http) {
                http.disconnect();
            }
            throw new IOException("Download of the 'uv' installer from '" + url + "' exceeded the " + DOWNLOAD_TOTAL_TIMEOUT_MS + "ms overall timeout.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed to download the 'uv' installer from '" + url + "'.", cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while downloading the 'uv' installer from '" + url + "'.", e);
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * Reads at most {@code maxBytes} from the stream, failing rather than buffering an unbounded response into memory.
     */
    static byte[] readAtMost(InputStream in, long maxBytes, String url) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Refusing to read the 'uv' installer from '" + url + "': response exceeded the " + maxBytes + "-byte safety limit.");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    /**
     * Verifies the SHA-256 checksum of a downloaded 'uv' installer against the configured expected value.
     * Fails closed: throws a {@link UvSecurityException} on mismatch instead of falling back to execution.
     */
    protected void verifyInstallerChecksum(byte[] installerContent, String installerUrl) {
        String actualSha256 = sha256Hex(installerContent);
        if (!uvInstallerSha256.equals(actualSha256)) {
            throw new UvSecurityException(
                "Integrity check failed for the 'uv' installer downloaded from '" + installerUrl + "'. " +
                    "Expected SHA-256 '" + uvInstallerSha256 + "' but got '" + actualSha256 + "'. " +
                    "Refusing to execute the installer. If 'uv' " + uvInstallerVersion + " was re-released with different content, " +
                    "update the expected hash via the plugin's 'uvInstallerSha256' property, " +
                    "or pre-install 'uv' on the worker to bypass this download."
            );
        }
        logger.debug("Verified 'uv' installer checksum for version '{}': expected='{}', actual='{}'", uvInstallerVersion, uvInstallerSha256, actualSha256);
    }

    protected void installPython(String version) {
        logger.debug("Installing Python '{}' environment", version);

        // Only use managed Python installations; never use system Python installations
        List<String> command = List.of(
            getUvCmd(),
            "python",
            "install",
            version,
            "--python-preference=only-managed"
        );

        final ExecExitStatus exec;
        try {
            exec = execCommandAndGetStdOut(command, builder ->
            {
                // Clear and set environment
                Map<String, String> env = builder.environment();
                env.clear();
                env.put("HOME", HOME_ENV);
                env.put("PATH", PATH_ENV);
                env.put("UV_PYTHON_INSTALL_DIR", localCacheDir.resolve("python").toString());
                env.put("UV_CACHE_DIR", localCacheDir.resolve("uv").toString());
                applyUvPassthroughEnvironment(env);

                return builder;
            });
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new KestraRuntimeException("Failed to wait for 'uv python install' command. Error " + e.getMessage());
        }
        requireSuccess(exec, "uv python install");
    }

    protected Optional<String> findPython(final String version) {

        List<String> command;
        if (version != null) {
            logger.debug("Finding Python '{}' interpreter.", version);
            command = List.of(
                getUvCmd(), "python", "find", version, "--system", "--python-preference=only-managed"
            );
        } else {
            command = List.of(
                getUvCmd(), "python", "find", "--system", "--no-managed-python"
            );
        }

        final ExecExitStatus exec;
        try {
            exec = execCommandAndGetStdOut(command, builder ->
            {
                // Clear and set only needed environment variables
                Map<String, String> env = builder.environment();
                env.clear();
                env.put("HOME", HOME_ENV);
                env.put("PATH", PATH_ENV);
                env.put("UV_PYTHON_INSTALL_DIR", getUvPythonInstallDir());
                if (version != null) {
                    env.put("UV_PYTHON_PREFERENCE", "only-managed");
                }
                env.put("UV_CACHE_DIR", getUvCacheDir());
                applyUvPassthroughEnvironment(env);

                return builder;
            });
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new KestraRuntimeException("Failed to wait for 'uv python find' command. Error " + e.getMessage());
        }

        if (exec.isSuccess()) {
            return exec.stdOuts().stream().findFirst();
        }
        return Optional.empty();
    }

    private String getUvPythonInstallDir() {
        return localCacheDir.resolve("python").toString();
    }

    protected String getUvCacheDir() {
        return localCacheDir.resolve("uv").toString();
    }

    private void logStream(InputStream stream, boolean isStdErr) {
        logStream(stream, isStdErr, null);
    }

    private void logStream(InputStream stream, boolean isStdErr, Consumer<String> listener) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (listener != null) {
                    listener.accept(line);
                }
                if (isStdErr && line.contains("error")) {
                    // 'uv' writes debug log in stderr
                    logger.debug(line);
                } else {
                    logger.debug(line);
                }
            }
        } catch (IOException e) {
            logger.error("Error logging stream: {}", isStdErr ? "stderr" : "stdout", e);
        }
    }

    record ExecExitStatus(int exitCode, List<String> stdOuts, List<String> stdErrs) {
        public boolean isSuccess() {
            return exitCode == 0;
        }
    }

    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)([a-z][a-z0-9+.-]*://)[^/\\s]+@");

    /**
     * Masks the credentials of URLs ({@code scheme://user:pass@host}) so tool output can be surfaced in errors.
     */
    static String redactCredentials(String text) {
        return text == null ? null : URL_CREDENTIALS.matcher(text).replaceAll("$1***@");
    }

    /**
     * Fails when the command exited with a non-zero code, so a broken install is neither reported as a success nor cached.
     */
    static void requireSuccess(ExecExitStatus status, String commandName) {
        if (status.isSuccess()) {
            return;
        }
        List<String> lines = new ArrayList<>(status.stdErrs());
        lines.addAll(status.stdOuts());
        throw new KestraRuntimeException(
            "'" + commandName + "' failed with exit code " + status.exitCode()
                + (lines.isEmpty() ? "." : ":\n" + redactCredentials(String.join("\n", lines)))
        );
    }
}
