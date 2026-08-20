package com.passkeysoft.digitalsalon.dto;

import com.passkeysoft.digitalsalon.persistence.ToolDefinitionManager.ToolClassRecord;

/**
 * Defines a tool available to the LLM during a request.
 *
 * <p>ToolDefinition describes a callable function that the LLM may invoke.
 * The schema is expressed as a JSON string conforming to the JSON Schema
 * specification, which all three providers (Anthropic, OpenAI, Gemini)
 * accept in compatible but not identical forms. AIClient subclasses are
 * responsible for translating the schemaJson into their provider's
 * required format.</p>
 */
public class ToolDefinition
{
    /** A record containing all the data needed by the Java class implementing this tool */
    public ToolClassRecord classRecord;

    /** The name of the tool as the LLM will refer to it. */
    public final String name;

    /** A description of the tool's purpose and usage, sent to the LLM. */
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
     * Constructs a ToolDefinition with the given name, description,
     * and input schema.
     *
     * @param classRecord the tool class that implements this tool
     * @param name        the tool name
     * @param description a description of the tool's purpose and usage
     * @param inputSchema A JSON schema string containing a map of all the parameters associated with this tool
     * @param outputSchema the tool's output schema, as a JSON Schema
     *                     string, or {@code null} if none is declared
     */
    public ToolDefinition(
            ToolClassRecord classRecord,
                            String name,
                            String description,
                            String inputSchema,
                            String outputSchema )
    {
        this.classRecord  = classRecord;
        this.name         = name;
        this.description  = description;
        this.inputSchema  = inputSchema;
        this.outputSchema = outputSchema;
    }
}
