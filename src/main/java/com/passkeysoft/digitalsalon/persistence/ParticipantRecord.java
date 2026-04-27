package com.passkeysoft.digitalsalon.persistence;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Database record class for Participant persistence.
 *
 * <p>Maps to the {@code participants} table in {@code participant.db},
 * located in the Digital Salon program data directory. Each instance
 * represents one registered participant, either human or AI.</p>
 *
 * <p>This class follows the one-table-per-database-file convention.
 * {@code participant.db} contains only the {@code participants} table.</p>
 *
 * <p>AI models (Claude, GPT-4, Gemini, etc.) are registered as participants
 * alongside human users, distinguished by {@code participantType}.
 * AI participants have no email address and no API key record. The
 * {@code participantId} for an AI participant is the sanitized model
 * identifier string.</p>
 *
 * <p><strong>participantId construction:</strong> {@code participantId} is
 * never supplied directly by callers. It is constructed from
 * {@code displayName} by the static factory methods
 * {@link #createHuman(Path, String, String)} and
 * {@link #createAiParticipant(Path, String)}. The sanitization rules are:
 * lowercase, spaces and non-alphanumeric characters replaced with hyphens,
 * consecutive hyphens collapsed to one, leading and trailing hyphens
 * stripped. If the sanitized ID already exists in the database a numeric
 * suffix is appended ({@code -2}, {@code -3}, etc.).
 * {@code participantId} values must be filesystem-safe strings because they
 * are used as prefixes in blob filenames.</p>
 *
 * <p><strong>Persistence policy:</strong> {@link #save()} calls INSERT for
 * new participants ({@code recordId == -1}) and UPDATE for existing
 * participants ({@code recordId > 0}). UPDATE preserves {@code recordId}
 * so that all foreign key references from other tables remain valid.
 * There is no upsert; INSERT OR REPLACE is never used.</p>
 *
 * <p><strong>Immutable fields:</strong> {@code participantId},
 * {@code participantType}, and {@code createdAt} are set at construction
 * time and are not included in the UPDATE statement. They cannot be
 * changed after a participant is created.</p>
 */
public class ParticipantRecord extends Record<ParticipantRecord>
{
    // -------------------------------------------------------------------------
    // Participant type constants
    // -------------------------------------------------------------------------
    
    public static final String TYPE_HUMAN = "HUMAN";
    public static final String TYPE_AI    = "AI";
    
    // -------------------------------------------------------------------------
    // Instance fields — the data object
    // -------------------------------------------------------------------------
    
    /**
     * Stable local identifier. Constructed from {@code displayName} via
     * the static factory methods. Filesystem-safe: lowercase alphanumeric
     * characters and hyphens only. Immutable after creation.
     */
    public String participantId;
    
    /** Human-readable display name shown in conversation history. */
    public String displayName;
    
    /**
     * Email address for human participants, used for authentication.
     * Null for AI participants.
     */
    public String email;
    
    /**
     * Participant type: {@link #TYPE_HUMAN} or {@link #TYPE_AI}.
     * Immutable after creation.
     */
    public String participantType;
    
    /**
     * Registration timestamp, epoch millis.
     * Set once at construction time. Immutable after creation.
     */
    public long createdAt;
    
    /**
     * Most recent activity timestamp, epoch millis.
     * Updated each time the participant submits a Contribution.
     */
    public long lastActiveAt;
    
    /**
     * Whether this participant may currently contribute to Salons.
     * Inactive participants retain their Contribution history but
     * cannot post new Contributions.
     */
    public boolean isActive;
    
    // -------------------------------------------------------------------------
    // Path to the program data directory
    // -------------------------------------------------------------------------
    
    private final Path programDataDirectory;
    
    // -------------------------------------------------------------------------
    // Static factory methods — the only way to create new participants
    // -------------------------------------------------------------------------
    
    /**
     * Creates a new human ParticipantRecord with a sanitized
     * {@code participantId} derived from {@code displayName}.
     * Checks the database for collisions and appends a numeric suffix
     * if the sanitized ID already exists.
     *
     * @param programDataDirectory absolute path to the program data directory
     * @param displayName          human-readable display name
     * @param email                email address for authentication
     * @return a new ParticipantRecord ready to be persisted via
     *         {@link #save()}
     * @throws SQLException if the collision check fails
     */
    public static ParticipantRecord createHuman( Path programDataDirectory,
            String displayName,
            String email )
            throws SQLException
    {
        ParticipantRecord record = new ParticipantRecord( programDataDirectory );
        record.participantId   = resolveUniqueId(
                programDataDirectory, sanitize( displayName ) );
        record.displayName     = displayName;
        record.email           = email;
        record.participantType = TYPE_HUMAN;
        record.createdAt       = Instant.now().toEpochMilli();
        record.lastActiveAt    = record.createdAt;
        record.isActive        = true;
        return record;
    }
    
    /**
     * Creates a new AI ParticipantRecord with a sanitized
     * {@code participantId} derived from {@code displayName}.
     * Checks the database for collisions and appends a numeric suffix
     * if the sanitized ID already exists.
     *
     * <p>By convention the {@code displayName} for an AI participant is
     * the model's human-readable name, e.g. {@code "Claude Sonnet 4.6"}.
     * The sanitized ID will be {@code claude-sonnet-4-6}.</p>
     *
     * @param programDataDirectory absolute path to the program data directory
     * @param displayName          model display name
     * @return a new ParticipantRecord ready to be persisted via
     *         {@link #save()}
     * @throws SQLException if the collision check fails
     */
    public static ParticipantRecord createAiParticipant(
            Path programDataDirectory,
            String displayName ) throws SQLException
    {
        ParticipantRecord record = new ParticipantRecord( programDataDirectory );
        record.participantId   = resolveUniqueId(
                programDataDirectory, sanitize( displayName ) );
        record.displayName     = displayName;
        record.email           = null;
        record.participantType = TYPE_AI;
        record.createdAt       = Instant.now().toEpochMilli();
        record.lastActiveAt    = record.createdAt;
        record.isActive        = true;
        return record;
    }
    
    // -------------------------------------------------------------------------
    // Sanitization helpers
    // -------------------------------------------------------------------------
    
    /**
     * Sanitizes a display name into a filesystem-safe participant ID.
     *
     * <p>Rules applied in order:</p>
     * <ol>
     *   <li>Convert to lowercase</li>
     *   <li>Replace any character that is not alphanumeric with a hyphen</li>
     *   <li>Collapse consecutive hyphens into a single hyphen</li>
     *   <li>Strip leading and trailing hyphens</li>
     * </ol>
     *
     * <p>Examples:</p>
     * <ul>
     *   <li>{@code "Alice Ashford"} → {@code "alice-ashford"}</li>
     *   <li>{@code "Claude Sonnet 4.6"} → {@code "claude-sonnet-4-6"}</li>
     *   <li>{@code "GPT-4o"} → {@code "gpt-4o"}</li>
     * </ul>
     *
     * @param displayName the display name to sanitize
     * @return a filesystem-safe participant ID candidate
     */
    public static String sanitize( String displayName )
    {
        return displayName
                .toLowerCase()
                .replaceAll( "[^a-z0-9]+", "-" )
                .replaceAll( "-{2,}", "-" )
                .replaceAll( "^-|-$", "" );
    }
    
    /**
     * Checks the participants database for an existing participant with the
     * given candidate ID. If the candidate is available it is returned as-is.
     * If it is taken a numeric suffix is appended and incremented until a
     * unique ID is found: {@code alice-ashford}, {@code alice-ashford-2},
     * {@code alice-ashford-3}, etc.
     *
     * @param programDataDirectory path to the program data directory
     * @param candidate            the sanitized candidate ID
     * @return a unique participant ID
     * @throws SQLException if the database query fails
     */
    private static String resolveUniqueId( Path programDataDirectory,
            String candidate )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        String id = candidate;
        int suffix = 2;
        
        while ( dao.findByParticipantId( id ).isPresent() )
        {
            id = candidate + "-" + suffix;
            suffix++;
        }
        return id;
    }
    
    // -------------------------------------------------------------------------
    // Constructors — package-accessible for mapRow(); use factory methods
    // -------------------------------------------------------------------------
    
    /**
     * Constructs an empty ParticipantRecord backed by {@code participant.db}
     * in the specified program data directory. Used internally by
     * {@link #mapRow(ResultSet)} and the static factory methods.
     *
     * <p>Callers outside this class should use
     * {@link #createHuman(Path, String, String)} or
     * {@link #createAiParticipant(Path, String)} to create new participants,
     * or the find methods to retrieve existing ones.</p>
     *
     * @param programDataDirectory absolute path to the program data directory
     */
    ParticipantRecord( Path programDataDirectory )
    {
        this.programDataDirectory = programDataDirectory;
    }
    
    // -------------------------------------------------------------------------
    // Record<T> abstract method implementations
    // -------------------------------------------------------------------------
    
    @Override
    protected Path getDatabasePath()
    {
        return programDataDirectory.resolve( "participant.db" );
    }
    
    @Override
    protected String getTableName()
    {
        return "participants";
    }
    
    @Override
    protected String getCreateTableSql()
    {
        return """
                CREATE TABLE IF NOT EXISTS participants (
                    record_id        INTEGER PRIMARY KEY AUTOINCREMENT,
                    participant_id   TEXT    NOT NULL UNIQUE,
                    display_name     TEXT    NOT NULL,
                    email            TEXT    UNIQUE,
                    participant_type TEXT    NOT NULL,
                    created_at       INTEGER NOT NULL,
                    last_active_at   INTEGER NOT NULL,
                    is_active        INTEGER NOT NULL DEFAULT 1
                )
                """;
    }
    
    @Override
    protected String getInsertSql()
    {
        return """
                INSERT INTO participants
                    (participant_id, display_name, email, participant_type,
                     created_at, last_active_at, is_active)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
    }
    
    @Override
    protected void hydrateInsertStatement( PreparedStatement statement )
            throws SQLException
    {
        statement.setString( 1, participantId );
        statement.setString( 2, displayName );
        statement.setString( 3, email );
        statement.setString( 4, participantType );
        statement.setLong(   5, createdAt );
        statement.setLong(   6, lastActiveAt );
        statement.setInt(    7, isActive ? 1 : 0 );
    }
    
    @Override
    protected String getUpdateSql()
    {
        return """
                UPDATE participants
                SET display_name   = ?,
                    email          = ?,
                    last_active_at = ?,
                    is_active      = ?
                WHERE record_id    = ?
                """;
    }
    
    /**
     * Hydrates the UPDATE statement with mutable field values.
     *
     * <p>Immutable fields ({@code participantId}, {@code participantType},
     * {@code createdAt}) are not included in the UPDATE statement.
     * {@code recordId} is bound last, matching the
     * {@code WHERE record_id = ?} clause.</p>
     */
    @Override
    protected void hydrateUpdateStatement( PreparedStatement statement )
            throws SQLException
    {
        statement.setString( 1, displayName );
        statement.setString( 2, email );
        statement.setLong(   3, lastActiveAt );
        statement.setInt(    4, isActive ? 1 : 0 );
        statement.setInt(    5, recordId );
    }
    
    @Override
    protected ParticipantRecord mapRow( ResultSet resultSet ) throws SQLException
    {
        ParticipantRecord record  = new ParticipantRecord( programDataDirectory );
        record.recordId           = resultSet.getInt(    "record_id" );
        record.participantId      = resultSet.getString( "participant_id" );
        record.displayName        = resultSet.getString( "display_name" );
        record.email              = resultSet.getString( "email" );
        record.participantType    = resultSet.getString( "participant_type" );
        record.createdAt          = resultSet.getLong(   "created_at" );
        record.lastActiveAt       = resultSet.getLong(   "last_active_at" );
        record.isActive           = resultSet.getInt(    "is_active" ) == 1;
        return record;
    }
    
    // -------------------------------------------------------------------------
    // Participant-specific query methods
    // -------------------------------------------------------------------------
    
    /**
     * Finds a participant by their stable local identifier.
     *
     * @param participantId the participant identifier to search for
     * @return an Optional containing the matching record, or empty
     * @throws SQLException if the query fails
     */
    public Optional<ParticipantRecord> findByParticipantId(
            String participantId ) throws SQLException
    {
        String sql = "SELECT * FROM participants WHERE participant_id = ?";
        List<ParticipantRecord> results = findWhere( sql, participantId );
        return results.isEmpty() ? Optional.empty()
                                 : Optional.of( results.get( 0 ) );
    }
    
    /**
     * Finds a human participant by their email address. Used during
     * authentication.
     *
     * @param email the email address to search for
     * @return an Optional containing the matching record, or empty
     * @throws SQLException if the query fails
     */
    public Optional<ParticipantRecord> findByEmail( String email )
            throws SQLException
    {
        String sql = "SELECT * FROM participants WHERE email = ?";
        List<ParticipantRecord> results = findWhere( sql, email );
        return results.isEmpty() ? Optional.empty()
                                 : Optional.of( results.get( 0 ) );
    }
    
    /**
     * Returns all currently active participants of any type.
     *
     * @return a List of all active participants; empty if none
     * @throws SQLException if the query fails
     */
    public List<ParticipantRecord> findAllActive() throws SQLException
    {
        String sql = "SELECT * FROM participants"
                + " WHERE is_active = 1 ORDER BY record_id";
        return findWhere( sql );
    }
    
    /**
     * Returns all registered AI participants.
     *
     * @return a List of all AI participants; empty if none
     * @throws SQLException if the query fails
     */
    public List<ParticipantRecord> findAllAiParticipants() throws SQLException
    {
        String sql = "SELECT * FROM participants"
                + " WHERE participant_type = ? ORDER BY record_id";
        return findWhere( sql, TYPE_AI );
    }
    
    /**
     * Deactivates this participant, preventing them from submitting new
     * Contributions. Sets {@code isActive} to false on this instance and
     * persists the change immediately via a targeted update.
     *
     * @return the number of rows updated (0 if not found, 1 if updated)
     * @throws SQLException if the update fails
     */
    public int deactivate() throws SQLException
    {
        isActive = false;
        String sql = "UPDATE participants SET is_active = 0"
                + " WHERE record_id = ?";
        return executeUpdate( sql, recordId );
    }
}
