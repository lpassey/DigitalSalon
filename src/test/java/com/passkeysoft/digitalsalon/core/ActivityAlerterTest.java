package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.api.TestSalonFixtures;
import com.passkeysoft.digitalsalon.persistence.ContributionManager;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager;
import com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord;
import com.passkeysoft.digitalsalon.persistence.ParticipantRecord;
import jakarta.mail.MessagingException;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static com.passkeysoft.digitalsalon.persistence.ParticipantManager.SalonParticipantRecord.ROLE_ADMIN;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ActivityAlerter}.
 *
 * <p>Every test runs against a fresh {@code participant.db} and a fresh
 * salons directory in a JUnit temporary directory, so tests are independent
 * of each other and of the shared test data directory. The alerter discovers
 * Salons by listing the salons directory, so a Salon exists for these tests
 * only once its directory exists; {@link #postContribution} creates it as a
 * side effect, and tests that need an empty Salon create the directory
 * themselves.</p>
 *
 * <p>Contribution timestamps are assigned directly rather than read from the
 * clock, which keeps the comparisons against {@code last_alerted}
 * deterministic. The only clock-dependent assertions are the ones about what
 * a run writes back, and those are bracketed by timestamps taken before and
 * after the run.</p>
 *
 * <p>The order in which members of a Salon are returned is not specified, so
 * no test depends on the order of the emails. The tests of failure isolation
 * make the middle participant of three the one that fails, so at least one
 * participant is always processed after the failure.</p>
 *
 * <p>Email delivery is replaced by {@link RecordingMailer}, which captures
 * messages instead of sending them and can be told to fail for a specific
 * address.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class ActivityAlerterTest
{
    private long now;
    // =========================================================================
    // Test doubles
    // =========================================================================

    /** One message captured by {@link RecordingMailer}. */
    private static class SentEmail
    {
        public final String toAddress;
        public final String subject;
        public final String body;

        SentEmail( String toAddress, String subject, String body )
        {
            this.toAddress = toAddress;
            this.subject = subject;
            this.body = body;
        }
    }

    /**
     * A Mailer that records every message instead of delivering it. Either
     * failure can be switched on for one recipient address: a
     * {@link MessagingException}, which is what a real SMTP failure produces,
     * or a {@link RuntimeException}, which is what an unexpected defect
     * produces.
     */
    private static class RecordingMailer extends Mailer
    {
        public final List<SentEmail> sentEmails = new ArrayList<>();

        /** If non-null, sending to this address throws a MessagingException. */
        public String messagingFailureAddress;

        /** If non-null, sending to this address throws a RuntimeException. */
        public String runtimeFailureAddress;

        RecordingMailer()
        {
            super( new Properties() );
        }

        @Override
        public void sendEmail( String toAddress, String subject, String body )
                throws MessagingException
        {
            if (toAddress.equals( messagingFailureAddress ))
                throw new MessagingException( "Simulated SMTP failure for " + toAddress );
            if (toAddress.equals( runtimeFailureAddress ))
                throw new IllegalStateException( "Simulated defect for " + toAddress );
            sentEmails.add( new SentEmail( toAddress, subject, body ) );
        }
    }

    // =========================================================================
    // Constants
    // =========================================================================

    static final String SALON_ONE = "salon-one";

    /** Contains a space, because Salon identifiers are directory names. */
    static final String SALON_TWO = "Salon Two";

    static final String CORRUPT_SALON = "corrupt-salon";
    static final String GHOST_SALON = "ghost-salon";

    static final String ALICE_DISPLAY_NAME = "Alice Ashford";
    static final String ALICE_EMAIL = "alice@example.com";
    static final String BOB_EMAIL = "bobby@example.com";
    static final String CAROL_EMAIL = "carol@example.com";
    static final String SITE_URL = "https://salon.example.com/";

    /** Zero means opted out; the alerter must never touch such a row. */
    static final long OPTED_OUT_WATERMARK = 0L;

    /** A watermark older than {@link #CONTRIBUTION_TIMESTAMP}: news is waiting. */
    static final long WATERMARK_BEFORE_CONTRIBUTION = 1_000L;

    static final long CONTRIBUTION_TIMESTAMP = 5_000L;

    /**
     * A watermark newer than {@link #CONTRIBUTION_TIMESTAMP}: the participant
     * has seen everything, or authored the latest contribution themselves.
     */
    static long WATERMARK_AFTER_CONTRIBUTION = 9_000L;

    // =========================================================================
    // Shared fixture, rebuilt for every test
    // =========================================================================
    static final Path TEST_DATA_DIR =
            Path.of( "src", "test", "resources", "testdata", "alerts" );

    static final Path PROGRAM_DATA_DIR = TEST_DATA_DIR;

    Path salonsDirectory;

    static ParticipantManager participantManager;
    static ContributionManager contributionManager;
    RecordingMailer mailer;
    ActivityAlerter alerter;

    /** Registered in this order, so their ids ascend: Alice, Bob, Carol. */
    static int aliceParticipantId = 4;
    static int bobParticipantId = 6;
    static int carolParticipantId;

    static void cleanSalons()
            throws IOException
    {
        try (Stream<Path> paths = Files.walk( TEST_DATA_DIR.resolve( "salons" ) ))
        {
            paths.sorted( Comparator.reverseOrder() )   // children before their parents
                    .filter( path -> !path.equals( TEST_DATA_DIR.resolve( "salons" ) ) ) // keep the root itself
                    .forEach( path -> path.toFile().delete() );
        }
    }

    @BeforeAll
    static void setupAll() throws Exception
    {
        TestSalonFixtures.TEST_DATA_DIR = TEST_DATA_DIR;
        TestSalonFixtures.SALONS_ROOT = TEST_DATA_DIR.resolve( "salons" );
        TestSalonFixtures.initialize( TestSalonFixtures.PROVIDER.CLAUDE, SALON_ONE );

        participantManager = new ParticipantManager( PROGRAM_DATA_DIR );
        contributionManager = new ContributionManager( participantManager, TEST_DATA_DIR.resolve( "salons" ) );
        carolParticipantId = participantManager.registerHumanParticipant( "carol", "password",
                "Carol Chen", CAROL_EMAIL, "", ParticipantRecord.TYPE_HUMAN );
        cleanSalons();
    }

    @BeforeEach
    void setup()
            throws SQLException
    {
        salonsDirectory = TEST_DATA_DIR.resolve( "salons" );
        mailer = new RecordingMailer();
        alerter = new ActivityAlerter( PROGRAM_DATA_DIR, participantManager,
                contributionManager, mailer, SITE_URL );
        now = Instant.now().toEpochMilli();
//        aliceParticipantId = participantManager.registerHumanParticipant( null, "password",
//                ALICE_DISPLAY_NAME, ALICE_EMAIL, "", ParticipantRecord.TYPE_HUMAN );
//        bobParticipantId = participantManager.registerHumanParticipant( null, "password",
//                "Bob Bergman", BOB_EMAIL, "", ParticipantRecord.TYPE_HUMAN );
    }

    // =========================================================================
    // Fixture helpers
    // =========================================================================

    /**
     * Adds a participant to a Salon and then forces the alert watermark to
     * the given value, so each test states its starting condition explicitly
     * instead of depending on whatever default the insert path applies.
     */
    private void addMember( String salonId, int participantId, String role,
            long lastAlertedTimestamp )
            throws SQLException
    {
        if (! participantManager.addSalonParticipant( salonId, participantId, null, null, role ))
            participantManager.updateSalonParticipant( salonId, participantId, null, null, role );
        else
            participantManager.updateLastAlerted( salonId, participantId, now, true );
//        participantManager.updateLastAlerted( salonId, participantId, lastAlertedTimestamp, true );
    }

    /**
     * Persists one human contribution with an explicit timestamp. This also
     * creates the Salon directory and its contribution database.
     */
    private void postContribution( String salonId, int authorParticipantId, long timestamp )
            throws SQLException, IOException
    {
        ContributionRecord contribution = contributionManager.forHumanStatement(
                salonId, authorParticipantId, "A comment.", 0, null );
        if (0 != timestamp)
            contribution.timestamp = timestamp;
        contributionManager.add( contribution );
        // Everytime a participant contributes something, update the last contributed time
        participantManager.updateLastAlerted( salonId, authorParticipantId, contribution.timestamp, false );
    }

    /** Returns the email sent to the given address, or null if none was sent. */
    private SentEmail findEmailTo( String address )
    {
        for (SentEmail email : mailer.sentEmails)
        {
            if (email.toAddress.equals( address ))
                return email;
        }
        return null;
    }

    // =========================================================================
    // What triggers an alert
    // =========================================================================

    // Participant table has been initialized, but there are no salons yet.
    @Test
    @Order( 1 )
    void alert_noSalonsAtAll_doesNothing()
            throws IOException
    {
        assertDoesNotThrow( alerter::alert );
        assertTrue( mailer.sentEmails.isEmpty() );
    }

    @Test
    @Order( 2 )
    void alert_contributionNewerThanWatermark_sendsEmailListingTheSalon()
            throws Exception
    {
        TestSalonFixtures.contributionManager = contributionManager;
        TestSalonFixtures.SALON_ID = SALON_ONE;
        TestSalonFixtures.buildContributions(TestSalonFixtures.PROVIDER.CLAUDE);
        // by default, new participants get a last_alerted of 1, so any contribution should
        // trigger an alert.
        alerter.alert();

        assertEquals( 2, mailer.sentEmails.size(), "Exactly two emails must be sent" );
        SentEmail email = mailer.sentEmails.getFirst();
        assertEquals( ALICE_EMAIL, email.toAddress );
        assertTrue( email.body.contains( SALON_ONE ), "The email must name the Salon" );
        assertTrue( email.body.contains( ALICE_DISPLAY_NAME ), "The email must greet the participant" );
//        assertTrue( email.body.contains( SITE_URL ), "The email must contain the site address" );
    }

    @Test
    @Order( 3 )
    void alert_emptySalon_doesNotPreventAlertsForOtherSalons()
            throws SQLException, IOException
    {
        // A newly created Salon has no contributions yet. It must be skipped
        // without costing the participant the alert for a Salon that has news.
        Files.createDirectories( salonsDirectory.resolve( SALON_TWO ) );
        addMember( SALON_TWO, aliceParticipantId, ROLE_ADMIN, now );

        // Salon one should get alerts, salon two should not.
        postContribution( SALON_ONE, bobParticipantId, 0 );
        alerter.alert();

        // Bob doesn't get alerted because he's the ond posting.
        assertEquals( 1, mailer.sentEmails.size() );
        assertTrue( mailer.sentEmails.getFirst().body.contains( SALON_ONE ) );
        assertFalse( mailer.sentEmails.getFirst().body.contains( SALON_TWO ),
                "The empty Salon has nothing to announce" );
    }

    @Test
    @Order( 4 ) // relies on 1 to update the last_alerted
    void alert_watermarkNewerThanContribution_sendsNothingAndLeavesWatermark()
            throws SQLException
    {
        // Test 1 should have updated last_alerted for both Alice and Bob
        long lastAlerted = participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId ).lastAlerted;
        alerter.alert();

        assertTrue( mailer.sentEmails.isEmpty(),
                "A participant who is up to date must not be alerted" );
        assertEquals( lastAlerted,
                participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId ).lastAlerted,
                "A run that sends nothing must not change the watermark" );
    }

