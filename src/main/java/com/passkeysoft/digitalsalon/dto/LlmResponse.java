package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * Canonical normalized response from an LLM provider.
 *
 * <p>LlmResponse is produced by AIClient subclasses and returned to the
 * MasterControlProgram, which passes it to ContributionManager for
 * persistence. It is never returned directly to web clients — clients
 * receive only the broadcast Acknowledgement after the response has been
 * persisted as a Contribution.</p>
 *
 * <p>On failure, {@code isFailure} is true and {@code failureReason}
 * describes the cause. The MCP persists a Scar Contribution attributed
 * to the AI participant that failed.</p>
 */
public class LlmResponse
{
    /** The ID of the Salon in which this response was generated. */
    public final String salonId;

    /**
     * The text content of the response. Null for failure responses
     * and for responses that consist entirely of tool calls.
     */
    public final String content;

    /** The model identifier that produced this response. */
    public final String modelId;

    /** The provider that produced this response: ANTHROPIC, OPENAI, GEMINI. */
    public final String provider;

    /**
     * The participant ID of the AI participant that produced this response.
     * Matches the participant_id that will be stored on the resulting
     * Contribution.
     */
    public final String participantId;

    /** When this response was received from the provider. */
    public final Instant timestamp;

    /** Token usage statistics for this invocation. */
    public final TokenUsage usage;

    /** The temperature parameter used for this invocation. */
    public final Double temperature;

    /** The top_p parameter used for this invocation. */
    public final Double topP;

    /** Whether this response represents a failure. */
    public final boolean isFailure;

    /**
     * The failure reason code, or null if the invocation was successful.
     * Values: NETWORK_ERROR, SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     * TOOL_FAILURE, STALE_FILE_ID.
     */
    public final String failureReason;

    /**
     * Constructs a successful LlmResponse.
     *
     * @param salonId       the Salon ID
     * @param content       the response text content
     * @param modelId       the model that responded
     * @param provider      the provider that responded
     * @param participantId the AI participant ID
     * @param timestamp     when the response was received
     * @param usage         token usage statistics
     * @param temperature   the temperature parameter used
     * @param topP          the top_p parameter used
     */
    public LlmResponse( String salonId,
                        String content,
                        String modelId,
                        String provider,
                        String participantId,
                        Instant timestamp,
                        TokenUsage usage,
                        Double temperature,
                        Double topP )
    {
        this.salonId       = salonId;
        this.content       = content;
        this.modelId       = modelId;
        this.provider      = provider;
        this.participantId = participantId;
        this.timestamp     = timestamp;
        this.usage         = usage;
        this.temperature   = temperature;
        this.topP          = topP;
        this.isFailure     = false;
        this.failureReason = null;
    }

    /**
     * Constructs a failure LlmResponse (Scar).
     *
     * @param salonId       the Salon ID
     * @param modelId       the model that was invoked
     * @param provider      the provider that was invoked
     * @param participantId the AI participant that failed
     * @param timestamp     when the failure occurred
     * @param failureReason the failure reason code
     */
    public LlmResponse( String salonId,
                        String modelId,
                        String provider,
                        String participantId,
                        Instant timestamp,
                        String failureReason )
    {
        this.salonId       = salonId;
        this.content       = null;
        this.modelId       = modelId;
        this.provider      = provider;
        this.participantId = participantId;
        this.timestamp     = timestamp;
        this.usage         = null;
        this.temperature   = null;
        this.topP          = null;
        this.isFailure     = true;
        this.failureReason = failureReason;
    }
}
