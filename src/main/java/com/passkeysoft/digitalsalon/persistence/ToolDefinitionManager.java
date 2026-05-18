package com.passkeysoft.digitalsalon.persistence;

import com.passkeysoft.digitalsalon.dto.ToolDefinition;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Manages all tool definition persistence for the Digital Salon.
 *
 * <p>Owns two tables, both in {@code tool.db} in the program data directory:</p>
 * <ul>
 *   <li>{@code tools} — the registry of named tools with their descriptions
 *       and enabled/disabled status.</li>
 *   <li>{@code tool_parameters} — the normalized parameter descriptors for
 *       each tool, one row per parameter.</li>
 * </ul>
 *
 * <p>This class is the sole entry point for all tool definition operations.
 * It is consumed by {@code MasterControlProgram}, which passes the enabled
 * tool list to {@link com.passkeysoft.digitalsalon.dto.GenerationConfig.Builder}
 * before each LLM invocation. It is also consumed by the UI (e.g. Tron) for
 * administrative management of tool definitions.</p>
 *
 * <p>Tool definitions are stored normalized — no JSON is written to or parsed
 * from the database. Each parameter is a discrete row in {@code tool_parameters}.
 * A complete {@link ToolDefinition} is reconstructed by joining the two tables
 * on {@code tool_name}.</p>
 *
 * <p>All database connections are opened per-operation and closed immediately,
 * consistent with the convention established in {@link Record}.</p>
 */
public class ToolDefinitionManager
{
    // =========================================================================
    // Inner record classes — package-private.
    // =========================================================================

    /**
     * Data holder and DAO for the {@code tools} table.
     * Each row represents one named tool available to the LLM.
     */
    static class ToolRecord extends Record<ToolRecord>
    {
        public String  name;
        public String  description;
        public boolean isEnabled;

        final Path programDataDirectory;

        ToolRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

        @Override
        protected Path getDatabasePath()
        {
            return programDataDirectory.resolve( "tool.db" );
        }

        @Override
        protected String getTableName()
        {
            return "tools";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS tools (
                        record_id   INTEGER PRIMARY KEY AUTOINCREMENT,
                        name        TEXT    NOT NULL UNIQUE,
                        description TEXT    NOT NULL,
                        is_enabled  INTEGER NOT NULL DEFAULT 1
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO tools (name, description, is_enabled)
                    VALUES (?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, name );
            statement.setString( 2, description );
            statement.setInt(    3, isEnabled ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE tools
                    SET description = ?,
                        is_enabled  = ?
                    WHERE record_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, description );
            statement.setInt(    2, isEnabled ? 1 : 0 );
            statement.setInt(    3, recordId );
        }

        @Override
        protected ToolRecord mapRow( ResultSet resultSet ) throws SQLException
        {
            ToolRecord record   = new ToolRecord( programDataDirectory );
            record.recordId     = resultSet.getInt(    "record_id" );
            record.name         = resultSet.getString( "name" );
            record.description  = resultSet.getString( "description" );
            record.isEnabled    = resultSet.getInt(    "is_enabled" ) == 1;
            return record;
        }
    }

    /**
     * Data holder and DAO for the {@code tool_parameters} table.
     * Each row represents one parameter accepted by a named tool.
     *
     * <p>The {@code tool_name} column is a logical foreign key to
     * {@code tools.name}, enforced at the application layer by
     * {@link ToolDefinitionManager} before any insert.</p>
     */
    static class ToolParameterRecord extends Record<ToolParameterRecord>
    {
        public String  toolName;
        public String  paramName;
        public String  paramType;
        public String  description;
        public boolean isRequired;

        final Path programDataDirectory;

        ToolParameterRecord( Path programDataDirectory )
        {
            this.programDataDirectory = programDataDirectory;
        }

        @Override
        protected Path getDatabasePath()
        {
            return programDataDirectory.resolve( "tool.db" );
        }

        @Override
        protected String getTableName()
        {
            return "tool_parameters";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS tool_parameters (
                        record_id   INTEGER PRIMARY KEY AUTOINCREMENT,
                        tool_name   TEXT    NOT NULL,
                        param_name  TEXT    NOT NULL,
                        param_type  TEXT    NOT NULL,
                        description TEXT    NOT NULL,
                        is_required INTEGER NOT NULL DEFAULT 0
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO tool_parameters
                        (tool_name, param_name, param_type, description, is_required)
                    VALUES (?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, toolName );
            statement.setString( 2, paramName );
            statement.setString( 3, paramType );
            statement.setString( 4, description );
            statement.setInt(    5, isRequired ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE tool_parameters
                    SET param_type  = ?,
                        description = ?,
                        is_required = ?
                    WHERE record_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, paramType );
            statement.setString( 2, description );
            statement.setInt(    3, isRequired ? 1 : 0 );
            statement.setInt(    4, recordId );
        }

        @Override
        protected ToolParameterRecord mapRow( ResultSet resultSet )
                throws SQLException
        {
            ToolParameterRecord record = new ToolParameterRecord( programDataDirectory );
            record.recordId    = resultSet.getInt(    "record_id" );
            record.toolName    = resultSet.getString( "tool_name" );
            record.paramName   = resultSet.getString( "param_name" );
            record.paramType   = resultSet.getString( "param_type" );
            record.description = resultSet.getString( "description" );
            record.isRequired  = resultSet.getInt(    "is_required" ) == 1;
            return record;
        }
    }


