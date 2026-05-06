package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part representing an LLM's request to invoke a tool.
 *
 * <p>ToolCallPart is produced when an LLM response includes a tool
 * invocation request. It carries a unique {@code toolCallId} that must
 * be matched by the corresponding {@link ToolResultPart} when the tool
 * result is returned to the LLM in a subsequent AIRequest.</p>
 *
 * <p>Both Anthropic and OpenAI require the tool call ID to round-trip
 * between call and response. The {@code toolCallId} is persisted in the
 * {@code contributions} table so that ContributionManager can reconstruct
 * matched pairs when building AIRequests.</p>
 *
 * <p>{@code modelId} identifies the model that issued this tool call.
 * This is used by each AIClient subclass to determine tool call ownership
 * — owned tool calls are emitted as structured tool_call blocks; foreign
 * tool calls are flattened to descriptive text in the foreign event format.
 * See §4.10 of the design specification.</p>
 *
 * <p>Maps to:</p>
 * <ul>
 *   <li>Anthropic: {@code {"type": "tool_use", "id": "...", "name": "...",
 *       "input": {...}}}</li>
 *   <li>Gemini: {@code {"functionCall": {"id": "...", "name": "...",
 *       "args": {...}}}}</li>
 *   <li>OpenAI: function call structure within a message</li>
 * </ul>
 */
public class ToolCallPart extends Part
{
    /**
     * Unique identifier for this tool call. Must be matched by the
     * {@link ToolResultPart} that returns the result of this invocation.
     * Persisted in the contributions table.
     */
    public final String toolCallId;

    /** The name of the tool being invoked. */
    public final String toolName;

    /**
     * The arguments to pass to the tool, serialized as a JSON string.
     * Must conform to the tool's declared input schema.
     */
    public final String argumentsJson;
    
    /**
     * The model ID that issued this tool call. Used by AIClient subclasses
     * to determine tool call ownership — a tool call is owned by the target
     * model if this field matches the model being invoked. Nullable for
     * legacy contributions predating §4.10.
     */
    public final String modelId;
    
    /**
     * Constructs a ToolCallPart with the given attribution, timestamp,
     * contribution ID, tool call ID, tool name, arguments, and model ID.
     *
     * @param participantId  the AI participant that is requesting the
     *                       tool invocation
     * @param timestamp      when this tool call was made
     * @param contributionId       the database record ID of this contribution
     * @param toolCallId     unique ID linking this call to its result
     * @param toolName       the name of the tool to invoke
     * @param argumentsJson  the tool arguments as a JSON string
     * @param modelId        the model that issued this tool call; nullable
     */
    public ToolCallPart( String participantId,
                         Instant timestamp,
                         int     contributionId,
                         String toolCallId,
                         String toolName,
                         String argumentsJson,
                         String  modelId )
    {
        super( participantId, timestamp, contributionId );
        this.toolCallId     = toolCallId;
        this.toolName       = toolName;
        this.argumentsJson  = argumentsJson;
        this.modelId = modelId;
    }

    @Override
    public String describe()
    {
        return "ToolCallPart["
                + participantId + " @ "
                + timestamp + "]: id="
                + toolCallId + ", tool="
                + toolName;
    }
}
