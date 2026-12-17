package io.kestra.plugin.scripts.python.internals;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

import io.kestra.core.models.property.URIFetcher;
import io.kestra.core.runners.RunContext;
import io.kestra.core.storages.Namespace;
import io.kestra.core.storages.NamespaceFile;
import io.kestra.core.storages.StorageContext;

public class RequirementsFileLoader {

    private static final int MAX_FILE_SIZE = 1024 * 1024;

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

        // Only kestra:// and nsfile:// are accepted; URIFetcher also handles file://, which must stay rejected.
        var scheme = String.valueOf(uri.getScheme()).toLowerCase();
        if (!scheme.equals(StorageContext.KESTRA_SCHEME) && !scheme.equals(Namespace.NAMESPACE_FILE_SCHEME)) {
            throw new IllegalArgumentException(
                "Unsupported `requirementsFile` URI scheme in '" + reference + "'. Use a relative path, a `nsfile://` URI or a `kestra://` URI."
            );
        }

        // URIFetcher matches the scheme case-sensitively
        var normalized = scheme.equals(uri.getScheme()) ? uri : URI.create(scheme + reference.substring(scheme.length()));
        return fetch(normalized, reference);
    }

    private String fetch(final URI uri, final String reference) throws IOException {
        try (var is = URIFetcher.of(uri).fetch(runContext)) {
            return decode(is, reference);
        } catch (FileNotFoundException | NoSuchFileException e) {
            var namespace = Namespace.NAMESPACE_FILE_SCHEME.equals(uri.getScheme())
                ? (uri.getAuthority() == null ? runContext.flowInfo().namespace() : uri.getAuthority())
                : null;
            throw new IllegalArgumentException(
                "`requirementsFile` '" + reference + "' was not found"
                    + (namespace == null ? "." : " in the namespace files of namespace '" + namespace + "'."),
                e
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
            var realPath = local.toRealPath();
            if (!realPath.startsWith(workingDir.toRealPath())) {
                throw new IllegalArgumentException("`requirementsFile` '" + reference + "' points outside the task working directory.");
            }
            try (var is = Files.newInputStream(realPath)) {
                return decode(is, reference);
            }
        }

        var namespace = runContext.flowInfo().namespace();
        var namespacePath = NamespaceFile.normalize(relative);
        if (runContext.storage().namespace(namespace).exists(namespacePath)) {
            try {
                return fetch(new URI(Namespace.NAMESPACE_FILE_SCHEME, namespace, namespacePath.toString(), null, null), reference);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("Invalid `requirementsFile` '" + reference + "': " + e.getMessage(), e);
            }
        }

        throw new IllegalArgumentException(
            "`requirementsFile` '" + reference + "' was not found in the task working directory nor in the namespace files of namespace '"
                + namespace + "'."
        );
    }

    private static String decode(final InputStream is, final String reference) throws IOException {
        try {
            var bytes = is.readNBytes(MAX_FILE_SIZE + 1);
            if (bytes.length > MAX_FILE_SIZE) {
                throw new IllegalArgumentException("`requirementsFile` '" + reference + "' is larger than the 1 MiB limit.");
            }
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("`requirementsFile` '" + reference + "' is not valid UTF-8.", e);
        }
    }
}
