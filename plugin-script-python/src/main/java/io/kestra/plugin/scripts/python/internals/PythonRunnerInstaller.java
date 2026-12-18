package io.kestra.plugin.scripts.python.internals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

import org.slf4j.Logger;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.kestra.core.exceptions.KestraRuntimeException;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.runners.AbstractLogConsumer;
import io.kestra.core.models.tasks.runners.TargetOS;
import io.kestra.core.models.tasks.runners.TaskException;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.models.tasks.runners.TaskRunnerResult;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;
import io.kestra.plugin.scripts.exec.scripts.runners.CommandsWrapper;
import io.kestra.plugin.scripts.runner.docker.Docker;

/**
 * Installs the Python dependencies in the task runner, in a dedicated run before the main one, and brings back only an archive of the packages.
 */
public class PythonRunnerInstaller {

    static final String SCRATCH_DIR = ".kestra_python_install";
    static final String ARCHIVE_SCRIPT = ".kestra_python_install_archive.py";

    private static final int MAX_LOGGED_LINES = 100;

    // Stdlib only, so it runs on any image that ships a Python interpreter.
    private static final String ARCHIVE_SCRIPT_CONTENT = """
        import os
        import sys
        import tarfile

        lib, lock, out = sys.argv[1:4]
        with tarfile.open(out, "w:gz") as archive:
            archive.add(lock, arcname="requirements.txt", recursive=False)
            for root, dirs, files in os.walk(lib):
                for name in dirs + files:
                    path = os.path.join(root, name)
                    archive.add(path, arcname=os.path.relpath(path, lib).replace(os.sep, "/"), recursive=False)
        """;

    private final RunContext runContext;

    public PythonRunnerInstaller(final RunContext runContext) {
        this.runContext = runContext;
    }

    /**
     * Runs the install on its own copy of the runner, handed to {@code onInstallRunner} (then {@code null} once over) so that a kill can stop it.
     *
     * @return the archive downloaded in the working directory, which the caller must delete.
     */
    public Path install(final CommandsWrapper commands, final PendingInstall pending, final PackageManagerType packageManager,
        final Consumer<TaskRunner<?>> onInstallRunner) throws Exception {
        final var runner = commands.getTaskRunner();
        final var installRunner = copy(runner, runContext.logger());
        onInstallRunner.accept(installRunner);
        final var workingDir = runContext.workingDir().path();
        final var targetOS = commands.getTargetOS() == null ? TargetOS.AUTO : commands.getTargetOS();

        final var requirementsIn = writeFresh(workingDir.resolve(pending.hash() + "-" + ResolvedPythonPackages.REQUIREMENTS_IN), String.join("\n", pending.requirements()) + "\n");
        final var archiveScript = writeFresh(workingDir.resolve(ARCHIVE_SCRIPT), ARCHIVE_SCRIPT_CONTENT);
        final var archiveName = pending.hash() + "-python-dependencies.tar.gz";
        final var archive = workingDir.resolve(archiveName);

        try {
            final var script = buildCommands(
                targetOS,
                packageManager == PackageManagerType.UV,
                absolute(runner, commands, targetOS, SCRATCH_DIR),
                absolute(runner, commands, targetOS, requirementsIn.getFileName().toString()),
                absolute(runner, commands, targetOS, ARCHIVE_SCRIPT),
                absolute(runner, commands, targetOS, archiveName)
            );

            final var logs = new InstallLogConsumer(runContext);
            // Not wrapper.run(): that would publish output files and merge the install vars into the task outputs.
            final var installCommands = commands
                .withCommands(Property.ofValue(script))
                .withInterpreter(Property.ofValue(List.of()))
                .withBeforeCommands(Property.ofValue(List.of()))
                .withLogConsumer(logs);

            runContext.logger().debug("Installing Python dependencies inside the task runner ({} requirement(s))", pending.requirements().size());
            try {
                final var result = installRunner.run(runContext.cloneForPlugin(installRunner), installCommands, List.of(archiveName));
                if (result.getExitCode() != 0) {
                    throw installFailed(result.getExitCode(), logs);
                }
            } catch (TaskException e) {
                throw installFailed(e.getExitCode(), logs);
            }

            requireRegularFile(archive);
            return archive;
        } catch (Exception e) {
            Files.deleteIfExists(archive);
            throw e;
        } finally {
            onInstallRunner.accept(null);
            Files.deleteIfExists(requirementsIn);
            Files.deleteIfExists(archiveScript);
        }
    }

    // Same round trip as for a task runner declared in a flow, which yields a runner with no run state.
    static TaskRunner<?> copy(final TaskRunner<?> runner, final Logger logger) throws IOException {
        final var mapper = JacksonMapper.ofJson();
        final var tree = mapper.valueToTree(runner);
        // The install run must not leave a container or pod that the main run could resume.
        if (runner instanceof Docker) {
            final var copy = (Docker) mapper.treeToValue(tree, runner.getClass());
            return copy.toBuilder().delete(Property.ofValue(true)).build();
        }
        // Runners that are not on the classpath (cloud runners) are only known by their serialized form.
        if (tree instanceof ObjectNode node && node.has("delete")) {
            node.put("delete", true);
        } else {
            logger.debug("The task runner '{}' has no `delete` property: its install run may keep its container or pod", runner.getType());
        }
        return mapper.treeToValue(tree, runner.getClass());
    }

