package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager;
import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolClassRecord;

/**
 * Describes one tool available to an LLM — name, description, schemas,
 * and the class that implements it. A plain data-carrying value object,
 * deliberately ignorant of the database: this is what a tool means to
 * an LLM provider, a tool author, or a UI, as distinct from how a row
 * in {@code tool_definitions} is stored.
 *
 * <p><strong>THIS DATA TRANSFER OBJECT IS DESIGNED TO MIRROR
 * {@link com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolRecord},
 * A DATA ACCESS OBJECT. Do not add, rename, or remove a field here
 * without consulting that class's field list first, and updating
 * {@code hydrateToolDefinition()}, {@code addToolDefinition()}, and
 * {@code updateTool()} to match. Nothing enforces this automatically.</strong></p>
 */
public class ToolDefinition
{
    /**
     * A record containing all the data needed by the Java class implementing this tool
     */
    public ToolClassRecord classRecord;

    public int recordId;

    /**
     * The name of the tool as the LLM will refer to it.
     */
    public final String toolName;

    public String displayName;

    /**
     * A description of the tool's purpose and usage, sent to the LLM.
     */
    public final String description;

    /**
     * The input schema for this tool as a JSON Schema string. Describes
     * the parameters the tool accepts, their types, and which are required.
     */
    public final String inputSchema;

    /**
     * The output schema for this tool as a JSON Schema string, describing
     * the structure of a successful result. {@code null} for a tool with
     * no declared output schema — the common case.
     */
    public final String outputSchema;

    /**
     * Return this tools output only when it is in the last user turn
     * of a conversation.
     */
    public boolean isJit = false;

    public int selectionState;

    /**
     * Constructs a ToolDefinition with the given name, description,
     * and input schema.
     *
     * @param classRecord  the tool class that implements this tool
     * @param name         the tool name
     * @param description  a description of the tool's purpose and usage
     * @param inputSchema  A JSON schema string containing a map of all
     *                     the parameters associated with this tool
     * @param outputSchema the tool's output schema, as a JSON Schema
     *                     string, or {@code null} if none is declared
     */
    public ToolDefinition(
            ToolClassRecord classRecord,
            int recordId,
            String name,
            String displayName,
            String description,
            String inputSchema,
            String outputSchema,
            int isPreselected,
            boolean isJit )
    {
        this.classRecord = classRecord;
        this.recordId = recordId;
        this.toolName = name;
        this.displayName = displayName;
        this.description = description;
        this.inputSchema = inputSchema;
        this.outputSchema = outputSchema;
        this.selectionState = isPreselected;
        this.isJit = isJit;
    }

    /**
     * Constructs a ToolDefinition from a persisted {@code tool_definitions}
     * row and its already-resolved owning class.
     *
     *  // SYNC POINT: every field read/written here must match ToolRecord and
     *  // ToolDefinition exactly. Adding a field to one without this method is
     *  // the specific mistake this comment exists to prevent.
     *
     * <p>Using this constructor instead of copying fields by hand reinforces
     * the required linkage with
     * {@link com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolRecord} —
     * a caller working from a {@code ToolRecord} has one call to make here,
     * not seven fields to get right individually.</p>
     *
     * @param classRecord the already-resolved owning class record
     * @param record      the persisted row to copy fields from
     */

    public ToolDefinition( ToolClassRecord classRecord, ToolDefinitionManager.ToolRecord record )
    {
        this.classRecord = classRecord;
        this.toolName = record.toolName;
        this.displayName = record.displayName;
        this.description = record.description;
        this.inputSchema = record.inputSchema;
        this.outputSchema = record.outputSchema;
        this.isJit = record.isJit;
        this.selectionState = record.isEnabled;
        this.recordId = record.getRecordId();
    }

    public String getToolRef()
    {
        return new StringBuilder(toolName)
                .append( "_" ).append( recordId ).toString();
    }
}
