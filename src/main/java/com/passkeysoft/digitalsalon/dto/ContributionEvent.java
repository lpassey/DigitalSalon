package com.passkeysoft.digitalsalon.dto;

/**
 * Wire format for a single contribution delivered to the browser via SSE.
 *
 * <p>Constructed by {@link com.passkeysoft.digitalsalon.core.Tron} from
 * an {@link Acknowledgement}, with display name resolved and any fields
 * not needed by the client omitted.</p>
 *
 * <p>Serialized to JSON by GSON for inclusion in the SSE {@code data:}
 * field. Field names use snake_case to match the JavaScript client's
 * expectations.</p>
 */
public class ContributionEvent
{
    /** The database record_id. Used by the client for ordering and dedup. */
    public final int    contribution_record_id;

    /**
     * The resolved display name of the authoring participant.
     * Never null — falls back to participantId if no display name is found.
     */
    public final String display_name;

    /** Contribution timestamp, epoch millis. */
    public final long   timestamp;

    /**
     * The contribution body as HTML. Markdown has been converted to HTML
     * by {@link com.passkeysoft.digitalsalon.core.Tron#md2html(String)}
     * at serialization time.
     */
    public final String full_content;

    /**
     * The model ID for AI contributions, or null for human contributions.
     * Non-null causes the client to render a model badge.
     */
    public final String model_id;

    /**
     * The names, comma separated, of all the files referenced by this contribution
     */
    public final String fileNames;

    public final String failure_reason;

    /**
     * Constructs a ContributionEvent from the given parameters.
     *
     * @param contributionRecordId the database record_id
     * @param displayName          resolved display name; must not be null
     * @param timestamp            epoch millis
     * @param fullContent          HTML body text
     * @param modelId              model ID for AI contributions, or null
     */
    public ContributionEvent( int    contributionRecordId,
            String displayName,
            long   timestamp,
            String fullContent,
            String modelId,
            String fileNames,
            String failureReason)
    {
        this.contribution_record_id = contributionRecordId;
        this.display_name           = displayName;
        this.timestamp              = timestamp;
        this.full_content           = fullContent;
        this.model_id               = modelId;
        this.fileNames              = fileNames;
        this.failure_reason         = failureReason;
    }
}
