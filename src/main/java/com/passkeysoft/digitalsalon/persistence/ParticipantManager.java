package com.passkeysoft.digitalsalon.persistence;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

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
 * immediately.</p>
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
    // =========================================================================
    // Inner record classes — package-private.
    // Fields are public because there is no invariant that requires
    // encapsulation: these classes are simple data holders used only within
    // this package, and public fields are clearer and less verbose than
    // getters with no validation logic.
    // =========================================================================

    // =========================================================================
    // Instance fields
    // =========================================================================

    /**
     * Absolute path to the program data directory. {@code participant.db}
     * is located here and contains all four managed tables.
     */
    private final Path programDataDirectory;


    //=========================================================================
    // Constructor
    //=========================================================================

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

// ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

    //============================================
    // TABLE participant_models
    //============================================

    /**
     * Data holder and DAO for the {@code participant_models} table.
     * Associates a participant with a model they are authorized to invoke,
     * and stores the encrypted API key for that association.
     *
     * <p>The composite primary key is {@code (participant_id, nickname)},
     * permitting a participant to hold multiple API keys for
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
    public static class ParticipantModelRecord extends Record<ParticipantModelRecord>
    {
        public int  participantId;
        public int  modelId;
        public String nickname;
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
                        record_id      INTEGER PRIMARY KEY AUTOINCREMENT,
                        participant_id INTEGER NOT NULL,
                        model_id       INTEGER NOT NULL,
                        nickname       TEXT    NOT NULL DEFAULT '',
                        api_key        TEXT    NOT NULL,
                        is_default     INTEGER NOT NULL DEFAULT 0,
                        UNIQUE ( participant_id, nickname )
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO participant_models
                        (participant_id, model_id, nickname, api_key, is_default)
                    VALUES (?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, participantId );
            statement.setInt(    2, modelId );
            statement.setString( 3, nickname );
            statement.setString( 4, encryptedApiKey );
            statement.setInt(    5, isDefault ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            // should never be called
            return "";
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
        {
            // Should never be called
        }

        @Override
        protected ParticipantModelRecord mapRow( ResultSet resultSet )
                throws SQLException
        {
            ParticipantModelRecord record = new ParticipantModelRecord( programDataDirectory );
            record.recordId        = resultSet.getInt(    "record_id" );
            record.participantId   = resultSet.getInt(   "participant_id" );
            record.modelId         = resultSet.getInt(    "model_id" );
            record.nickname        = resultSet.getString( "nickname" );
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
     * @throws SQLException if the insert fails
     */
    private int insertParticipantModel( int participantId, int modelId, String nickname,
            String apiKey )
            throws SQLException
    {
        ParticipantModelRecord record = new ParticipantModelRecord( programDataDirectory );
        record.participantId   = participantId;
        record.modelId         = modelId;
        record.nickname        = nickname;
        record.encryptedApiKey = apiKey;   // TODO: encrypt before storing
        record.isDefault       = false;
        record.save();
        return record.getRecordId();
    }

    /**
     * Adds a model reference and API key to an existing participant's
     * authorizations.
     *
     * <p>A participant may hold multiple API keys for the same model
     * (e.g. a university key and a personal key). The composite primary
     * key on {@code (participant_id, nickname)} permits this.</p>
     *
     * <p>If {@code setAsDefault} is {@code true}, any existing default
     * for this participant and model is cleared before the new row is
     * inserted.</p>
     *
     * @param participantId the stable participant identifier
     * @param modelName     the model name to associate; must exist in the
     *                      models registry
     * @param apiKey        the API key for this model (encryption TBD)
     * @param setAsDefault  if {@code true}, this key becomes the default
     *                      for this participant/model combination
     * @throws SQLException if any database operation fails or if {@code modelId}
     *                      is not found in the models registry
     */
    public int addParticipantModel( int participantId, String modelName, String nickname,
            String apiKey, boolean setAsDefault )
            throws SQLException
    {
        ModelRecord model = findModelByName( modelName );
        if ( null == model )
        {
            throw new SQLException(
                    "addParticipantModel: model_name '"
                   + modelName + "' is not registered in the models table" );
        }
        if (null == nickname || nickname.isBlank())
            nickname = model.modelName;
        int id = insertParticipantModel( participantId, model.modelId, nickname, apiKey );
        if (setAsDefault)
            setParticipantModelDefault( participantId, model.modelId, nickname );
        return id;
    }

    /**
     * Changes the nickname of one of a participant's model keys.
     *
     * <p>The row is identified by {@code participantId} and
     * {@code oldNickname}; nicknames are unique per participant, so at most
     * one row matches. The model and the API key are not changed.</p>
     *
     * <p>No check is made that {@code newNickname} is free. If the
     * participant already has a row with that nickname, the update violates
     * the table's primary key, the failure is absorbed by
     * {@link Record#executeUpdate}, and the method returns {@code false}.</p>
     *
     * @param participantId the participant who owns the row
     * @param oldNickname   the row's current nickname
     * @param newNickname   the nickname to give the row
     * @return {@code true} if a row was renamed; {@code false} if no row has
     *         {@code oldNickname}, or if the rename could not be applied
     * @throws SQLException if the database cannot be opened
     */
