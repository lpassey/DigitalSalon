package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Properties;
import java.util.Random;
import java.util.logging.Level;
import java.util.logging.Logger;


class AuthController
{
    private final ParticipantManager participantManager;
    private final Mailer mailer;
    private final Properties smtpConfig;
    private static final Logger log = Logger.getLogger( Tron.class.getName() );

    public AuthController( ParticipantManager participantManager, Properties smtpConfig )
    {
        this.participantManager = participantManager;
        this.smtpConfig = smtpConfig;
        this.mailer = new Mailer( smtpConfig );
    }

    // -------------------------------------------------------------------------
    // Authentication handlers
    // -------------------------------------------------------------------------

    /**
     * Handles POST /login.
     *
     * <p>Resolves the submitted {@code login} field against the participant
     * database using an email heuristic: if the value contains '@', the
     * {@code email} column is checked first, then {@code participant_id}.
     * Otherwise {@code participant_id} is checked first, then {@code email}.
     * Resolution is delegated to
     * {@link ParticipantManager#findByLoginId(String)}.</p>
     *
     * <p>If the matched participant has a non-null {@code loginCode}, the
     * session is not established. Instead, a confirmation prompt is returned
     * for the client to display inline.</p>
     *
     * <p>On success, a session cookie is set and the response redirects
     * to {@code GET /salons}.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostLogin( Context ctx )
    {
        String loginInput = ctx.formParam( "login" );
        String password = ctx.formParam( "password" );

        try
        {
            assert loginInput != null;

            ParticipantRecord participant =
                    participantManager.findByLoginId( loginInput );

            if (null != participant)
            {
                boolean valid = participant.validatePassword( password );
                if (!valid && Objects.equals( password, participant.password ))
                {
                    // plaintext password matches what's in the database. update it.
                    String hashed = participantManager.hashPassword( password );
                    valid = participantManager.updateParticipantPassword( participant.participantId, hashed );
                }
                if (valid)
                {
                    ctx.sessionAttribute( "participantId", participant.participantId );

                    if (!ParticipantRecord.TYPE_HUMAN.equals( participant.participantType ))
                    {
                        // Email not yet confirmed. Return a prompt for the code.
                        ctx.html( "<script>"
                                + "document.getElementById('confirm-username').value='"
                                + participant.participantName + "';"
                                + "document.getElementById('confirm-dialog').showModal();"
                                + "</script>" );
                        return;
                    }

                    // Establish session and redirect to salon list.
                    ctx.sessionAttribute( "participantId", participant.participantId );
                    ctx.sessionAttribute( "displayName", participant.displayName );
                    ctx.cookie( "participantId", String.valueOf( participant.participantId ) );
                    String next = ctx.formParam( "next" );
                    String redirectTo = (null != next && !next.isBlank()) ? next : "/salons";
                    ctx.json( "{\"redirect\": \"" + redirectTo + "\"}" );
                    return;
                }
            }
            {
                ctx.html( "<script>"
                        + "document.getElementById('login-error').textContent='Invalid username or password.';"
                        + "document.getElementById('login-error').style.display='block';"
                        + "</script>" );
                return;
            }
        }
        catch(SQLException e)
        {
            log.warning( "handlePostLogin: database error: " + e.getMessage() );
            ctx.status( HttpStatus.INTERNAL_SERVER_ERROR ).html( "<script>"
                    + "document.getElementById('login-error').textContent='A server error occurred. Please try again.';"
                    + "document.getElementById('login-error').style.display='block';"
                    + "</script>" );
        }
    }

    /**
     * Handles GET /logout.
     *
     * <p>Invalidates the current session, clears the participantId cookie,
     * and redirects to the home page.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handleLogout( Context ctx )
    {
        // Invalidate the session if it exists
        ctx.req().getSession().invalidate();

        // Clear the participantId cookie by setting max age to 0
        ctx.removeCookie( "participantId" );

        // Redirect to the home page
        ctx.redirect( "/" );
    }

    /**
     * Handles POST /register.
     *
     * <p>Creates a new participant account in pending state, then attempts
     * to email the generated confirmation code to the supplied address via
     * {@link Mailer#sendEmail}. The participant must present
     * the code on their next login attempt before a session is
     * established.</p>
     *
     * <p>The email attempt can fail in two materially different ways,
     * handled differently:</p>
     * <ul>
     *   <li>{@link SendFailedException} — the destination mail server
     *       confirmed the address is bad. The registration email exists
     *       precisely to establish that the registrant has a reachable
     *       online presence, so this rolls back the just-created
     *       participant via {@link ParticipantManager#deleteParticipant}
     *       and reports the problem inline so the participant can correct
     *       the address and register again.</li>
     *   <li>Any other {@link MessagingException} — our own SMTP
     *       infrastructure is at fault, not the registrant. The
     *       registration is kept; the failure is logged at {@code SEVERE}
     *       for operator visibility. There is currently no retry queue or
     *       operator alert beyond that log entry — see Part 8 open
     *       questions.</li>
     * </ul>
     *
     * <p>Validation is otherwise minimal: only {@code email} is checked for
     * syntactic validity (presence of '@'). No password complexity
     * requirements are enforced. Duplicate {@code participantName} or
     * {@code email} result in an inline error response.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostRegister( Context ctx )
    {
        String fullName = ctx.formParam( "full_name" );
        String participantName = ctx.formParam( "username" );
        String password = ctx.formParam( "password" );
        String email = ctx.formParam( "email" );
        String background = ctx.formParam( "background" );

        if (null == email || !email.contains( "@" ))
        {
            ctx.html( "<script>"
                    + "document.getElementById('register-error').textContent='Please enter a valid email address.';"
                    + "document.getElementById('register-error').style.display='block';"
                    + "</script>" );
            return;
        }

        String loginCode = generateLoginCode();
        try
        {
            int recordId = participantManager.registerHumanParticipant(
                    participantName, password, fullName, email,
                    background, loginCode );

            try
            {
                String welcomePreamble = smtpConfig.getProperty( "smtp.welcome.preamble",
                        "Welcome to the Digital Salon." );
                String body = welcomePreamble + "\n\nYour confirmation code: " + loginCode;
                mailer.sendEmail( email, "Confirm your Digital Salon account", body );
            }
            catch (SendFailedException undeliverable)
            {
                // Confirmed-bad address: the registration email is the only
                // evidence we have that this registrant is reachable at all.
                // Roll back rather than leave an account that can never be
                // confirmed.
                log.warning( "handlePostRegister: confirmation email to "
                        + email + " was rejected outright; rolling back "
                        + "participant " + recordId + ": " + undeliverable.getMessage() );
                try
                {
                    participantManager.deleteParticipant( recordId );
                }
                catch (SQLException rollbackFailure)
                {
                    log.warning( "handlePostRegister: failed to roll back "
                            + "participant " + recordId + " after undeliverable "
                            + "email: " + rollbackFailure.getMessage() );
                }
                ctx.html( "<script>"
                        + "document.getElementById('register-error').textContent='We were unable to "
                        + "deliver a confirmation email to that address. Please check it for typos "
                        + "and register again.';"
                        + "document.getElementById('register-error').style.display='block';"
                        + "</script>" );
                return;
            }
            catch (MessagingException infrastructureFailure)
            {
                // Our SMTP configuration or network is at fault, not the
                // registrant. Keep the registration; make the failure loud
                // for the operator since the participant has no way to know
                // their code never arrived.
                log.log( Level.SEVERE, "handlePostRegister: confirmation email "
                        + "to " + email + " could not be sent due to a mail "
                        + "infrastructure failure; registration for participant "
                        + recordId + " was NOT rolled back.", infrastructureFailure );
            }

            ctx.sessionAttribute( "participantId", recordId );
            ctx.sessionAttribute( "displayName", fullName );

            ctx.html( "<script>"
                    + "document.getElementById('registration-success-dialog').showModal();"
                    + "</script>" );
        }
        catch (SQLException e)
        {
            // Most likely cause: duplicate participantName or email (UNIQUE constraint).
            log.warning( "handlePostRegister: " + e.getMessage() );
            ctx.html( "<script>"
                    + "document.getElementById('register-error').textContent='That username or email "
                    + "address is already registered.';"
                    + "document.getElementById('register-error').style.display='block';"
                    + "</script>" );
        }
    }

    /**
     * Generates a random six-character confirmation code consisting of
     * uppercase ASCII letters. Used for email verification on registration
     * and as a one-time login gate until the code is cleared.
     *
     * @return a six-character uppercase alphabetic confirmation code
     */
    private static String generateLoginCode()
    {
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        final int codeLength = 6;
        Random random = new Random();
        StringBuilder code = new StringBuilder( codeLength );
        for (int i = 0; i < codeLength; i++)
        {
            code.append( alphabet.charAt( random.nextInt( alphabet.length() ) ) );
        }
        return code.toString();
    }