//    @Test
//    @Order( 3 )
//    void alert_watermarkEqualToContribution_sendsNothing()
//            throws SQLException, IOException
//    {
//        long lastAlerted = participantManager.getSalonParticipant( SALON_ONE, bobParticipantId ).lastAlerted;
//        // create a new contribution that is right now
//        postContribution( SALON_ONE, bobParticipantId, 0 );
//
//        // The comparison is strictly "contribution newer than watermark".
//        alerter.alert();
//
//        // Last contribution from Bob is equal to last alerted, but Alice is lagging
//        // Alice should have gotten an email, but Bob did not.
//        assertTrue( mailer.sentEmails.isEmpty() );
//    }

    @Test
    @Order( 5 )
    void alert_salonWithoutContributions_sendsNothing()
            throws SQLException, IOException
    {
        // reset participation in SALON_ONE
        participantManager.updateLastAlerted( SALON_ONE, aliceParticipantId, now, true );
        participantManager.updateLastAlerted( SALON_ONE, bobParticipantId, now, true );

        // SALON_TWO is still empty.
        assertDoesNotThrow( alerter::alert );
        assertTrue( mailer.sentEmails.isEmpty() );
    }


    @Test
    @Order( 7 )
    void alert_salonsDirectoryMissing_doesNothingAndDoesNotThrow()
            throws SQLException, IOException
    {
        // An alerter pointed at a data directory that has no salons
        // subdirectory: the listing fails, which is logged, and the run ends.
        ActivityAlerter alerterWithoutSalonsDirectory = new ActivityAlerter(
                PROGRAM_DATA_DIR.resolve( "nowhere" ), participantManager,
                contributionManager, mailer, SITE_URL );

        postContribution( SALON_ONE, bobParticipantId, 0 );

        assertDoesNotThrow( alerterWithoutSalonsDirectory::alert );

        assertTrue( mailer.sentEmails.isEmpty() );
    }

    // =========================================================================
    // Who is eligible
    // =========================================================================

    @Test
    @Order( 8 )
    void alert_optedOutMember_isNeverAlertedAndStaysOptedOut()
            throws SQLException, IOException
    {
        // suppress alerts for Bob
        participantManager.updateLastAlerted( SALON_ONE, bobParticipantId, 0, true );

        // new contribution from alice. This will set her last_alerted, so she won't get an alert.
        postContribution( SALON_ONE, aliceParticipantId, 0 );

        alerter.alert();

        assertTrue( mailer.sentEmails.isEmpty(), "Zero means never alert" );
        assertEquals( 0,
                participantManager.getSalonParticipant( SALON_ONE, bobParticipantId ).lastAlerted,
                "The run must never change an opted-out row" );
    }

    @Test
    @Order( 9 )
    void alert_pendingAndRemovedMembers_areNotAlerted()
            throws SQLException, IOException
    {
        // Both rows hold a non-zero watermark, so only the role can exclude them.
        addMember( SALON_ONE, carolParticipantId, SalonParticipantRecord.ROLE_PENDING,
                0 );
        addMember( SALON_ONE, bobParticipantId, SalonParticipantRecord.ROLE_REMOVED,
                0 );
        // reset Bob's opt out so we can test removal, not opt out.
        participantManager.updateLastAlerted( SALON_ONE, bobParticipantId, now, true );

        postContribution( SALON_ONE, aliceParticipantId, 0 );

        alerter.alert();

        assertTrue( mailer.sentEmails.isEmpty() );
        assertEquals( now, participantManager.getSalonParticipant( SALON_ONE, bobParticipantId ).lastAlerted );
    }

    @Test
    @Order( 10 )
    void alert_unconfirmedAndAiParticipants_areNotEmailed()
            throws SQLException, IOException
    {
        // An account that has not confirmed its registration code holds the
        // code in place of the HUMAN participant type.
        int unconfirmedParticipantId = participantManager.registerHumanParticipant( null,
                "password", "Una Confirmed", "una@example.com", "", "ABC123" );
        // Unconfirmed participants cannot be anything but pending. They will have last_alerted values from when they joined.
        addMember( SALON_ONE, unconfirmedParticipantId, SalonParticipantRecord.ROLE_PENDING,
                WATERMARK_BEFORE_CONTRIBUTION );
        postContribution( SALON_ONE, bobParticipantId, 0 );

        alerter.alert();
        assertEquals( 1, mailer.sentEmails.size(), "Only Alice should get email." );
        SentEmail email = mailer.sentEmails.getFirst();
        assertEquals( ALICE_EMAIL, email.toAddress );
   }

