package com.passkeysoft.digitalsalon.persistence;

import com.passkeysoft.digitalsalon.core.ContributionManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Database record class for Contribution persistence.
 *
 * <p>Maps to the {@code contributions} table in {@code contribution.db},
 * located in the Salon directory alongside blob files. Each instance
 * represents one atomic authored unit in the conversation history.</p>
 *
 * <p>This class follows the one-table-per-database-file convention.
 * {@code contribution.db} contains only the {@code contributions} table.</p>
 *
 * <p>{@code salon_id} is intentionally absent. The Salon identity is
 * implicit in the location of the database file within the Salon directory.
 * Storing it redundantly would create a maintenance burden if the Salon
 * directory were ever renamed or moved.</p>
 *
 * <p><strong>Contribution identity:</strong> A contribution is fully
 * self-describing through its field values. There is no explicit type
 * column — the presence or absence of fields determines what kind of
 * contribution this is:</p>
 * <ul>
 *   <li>{@code utterance} non-null — contains natural language text</li>
 *   <li>{@code local_file_path} non-null — references an uploaded file</li>
 *   <li>{@code tool_call_id} + {@code tool_parameters} non-null — tool call
 *       from an LLM</li>
 *   <li>{@code tool_call_id} + {@code tool_result} non-null — tool result
 *       from system or HITL</li>
 *   <li>{@code failure_reason} non-null — scar from a failed LLM invocation</li>
 *   <li>{@code model_id} + {@code provider} non-null — AI-generated</li>
 * </ul>
 *
 * <p><strong>Inline vs blob storage:</strong> utterance text at or below
 * {@link #INLINE_CONTENT_THRESHOLD_BYTES} is stored in the {@code utterance}
 * column. Text exceeding this threshold is written to a blob file in the
 * Salon directory, and {@code blob_file_name} records the filename.
 * Grounding metadata is always written to a blob file (never inline)
 * and its filename is stored in {@code grounding_blob_file_name}.</p>
 *
 * <p><strong>Immutability:</strong> Contributions are immutable once written.
 * {@link #update()} throws {@link UnsupportedOperationException}. The only
 * permitted post-insert mutation is {@link #supersede(int)}.</p>
 *
 * <p><strong>Database initialization:</strong> The contributions table is
 * created automatically on first use of each Salon directory via a static
 * {@link HashSet} of already-initialized directories.</p>
 *
 * <p><strong>Construction:</strong> Use the static factory methods.
 * After calling a factory method, the following fields may be set directly
 * before calling {@link #save()}:
 * {@code thoughtSignature}, {@code responseId},
 * {@code systemInstruction}, {@code customInstruction}.</p>
 */
public class ContributionRecord extends Record<ContributionRecord>
{
    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------
    
    /**
     * Utterance text at or below this size in bytes is stored inline in the
     * {@code utterance} column. Text exceeding this threshold is written to
     * a blob file.
     */
    public static final int INLINE_CONTENT_THRESHOLD_BYTES = 4096;
    
    /**
     * Reserved participant ID for system-generated contributions: tool
     * results originated by the system and scar records. Human HITL
     * participants use their own participant IDs even when fulfilling tool
     * requests.
     */
    public static final String SYSTEM_PARTICIPANT_ID = "system";
    
    
    // -------------------------------------------------------------------------
    // Lazy per-directory initialization tracking
    // -------------------------------------------------------------------------
    
    /**
     * Tracks which Salon directories have had their contributions table
     * verified to exist in this JVM session. Synchronized for concurrent
     * multi-Salon access.
     */
    private static final Set<Path> initializedDirectories =
            Collections.synchronizedSet( new HashSet<>() );
    
    
    // -------------------------------------------------------------------------
    // Instance fields
    // -------------------------------------------------------------------------
    
    /**
     * The participant who authored this contribution. {@link #SYSTEM_PARTICIPANT_ID}
     * for system-originated tool results and scars.
     */
    public String participantId;
    
    /**
     * Natural language text content of this contribution, stored inline.
     * Null if the utterance is in a blob file, or if there is no utterance.
     */
    private String utterance;
    
    /**
     * Filename of the utterance blob file, relative to the Salon directory.
     * Non-null only when utterance text exceeds {@link #INLINE_CONTENT_THRESHOLD_BYTES}.
     * Format: {@code {participantId}_{timestamp}.blob}
     */
    private String blobFileName;
    
    public String getBlobFileName() { return blobFileName; }
    
    /**
     * Full filesystem path to the uploaded file for this contribution.
     * Non-null only when this contribution includes a file upload.
     */
    public String localFilePath;
    
    /**
     * The original human-readable filename of the uploaded file. Unique
     * within a Salon — duplicate filenames are rejected at the MCP layer.
     */
    public String originalFilename;
    
    /**
     * Links a tool call contribution to its matching tool result, and vice
     * versa. Non-null for tool calls and tool results only.
     */
    public String toolCallId;
    
    public String toolCallName;
    
    /**
     * Tool invocation arguments as a JSON string. Convention:
     * {@code {"name":"ToolName","args":{...actual arguments...}}}.
     * Non-null for tool call contributions only.
     */
    public String toolParameters;
    
    /**
     * Tool invocation result as a JSON string. Non-null for tool result
     * contributions only.
     */
    // public String toolResult;
    
    /** Contribution timestamp, epoch millis. Set at construction time. */
    public long timestamp;
    
    /**
     * The record_id of the contribution that supersedes this one, or
     * {@code -1} if this is the current version. Set exactly once via
     * {@link #supersede(int)}.
     */
    public int supersededById = -1;
    
    // -- AI provenance fields — null for human contributions --
    
    /** Model identifier, e.g. {@code "gemini-2.5-flash"}. */
    public String modelId;
    
    /** Provider name: GEMINI, ANTHROPIC, or OPENAI. */
//    public String provider;
    
    /** Generation temperature parameter. */
    public Double temperature;
    
    /** Generation top_p parameter. */
    public Double topP;
    
    /** Number of input tokens consumed. */
    public Integer inputTokens;
    
    /** Number of output tokens produced. */
    public Integer outputTokens;
    
    /**
     * Number of tokens served from the provider's prompt cache. Zero or
     * null for providers that do not support prompt caching.
     */
    public Integer cachedTokens;
    
    /**
     * The system instruction that was in effect when this AI response was
     * produced. Stored as output provenance. Null for human contributions.
     *
     * <p>ContributionManager emits this as an InstructionPart(SYSTEM) when
     * compiling this contribution into an AIRequest exchange.</p>
     */
    public String systemInstruction;
    
    /**
     * A participant-supplied behavioral augmentation that was in effect
     * when this AI response was produced. Null if no custom instruction
     * was active, and null for all non-AI contributions.
     */
    public String customInstruction;
    
    /**
     * Opaque Gemini reasoning-state blob. Model-scoped — two different
     * Gemini models have independent thought signatures. Null for all
     * non-Gemini providers and for Gemini models that do not support
     * extended thinking.
     *
     * <p>Set directly on the record after factory method construction,
     * before calling {@link #save()}.</p>
     */
    public String thoughtSignature;
    
    /**
     * Provider response ID. For Gemini this is the {@code responseId}
     * field. For OpenAI Responses API this is the {@code previous_response_id}
     * chain pointer. Opaque to all layers except the AIClient subclass
     * that produced it.
     *
     * <p>Set directly on the record after factory method construction,
     * before calling {@link #save()}.</p>
     */
    public String responseId;
    
    /**
     * Failure reason code for scar contributions. Null for all other kinds.
     * Values: NETWORK_ERROR, SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     * TOOL_FAILURE, STALE_FILE_ID, PARSE_ERROR.
     */
    public String failureReason;
    
    /**
     * Filename of the grounding metadata blob file, relative to the Salon
     * directory. Non-null only when the provider returned grounding metadata
     * (e.g. Gemini search grounding). The blob contains the full raw JSON
     * grounding metadata from the provider response.
     *
     * <p>Format: {@code {participantId}_{timestamp}.grounding.json}</p>
     */
    private String groundingBlobFileName;
    
    public String getGroundingBlobFileName() { return groundingBlobFileName; }
    
    // -------------------------------------------------------------------------
    // Path to the Salon directory
    // -------------------------------------------------------------------------
    
    private final Path salonDirectory;
    
    
    // -------------------------------------------------------------------------
    // Private constructor — used by factory methods and mapRow()
    // -------------------------------------------------------------------------
    
    /**
     * Constructs a ContributionRecord backed by {@code contribution.db}
     * in the specified Salon directory. On the first construction for a
     * given {@code salonDirectory}, ensures the contributions table exists.
     * Subsequent constructions for the same directory skip the SQL check.
     *
     * <p>Private — all external callers must use the static factory methods.</p>
     *
     * @param salonDirectory absolute path to the Salon directory
     * @throws IllegalStateException if table initialization fails on first use
     */
    private ContributionRecord( Path salonDirectory )
    {
        this.salonDirectory = salonDirectory;
        this.timestamp      = Instant.now().toEpochMilli();
        
        if ( !initializedDirectories.contains( salonDirectory ) )
        {
            try
            {
                ensureTableExists();
                initializedDirectories.add( salonDirectory );
            }
            catch ( SQLException exception )
            {
                throw new IllegalStateException(
                        "Failed to initialize contributions table in: "
                                + salonDirectory, exception );
            }
        }
    }
    
    
    // -------------------------------------------------------------------------
    // Static factory methods — the public construction API
    // -------------------------------------------------------------------------
    
    /**
     * Creates a ContributionRecord for a human statement: a text utterance,
     * a file upload, or both simultaneously. At least one of
     * {@code utteranceText} and {@code filePath} must be non-null.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @param participantId  the human participant's ID
     * @param utteranceText  the natural language text, or null if none
     * @param modelId        the model that should respond to this contribution;
     *                       if null, no response will be necessary.
     * @param filePath       the path to the uploaded file, or null if none
     * @return a new ContributionRecord for a human statement
     * @throws IllegalArgumentException if both utteranceText and filePath
     *         are null
     */
    public static ContributionRecord forHumanStatement(
            Path   salonDirectory,
            String participantId,
            String utteranceText,
            String modelId,
            Path   filePath ) throws IOException
    {
        if ( utteranceText == null && filePath == null )
        {
            throw new IllegalArgumentException(
                    "forHumanStatement() requires at least one of "
                            + "utteranceText or filePath to be non-null." );
        }
        
        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.setUtterance( utteranceText );
        record.modelId = modelId;
        if ( filePath != null )
        {
            record.localFilePath    = filePath.toString();
            record.originalFilename = filePath.getFileName().toString();
        }
        
        return record;
    }
    
    /**
     * Creates a ContributionRecord for an AI-generated text response.
     *
     * <p>After calling this method and before calling {@link #save()}, the
     * following fields may be set directly as needed:
     * {@code thoughtSignature}, {@code responseId},
     * {@code systemInstruction}, {@code customInstruction}.</p>
     *
     * <p>If {@code groundingMetadata} is non-null, it is written to a
     * blob file.
     * A write failure logs a warning but does not fail the record
     * construction — grounding metadata is supplementary provenance.</p>
     *
     * @param salonDirectory  absolute path to the Salon directory
     * @param participantId   the AI participant's ID
     * @param utteranceText   the LLM's response text; must not be null
     * @param modelId         the model identifier; must not be null
     * @param responseId      an opaque value unique to each model
     * @param temperature     the temperature parameter used
     * @param topP            the top_p parameter used
     * @param inputTokens     number of input tokens consumed
     * @param outputTokens    number of output tokens produced
     * @param cachedTokens    number of tokens served from cache
     * @param groundingMetadata raw grounding metadata JSON from the provider,
     *                        or null if no grounding was performed
     * @return a new ContributionRecord for an AI response
     * @throws IllegalArgumentException if utteranceText, modelId, or
     *         provider is null
     */
    public static ContributionRecord forAiResponse(
            Path    salonDirectory,
            String  participantId,
            String  utteranceText,
            String  modelId,
            String  responseId,
            Double  temperature,
            Double  topP,
            Integer inputTokens,
            Integer outputTokens,
            Integer cachedTokens,
            String  groundingMetadata ) throws IOException
    {
        /*
        if ( utteranceText == null )
        {
            throw new IllegalArgumentException(
                    "forAiResponse() requires a non-null utteranceText." );
        }
        if ( modelId == null )
        {
            throw new IllegalArgumentException(
                    "forAiResponse() requires non-null modelId." );
        }
        */
        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.modelId       = modelId;
        record.responseId    = responseId;
        record.temperature   = temperature;
        record.topP          = topP;
        record.inputTokens   = inputTokens;
        record.outputTokens  = outputTokens;
        record.cachedTokens  = cachedTokens;
        record.setUtterance( utteranceText );
        
        // Write grounding metadata to a blob file if present.
        // A write failure is logged as a warning but does not prevent
        // the contribution from being saved — grounding metadata is
        // supplementary provenance, not critical to the record.
        if ( groundingMetadata != null )
        {
            String groundingBlobName = participantId + "_"
                    + record.timestamp + ".grounding.json";
            Path groundingPath = salonDirectory.resolve( groundingBlobName );
            Files.writeString( groundingPath, groundingMetadata,
                    StandardCharsets.UTF_8 );
            record.groundingBlobFileName = groundingBlobName;
        }
        return record;
    }
    
    /**
     * Creates a ContributionRecord for an LLM tool call.
     *
     * @param salonDirectory  absolute path to the Salon directory
     * @param participantId   the AI participant requesting the invocation
     * @param toolCallId      unique ID linking this call to its result;
     *                        may be null or blank
     * @param toolParameters  the tool arguments as a JSON string in the
     *                        convention {@code {"name":"...","args":{...}}};
     *                        must not be null
     * @param modelId         the model that issued the tool call
     * @param responseId      an opaque id unique to this provider.
     * @return a new ContributionRecord for a tool call
     * @throws IllegalArgumentException if any required parameter is null
     */
    public static ContributionRecord forToolCall(
            Path   salonDirectory,
            String participantId,
            String toolCallName,
            String toolCallId,
            String toolParameters,
            String modelId,
            String responseId
    )
    {
        /*
        if ( toolCallName == null || toolCallId.isBlank() )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires a non-null, non-blank toolCallName." );
        }
        if ( toolParameters == null )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires non-null toolParameters." );
        }
        if ( modelId == null )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires non-null modelId." );
        }
         */
        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId  = participantId;
        record.toolCallId     = toolCallId;
        record.toolCallName   = toolCallName;
        record.toolParameters = toolParameters;
        record.modelId        = modelId;
        record.responseId     = responseId;
        return record;
    }
    
    /**
     * Creates a ContributionRecord for a tool result. The result may be
     * authored by the system or by a human HITL participant. At least one
     * of {@code toolResultJson}, {@code utteranceText}, or {@code filePath}
     * must be non-null.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @param participantId  the participant returning the result;
     *                       {@link #SYSTEM_PARTICIPANT_ID} for automated
     *                       results, or a human participant ID for HITL
     * @param toolCallId     unique ID matching the originating tool call;
     *                       must not be null or blank
     * @param toolResultJson the tool result as a JSON string, or null
     * @param utteranceText  optional natural language context, or null
     * @param filePath       optional path to an uploaded file, or null
     * @return a new ContributionRecord for a tool result
     * @throws IllegalArgumentException if toolCallId is null or blank, or
     *         if all content parameters are null
     */
    public static ContributionRecord forToolResult(
            Path   salonDirectory,
            String participantId,
            String toolName,
            String toolCallId,
            String toolResultJson,
            String utteranceText,
            Path   filePath ) throws IOException
    {
        /*
        if ( toolCallId == null || toolCallId.isBlank() )
        {
            throw new IllegalArgumentException(
                    "forToolResult() requires a non-null, non-blank toolCallId." );
        }
        if ( toolResultJson == null && utteranceText == null && filePath == null )
        {
            throw new IllegalArgumentException(
                    "forToolResult() requires at least one of toolResultJson, "
                            + "utteranceText, or filePath to be non-null." );
        }
         */
        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId  = participantId;
        record.toolCallName   = toolName;
        record.toolCallId     = toolCallId;
        record.toolParameters = toolResultJson;
        record.setUtterance( utteranceText );
        
        if ( filePath != null )
        {
            record.localFilePath    = filePath.toString();
            record.originalFilename = filePath.getFileName().toString();
        }
        
        return record;
    }
    
    /**
     * Creates a ContributionRecord for a scar — a synthetic failure record
     * written when an LLM invocation fails. Scars are attributed to the AI
     * participant that failed, never to {@link #SYSTEM_PARTICIPANT_ID}.
     *
     * @param salonDirectory     absolute path to the Salon directory
     * @param participantId      the AI participant that failed; must not be
     *                           {@link #SYSTEM_PARTICIPANT_ID}
     * @param failureReason      the failure reason code: NETWORK_ERROR,
     *                           SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     *                           TOOL_FAILURE, STALE_FILE_ID, PARSE_ERROR
     * @param failureExplanation the provider's explanation, or null
     * @param modelId            the model that was invoked
     * @return a new ContributionRecord for a scar
     * @throws IllegalArgumentException if participantId is
     *         {@link #SYSTEM_PARTICIPANT_ID}, or if failureReason, modelId,
     *         or provider is null
     */
    public static ContributionRecord forScar(
            Path   salonDirectory,
            String participantId,
            String failureReason,
            String failureExplanation,
            String modelId )
            throws IOException
    {
        /*
        if ( SYSTEM_PARTICIPANT_ID.equals( participantId ) )
        {
            throw new IllegalArgumentException(
                    "forScar() must not use SYSTEM_PARTICIPANT_ID. "
                            + "Scars are attributed to the AI participant that failed." );
        }
        if ( failureReason == null || modelId == null )
        {
            throw new IllegalArgumentException(
                    "forScar() requires non-null failureReason and modelId." );
        }
        
         */
        
        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.failureReason = failureReason;
        record.modelId       = modelId;
        record.setUtterance( failureExplanation );
        return record;
    }
    
    
    // -------------------------------------------------------------------------
    // Field presence helpers
    // -------------------------------------------------------------------------
    
    /**
     * Returns true if this contribution contains a natural language utterance,
     * either stored inline or in a blob file.
     */
    public boolean hasUtterance()
    {
        return utterance != null || blobFileName != null;
    }
    
    /** Returns true if this contribution references an uploaded file. */
    public boolean hasFile()
    {
        return localFilePath != null;
    }
    
    /**
     * Returns true if this contribution is a tool call from an LLM.
     * A tool call can occur without parameters, but must come from an LLM
     */
    public boolean isToolCall()
    {
        return toolCallName != null && modelId != null && responseId != null;
    }
    
    /**
     * Returns true if this contribution is a tool result. A tool result
     * can come from any source except an LLM, but must have a return value
     */
    public boolean isToolResult()
    {
        return toolCallName != null && null == modelId && null != toolParameters;
    }
    
    /** Returns true if this contribution is a scar. */
    public boolean isScar()
    {
        return failureReason != null;
    }
    
    /**
     * Returns true if this contribution was produced by an LLM.
     *
     * We know this because only LLMs have a responseId
     */
    public boolean isAiGenerated()
    {
        return modelId != null && responseId != null;
    }
    
    /**
     * Returns true if this contribution has grounding metadata stored in
     * a blob file.
     */
    public boolean hasGrounding()
    {
        return groundingBlobFileName != null;
    }
    
    /**
     * Returns a formatted description of this scar for inclusion as a
     * TextPart in an AIRequest.
     *
     * <p>Format: {@code [FAILURE_REASON] explanation} or
     * {@code [FAILURE_REASON]} if no explanation was recorded.</p>
     *
     * @return formatted scar description string
     * @throws IllegalStateException if called on a non-scar contribution
     */
    public String getScarDescription()
    {
        if ( failureReason == null )
        {
            throw new IllegalStateException(
                    "getScarDescription() called on a non-scar contribution." );
        }
        if ( utterance != null )
            return "[" + failureReason + "] " + utterance;
        return "[" + failureReason + "]";
    }
    
    
    // -------------------------------------------------------------------------
    // Blob file I/O
    // -------------------------------------------------------------------------
    
    /**
     * Returns the full utterance text regardless of whether it is stored
     * inline or in a blob file.
     *
     * @return the utterance text, or null if this contribution has no
     *         utterance component
     * @throws IOException if a blob file cannot be read
     */
    public String getUtterance() throws IOException
    {
        if ( utterance != null )
            return utterance;
        if ( blobFileName != null )
            return Files.readString(
                    salonDirectory.resolve( blobFileName ),
                    StandardCharsets.UTF_8 );
        return null;
    }
    
    /**
     * Reads and returns the raw grounding metadata JSON from the blob file.
     *
     * @return the grounding metadata JSON string
     * @throws IOException           if the file cannot be read
     * @throws IllegalStateException if this contribution has no grounding
     *         blob file
     */
    public String getGroundingMetadata() throws IOException
    {
        if ( groundingBlobFileName == null )
        {
            return "";
        }
        return Files.readString(
                salonDirectory.resolve( groundingBlobFileName ),
                StandardCharsets.UTF_8 );
    }
    
    
    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------
    
    /**
     * Sets the utterance field, applying inline-vs-blob threshold logic.
     * If utteranceText is null, both {@code utterance} and {@code blobFileName}
     * remain null. If the text fits within {@link #INLINE_CONTENT_THRESHOLD_BYTES},
     * it is stored inline. Otherwise {@code blobFileName} is set and the
     * blob file must be written before calling {@link #save()}.
     *
     * @param utteranceText the utterance text, or null for no utterance
     */
    private void setUtterance( String utteranceText )
            throws IOException
    {
        if ( utteranceText == null )
            return;
        
        if ( utteranceText.getBytes( StandardCharsets.UTF_8 ).length
                <= INLINE_CONTENT_THRESHOLD_BYTES )
        {
            this.utterance    = utteranceText;
            this.blobFileName = null;
        }
        else
        {
            this.utterance    = null;
            this.blobFileName = participantId + "_" + timestamp + ".blob";
            Files.writeString(
                    salonDirectory.resolve( blobFileName ),
                    utteranceText,
                    StandardCharsets.UTF_8 );
        }
    }
    
    // -------------------------------------------------------------------------
    // Record<T> abstract method implementations
    // -------------------------------------------------------------------------
    
    @Override
    protected Path getDatabasePath()
    {
        return salonDirectory.resolve( "contribution.db" );
    }
    
    @Override
    protected String getTableName()
    {
        return "contributions";
    }
    
    @Override
    protected String getCreateTableSql()
    {
        return """
                CREATE TABLE IF NOT EXISTS contributions (
                    record_id                INTEGER PRIMARY KEY AUTOINCREMENT,
                    participant_id           TEXT    NOT NULL,
                    utterance                TEXT,
                    blob_file_name           TEXT,
                    local_file_path          TEXT,
                    original_filename        TEXT,
                    tool_name                TEXT,
                    tool_call_id             TEXT,
                    tool_parameters          TEXT,
                    timestamp                INTEGER NOT NULL,
                    superseded_by_id         INTEGER NOT NULL DEFAULT -1,
                    model_id                 TEXT,
                    temperature              REAL,
                    top_p                    REAL,
                    input_tokens             INTEGER,
                    output_tokens            INTEGER,
                    cached_tokens            INTEGER,
                    system_instruction       TEXT,
                    custom_instruction       TEXT,
                    thought_signature        TEXT,
                    response_id              TEXT,
                    failure_reason           TEXT,
                    grounding_blob_file_name TEXT
                )
                """;
    }
    
    @Override
    protected String getInsertSql()
    {
        return """
                INSERT INTO contributions
                    (participant_id, utterance, blob_file_name,
                     local_file_path, original_filename,
                     tool_name, tool_call_id, tool_parameters,
                     timestamp, superseded_by_id,
                     model_id, temperature, top_p,
                     input_tokens, output_tokens, cached_tokens,
                     system_instruction, custom_instruction,
                     thought_signature, response_id,
                     failure_reason, grounding_blob_file_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                        ?, ?, ?, ?, ?, ?)
                """;
    }
    
    @Override
    protected void hydrateInsertStatement( PreparedStatement statement )
            throws SQLException
    {
        statement.setString( 1,  participantId );
        statement.setString( 2,  utterance );
        statement.setString( 3,  blobFileName );
        statement.setString( 4,  localFilePath );
        statement.setString( 5,  originalFilename );
        statement.setString( 6,  toolCallName );
        statement.setString( 7,  toolCallId );
        statement.setString( 8,  toolParameters );
//        statement.setString( 8,  toolResult );
        statement.setLong(   9,  timestamp );
        statement.setInt(    10, supersededById );
        statement.setString( 11, modelId );
//        statement.setString( 12, provider );
        
        if ( temperature != null )
            statement.setDouble( 12, temperature );
        else
            statement.setNull( 12, java.sql.Types.REAL );
        
        if ( topP != null )
            statement.setDouble( 13, topP );
        else
            statement.setNull( 13, java.sql.Types.REAL );
        
        if ( inputTokens != null )
            statement.setInt( 14, inputTokens );
        else
            statement.setNull( 14, java.sql.Types.INTEGER );
        
        if ( outputTokens != null )
            statement.setInt( 15, outputTokens );
        else
            statement.setNull( 15, java.sql.Types.INTEGER );
        
        if ( cachedTokens != null )
            statement.setInt( 16, cachedTokens );
        else
            statement.setNull( 16, java.sql.Types.INTEGER );
        
        statement.setString( 17, systemInstruction );
        statement.setString( 18, customInstruction );
        statement.setString( 19, thoughtSignature );
        statement.setString( 20, responseId );
        statement.setString( 21, failureReason );
        statement.setString( 22, groundingBlobFileName );
    }
    
    
    // -------------------------------------------------------------------------
    // Immutability enforcement
    // -------------------------------------------------------------------------
    
    @Override
    protected void update()
    {
        throw new UnsupportedOperationException(
                "Contributions are immutable. "
                        + "Create a new Contribution and call supersede() "
                        + "on the original to replace it." );
    }
    
    @Override
    protected String getUpdateSql()
    {
        throw new UnsupportedOperationException(
                "Contributions are immutable. getUpdateSql() must not be called." );
    }
    
    @Override
    protected void hydrateUpdateStatement( PreparedStatement statement )
    {
        throw new UnsupportedOperationException(
                "Contributions are immutable. hydrateUpdateStatement() "
                        + "must not be called." );
    }
    
    
    // -------------------------------------------------------------------------
    // The only permitted post-insert mutation
    // -------------------------------------------------------------------------
    
    /**
     * Marks this contribution as superseded by a newer version. May only
     * be called once per contribution.
     *
     * @param replacementRecordId the {@code record_id} of the replacement
     * @return the number of rows updated (1 if successful)
     * @throws SQLException          if the update fails
     * @throws IllegalStateException if already superseded
     */
    public int supersede( int replacementRecordId ) throws SQLException
    {
        if ( supersededById != -1 )
        {
            throw new IllegalStateException(
                    "Contribution " + recordId + " is already superseded by "
                            + supersededById + ". Cannot supersede twice." );
        }
        supersededById = replacementRecordId;
        String sql = "UPDATE contributions SET superseded_by_id = ?"
                + " WHERE record_id = ?";
        return executeUpdate( sql, replacementRecordId, recordId );
    }
    
    
    // -------------------------------------------------------------------------
    // mapRow
    // -------------------------------------------------------------------------
    
    @Override
    protected ContributionRecord mapRow( ResultSet resultSet ) throws SQLException
    {
        ContributionRecord record = new ContributionRecord( salonDirectory );
        
        record.recordId             = resultSet.getInt(    "record_id" );
        record.participantId        = resultSet.getString( "participant_id" );
        record.utterance            = resultSet.getString( "utterance" );
        record.blobFileName         = resultSet.getString( "blob_file_name" );
        record.localFilePath        = resultSet.getString( "local_file_path" );
        record.originalFilename     = resultSet.getString( "original_filename" );
        record.toolCallName         = resultSet.getString( "tool_name" );
        record.toolCallId           = resultSet.getString( "tool_call_id" );
        record.toolParameters       = resultSet.getString( "tool_parameters" );
        record.timestamp            = resultSet.getLong(   "timestamp" );
        record.supersededById       = resultSet.getInt(    "superseded_by_id" );
        record.modelId              = resultSet.getString( "model_id" );
        
        double tempVal = resultSet.getDouble( "temperature" );
        record.temperature          = resultSet.wasNull() ? null : tempVal;
        
        double topPVal = resultSet.getDouble( "top_p" );
        record.topP                 = resultSet.wasNull() ? null : topPVal;
        
        int inputVal = resultSet.getInt( "input_tokens" );
        record.inputTokens          = resultSet.wasNull() ? null : inputVal;
        
        int outputVal = resultSet.getInt( "output_tokens" );
        record.outputTokens         = resultSet.wasNull() ? null : outputVal;
        
        int cachedVal = resultSet.getInt( "cached_tokens" );
        record.cachedTokens         = resultSet.wasNull() ? null : cachedVal;
        
        record.systemInstruction    = resultSet.getString( "system_instruction" );
        record.customInstruction    = resultSet.getString( "custom_instruction" );
        record.thoughtSignature     = resultSet.getString( "thought_signature" );
        record.responseId           = resultSet.getString( "response_id" );
        record.failureReason        = resultSet.getString( "failure_reason" );
        record.groundingBlobFileName = resultSet.getString( "grounding_blob_file_name" );
        
        return record;
    }
    
    
    // -------------------------------------------------------------------------
    // Static query methods
    // -------------------------------------------------------------------------
    
    /**
     * Returns all contributions in this Salon in record_id order, including
     * superseded contributions.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @return a List of all contributions; empty if none
     * @throws SQLException if the query fails
     */
    public static List<ContributionRecord> findAll( Path salonDirectory )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions ORDER BY record_id";
        return new ContributionRecord( salonDirectory ).findWhere( sql );
    }
    
    /**
     * Returns all current (non-superseded) contributions in conversation
     * order. Primary query used by {@link ContributionManager} when
     * building an AIRequest.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @return a List of current contributions oldest-first; empty if none
     * @throws SQLException if the query fails
     */
    public static List<ContributionRecord> findAllCurrent( Path salonDirectory )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE superseded_by_id = -1"
                + " ORDER BY record_id";
        return new ContributionRecord( salonDirectory ).findWhere( sql );
    }
    
    /**
     * Returns the most recent {@code windowSize} current contributions
     * in chronological order.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @param windowSize     the maximum number of contributions to return
     * @return a List of the most recent current contributions, oldest-first
     * @throws SQLException if the query fails
     */
    public static List<ContributionRecord> findMostRecentCurrent(
            Path salonDirectory,
            int  windowSize )
            throws SQLException
    {
        String sql = "SELECT * FROM ("
                + " SELECT * FROM contributions"
                + " WHERE superseded_by_id = -1"
                + " ORDER BY record_id DESC"
                + " LIMIT ?"
                + ") ORDER BY record_id";
        return new ContributionRecord( salonDirectory ).findWhere( sql, windowSize );
    }
    
    /**
     * Returns both contributions linked by the given tool call ID.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @param toolCallId     the tool call ID to look up
     * @return a List containing the matched pair; may be empty or contain
     *         only one entry if the pair is incomplete
     * @throws SQLException if the query fails
     */
    public static List<ContributionRecord> findByToolCallId(
            Path   salonDirectory,
            String toolCallId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE tool_call_id = ?"
                + " ORDER BY record_id";
        return new ContributionRecord( salonDirectory ).findWhere( sql, toolCallId );
    }
    
    /**
     * Returns all contributions by the specified participant, including
     * superseded versions, in chronological order.
     *
     * @param salonDirectory absolute path to the Salon directory
     * @param participantId  the participant whose contributions to retrieve
     * @return a List of all contributions by that participant
     * @throws SQLException if the query fails
     */
    public static List<ContributionRecord> findByParticipant(
            Path   salonDirectory,
            String participantId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE participant_id = ?"
                + " ORDER BY record_id";
        return new ContributionRecord( salonDirectory )
                .findWhere( sql, participantId );
    }
}
