package com.passkeysoft.digitalsalon.api;

/**
 * Thrown when a provider file storage operation fails.
 *
 * <p>Covers all failure modes for file upload and file list operations
 * against a provider's file storage API: network errors, non-200 HTTP
 * responses, missing response fields, and JSON parse failures. The
 * message includes provider-specific detail suitable for logging.</p>
 *
 * <p>Declared as a checked exception so that callers are required to
 * handle provider file failures explicitly rather than allowing them to
 * propagate as unchecked exceptions and crash the MCP's request
 * processing loop. {@link AIClient#hydrateFileReferences} catches this
 * exception per file reference, logs it, and leaves the
 * {@link com.passkeysoft.digitalsalon.dto.FileReferencePart#fileKey}
 * unchanged. {@link AIClient#getFileList} callers must decide whether
 * to retry, degrade gracefully, or propagate.</p>
 */
public class ProviderFileException extends Exception
{
    /**
     * Constructs a ProviderFileException with the given detail message.
     *
     * @param message the detail message describing the failure
     */
    public ProviderFileException( String message )
    {
        super( message );
    }

    /**
     * Constructs a ProviderFileException with a detail message and a
     * cause.
     *
     * @param message the detail message describing the failure
     * @param cause   the underlying exception that caused this failure
     */
    public ProviderFileException( String message, Throwable cause )
    {
        super( message, cause );
    }
}
