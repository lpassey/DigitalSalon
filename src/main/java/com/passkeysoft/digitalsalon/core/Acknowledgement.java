package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.persistence.ContributionRecord;


/**
 * Canonical broadcast message returned by
 * {@link ContributionManager#add(com.passkeysoft.digitalsalon.persistence.ContributionRecord)}
 * and forwarded by {@link MasterControlProgram} to all logged-in human
 * participants in the Salon.
 *
 * <p>An Acknowledgement carries enough information for the client to
 * display a meaningful notification without requiring a separate database
 * query. The client may use {@code contentPreview} for a notification
 * snippet, and {@code contributionRecordId} to request the full
 * contribution content if needed.</p>
 *
 * <p>Acknowledgements are ephemeral — they are not persisted. They exist
 * only for the duration of the broadcast.</p>
 */
public class Acknowledgement
{
    /**
     * The {@code record_id} assigned to the persisted Contribution.
     * Clients may use this to request the full contribution content.
     */
    public final int contributionRecordId;
    
    /**
     * The participant who authored the contribution.
     * {@code "system"} for tool responses and scars.
     */
    public final String participantId;
    
    /**
     * The display name of the authoring participant, included so the
     * client does not need a separate lookup to render a notification.
     */
    public final String displayName;
    

    /**
     * The contribution timestamp, epoch millis.
     */
    public final long timestamp;
    
    /**
     * A short preview of the contribution content for display in
     * notifications. Null for {@link ContributionRecord.ContributionType#TOOL_CALL},
     * {@link ContributionRecord.ContributionType#TOOL_RESPONSE}, and
     * {@link ContributionRecord.ContributionType#SCAR} contributions.
     */
    public final String contentPreview;
    
    /**
     * The ID of the Salon in which this contribution was made. Used by
     * {@link MasterControlProgram} to identify which participants should
     * receive this broadcast.
     */
    public final String salonId;
    
    /**
     * Maximum number of characters included in {@code contentPreview}.
     */
    private static final int PREVIEW_MAX_CHARS = 120;
    
    /**
     * Constructs an Acknowledgement from the given parameters.
     *
     * <p>If {@code fullContent} is non-null and the contribution type is
     * {@link ContributionType#TEXT} or {@link ContributionType#FILE_UPLOAD},
     * a preview of up to {@link #PREVIEW_MAX_CHARS} characters is
     * extracted from {@code fullContent}. For all other types
     * {@code contentPreview} is null.</p>
     *
     * @param contributionRecordId the SQLite record_id of the contribution
     * @param participantId        the authoring participant's ID
     * @param displayName          the authoring participant's display name
     * @param timestamp            the contribution timestamp, epoch millis
     * @param fullContent          the full contribution text, or null
     * @param salonId              the ID of the Salon
     */
    public Acknowledgement( int contributionRecordId,
            String participantId,
            String displayName,
            long timestamp,
            String fullContent,
            String salonId )
    {
        this.contributionRecordId = contributionRecordId;
        this.participantId        = participantId;
        this.displayName          = displayName;
        this.timestamp            = timestamp;
        this.salonId              = salonId;
        
        if ( fullContent != null )
        {
            this.contentPreview = fullContent.length() <= PREVIEW_MAX_CHARS
                                  ? fullContent
                                  : fullContent.substring( 0, PREVIEW_MAX_CHARS ) + "…";
        }
        else
        {
            this.contentPreview = null;
        }
    }
}
