package com.passkeysoft.digitalsalon.dto;

import java.util.List;

/**
 * Carries the parameters for a single contribution submission from a UI
 * caller to the MasterControlProgram.
 *
 * <p>A {@code PendingSubmission} is constructed by the UI (e.g. Tron or the
 * CLI) and placed on the MCP's submission queue via
 * {@link com.passkeysoft.digitalsalon.core.MasterControlProgram#submit}.
 * The MCP's service thread dequeues it and drives the full processing
 * sequence: persistence, optional LLM dispatch, and broadcast.</p>
 *
 * <p>This is a pure data holder. All validation is the responsibility of
 * the MCP. No invariants are enforced here.</p>
 */
public class Submission
{
    /**
     * The participant submitting this contribution. Must correspond to
     * a registered participant in the ParticipantManager.
     */
    public final int participantId;

    /**
     * The connection identifier that this contributiont arrived on.
     */
    public final String connectionId;

    /**
     * The Salon this contribution belongs to. Used by the MCP to route
     * the submission to the correct ContributionManager.
     */
    public final String salonId;

    /**
     * The natural language text of the contribution. May be null if
     * this is a file-only submission.
     */
    public String utterance;

    /**
     * This submission contains a request to create a new Salon branch
     */
    public String newBranch;

    /**
     * The model to invoke after persisting this contribution. Null if
     * no LLM response is needed — the contribution will be persisted
     * and broadcast with no further processing.
     */
    public final String modelId;

    /**
     * Local filesystem path of an uploaded file to include with this
     * contribution. Null if no file is being submitted.
     */
    public final List<String> fileNames;

    /**
     * A participant-supplied behavioral augmentation for the LLM
     * invocation. Null if no custom instruction is active for this
     * submission.
     */
    public final String customInstruction;

    public final List<Integer> toolIds;
    
    /**
     * Record ids of the contributions this contribution supersedes. Empty
     * for an ordinary contribution.
     */
    public List<Integer> supersededIds = List.of();
    
    /**
     * Constructs a PendingSubmission with all parameters.
     *
     * @param salonId           the Salon this contribution belongs to
     * @param participantId     the submitting participant's ID
     * @param utterance         the natural language text, or null
     * @param modelName         the name of the model to invoke, or null
     * @param fileNames          local path of an uploaded file, or null
     * @param customInstruction behavioral augmentation for the LLM, or null
     */
    public Submission( String salonId,
                              int    participantId,
                              String connectionId,
                              String utterance,
                              String modelName,
                              String newBranch,
                              List<String> fileNames,
                              List<Integer> toolIds,
                              String customInstruction )
    {
        this.salonId           = salonId;
        this.participantId     = participantId;
        this.connectionId      = connectionId;
        this.utterance         = utterance;
        this.newBranch         = newBranch;
        this.modelId           = modelName;
        this.fileNames         = fileNames;
        this.toolIds = toolIds;
        this.customInstruction = customInstruction;
    }
}
