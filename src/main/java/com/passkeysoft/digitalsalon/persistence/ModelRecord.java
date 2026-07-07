package com.passkeysoft.digitalsalon.persistence;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Data holder and DAO for the {@code models} table.
 * Stores the registry of known LLM providers and the AIClient
 * implementation class name and endpoint URL for each model.
 */
public class ModelRecord extends Record<ModelRecord>
{
    public int modelId;     // defined to be identical to the record_id of the corresponding participant
    public String modelName;
    public String clientClass;     // fully-qualified class name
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
    
    protected String getPrimaryKeyColumn()
    {
        return "participant_id";
    }
    
    @Override
    protected String getCreateTableSql()
    {
        return """
                    CREATE TABLE IF NOT EXISTS models (
                        participant_id INTEGER PRIMARY KEY REFERENCES participants( record_id ),
                        model_name   TEXT    NOT NULL UNIQUE,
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
            INSERT INTO models (participant_id, model_name, client_class, endpoint, files_endpoint)
            VALUES (?, ?, ?, ?, ?)
            """;
    }
    
    @Override
    protected void hydrateInsertStatement( PreparedStatement statement )
            throws SQLException
    {
        statement.setInt(    1, modelId );
        statement.setString( 2, modelName );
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
                        model_name     = ?,
                        client_class = ?,
                        endpoint     = ?,
                        files_endpoint = ?
                    WHERE participant_id   = ?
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
        statement.setInt( 1, modelId );
        statement.setString( 2, modelName );
        statement.setString( 3, clientClass );
        statement.setString( 4, endpoint );
        statement.setString( 5, filesEndpoint );
        statement.setInt( 6, modelId );
    }
    
    @Override
    protected ModelRecord mapRow( ResultSet resultSet ) throws SQLException
    {
        ModelRecord record  = new ModelRecord( programDataDirectory );
        record.modelId      = resultSet.getInt( "participant_id" );
        record.modelName    = resultSet.getString( "model_name" );
        record.clientClass  = resultSet.getString( "client_class" );
        record.endpoint     = resultSet.getString( "endpoint" );
        record.filesEndpoint = resultSet.getString( "files_endpoint" );
        return record;
    }
}
