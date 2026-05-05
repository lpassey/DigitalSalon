package com.passkeysoft.digitalsalon.dto;

/**
 * Provider-neutral descriptor for a file stored on a provider's file
 * storage service.
 *
 * <p>Returned by {@link com.passkeysoft.digitalsalon.api.AIClient#getFileList}.
 * MCP uses this list to reconcile the local file ID cache
 * ({@code gemini_files.properties}, etc.) against what the provider
 * actually has — purging stale entries for files that have expired or
 * been deleted.</p>
 *
 * <p>All fields except {@code fileUri} and {@code displayName} may be
 * null depending on what the provider returns. The only field guaranteed
 * to be non-null is {@code fileUri} — it is the stable identifier used
 * in request bodies and as the value in the provider file ID cache.</p>
 */
public class ProviderFile
{
    /**
     * The full provider file URI. Used directly in wire-format requests.
     * Example: {@code "https://generativelanguage.googleapis.com/v1beta/files/abc-123"}
     * Never null.
     */
    public final String fileUri;
    
    /**
     * The human-readable display name supplied at upload time.
     * For Gemini this is the original filename. Never null.
     */
    public final String displayName;
    
    /**
     * The provider's internal resource name or opaque file ID.
     * For Gemini this is {@code "files/abc-123"}. May be null for
     * providers that use the URI as the sole identifier.
     */
    public final String resourceName;
    
    /**
     * The MIME type of the file as recorded by the provider.
     * May differ from the MIME type supplied at upload time if the
     * provider performs its own detection. May be null.
     */
    public final String mimeType;
    
    /**
     * The provider's expiry timestamp as an ISO-8601 string, or null
     * if the provider does not expire files. Gemini files expire after
     * 48 hours; the provider returns this as a string in the list response.
     */
    public final String expiryTime;
    
    
    /**
     * Constructs a ProviderFile descriptor.
     *
     * @param fileUri      the full provider file URI; never null
     * @param displayName  the display name supplied at upload; never null
     * @param resourceName the provider's internal resource name; may be null
     * @param mimeType     the MIME type as recorded by the provider; may be null
     * @param expiryTime   the expiry timestamp as ISO-8601 string; may be null
     */
    public ProviderFile( String fileUri,
            String displayName,
            String resourceName,
            String mimeType,
            String expiryTime )
    {
        this.fileUri      = fileUri;
        this.displayName  = displayName;
        this.resourceName = resourceName;
        this.mimeType     = mimeType;
        this.expiryTime   = expiryTime;
    }
    
    
    /**
     * Returns a log-friendly description of this file descriptor.
     *
     * @return description string
     */
    @Override
    public String toString()
    {
        return String.format( "ProviderFile[%s / %s%s]",
                displayName,
                fileUri,
                expiryTime != null ? " expires=" + expiryTime : "" );
    }
}
