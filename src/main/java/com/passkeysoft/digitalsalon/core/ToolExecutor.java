package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.dto.AIResponse;
import com.passkeysoft.digitalsalon.dto.ToolResultPart;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Executes tool calls requested by an LLM and returns a provider-neutral
 * {@link ToolResultPart} for persistence and round-tripping.
 *
 * <p>The MCP holds one {@code ToolExecutor} per active Salon. The executor
 * is constructed with the Salon's working directory, which serves as the
 * root for all file operations ({@code save_file}, {@code read_file},
 * {@code get_file_metadata}). No file operation may escape this directory;
 * path traversal attempts are rejected and returned as error results.</p>
 *
 * <p>Supported tool types:</p>
 * <ul>
 *   <li><strong>Built-in file tools:</strong> {@code save_file},
 *       {@code read_file}, {@code get_file_metadata} — fully implemented.</li>
 *   <li><strong>CLOUD tools:</strong> tools executed server-side by the
 *       provider — not dispatched by the client; returned as an error.</li>
 *   <li><strong>SCRIPT tools:</strong> local executable scripts — reserved;
 *       not implemented in this release.</li>
 * </ul>
 *
 * <p>The executor never throws. All failures are returned as
 * {@link ToolResultPart} instances with {@code isError = true}.</p>
 *
 * <p>Attribution for all tool results uses the system participant ID
 * ({@code "mcp"}) for automated execution. HITL tool results are
 * constructed separately by the MCP when a human participant supplies
 * the result.</p>
 */
public class ToolExecutor
{
    // -------------------------------------------------------------------------
    // Built-in tool name constants
    // -------------------------------------------------------------------------

    public static final String SAVE_FILE_TOOL    = "save_file";
    public static final String READ_FILE_TOOL    = "read_file";
    public static final String GET_METADATA_TOOL = "get_file_metadata";

    // -------------------------------------------------------------------------
    // System participant ID — consistent with ContributionRecord
    // -------------------------------------------------------------------------

    /** Participant ID used when the system executes a tool automatically. */
    private static final int SYSTEM_PARTICIPANT_ID = 0;

    // -------------------------------------------------------------------------
    // Error result template
    // -------------------------------------------------------------------------

    /**
     * Error result JSON returned when the LLM requests an unsupported or
     * disabled tool. The HALT directives are addressed to the LLM to prevent
     * retry loops.
     */
    private static final String ERROR_RESULT_JSON =
            "{\"error\": \"ERR_TOOL_UNAVAILABLE\","
            + " \"tool\": \"%s\","
            + " \"reason\": \"The tool is unsupported or disabled.\","
            + " \"directive\": \"HALT_OPERATIONS; DO_NOT_RETRY\"}";

    // -------------------------------------------------------------------------
    // Instance state
    // -------------------------------------------------------------------------

    /**
     * The Salon working directory. All file operations are strictly
     * confined to this directory. Path traversal attempts are detected
     * by comparing canonical paths at execution time.
     */
    private final Path workingDirectory;

    /** Shared Jackson ObjectMapper instance for argument parsing. */
    private final ObjectMapper objectMapper = new ObjectMapper();

    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a ToolExecutor for the given Salon working directory.
     *
     * @param salonDirectory the Salon's working directory; all file
     *                       operations are confined to this path
     */
    public ToolExecutor( Path salonDirectory )
    {
        this.workingDirectory = salonDirectory;
    }

    // -------------------------------------------------------------------------
    // Public dispatch — execute()
    // -------------------------------------------------------------------------

    /**
     * Dispatches the tool call carried in the given {@link AIResponse} to
     * the appropriate handler and returns a {@link ToolResultPart} carrying
     * the result.
     *
     * <p>The caller must verify {@link AIResponse#isToolCall()} before
     * invoking this method. Behaviour is undefined if {@code toolName}
     * is null.</p>
     *
     * <p>Dispatch order:</p>
     * <ol>
     *   <li>Built-in file tools ({@code save_file}, {@code read_file},
     *       {@code get_file_metadata}).</li>
     *   <li>All other tool names — returned as an unsupported-tool error.</li>
     * </ol>
     *
     * <p>Never throws. All failures are returned as error
     * {@link ToolResultPart} instances.</p>
     *
     * @param response the AIResponse carrying the tool call to execute
     * @return a ToolResultPart carrying the result or error
     */
    public ToolResultPart execute( AIResponse response )
    {
        try
        {
            Map<String, String> args = parseArgs( response.argumentsJson );

            return switch ( response.toolName )
            {
                case SAVE_FILE_TOOL    -> executeSaveFile( response, args );
                case READ_FILE_TOOL    -> executeReadFile( response, args );
                case GET_METADATA_TOOL -> executeGetMetadata( response, args );
                default                -> errorResult( response,
                        String.format( ERROR_RESULT_JSON, response.toolName ) );
            };
        }
        catch ( Exception ex )
        {
            return errorResult( response,
                    jsonError( response.toolName, ex.getMessage() ) );
        }
    }

