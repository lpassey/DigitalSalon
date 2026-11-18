package com.passkeysoft.digitalsalon.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.passkeysoft.digitalsalon.dto.ToolDefinition;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Abstract base for all in-memory MCP tool implementations.
 *
 * <p>Subclasses are loaded reflectively by the MCP via
 * {@code Class.forName()} and instantiated with the no-argument
 * constructor. Every subclass must be stateless — multiple virtual
 * threads may execute the same class concurrently without cross-
 * contamination.</p>
 *
 * <p>Tool implementations are registered in the tool database by their
 * fully qualified class name. The MCP loads, instantiates, and executes
 * them without any knowledge of their internal logic.</p>
 */
public abstract class McpToolInstance
{
    protected static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @return The user-friendly name for this class of tools
     */
    public abstract String getDisplayName();    /* used by registration */

    /**
     * @return a user-friendly description for this class of tools.
     */
    public abstract String getDescription();    /* used by registration */

    /**
     * @return a list of the ToolDefinitions supported by the tool class
     */
    public abstract List<ToolDefinition> getTools();    /* used by registration */

    /**
     * Executes a single tool logic with the supplied arguments.
     *
     * <p>Implementations do not need to check {@link Thread#isInterrupted()}
     * themselves — {@code  MasterControlProgram#runTool} calls this method
     * on a dedicated thread and enforces the timeout. A subclass performing
     * genuinely uninterruptible work (a tight CPU loop with no blocking calls)
     * is not protected by this — see {@code MasterControlProgram#runTool}'s
     * documentation for that limitation.</p>
     *
     * @param toolName  the name of the tool being invoked
     * @param arguments type-safe map of JSON arguments from the LLM
     * @param instanceData   data required for the execution of this particular tool
     * @return execution result as a string (text or JSON)
    */
    public abstract String execute( String toolName, String arguments, Path salonPath, String instanceData );

    public static String rootMessage( Throwable error )
    {
        Throwable current = error;
        while (null != current.getCause() && current.getCause() != current)
            current = current.getCause();
        return null == current.getMessage() ? current.getClass().getSimpleName() : current.getMessage();
    }


    /*========================================================
     *  Static methods to support parsing and creation of JSON strings
     =========================================================*/
    protected static ToolDefinition newToolDef( String name, String displayName, String description, ObjectNode schema, boolean isJit )
    {
        try
        {
            // classRecord is assigned by the registration/persistence layer.
            return new ToolDefinition( null, 0, name, displayName, description,
                    JSON.writeValueAsString( schema ), null, 0, isJit );
        }
        catch (JsonProcessingException ignore)
        {
            return new ToolDefinition( null, 0, name, displayName, description,
                    schema.toString(), null, 0, isJit );
        }
    }


    /**
     * Navigates a chain of object field names and returns the node found
     * at the end of the path.
     *
     * <p>Each argument in {@code segments} is one literal field name —
     * no delimiter is parsed within a segment, so a field name containing
     * a period, slash, or any other character is passed as-is and never
     * misread as a path separator. Only descends through JSON objects;
     * an array is never indexed into by this method. Use
     * {@link #extractObjectList} to descend into an array of objects,
     * then call this method again on each element to reach fields
     * nested inside them.</p>
     *
     * @param node     the node to search — typically the root of a
     *                 parsed {@code arguments} document, or a single
     *                 element from the list returned by
     *                 {@link #extractObjectList}
     * @param segments one or more literal field names, e.g.
     *                 {@code extractJsonNode( root, "networking", "vpc_cidr" )}
     * @return the node found at the end of the path
     * @throws ParseException if any segment is missing from the JsonNode
     */
    protected static JsonNode extractJsonNode( JsonNode node, String... segments )
            throws ParseException
    {
        JsonNode current = node;

        for (String segment : segments)
        {
            if (null == current || current.isMissingNode())
            {
                current = null;
                break;
            }
            current = current.get( segment );
        }
        if (null == current || current.isMissingNode())
        {
            throw new ParseException( "No object at " + String.join( "/", segments ), 0 );
        }
        return current;
    }

    /**
     * Resolves {@code segments} via {@link #extractJsonNode} and returns
     * its value as a string.
     *
     * @param node     the node to search
     * @param segments one or more literal field names leading to a
     *                 scalar property, e.g. {@code "environment"} or
     *                 {@code "networking", "vpc_cidr"}
     * @return the string value of the resolved property
     */
    protected static String extractStringProperty( JsonNode node, String... segments )
            throws ParseException
    {
        return extractJsonNode( node, segments ).asText();
    }

