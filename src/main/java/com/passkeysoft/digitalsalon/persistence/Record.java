package com.passkeysoft.digitalsalon.persistence;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.sql.DriverManager.getConnection;

/**
 * Abstract base class for all Digital Salon database record types.
 *
 * <p>Each concrete subclass maps to exactly one table in exactly one SQLite
 * database file. The subclass is simultaneously the data object (holding
 * field values) and the data access object (owning the query methods for
 * its table). The base class owns all connection lifecycle management and
 * the mechanics of common database operations.</p>
 *
 * <p>Connections are opened per-operation and closed immediately after.
 * This is appropriate for SQLite in a single-writer environment and
 * eliminates connection state management from all subclasses.</p>
 *
 * <p>{@code recordId} is a concrete field in this base class, initialized
 * to {@code -1} to indicate that this instance has not yet been persisted.
 * After a successful {@link #save()} or retrieval via any find method,
 * {@code recordId} reflects the SQLite AUTOINCREMENT primary key value.
 * {@link #save()} uses {@code recordId} to determine whether to INSERT
 * ({@code recordId == -1}) or UPDATE ({@code recordId > 0}).</p>
 *
 * <p>Visibility of write operations:</p>
 * <ul>
 *   <li>{@link #insert()} is {@code private} — called only by
 *       {@link #save()}. No subclass may call it directly.</li>
 *   <li>{@link #update()} is {@code protected} — subclasses may override
 *       it to enforce invariants (e.g. immutable record types override
 *       to throw {@link UnsupportedOperationException}).</li>
 *   <li>{@link #save()} is {@code public} — the single public write
 *       entry point for all callers.</li>
 *   <li>{@link #executeUpdate(String, Object...)} is {@code protected} —
 *       for targeted mutations in subclasses (e.g. supersede, deactivate)
 *       that bypass the full save() cycle.</li>
 * </ul>
 *
 * <p>The abstract contract that subclasses must fulfill:</p>
 * <ul>
 *   <li>{@link #getDatabasePath()}</li>
 *   <li>{@link #getTableName()}</li>
 *   <li>{@link #getCreateTableSql()}</li>
 *   <li>{@link #getInsertSql()}</li>
 *   <li>{@link #hydrateInsertStatement(PreparedStatement)}</li>
 *   <li>{@link #getUpdateSql()} — immutable subclasses must implement
 *       this and throw {@link UnsupportedOperationException}</li>
 *   <li>{@link #hydrateUpdateStatement(PreparedStatement)} — same rule</li>
 *   <li>{@link #mapRow(ResultSet)}</li>
 * </ul>
 *
 * <p>Design note: this class deliberately avoids ORM frameworks. Explicit
 * SQL and explicit column mapping are preferred for transparency and
 * debuggability. The next programmer should be able to read this code
 * and understand exactly what SQL is being executed.</p>
 *
 * @param <T> the concrete subclass type, used for type-safe return values
 *            in query methods
 */
public abstract class Record<T extends Record<T>>
{
    private static final String JDBC_PREFIX = "jdbc:sqlite:";

    /**
     * The SQLite AUTOINCREMENT primary key for this record.
     *
     * <p>Initialized to {@code -1} to indicate this instance has not yet
     * been persisted. Set to the actual row ID after a successful
     * {@link #save()} or retrieval via any find method.</p>
     *
     * <p>{@link #save()} tests this value to choose between INSERT
     * ({@code -1}) and UPDATE (positive value).</p>
     */
    int recordId = -1;

    // a rare exception to the rule.
    public int getRecordId() {
        return recordId;
    }

    protected Path programDataDirectory;

    // -------------------------------------------------------------------------
    // Abstract contract — subclasses must implement all of these
    // -------------------------------------------------------------------------

    /**
     * Returns the filesystem path to the SQLite database file for this
     * record type. The database file will be created if it does not exist
     * when {@link #ensureTableExists()} is called.
     *
     * @return absolute path to the SQLite database file
     */
    protected abstract Path getDatabasePath();

    /**
     * Returns the name of the table this record class manages.
     * There is exactly one table per database file.
     *
     * @return table name
     */
    protected abstract String getTableName();

