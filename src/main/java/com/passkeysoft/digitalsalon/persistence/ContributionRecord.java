package com.passkeysoft.digitalsalon.persistence;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * Database record class for Contribution persistence.
 *
 * <p>Maps to the {@code contributions} table in {@code contribution.db},
 * located in the Salon's subdirectory alongside blob files. Each instance
 * represents one atomic authored unit in the conversation history.</p>
 *
 * <p>This class follows the one-table-per-database-file convention.
 * {@code contribution.db} contains only the {@code contributions} table.</p>
 *
 * <p>{@code salon_id} is intentionally absent from the schema. The Salon
 * identity is implicit in the location of the database file within the
 * Salon directory. Storing it redundantly would create a maintenance burden
 * if the Salon directory were ever renamed or moved.</p>
 *
 * <p><strong>Contribution identity:</strong> A contribution is fully
 * self-describing through its field values. There is no explicit type
 * column — the presence or absence of fields determines what kind of
 * contribution this is:</p>
 * <ul>
 *   <li>{@code utterance} or {@code blobFileName} non-null — contains
 *       natural language text</li>
 *   <li>{@code localFilePath} non-null — references an uploaded file</li>
 *   <li>{@code toolCallName} + {@code modelId} + {@code responseId}
 *       non-null — tool call from an LLM</li>
 *   <li>{@code toolCallName} non-null, {@code modelId} null,
 *       {@code toolParameters} non-null — tool result</li>
 *   <li>{@code failureReason} non-null — scar from a failed LLM
 *       invocation</li>
 *   <li>{@code modelId} + {@code responseId} non-null — AI-generated
 *       text response</li>
 * </ul>
 *
 * <p><strong>Inline vs blob storage:</strong> utterance text at or below
 * {@link #INLINE_CONTENT_THRESHOLD_BYTES} is stored in the {@code utterance}
 * column. Text exceeding this threshold is written to a blob file in the
 * Salon directory, and {@code blobFileName} records the filename. Grounding
 * metadata is always written to a blob file and its filename is stored in
 * {@code groundingBlobFileName}.</p>
 *
 * <p><strong>Immutability:</strong> Contributions are immutable once written.
 * {@link #update()} throws {@link UnsupportedOperationException}. The only
 * permitted post-insert mutation is {@link #supersede(int)}.</p>
 *
 * <p><strong>Construction:</strong> Package-private. All callers must use
 * the factory methods on {@link ContributionManager}.
 * After the factory method returns and before {@link #save()} is called,
 * the following fields may be set directly as needed:
 * {@code thoughtSignature}, {@code responseId},
 * {@code systemInstruction}, {@code customInstruction}.</p>
 *
 * <p><strong>Database initialization:</strong> The contributions table is
 * created automatically on first construction for a given Salon path,
 * tracked via a static initialized-directory set.</p>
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
    public static final String SYSTEM_PARTICIPANT_ID = "mcp";


    // -------------------------------------------------------------------------
    // Instance fields
    // -------------------------------------------------------------------------

    /**
     * The participant who authored this contribution.
     * {@link #SYSTEM_PARTICIPANT_ID} for system-originated tool results
     * and scars.
     */
    public String participantId;

    /**
     * Natural language text content of this contribution, stored inline.
     * Null if the utterance is in a blob file, or if there is no utterance.
     */
    private String utterance;

    /**
     * Filename of the utterance blob file, relative to the Salon directory.
     * Non-null only when utterance text exceeds
     * {@link #INLINE_CONTENT_THRESHOLD_BYTES}.
     * Format: {@code {participantId}_{timestamp}.blob}
     *
     * <p>Getter is provided because this field is private and must be
     * readable by ContributionManager for Acknowledgement construction
     * without exposing the blob path to general callers.</p>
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
     * Links a tool call contribution to its matching tool result, and
     * vice versa. Non-null for tool calls and tool results only.
     */
    public String toolCallId;

    /** The name of the tool being called or whose result is being returned. */
    public String toolCallName;

    /**
     * Tool invocation arguments as a JSON string for tool calls.
     * Tool result JSON string for tool results.
     * Convention for calls: {@code {"name":"ToolName","args":{...}}}.
     */
    public String toolParameters;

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
     * before calling {@link #save()}. Required for all LLM contributions;
     * null for human contributions.</p>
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
     *
     * <p>Getter is provided because this field is private and must be
     * readable by ContributionManager without exposing it to general
     * callers.</p>
     */
    private String groundingBlobFileName;

    public String getGroundingBlobFileName() { return groundingBlobFileName; }


    // -------------------------------------------------------------------------
    // Path to this record's Salon directory
    // -------------------------------------------------------------------------

    /**
     * Absolute path to the specific Salon directory for this record
     * (i.e. salonsRootDirectory/salonId). Set by the package-private
     * constructor. Used by getDatabasePath(), blob I/O, and mapRow().
     */
    final Path salonPath;


    // -------------------------------------------------------------------------
    // Package-private constructor — called only by ContributionManager
    // -------------------------------------------------------------------------

    /**
     * Constructs a ContributionRecord backed by {@code contribution.db}
     * in the specified Salon directory. On the first construction for a
     * given {@code salonPath}, ensures the contributions table exists.
     * Subsequent constructions for the same path skip the SQL check.
     *
     * <p>Package-private — all external callers must use the factory
     * methods on {@link ContributionManager}.</p>
     *
     * @param salonPath absolute path to the specific Salon directory
     *                  (salonsRootDirectory/salonId)
     * @throws IllegalStateException if table initialization fails on
     *                               first use
     */
    ContributionRecord( Path salonPath )
    {
        this.salonPath = salonPath;
        this.timestamp = Instant.now().toEpochMilli();

        if ( !ContributionManager.isInitialized( salonPath ) )
        {
            try
            {
                ensureTableExists();
                ContributionManager.markInitialized( salonPath );
            }
            catch ( SQLException exception )
            {
                throw new IllegalStateException(
                        "Failed to initialize contributions table in: "
                        + salonPath, exception );
            }
        }
    }


    // -------------------------------------------------------------------------
    // Field presence helpers
    // -------------------------------------------------------------------------

    /**
     * Returns true if this contribution contains a natural language
     * utterance, either stored inline or in a blob file.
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
     * A tool call must have a name, must come from an LLM (modelId
     * non-null), and must carry a responseId.
     */
    public boolean isToolCall()
    {
        return toolCallName != null && modelId != null && responseId != null;
    }

    /**
     * Returns true if this contribution is a tool result. A tool result
     * can come from any source except an LLM — modelId is null — but
     * must carry a tool name and a return value.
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
     * Presence of both modelId and responseId is the distinguishing
     * signal — only LLMs produce a responseId.
     */
    public boolean isAiGenerated()
    {
        return modelId != null && responseId != null;
    }

    /**
     * Returns true if this contribution has grounding metadata stored
     * in a blob file.
     */
    public boolean hasGrounding()
    {
        return groundingBlobFileName != null;
    }

    /**
     * Returns a formatted description of this scar for inclusion as a
     * Part in an AIRequest.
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
                    salonPath.resolve( blobFileName ),
                    StandardCharsets.UTF_8 );
        return null;
    }

    /**
     * Reads and returns the raw grounding metadata JSON from the blob
     * file.
     *
     * @return the grounding metadata JSON string, or empty string if
     *         this contribution has no grounding blob
     * @throws IOException if the file cannot be read
     */
    public String getGroundingMetadata() throws IOException
    {
        if ( groundingBlobFileName == null )
            return "";
        return Files.readString(
                salonPath.resolve( groundingBlobFileName ),
                StandardCharsets.UTF_8 );
    }


    // -------------------------------------------------------------------------
    // Package-private helpers — called by ContributionManager factory methods
    // -------------------------------------------------------------------------

    /**
     * Sets the utterance field, applying inline-vs-blob threshold logic.
     * If {@code utteranceText} is null, both {@code utterance} and
     * {@code blobFileName} remain null. Text within the threshold is stored
     * inline; text exceeding it is written to a blob file immediately.
     *
     * <p>Package-private — called only by ContributionManager factory
     * methods after path resolution.</p>
     *
     * @param utteranceText the utterance text, or null for no utterance
     * @throws IOException if the blob file cannot be written
     */
    void setUtterance( String utteranceText ) throws IOException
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
                    salonPath.resolve( blobFileName ),
                    utteranceText,
                    StandardCharsets.UTF_8 );
        }
    }

    /**
     * Writes grounding metadata to a blob file and sets
     * {@code groundingBlobFileName}. A write failure is logged as a
     * warning but does not fail the record — grounding metadata is
     * supplementary provenance.
     *
     * <p>Package-private — called only by ContributionManager.forAiResponse().</p>
     *
     * @param groundingMetadata raw grounding metadata JSON, or null
     */
    void setGroundingMetadata( String groundingMetadata )
    {
        if ( groundingMetadata == null )
            return;

        String blobName = participantId + "_" + timestamp + ".grounding.json";
        try
        {
            Files.writeString(
                    salonPath.resolve( blobName ),
                    groundingMetadata,
                    StandardCharsets.UTF_8 );
            this.groundingBlobFileName = blobName;
        }
        catch ( IOException ex )
        {
            System.err.println( "WARNING: Could not write grounding metadata blob: "
                    + blobName + " — " + ex.getMessage() );
        }
    }


    // -------------------------------------------------------------------------
    // Record<T> abstract method implementations
    // -------------------------------------------------------------------------

    @Override
    protected Path getDatabasePath()
    {
        return salonPath.resolve( "contribution.db" );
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
        statement.setLong(   9,  timestamp );
        statement.setInt(    10, supersededById );
        statement.setString( 11, modelId );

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
    // mapRow — called by Record base class query methods
    // -------------------------------------------------------------------------

    @Override
    protected ContributionRecord mapRow( ResultSet resultSet ) throws SQLException
    {
        // Construct using this instance's salonPath so that the deserialized
        // record can resolve blob files and the database path correctly.
        ContributionRecord record   = new ContributionRecord( salonPath );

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

        double tempVal              = resultSet.getDouble( "temperature" );
        record.temperature          = resultSet.wasNull() ? null : tempVal;

        double topPVal              = resultSet.getDouble( "top_p" );
        record.topP                 = resultSet.wasNull() ? null : topPVal;

        int inputVal                = resultSet.getInt( "input_tokens" );
        record.inputTokens          = resultSet.wasNull() ? null : inputVal;

        int outputVal               = resultSet.getInt( "output_tokens" );
        record.outputTokens         = resultSet.wasNull() ? null : outputVal;

        int cachedVal               = resultSet.getInt( "cached_tokens" );
        record.cachedTokens         = resultSet.wasNull() ? null : cachedVal;

        record.systemInstruction    = resultSet.getString( "system_instruction" );
        record.customInstruction    = resultSet.getString( "custom_instruction" );
        record.thoughtSignature     = resultSet.getString( "thought_signature" );
        record.responseId           = resultSet.getString( "response_id" );
        record.failureReason        = resultSet.getString( "failure_reason" );
        record.groundingBlobFileName = resultSet.getString( "grounding_blob_file_name" );

        return record;
    }
}
