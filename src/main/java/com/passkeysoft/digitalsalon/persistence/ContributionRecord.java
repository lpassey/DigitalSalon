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
 * located in the Salon directory alongside the blob files.
 * Each instance represents one atomic authored unit in the conversation
 * history.</p>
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
 *   <li>{@code failure_reason} non-null — scar from a failed LLM
 *       invocation</li>
 *   <li>{@code model_id} + {@code provider} non-null — AI-generated</li>
 * </ul>
 *
 * <p>A contribution may have multiple fields populated simultaneously.
 * For example, a human uploading a file with an accompanying comment will
 * have both {@code local_file_path} and {@code utterance} non-null.</p>
 *
 * <p><strong>Inline vs blob storage:</strong> utterance text at or below
 * {@link #INLINE_CONTENT_THRESHOLD_BYTES} is stored in the {@code utterance}
 * column. Text exceeding this threshold is written to a blob file in the
 * Salon directory, and {@code blob_file_name} records the filename.
 * Exactly one of {@code utterance} and {@code blob_file_name} is non-null
 * for contributions that have an utterance.</p>
 *
 * <p><strong>Uploaded file naming:</strong> Files are stored by their
 * original filename in the Salon directory. Duplicate filenames within a
 * Salon are rejected at the MCP layer before this record is created.</p>
 *
 * <p><strong>Immutability:</strong> Contributions are immutable once
 * written. {@link #update()} is overridden to throw
 * {@link UnsupportedOperationException}. The only permitted post-insert
 * mutation is {@link #supersede(int)}, which sets {@code superseded_by_id}
 * exactly once.</p>
 *
 * <p><strong>Database initialization:</strong> The contributions table is
 * created automatically on first use of each Salon directory. The private
 * constructor checks a static {@link java.util.HashSet} of already-initialized
 * directories and calls {@link #ensureTableExists()} only on the first
 * construction for each unique {@code salonDirectory}. Subsequent constructions
 * for the same directory skip the SQL entirely — the check costs one
 * {@code HashSet.contains()} call.</p>
 *
 * <p><strong>Construction:</strong> Use the static factory methods to
 * construct contributions. Each factory method enforces the field
 * combination invariants for its contribution kind.</p>
 */
public class ContributionRecord extends Record<ContributionRecord>
{
    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

    /**
     * Utterance text at or below this size in bytes is stored inline
     * in the {@code utterance} column. Text exceeding this threshold is
     * written to a blob file.
     */
    public static final int INLINE_CONTENT_THRESHOLD_BYTES = 4096;

    /**
     * Reserved participant ID for system-generated contributions:
     * tool results originated by the system and scar records.
     * Human HITL participants use their own participant IDs even when
     * fulfilling tool requests.
     */
    public static final String SYSTEM_PARTICIPANT_ID = "system";


    // -------------------------------------------------------------------------
    // Lazy per-directory initialization tracking
    // -------------------------------------------------------------------------

    /**
     * Tracks which Salon directories have had their contributions table
     * verified to exist in this JVM session. The check is performed once
     * per unique directory; subsequent lookups are a HashSet.contains()
     * operation and cost nothing meaningful.
     *
     * <p>Synchronized to be safe if multiple threads construct
     * ContributionRecord instances concurrently for different Salons.</p>
     */
    private static final Set<Path> initializedDirectories =
            Collections.synchronizedSet( new HashSet<>() );


    // -------------------------------------------------------------------------
    // Instance fields — the data object
    // -------------------------------------------------------------------------

    /**
     * The participant who authored this contribution.
     * {@link #SYSTEM_PARTICIPANT_ID} for system-originated tool results
     * and scars. Human HITL participants use their own participant IDs.
     */
    public String participantId;

    /**
     * Natural language text content of this contribution. Non-null if
     * the utterance fits within {@link #INLINE_CONTENT_THRESHOLD_BYTES}.
     * Null if the utterance has been written to a blob file, or if this
     * contribution has no utterance component.
     */
    public String utterance;

    /**
     * Filename of the blob file for this contribution's utterance, relative
     * to the Salon directory. Non-null only when the utterance text exceeds
     * {@link #INLINE_CONTENT_THRESHOLD_BYTES}. Null if the utterance is
     * stored inline or if there is no utterance.
     *
     * <p>Format: {@code {participantId}_{timestamp}.blob}</p>
     */
    public String blobFileName;

    /**
     * Salon-relative filesystem path to the uploaded file for this
     * contribution. Non-null only when this contribution includes a
     * file upload.
     */
    public String localFilePath;

    /**
     * The original human-readable filename of the uploaded file, preserved
     * for display in the client UI. Non-null only when {@code localFilePath}
     * is non-null. Unique within a Salon — duplicate filenames are rejected
     * at the MCP layer before this record is created.
     */
    public String originalFilename;

    /**
     * Links a tool call contribution to its matching tool result
     * contribution, and vice versa. Non-null for tool calls and tool
     * results only.
     */
    public String toolCallId;

    /**
     * The tool invocation arguments as a JSON string. Non-null for tool
     * call contributions only.
     */
    public String toolParameters;

    /**
     * The tool invocation result as a JSON string. Non-null for tool
     * result contributions only.
     */
    public String toolResult;

    /** Contribution timestamp, epoch millis. Set at construction time. */
    public long timestamp;

    /**
     * The record_id of the contribution that supersedes this one, or
     * {@code -1} if this is the current version. Set exactly once via
     * {@link #supersede(int)}.
     */
    public int supersededById = -1;

// 1. FIELD DECLARATIONS — add after the existing provenance fields block
//    (after cachedTokens, before failureReason)

    /**
     * The system instruction that was in effect when this AI response was
     * produced. Null for human contributions, tool calls, and scars.
     *
     * <p>Stored here as output provenance — it records what instruction
     * the model was operating under when it produced this response.
     * ContributionManager emits this as an InstructionPart(SYSTEM) when
     * compiling this contribution into an AIRequest exchange, so that
     * subsequent LLMs have full context about the prior instruction.</p>
     *
     * <p>Note: whether this field belongs on ContributionRecord or
     * elsewhere is an open design question. It is here for now to
     * unblock compilation.</p>
     */
    public String systemInstruction;

    /**
     * A participant-supplied behavioral augmentation that was in effect
     * when this AI response was produced. Null if no custom instruction
     * was active, and null for all non-AI contributions.
     *
     * <p>Stored here as output provenance alongside systemInstruction.
     * ContributionManager emits this as an InstructionPart(CUSTOM) when
     * compiling this contribution into an AIRequest exchange.</p>
     */
    public String customInstruction;

    /**
     * Opaque Gemini reasoning-state blob returned by Gemini 3.x models
     * that support extended thinking. Must be round-tripped verbatim in
     * the next request directed to the same model.
     *
     * <p>This field is model-scoped, not provider-scoped. Two different
     * Gemini models have independent thought signatures.</p>
     *
     * <p>Null for all non-Gemini providers, for Gemini models that do
     * not support extended thinking, and for contributions that predate
     * thought-signature support.</p>
     */
    public String thoughtSignature;

    /**
     * OpenAI Responses API chain pointer. Links this response to the next
     * request in the same server-side reasoning chain.
     *
     * <p>Null for all providers other than OpenAI, and null for OpenAI
     * responses produced via the Chat Completions API rather than the
     * Responses API.</p>
     */
    public String previousResponseId;


    // Provenance fields — populated for AI contributions, null for human

    /** Model identifier, e.g. {@code claude-sonnet-4-6}. */
    public String modelId;

    /** Provider name: ANTHROPIC, OPENAI, or GEMINI. */
    public String provider;

    /** Generation temperature parameter. Null for human contributions. */
    public Double temperature;

    /** Generation top_p parameter. Null for human contributions. */
    public Double topP;

    /** Number of input tokens consumed. Null for human contributions. */
    public Integer inputTokens;

    /** Number of output tokens produced. Null for human contributions. */
    public Integer outputTokens;

    /**
     * Number of tokens served from the prompt cache. Null for human
     * contributions and providers that do not support prompt caching.
     */
    public Integer cachedTokens;

    /**
     * Failure reason code for scar contributions. Null for all other kinds.
     * Values: NETWORK_ERROR, SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     * TOOL_FAILURE, STALE_FILE_ID.
     */
    public String failureReason;

    // -------------------------------------------------------------------------
    // Path to the Salon directory
    // -------------------------------------------------------------------------

    private final Path salonDirectory;

    // -------------------------------------------------------------------------
    // Private constructor — used by factory methods and mapRow()
    // -------------------------------------------------------------------------

    /* *
     * Constructs a ContributionRecord backed by {@code contribution.db}
     * in the specified Salon directory. Ensures the contributions table
     * exists on first use of each unique Salon directory.
     *
     * <p>Private — all external callers must use the static factory methods.
     * {@link #mapRow(ResultSet)} uses this constructor internally.</p>
     *
     * @param salonDirectory absolute path to the Salon directory
     * @throws IllegalStateException if table initialization fails; wrapped
     *         from SQLException to avoid forcing callers to handle it at
     *         construction time
     */
//    private ContributionRecord( Path salonDirectory )
//    {
//        this.salonDirectory = salonDirectory;
//        this.timestamp      = Instant.now().toEpochMilli();
//        ensureInitialized( salonDirectory );
//    }

    /**
     * Constructs a ContributionRecord backed by {@code contribution.db}
     * in the specified Salon directory. On the first construction for a
     * given {@code salonDirectory}, ensures the contributions table exists
     * by calling {@link #ensureTableExists()}. Subsequent constructions for
     * the same directory skip the SQL — the check is a single
     * {@code HashSet.contains()} call.
     *
     * <p>Private — all external callers must use the static factory methods.
     * {@link #mapRow(ResultSet)} uses this constructor internally.</p>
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

    /**
     * Ensures the contributions table exists for the given Salon directory.
     * On first call for a given directory, executes CREATE TABLE IF NOT EXISTS.
     * On subsequent calls, returns immediately after a HashSet lookup.
     *
     * <p>Called from the private constructor, so every instance and every
     * static method that constructs an internal instance gets this guarantee
     * automatically.</p>
     *
     * @param salonDirectory the Salon directory whose database to initialize
     * @throws IllegalStateException if the table cannot be created
     */
    private static void ensureInitialized( Path salonDirectory )
    {
        if ( initializedDirectories.contains( salonDirectory ) )
        {
            return;
        }

        try
        {
            // Construct a minimal record just to access the superclass
            // ensureTableExists() method. This instance is discarded
            // immediately after initialization.
            ContributionRecord probe = new ContributionRecord( salonDirectory );
            probe.ensureTableExists();
            initializedDirectories.add( salonDirectory );
        }
        catch ( SQLException exception )
        {
            throw new IllegalStateException(
                    "Failed to initialize contributions table in: "
                    + salonDirectory, exception );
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
     * @param filePath       the path to the uploaded file, or null if none
     * @return a new ContributionRecord for a human statement
     * @throws IllegalArgumentException if both utteranceText and filePath
     *         are null
     */
    public static ContributionRecord forHumanStatement(
            Path   salonDirectory,
            String participantId,
            String utteranceText,
            Path   filePath )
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
     * @param salonDirectory absolute path to the Salon directory
     * @param participantId  the AI participant's ID
     * @param utteranceText  the LLM's response text; must not be null
     * @param modelId        the model identifier; must not be null
     * @param provider       the provider name; must not be null
     * @param temperature    the temperature parameter used
     * @param topP           the top_p parameter used
     * @param inputTokens    number of input tokens consumed
     * @param outputTokens   number of output tokens produced
     * @param cachedTokens   number of tokens served from cache
     * @return a new ContributionRecord for an AI response
     * @throws IllegalArgumentException if utteranceText, modelId, or
     *         provider is null
     */
    public static ContributionRecord forAiResponse(
            Path    salonDirectory,
            String  participantId,
            String  utteranceText,
            String  modelId,
            String  provider,
            Double  temperature,
            Double  topP,
            Integer inputTokens,
            Integer outputTokens,
            Integer cachedTokens )
    {
        if ( utteranceText == null )
        {
            throw new IllegalArgumentException(
                    "forAiResponse() requires a non-null utteranceText." );
        }
        if ( modelId == null || provider == null )
        {
            throw new IllegalArgumentException(
                    "forAiResponse() requires non-null modelId and provider." );
        }

        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.modelId       = modelId;
        record.provider      = provider;
        record.temperature   = temperature;
        record.topP          = topP;
        record.inputTokens   = inputTokens;
        record.outputTokens  = outputTokens;
        record.cachedTokens  = cachedTokens;
        record.setUtterance( utteranceText );

        return record;
    }

    /**
     * Creates a ContributionRecord for an LLM tool call.
     *
     * @param salonDirectory  absolute path to the Salon directory
     * @param participantId   the AI participant requesting the invocation
     * @param toolCallId      unique ID linking this call to its result;
     *                        must not be null or blank
     * @param toolParameters  the tool arguments as a JSON string; must not
     *                        be null
     * @param modelId         the model that issued the tool call
     * @param provider        the provider name
     * @return a new ContributionRecord for a tool call
     * @throws IllegalArgumentException if any required parameter is null
     */
    public static ContributionRecord forToolCall(
            Path   salonDirectory,
            String participantId,
            String toolCallId,
            String toolParameters,
            String modelId,
            String provider )
    {
        if ( toolCallId == null || toolCallId.isBlank() )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires a non-null, non-blank toolCallId." );
        }
        if ( toolParameters == null )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires non-null toolParameters." );
        }
        if ( modelId == null || provider == null )
        {
            throw new IllegalArgumentException(
                    "forToolCall() requires non-null modelId and provider." );
        }

        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId  = participantId;
        record.toolCallId     = toolCallId;
        record.toolParameters = toolParameters;
        record.modelId        = modelId;
        record.provider       = provider;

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
            String toolCallId,
            String toolResultJson,
            String utteranceText,
            Path   filePath )
    {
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

        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.toolCallId    = toolCallId;
        record.toolResult    = toolResultJson;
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
     *                           TOOL_FAILURE, or STALE_FILE_ID
     * @param failureExplanation the provider's full explanation, or null if
     *                           none was provided
     * @param modelId            the model that was invoked
     * @param provider           the provider that was invoked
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
            String modelId,
            String provider )
    {
        if ( SYSTEM_PARTICIPANT_ID.equals( participantId ) )
        {
            throw new IllegalArgumentException(
                    "forScar() must not use SYSTEM_PARTICIPANT_ID. "
                    + "Scars are attributed to the AI participant that failed." );
        }
        if ( failureReason == null || modelId == null || provider == null )
        {
            throw new IllegalArgumentException(
                    "forScar() requires non-null failureReason, modelId, "
                    + "and provider." );
        }

        ContributionRecord record = new ContributionRecord( salonDirectory );
        record.participantId = participantId;
        record.failureReason = failureReason;
        record.modelId       = modelId;
        record.provider      = provider;
        record.setUtterance( failureExplanation );

        return record;
    }


    // -------------------------------------------------------------------------
    // Field presence helpers
    // -------------------------------------------------------------------------

    /**
     * Returns true if this contribution contains a natural language utterance,
     * either stored inline or in a blob file.
     *
     * @return true if utterance or blobFileName is non-null
     */
    public boolean hasUtterance()
    {
        return utterance != null || blobFileName != null;
    }

    /**
     * Returns true if this contribution references an uploaded file.
     *
     * @return true if localFilePath is non-null
     */
    public boolean hasFile()
    {
        return localFilePath != null;
    }

    /**
     * Returns true if this contribution is a tool call from an LLM.
     *
     * @return true if toolCallId and toolParameters are both non-null
     */
    public boolean isToolCall()
    {
        return toolCallId != null && toolParameters != null;
    }

    /**
     * Returns true if this contribution is a tool result.
     *
     * @return true if toolCallId is non-null and toolParameters is null
     */
    public boolean isToolResult()
    {
        return toolCallId != null && toolParameters == null;
    }

    /**
     * Returns true if this contribution is a scar.
     *
     * @return true if failureReason is non-null
     */
    public boolean isScar()
    {
        return failureReason != null;
    }

    /**
     * Returns true if this contribution was produced by an LLM.
     *
     * @return true if both modelId and provider are non-null
     */
    public boolean isAiGenerated()
    {
        return modelId != null && provider != null;
    }

    /**
     * Returns a formatted description of this scar for inclusion as a
     * TextPart in an AIRequest. Combines the machine-readable failure
     * reason code with the provider's human-readable explanation.
     *
     * <p>Format: {@code [FAILURE_REASON] explanation} when explanation
     * is present, or {@code [FAILURE_REASON]} when it is not.</p>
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
        {
            return "[" + failureReason + "] " + utterance;
        }
        return "[" + failureReason + "]";
    }


    // -------------------------------------------------------------------------
    // Blob file I/O
    // -------------------------------------------------------------------------

    /**
     * Writes the blob file for this contribution's utterance to the Salon
     * directory. Must be called before {@link #save()} for contributions
     * where {@code blobFileName} is non-null.
     *
     * @param utteranceText the full utterance text to write
     * @throws IOException           if the file cannot be written
     * @throws IllegalStateException if this contribution has no blob file
     */
    public void writeBlobFile( String utteranceText ) throws IOException
    {
        if ( blobFileName == null )
        {
            throw new IllegalStateException(
                    "writeBlobFile() called on a contribution with no "
                    + "blobFileName. Utterance fits inline." );
        }
        Path blobPath = salonDirectory.resolve( blobFileName );
        Files.writeString( blobPath, utteranceText, StandardCharsets.UTF_8 );
    }

    /**
     * Reads and returns the content of this contribution's utterance blob
     * file.
     *
     * @return the full utterance text from the blob file
     * @throws IOException           if the file cannot be read
     * @throws IllegalStateException if this contribution has no blob file
     */
    public String readBlobFile() throws IOException
    {
        if ( blobFileName == null )
        {
            throw new IllegalStateException(
                    "readBlobFile() called on a contribution with no "
                    + "blobFileName. Use the utterance field instead." );
        }
        Path blobPath = salonDirectory.resolve( blobFileName );
        return Files.readString( blobPath, StandardCharsets.UTF_8 );
    }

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
            return readBlobFile();
        return null;
    }


    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Sets the utterance field, applying inline-vs-blob threshold logic.
     * If utteranceText is null, both utterance and blobFileName remain null.
     * If it fits within {@link #INLINE_CONTENT_THRESHOLD_BYTES}, it is
     * stored inline. Otherwise {@code blobFileName} is set and the caller
     * must write the blob file before calling {@link #save()}.
     *
     * @param utteranceText the utterance text, or null for no utterance
     */
    private void setUtterance( String utteranceText )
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
                    record_id            INTEGER PRIMARY KEY AUTOINCREMENT,
                    participant_id       TEXT    NOT NULL,
                    utterance            TEXT,
                    blob_file_name       TEXT,
                    local_file_path      TEXT,
                    original_filename    TEXT,
                    tool_call_id         TEXT,
                    tool_parameters      TEXT,
                    tool_result          TEXT,
                    timestamp            INTEGER NOT NULL,
                    superseded_by_id     INTEGER NOT NULL DEFAULT -1,
                    model_id             TEXT,
                    provider             TEXT,
                    temperature          REAL,
                    top_p                REAL,
                    input_tokens         INTEGER,
                    output_tokens        INTEGER,
                    cached_tokens        INTEGER,
                    system_instruction   TEXT,
                    custom_instruction   TEXT,
                    thought_signature    TEXT,
                    previous_response_id TEXT,
                    failure_reason       TEXT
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
                     tool_call_id, tool_parameters, tool_result,
                     timestamp, superseded_by_id,
                     model_id, provider, temperature, top_p,
                     input_tokens, output_tokens, cached_tokens,
                     system_instruction, custom_instruction,
                     thought_signature, previous_response_id,
                     failure_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
    }

    @Override
    protected void hydrateInsertStatement( PreparedStatement statement )
            throws SQLException
    {
        statement.setString( 1, participantId );
        statement.setString( 2, utterance );
        statement.setString( 3, blobFileName );
        statement.setString( 4, localFilePath );
        statement.setString( 5, originalFilename );
        statement.setString( 6, toolCallId );
        statement.setString( 7, toolParameters );
        statement.setString( 8, toolResult );
        statement.setLong( 9, timestamp );
        statement.setInt( 10, supersededById );
        statement.setString( 11, modelId );
        statement.setString( 12, provider );

        if (temperature != null)
            statement.setDouble( 13, temperature );
        else
            statement.setNull( 13, java.sql.Types.REAL );

        if (topP != null)
            statement.setDouble( 14, topP );
        else
            statement.setNull( 14, java.sql.Types.REAL );

        if (inputTokens != null)
            statement.setInt( 15, inputTokens );
        else
            statement.setNull( 15, java.sql.Types.INTEGER );

        if (outputTokens != null)
            statement.setInt( 16, outputTokens );
        else
            statement.setNull( 16, java.sql.Types.INTEGER );

        if (cachedTokens != null)
            statement.setInt( 17, cachedTokens );
        else
            statement.setNull( 17, java.sql.Types.INTEGER );

        statement.setString( 18, systemInstruction );
        statement.setString( 19, customInstruction );
        statement.setString( 20, thoughtSignature );
        statement.setString( 21, previousResponseId );
        statement.setString( 22, failureReason );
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
     * Marks this contribution as superseded by a newer version.
     * May only be called once per contribution.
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
        ContributionRecord record   = new ContributionRecord( salonDirectory );
        record.recordId             = resultSet.getInt(    "record_id" );
        record.participantId        = resultSet.getString( "participant_id" );
        record.utterance            = resultSet.getString( "utterance" );
        record.blobFileName         = resultSet.getString( "blob_file_name" );
        record.localFilePath        = resultSet.getString( "local_file_path" );
        record.originalFilename     = resultSet.getString( "original_filename" );
        record.toolCallId           = resultSet.getString( "tool_call_id" );
        record.toolParameters       = resultSet.getString( "tool_parameters" );
        record.toolResult           = resultSet.getString( "tool_result" );
        record.timestamp            = resultSet.getLong(   "timestamp" );
        record.supersededById       = resultSet.getInt(    "superseded_by_id" );
        record.modelId              = resultSet.getString( "model_id" );
        record.provider             = resultSet.getString( "provider" );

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

        record.systemInstruction  = resultSet.getString( "system_instruction" );
        record.customInstruction  = resultSet.getString( "custom_instruction" );
        record.thoughtSignature   = resultSet.getString( "thought_signature" );
        record.previousResponseId = resultSet.getString( "previous_response_id" );

        record.failureReason        = resultSet.getString( "failure_reason" );
        return record;
    }


    // -------------------------------------------------------------------------
    // Static query methods
    // -------------------------------------------------------------------------

    /**
     * Returns all contributions in this Salon in record_id order,
     * including superseded contributions.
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
