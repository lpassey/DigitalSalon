package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * Abstract base class for all content fragments within an {@link Exchange}.
 *
 * <p>A Part is the smallest typed, attributed unit of content in an AIRequest.
 * Every Part carries the identity of its author ({@code participantId}), the
 * timestamp of the Contribution from which it was derived, and the stable
 * database record ID ({@code recordId}) of that Contribution.</p>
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
 * <h2>Attribution prefix format</h2>
 * <p>AIClient subclasses inject the attribution as a text prefix when
 * serializing Parts to provider wire format:</p>
 * <pre>[EV 42 | 2026-05-06 14:23 UTC | alice-ashford]</pre>
 * <p>The {@code EV} prefix and stable {@code recordId} allow LLMs to refer
 * back to specific contributions by number — both in their own reasoning and
 * in the structured foreign-event format used to represent contributions from
 * other models. Transient Parts (e.g. the lost-data scar inserted by
 * ContributionManager) carry {@code recordId = 0} to indicate they have no
 * corresponding database row.</p>
 */
public abstract class Part
{
    /**
     * The participant who authored this Part. Populated from the
     * {@code participant_id} field of the originating Contribution.
     * {@code "system"} for tool responses.
     */
    public final int participantId;
    
    public final String participantName;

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
     * The stable database record ID of the Contribution from which this
     * Part was derived. Populated from {@code ContributionRecord.recordId}.
     *
     * <p>Included in the attribution prefix so that LLMs can refer back to
     * specific contributions by number. This is particularly important for
     * the deferred tool result pattern, where a model may need to refer back
     * to "EV 10" when its pending result finally arrives.</p>
     *
     * <p>Transient Parts that have no corresponding database row (e.g. the
     * lost-data scar inserted by ContributionManager when consecutive AI
     * responses are detected) carry {@code recordId = 0}.</p>
     */
    public final int contributionId;

    /**
     * Constructs a Part with the given attribution, timestamp, and record ID.
     *
     * @param participantId the participant who authored this content
     * @param timestamp     when this contribution was made
     * @param contributionId      the database record ID; 0 for transient Parts
     */
    protected Part( int participantId, String participantName, Instant timestamp, int contributionId )
    {
        this.participantId = participantId;
        this.participantName = participantName;
        this.timestamp     = timestamp;
        this.contributionId = contributionId;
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
     * Formats the attribution prefix that AIClient subclasses prepend to
     * text content when serializing this Part to a provider wire format.
     *
     * <p>Format: {@code [EV recordId | yyyy-MM-dd HH:mm UTC | participantId]}</p>
     *
     * <p>The {@code EV} tag and record ID allow LLMs to refer back to
     * specific contributions by number. Transient Parts with
     * {@code recordId = 0} omit the EV prefix to avoid implying a
     * database record that does not exist.</p>
     *
     * @return the formatted attribution prefix string
     */
//    public String formatAttributionPrefix()
//    {
//        java.time.format.DateTimeFormatter formatter =
//                java.time.format.DateTimeFormatter
//                        .ofPattern( "yyyy-MM-dd HH:mm" )
//                        .withZone( java.time.ZoneOffset.UTC );
//
//        String timeAndParticipant = formatter.format( timestamp )
//                + " UTC | " + participantId;
//
//            return "[EV " + contributionId + " | " + timeAndParticipant + "]";
//    }
}
