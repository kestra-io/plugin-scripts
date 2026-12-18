package io.kestra.plugin.scripts.python.internals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;

import io.kestra.core.models.tasks.runners.TaskCommands;
import io.kestra.core.models.tasks.runners.TaskException;
import io.kestra.core.models.tasks.runners.TaskRunner;
import io.kestra.core.models.tasks.runners.TaskRunnerDetailResult;
import io.kestra.core.models.tasks.runners.TaskRunnerResult;
import io.kestra.core.runners.RunContext;

// Leaves a link in the working directory like a shared mount would, then returns a valid packages archive (or fails), and counts the kills.
public class StubTaskRunner extends TaskRunner<TaskRunnerDetailResult> {
    // The install runs on a copy of the runner, so the behavior is configured statically.
    public static volatile int exitCode = 0;
    public static volatile String linkName;
    public static volatile Path linkTarget;
    public static volatile boolean killFailure;

    private final AtomicInteger kills = new AtomicInteger();

    public static void reset() {
        exitCode = 0;
        linkName = null;
        linkTarget = null;
        killFailure = false;
    }

    public int kills() {
        return kills.get();
    }

    @Override
    public void kill() {
        kills.incrementAndGet();
        if (killFailure) {
            throw new IllegalStateException("kill failed");
        }
        super.kill();
    }

    @Override
    public TaskRunnerResult<TaskRunnerDetailResult> run(RunContext runContext, TaskCommands taskCommands, List<String> filesToDownload) throws Exception {
        var workingDir = taskCommands.getWorkingDirectory();
        if (linkName != null) {
            Files.createSymbolicLink(workingDir.resolve(linkName), linkTarget);
        }
        if (exitCode != 0) {
            throw new TaskException(exitCode, taskCommands.getLogConsumer());
        }
        writeArchive(workingDir.resolve(filesToDownload.getFirst()));
        return new TaskRunnerResult<>(0, taskCommands.getLogConsumer());
    }

    private static void writeArchive(Path archive) throws IOException {
        try (var tar = new TarArchiveOutputStream(new GzipCompressorOutputStream(Files.newOutputStream(archive)))) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            put(tar, "requirements.txt", "six==1.16.0\n");
            put(tar, "pkg/mod.py", "X = 1\n");
        }
    }

    private static void put(TarArchiveOutputStream tar, String name, String content) throws IOException {
        var data = content.getBytes(StandardCharsets.UTF_8);
        var entry = new TarArchiveEntry(name);
        entry.setSize(data.length);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
    }
}