    // With a mounted working directory the install could leave anything at this path
    static void requireRegularFile(final Path archive) {
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
            throw new KestraRuntimeException(
                "The task runner did not return the installed Python packages. Check that the task runner supports output files."
            );
        }
    }

    // Replaces whatever is at the path, without following links, so the file is always created by the worker.
    private static Path writeFresh(final Path path, final String content) throws IOException {
        Files.deleteIfExists(path);
        return Files.writeString(path, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
    }

    private KestraRuntimeException installFailed(final int exitCode, final InstallLogConsumer logs) {
        final var output = PythonDependenciesResolver.redactCredentials(logs.tail());
        return new KestraRuntimeException(
            "Installing Python dependencies inside the task runner failed (exit " + exitCode + "). "
                + "The image must provide `pip` or `uv`, and network or index settings must be passed through `env` or the image."
                + (output.isEmpty() ? "" : "\n" + output)
        );
    }

    private String absolute(final TaskRunner<?> runner, final CommandsWrapper commands, final TargetOS targetOS, final String relativePath) throws Exception {
        return runner.toAbsolutePath(runContext, commands, relativePath, targetOS);
    }

    static List<String> buildCommands(final TargetOS targetOS, final boolean preferUv, final String scratchDir, final String requirementsIn,
        final String archiveScript, final String archive) {
        return targetOS == TargetOS.WINDOWS
            ? List.of("powershell", "-Command", windowsScript(scratchDir, requirementsIn, archiveScript, archive))
            : List.of("/bin/sh", "-c", posixScript(preferUv, scratchDir, requirementsIn, archiveScript, archive));
    }

    private static String posixScript(final boolean preferUv, final String scratchDir, final String requirementsIn, final String archiveScript, final String archive) {
        return String.join(
            "\n",
            "set -e",
            "SCRATCH=" + shellQuote(scratchDir),
            "REQ_IN=" + shellQuote(requirementsIn),
            "ARCHIVE_SCRIPT=" + shellQuote(archiveScript),
            "ARCHIVE=" + shellQuote(archive),
            "PY=$(command -v python3 || command -v python || true)",
            "if [ -z \"$PY\" ]; then echo \"No Python interpreter found in the image\" >&2; exit 127; fi",
            "mkdir -p \"$SCRATCH\"",
            "if " + (preferUv ? "command -v uv >/dev/null 2>&1" : "false") + "; then",
            "  uv pip compile --quiet --no-color --no-config --no-header --strip-extras --output-file \"$SCRATCH/requirements.txt\" --python \"$PY\" \"$REQ_IN\"",
            "  uv pip install --quiet --no-color --no-config --link-mode copy --reinstall --index-strategy unsafe-best-match --target=\"$SCRATCH/lib\" --requirement=\"$SCRATCH/requirements.txt\" --python \"$PY\"",
            "  LOCK=\"$SCRATCH/requirements.txt\"",
            "else",
            "  if ! \"$PY\" -m pip --version >/dev/null 2>&1; then echo \"Neither uv nor pip is available in the image\" >&2; exit 127; fi",
            "  \"$PY\" -m pip install --quiet --no-cache-dir --target=\"$SCRATCH/lib\" --requirement=\"$REQ_IN\"",
            "  LOCK=\"$REQ_IN\"",
            "fi",
            "mkdir -p \"$SCRATCH/lib\"",
            "\"$PY\" \"$ARCHIVE_SCRIPT\" \"$SCRATCH/lib\" \"$LOCK\" \"$ARCHIVE\"",
            "rm -rf \"$SCRATCH\""
        );
    }

    private static String windowsScript(final String scratchDir, final String requirementsIn, final String archiveScript, final String archive) {
        return String.join(
            "\n",
            "$ErrorActionPreference = 'Stop'",
            "$scratch = " + powershellQuote(scratchDir),
            "$reqIn = " + powershellQuote(requirementsIn),
            "$archiveScript = " + powershellQuote(archiveScript),
            "$archive = " + powershellQuote(archive),
            "New-Item -ItemType Directory -Force -Path \"$scratch/lib\" | Out-Null",
            "python -m pip install --quiet --no-cache-dir \"--target=$scratch/lib\" \"--requirement=$reqIn\"",
            "if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }",
            "python $archiveScript \"$scratch/lib\" $reqIn $archive",
            "if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }",
            "Remove-Item -Recurse -Force $scratch"
        );
    }

    private static String shellQuote(final String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String powershellQuote(final String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    // Never interprets output markers, so nothing printed by the install ends up in the task outputs.
    private static class InstallLogConsumer extends AbstractLogConsumer {
        private final RunContext runContext;
        private final Deque<String> tail = new ArrayDeque<>();

        InstallLogConsumer(final RunContext runContext) {
            this.runContext = runContext;
        }

        @Override
        public void accept(final String line, final Boolean isStdErr) {
            accept(line, isStdErr, null);
        }

        @Override
        public void accept(final String line, final Boolean isStdErr, final Instant instant) {
            runContext.logger().debug("[install] {}", PythonDependenciesResolver.redactCredentials(line));
            (Boolean.TRUE.equals(isStdErr) ? stdErrCount : stdOutCount).incrementAndGet();
            synchronized (tail) {
                if (tail.size() == MAX_LOGGED_LINES) {
                    tail.removeFirst();
                }
                tail.addLast(line);
            }
        }

        String tail() {
            synchronized (tail) {
                return String.join("\n", tail);
            }
        }
    }

    /**
     * Dependencies that still have to be installed in the task runner.
     *
     * @param requirements the requirements to install.
     * @param hash the versioned requirements hash, also the cache key.
     * @param version the Python version used to compute the hash.
     * @param libDir the directory, in the working directory, where the packages are restored.
     */
    public record PendingInstall(List<String> requirements, String hash, String version, Path libDir) {
    }
}
