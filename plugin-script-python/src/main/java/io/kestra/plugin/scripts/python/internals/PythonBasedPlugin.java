package io.kestra.plugin.scripts.python.internals;

import java.util.List;

import io.kestra.core.models.Plugin;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Interface for Python-based plugin.
 */
public interface PythonBasedPlugin extends Plugin {

    String DEFAULT_PYTHON_VERSION = "3.13";
    String DEFAULT_IMAGE = "python:" + DEFAULT_PYTHON_VERSION + "-slim";

    @Schema(
        title = "Python package dependencies",
        description = """
            List of pip-compatible package specifiers (e.g. `pandas==2.0.0`, `requests>=2.28`) installed via the configured package manager before script execution.

            With the `Process` runner, the packages are installed on the worker, where the script runs. With any other runner (Docker, Kubernetes, cloud batch services, ...), \
            they are installed inside the task runner, in a separate run before the script, using the same image, `env` and network. \
            The image must provide `pip` or `uv`, and package index, proxy or TLS settings must come from `env` or the image.
            """
    )
    @PluginProperty(group = "advanced")
    Property<List<String>> getDependencies();

    @Schema(
        title = "Path or URI of a requirements file listing the Python dependencies",
        description = """
            Reads package specifiers from a `requirements.txt`-style file and installs them through the same install and cache path as `dependencies`. \
            Accepted values: a `kestra://` internal storage URI, a `nsfile://` namespace file URI (`nsfile:///requirements.txt` for the flow's namespace, \
            `nsfile://other.namespace/requirements.txt` for another namespace, subject to the allowed-namespaces rules), \
            or a relative path such as `requirements.txt`, looked up first in the task working directory and then in the namespace files of the flow's namespace. \
            Absolute paths, `file://` URIs and paths leaving the working directory are rejected. \
            Files fetched through `namespaceFiles.namespaces` are not looked up: reference them with `nsfile://other.namespace/...`.

            The packages are installed where the script runs: on the worker with the `Process` runner, inside the task runner with any other runner.

            When `dependencies` is also set, both lists are merged. The dependency cache key is computed from the resulting list and the Python version, \
            so editing the file invalidates the cache. The content of the file is not rendered as a template.

            Supported syntax: comments, blank lines, `\\` line continuations, version specifiers, extras, environment markers and direct references (`pkg @ https://...`). \
            Any option starting with `-` (`-r`, `-c`, `-e`, `--index-url`, `--extra-index-url`, `--find-links`, `--hash`, ...) is not supported and fails the task with the offending line number.
            """
    )
    @PluginProperty(group = "advanced")
    Property<String> getRequirementsFile();

    @Schema(
        title = "The version of Python to use for the script",
        description = "If no version is explicitly specified, the task will attempt to extract the version from the configured container image or from the local Python installation depending on the configured task runner.\n" +
            "The version is parsed from `containerImage` only when it matches the pattern `python:<numeric-version>` (e.g. `python:3.12`, `" + DEFAULT_IMAGE + "`). Tags like `latest` or custom images (e.g. `ghcr.io/kestra-io/pydata:latest`) will not be detected.\n" +
            "If it cannot determine the version, the task will default to Python " + DEFAULT_PYTHON_VERSION + " for dependency resolution and cache key computation, while the interpreter available in the container may differ.\n" +
            "Set this property explicitly or use a versioned Python image tag to avoid version mismatches."
    )
    @PluginProperty(group = "advanced")
    Property<String> getPythonVersion();

    @Schema(
        title = "Enable Python dependency caching",
        description = """
            When enabled, Python dependencies will be cached across task executions. This locks dependency versions and speeds up subsequent runs by avoiding redundant installations. \
            Entries installed on the worker (`Process` runner) and entries installed inside the task runner are cached separately, and entries installed inside the task runner are also separate per container image. \
            With a runner other than `Process`, the cache is filled right after a successful install, and a cache hit skips the install run.
            """
    )
    @PluginProperty(group = "advanced")
    Property<Boolean> getDependencyCacheEnabled();

    @Schema(
        title = "Package manager for Python dependencies",
        description = """
            Package manager to use for installing Python dependencies. Options: 'UV' (default), 'PIP'. \
            UV automatically falls back to PIP if not available. \
            With a runner other than `Process`, the install runs inside the task runner: `UV` is used when the image provides `uv`, otherwise `pip`, and the image must provide one of them.
            """,
        allowableValues = { "PIP", "UV" }
    )
    @PluginProperty(group = "advanced")
    Property<PackageManagerType> getPackageManager();

    @Schema(
        title = "Whether to automatically download and install 'uv' when it is missing from the worker (`Process` runner only)",
        description = """
            Only applies to the `Process` runner, where the dependencies are installed on the worker. With any other runner the install runs inside the task runner and this property is ignored. \
            When enabled (default), if 'uv' cannot be found on the worker, it is downloaded from a pinned, checksum-verified \
            installer and installed automatically. Disable this on locked-down or air-gapped workers where remote downloads are not allowed; \
            in that case, 'uv' must be pre-installed on the worker (or exposed via the 'UV_PATH' environment variable). When disabled and \
            'uv' is absent, the task fails fast with an actionable error instead of silently falling back to PIP.
            """
    )
    @PluginProperty(group = "advanced")
    Property<Boolean> getUvAutoInstallEnabled();

    @Schema(
        title = "The pinned version of 'uv' to download when it is missing from the worker (`Process` runner only)",
        description = """
            Only applies to the `Process` runner. Only used when 'uvAutoInstallEnabled' is true and 'uv' cannot be found on the worker. \
            Defaults to a version bundled with this plugin. Override this to bump the auto-installed 'uv' version \
            without waiting for a plugin release; when doing so, also set 'uvInstallerSha256' to the matching checksum.
            """
    )
    @PluginProperty(group = "advanced")
    Property<String> getUvInstallerVersion();

    @Schema(
        title = "The expected SHA-256 checksum of the pinned 'uv' installer script (`Process` runner only)",
        description = """
            Only applies to the `Process` runner. Used to verify the integrity of the installer downloaded from `https://astral.sh/uv/<uvInstallerVersion>/install.sh` \
            before executing it. Defaults to the checksum matching the bundled 'uvInstallerVersion'. Override this together with \
            'uvInstallerVersion' when bumping the pinned 'uv' version. The download is rejected and the task fails if the checksums \
            do not match — it never falls back to executing an unverified installer or degrades to PIP.
            """
    )
    @PluginProperty(group = "advanced")
    Property<String> getUvInstallerSha256();
}