    /**
     * Resolves {@code segments} via {@link #extractJsonNode} and returns
     * its elements as a list, for a property whose value is a JSON array
     * of objects.
     *
     * <p>Each returned {@link JsonNode} may be passed back into
     * {@link #extractStringProperty} or the other extractors to read a
     * field from that individual element.</p>
     *
     * @param node the node to search
     * @param segments one or more literal field names leading to an
     *                 array-valued property, e.g. {@code "compute_instances"}
     * @return the array's elements, in document order
     * @throws ParseException if the path is missing, or does
     *         not resolve to an array
     */
    protected static List<JsonNode> extractObjectList( JsonNode node, String... segments )
            throws ParseException
    {
        JsonNode target = extractJsonNode( node, segments );

        if (!target.isArray())
        {
            throw new ParseException( "Not an array: " + String.join( ".", segments ), 0 );
        }
        List<JsonNode> elements = new ArrayList<>();
        target.forEach( elements::add );
        return elements;
    }

    /**
     * Resolves {@code segments} via {@link #extractJsonNode} and returns
     * its fields as a string-to-string map, for a property whose value
     * is a JSON object with an arbitrary, caller-defined set of keys —
     * for example a free-form tags or annotations block.
     *
     * <p>The map's keys are returned exactly as written in the document,
     * undivided — a key containing a period or slash (e.g.
     * {@code "kubernetes.io/managed-by"}) is preserved intact, since
     * only the path used to reach the container is segmented, never the
     * keys found inside it. Every value is coerced to its string form
     * via {@link JsonNode#asText()} regardless of its underlying JSON
     * type. A tool needing a non-string value should read the field
     * directly via {@link #extractJsonNode} instead.</p>
     *
     * @param node the node to search
     * @param segments one or more literal field names leading to an
     *                 object-valued property, e.g. {@code "tags"}
     * @return the object's fields as a map, in document order
     * @throws ParseException if the path is missing, or does
     *         not resolve to an object
     */
    protected static Map<String, String> extractMap( JsonNode node, String... segments )
            throws ParseException
    {
        JsonNode target = extractJsonNode( node, segments );

        if (!target.isObject())
        {
            throw new ParseException( "Not an object: " + String.join( ".", segments ), 0 );
        }
        Map<String, String> values = new LinkedHashMap<>();
        target.fields().forEachRemaining( entry -> values.put( entry.getKey(), entry.getValue().asText() ) );
        return values;
    }

    protected static String toJsonResult( boolean isError, JsonNode... blocks )
    {
        try
        {
            ArrayNode blockArray = JSON.createArrayNode();

            for (JsonNode block : blocks)
            {
                blockArray.add( block );
            }
            return toJsonResult( JSON.writeValueAsString( blockArray ), isError, null );
        }
        catch (JsonProcessingException ex)
        {
            return "{ \"isError\": true, \"content\": [{ \"type\": \"text\","
                    + "\"text\": \" Failed to serialize tool result\" }]}";
        }
    }

    /**
     * Wraps a plain-text result in a minimal JSON object, for tools
     * whose natural output is text rather than structured data.
     *
     * <p>{@code execute()} must return a valid JSON string; a tool with
     * a text result and nothing else to report can use this to satisfy
     * that contract without hand-building the JSON itself.</p>
     *
     * @param text the content to wrap
     * @return {@code content} serialized as {@code {"content":"..."}}
     * @throws UncheckedIOException if serialization fails
     */
    protected static String toJsonResult( String text, boolean isError, JsonNode meta )
    {
        try
        {
            ObjectNode block = JSON.createObjectNode();
            block.put( "type", "text" );
            block.put( "text", text );
            ArrayNode blockArray = JSON.createArrayNode();
            blockArray.add( block );    // One value array
            ObjectNode result = JSON.createObjectNode();
            result.set( "content", blockArray );
            result.put( "isError", isError );
            if (null != meta)
                result.put( "_meta", meta );
            return JSON.writeValueAsString( result );
        }
        catch (JsonProcessingException ex)
        {
            return "{ \"isError\": true, \"content\": [{ \"type\": \"text\","
                    + "\"text\": \" Failed to serialize tool result\" }]}";
        }
    }

    public static String toErrorResult( String errorMsg )
    {
        return toJsonResult( errorMsg, true, null );
    }
}