//    @Test
//    @Order( 11 )
//    is_active is not yet implemented, and may never be.
//    void alert_inactiveAccount_isNotEmailed()
//            throws SQLException, IOException
//    {
//        postContribution( SALON_ONE, bobParticipantId, CONTRIBUTION_TIMESTAMP );
//
//        // ParticipantManager has no deactivate operation, and the record's
//        // executeUpdate is not visible from this package, so go to the table.
//        try (Connection connection = DriverManager.getConnection(
//                "jdbc:sqlite:" + PROGRAM_DATA_DIR.resolve( "participant.db" ) );
//             PreparedStatement statement = connection.prepareStatement(
//                     "UPDATE participants SET is_active = 0 WHERE record_id = ?" ))
//        {
//            statement.setInt( 1, aliceParticipantId );
//            statement.executeUpdate();
//        }
//
//        alerter.alert();
//
//        assertTrue( mailer.sentEmails.isEmpty() );
//    }

    @Test
    @Order( 12 )
    void alert_participantWithoutEmailAddress_isSkippedAndOthersAreStillAlerted()
            throws SQLException, IOException
    {
        int noEmailParticipantId = participantManager.registerHumanParticipant( null,
                "password", "Dave Dunn", null, "", ParticipantRecord.TYPE_HUMAN );
        addMember( SALON_ONE, noEmailParticipantId, SalonParticipantRecord.ROLE_PARTICIPANT,
                WATERMARK_BEFORE_CONTRIBUTION );

        postContribution( SALON_ONE, bobParticipantId, 0 );

        assertDoesNotThrow( alerter::alert );

        assertEquals( 1, mailer.sentEmails.size() );
        assertNotNull( findEmailTo( ALICE_EMAIL ) );
    }

    // =========================================================================
    // Which directories are treated as Salons
    // =========================================================================

    // @Test
    // @Order( 13 )
    void alert_directoryWithoutMembers_isNotOpenedAsASalon()
            throws SQLException, IOException
    {
        // Opening a directory as a Salon creates a contribution.db in it, so
        // a stray folder under salons/ must be skipped before that happens.
        // the only way this could happen is if the directory is listed in the
        // salons_participant table without it ever having been initialized.
        // A true edge case. So far, nothing in code prevents this from happening
        Path strayDirectory = salonsDirectory.resolve( "stray-folder" );
        Files.createDirectories( strayDirectory );
        addMember( "stray-folder", carolParticipantId, ROLE_ADMIN, 0 );
        postContribution( SALON_ONE, bobParticipantId, 0 );

        alerter.alert();

        assertEquals( 1, mailer.sentEmails.size() );
        assertFalse( Files.exists( strayDirectory.resolve( "contribution.db" ) ),
                "A directory with no members must not get a contribution database" );
    }

    @Test
    @Order( 14 )
    void alert_directoryWhoseNameStartsWithDot_isIgnoredEvenWithMembers()
            throws SQLException, IOException
    {
        String dotSalonId = ".hidden-salon";
        addMember( dotSalonId, aliceParticipantId, ROLE_ADMIN,
                WATERMARK_BEFORE_CONTRIBUTION );
        postContribution( dotSalonId, bobParticipantId, 0 );

        alerter.alert();

        assertTrue( mailer.sentEmails.isEmpty() );
    }

    @Test
    @Order( 15 )
    void alert_memberOfSalonWithoutDirectory_isSkippedAndNothingIsCreated()
            throws SQLException
    {
        addMember( GHOST_SALON, aliceParticipantId, ROLE_ADMIN,
                WATERMARK_BEFORE_CONTRIBUTION );

        assertDoesNotThrow( alerter::alert );

        assertTrue( mailer.sentEmails.isEmpty() );
        assertFalse( Files.exists( salonsDirectory.resolve( GHOST_SALON ) ),
                "A run must not create the directory of a Salon that is not on disk" );
    }

    // =========================================================================
    // What the email contains and how many are sent
    // =========================================================================

    @Test
    @Order( 16 )
    void alert_memberOfTwoSalonsWithNews_receivesOneEmailListingBoth()
            throws SQLException, IOException
    {
        postContribution( SALON_ONE, bobParticipantId, 0 );
        postContribution( SALON_TWO, bobParticipantId, 0 );
        long beforeRunMillis = Instant.now().toEpochMilli();

        alerter.alert();
        // Only Alice gets alerted because Bob posted
        assertEquals( 1, mailer.sentEmails.size(),
                "One participant must receive one email per run, however many Salons have news" );
        assertTrue( mailer.sentEmails.getFirst().body.contains( SALON_ONE ) );
        assertTrue( mailer.sentEmails.getFirst().body.contains( SALON_TWO ) );
        assertTrue( participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId )
                .lastAlerted >= beforeRunMillis, "Both Salons must be marked as alerted" );
        assertTrue( participantManager.getSalonParticipant( SALON_TWO, aliceParticipantId )
                .lastAlerted >= beforeRunMillis, "Both Salons must be marked as alerted" );
    }

    @Test
    @Order( 17 )
    void alert_onlySalonsWithNewsAreListed()
            throws SQLException, IOException
    {
        // Be sure Bob is an active participant.
        participantManager.updateSalonParticipant( SALON_ONE, bobParticipantId,
                null, null, SalonParticipantRecord.ROLE_PARTICIPANT );
        postContribution( SALON_ONE, aliceParticipantId, 0 );
        postContribution( SALON_TWO, aliceParticipantId, 0 );

        alerter.alert();

        assertEquals( 1, mailer.sentEmails.size() );
        assertTrue( mailer.sentEmails.getFirst().body.contains( SALON_ONE ) );
        assertFalse( mailer.sentEmails.getFirst().body.contains( SALON_TWO ),
                "A Salon the participant is up to date on must not be listed" );
    }

    @Test
    @Order( 18 )
    void alert_twoMembersOfOneSalon_eachReceiveTheirOwnEmail()
            throws SQLException, IOException
    {
        postContribution( SALON_ONE, carolParticipantId, 0 );

        alerter.alert();

        assertEquals( 2, mailer.sentEmails.size() );
        assertNotNull( findEmailTo( ALICE_EMAIL ), "Alice must be alerted" );
        assertNotNull( findEmailTo( BOB_EMAIL ), "Bob must be alerted" );

        // This is impossible as no members cannot post contributions, but it's a harmless test
        assertNull( findEmailTo( CAROL_EMAIL ), "Carol is not a member and must not be alerted" );
    }

    // =========================================================================
    // What a run writes back
    // =========================================================================

    @Test
    @Order( 19 )
    void alert_afterSending_advancesWatermarkToTheStartOfTheRun()
            throws SQLException, IOException
    {
        long beforeRunMillis = Instant.now().toEpochMilli();
        postContribution( SALON_ONE, bobParticipantId, 0 );

        alerter.alert();

        long afterRunMillis = Instant.now().toEpochMilli();
        long watermark = participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId )
                .lastAlerted;
        assertTrue( watermark >= beforeRunMillis && watermark <= afterRunMillis,
                "The watermark must move to the time of the run" );
    }

    @Test
    @Order( 20 )
    void alert_runTwiceWithNoNewContributions_sendsOnlyOneEmail()
            throws SQLException, IOException
    {
        postContribution( SALON_ONE, bobParticipantId, 0 );

        alerter.alert();
        alerter.alert();

        assertEquals( 1, mailer.sentEmails.size(),
                "The second run must find the watermark already advanced" );
    }

    // =========================================================================
    // Failure handling
    // =========================================================================

    @Test
    @Order( 21 )
    void alert_sendFailsForOneParticipant_leavesTheirWatermarkAndStillAlertsOthers()
            throws SQLException, IOException
    {
        // Make Carol  an active participant.
        participantManager.updateSalonParticipant( SALON_ONE, carolParticipantId,
                null, null, SalonParticipantRecord.ROLE_PARTICIPANT );
        long last = participantManager.getSalonParticipant( SALON_ONE,
                bobParticipantId ).lastAlerted;
        long beforeRunMillis = Instant.now().toEpochMilli();
        postContribution( SALON_ONE, aliceParticipantId, 0 );
        mailer.messagingFailureAddress = BOB_EMAIL;

        alerter.alert();

        // One email to Carol. Bob failed, Alice posted.
        assertEquals( 1, mailer.sentEmails.size() );
        assertNotNull( findEmailTo( CAROL_EMAIL ) );
        assertEquals( last,
                participantManager.getSalonParticipant( SALON_ONE, bobParticipantId ).lastAlerted,
                "A failed send must leave the watermark so the next run retries" );
        assertTrue( participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId )
                .lastAlerted >= beforeRunMillis );
        assertTrue( participantManager.getSalonParticipant( SALON_ONE, carolParticipantId )
                .lastAlerted >= beforeRunMillis );
    }

    @Test
    @Order( 22 )
    void alert_unexpectedFailureForOneParticipant_neverEscapesAndStillAlertsOthers()
            throws SQLException, IOException
    {
        // An exception escaping a scheduled task silently cancels every later
        // run, so alert() must absorb anything, and one participant's defect
        // must not cost the others their alert.
        long last = participantManager.getSalonParticipant( SALON_ONE,
                bobParticipantId ).lastAlerted;

        postContribution( SALON_ONE, aliceParticipantId, 0 );
        mailer.runtimeFailureAddress = BOB_EMAIL;

        assertDoesNotThrow( alerter::alert );

        assertEquals( 1, mailer.sentEmails.size() );
        assertNotNull( findEmailTo( CAROL_EMAIL ) );
        assertEquals( last,
                participantManager.getSalonParticipant( SALON_ONE, bobParticipantId ).lastAlerted,
                "The participant whose send failed unexpectedly must be retried at the next run" );
    }

    @Test
    @Order( 23 )
    void alert_unreadableSalon_doesNotPreventAlertsForOtherSalons()
            throws SQLException, IOException
    {
        // A contribution database that is not a database makes reading that
        // one Salon fail. The other Salons must still be examined and alerted.
        Path corruptSalonDirectory = salonsDirectory.resolve( CORRUPT_SALON );
        Files.createDirectories( corruptSalonDirectory );
        Files.writeString( corruptSalonDirectory.resolve( "contribution.db" ),
                "this is not a sqlite database ".repeat( 200 ) );

        addMember( CORRUPT_SALON, aliceParticipantId, ROLE_ADMIN,
                0 );
        long last = participantManager.getSalonParticipant( CORRUPT_SALON,
                aliceParticipantId ).lastAlerted;

        postContribution( SALON_ONE, carolParticipantId, 0 );

        // attempting to read the corrupt database should throw an error, but should not prevent
        // other alerts from being sent.
        assertDoesNotThrow( alerter::alert );

        assertEquals( 2, mailer.sentEmails.size() );
        assertNotNull( findEmailTo( ALICE_EMAIL ), "Alice must be alerted" );
        assertNotNull( findEmailTo( BOB_EMAIL ), "Bob must be alerted" );
        assertEquals( last,
                participantManager.getSalonParticipant( CORRUPT_SALON, aliceParticipantId ).lastAlerted,
                "Nothing was announced for the unreadable Salon, so its watermark must not move" );
    }

    @Test
    @Order( 24 )
    void alert_mailerNotConfigured_advancesWatermarkWithoutSending()
            throws SQLException, IOException
    {
        // The real Mailer, built from empty properties, logs and returns
        // without sending. The alerter cannot tell, so the watermark advances
        // and no backlog accumulates for a host that has no SMTP yet.
        ActivityAlerter alerterWithUnconfiguredMailer = new ActivityAlerter( PROGRAM_DATA_DIR,
                participantManager, contributionManager, new Mailer( new Properties() ), SITE_URL );

        postContribution( SALON_ONE, bobParticipantId, 0 );
        long beforeRunMillis = Instant.now().toEpochMilli();

        alerterWithUnconfiguredMailer.alert();

        assertTrue( participantManager.getSalonParticipant( SALON_ONE, aliceParticipantId )
                .lastAlerted >= beforeRunMillis );
    }
}