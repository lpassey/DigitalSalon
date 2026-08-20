package com.passkeysoft.digitalsalon.persistence;

import com.passkeysoft.digitalsalon.dto.ToolDefinition;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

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
     * Data holder and DAO for the {@code tool_classes} table.
     * Each row represents one registered tool class.
     */
    public static class ToolClassRecord extends Record<ToolClassRecord>
    {
        public String className;
        public String displayName;
        public String description;
        public String sandbox;

        final Path programDataDirectory;

        public ToolClassRecord( Path programDataDirectory )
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
            return "tool_classes";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS tool_classes (
                        record_id    INTEGER PRIMARY KEY AUTOINCREMENT,
                        class_name   TEXT    NOT NULL UNIQUE,
                        display_name TEXT    NOT NULL,
                        description  TEXT    NOT NULL,
                        sandbox      TEXT
                    )
                    """;
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO tool_classes (class_name, display_name, description, sandbox)
                    VALUES (?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, className );
            statement.setString( 2, displayName );
            statement.setString( 3, description );
            statement.setString( 4, sandbox );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE tool_classes
                    SET display_name = ?,
                        description  = ?,
                        sandbox      = ?
                    WHERE record_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setString( 1, displayName );
            statement.setString( 2, description );
            statement.setString( 3, sandbox );
            statement.setInt(    4, recordId );
        }

        @Override
        protected ToolClassRecord mapRow( ResultSet resultSet ) throws SQLException
        {
            ToolClassRecord record = new ToolClassRecord( programDataDirectory );
            record.recordId        = resultSet.getInt(    "record_id" );
            record.className       = resultSet.getString( "class_name" );
            record.displayName     = resultSet.getString( "display_name" );
            record.description     = resultSet.getString( "description" );
            record.sandbox         = resultSet.getString( "sandbox" );
            return record;
        }
    }

    //==================================================
    
    /**
     * Data holder and DAO for the {@code tool_definitions} table.
     * Each row represents one named tool available to the LLM.
     */
    public static class ToolRecord extends Record<ToolRecord>
    {
        //     protected int recordId = -1;
        public int     classId;
        public String  name;
        public String  description;
        public String  inputSchema;
        public String  outputSchema;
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
            return "tool_definitions";
        }

        @Override
        protected String getCreateTableSql()
        {
            return """
                    CREATE TABLE IF NOT EXISTS tool_definitions (
                    record_id     INTEGER PRIMARY KEY AUTOINCREMENT,
                    class_id      INTEGER NOT NULL,
                    tool_name     TEXT    NOT NULL UNIQUE,
                    description   TEXT    NOT NULL,
                    input_schema  TEXT    NOT NULL,
                        output_schema TEXT,
                    is_enabled    INTEGER NOT NULL DEFAULT 1,
                        FOREIGN KEY ( class_id ) REFERENCES tool_classes( record_id )
                )
""";
        }

        @Override
        protected String getInsertSql()
        {
            return """
                    INSERT INTO tool_definitions
                        (class_id, tool_name, description, input_schema, output_schema, is_enabled)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """;
        }

        @Override
        protected void hydrateInsertStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt( 1, classId );
            statement.setString( 2, name );
            statement.setString( 3, description );
            statement.setString( 4, inputSchema );
            statement.setString( 5, outputSchema );
            statement.setInt(    6, isEnabled ? 1 : 0 );
        }

        @Override
        protected String getUpdateSql()
        {
            return """
                    UPDATE tool_definitions
                    SET class_id     = ?,
                        description  = ?,
                        input_schema = ?,
                        output_schema = ?,
                        is_enabled  = ?
                    WHERE record_id = ?
                    """;
        }

        @Override
        protected void hydrateUpdateStatement( PreparedStatement statement )
                throws SQLException
        {
            statement.setInt(    1, classId );
            statement.setString( 2, description );
            statement.setString( 3, inputSchema );
            statement.setString( 4, outputSchema );
            statement.setInt(    5, isEnabled ? 1 : 0 );
            statement.setInt(    6, recordId );
        }

        @Override
        protected ToolRecord mapRow( ResultSet resultSet ) throws SQLException
        {
            ToolRecord record   = new ToolRecord( programDataDirectory );
            record.recordId     = resultSet.getInt(    "record_id" );
            record.classId      = resultSet.getInt( "class_id" );
            record.name         = resultSet.getString( "tool_name" );
            record.description  = resultSet.getString( "description" );
            record.inputSchema  = resultSet.getString( "input_schema" );
            record.outputSchema  = resultSet.getString( "output_schema" );
            record.isEnabled    = resultSet.getInt(    "is_enabled" ) == 1;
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
     * directory. Creates {@code tool.db} and both tables
     * ({@code tool_classes}, {@code tool_definitions}) if they do not
     * already exist. Safe to call on every startup.
     *
     * @param programDataDirectory absolute path to the program data directory
     * @throws SQLException if table creation fails
     */
    public ToolDefinitionManager( Path programDataDirectory ) throws SQLException
    {
        this.programDataDirectory = programDataDirectory;
        new ToolRecord( programDataDirectory ).ensureTableExists();
        new ToolClassRecord( programDataDirectory ).ensureTableExists();
    }


    // =========================================================================
    // Write operations — tool classes
    // =========================================================================
    
    /**
     * Adds or updates a tool class by name.
     *
     * <p>Unlike {@link #addToolDefinition}, this is an upsert, not an
     * insert-only operation: re-running registration for a class that is
     * already known updates its display name, description, and sandbox
     * in place rather than failing. This matches the earlier decision
     * that re-registration should overwrite what is there for that
     * class, not require it to be removed first.</p>
     *
     * @param className   the tool class's fully qualified Java class name
     * @param displayName the class's display name, from {@code getDisplayName()}
     * @param description the class's description, from {@code getDescription()}
     * @param sandbox     the sandbox string this class's tools execute
     *                    against; may be {@code null}
     * @return the new or updated ToolClassRecord, with {@code recordId} set
     * @throws SQLException if any database operation fails
     */
    public ToolClassRecord addToolClass( String className, String displayName,
                                          String description, String sandbox )
            throws SQLException
    {
        ToolClassRecord dao = new ToolClassRecord( programDataDirectory );
        List<ToolClassRecord> rows = dao.findWhere(
                "SELECT * FROM tool_classes WHERE class_name = ?", className );

        ToolClassRecord record = rows.isEmpty()
                ? new ToolClassRecord( programDataDirectory )
                : rows.getFirst();

        record.className   = className;
        record.displayName = displayName;
        record.description = description;
        record.sandbox      = sandbox;
        record.save();

        return record;
    }
    
    /**
     * Retrieves a tool class record by its {@code record_id}.
     *
     * @param classId the {@code record_id} of the tool class to retrieve
     * @return the ToolClassRecord, or {@code null} if no class with that
     *         id exists
     * @throws SQLException if the query fails
     */
    public ToolClassRecord getClassRecord( int classId ) throws SQLException
    {
        ToolClassRecord dao = new ToolClassRecord( programDataDirectory );
        List<ToolClassRecord> rows = dao.findWhere(
                "SELECT * FROM tool_classes WHERE record_id = ?", classId );

        return rows.isEmpty() ? null : rows.getFirst();
    }
    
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
    public int addToolDefinition( ToolDefinition tool ) throws SQLException
    {
        ToolRecord record   = new ToolRecord( programDataDirectory );
        if (!(record.findWhere(
                "SELECT * FROM tool_definitions WHERE tool_name = ?", tool.name )
                .isEmpty() ))
            return 0;
        record.classId      = tool.classRecord.recordId;
        record.name         = tool.name;
        record.description  = tool.description;
        record.inputSchema  = tool.inputSchema;
        record.outputSchema  = tool.outputSchema;
        record.isEnabled    = true;
        record.save();

        return record.recordId;
    }

    /**
     * Updates the class reference, description, input schema, and output
     * schema of an existing tool. The tool's enabled/disabled status is
     * not changed by this operation.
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
                "SELECT * FROM tool_definitions WHERE tool_name = ?", tool.name );
        if ( rows.isEmpty() )
            return false;

        ToolRecord existing = rows.getFirst();
        existing.classId      = tool.classRecord.recordId;
        existing.description = tool.description;
        existing.inputSchema  = tool.inputSchema;
        existing.outputSchema   = tool.outputSchema;
        existing.save();

        return true;
    }

    /**
     * Removes a tool definition from the database.
     *
     * <p>If no tool with the given name exists, this method returns
     * silently.</p>
     *
     * @param name the tool name to remove
     * @throws SQLException if any database operation fails
     */
    public void removeTool( String name ) throws SQLException
    {
        ToolRecord toolDao = new ToolRecord( programDataDirectory );
        toolDao.executeUpdate(
                "DELETE FROM tool_definitions WHERE tool_name = ?", name );
    }

    /**
     * Enables or disables a tool by name.
     *
     * <p>Disabled tools are not included in the list returned by
     * {@link #getTools(boolean)} and will not be offered to the LLM.</p>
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
                "UPDATE tool_definitions SET is_enabled = ? WHERE tool_name = ?",
                isEnabled ? 1 : 0, name );
        return rowsAffected > 0;
    }


    // =========================================================================
    // Read operations
    // =========================================================================

    /**
     * Returns {@code true} if a tool with the given name exists in the
     * registry, regardless of enabled status.
     *
     * @param name the name of the tool to retrieve
     * @return A correct ToolDefinition if the tool is registered, or null if not found
     * @throws SQLException if the query fails
     */
    public ToolDefinition getTool( String name ) throws SQLException
    {
        ToolRecord dao = new ToolRecord( programDataDirectory );
        List<ToolRecord> recList = dao.findWhere(
                "SELECT * FROM tool_definitions WHERE tool_name = ?", name );
        if (null == recList || recList.isEmpty())
            return null;
        dao = recList.getFirst();
    ToolClassRecord classRecord = new ToolClassRecord( programDataDirectory );
        classRecord = classRecord.findById( dao.classId ).orElse( null );
        return new ToolDefinition( classRecord, dao.name, dao.description, dao.inputSchema, dao.outputSchema );
    }

    public List<ToolDefinition> getToolsForClass( int classId )
            throws SQLException
    {
        ToolRecord dao = new ToolRecord( programDataDirectory );
        List<ToolRecord> toolRows = dao.findWhere(
                "SELECT * FROM tool_definitions WHERE class_id = ?", classId );
        List<ToolDefinition> result = new ArrayList<>( toolRows.size() );
        for ( ToolRecord toolRow : toolRows )
        {
            result.add( hydrateToolDefinition( toolRow ) );
        }
        return result;
    }
    
    /**
     * Removes every tool definition belonging to a given class.
     *
     * <p>Called by the registration process before re-inserting a class's
     * current tool set, so a tool renamed or removed from the class's own
     * {@code getTools()} output doesn't survive as an orphaned row — the
     * gap that inserting-or-updating by name alone can't close, since a
     * tool that no longer exists under any name is never touched by
     * either path.</p>
     *
     * @param classId the {@code record_id} of the tool class whose
     *                definitions should be removed
     * @throws SQLException if the delete fails
     */
    public void removeToolsForClass( int classId ) throws SQLException
    {
        ToolRecord dao = new ToolRecord( programDataDirectory );
        dao.executeUpdate(
                "DELETE FROM tool_definitions WHERE class_id = ?", classId );
    }
    
    
    /**
     * Retrieves tool definitions from the database, optionally filtering
     * to enabled tools only.
     *
     * @param enabledOnly if {@code true}, only enabled tools are returned
     * @return a fully hydrated List of ToolDefinitions
     * @throws SQLException if any query fails
     */
    public List<ToolDefinition> getTools( boolean enabledOnly ) throws SQLException
    {
        ToolRecord toolDao = new ToolRecord( programDataDirectory );
        List<ToolRecord> toolRows = enabledOnly
                ? toolDao.findWhere( "SELECT * FROM tool_definitions WHERE is_enabled = 1" )
                : toolDao.findAll();

        List<ToolDefinition> result = new ArrayList<>( toolRows.size() );
        for ( ToolRecord toolRow : toolRows )
        {
            result.add( hydrateToolDefinition( toolRow ) );
        }
        return result;
    }
    
    
    // =========================================================================
    // Private helpers
    // =========================================================================
    
    /**
     * Reconstructs a {@link ToolDefinition} from a {@link ToolRecord} by
     * fetching its owning class record.
     *
     * @param toolRow the ToolRecord to hydrate
     * @return a fully constructed ToolDefinition
     * @throws SQLException if the class-record query fails
     */
    private ToolDefinition hydrateToolDefinition( ToolRecord toolRow )
            throws SQLException
    {
        return new ToolDefinition(
                getClassRecord( toolRow.classId ),
                toolRow.name,
                toolRow.description,
                toolRow.inputSchema,
                toolRow.outputSchema );
    }
}
