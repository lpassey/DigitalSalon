package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part referencing a file stored in the FileRepository.
 *
 * <p>FileReferencePart carries a stable local file key that is resolved to
 * a provider-specific file ID by the AIClient subclass during wire-format
 * serialization. The stable key never changes even if the provider file ID
 * is invalidated and the file must be re-uploaded.</p>
 *
 * <p>Use FileReferencePart for large persistent documents (papers, reports,
 * datasets) that are stored in the FileRepository and may be referenced
 * across multiple AIRequests. For transient binary data returned by tool
 * calls, use {@link InlineDataPart} instead.</p>
 *
 * <p>Maps to:</p>
 * <ul>
 *   <li>Anthropic: document content block with
 *       {@code {"type": "file", "file_id": "..."}}</li>
 *   <li>Gemini: {@code {"fileData": {"mimeType": "...", "fileUri": "..."}}}</li>
 *   <li>OpenAI: file reference via tools or preprocessing</li>
 * </ul>
 */
public class FileReferencePart extends Part
{
    /**
     * Stable local identifier for this file in the FileRepository.
     * Resolved to a provider-specific file ID by the AIClient subclass.
     * Never changes even if the provider file ID expires.
     */
    public String remoteKey;

    /**
     * The MIME type of the referenced file, e.g. {@code "application/pdf"},
     * {@code "text/plain"}.
     */
    public String mimeType;
    
    /** The original human-readable filename, e.g. {@code "paper.pdf"}.
     *  Preserved here because {@code fileKey} is replaced with a provider
     *  URI by MCP before send() — after hydration the original name is
     *  no longer recoverable from fileKey. Used by collapseAndBridge()
     *  to populate {@code <file-name>} elements in the XML narrative. */
    public String fileName;
    
    public String localFilePath;
    
    /**
     * Constructs a FileReferencePart with the given attribution, timestamp,
     * record ID, file key, and MIME type.
     *
     * @param participantId the participant who uploaded or referenced this file
     * @param timestamp     when this file reference was contributed
     * @param contributionId the database record ID of this contribution
     * @param fileKey       stable local key for the file in FileRepository
     * @param mimeType      the MIME type of the referenced file
     */
    public FileReferencePart( int participantId,
                              Instant timestamp,
                              int     contributionId,
                              String filepath,
                              String mimeType,
                              String fileName )
    {
        super( participantId, timestamp, contributionId );
        this.localFilePath  = filepath;
        this.mimeType = mimeType;
        this.fileName = fileName;
    }

    @Override
    public String describe()
    {
        return "FileReferencePart["
                + participantId + " @ "
                + timestamp + "]: key="
                + localFilePath + ", type="
                + mimeType;
    }
}
