package com.passkeysoft.digitalsalon.core;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Sends outbound registration email for the Digital Salon.
 *
 * <p>Configuration is read once at construction time from
 * {@code smtp.properties}: {@code smtp.host}, {@code smtp.port},
 * {@code smtp.username}, {@code smtp.password}, {@code smtp.from}, and
 * {@code smtp.welcome.preamble} — host-customizable welcome text that
 * precedes the confirmation code in every registration email, so any host
 * running the Digital Salon can present its own voice to new participants
 * without touching code.</p>
 *
 * <p>SMTP is not required for MVP startup (see {@link
 * com.passkeysoft.digitalsalon.core.DigitalSalon}). If {@code smtp.host}
 * is absent or blank, this Mailer is constructed in a disabled state and
 * {@link #sendEmail} logs a warning and returns without
 * attempting delivery, rather than throwing — a host that hasn't
 * configured SMTP yet must still be able to register participants.</p>
 *
 * <p>When SMTP <em>is</em> configured, {@link #sendEmail}
 * throws {@link MessagingException} on failure rather than swallowing it,
 * because the caller needs to distinguish two very different situations:</p>
 * <ul>
 *   <li>{@link SendFailedException} with no valid sent addresses — the
 *       destination mail server rejected the recipient outright at the
 *       protocol level. This is a confirmed-bad-address signal, not an
 *       infrastructure problem on our side.</li>
 *   <li>Any other {@code MessagingException} ({@link
 *       jakarta.mail.AuthenticationFailedException}, connection failures,
 *       timeouts) — our own SMTP configuration or network is at fault, and
 *       says nothing about whether the registrant is real.</li>
 * </ul>
 * <p>See {@code AuthController.handlePostRegister()} for how the two are
 * handled differently. Note: not every mail provider validates recipients
 * synchronously — some accept the message and bounce it asynchronously via
 * a DSN sent back to the {@code From} address. That case is not detected
 * here; it would require polling a mailbox for bounces, which is a
 * separate, larger feature (tracked as an open question in Part 8).</p>
 */
public class Mailer
{
    private static final Logger log = Logger.getLogger( Mailer.class.getName() );

    private final boolean configured;
    private final Session session;
    private final String fromAddress;

    /**
     * Constructs a Mailer from the properties loaded out of
     * {@code smtp.properties}. Safe to call with an empty {@link Properties}
     * object — the resulting Mailer is simply disabled.
     *
     * @param smtpConfig properties loaded from {@code smtp.properties};
     *                    never null, may be empty
     */
    public Mailer( Properties smtpConfig )
    {
        String host = smtpConfig.getProperty( "smtp.host" );
        this.configured = null != host && !host.isBlank();
        this.fromAddress = smtpConfig.getProperty( "smtp.from" );

        if (!configured)
        {
            this.session = null;
            log.warning( "Mailer: smtp.host is not set; outbound email is disabled." );
            return;
        }

        String username = smtpConfig.getProperty( "smtp.username" );
        String password = smtpConfig.getProperty( "smtp.password" );

        Properties sessionProperties = new Properties();
        sessionProperties.put( "mail.smtp.host", host );
        sessionProperties.put( "mail.smtp.port", smtpConfig.getProperty( "smtp.port", "587" ) );
        sessionProperties.put( "mail.smtp.auth", "true" );
        sessionProperties.put( "mail.smtp.starttls.enable", "true" );

        this.session = Session.getInstance( sessionProperties, new Authenticator()
        {
            @Override
            protected PasswordAuthentication getPasswordAuthentication()
            {
                return new PasswordAuthentication( username, password );
            }
        } );
    }

    /**
     * Sends a single email through the configured SMTP session.
     *
     * <p>This is the shared mechanical implementation behind every Mailer
     * send method: builds a {@link MimeMessage} from {@code fromAddress},
     * the given recipient, subject, and body, and hands it to
     * {@link Transport#send}. Callers own all content decisions — subject,
     * body, and any per-purpose configuration.</p>
     *
     * <p>If SMTP is not configured at all, this call is a no-op (logged at
     * {@code WARNING}) — see the class Javadoc. If SMTP is configured but
     * the send fails, this method throws rather than swallowing the
     * failure, so the caller can distinguish a confirmed-bad-address
     * {@link SendFailedException} from an infrastructure-side {@link
     * MessagingException} and react accordingly.</p>
     *
     * @param toAddress a single recipient email address. Callers with
     *                  multiple recipients call this once per recipient;
     *                  there is no multi-recipient handling here.
     * @param subject   the email subject line
     * @param body      the email body, plain text
     * @throws SendFailedException if the destination mail server rejected
     *         the recipient outright — treat as a confirmed-bad address
     * @throws MessagingException  for any other delivery failure
     *         (authentication, connection, timeout) — treat as an
     *         infrastructure problem on our side, not the recipient's fault
     */
    public void sendEmail( String toAddress, String subject, String body )
            throws MessagingException
    {
        if (!configured)
        {
            log.warning( "sendEmail: SMTP is not configured; "
                    + "skipping email to " + toAddress );
            return;
        }

        MimeMessage message = new MimeMessage( session );
        message.setFrom( new InternetAddress( fromAddress ) );
        message.setRecipients( Message.RecipientType.TO,
                InternetAddress.parse( toAddress ) );
        message.setSubject( subject );
        message.setText( body );

        Transport.send( message );
    }
}