    /**
     * Returns the SQL CREATE TABLE statement for this record type's table.
     * Must include IF NOT EXISTS so that it is safe to call on every
     * application startup.
     *
     * @return CREATE TABLE SQL string
     */
    protected abstract String getCreateTableSql();

    /**
     * Returns the SQL INSERT statement for inserting a new row.
     * Parameter placeholders must correspond to the hydration order in
     * {@link #hydrateInsertStatement(PreparedStatement)}.
     *
     * <p>{@code record_id} must not be included — it is an AUTOINCREMENT
     * primary key assigned by SQLite on insert.</p>
     *
     * @return INSERT SQL string with parameter placeholders
     */
    protected abstract String getInsertSql();

    /**
     * Hydrates the INSERT PreparedStatement by binding the current instance
     * field values to its placeholders. The binding order must match the
     * placeholder order in {@link #getInsertSql()}.
     *
     * <p>{@code record_id} must not be bound here — it is assigned by
     * SQLite on insert and retrieved via generated keys.</p>
     *
     * @param statement the INSERT PreparedStatement to hydrate
     * @throws SQLException if a binding operation fails
     */
    protected abstract void hydrateInsertStatement( PreparedStatement statement )
            throws SQLException;

    /**
     * Returns the SQL UPDATE statement for updating an existing row.
     * Parameter placeholders must correspond to the hydration order in
     * {@link #hydrateUpdateStatement(PreparedStatement)}.
     *
     * <p>The WHERE clause must always be {@code WHERE record_id = ?} and
     * {@code record_id} must be bound last in
     * {@link #hydrateUpdateStatement(PreparedStatement)}.</p>
     *
     * <p>Immutable record types (such as {@code ContributionRecord}) must
     * implement this method and throw {@link UnsupportedOperationException}
     * with a clear message stating that the record type is immutable.</p>
     *
     * @return UPDATE SQL string with parameter placeholders
     * @throws UnsupportedOperationException if this record type is immutable
     */
    protected abstract String getUpdateSql();

    /**
     * Hydrates the UPDATE PreparedStatement by binding the current instance
     * field values to its placeholders. The binding order must match the
     * placeholder order in {@link #getUpdateSql()}.
     *
     * <p>{@code recordId} must be bound last, matching the
     * {@code WHERE record_id = ?} clause position.</p>
     *
     * <p>Immutable record types must implement this method and throw
     * {@link UnsupportedOperationException}.</p>
     *
     * @param statement the UPDATE PreparedStatement to hydrate
     * @throws SQLException if a binding operation fails
     * @throws UnsupportedOperationException if this record type is immutable
     */
    protected abstract void hydrateUpdateStatement( PreparedStatement statement )
            throws SQLException;

    /**
     * Maps the current row of the given ResultSet to a new instance of
     * this record type. The ResultSet cursor is already positioned at the
     * row to be mapped; implementations must not call next() on the
     * ResultSet.
     *
     * <p>Implementations must populate {@code recordId} from the
     * {@code record_id} column.</p>
     *
     * @param resultSet a ResultSet positioned at the row to map
     * @return a new instance populated from the current row
     * @throws SQLException if a column access operation fails
     */
    protected abstract T mapRow( ResultSet resultSet ) throws SQLException;

    protected String getPrimaryKeyColumn()
    {
        return "record_id";
    }

    // -------------------------------------------------------------------------
    // Connection management
    // -------------------------------------------------------------------------

    /**
     * Opens a JDBC connection to this record type's SQLite database file.
     * The caller is responsible for closing the connection. Connections are
     * opened per-operation; this class does not maintain persistent
     * connections.
     *
     * @return an open JDBC Connection
     * @throws SQLException if the connection cannot be opened
     */
    public Connection openConnection() throws SQLException
    {
        Path dbFilePath = getDatabasePath().toAbsolutePath();    // an overridden method that returns the path to the targeted database file.

        // for posix systems, make sure that file permissions are set correctly
        if (   Files.notExists( dbFilePath )
            && FileSystems.getDefault().supportedFileAttributeViews().contains( "posix" )) try
        {
            Files.createFile( dbFilePath );
            Files.setPosixFilePermissions( dbFilePath,
                    PosixFilePermissions.fromString( "rw-rw-r--" ) );
        }
        catch (Exception ignore ) {}

        String url = JDBC_PREFIX + dbFilePath ;
        Connection connection = DriverManager.getConnection( url );
        try ( Statement statement = connection.createStatement() )
        {
            statement.execute( "PRAGMA foreign_keys = ON" );
        }
        return connection;
    }