    // -------------------------------------------------------------------------
    // Built-in: save_file
    // -------------------------------------------------------------------------

    /**
     * Saves content to a file in the Salon working directory.
     *
     * <p>Safety checks:</p>
     * <ul>
     *   <li>Path traversal prevention: the resolved target path must
     *       start with the canonical working directory path.</li>
     *   <li>Conflict resolution: if the target file already exists, the
     *       existing file is renamed (e.g. {@code Main.java} →
     *       {@code Main.java.1.old}) before writing the new content.</li>
     * </ul>
     *
     * <p>Required arguments: {@code filename}, {@code content}.</p>
     *
     * @param response the AIResponse carrying the tool call
     * @param args     parsed argument map
     * @return a ToolResultPart indicating success or failure
     */
    private ToolResultPart executeSaveFile( AIResponse response,
                                             Map<String, String> args )
    {
        String filename = args.get( "filename" );
        String content  = args.get( "content" );

        if ( null == filename || null == content )
            return errorResult( response,
                    jsonError( response.toolName,
                            "Missing 'filename' or 'content' argument." ) );

        try
        {
            Path targetPath = workingDirectory.resolve( filename );

            // Path traversal prevention
            if ( !targetPath.toFile().getCanonicalPath()
                    .startsWith( workingDirectory.toFile().getCanonicalPath() ) )
                return errorResult( response,
                        jsonError( response.toolName,
                                "Invalid filename: path traversal detected." ) );

            // Create parent directories if needed
            File parent = targetPath.toFile().getParentFile();
            if ( null != parent && !parent.exists() )
                parent.mkdirs();

            // Conflict resolution: rename existing file before writing
            else if ( targetPath.toFile().exists() )
            {
                int counter = 1;
                File backup = targetPath.toFile();
                while ( true )
                {
                    String name      = backup.getName();
                    int    suffixIdx = name.lastIndexOf( ".old" );
                    if ( suffixIdx > 2 )
                        name = name.substring( 0, suffixIdx - 2 );
                    backup = new File( targetPath.toFile().getParent(),
                            name + "." + counter + ".old" );
                    if ( !backup.exists() )
                        break;
                    counter++;
                }
                Files.move( targetPath, backup.toPath() );
            }

            Files.writeString( targetPath, content );

            return successResult( response,
                    "{\"result\": \"Success: file '" + filename + "' saved.\"}" );
        }
        catch ( IOException ex )
        {
            return errorResult( response,
                    jsonError( response.toolName,
                            "Error saving file: " + ex.getMessage() ) );
        }
    }

    // -------------------------------------------------------------------------
    // Built-in: read_file
    // -------------------------------------------------------------------------

    /**
     * Reads a file from the Salon working directory and returns its content.
     *
     * <p>Security checks: path traversal prevention, existence and
     * file-type validation.</p>
     *
     * <p>Required argument: {@code filename}.</p>
     *
     * @param response the AIResponse carrying the tool call
     * @param args     parsed argument map
     * @return a ToolResultPart containing the file content or an error
     */
    private ToolResultPart executeReadFile( AIResponse response,
                                             Map<String, String> args )
    {
        String filename = args.get( "filename" );

        if ( null == filename || filename.isBlank() )
            return errorResult( response,
                    jsonError( response.toolName, "Missing 'filename' argument." ) );

        try
        {
            Path targetPath = workingDirectory.resolve( filename );

            // Path traversal prevention
            if ( !targetPath.toFile().getCanonicalPath()
                    .startsWith( workingDirectory.toFile().getCanonicalPath() ) )
                return errorResult( response,
                        jsonError( response.toolName,
                                "Access denied: path traversal detected." ) );

            if ( !targetPath.toFile().exists() )
                return errorResult( response,
                        jsonError( response.toolName,
                                "File not found: " + filename ) );

            if ( !targetPath.toFile().isFile() )
                return errorResult( response,
                        jsonError( response.toolName,
                                "Target is not a file: " + filename ) );

            String content = Files.readString( targetPath );
            String result  = "{\"filename\": \""
                    + escapeJson( filename ) + "\", \"content\": \""
                    + escapeJson( content )  + "\"}";
            return successResult( response, result );
        }
        catch ( IOException ex )
        {
            return errorResult( response,
                    jsonError( response.toolName,
                            "Error reading file: " + ex.getMessage() ) );
        }
    }

