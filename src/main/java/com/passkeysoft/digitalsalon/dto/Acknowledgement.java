package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.core.MasterControlProgram;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;

import java.io.IOException;


/**
 * Canonical broadcast message returned by
 * {@link ContributionManager#acknowledge(ContributionRecord, String, String)}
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
     * 0 for tool responses and scars.
     */
    public final int participantId;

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
     *  The contribution content for display in
     * notifications.
     */
    public final String fullContent;

    /**
     * The ID of the Salon in which this contribution was made. Used by
     * {@link MasterControlProgram} to identify which participants should
     * receive this broadcast.
     */
    public final String salonId;

    /**
     * The ID of the model to include in this conversation. If non-zero
     * the {@link MasterControlProgram} will create an AIRequest object and
     * send it to this model.
     */
    public final int modelParticipantId;

    public final boolean isAiGenerated;

    public final String originalFileName;

    public final String failureReason;

    /**
     * Position of this contribution in the collapsed conversation, counting
     * only displayed (non-tool) contributions. Used by the client for
     * ordering; contribution_record_id is the label and dedup key.
     * Valid only until the next supersession, which triggers a reload.
     */

    public final int displayPosition;

    /**
     * Constructs an Acknowledgement from the given contribution.
     *
     * @param contribution    the ContributionRecord
     * @param displayName          the authoring participant's display name
     * @param salonId              the ID of the Salon
     */
    public Acknowledgement(String salonId, String displayName, int displayPosition, ContributionRecord contribution )
            throws IOException
    {
        StringBuilder content     = new StringBuilder();
        this.originalFileName     = contribution.localFilePath;
        content.append( contribution.getUtterance() );
        this.fullContent          = content.toString();
        this.contributionRecordId = contribution.contributionId;
        this.participantId        = contribution.participantId;
        this.displayName          = displayName;
        this.displayPosition      = displayPosition;
        this.timestamp            = contribution.timestamp;
        this.salonId              = salonId;
        this.modelParticipantId   = contribution.modelId;
        this.isAiGenerated        = contribution.isAiGenerated();
        this.failureReason        = contribution.failureReason;
    }
}
