package com.passkeysoft.digitalsalon.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import io.javalin.http.Context;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Shared state and behavior for the Digital Salon's request handlers
 * ({@link Tron}, {@link AuthController}, {@link SalonController}).
 *
 * <p>All three classes handle Javalin routes against the same
 * {@link ParticipantManager}, need the same SMTP configuration to send
 * mail, and resolve the calling participant's identity from the session
 * (falling back to a cookie) the same way. This class exists to hold
 * that shared state once instead of once per subclass, and to construct
 * a single {@link Mailer} per controller instead of one per call site.</p>
 *
 * <p>{@link #log} is bound to the concrete subclass's name via
 * {@code getClass()} in the constructor, so each subclass logs under its
 * own category without having to declare its own {@code Logger} field.</p>
 */
abstract class BaseController
{
    public final ParticipantManager participantManager;

    protected final Properties smtpConfig;

    protected final Mailer mailer;

    public final Logger log;

    protected final ObjectMapper objectMapper = new ObjectMapper();

    protected final Path programDataDirectory;

    protected BaseController( Path programDataDirectory, Properties smtpConfig )
            throws SQLException
    {
        this.participantManager = new ParticipantManager( programDataDirectory );
        this.programDataDirectory = programDataDirectory;
        this.smtpConfig = smtpConfig;
        this.mailer = new Mailer( smtpConfig );
        this.log = Logger.getLogger( getClass().getName() );
    }

    /**
     * Resolves the calling participant's identity for a request.
     *
     * <p>Checks the {@code participantId} session attribute first, then
     * falls back to the {@code participantId} cookie. Returns null if
     * neither is present — callers are responsible for deciding what an
     * unauthenticated request means for their own endpoint.</p>
     *
     * @param ctx the Javalin request/response context
     * @return the calling participant's ID, or null if not authenticated
     */
    protected Integer resolveParticipantId( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        if ( null == participantId && null != ctx.cookie( "participantId" ) )
            participantId = Integer.parseInt( Objects.requireNonNull( ctx.cookie( "participantId" ) ) );
        return participantId;
    }
}
