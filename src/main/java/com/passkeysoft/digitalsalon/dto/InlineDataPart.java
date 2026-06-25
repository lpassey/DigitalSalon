package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part containing binary data with an associated MIME type.
 *
 * <p>InlineDataPart is used primarily for transient tool result payloads —
 * for example, the binary contents of a file returned by a ReadFile tool
 * call. It is not intended for large persistent documents; use
 * {@link FileReferencePart} for those.</p>
 *
 * <p>The data is carried inline in the AIRequest and is not persisted to the
 * FileRepository. It exists only for the duration of a single LLM invocation.</p>
 *
 * <p>Maps to:</p>
 * <ul>
 *   <li>Anthropic: image source block with base64 data</li>
 *   <li>Gemini: {@code {"inlineData": {"mimeType": "...", "data": "..."}}}</li>
 *   <li>OpenAI: base64-encoded content within a message part</li>
 * </ul>
 */
public class InlineDataPart extends Part
{
    /** The binary content of this Part. */
    public final byte[] data;

    /**
     * The MIME type of the binary content, e.g. {@code "application/pdf"},
     * {@code "image/jpeg"}, {@code "text/plain"}.
     */
    public final String mimeType;

    /**
     * Constructs an InlineDataPart with the given attribution, timestamp,
     * binary data, and MIME type.
     *
     * @param participantId the participant associated with this data
     *                      (typically {@code "system"} for tool results)
     * @param timestamp     when this data was produced
     * @param data          the binary content
     * @param mimeType      the MIME type of the binary content
     */
    public InlineDataPart( int participantId, String participantIdName,
                           Instant timestamp,
                           int contributionId,
                           byte[] data,
                           String mimeType )
    {
        super( participantId, participantIdName, timestamp, contributionId );
        this.data     = data;
        this.mimeType = mimeType;
    }

    @Override
    public String describe()
    {
        return "InlineDataPart["
                + participantId + " @ "
                + timestamp + "]: "
                + mimeType + ", "
                + ( data != null ? data.length : 0 )
                + " bytes";
    }
}