    // =========================================================================
    // Instance fields
    // =========================================================================

    /**
     * Absolute path to the program data directory. {@code tool.db} is
     * located here and contains both managed tables.
     */
    private final Path programDataDirectory;


    // =========================================================================
    // Constructor
    // =========================================================================

    /**
     * Constructs a ToolDefinitionManager rooted at the given program data
     * directory. Creates {@code tool.db} and both tables ({@code tools},
     * {@code tool_parameters}) if they do not already exist. Safe to call
     * on every startup.
     *
     * @param programDataDirectory absolute path to the program data directory
     * @throws SQLException if table creation fails
     */
    public ToolDefinitionManager( Path programDataDirectory ) throws SQLException
    {
        this.programDataDirectory = programDataDirectory;
        new ToolRecord( programDataDirectory ).ensureTableExists();
        new ToolParameterRecord( programDataDirectory ).ensureTableExists();
    }


    // =========================================================================
    // Write operations — for UI and administrative callers
    // =========================================================================

    /**
     * Adds a new tool definition to the registry.
     *
     * <p>If a tool with the given name already exists, no insert is
     * performed and {@code 0} is returned. To update an existing tool,
     * use {@link #updateTool(ToolDefinition)}.</p>
     *
     * @param tool the ToolDefinition to persist
     * @return the new {@code record_id} on success, or {@code 0} if a
     *         tool with that name already exists
     * @throws SQLException if the insert fails
     */
    public int addTool( ToolDefinition tool ) throws SQLException
    {
        if ( toolExists( tool.name ) )
            return 0;

        ToolRecord record   = new ToolRecord( programDataDirectory );
        record.name         = tool.name;
        record.description  = tool.description;
        record.isEnabled    = true;
        record.save();

        insertParameters( tool );
        return record.recordId;
    }

    /**
     * Updates the description and parameters of an existing tool.
     *
     * <p>All existing parameter rows for this tool are deleted and
     * re-inserted from the supplied {@link ToolDefinition}. The tool's
     * enabled/disabled status is not changed by this operation.</p>
     *
     * <p>If no tool with the given name exists, no update is performed
     * and {@code false} is returned.</p>
     *
     * @param tool the ToolDefinition carrying the updated values
     * @return {@code true} if the tool was found and updated;
     *         {@code false} if no tool with that name exists
     * @throws SQLException if any database operation fails
     */
    public boolean updateTool( ToolDefinition tool ) throws SQLException
    {
        ToolRecord dao    = new ToolRecord( programDataDirectory );
        List<ToolRecord> rows = dao.findWhere(
                "SELECT * FROM tools WHERE name = ?", tool.name );
        if ( rows.isEmpty() )
            return false;

        ToolRecord existing = rows.getFirst();
        existing.description = tool.description;
        existing.save();

        // Replace all parameter rows for this tool.
        ToolParameterRecord paramDao = new ToolParameterRecord( programDataDirectory );
        paramDao.executeUpdate(
                "DELETE FROM tool_parameters WHERE tool_name = ?", tool.name );
        insertParameters( tool );
        return true;
    }

    /**
     * Removes a tool and all its parameter rows from the registry.
     *
     * <p>If no tool with the given name exists, this method returns
     * silently.</p>
     *
     * @param name the tool name to remove
     * @throws SQLException if any database operation fails
     */
    public void removeTool( String name ) throws SQLException
    {
        ToolParameterRecord paramDao = new ToolParameterRecord( programDataDirectory );
        paramDao.executeUpdate(
                "DELETE FROM tool_parameters WHERE tool_name = ?", name );

        ToolRecord toolDao = new ToolRecord( programDataDirectory );
        toolDao.executeUpdate(
                "DELETE FROM tools WHERE name = ?", name );
    }

    /**
     * Enables or disables a tool by name.
     *
     * <p>Disabled tools are not included in the list returned by
     * {@link #getEnabledTools()} and will not be offered to the LLM.</p>
     *
     * <p>If no tool with the given name exists, this method returns
     * {@code false} silently.</p>
     *
     * @param name      the tool name to enable or disable
     * @param isEnabled {@code true} to enable; {@code false} to disable
     * @return {@code true} if the tool was found and updated;
     *         {@code false} if no tool with that name exists
     * @throws SQLException if the update fails
     */
    public boolean setEnabled( String name, boolean isEnabled ) throws SQLException
    {
        ToolRecord dao = new ToolRecord( programDataDirectory );
        int rowsAffected = dao.executeUpdate(
                "UPDATE tools SET is_enabled = ? WHERE name = ?",
                isEnabled ? 1 : 0, name );
        return rowsAffected > 0;
    }


