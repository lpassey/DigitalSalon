package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * Abstract base class for all content fragments within an {@link Exchange}.
 *
 * <p>A Part is the smallest typed, attributed unit of content in an AIRequest.
 * Every Part carries the identity of its author ({@code participantId}) and
 * the timestamp of the Contribution from which it was derived. These fields
 * are present on all Part types regardless of content.</p>
 *
 * <p>Parts are ephemeral — they are never persisted to the database. They are
 * always derived from {@link com.passkeysoft.digitalsalon.persistence.ContributionRecord}
 * instances during AIRequest construction and exist only for the duration of
 * a single LLM invocation.</p>
 *
 * <p>The concrete subclass hierarchy covers all content types supported
 * across Anthropic, OpenAI, and Gemini providers:</p>
 * <ul>
 *   <li>{@link TextPart} — plain text contribution</li>
 *   <li>{@link InlineDataPart} — binary data with MIME type (transient
 *       tool results such as file reads)</li>
 *   <li>{@link FileReferencePart} — reference to a file in FileRepository</li>
 *   <li>{@link ToolCallPart} — LLM requesting a tool invocation</li>
 *   <li>{@link ToolResultPart} — system returning a tool result to the LLM</li>
 * </ul>
 *
 * <p>Timestamp rendering: AIClient subclasses inject the timestamp as a
 * text prefix when serializing Parts to provider wire format:
 * {@code [2026-04-23 09:15 UTC — alice-ashford]}</p>
 */
public abstract class Part
{
    /**
     * The participant who authored this Part. Populated from the
     * {@code participant_id} field of the originating Contribution.
     * {@code "system"} for tool responses.
     */
    public final String participantId;

    /**
     * The timestamp of the Contribution from which this Part was derived.
     * Populated from the {@code timestamp} field of the originating
     * Contribution (epoch millis, converted to Instant).
     *
     * <p>Used by AIClient subclasses to inject a chronological prefix
     * into the wire-format representation of this Part, giving the LLM
     * temporal context about the conversation.</p>
     */
    public final Instant timestamp;

    /**
     * Constructs a Part with the given attribution and timestamp.
     *
     * @param participantId the participant who authored this content
     * @param timestamp     when this contribution was made
     */
    protected Part( String participantId, Instant timestamp )
    {
        this.participantId = participantId;
        this.timestamp     = timestamp;
    }

    /**
     * Returns a human-readable summary of this Part for logging and
     * debugging. Implementations should include the Part type, participant
     * ID, and a brief content description without including full content
     * that might be sensitive or excessively long.
     *
     * @return a human-readable summary string
     */
    public abstract String describe();

    /**
     * Formats the attribution prefix that AIClient subclasses prepend
     * to text content when serializing this Part to a provider wire format.
     *
     * <p>Format: {@code [yyyy-MM-dd HH:mm UTC — participantId]}</p>
     *
     * @return the formatted attribution prefix string
     */
    public String formatAttributionPrefix()
    {
        java.time.format.DateTimeFormatter formatter =
                java.time.format.DateTimeFormatter
                        .ofPattern( "yyyy-MM-dd HH:mm" )
                        .withZone( java.time.ZoneOffset.UTC );

        return "[" + formatter.format( timestamp )
                + " UTC — " + participantId + "]";
    }
}
