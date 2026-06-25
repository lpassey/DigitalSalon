package com.passkeysoft.digitalsalon.persistence;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages all participant-related persistence for the Digital Salon.
 *
 * <p>Owns four tables, all in {@code participant.db} in the program data
 * directory:</p>
 * <ul>
 *   <li>{@code participants} — registered human and AI participants</li>
 *   <li>{@code models} — the registry of known LLM providers and their
 *       associated AIClient class names and endpoint URLs</li>
 *   <li>{@code participant_models} — the intersection table linking
 *       participants to the models they may invoke, with encrypted
 *       API keys</li>
 *   <li>{@code salon_participants} — the intersection table linking
 *       participants to Salons, with per-Salon SVN credentials and role</li>
 * </ul>
 *
 * <p>This class is the sole entry point for all participant and model
 * registry operations. It is never instantiated as a data carrier.
 * When a data transfer object is needed for a specific caller, a
 * purpose-built DTO will be introduced at that time.</p>
 *
 * <p>Foreign key integrity between {@code participant_models} and
 * {@code models} is enforced at the application layer: any operation
 * that references a {@code model_id} first verifies that the model
 * exists before proceeding.</p>
 *
 * <p>All database connections are opened per-operation and closed
 * immediately, consistent with the convention established in
 * {@link Record}.</p>
 *
 * <h2>Participant ID construction</h2>
 * <p>{@code participantId} is never supplied directly by callers. It is
 * always derived from {@code displayName} by {@link #sanitize(String)}.
 * If the sanitized candidate is already taken, a numeric suffix is
 * appended ({@code -2}, {@code -3}, etc.) until a unique ID is found.
 * {@code participantId} values must be filesystem-safe strings because
 * they are used as prefixes in blob filenames.</p>
 *
 * <h2>Model IDs</h2>
 * <p>{@code modelId} values are provider-assigned identifiers
 * (e.g. {@code "claude-sonnet-4-6"}) and are stored verbatim.
 * {@link #sanitize(String)} must never be called on a model ID —
 * doing so is a bug.</p>
 *
 * <h2>API key encryption</h2>
 * <p>API keys are stored encrypted at rest in {@code participant_models}.
 * The encryption and decryption mechanism is <strong>TBD</strong>.
 * Keys are currently stored as plaintext; call sites are marked with
 * {@code TODO} comments. No key value ever appears in a log entry or
 * in any persisted field other than the {@code api_key} column.</p>
 *
 * <h2>SVN credentials</h2>
 * <p>Per-Salon SVN credentials are stored in {@code salon_participants}.
 * The encryption mechanism follows the same TBD policy as API keys.</p>
 */
public class ParticipantManager
{
    public String getParticipantName( int participantId )
    {
        if (0 == participantId)
            return "mcp";
        try
        {
            ParticipantRecord participant = findParticipant( participantId );
            if (null != participant)
                return participant.participantName;
        }
        catch (SQLException ignore)
        { }
        return "unknown";
    }
    
    // =========================================================================
    // Inner record classes — package-private.
    // Fields are public because there is no invariant that requires
    // encapsulation: these classes are simple data holders used only within
    // this package, and public fields are clearer and less verbose than
    // getters with no validation logic.
    // =========================================================================

    /**
     * Data holder and DAO for the {@code participants} table.
     */
    public static class ParticipantRecord extends Record<ParticipantRecord>
    {
        public int     participantId;   // holds the recordId for this record
        public String  participantName;
        public String  password;
        public String  displayName;
        public String  email;
        public String  participantType;
        public String  credentials;     // free-form professional or academic credential description, may be null
        public long    createdAt;
        public boolean isActive;

        final Path programDataDirectory;

        public ParticipantRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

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
                        password         TEXT,
                        display_name     TEXT    NOT NULL,
                        email            TEXT    UNIQUE,
                        participant_type TEXT    NOT NULL,
                        credentials      TEXT,
                        created_at       INTEGER NOT NULL,
                        is_active        INTEGER NOT NULL DEFAULT 1
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO participants
                        (participant_id, password, display_name, email, participant_type,
                         credentials, created_at, is_active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, participantName );
            statement.setString( 2, password );
            statement.setString( 3, displayName );
            statement.setString( 4, email );
            statement.setString( 5, participantType );
            statement.setString( 6, credentials );
            statement.setLong(   7, createdAt );
            statement.setLong(   8, isActive ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE participants
                    SET display_name   = ?,
                        email          = ?,
                        credentials    = ?,
                        is_active      = ?
                    WHERE record_id    = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, displayName );
            statement.setString( 2, email );
            statement.setString( 3, credentials );
            statement.setLong(   4, isActive ? 1 : 0 );
            statement.setInt(    5, recordId );
        }

        @Override
        protected ParticipantRecord mapRow( ResultSet resultSet ) throws SQLException
        {
            ParticipantRecord record  = new ParticipantRecord( programDataDirectory );
            record.recordId           = resultSet.getInt( "record_id" );
            record.participantId      = resultSet.getInt(    "record_id" );
            record.password           = resultSet.getString( "password" );
            record.participantName    = resultSet.getString( "participant_id" );
            record.displayName        = resultSet.getString( "display_name" );
            record.email              = resultSet.getString( "email" );
            record.participantType    = resultSet.getString( "participant_type" );
            record.credentials        = resultSet.getString( "credentials" );
            record.createdAt          = resultSet.getLong(   "created_at" );
            record.isActive           = resultSet.getInt(    "is_active" ) == 1;
            return record;
        }
    }

    public ParticipantRecord findParticipant( int participantId ) throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        return dao.findById( participantId ).orElse( null );
    }

    //+++++++++++++++++++++++

    /**
     * Data holder and DAO for the {@code models} table.
     * Stores the registry of known LLM providers and the AIClient
     * implementation class name and endpoint URL for each model.
     */
    public static class ModelRecord extends Record<ModelRecord>
    {
        public int participantId;
        public String modelId;
        public String clientClass;     // fully-qualified class name or short token,
                                       // e.g. "ClaudeClient". String, not enum, so
                                       // new providers can be added without a code change.
        public String endpoint;
        public String filesEndpoint;

        final Path programDataDirectory;

        ModelRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

        @Override
        protected Path getDatabasePath()
        {
            return programDataDirectory.resolve( "participant.db" );
        }

        @Override
        protected String getTableName()
        {
            return "models";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS models (
                        record_id    INTEGER PRIMARY KEY AUTOINCREMENT,
                        participant_id INTEGER REFERENCES participants( record_id ),
                        model_id     TEXT    NOT NULL UNIQUE,
                        client_class TEXT    NOT NULL,
                        endpoint     TEXT    NOT NULL,
                        files_endpoint TEXT
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO models (participant_id, model_id, client_class, endpoint, files_endpoint)
                    VALUES (?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, participantId );
            statement.setString( 2, modelId );
            statement.setString( 3, clientClass );
            statement.setString( 4, endpoint );
            statement.setString( 5, filesEndpoint );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE models
                    SET participant_id = ?,
                        model_id     = ?,
                        client_class = ?,
                        endpoint     = ?,
                        files_endpoint = ?
                    WHERE model_id   = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            // UPDATE is keyed on model_id, not record_id, because updateModel()
            // is called by model_id. The inherited save() / update() path is
            // not used for ModelRecord; updateModel() calls executeUpdate()
            // directly. This implementation satisfies the abstract contract.
            statement.setInt( 1, participantId );
            statement.setString( 2, modelId );
            statement.setString( 3, clientClass );
            statement.setString( 4, endpoint );
            statement.setString( 5, filesEndpoint );
            statement.setString( 6, modelId );
        }

        @Override
        protected ModelRecord mapRow( ResultSet resultSet ) throws SQLException
        {
            ModelRecord record  = new ModelRecord( programDataDirectory );
            record.recordId     = resultSet.getInt(    "record_id" );
            record.participantId = resultSet.getInt( "participant_id" );
            record.modelId      = resultSet.getString( "model_id" );
            record.clientClass  = resultSet.getString( "client_class" );
            record.endpoint     = resultSet.getString( "endpoint" );
            record.filesEndpoint = resultSet.getString( "files_endpoint" );
            return record;
        }
    }

    //============================================
    // Participant/model intersection table
    //============================================

    /**
     * Data holder and DAO for the {@code participant_models} table.
     * Associates a participant with a model they are authorized to invoke,
     * and stores the encrypted API key for that association.
     *
     * <p>The composite primary key is {@code (participant_id, model_id,
     * api_key)}, permitting a participant to hold multiple API keys for
     * the same model (e.g. a university key and a personal key).</p>
     *
     * <p>Because there is no single-column AUTOINCREMENT primary key,
     * {@link Record#save()} is not used for this type. Inserts are
     * performed via a direct call to the inherited {@code insert()} path
     * through {@code save()} with {@code recordId == -1}; the generated
     * key returned will be SQLite's internal rowid, which is stored in
     * {@code recordId} but not otherwise used. Updates are performed via
     * {@link #executeUpdate} directly.</p>
     */
    static class ParticipantModelRecord extends Record<ParticipantModelRecord>
    {
        public int  participantId;
        public String  modelId;
        public String  encryptedApiKey;   // TODO: encrypt before store, decrypt after load
        public boolean isDefault;

        final Path programDataDirectory;

        ParticipantModelRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

        @Override
        protected Path getDatabasePath()
        {
            return programDataDirectory.resolve( "participant.db" );
        }

        @Override
        protected String getTableName()
        {
            return "participant_models";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS participant_models (
                        participant_id INTEGER NOT NULL,
                        model_id       TEXT    NOT NULL,
                        api_key        TEXT    NOT NULL,
                        is_default     INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY ( participant_id, model_id, api_key )
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO participant_models
                        (participant_id, model_id, api_key, is_default)
                    VALUES (?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, participantId );
            statement.setString( 2, modelId );
            statement.setString( 3, encryptedApiKey );
            statement.setInt(    4, isDefault ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            // The only mutable field is is_default. Identity columns are
            // part of the primary key and cannot change.
            return """
                    UPDATE participant_models
                    SET is_default       = ?
                    WHERE participant_id = ?
                      AND model_id       = ?
                      AND api_key        = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, isDefault ? 1 : 0 );
            statement.setInt(    2, participantId );
            statement.setString( 3, modelId );
            statement.setString( 4, encryptedApiKey );
        }

        @Override
        protected ParticipantModelRecord mapRow( ResultSet resultSet )
                throws SQLException
        {
            ParticipantModelRecord record = new ParticipantModelRecord( programDataDirectory );
            record.participantId   = resultSet.getInt(    "participant_id" );
            record.modelId         = resultSet.getString( "model_id" );
            record.encryptedApiKey = resultSet.getString( "api_key" );
            record.isDefault       = resultSet.getInt(    "is_default" ) == 1;
            return record;
        }
    }


    /**
     * Inserts a row into {@code participant_models}.
     * Called by {@link #addParticipantModel}.
     *
     * @param participantId the participant identifier
     * @param modelId       the model identifier
     * @param apiKey        the API key (encryption TBD)
     * @param isDefault     whether this is the default key for this
     *                      participant/model combination
     * @throws SQLException if the insert fails
     */
    private void insertParticipantModel( int participantId, String modelId,
            String apiKey, boolean isDefault )
            throws SQLException
    {
        ParticipantModelRecord record = new ParticipantModelRecord( programDataDirectory );
        record.participantId   = participantId;
        record.modelId         = modelId;
        record.encryptedApiKey = apiKey;   // TODO: encrypt before storing
        record.isDefault       = isDefault;
        record.save();
    }

    /**
     * Clears the {@code is_default} flag on all rows for the given
     * participant and model. Called before inserting a new default key
     * to ensure at most one row carries the default flag.
     *
     * @param participantId the participant identifier
     * @param modelId       the model identifier
     * @throws SQLException if the update fails
     */
    private void clearDefaultForParticipantModel( int participantId,
            String modelId )
            throws SQLException
    {
        ParticipantModelRecord dao =
                new ParticipantModelRecord( programDataDirectory );
        dao.executeUpdate(
                "UPDATE participant_models SET is_default = 0"
                        + " WHERE participant_id = ? AND model_id = ?",
                participantId, modelId );
    }

    /**
     * Adds an additional model and API key to an existing participant's
     * authorizations.
     *
     * <p>A participant may hold multiple API keys for the same model
     * (e.g. a university key and a personal key). The composite primary
     * key on {@code (participant_id, model_id, api_key)} permits this.</p>
     *
     * <p>If {@code setAsDefault} is {@code true}, any existing default
     * for this participant and model is cleared before the new row is
     * inserted.</p>
     *
     * @param participantId the stable participant identifier
     * @param modelId       the model_id to associate; must exist in the
     *                      models registry
     * @param apiKey        the API key for this model (encryption TBD)
     * @param setAsDefault  if {@code true}, this key becomes the default
     *                      for this participant/model combination
     * @throws SQLException             if any database operation fails
     * @throws IllegalArgumentException if {@code modelId} is not found in
     *                                  the models registry
     */
    public void addParticipantModel( int participantId, String modelId,
            String apiKey, boolean setAsDefault )
            throws SQLException
    {
        if ( !modelExists( modelId ) )
        {
            throw new IllegalArgumentException(
                    "addParticipantModel: model_id '"
                            + modelId + "' is not registered in the models table" );
        }

        if ( setAsDefault )
            clearDefaultForParticipantModel( participantId, modelId );

        insertParticipantModel( participantId, modelId, apiKey, setAsDefault );
    }

    /**
     * Returns the list of model IDs available to the given participant,
     * ordered so the default model appears first.
     * Used to populate the model selector in the contribution dialog.
     *
     * @param participantId the participant to query
     * @return list of model ID strings; never null, may be empty
     * @throws SQLException if the query fails
     */
    public List<String> getModelsForParticipant( int participantId )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models WHERE participant_id = ?"
                        + " ORDER BY is_default DESC",
                participantId );
        List<String> modelIds = new ArrayList<>( rows.size() );
        for ( ParticipantModelRecord row : rows )
            modelIds.add( row.modelId );
        return modelIds;
    }

    //=================================================
    // salon participants
    //==================================================
    /**
     * Data holder and DAO for the {@code salon_participants} table.
     *
     * <p>Tracks Salon membership, per-Salon SVN credentials, and role.
     * Every Salon must have at least one participant with
     * {@code role = "admin"}. The Salon admin may add or remove
     * participants, edit Salon-level instruction files, and apply
     * supersession.</p>
     *
     * <p>SVN credentials are per-participant/per-Salon, reflecting
     * separate SVN {@code authz} access control entries per Salon path.
     * {@code svnPassword} follows the same encryption-at-rest policy as
     * API keys in {@code participant_models} — stored encrypted, decrypted
     * transiently by the MCP, never logged.</p>
     */
    static public class SalonParticipantRecord extends Record<SalonParticipantRecord>
    {
        public String salonId;
        public int    participantId;
        public String vcsUsername;
        public String vcsPassword;      // TODO: encrypt before store, decrypt after load
        public String role;             // "admin" or "participant"

        /** Role constant for Salon administrators. */
        public static final String ROLE_ADMIN       = "admin";

        /** Role constant for regular Salon participants. */
        public static final String ROLE_PARTICIPANT = "participant";

        final Path programDataDirectory;

        SalonParticipantRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

        @Override
        protected Path getDatabasePath()
        {
            return programDataDirectory.resolve( "participant.db" );
        }

        @Override
        protected String getTableName()
        {
            return "salon_participants";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS salon_participants (
                        salon_id          TEXT    NOT NULL,
                        participant_id    INTEGER NOT NULL,
                        vcs_username      TEXT,
                        vcs_password      TEXT,
                        role              TEXT    NOT NULL DEFAULT 'participant',
                        PRIMARY KEY ( salon_id, participant_id ),
                        FOREIGN KEY ( participant_id )
                            REFERENCES participants( record_id )
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO salon_participants
                        (salon_id, participant_id, vcs_username, vcs_password, role)
                    VALUES (?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, salonId );
            statement.setInt(    2, participantId );
            statement.setString( 3, vcsUsername );
            statement.setString( 4, vcsPassword );
            statement.setString( 5, role );
        }

        @Override
        protected String getUpdateSql()
        {
            // Mutable fields: svn credentials and role.
            // Primary key (salon_id, participant_id) never changes.
            return """
                    UPDATE salon_participants
                    SET vcs_username   = ?,
                        vcs_password   = ?,
                        role           = ?
                    WHERE salon_id       = ?
                      AND participant_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, vcsUsername );
            statement.setString( 2, vcsPassword );
            statement.setString( 3, role );
            statement.setString( 4, salonId );
            statement.setInt(    5, participantId );
        }

        @Override
        protected SalonParticipantRecord mapRow( ResultSet resultSet )
                throws SQLException
        {
            SalonParticipantRecord record = new SalonParticipantRecord( programDataDirectory );
            record.salonId         = resultSet.getString( "salon_id" );
            record.participantId   = resultSet.getInt(    "participant_id" );
            record.vcsUsername     = resultSet.getString( "vcs_username" );
            record.vcsPassword     = resultSet.getString( "vcs_password" );
            record.role            = resultSet.getString( "role" );
            return record;
        }
    }


    // =========================================================================
    // Public constants
    // =========================================================================

    /** Participant type constant for human participants. */
    public static final String TYPE_HUMAN = "HUMAN";

    /** Participant type constant for AI model participants. */
    public static final String TYPE_AI    = "AI";

    /**
     * Carries everything the MCP needs to dispatch an LLM call: the
     * AIClient class name, the endpoint URL, and the decrypted API key.
     *
     * <p>Returned by {@link #getInvocationForModel
     * SvnFileReader.java}. The MCP maps
     * {@code clientClass} to a concrete AIClient subclass at invocation
     * time. No key value in this object may be logged or stored beyond
     * the scope of a single {@code send()} call.</p>
     */
    public static class InvocationContext
    {
        /**
         * The AIClient implementation to use, as a string token matching
         * the value stored in the {@code models} table
         * (e.g. {@code "ClaudeClient"}). String rather than enum so that
         * new providers can be registered without a code change.
         */
        public final String clientClass;

        /**
         * The provider API endpoint URL. May be the AIClient's hardcoded
         * default, or an override stored in the models table for proxy or
         * routing configurations.
         */
        public final String endpoint;

        /**
         * The provider endpoint for remote file storage systems. May be null.
         */
        public final String filesEndpoint;

        /**
         * The decrypted API key for this participant and model.
         * Must never be logged or stored beyond the scope of a single
         * {@code send()} call.
         */
        public final String apiKey;

        InvocationContext( String clientClass, String endpoint, String filesEndpoint, String apiKey )
        {
            this.clientClass = clientClass;
            this.endpoint    = endpoint;
            this.apiKey      = apiKey;
            this.filesEndpoint = filesEndpoint;
        }
    }


    // =========================================================================
    // Instance fields
    // =========================================================================

    /**
     * Absolute path to the program data directory. {@code participant.db}
     * is located here and contains all four managed tables.
     */
    private final Path programDataDirectory;


    // =========================================================================
    // Constructor
    // =========================================================================

    /**
     * Constructs a ParticipantManager rooted at the given program data
     * directory. Creates {@code participant.db} and all four tables
     * ({@code participants}, {@code models}, {@code participant_models},
     * {@code salon_participants}) if they do not already exist.
     * Safe to call on every startup.
     *
     * @param programDataDirectory absolute path to the program data directory
     * @throws SQLException if table creation fails
     */
    public ParticipantManager( Path programDataDirectory ) throws SQLException
    {
        this.programDataDirectory = programDataDirectory;
        ensureTablesExist();
    }


    // =========================================================================
    // Model registry
    // =========================================================================

    /**
     * Adds a new model to the registry.
     *
     * <p>If a model with the given {@code modelId} already exists, no
     * insert is performed and {@code 0} is returned. To update an
     * existing model's {@code clientClass} or {@code endpoint}, use
     * {@link #updateModel}.</p>
     *
     * @param modelId     the provider model identifier, e.g.
     *                    {@code "claude-sonnet-4-6"}. Never pass a
     *                    sanitized value — model IDs are stored verbatim.
     * @param clientClass the AIClient implementation token, e.g.
     *                    {@code "ClaudeClient"}
     * @param endpoint    the provider API endpoint URL
     * @return the new {@code record_id} on success, or {@code 0} if a
     *         model with that {@code modelId} already exists
     * @throws SQLException if the insert fails for any reason other than
     *                      a duplicate {@code modelId}
     */
    public int addModel( int participantId, String modelId, String clientClass, String endpoint, String filesEndpoint )
            throws SQLException
    {
        if ( modelExists( modelId ) )
            return 0;

        ModelRecord record   = new ModelRecord( programDataDirectory );
        record.participantId = participantId;
        record.modelId       = modelId;
        record.clientClass   = clientClass;
        record.endpoint      = endpoint;
        record.filesEndpoint = filesEndpoint;
        record.save();
        return record.recordId;
    }

    /**
     * Updates an existing model's {@code clientClass} and {@code endpoint}.
     *
     * <p>The model is located by {@code modelId}. If no model with that
     * ID exists, no update is performed and {@code false} is returned.</p>
     *
     * @param modelId     the provider model identifier to update
     * @param clientClass the new AIClient implementation token
     * @param endpoint    the new provider API endpoint URL
     * @return {@code true} if a row was found and updated;
     *         {@code false} if no model with that {@code modelId} exists
     * @throws SQLException if the update statement fails
     */
    public boolean updateModel( String modelId, String clientClass, String endpoint )
            throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE models SET client_class = ?, endpoint = ? WHERE model_id = ?",
                clientClass, endpoint, modelId );
        return rowsAffected > 0;
    }

    /**
     * Returns the {@link ModelRecord} for the given model ID,
     * or {@code null} if no model with that ID is registered.
     *
     * @param modelId the provider model identifier to look up
     * @return the matching {@link ModelRecord}, or {@code null} if not found
     * @throws SQLException if the query fails
     */
    public ModelRecord findModel( String modelId ) throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> results = dao.findWhere(
                "SELECT * FROM models WHERE model_id = ?", modelId );
        return results.isEmpty() ? null : results.getFirst();
    }

    public ModelRecord findModel( int modelParticipantId ) throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> results = dao.findWhere(
                "SELECT * FROM models WHERE participant_id = ?", modelParticipantId );
        return results.isEmpty() ? null : results.getFirst();
    }

    /**
     * Returns {@code true} if the given {@code modelId} exists in the
     * models registry. Used for application-layer FK enforcement before
     * inserting into {@code participant_models}.
     *
     * @param modelId the model identifier to check
     * @return {@code true} if the model is registered
     * @throws SQLException if the query fails
     */
    public boolean modelExists( String modelId ) throws SQLException
    {
        return findModel( modelId ) != null;
    }

    /**
     * Returns all model IDs currently in the registry.
     * Intended for administrative display and MCP startup validation.
     *
     * @return a list of all registered model IDs; never null, may be empty
     * @throws SQLException if the query fails
     */
    public List<String> listRegisteredModelIds() throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> rows = dao.findAll();
        List<String> ids = new ArrayList<>( rows.size() );
        for ( ModelRecord row : rows )
            ids.add( row.modelId );
        return ids;
    }


    // =========================================================================
    // Participant registration and management
    // =========================================================================

    public ParticipantRecord findByLoginId( String loginInput ) throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        String orderBy = loginInput.contains( "@" )
                         ? "CASE WHEN email = ? THEN 0 ELSE 1 END"
                         : "CASE WHEN participant_id = ? THEN 0 ELSE 1 END";

        List<ParticipantRecord> results = dao.findWhere(
                "SELECT * FROM participants"
                        + " WHERE email = ? OR participant_id = ?"
                        + " ORDER BY " + orderBy,
                loginInput, loginInput, loginInput );

        return results.isEmpty() ? null : results.getFirst();
    }

    /**
     * Registers a new human participant
     *
     * <p>Steps performed:</p>
     * <ol>
     *   <li>Derives a unique {@code participantId} from {@code displayName}
     *       via {@link #sanitize(String)}, appending a numeric suffix if
     *       the candidate is already taken.</li>
     *   <li>Verifies that {@code initialModelId} exists in the models
     *       registry (application-layer FK enforcement).</li>
     *   <li>Inserts a new row into {@code participants}.</li>
     *   <li>Inserts a row into {@code participant_models} linking this
     *       participant to their initial model, marked as the default.</li>
     * </ol>
     *
     * @param participantName The unique user name for this participant
     * @param password      The login password for this user, stored unencrypted
     * @param displayName    the human-readable display name
     * @param email          the email address used for authentication
     * @param background    why we should listen to this person
     * @param type          the type of this participant. If not TYPE_HUMAN or TYPE_AI. this
     *                      participant is unvalidated.
     * @return the newly assigned {@code recordId}
     * @throws SQLException             if any database operation fails
     * @throws IllegalArgumentException if {@code initialModelId} is not
     *                                  found in the models registry
     */
    public int registerParticipant( String participantName, String password,
            String displayName, String email, String background, String type )
            throws SQLException
    {
        String participantId;
        if (null == participantName || participantName.isBlank())
            participantId = resolveUniqueParticipantId( sanitize( displayName ) );
        else
            participantId = resolveUniqueParticipantId( participantName );
        ParticipantRecord record = new ParticipantRecord( programDataDirectory );
        record.participantName  = participantId;
        record.displayName      = displayName;
        record.password         = password;
        record.email            = email;
        record.participantType  = type;
        record.credentials      = background;
        record.createdAt        = Instant.now().toEpochMilli();
        record.isActive         = true;
        record.save();

//        insertParticipantModel( participantId, initialModelId, apiKey, true );

        return record.recordId;
    }

    /**
     * Returns {@code true} if a participant with the given ID exists,
     * regardless of active status.
     *
     * @param participantId the participant identifier to check
     * @return {@code true} if the participant exists
     * @throws SQLException if the query fails
     */
    public boolean participantExists( int participantId ) throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        return !dao.findWhere(
                "SELECT * FROM participants WHERE record_id = ?",
                participantId ).isEmpty();
    }


    // =========================================================================
    // Salon membership
    // =========================================================================

    /**
     * Adds a participant to a Salon with the given role and SVN credentials.
     *
     * <p>If the participant is already a member of the Salon, no insert
     * is performed and {@code false} is returned. To update an existing
     * membership (e.g. to change role or credentials), use
     * {@link #updateSalonParticipant}.</p>
     *
     * @param salonId       the Salon to add the participant to
     * @param participantId the participant to add; must exist in
     *                      {@code participants}
     * @param vcsUsername   the participant's SVN username for this Salon;
     *                      may be null if SVN is not yet configured
     * @param vcsPassword   the participant's SVN password for this Salon
     *                      (encryption TBD); may be null
     * @param role          {@link SalonParticipantRecord#ROLE_ADMIN} or
     *                      {@link SalonParticipantRecord#ROLE_PARTICIPANT}
     * @return {@code true} if a new row was inserted; {@code false} if the
     *         participant was already a member of this Salon
     * @throws SQLException if the insert fails
     */
    public boolean addSalonParticipant( String salonId, int participantId,
                                        String vcsUsername, String vcsPassword,
                                        String role )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        List<SalonParticipantRecord> existing = dao.findWhere(
                "SELECT * FROM salon_participants WHERE salon_id = ? AND participant_id = ?",
                salonId, participantId );
        if ( !existing.isEmpty() )
            return false;

        SalonParticipantRecord record = new SalonParticipantRecord( programDataDirectory );
        record.salonId       = salonId;
        record.participantId = participantId;
        record.vcsUsername   = vcsUsername;
        record.vcsPassword   = vcsPassword;
        record.role          = role;
        record.save();
        return true;
    }

    /**
     * Updates the SVN credentials and role for an existing Salon membership.
     *
     * @param salonId       the Salon to update
     * @param participantId the participant whose membership to update
     * @param vcsUsername   the new SVN username; may be null
     * @param vcsPassword   the new SVN password (encryption TBD); may be null
     * @param role          the new role
     * @return {@code true} if a row was found and updated; {@code false}
     *         if the participant is not a member of this Salon
     * @throws SQLException if the update fails
     */
    public boolean updateSalonParticipant( String salonId, int participantId,
                                           String vcsUsername, String vcsPassword,
                                           String role )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE salon_participants SET vcs_username = ?, vcs_password = ?,"
                + " role = ? WHERE salon_id = ? AND participant_id = ?",
                vcsUsername, vcsPassword, role, salonId, participantId );
        return rowsAffected > 0;
    }

    /**
     * Returns the salon membership record for the given participant in the
     * given Salon, or {@code null} if the participant is not a member.
     *
     * @param salonId       the Salon to query
     * @param participantId the participant to look up
     * @return the {@link SalonParticipantRecord}, or {@code null} if not found
     * @throws SQLException if the query fails
     */
    public SalonParticipantRecord getSalonParticipant( String salonId,
            int participantId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        List<SalonParticipantRecord> results = dao.findWhere(
                "SELECT * FROM salon_participants"
                        + " WHERE salon_id = ? AND participant_id = ?",
                salonId, participantId );
        return results.isEmpty() ? null : results.getFirst();
    }

    /**
     * Returns the display name of the admin participant for the given Salon,
     * or {@code null} if the Salon has no admin.
     *
     * <p>If a Salon has multiple admins, the display name of the first one
     * found is returned. For MVP, Salons are expected to have exactly one
     * admin.</p>
     *
     * @param salonId the Salon to query
     * @return the admin's display name, or {@code null} if none found
     * @throws SQLException if the query fails
     */
    public String getSalonAdminDisplayName( String salonId ) throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        List<SalonParticipantRecord> admins = dao.findWhere(
                "SELECT * FROM salon_participants WHERE salon_id = ? AND role = ?",
                salonId, SalonParticipantRecord.ROLE_ADMIN );

        if ( admins.isEmpty() )
            return null;

        ParticipantRecord participant = findParticipant( admins.getFirst().participantId );
        return null == participant ? null : participant.displayName;
    }
    // =========================================================================
    // MCP invocation support
    // =========================================================================

    /**
     * Collects data the MCP needs to dispatch an LLM call for a
     * given participant and model: the AIClient class token, the endpoint
     * URL, and the decrypted API key.
     *
     * <p>If the participant has multiple API keys for the given model,
     * the row marked {@code is_default = 1} is returned. If no row is
     * marked as default, the first row found is returned.</p>
     *
     * <p>Returns null if the participant has no association with the
     * given model, or if the model is not in the registry.</p>
     *
     * @param participantId the participant initiating the LLM call
     * @param modelId       the model to be invoked
     * @return the resolved {@link InvocationContext}, or null if no
     *         matching association exists
     * @throws SQLException if any query fails
     */
    public InvocationContext getInvocationForModel(
            int participantId, String modelId ) throws SQLException
    {
        // Look up the model registry entry.
        ModelRecord modelDao = findModel( modelId );
        if ( null == modelDao )
            return null;

        // Look up the participant's API key for this model. Order by
        // is_default DESC so the default key sorts first.
        ParticipantModelRecord pmDao =
                new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> keys = pmDao.findWhere(
                "SELECT * FROM participant_models"
                + " WHERE participant_id = ? AND model_id = ?"
                + " ORDER BY is_default DESC",
                participantId, modelId );

        if ( keys.isEmpty() )
            return null;

        // TODO: decrypt keys.get(0).encryptedApiKey before returning.
        // Currently stored as plaintext pending encryption design.
        String apiKey = keys.getFirst().encryptedApiKey;
        return new InvocationContext( modelDao.clientClass, modelDao.endpoint, modelDao.filesEndpoint, apiKey );
    }

    /**
     * Builds the roster system instruction for the given Salon.
     *
     * <p>Queries {@code salon_participants} joined with {@code participants}
     * to produce a human-readable list of Salon members, their display
     * names, credentials, and roles. The result is suitable for injection
     * as a system instruction layer in
     * {@link com.passkeysoft.digitalsalon.dto.GenerationConfig.Builder}.</p>
     *
     * <p>Returns null if the Salon has no registered participants, which
     * causes {@code Builder.instruction()} to silently skip this layer.</p>
     *
     * @param salonId the Salon whose participant roster to build
     * @return a formatted roster instruction string, or null if the
     *         Salon has no registered participants
     * @throws SQLException if the query fails
     */
    public String buildRosterInstruction( String salonId ) throws SQLException
    {
        // Join salon_participants with participants to get display name,
        // credentials, and type alongside the role.
        SalonParticipantRecord spDao = new SalonParticipantRecord( programDataDirectory );
        List<SalonParticipantRecord> members = spDao.findWhere(
                "SELECT * FROM salon_participants WHERE salon_id = ?", salonId );

        if ( members.isEmpty() )
            return null;

        ParticipantRecord pDao = new ParticipantRecord( programDataDirectory );
        StringBuilder sb = new StringBuilder(
                "Participants in this Salon:\n- 0-mcp (Master Control Program, System)\n" );

        for ( SalonParticipantRecord member : members )
        {
            List<ParticipantRecord> pRows = pDao.findWhere(
                    "SELECT * FROM participants WHERE record_id = ?",
                    member.participantId );
            if ( pRows.isEmpty() )
                continue;   // orphaned salon_participants row — skip silently

            ParticipantRecord p = pRows.getFirst();
            sb.append( "- " )
                    .append( p.participantId )
                    .append( "-" )
                    .append( p.participantName);
            sb.append( " (" ).append( p.displayName );

            if ( p.credentials != null && !p.credentials.isBlank() )
                sb.append( ", " ).append( p.credentials );

            if ( SalonParticipantRecord.ROLE_ADMIN.equals( member.role ) )
                sb.append( ", Salon admin" );

            sb.append( ")\n" );
        }

        // Strip trailing newline and return.
        if ( sb.charAt( sb.length() - 1 ) == '\n' )
            sb.deleteCharAt( sb.length() - 1 );

        return sb.toString();
    }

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
     * <p><strong>Never call this method on a model ID.</strong> Model IDs
     * are provider-assigned identifiers stored verbatim; sanitizing them
     * is a bug.</p>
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


    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * Ensures all four tables exist in {@code participant.db}, creating
     * them if necessary. Called once from the constructor.
     *
     * @throws SQLException if any table creation statement fails
     */
    private void ensureTablesExist() throws SQLException
    {
        new ParticipantRecord( programDataDirectory ).ensureTableExists();
        new ModelRecord( programDataDirectory ).ensureTableExists();
        new ParticipantModelRecord( programDataDirectory ).ensureTableExists();
        new SalonParticipantRecord( programDataDirectory ).ensureTableExists();
    }

    /**
     * Derives a unique participant ID from the sanitized candidate,
     * appending a numeric suffix if the candidate is already taken.
     * Suffix sequence: {@code alice-ashford}, {@code alice-ashford-2},
     * {@code alice-ashford-3}, etc.
     *
     * @param candidate a sanitized participant ID candidate
     * @return a participant ID not yet present in the database
     * @throws SQLException if the uniqueness check query fails
     */
    private String resolveUniqueParticipantId( String candidate )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        String id     = candidate;
        int    suffix = 2;

        while ( !dao.findWhere(
                "SELECT * FROM participants WHERE participant_id = ?",
                id ).isEmpty() )
        {
            id = candidate + "-" + suffix;
            suffix++;
        }
        return id;
    }
}