    /**
     * Handles POST /confirm.
     *
     * <p>Verifies the confirmation code submitted by the participant.
     * On success, clears {@code login_code} on the participant record
     * and redirects to {@code GET /salons}. On failure, returns an
     * inline error for display within the confirmation dialog.</p>
     *
     * @param ctx the Javalin request/response context
     */
    void handlePostConfirm( Context ctx )
    {
        Integer participantId = ctx.sessionAttribute( "participantId" );
        String submittedCode = ctx.formParam( "login_code" );

        try
        {
            ParticipantRecord participant =
                    participantManager.findParticipant( Objects.requireNonNull( participantId ));

            if (   null == participant
                || null == submittedCode
                || null == participant.participantType
                || !participant.participantType.equals( submittedCode.toUpperCase() ))
            {
                ctx.html( "<script>"
                        + "document.getElementById('confirm-error').textContent='Invalid confirmation code. Please try again.';"
                        + "document.getElementById('confirm-error').style.display='block';"
                        + "</script>" );
                return;
            }
            participant.executeUpdate(
                    "UPDATE participants SET participant_type = ? WHERE record_id = ?",
                    ParticipantRecord.TYPE_HUMAN, participant.participantId );

            ctx.sessionAttribute( "participantId", participant.participantId );
            ctx.sessionAttribute( "displayName", participant.displayName );
            ctx.cookie( "participantId", String.valueOf( participant.participantId ) );
            ctx.json( "{\"redirect\": \"/salons\"}" );
        }
        catch (SQLException e)
        {
            log.warning( "handlePostConfirm: " + e.getMessage() );
            ctx.status( HttpStatus.INTERNAL_SERVER_ERROR ).html( "<script>"
                    + "document.getElementById('confirm-error').textContent='A server error occurred. Please try again.';"
                    + "document.getElementById('confirm-error').style.display='block';"
                    + "</script>" );
        }
    }
}
