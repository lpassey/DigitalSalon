package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

/**
 * A Part representing the result of a tool invocation returned to the LLM.
 *
 * <p>ToolResultPart is the system's response to a {@link ToolCallPart}. It
 * carries the same {@code toolCallId} as the originating call, which the
 * LLM provider uses to correlate the result with the request.</p>
 *
 * <p>Tool results may be simple JSON strings ({@code resultJson}) or
 * multimodal content ({@code contentParts}) — for example, a ReadFile
 * tool might return both a text description and the file's binary contents
 * as an {@link InlineDataPart}. Exactly one of {@code resultJson} or
 * {@code contentParts} should be non-null/non-empty for a given result.</p>
 *
 * <p>Maps to:</p>
 * <ul>
 *   <li>Anthropic: {@code {"type": "tool_result", "tool_use_id": "...",
 *       "content": [...]}}</li>
 *   <li>Gemini: {@code {"functionResponse": {"id": "...", "name": "...",
 *       "response": {...}}}}</li>
 *   <li>OpenAI: function result structure within a message</li>
 * </ul>
 */
public class ToolResultPart extends Part
{
    /**
     * Unique identifier matching the originating {@link ToolCallPart}.
     * Both the call and the result must be included together in any
     * AIRequest that contains this tool interaction.
     */
    public final String toolCallId;

    /** The name of the tool that was invoked. */
    public final String toolName;

    /**
     * The tool result as a JSON string. Non-null for simple scalar or
     * structured results. Null if the result is multimodal and carried
     * in {@code contentParts}.
     */
    public final String resultJson;

    /**
     * Whether the tool invocation produced an error. When true,
     * {@code resultJson} contains the error description.
     */
    public final boolean isError;

    /**
     * Multimodal content parts for results that include binary data
     * (e.g. a file read returning both text metadata and binary content).
     * Empty list for simple results carried in {@code resultJson}.
     */
    public final List<Part> contentParts;

    /**
     * Constructs a ToolResultPart for a simple JSON result.
     *
     * @param participantId the system participant returning this result
     * @param timestamp     when this result was produced
     * @param contributionId      the database record ID of this contribution
     * @param toolName      the name of the tool that was invoked
     * @param toolCallId    ID matching the originating ToolCallPart
     * @param resultJson    the tool result as a JSON string
     * @param isError       whether the tool invocation produced an error
     */
    public ToolResultPart( int participantId, String participantName,
                           Instant timestamp,
                           int    contributionId,
                           String toolName,
                           String toolCallId,
                           String resultJson,
                           boolean isError )
    {
        super( participantId, participantName, timestamp, contributionId );
        this.toolCallId   = toolCallId;
        this.toolName     = toolName;
        this.resultJson   = resultJson;
        this.isError      = isError;
        this.contentParts = Collections.emptyList();
    }

    /**
     * Constructs a ToolResultPart for a multimodal result that includes
     * binary content parts (e.g. a file read returning binary data).
     *
     * @param participantId the system participant returning this result
     * @param timestamp     when this result was produced
     * @param recordId      the database record ID of this contribution
     * @param toolCallId    ID matching the originating ToolCallPart
     * @param toolName      the name of the tool that was invoked
     * @param isError       whether the tool invocation produced an error
     * @param contentParts  the multimodal content parts of the result
     */
    public ToolResultPart( int participantId, String participantName,
                           Instant timestamp,
                           int     recordId,
                           String toolCallId,
                           String toolName,
                           boolean isError,
                           List<Part> contentParts )
    {
        super( participantId, participantName, timestamp, recordId );
        this.toolCallId   = toolCallId;
        this.toolName     = toolName;
        this.resultJson   = null;
        this.isError      = isError;
        this.contentParts = Collections.unmodifiableList( contentParts );
    }

    @Override
    public String describe()
    {
        return "ToolResultPart["
                + participantId + " @ "
                + timestamp + "]: id="
                + toolCallId + ", tool="
                + toolName
                + ( isError ? " [ERROR]" : "" )
                + ( contentParts.isEmpty() ? "" :
                    ", " + contentParts.size() + " content parts" );
    }
}
