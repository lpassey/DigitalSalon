package com.passkeysoft.digitalsalon.dto;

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
    /** The name of the tool as the LLM will refer to it. */
    public final String name;

    /**
     * A human-readable description of what the tool does and when to
     * use it. Quality of this description directly affects the LLM's
     * ability to invoke the tool correctly.
     */
    public final String description;

    /**
     * The input schema for this tool as a JSON Schema string. Describes
     * the parameters the tool accepts, their types, and which are required.
     */
    public final String schemaJson;

    /**
     * Constructs a ToolDefinition with the given name, description,
     * and input schema.
     *
     * @param name        the tool name
     * @param description a description of the tool's purpose and usage
     * @param schemaJson  the input schema as a JSON Schema string
     */
    public ToolDefinition( String name,
                           String description,
                           String schemaJson )
    {
        this.name        = name;
        this.description = description;
        this.schemaJson  = schemaJson;
    }
}