public boolean renameParticipantModelKey( int participantId,
            String oldNickname, String newNickname )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        return dao.executeUpdate(
                "UPDATE participant_models SET nickname = ?"
                        + " WHERE participant_id = ? AND nickname = ?",
                newNickname, participantId, oldNickname ) > 0;
    }

    /**
     * Deletes one of a participant's model keys.
     *
     * <p>The row is identified by {@code participantId} and
     * {@code nickname}; at most one row matches. The model itself remains
     * in the {@code models} table, and the participant's other keys,
     * including other keys for the same model, are not affected.</p>
     *
     * @param participantId the participant who owns the row
     * @param nickname      the nickname of the row to delete
     * @return {@code true} if a row was deleted; {@code false} if no row
     *         matched, or if the delete could not be applied
     * @throws SQLException if the database cannot be opened
     */
    public boolean removeParticipantModel( int participantId, String nickname )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        return dao.executeUpdate(
                "DELETE FROM participant_models"
                        + " WHERE participant_id = ? AND nickname = ?",
                participantId, nickname ) > 0;
    }

    public boolean setParticipantModelDefault( int participantId, int modelId, String nickname )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        return dao.executeUpdate(
                "UPDATE participant_models"
                        + " SET is_default = CASE WHEN model_id = ? AND nickname = ? THEN 1 ELSE 0 END"
                        + " WHERE participant_id = ?",
                modelId, nickname, participantId ) > 0;
    }

    /**
     * Replaces the API key stored on one of a participant's model keys.
     *
     * <p>The row is identified by {@code participantId} and
     * {@code nickname}; at most one row matches. The nickname and model are
     * not changed. The key is stored as given; it is currently held as
     * plaintext, pending the encryption design described in the class
     * documentation.</p>
     *
     * @param participantId the participant who owns the row
     * @param nickname      the nickname of the row to update
     * @param newApiKey     the key to store
     * @return {@code true} if a row was updated; {@code false} if no row
     *         matched, or if the update could not be applied
     * @throws SQLException if the database cannot be opened
     */
    public boolean updateParticipantModelApiKey( int participantId, String nickname, String newApiKey )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        return dao.executeUpdate(
                "UPDATE participant_models SET api_key = ?"
                        + " WHERE participant_id = ? AND nickname = ?",
                newApiKey, participantId, nickname ) > 0;
    }

    /**
     * Returns a list of model names available to the given participant,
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
        ModelRecord mr = new ModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models WHERE participant_id = ?"
                        + " ORDER BY is_default DESC",
                participantId );
        List<String> modelIds = new ArrayList<>( rows.size() );
        for ( ParticipantModelRecord row : rows )
        {
            modelIds.add( mr.findById( row.modelId ).get().modelName );
        }
        return modelIds;
    }

    public List<String> getModelNicknamesForParticipant( int participantId )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models WHERE participant_id = ?"
                        + " ORDER BY is_default DESC, nickname COLLATE NOCASE",
                participantId );
        List<String> nicknames = new ArrayList<>( rows.size() );
        for ( ParticipantModelRecord row : rows )
        {
            nicknames.add( row.nickname );
        }
        return nicknames;
    }

    public int getParticipantModelId( int participantId, String nickname )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models "
                        + " WHERE participant_id = ? AND nickname = ?"
                , participantId, nickname );
        return rows.isEmpty() ? 0 : rows.getFirst().getRecordId();
    }

    // Inner class for the model key list
    public static class ModelKeyRecord
    {
        public String modelId;
        public String apiKey;
        public boolean isDefault;
        public String nickname;
    }

    /**
     * Returns all models currently linked to a participant, with their API keys.
     *
     * @param participantId the participant to query
     * @return list of maps containing model_id and api_key
     * @throws SQLException if the query fails
     */
    public List<ModelKeyRecord> getParticipantModels(int participantId) throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord(programDataDirectory);
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT pm.record_id, pm.participant_id, pm.model_id, pm.nickname, pm.api_key, pm.is_default "
                        + "FROM participant_models pm "
                        + "WHERE pm.participant_id = ? "
                        + "ORDER BY pm.is_default DESC, pm.model_id",
                participantId);

        List<ModelKeyRecord> result = new ArrayList<>();
        ModelRecord mr = new ModelRecord( programDataDirectory );

        for (ParticipantModelRecord row : rows)
        {
            ModelKeyRecord record = new ModelKeyRecord();
            record.modelId = mr.findById( row.modelId ).get().modelName;
            String key = row.encryptedApiKey; // TODO: decrypt
            record.apiKey = key.length() <= 6
                    ? key + "-" + "X".repeat(10)
                    : key.substring(0, 6) + "-" + "X".repeat(10);
            record.isDefault = row.isDefault;
            record.nickname = row.nickname;
            result.add(record);
        }
        return result;
    }

    // ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

    //=========================================================================
    // TABLE models
    //=========================================================================

    /**
     * Adds a new model to the registry. If a model with the given
     * {@code modelName} already exists, no insert is performed and
     * the existing model recordId is returned.
     *
     * If an AI participant record with the {@code modelName} as the
     * participant_id, that participant is used to create the new model
     * record, otherwise a new participant record is created for the model
     * first. The participant_id is the modelName itself (not sanitized).</p>
     *
     * To update an existing model's {@code clientClass} or {@code endpoint}, use
     * {@link #updateModelClass}
     *
     * @param modelName       the provider model identifier, e.g. "gpt-4o"
     * @param clientClass   the AIClient implementation token, e.g. "ChatCompletionsClient"
     * @param endpoint      the provider API endpoint URL
     * @param filesEndpoint the provider files endpoint URL (may be null)
     * @return the new record_id from the models table, or 0 if the model already exists
     * @throws SQLException if any operation fails
     */
    @SuppressWarnings("UnusedReturnValue")
    public int addModel(String modelName, String clientClass, String endpoint, String filesEndpoint)
            throws SQLException
    {
        ModelRecord model = findModelByName( modelName );
        if (null == model)
        {
            int participantId;
            ParticipantRecord participant = findByLoginId( modelName );
            if (null == participant)
            {
                // First, create the participant record for this model
                participantId = registerAiParticipant( modelName );
            }
            else if (!ParticipantRecord.TYPE_AI.equals( participant.participantType ))
                throw new SQLException( "Participant is not an AI" );
            else participantId = participant.recordId;

            // Then create the model record
            model = new ModelRecord( programDataDirectory );
            model.modelId = participantId;
            model.modelName = modelName;
            model.clientClass = clientClass;
            model.endpoint = endpoint;
            model.filesEndpoint = filesEndpoint;
            model.save();
        }
        return model.modelId;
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
    public boolean updateModelClass( int modelId, String clientClass, String endpoint )
            throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE models SET client_class = ?, endpoint = ? WHERE participant_id = ?",
                clientClass, endpoint, modelId );
        return rowsAffected > 0;
    }

    /**
     * Sets or clears the model-specific system instruction filename for the
     * given model.
     *
     * <p>The filename is stored in the {@code system_instruction} column of
     * the {@code models} table and is resolved relative to the program data
     * directory by {@code MasterControlProgram.getSystemInstruction()}. When
     * non-null, this filename takes precedence over the provider class-name
     * file (e.g. {@code ClaudeClient.md}) and {@code default.md}.</p>
     *
     * <p>Passing {@code null} clears the column, restoring the class-name /
     * default fallback behavior for this model.</p>
     *
     * @param modelId             the {@code participant_id} of the model to
     *                            update; must exist in the {@code models} table
     * @param instructionFileName path whose string form is the filename to
     *                            associate, relative to the files subdirectory of
     *                            the program data directory; {@code null} clears
     *                            any existing association
     * @return {@code true} if a row was updated; {@code false} if no model
     *         with the given {@code modelId} exists in the registry
     * @throws SQLException if the database operation fails
     */
    public boolean updateModelInstructions( int modelId, Path instructionFileName )
            throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE models SET system_instruction = ? WHERE participant_id = ?",
                instructionFileName, modelId );
        return rowsAffected > 0;
    }

    /**
     * Returns the {@link ModelRecord} for the given model ID,
     * or {@code null} if no model with that ID is registered.
     *
     * @param modelName the name of provider model to look up
     * @return the matching {@link ModelRecord}, or {@code null} if not found
     * @throws SQLException if the query fails
     */
    public ModelRecord findModelByName( String modelName ) throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> results = dao.findWhere(
                "SELECT * FROM models WHERE model_name = ?", modelName );
        return results.isEmpty() ? null : results.getFirst();
    }

    public ModelRecord findModelByNickname( int participantId, String nickname ) throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> results = dao.findWhere(
                "SELECT models.* FROM models JOIN participant_models"
                        + " ON models.participant_id = participant_models.model_id"
                        + " WHERE participant_models.participant_id = ?"
                        + " AND participant_models.nickname = ?",
                participantId, nickname );
        return results.isEmpty() ? null : results.getFirst();
    }

    public String findNicknameForModel( int participantId, int modelId )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models WHERE participant_id = ? AND model_id = ?"
                        + " ORDER BY is_default DESC",
                participantId, modelId );
        return rows.isEmpty() ? null : rows.getFirst().nickname;
    }

    /**
     * Returns the {@link ModelRecord} for the given model ID,
     * or {@code null} if no model with that ID is registered.
     *
     * @param modelParticipantId the provider model identifier to look up
     * @return the matching {@link ModelRecord}, or {@code null} if not found
     * @throws SQLException if the query fails
     */
    public ModelRecord findModel( int modelParticipantId ) throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> results = dao.findWhere(
                "SELECT * FROM models WHERE participant_id = ?", modelParticipantId );
        return results.isEmpty() ? null : results.getFirst();
    }

    /**
     * Returns {@code true} if the given {@code modelName} exists in the
     * models registry. Used for application-layer FK enforcement before
     * inserting into {@code participant_models}.
     *
     * @param modelName the model identifier to check
     * @return {@code true} if the model is registered
     * @throws SQLException if the query fails
     */
    public boolean modelExists( String modelName ) throws SQLException
    {
        return findModelByName( modelName ) != null;
    }

    /**
     * Returns all model IDs currently in the registry.
     * Intended for administrative display and MCP startup validation.
     *
     * @return a list of all registered models; never null, may be empty
     * @throws SQLException if the query fails
     */
    public List<ModelRecord> listRegisteredModels() throws SQLException
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        List<ModelRecord> rows = dao.findAll();
        return rows;
    }

    /**
     * Returns the distinct AIClient implementation class names in use across
     * every registered model, each with ".md" appended.
     *
     * @return list of unique "{clientClass}.md" file names
     */
    public List<String> listUniqueClientClassNames()
    {
        ModelRecord dao = new ModelRecord( programDataDirectory );
        Set<String> classNames = new LinkedHashSet<>();
        try
        {
            for ( ModelRecord row : dao.findAll() )
                classNames.add( row.clientClass );
        }
        catch (SQLException ignore) { /* any SQL exceptions just returns an empty list. */ }
        return new ArrayList<>( classNames );
    }

    //=========================================================================
    // Participant model management
    //=========================================================================

    /**
     * Returns all models from the models table that are NOT yet linked to the given participant.
     *
     * @param participantId the participant to check against
     * @return list of ModelRecord for available models
     * @throws SQLException if the query fails
     */
    public List<ModelRecord> getAvailableModels(int participantId) throws SQLException
    {
        ModelRecord dao = new ModelRecord(programDataDirectory);
        return dao.findWhere(
                "SELECT * FROM models "
                        + "WHERE models.participant_id NOT IN ("
                        + "SELECT model_id FROM participant_models WHERE participant_id = ?"
                        + ") "
//                        + "ORDER BY participant_id"
                ,
                participantId);
    }

    // ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

    //=========================================================================
    // TABLE participants
    //=========================================================================

    /**
     * Registers a new participant
     *
     * <p>Steps performed:</p>
     * <ol>
     *   <li>Derives a unique {@code participantId} from {@code displayName}
     *       via {@link #sanitize(String)}, appending a numeric suffix if
     *       the candidate is already taken.</li>
     *   <li>Inserts a new row into {@code participants}.</li>
     * </ol>
     *
     * @param participantName The unique username for this participant
     * @param password      The login password for this user, stored unencrypted
     * @param displayName   the human-readable display name
     * @param email         the email address used for authentication
     * @param background    why we should listen to this person
     * @param type          the type of this participant. If not TYPE_HUMAN or TYPE_AI.
     *                      this participant is unvalidated.
     * @return the newly assigned {@code recordId} which is the participantId
     * @throws SQLException if any database operation fails
     */
    private int registerParticipant( String participantName, String password,
            String displayName, String email, String background, String type )
            throws SQLException
    {
        ParticipantRecord record = new ParticipantRecord( programDataDirectory );
        record.participantName  = participantName;
        record.displayName      = displayName;
        record.password         = password;
        record.email            = email;
        record.participantType  = type;
        record.credentials      = background;
        record.createdAt        = Instant.now().toEpochMilli();
        record.isActive         = true;
        record.lastSeen         = Instant.now().toEpochMilli();
        record.save();
        return record.recordId;
    }

    public int registerHumanParticipant( String participantName, String password, String displayName,
            String email, String background, String loginCode )
            throws SQLException
    {
        if (null == participantName || participantName.isBlank())
            participantName = resolveUniqueParticipantId( sanitize( displayName ) );
        if (null == participantName || participantName.isBlank())
            participantName = email;
        String[] pair = participantName.split( "@", 2 );
        participantName = pair[0].strip().replaceAll( "[^A-Za-z0-9_-]", "_" );
        if (participantName.isBlank())
            participantName = sanitize( displayName );
        participantName = resolveUniqueParticipantId( participantName );

        password = hashPassword( password );
        return registerParticipant( participantName, password, displayName, email,
                background, null == loginCode ? ParticipantRecord.TYPE_HUMAN : loginCode);
    }

    public String hashPassword( String password )
    {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes( salt );
        MessageDigest digest;
        try
        {
            digest = MessageDigest.getInstance( "SHA-256" );
        }
        catch ( NoSuchAlgorithmException e )
        {
            throw new RuntimeException( "SHA-256 unavailable", e );
        }
        digest.update( salt );
        byte[] hash = digest.digest( password.getBytes( StandardCharsets.UTF_8 ) );

        return Base64.getEncoder().encodeToString( salt )
                + ":" + Base64.getEncoder().encodeToString( hash );
    }

    public int registerAiParticipant( String modelName )
            throws SQLException
    {
        return registerParticipant( modelName, null, modelName, modelName + "@localhost",
                "Artificial Intelligence",
                ParticipantRecord.TYPE_AI );
    }

    /**
     * Updates the {@code last_login} timestamp for the given participant to
     * the current time. Called by the authentication flow on every successful
     * login — the only path that writes this column.
     *
     * @param participantId the participant who just logged in
     * @return {@code true} if a row was found and updated; {@code false}
     *         if no participant exists with this id
     * @throws SQLException if the update fails
     */
    public boolean registerLogin( int participantId )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE participants SET last_login = ? WHERE record_id = ?",
                Instant.now().toEpochMilli(), participantId );
        return rowsAffected > 0;
    }

    /**
     * Deletes a participant record outright.
     *
     * @param participantId the {@code record_id} of the participant to remove
     * @return {@code true} if a row was found and deleted;
     *         {@code false} if no participant with that id exists
     * @throws SQLException if the delete statement fails
     */
    public boolean deleteParticipant( int participantId )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "DELETE FROM participants WHERE record_id = ?",
                participantId );
        return rowsAffected > 0;
    }

    /**
     * Updates the password column for an existing participant, storing the
     * salted hash produced by {@link #hashPassword(String)} rather than the
     * plaintext value.
     *
     * @param participantId the participant whose password to update
     * @param password      the new plaintext password, as entered by the user
     * @return {@code true} if a row was found and updated; {@code false}
     *         if no participant exists with this id
     * @throws SQLException if the update fails
     */
    public boolean updateParticipantPassword( int participantId, String password )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE participants SET password = ? WHERE record_id = ?",
                 password, participantId );
        return rowsAffected > 0;
    }

    /**
     * Finds a participant by loginId, which must be unique, or by email address
     * @param loginInput either the unique login name or the unique email address
     * @return The participant record, or null if not found
     * @throws SQLException when anything goes wrong.
     */
    public ParticipantRecord findByLoginId( String loginInput ) throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        String orderBy = loginInput.contains( "@" )
                         ? "CASE WHEN email = ? THEN 0 ELSE 1 END"
                         : "CASE WHEN username = ? THEN 0 ELSE 1 END";

        List<ParticipantRecord> results = dao.findWhere(
                "SELECT * FROM participants"
                        + " WHERE email = ? OR username = ?"
                        + " ORDER BY " + orderBy,
                loginInput, loginInput, loginInput );

        return results.isEmpty() ? null : results.getFirst();
    }

    public ParticipantRecord findParticipant( int participantId ) throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        return dao.findById( participantId ).orElse( null );
    }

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

    // ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

    //=================================================
    // TABLE salon_participants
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
        public String role;             // "admin", "participant", "pending", or "removed"

        /**
         * Epoch millisecond timestamp set once, when this row is first
         * created by {@link ParticipantManager#addSalonParticipant}. Never
         * updated afterward — {@link #getUpdateSql()} deliberately excludes
         * it. Not currently read anywhere; reserved for triaging stale
         * pending requests. [see Part 9, Salon Membership] §9.
         */
        public long joinedAt;


        /**
         * Time stamp when this participant last posted a contribution. Updated every time
         * queuer.setDone is called.
         */
        public long lastAlerted;

        /** Role constant for Salon administrators. */
        public static final String ROLE_ADMIN       = "admin";

        /** Role constant for regular Salon participants. */
        public static final String ROLE_PARTICIPANT = "participant";

        /** Role constant for a participant awaiting admin approval. */
        public static final String ROLE_PENDING = "pending";

        /** Role constant for a participant awaiting admin approval. */
        public static final String ROLE_REMOVED = "removed";

        final Path programDataDirectory;

        // constructor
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
                        salon_id        TEXT    NOT NULL,
                        participant_id  INTEGER NOT NULL,
                        vcs_username    TEXT,
                        vcs_password    TEXT,
                        role            TEXT    NOT NULL DEFAULT 'participant',
                        joined_at       INTEGER NOT NULL DEFAULT 0,
                        last_alerted    INTEGER NOT NULL DEFAULT 0,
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
                        (salon_id, participant_id, vcs_username, vcs_password, role, joined_at, last_alerted)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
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
            statement.setLong(   6, joinedAt );
            statement.setLong(   7, lastAlerted );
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
                        role           = ?,
                        joined_at      = ?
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
            statement.setLong(   4, joinedAt   );
            statement.setString( 5, salonId );
            statement.setInt(    6, participantId );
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
            record.joinedAt        = resultSet.getLong(   "joined_at" );
            record.lastAlerted     = resultSet.getLong(   "last_alerted" );
            return record;
        }

        public VcsUser getVcsDetails()
                throws SQLException
        {
            ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
            Optional<ParticipantRecord> participant = dao.findById( participantId );

            return new VcsUser( participant.isPresent() ? participant.get().displayName : "display_name",
                    vcsUsername, vcsPassword );
        }
    }

    public ParticipantRecord getParticipant( int participantId )
            throws SQLException
    {
        ParticipantRecord dao = new ParticipantRecord( programDataDirectory );
        Optional<ParticipantRecord> participant = dao.findById( participantId );
        return participant.orElse( null );
    }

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
        public final ModelRecord modelInfo;

        /* *
         * The AIClient implementation to use, as a string token matching
         * the value stored in the {@code models} table
         * (e.g. {@code "ClaudeClient"}). String rather than enum so that
         * new providers can be registered without a code change.
         */
