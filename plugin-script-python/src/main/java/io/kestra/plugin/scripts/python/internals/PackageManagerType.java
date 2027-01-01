package io.kestra.plugin.scripts.python.internals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import io.kestra.core.exceptions.KestraRuntimeException;

public enum PackageManagerType {
    UV("uv") {
        @Override
        public String getPythonPath(PythonDependenciesResolver resolver, String version) {
            return resolver.findPython(version).orElseGet(() -> {
                resolver.installPython(version);
                return resolver.findPython(version).orElseThrow(
                    () -> new KestraRuntimeException(
                        "uv installed Python '%s' but 'uv python find' could not locate it. Check the uv cache and install directories on the worker."
                            .formatted(version)
                    )
                );
            });
        }

        @Override
        public ResolvedPythonPackages installPackages(PythonDependenciesResolver resolver,
            String pythonPath, String version, String hash,
            List<String> requirements, Path pythonLibDir) throws IOException {
            Path in = resolver.createRequirementInFileAndGetPath(version, hash, requirements);

            resolver.logger.debug("Compiling dependencies with uv");
            Path req = resolver.workingDir.createFile(resolver.getRequirementTxtFilename(hash));

            try {
                PythonDependenciesResolver.requireSuccess(resolver.execCommandAndGetStdOut(
                    List.of(
                        resolver.getUvCmd(), "pip", "compile",
                        "--quiet",
                        "--no-color",
                        "--no-config",
                        "--no-header",
                        "--strip-extras",
                        "--output-file", req.toString(),
                        "--python", pythonPath,
                        "--cache-dir", resolver.getUvCacheDir(),
                        in.toString()
                    )
                ), "uv pip compile");
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new KestraRuntimeException("Failed to wait for 'uv pip compile' command. Error " + e.getMessage());
            }

            resolver.logger.debug("Installing packages with uv");
            try {
                PythonDependenciesResolver.requireSuccess(resolver.execCommandAndGetStdOut(
                    List.of(
                        resolver.getUvCmd(), "pip", "install",
                        "--quiet",
                        "--no-color",
                        "--no-config",
                        "--link-mode", "copy",
                        "--reinstall",
                        "--index-strategy", "unsafe-best-match",
                        "--target=" + pythonLibDir,
                        "--requirement=" + req,
                        "--python", pythonPath,
                        "--cache-dir", resolver.getUvCacheDir()
                    )
                ), "uv pip install");
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new KestraRuntimeException("Failed to wait for uv pip install command. Error " + e.getMessage());
            }
            return new ResolvedPythonPackages(pythonLibDir, req, hash, version);
        }

        @Override
        public boolean isAvailable(PythonDependenciesResolver resolver) {
            try {
                resolver.getUvCmd();
                return true;
            } catch (UvSecurityException e) {
                // Fail closed: an integrity check failure or an explicit auto-install opt-out must
                // hard-fail the task, never be silently downgraded to a PIP fallback.
                throw e;
            } catch (Exception e) {
                resolver.logger.debug("UV not available: {}", e.getMessage());
                return false;
            }
        }
    },

    PIP("pip") {
        @Override
        public String getPythonPath(PythonDependenciesResolver resolver, String version) {
            String normalized = null, major = null;
            if (version != null && !version.isBlank()) {
                // The version becomes part of the executable name, so it must not carry a path
                if (!PYTHON_VERSION_PATTERN.matcher(version).matches()) {
                    throw new KestraRuntimeException("Invalid Python version '" + version + "': expected digits separated by dots, e.g. '3.12'");
                }
                String[] parts = version.split("\\.");
                major = parts[0];
                normalized = parts.length >= 2 ? parts[0] + "." + parts[1] : parts[0];
            }

            String[] candidates = normalized == null
                ? new String[] { "python3", "python" }
                : new String[] { "python" + normalized, "python" + major, "python3", "python" };

            // Version managers such as pyenv put a shim on PATH for every installed version, so a versioned name found there may still fail to run.
            if (normalized == null) {
                for (String candidate : candidates) {
                    if (PythonDependenciesResolver.findExecutableOnPath(candidate).isPresent()) {
                        return candidate;
                    }
                }
            }

            for (String candidate : candidates) {
                try {
                    // nosemgrep: java.lang.security.audit.command-injection-process-builder.command-injection-process-builder -- no shell, version validated above
                    Process process = new ProcessBuilder(candidate, "--version").start();
                    int exitCode = process.waitFor();
                    if (exitCode == 0) {
                        return candidate;
                    }
                } catch (Exception ignored) {
                }
            }
            throw new KestraRuntimeException("Could not find a suitable Python interpreter for version: " + version);
        }

        @Override
        public ResolvedPythonPackages installPackages(PythonDependenciesResolver resolver,
            String pythonPath, String version, String hash,
            List<String> requirements, Path pythonLibDir) throws IOException {
            Path req = resolver.workingDir.createFile(resolver.getRequirementTxtFilename(hash));
            Files.write(req, requirements, StandardCharsets.UTF_8);

            resolver.logger.debug("Installing packages with pip");
            try {
                PythonDependenciesResolver.requireSuccess(resolver.execCommandAndGetStdOut(
                    List.of(
                        pythonPath, "-m", "pip", "install",
                        "--quiet",
                        "--no-cache-dir",
                        "--target=" + pythonLibDir,
                        "--requirement=" + req
                    )
                ), "pip install");
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new KestraRuntimeException("Failed to wait for pip install command. Error " + e.getMessage());
            }
            return new ResolvedPythonPackages(pythonLibDir, req, hash, version);
        }

        @Override
        public boolean isAvailable(PythonDependenciesResolver resolver) {
            return true;
        }
    };

    private static final Pattern PYTHON_VERSION_PATTERN = Pattern.compile("\\d+(\\.\\d+)*");

    private final String displayName;

    PackageManagerType(String displayName) {
        this.displayName = displayName;
    }

    public abstract String getPythonPath(PythonDependenciesResolver resolver, String version);

    public abstract ResolvedPythonPackages installPackages(PythonDependenciesResolver resolver,
        String pythonPath, String version, String hash,
        List<String> requirements, Path pythonLibDir) throws IOException;

    public abstract boolean isAvailable(PythonDependenciesResolver resolver);

    public static PackageManagerType from(Boolean useUv) {
        return Boolean.TRUE.equals(useUv) ? UV : PIP;
    }

    public String getDisplayName() {
        return displayName;
    }
}