    /**
     * Opens a connection identical to {@link #openConnection()}, but with
     * {@code autoCommit} disabled — suitable for a caller that will run
     * several statements, potentially across more than one {@code Record}
     * subclass sharing the same database file, as a single transaction.
     *
     * <p>The caller owns the connection's entire lifecycle from this point:
     * {@code commit()} or {@code rollback()}, then {@code close()}. None of
     * the connection-accepting methods below do any of the three.</p>
     *
     * @return an open JDBC Connection with autoCommit disabled
     * @throws SQLException if the connection cannot be opened or configured
     */
    protected Connection openTransactionalConnection() throws SQLException
    {
        Connection connection = openConnection();
        connection.setAutoCommit( false );
        return connection;
    }

    // -------------------------------------------------------------------------
    // Public write entry point — transactional
    // -------------------------------------------------------------------------

    /**
     * Persists this record using an existing, caller-managed
     * {@link Connection}, rather than opening one of its own.
     *
     * <p>Dispatches to {@link #insert(Connection)} or
     * {@link #update(Connection)} exactly as the no-arg {@link #save()}
     * dispatches to their no-arg counterparts.</p>
     *
     * @param connection an open, caller-managed connection to this record
     *                    type's database
     * @throws SQLException if the insert or update operation fails
     * @throws UnsupportedOperationException if this record type is immutable
     *         and an update is attempted
     */
    public void save( Connection connection ) throws SQLException
    {
        if ( recordId == -1 )
            insert( connection );
        else
            update( connection );
    }

    /**
     * Persists this record to the database.
     *
     * <p>If {@code recordId == -1}, this record has not yet been persisted
     * and {@link #insert()} is called. After a successful insert,
     * {@code recordId} is updated to the SQLite-assigned AUTOINCREMENT
     * value.</p>
     *
     * <p>If {@code recordId > 0}, this record was previously retrieved from
     * the database and {@link #update()} is called to write the current
     * field values back to the existing row. {@code recordId} is not
     * changed by an update.</p>
     *
     * <p>Subclasses that represent immutable record types (such as
     * {@code ContributionRecord}) override {@link #update()} to throw
     * {@link UnsupportedOperationException}, making it impossible to call
     * {@code save()} on a retrieved instance of those types.</p>
     *
     * @throws SQLException if the insert or update operation fails
     * @throws UnsupportedOperationException if this record type is immutable
     *         and an update is attempted
     */
    public void save() throws SQLException
    {
        if ( recordId == -1 )
            insert();
        else
            update();
    }

    // -------------------------------------------------------------------------
    // Private write operation — INSERT, transactional
    // -------------------------------------------------------------------------

