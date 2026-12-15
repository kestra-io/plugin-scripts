package io.kestra.plugin.scripts.python.internals;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import io.kestra.core.runners.RunContext;
import io.kestra.core.storages.NamespaceFile;

/**
 * Reads a requirements file from internal storage, namespace files or the task working directory.
 */
public class RequirementsFileLoader {

    private final RunContext runContext;

    public RequirementsFileLoader(final RunContext runContext) {
        this.runContext = runContext;
    }

    public String load(final String reference) throws IOException {
        if (reference == null || reference.isBlank()) {
            throw new IllegalArgumentException("`requirementsFile` must not be blank.");
        }
        var ref = reference.strip();
        if (ref.contains("://")) {
            return loadFromUri(ref);
        }
        return loadFromPath(ref);
    }

    private String loadFromUri(final String reference) throws IOException {
        final URI uri;
        try {
            uri = new URI(reference);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid `requirementsFile` URI '" + reference + "': " + e.getMessage(), e);
        }

        switch (String.valueOf(uri.getScheme()).toLowerCase()) {
            case "kestra" -> {
                try (var is = runContext.storage().getFile(uri)) {
                    return decode(is, reference);
                }
            }
            case "nsfile" -> {
                var authority = uri.getAuthority();
                var namespace = authority == null || authority.isBlank() ? runContext.flowInfo().namespace() : authority;
                var path = NamespaceFile.normalize(Path.of(uri.getPath() == null ? "" : uri.getPath()));
                return readNamespaceFile(namespace, path, reference);
            }
            default -> throw new IllegalArgumentException(
                "Unsupported `requirementsFile` URI scheme in '" + reference + "'. Use a relative path, a `nsfile://` URI or a `kestra://` URI."
            );
        }
    }

    private String loadFromPath(final String reference) throws IOException {
        var relative = Path.of(reference);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException(
                "`requirementsFile` '" + reference + "' must be a relative path, a `nsfile://` URI or a `kestra://` URI; absolute paths are not allowed."
            );
        }

        var workingDir = runContext.workingDir().path().toAbsolutePath().normalize();
        var local = workingDir.resolve(relative).normalize();
        if (!local.startsWith(workingDir)) {
            throw new IllegalArgumentException("`requirementsFile` '" + reference + "' points outside the task working directory.");
        }

        if (Files.isRegularFile(local)) {
            // Re-check after resolving symlinks, a link inside the working dir must not leak a file from outside.
            if (!local.toRealPath().startsWith(workingDir.toRealPath())) {
                throw new IllegalArgumentException("`requirementsFile` '" + reference + "' points outside the task working directory.");
            }
            try (var is = Files.newInputStream(local)) {
                return decode(is, reference);
            }
        }

        var namespace = runContext.flowInfo().namespace();
        var namespacePath = NamespaceFile.normalize(relative);
        if (runContext.storage().namespace(namespace).exists(namespacePath)) {
            return readNamespaceFile(namespace, namespacePath, reference);
        }

        throw new IllegalArgumentException(
            "`requirementsFile` '" + reference + "' was not found in the task working directory nor in the namespace files of namespace '"
                + namespace + "'."
        );
    }

    private String readNamespaceFile(final String namespace, final Path path, final String reference) throws IOException {
        var ns = runContext.storage().namespace(namespace);
        if (!ns.exists(path)) {
            throw new IllegalArgumentException("`requirementsFile` '" + reference + "' was not found in the namespace files of namespace '" + namespace + "'.");
        }
        try (var is = ns.getFileContent(path)) {
            return decode(is, reference);
        }
    }

    private static String decode(final InputStream is, final String reference) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(is.readAllBytes()))
                .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("`requirementsFile` '" + reference + "' is not valid UTF-8.", e);
        }
    }
}