    // =========================================================================
    // Read operations — for MCP and UI callers
    // =========================================================================

    /**
     * Returns all enabled tool definitions, fully hydrated with their
     * parameter descriptors. Called by the MCP before each LLM invocation
     * to populate {@link com.passkeysoft.digitalsalon.dto.GenerationConfig}.
     *
     * @return a List of enabled ToolDefinitions; never null, may be empty
     * @throws SQLException if any query fails
     */
    public List<ToolDefinition> getEnabledTools() throws SQLException
    {
        return getTools( true );
    }

    /**
     * Returns all tool definitions regardless of enabled status, fully
     * hydrated with their parameter descriptors. Intended for administrative
     * display in the UI.
     *
     * @return a List of all ToolDefinitions; never null, may be empty
     * @throws SQLException if any query fails
     */
    public List<ToolDefinition> getAllTools() throws SQLException
    {
        return getTools( false );
    }

    /**
     * Returns {@code true} if a tool with the given name exists in the
     * registry, regardless of enabled status.
     *
     * @param name the tool name to check
     * @return {@code true} if the tool is registered
     * @throws SQLException if the query fails
     */
    public boolean toolExists( String name ) throws SQLException
    {
        ToolRecord dao = new ToolRecord( programDataDirectory );
        return !dao.findWhere(
                "SELECT * FROM tools WHERE name = ?", name ).isEmpty();
    }


    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * Retrieves tool definitions from the database, optionally filtering
     * to enabled tools only. Each tool is fully hydrated with its parameter
     * descriptors by a second query against {@code tool_parameters}.
     *
     * @param enabledOnly if {@code true}, only enabled tools are returned
     * @return a fully hydrated List of ToolDefinitions
     * @throws SQLException if any query fails
     */
    private List<ToolDefinition> getTools( boolean enabledOnly ) throws SQLException
    {
        ToolRecord toolDao = new ToolRecord( programDataDirectory );
        List<ToolRecord> toolRows = enabledOnly
                ? toolDao.findWhere( "SELECT * FROM tools WHERE is_enabled = 1" )
                : toolDao.findAll();

        List<ToolDefinition> result = new ArrayList<>( toolRows.size() );
        for ( ToolRecord toolRow : toolRows )
        {
            result.add( hydrateToolDefinition( toolRow ) );
        }
        return result;
    }

    /**
     * Reconstructs a {@link ToolDefinition} from a {@link ToolRecord} by
     * fetching its parameter rows and building the {@link ToolDefinition.InputSchema}.
     *
     * @param toolRow the ToolRecord to hydrate
     * @return a fully constructed ToolDefinition
     * @throws SQLException if the parameter query fails
     */
    private ToolDefinition hydrateToolDefinition( ToolRecord toolRow )
            throws SQLException
    {
        ToolParameterRecord paramDao = new ToolParameterRecord( programDataDirectory );
        List<ToolParameterRecord> paramRows = paramDao.findWhere(
                "SELECT * FROM tool_parameters WHERE tool_name = ?", toolRow.name );

        Map<String, ToolDefinition.InputSchema.ParameterDescriptor> properties
                = new HashMap<>();
        List<String> required = new ArrayList<>();

        for ( ToolParameterRecord paramRow : paramRows )
        {
            properties.put( paramRow.paramName,
                    new ToolDefinition.InputSchema.ParameterDescriptor(
                            paramRow.paramType,
                            paramRow.description ) );
            if ( paramRow.isRequired )
                required.add( paramRow.paramName );
        }

        ToolDefinition.InputSchema schema = new ToolDefinition.InputSchema(
                "object",
                properties,
                required.isEmpty() ? null : required );

        return new ToolDefinition( toolRow.name, toolRow.description, schema );
    }

    /**
     * Inserts all parameter rows for the given {@link ToolDefinition}.
     * Called by {@link #addTool} and {@link #updateTool}.
     *
     * @param tool the ToolDefinition whose parameters are to be inserted
     * @throws SQLException if any insert fails
     */
    private void insertParameters( ToolDefinition tool ) throws SQLException
    {
        if ( null == tool.arguments || null == tool.arguments.parameters )
            return;

        for ( Map.Entry<String, ToolDefinition.InputSchema.ParameterDescriptor>
                entry : tool.arguments.parameters.entrySet() )
        {
            ToolParameterRecord param = new ToolParameterRecord( programDataDirectory );
            param.toolName    = tool.name;
            param.paramName   = entry.getKey();
            param.paramType   = entry.getValue().type;
            param.description = entry.getValue().description;
            param.isRequired  = null != tool.arguments.required
                    && tool.arguments.required.contains( entry.getKey() );
            param.save();
        }
    }
}
