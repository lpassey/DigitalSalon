package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part representing a recorded failure from an AI participant.
 *
 * <p>Scars are synthetic contributions written by MCP when an LLM
 * invocation fails. They are always attributed to the AI participant
 * that failed, never to the system. The {@code failureReason} field
 * carries a structured code; {@code failureExplanation} carries the
 * provider's raw explanation text.</p>
 *
 * <p>In the XML conversation history produced by
 * {@link com.passkeysoft.digitalsalon.api.AIClient#collapseAndBridge},
 * a ScarPart renders as {@code <message type="SCAR">} with
 * {@code <failure-reason>} and {@code <failure-text>} child elements,
 * immediately following the contribution that triggered the failure.</p>
 */
public class ScarPart extends Part
{
    /** Structured failure reason code, e.g. SAFETY_BLOCK, NETWORK_ERROR. */
    public final String failureReason;
    
    /** The provider's raw explanation text, or null if none was recorded. */
    public final String failureExplanation;
    
    /**
     * Constructs a ScarPart recording a failed AI invocation.
     *
     * @param modelId            the model identifier of the AI participant
     *                           that failed; used as the {@code participant}
     *                           attribute in the XML history. Must not be null.
     * @param timestamp          when the failure occurred
     * @param contributionId     the {@code record_id} of the scar record in
     *                           the contributions table
     * @param failureReason      structured failure reason code, e.g.
     *                           {@code SAFETY_BLOCK}, {@code NETWORK_ERROR},
     *                           {@code MODEL_REFUSAL}, {@code INVALID_REQUEST},
     *                           {@code TOOL_FAILURE}, {@code STALE_FILE_ID},
     *                           {@code PARSE_ERROR}; must not be null
     * @param failureExplanation the provider's raw explanation text, or null
     *                           if no explanation was recorded
     */
    public ScarPart( String modelId,
            Instant timestamp,
            int     contributionId,
            String  failureReason,
            String  failureExplanation )
    {
        super( modelId, timestamp, contributionId );
        this.failureReason      = failureReason;
        this.failureExplanation = failureExplanation;
    }
    
    @Override
    public String describe()
    {
        return "WTF";
    }
}