    /**
     * Inserts this record as a new row, using an existing, caller-managed
     * {@link Connection}. Identical to {@link #insert()} except that it
     * neither opens nor closes a connection.
     *
     * <p>Private for the same reason {@link #insert()} is — called only by
     * {@link #save(Connection)}.</p>
     *
     * @param connection an open, caller-managed connection
     * @throws SQLException if the insert operation fails
     */
    private void insert( Connection connection ) throws SQLException
    {
        try ( PreparedStatement statement = connection.prepareStatement(
                getInsertSql(), Statement.RETURN_GENERATED_KEYS ) )
        {
            hydrateInsertStatement( statement );
            statement.executeUpdate();

            try ( ResultSet generatedKeys = statement.getGeneratedKeys() )
            {
                if ( generatedKeys.next() )
                {
                    recordId = generatedKeys.getInt( 1 );
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Private write operation — INSERT, called only by save()
    // -------------------------------------------------------------------------

    /**
     * Inserts this record as a new row in the database table.
     * After a successful insert, {@code recordId} is updated to reflect
     * the SQLite-assigned AUTOINCREMENT value.
     *
     * <p>Private — called only by {@link #save()} when
     * {@code recordId == -1}. No subclass may call this method directly.</p>
     *
     * @throws SQLException if the insert operation fails
     */
    private void insert() throws SQLException
    {
        try ( Connection connection = openConnection())
        {
            insert( connection );
        }
    }

    // -------------------------------------------------------------------------
    // Protected write operation — UPDATE, transactional, overridable
    // -------------------------------------------------------------------------

    /**
     * Updates the existing row for this record, using an existing,
     * caller-managed {@link Connection}. Identical to {@link #update()}
     * except that it neither opens nor closes a connection.
     *
     * <p><strong>Immutable record types overriding {@link #update()} must
     * override this method too.</strong> {@link #save(Connection)} calls
     * this overload directly — overriding only the no-arg {@link #update()}
     * leaves the transactional path unguarded.</p>
     *
     * @param connection an open, caller-managed connection
     * @throws SQLException if the update operation fails
     * @throws UnsupportedOperationException if this record type is immutable
     */
    protected void update( Connection connection ) throws SQLException
    {
        try (PreparedStatement statement = connection.prepareStatement(
                getUpdateSql() ))
        {
            hydrateUpdateStatement( statement );
            statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------------------
    // Protected write operation — UPDATE, overridable by subclasses
    // -------------------------------------------------------------------------

    /**
     * Updates the existing row for this record in the database table.
     * The row is identified by {@code recordId}. Field values are written
     * from the current instance state. {@code recordId} is not changed.
     *
     * <p>Protected — called by {@link #save()} when {@code recordId > 0}.
     * Subclasses may override this method to enforce invariants. Immutable
     * record types must override this method to throw
     * {@link UnsupportedOperationException}.</p>
     *
     * @throws SQLException if the update operation fails
     * @throws UnsupportedOperationException if overridden by an immutable
     *         subclass
     */
    protected void update() throws SQLException
    {
        try ( Connection connection = openConnection())
        {
            update( connection );
        }
    }


    // -------------------------------------------------------------------------
    // Protected write operation — transactional, beyond save()
    // -------------------------------------------------------------------------

    /**
     * Executes an arbitrary UPDATE or DELETE statement using an existing,
     * caller-managed {@link Connection}. See
     * {@link #executeUpdate(String, Object...)} for the connection-owning
     * counterpart.
     *
     * @param connection an open, caller-managed connection
     * @param sql        an UPDATE or DELETE statement with parameter
     *                   placeholders
     * @param parameters values to bind to the placeholders, in order
     * @return the number of rows affected
     * @throws SQLException if the statement fails
     */
    public int executeUpdate( Connection connection, String sql, Object... parameters )
            throws SQLException
    {
        try ( PreparedStatement statement = connection.prepareStatement( sql ) )
        {
            for ( int index = 0; index < parameters.length; index++ )
            {
                statement.setObject( index + 1, parameters[index] );
            }
            return statement.executeUpdate();
        }
        catch (Exception e)
        {
            System.out.println( e.getMessage());
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // Protected write operation — targeted mutations beyond save()
    // -------------------------------------------------------------------------

    /**
     * Executes an arbitrary UPDATE or DELETE statement with the provided
     * SQL and parameter values. Intended for use by subclasses that need
     * to support targeted mutations beyond {@link #save()}, such as
     * marking a Contribution as superseded or deactivating a Participant
     * without loading and re-saving the full record.
     *
     * @param sql        an UPDATE or DELETE statement with parameter
     *                   placeholders
     * @param parameters values to bind to the placeholders, in order
     * @return the number of rows affected
     * @throws SQLException if the statement fails
     */
    public int executeUpdate( String sql, Object... parameters )
            throws SQLException
    {
        try ( Connection connection = openConnection())
        {
            return executeUpdate( connection, sql, parameters );
        }
    }


    // -------------------------------------------------------------------------
    // Read operations — transactional
    // -------------------------------------------------------------------------

    /**
     * Executes an arbitrary SELECT query using an existing, caller-managed
     * {@link Connection}, mapping each result row the same way
     * {@link #findWhere( String, Object...)} does.
     *
     * <p>Needed within a transaction specifically because a separately
     * opened connection would not see this transaction's own uncommitted
     * writes — a plain {@link #findWhere(String, Object...)} call from
     * inside a transactional caller would miss rows the same transaction
     * just inserted.</p>
     *
     * @param connection an open, caller-managed connection
     * @param sql        a SELECT statement with parameter placeholders
     * @param parameters values to bind to the placeholders, in order
     * @return a List of records matching the query; empty if none match
     * @throws SQLException if the query fails
     */
    protected List<T> findWhere( Connection connection, String sql, Object... parameters )
            throws SQLException
    {
        List<T> results = new ArrayList<>();

        try (PreparedStatement statement = connection.prepareStatement( sql ))
        {
            for (int index = 0; index < parameters.length; index++)
            {
                statement.setObject( index + 1, parameters[index] );
            }

            try (ResultSet resultSet = statement.executeQuery())
            {
                while (resultSet.next())
                {
                    results.add( mapRow( resultSet ) );
                }
            }
        }
        return results;
    }


    /**
     * Executes an arbitrary SELECT query with the provided SQL and parameter
     * values, mapping each result row to an instance of the concrete
     * subclass. Intended for use by subclasses that need to support queries
     * beyond {@link #findAll()} and {@link #findById(int)}.
     *
     * @param sql        a SELECT statement with parameter placeholders
     * @param parameters values to bind to the placeholders, in order
     * @return a List of records matching the query; empty if none match
     * @throws SQLException if the query fails
     */
    protected List<T> findWhere( String sql, Object... parameters )
            throws SQLException
    {
        try (Connection connection = openConnection())
        {
            return findWhere( connection, sql, parameters );
        }
    }

    // -------------------------------------------------------------------------
    // Schema management
    // -------------------------------------------------------------------------

    /**
     * Ensures that this record type's table exists in its database file,
     * creating it if necessary. Safe to call on every application startup.
     *
     * @throws SQLException if the table creation statement fails
     */
    public void ensureTableExists() throws SQLException
    {
        try ( Connection connection = openConnection();
              Statement statement = connection.createStatement() )
        {
            statement.execute( getCreateTableSql() );
        }
    }


    // -------------------------------------------------------------------------
    // Read operations
    // -------------------------------------------------------------------------

    /**
     * Retrieves all rows from this record type's table, mapped to instances
     * of the concrete subclass.
     *
     * @return a List of all records in the table; empty if none exist
     * @throws SQLException if the query fails
     */
    public List<T> findAll() throws SQLException
    {
        String sql = "SELECT * FROM " + getTableName();
        List<T> results = new ArrayList<>();

        try ( Connection connection = openConnection();
              Statement statement = connection.createStatement();
              ResultSet resultSet = statement.executeQuery( sql ) )
        {
            while ( resultSet.next() )
            {
                results.add( mapRow( resultSet ) );
            }
        }
        return results;
    }

    /**
     * Retrieves a single row by its integer primary key ({@code record_id}),
     * returned as an Optional to force callers to handle the not-found case
     * explicitly.
     *
     * @param recordId the primary key value to look up
     * @return an Optional containing the matching record, or empty if no
     *         row with that record_id exists
     * @throws SQLException if the query fails
     */
    public Optional<T> findById( int recordId ) throws SQLException
    {
        String sql = "SELECT * FROM " + getTableName()
                + " WHERE "+ getPrimaryKeyColumn() + " = ?";

        try ( Connection connection = openConnection();
              PreparedStatement statement = connection.prepareStatement( sql ) )
        {
            statement.setInt( 1, recordId );

            try ( ResultSet resultSet = statement.executeQuery() )
            {
                if ( resultSet.next() )
                {
                    return Optional.of( mapRow( resultSet ) );
                }
            }
        }
        return Optional.empty();
    }

    public Optional<T> findLast() throws SQLException
    {
        String sql = "SELECT * FROM " + getTableName()
                + " ORDER BY " + getPrimaryKeyColumn() + " DESC LIMIT 1";
        List<T> results = findWhere( sql );
        return results.isEmpty() ? Optional.empty() : Optional.of( results.getFirst() );
    }
}