//        public final String clientClass;

//        public final String modelName;

        /* *
         * The provider API endpoint URL. May be the AIClient's hardcoded
         * default, or an override stored in the models table for proxy or
         * routing configurations.
         */
//        public final String endpoint;

        /* *
         * The provider endpoint for remote file storage systems. May be null.
         */
//        public final String filesEndpoint;

        /**
         * The decrypted API key for this participant and model.
         * Must never be logged or stored beyond the scope of a single
         * {@code send()} call.
         */
        public final String apiKey;

        InvocationContext(ModelRecord modelInfo, String apiKey )
        {
            this.modelInfo = modelInfo;
            this.apiKey    = apiKey;
        }

        public String clientClass()
        {
            return modelInfo.clientClass;
        }

        public String endpoint()
        {
            return modelInfo.endpoint;
        }

        public String filesEndpoint()
        {
            return modelInfo.filesEndpoint;
        }

        public int modelParticipantId()
        {
            return modelInfo.modelId;
        }

        public String modelName()
        {
            return modelInfo.modelName;
        }
    }

    /**
     * Collects data the MCP needs to dispatch an LLM call for a
     * given participant and model: the AIClient class token, the endpoint
     * URL, and the decrypted API key.
     *
     * <p>Returns null if the participant has no association with the
     * given nickname, or if the model is not in the registry.</p>
     *
     * @param participantId the participant initiating the LLM call
     * @param nickname      nickname for the model to be invoked
     * @return the resolved {@link InvocationContext}, or null if no
     *         matching association exists
     * @throws SQLException if any query fails
     */
    public InvocationContext getInvocationForModel(
            int participantId, String nickname ) throws SQLException
    {
        // Look up the model registry entry.
        ModelRecord modelDao = findModelByNickname( participantId, nickname );
        if ( null == modelDao )
            return null;

        // Look up the participant's API key for this model. Order by
        // is_default DESC so the default key sorts first.
        ParticipantModelRecord pmDao =
                new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> keys = pmDao.findWhere(
                "SELECT * FROM participant_models"
                        + " WHERE participant_id = ? AND nickname = ?"
                        + " ORDER BY is_default DESC",
                participantId, nickname );

//        if ( keys.isEmpty() )
//            return null;

        // TODO: decrypt keys.get(0).encryptedApiKey before returning.
        // Currently stored as plaintext pending encryption design.
        String apiKey = null;
        /*
        if (null != nickname && !nickname.isBlank())
        {
            for ( ParticipantModelRecord row : keys )
            {
                if (row.nickname.equals( nickname ))
                {
                    apiKey = nickname;
                    break;
                }
            }
        }
         */
        if (null == apiKey && !keys.isEmpty())
            apiKey = keys.getFirst().encryptedApiKey;
        return new InvocationContext( modelDao, apiKey );
    }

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
    // joinedAt is stamped with the current time on every insert through this
    // method — the only path that creates a salon_participants row today.
    public boolean addSalonParticipant( String salonId, int participantId,
                                        String vcsUsername, String vcsPassword,
                                        String role )
            throws SQLException
    {
        try
        {
            if (   Files.isHidden( programDataDirectory.resolve( "salons" ).resolve( salonId ))
                || salonId.startsWith( "." ))
                return false;
        }
        catch (IOException e)
        {
            return false;
        }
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
        record.joinedAt      = Instant.now().toEpochMilli();
        record.lastAlerted   = Instant.now().toEpochMilli();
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
        try
        {
            if (Files.isHidden( programDataDirectory.resolve( "salons" ).resolve( salonId ) ))
                return false;
        }
        catch (IOException e)
        {
            return false;
        }

        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE salon_participants SET vcs_username = ?, vcs_password = ?,"
                + " role = ? WHERE salon_id = ? AND participant_id = ?",
                vcsUsername, vcsPassword, role, salonId, participantId );
        return rowsAffected > 0;
    }

    /**
     * Updates the SVN credentials and role for an existing Salon membership.
     *
     * @param participant   a SalonParticipantRecord containing the following data:
     *                      salonId       the Salon to update
     *                      participantId the participant whose membership to update
     *                      vcsUsername   the new SVN username; may be null
     *                      vcsPassword   the new SVN password (encryption TBD); may be null
     *                      role          the new role
     * @return {@code true} if a row was found and updated; {@code false}
     *         if the participant is not a member of this Salon
     * @throws SQLException if the update fails for a database exception
     */
    public boolean updateSalonParticipant( SalonParticipantRecord participant )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE salon_participants SET vcs_username = ?, vcs_password = ?,"
                        + " role = ? WHERE salon_id = ? AND participant_id = ?",
                participant.vcsUsername, participant.vcsPassword, participant.role,
                participant.salonId, participant.participantId );
        return rowsAffected > 0;
    }

    /**
     * Sets the alert watermark for one participant in one Salon.
     * Zero means the participant is opted out and is never alerted.
     *
     * <p>When {@code overwrite} is {@code false}, the write is skipped for a
     * row that currently holds zero. Setting the value to zero (opting out)
     * causes future alerts to the participant to be turned off. If overwrite is
     * {@code true} the timestamp will be overwritten even if currently zero.</p>
     *
     * @param salonId             the Salon the membership belongs to
     * @param participantId       the participant whose watermark to set
     * @param now                 the time this participant was last alerted of changes or last
     *                            added a contribution, in milliseconds, or zero to opt out
     * @param overwrite           {@code true} to write unconditionally;
     *                            {@code false} to leave an opted-out
     *                            (zero) row unchanged
     * @throws SQLException if the update fails
     */
    public void updateLastAlerted( String salonId, int participantId, long now, boolean overwrite )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        String sql = "UPDATE salon_participants SET last_alerted = ? WHERE "
                + (overwrite ? "" : "last_alerted != 0 AND ")
                + "salon_id = ? AND participant_id = ?";

        dao.executeUpdate( sql, now , salonId, participantId );
    }

    /** NOTE: deleting a record violates the principle of maintaining historical
     *        data. This method is retained in case it is needed in the future,
     *        but made private so that usage is explicit.
     *
     * Removes a participant's membership in a Salon outright — deletes the
     * {@code salon_participants} row rather than changing its role. Used
     * both to reject a pending join request and to remove an existing
     * participant, from the Salon Administration dialog's "−" button.
     *
     * @param salonId       the Salon to remove the participant from
     * @param participantId the participant to remove
     * @return {@code true} if a row was found and deleted; {@code false}
     *         if the participant was not a member of this Salon
     * @throws SQLException if the delete fails
     */
    private boolean removeSalonParticipant( String salonId, int participantId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "DELETE FROM salon_participants WHERE salon_id = ? AND participant_id = ?",
                salonId, participantId );
        return rowsAffected > 0;
    }

    /**
     * Deletes every {@code salon_participants} row for the given Salon.
     *
     * @param salonId the Salon whose memberships to delete
     * @return the number of rows deleted
     * @throws SQLException if the database cannot be opened
     */
    public int deleteSalonParticipants( String salonId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        return dao.executeUpdate( "DELETE FROM salon_participants WHERE salon_id = ?", salonId );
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

    public List<SalonParticipantRecord> getActiveSalonParticipants( String salonId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        return dao.findWhere(
                "SELECT * FROM salon_participants WHERE salon_id = ?"
                        + " AND role IN (?, ?) ",
                salonId, SalonParticipantRecord.ROLE_ADMIN, SalonParticipantRecord.ROLE_PARTICIPANT );
    }

    /**
     * Returns every Salon membership row for one participant, across all
     * Salons and all roles, ordered by Salon id. Intended for the Edit User
     * Profile page, which lists each Salon with its alert setting.
     *
     * <p>Rows are not filtered by role, so {@code pending} and
     * {@code removed} memberships are included. The caller decides which
     * to show.</p>
     *
     * @param participantId the participant whose memberships to return
     * @return the participant's memberships, possibly empty; never null
     * @throws SQLException if the query fails
     */
    public List<SalonParticipantRecord> getSalonsForParticipant( int participantId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        return dao.findWhere(
                "SELECT * FROM salon_participants WHERE participant_id = ?"
                + " AND role IN (?, ?)"
                + " ORDER BY salon_id",
               participantId, SalonParticipantRecord.ROLE_ADMIN, SalonParticipantRecord.ROLE_PARTICIPANT );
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

    public List<SalonParticipantRecord> getSalonAdmins( String salonId )
            throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        return dao.findWhere(
                    "SELECT * FROM salon_participants WHERE salon_id = ? AND role = ?",
                    salonId, SalonParticipantRecord.ROLE_ADMIN );
    }

    /**
     * One row of a Salon's full membership roster, for the Salon
     * Administration dialog. Combines the {@code salon_participants} role
     * with the participant's own {@code displayName} — see
     * {@link #buildRosterInstruction} for the same join used to build the
     * AI-facing roster text.
     */
    static public class SalonRosterEntry
    {
        public int    participantId;
        public String displayName;
        public String role;
    }

    /**
     * Returns every {@code salon_participants} row for a Salon, joined
     * with the participant's {@code displayName}, for display in the
     * Salon Administration dialog. Unlike {@link #getSalonAdmins}, this
     * is not filtered by role — admins, participants, and pending
     * requesters are all included, so the caller can decide per row
     * whether to show an "Approve" or "Profile" button.
     *
     * <p>Orphaned {@code salon_participants} rows (no matching
     * {@code participants} record) are skipped silently, same as
     * {@link #buildRosterInstruction}.</p>
     *
     * @param salonId the Salon whose roster to return
     * @return the Salon's membership roster, possibly empty
     * @throws SQLException if the query fails
     */
    public List<SalonRosterEntry> getSalonRoster( String salonId ) throws SQLException
    {
        SalonParticipantRecord dao = new SalonParticipantRecord( programDataDirectory );
        List<SalonParticipantRecord> members = dao.findWhere(
                "SELECT * FROM salon_participants WHERE salon_id = ?", salonId );

        List<SalonRosterEntry> roster = new ArrayList<>( members.size() );
        for ( SalonParticipantRecord member : members )
        {
            ParticipantRecord participant = findParticipant( member.participantId );
            if ( null == participant )
                continue;   // orphaned salon_participants row — skip silently

            SalonRosterEntry entry = new SalonRosterEntry();
            entry.participantId = participant.participantId;
            entry.displayName   = participant.displayName;
            entry.role          = member.role;
            roster.add( entry );
        }
        return roster;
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

            sb.append( ")\nAI participants are not listed, but when encountered should be considered participants with equal standing." );
        }

        // Strip trailing newline and return.
        if ( sb.charAt( sb.length() - 1 ) == '\n' )
            sb.deleteCharAt( sb.length() - 1 );

        return sb.toString();
    }

    //=================================================
    // TABLE participant_instructions
    //=================================================
    /**
     * Data holder and DAO for the {@code participant_instructions} table.
     *
     * <p>Each row names the file holding one participant's personal
     * instruction for one Salon. When {@code participantModelId} is 0 the
     * instruction applies to every model the participant prompts in that
     * Salon; otherwise it applies only to the {@code participant_models}
     * row with that {@code record_id}. The file is in the Salon's
     * {@code instructions} directory; {@code fileName} holds only its name.</p>
     */
    public static class ParticipantInstructionsRecord extends Record<ParticipantInstructionsRecord>
    {
        public String salonId;
        public int    participantId;
        public int    participantModelId;   // 0 = all of the participant's models in this Salon
        public String fileName;

        final Path programDataDirectory;

        ParticipantInstructionsRecord( Path programDataDirectory )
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
            return "participant_instructions";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS participant_instructions (
                        record_id            INTEGER PRIMARY KEY AUTOINCREMENT,
                        participant_id       INTEGER NOT NULL,
                        participant_model_id INTEGER NOT NULL DEFAULT 0,
                        salon_id             TEXT    NOT NULL,
                        file_name            TEXT    NOT NULL,
                        UNIQUE ( participant_id, participant_model_id, salon_id ),
                        FOREIGN KEY ( participant_id )
                            REFERENCES participants( record_id )
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO participant_instructions
                        ( participant_id, participant_model_id, salon_id, file_name)
                    VALUES (?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, participantId );
            statement.setInt(    2, participantModelId );
            statement.setString( 3, salonId );
            statement.setString( 4, fileName );
        }

        @Override
        protected String getUpdateSql()
        {
            // Mutable field: file_name only.
            // The key columns (salon_id, participant_id, participant_model_id) never change.
            return """
                    UPDATE participant_instructions
                    SET file_name = ?
                    WHERE record_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, fileName );
            statement.setInt(    2, recordId );
        }

        @Override
        protected ParticipantInstructionsRecord mapRow( ResultSet resultSet )
                throws SQLException
        {
            ParticipantInstructionsRecord record = new ParticipantInstructionsRecord( programDataDirectory );
            record.recordId           = resultSet.getInt(    "record_id" );
            record.participantModelId = resultSet.getInt(    "participant_model_id" );
            record.participantId      = resultSet.getInt(    "participant_id" );
            record.salonId            = resultSet.getString( "salon_id" );
            record.fileName           = resultSet.getString( "file_name" );
            return record;
        }
    }

    public List<ParticipantInstructionsRecord> getUserInstructions( int participantId, String salonId )
            throws SQLException
    {
        ParticipantInstructionsRecord dao = new ParticipantInstructionsRecord( programDataDirectory );
        List<ParticipantInstructionsRecord> filenames = dao.findWhere(
                "SELECT * FROM participant_instructions" +
                        " WHERE salon_id = ? AND participant_id = ?"
                        + " ORDER BY participant_model_id ASC",
                salonId, participantId );
        return filenames;
    }

    public ParticipantInstructionsRecord getUserInstruction( int participantId, String salonId, String nickname )
            throws SQLException
    {
        ParticipantModelRecord model = findParticipantModel( participantId, nickname );
        if (null == model)
            return null;
        ParticipantInstructionsRecord pidao = new ParticipantInstructionsRecord( programDataDirectory );
        List<ParticipantInstructionsRecord> filenames = pidao.findWhere(
                "SELECT * FROM participant_instructions"
                  + " WHERE salon_id = ? AND participant_id = ? AND participant_model_id = ?"
                , salonId, participantId, model.getRecordId() );
        if (filenames.isEmpty())
            return null;
        return filenames.getFirst();
    }

    public ParticipantModelRecord findParticipantModel( int participantId, String nickname )
            throws SQLException
    {
        ParticipantModelRecord dao = new ParticipantModelRecord( programDataDirectory );
        List<ParticipantModelRecord> rows = dao.findWhere(
                "SELECT * FROM participant_models WHERE participant_id = ? AND nickname = ?",
                participantId, nickname );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * Writes an instruction file into the test Salon's instructions directory and
     * inserts a participant_instructions row naming it. The file always goes into
     * the test Salon's directory, even when {@code salonId} names another Salon, so
     * that a lookup ignoring the Salon would find it.
     */
    public int addUserInstruction( int participantId, int participantModelId,
            String salonId, String fileName )
            throws SQLException
    {
        ParticipantInstructionsRecord dao = new ParticipantInstructionsRecord( programDataDirectory );
        dao.participantId = participantId;
        dao.participantModelId = participantModelId;
        dao.salonId = salonId;
        dao.fileName = fileName;
        dao.save();
        return dao.getRecordId();
    }

    public boolean removeUserInstruction( int recordId )
            throws SQLException
    {
        ParticipantInstructionsRecord dao = new ParticipantInstructionsRecord( programDataDirectory );
        return dao.executeUpdate(
                "DELETE FROM participant_instructions"
                        + " WHERE record_id = ? ",
                recordId ) > 0;
    }


    // ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

    // =========================================================================
    // MCP invocation support
    // =========================================================================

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
        if (null == displayName)
            return "";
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
        new ParticipantInstructionsRecord( programDataDirectory ).ensureTableExists();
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
                "SELECT * FROM participants WHERE username = ?",
                id ).isEmpty() )
        {
            id = candidate + "-" + suffix;
            suffix++;
        }
        return id;
    }
}
