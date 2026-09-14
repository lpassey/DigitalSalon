package com.passkeysoft.digitalsalon.persistence;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Base64;

/**
 * Data holder and DAO for the {@code participants} table.
 */
public class ParticipantRecord extends Record<ParticipantRecord>
{
    // =========================================================================
    // Public constants
    // =========================================================================

    /** Participant type constant for human participants. */
    public static final String TYPE_HUMAN = "HUMAN";

    /** Participant type constant for AI model participants. */
    public static final String TYPE_AI    = "AI";

    public int    participantId;   // holds the recordId for this record
    public String participantName;  // holds the unique username for this record
    public String password;
    public String displayName;
    public String email;
    public String participantType;
    public String credentials;     // free-form professional or academic credential description, may be null
    public long   createdAt;
    public long   lastSeen;
    public boolean isActive;

//    final Path programDataDirectory;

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
                    username         TEXT    NOT NULL UNIQUE,
                    password         TEXT,
                    display_name     TEXT,
                    email            TEXT    UNIQUE,
                    participant_type TEXT    NOT NULL,
                    credentials      TEXT,
                    created_at       INTEGER NOT NULL,
                    is_active        INTEGER NOT NULL DEFAULT 1,
                    last_login       INTEGER
                )
                """;
    }

    @Override
    protected String getInsertSql()
    {
        return """
                INSERT INTO participants
                    (username, password, display_name, email, participant_type,
                     credentials, created_at, is_active, last_login)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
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
        statement.setLong( 7, createdAt );
        statement.setLong( 8, isActive ? 1 : 0 );
        statement.setLong( 9, lastSeen );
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
        statement.setLong( 4, isActive ? 1 : 0 );
        statement.setInt( 5, recordId );
    }

    @Override
    protected ParticipantRecord mapRow( ResultSet resultSet )
            throws SQLException
    {
        ParticipantRecord record = new ParticipantRecord( programDataDirectory );
        record.recordId = resultSet.getInt( "record_id" );
        record.participantId = resultSet.getInt( "record_id" );
        record.password = resultSet.getString( "password" );
        record.participantName = resultSet.getString( "username" );
        record.displayName = resultSet.getString( "display_name" );
        record.email = resultSet.getString( "email" );
        record.participantType = resultSet.getString( "participant_type" );
        record.credentials = resultSet.getString( "credentials" );
        record.createdAt = resultSet.getLong( "created_at" );
        record.isActive = resultSet.getInt( "is_active" ) == 1;
        record.lastSeen = resultSet.getLong( "last_login" );
        return record;
    }

    /**
     * Validates a plaintext password attempt against a previously stored
     * salted hash of the form "&lt;base64 salt&gt;:&lt;base64 hash&gt;".
     *
     * @param plaintextPassword the password as entered at login
     * @return true if the plaintext, hashed with the stored salt, matches the stored hash
     */
    public boolean validatePassword( String plaintextPassword )
    {
        String[] parts = password.split( ":" );
        if (parts.length < 2) return false;
        byte[] salt = Base64.getDecoder().decode( parts[ 0 ] );
        byte[] storedHash = Base64.getDecoder().decode( parts[ 1 ] );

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
        byte[] attemptedHash = digest.digest( plaintextPassword.getBytes( StandardCharsets.UTF_8 ) );

        return MessageDigest.isEqual( attemptedHash, storedHash );
    }
}