    // -------------------------------------------------------------------------
    // Built-in: get_file_metadata
    // -------------------------------------------------------------------------

    /**
     * Returns metadata (name, size, last-modified timestamp) for a file
     * in the Salon working directory.
     *
     * <p>Required argument: {@code filename}.</p>
     *
     * @param response the AIResponse carrying the tool call
     * @param args     parsed argument map
     * @return a ToolResultPart containing the metadata JSON or an error
     */
    private ToolResultPart executeGetMetadata( AIResponse response,
                                                Map<String, String> args )
    {
        String filename = args.get( "filename" );

        if ( null == filename || filename.isBlank() )
            return errorResult( response,
                    jsonError( response.toolName, "Missing 'filename' argument." ) );

        try
        {
            Path targetPath = workingDirectory.resolve( filename );

            // Path traversal prevention
            if ( !targetPath.toFile().getCanonicalPath()
                    .startsWith( workingDirectory.toFile().getCanonicalPath() ) )
                return errorResult( response,
                        jsonError( response.toolName,
                                "Access denied: path traversal detected." ) );

            if ( !targetPath.toFile().exists() )
                return errorResult( response,
                        jsonError( response.toolName,
                                "File not found: " + filename ) );

            File   file     = targetPath.toFile();
            long   size     = file.length();
            long   modified = file.lastModified();

            String result = String.format(
                    "{\"filename\": \"%s\", \"size\": %d, \"modified\": %d}",
                    escapeJson( file.getName() ), size, modified );
            return successResult( response, result );
        }
        catch ( IOException ex )
        {
            return errorResult( response,
                    jsonError( response.toolName,
                            "Error retrieving metadata: " + ex.getMessage() ) );
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Constructs a successful {@link ToolResultPart} for the given response.
     * The {@code recordId} is set to {@code -1} — assigned after persistence
     * by {@link com.passkeysoft.digitalsalon.persistence.ContributionManager#add}.
     *
     * @param response   the AIResponse carrying the originating tool call
     * @param resultJson the JSON result string
     * @return a non-error ToolResultPart
     */
    private ToolResultPart successResult( AIResponse response, String resultJson )
    {
        return new ToolResultPart(
                SYSTEM_PARTICIPANT_ID, "mcp",
                Instant.now(),
                -1,
                response.toolName,
                response.toolCallId,
                resultJson,
                false );
    }

    /**
     * Constructs an error {@link ToolResultPart} for the given response.
     * The {@code recordId} is set to {@code -1} — assigned after persistence.
     *
     * @param response   the AIResponse carrying the originating tool call
     * @param resultJson the JSON error string
     * @return an error ToolResultPart
     */
    private ToolResultPart errorResult( AIResponse response, String resultJson )
    {
        return new ToolResultPart(
                SYSTEM_PARTICIPANT_ID,
                "mcp",
                Instant.now(),
                -1,
                response.toolName,
                response.toolCallId,
                resultJson,
                true );
    }

    /**
     * Constructs a JSON error string for the given tool and message.
     *
     * @param toolName the tool that failed
     * @param message  the error description
     * @return a JSON error string
     */
    private String jsonError( String toolName, String message )
    {
        return String.format(
                "{\"error\": \"%s\", \"tool\": \"%s\"}",
                escapeJson( message ),
                escapeJson( toolName ) );
    }

    /**
     * Parses the tool call arguments JSON string into a flat string map
     * using Jackson. Sufficient for the built-in file tools, which accept
     * only string-valued top-level arguments.
     *
     * @param argumentsJson the JSON string from the LLM tool call
     * @return a map of argument name to string value; empty if null or blank
     * @throws IOException if the JSON cannot be parsed
     */
    private Map<String, String> parseArgs( String argumentsJson )
            throws IOException
    {
        if ( null == argumentsJson || argumentsJson.isBlank() )
            return new HashMap<>();

        return objectMapper.readValue( argumentsJson,
                new TypeReference<Map<String, String>>() {} );
    }

    /**
     * Escapes a string for safe embedding in a JSON value.
     * Handles backslash and double-quote characters.
     *
     * @param value the string to escape; null returns empty string
     * @return the escaped string
     */
    private String escapeJson( String value )
    {
        if ( null == value )
            return "";
        return value.replace( "\\", "\\\\" ).replace( "\"", "\\\"" );
    }
}
