package com.passkeysoft.digitalsalon.vcs;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.tmatesoft.svn.core.SVNDepth;
import org.tmatesoft.svn.core.SVNException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.tmatesoft.svn.core.SVNLogEntry;
import org.tmatesoft.svn.core.SVNLock;
import org.tmatesoft.svn.core.SVNNodeKind;
import org.tmatesoft.svn.core.SVNURL;
import org.tmatesoft.svn.core.io.SVNRepository;
import org.tmatesoft.svn.core.io.SVNRepositoryFactory;
import org.tmatesoft.svn.core.wc.SVNClientManager;
import org.tmatesoft.svn.core.wc.SVNRevision;
import org.tmatesoft.svn.core.wc.SVNWCUtil;

import static com.passkeysoft.digitalsalon.core.Helpers.deleteDirectoryTree;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link SvnFileStore}, {@link FilesystemFileStore},
 * and the {@link IFileStore#build(Path, List)} factory.
 *
 * <h2>Test groups</h2>
 * <ul>
 *   <li>Tests 1–9: {@link FilesystemFileStore} reading from the local filesystem</li>
 *   <li>Tests 17–20: {@link IFileStore#build} factory — correct implementation
 *       selected based on {@code storageUri} file presence and content</li>
 *   <li>Tests 10–15: {@link SvnFileStore} via {@code file:///} local repository</li>
 *   <li>Tests 21–26: {@link SvnFileStore} via remote {@code svn://} server.
 *       Skipped unless {@code digitalsalon.test.svn.remote.url} system property
 *       or {@code DIGITALSALON_TEST_SVN_REMOTE_URL} environment variable is set.</li>
 * </ul>
 *
 * <h2>Repository structure (used by tests 1–10 and 17–20)</h2>
 * <pre>
 *   /ClaudeClient.md                          (provider-specific root instruction)
 *   /default.md                               (default root instruction)
 *   /salons/test-salon-shared/ClaudeClient.md (provider-specific Salon instruction)
 *   /salons/test-salon-shared/default.md      (default Salon instruction)
 *   /salons/test-salon-shared/yaddatest.pdf   (binary file)
 * </pre>
 *
 * <h2>Filesystem mirror (used by tests 11–16)</h2>
 * <p>The same directory structure is mirrored at
 * {@code src/test/resources/testdata/fs-mirror/} on the local filesystem.
 * Tests verify that {@link FilesystemFileStore} reads this structure correctly.</p>
 *
 * <p>The remote repository (tests 21–26) must contain the same structure as
 * the local file:/// repository.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class SvnFileReaderTest
{
    // -------------------------------------------------------------------------
    // Shared constants
    // -------------------------------------------------------------------------

    static final String SALON_ID = "salons/test-salon-shared";

    /**
     * Root directory of the filesystem mirror, used by FilesystemFileReader
     * tests. Must mirror the SVN repository structure.
     */
    static final Path FS_MIRROR_ROOT =
            Path.of( "src/test/resources/testdata" ).toAbsolutePath();

    /**
     * A scratch directory used by factory tests to create temporary
     * {@code storageUri} files.
     */
    static final Path FACTORY_TEST_DIR =
            Path.of( "src/test/resources/testdata/salons/factory-test-salon" ).toAbsolutePath();


    // -------------------------------------------------------------------------
    // Shared reader instances
    // -------------------------------------------------------------------------

    /** Resolved once in setup; used by tests 1–10. */
    static String localRepositoryUrl;

    /**
     * Remote svn:// URL — null if the system property or environment
     * variable is not set, causing tests 21–26 to be skipped.
     */
    static String remoteRepositoryUrl;

    /** SvnFileReader pointing at the remote svn:// server; null if not configured. */
    static SvnFileStore remoteReader;


    // -------------------------------------------------------------------------
    // Setup
    // -------------------------------------------------------------------------

    @BeforeAll
    static void setup() throws IOException
    {
        deleteDirectoryTree( FACTORY_TEST_DIR );
        deleteDirectoryTree( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon") );
        Files.createDirectories( FACTORY_TEST_DIR );

        // Local file:/// repository.
//        localRepositoryUrl = LOCAL_REPO_PATH.toUri().toString();
        // Filesystem mirror — must exist; tests 11–16 will fail otherwise.
//        fsReader = new FilesystemFileStore( FACTORY_TEST_DIR.resolve( "files" ), null );
//        fsReader.write("existing.txt", Files.readString( FS_MIRROR_ROOT.resolve( "existing.txt" )));

//        reader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
//                new VcsUser( "Lee", "Lee", "pass4ds" )));

        // Factory test scratch directory.
        Path instructions = FACTORY_TEST_DIR.resolve( "instructions" );
        Files.createDirectories( instructions );
        Files.writeString( instructions.resolve( "ClaudeClient.md" ),
                Files.readString( FS_MIRROR_ROOT.resolve( "ClaudeClient.md" )));
        // Files in the salon directory should not be accessible by factory methods.
//        Files.writeString( FACTORY_TEST_DIR.resolve( "hello.txt" ),
//                Files.readString( FS_MIRROR_ROOT.resolve( "hello.txt" )));


        // Remote svn:// repository — optional.
//        remoteRepositoryUrl = "svn://newcloud/projects/digitalsalon/trunk/Docs";
//        if ( remoteRepositoryUrl == null )
//            remoteRepositoryUrl = System.getenv( "DIGITALSALON_TEST_SVN_REMOTE_URL" );
//        if ( remoteRepositoryUrl != null )
//        {
//            String remoteUsername = "lee";   // System.getProperty( "digitalsalon.test.svn.remote.username" );
//            String remotePassword = "novell";   //System.getProperty( "digitalsalon.test.svn.remote.password" );
//            if ( remoteUsername == null )
//                remoteUsername = System.getenv( "DIGITALSALON_TEST_SVN_REMOTE_USERNAME" );
//            if ( remotePassword == null )
//                remotePassword = System.getenv( "DIGITALSALON_TEST_SVN_REMOTE_PASSWORD" );
//            remoteReader = new SvnFileStore( FACTORY_TEST_DIR,
//                    remoteUsername, remotePassword );
//        }
    }

    /** Skips the test body if the remote repository URL is not configured. */
    private void requireRemoteRepository()
    {
        org.junit.jupiter.api.Assumptions.assumeTrue( remoteRepositoryUrl != null,
                "Remote SVN repository URL not configured — test skipped. "
                + "Set digitalsalon.test.svn.remote.url system property or "
                + "DIGITALSALON_TEST_SVN_REMOTE_URL environment variable." );
    }

    // =========================================================================
    // Tests  FilesystemFileStore
    // =========================================================================

    @Test
    @Order( 1 )
    void fs_write_rootFile()
            throws IOException
    {
        try (FilesystemFileStore fsReader = new FilesystemFileStore( FACTORY_TEST_DIR, null ))
        {
            String content = Files.readString( FS_MIRROR_ROOT.resolve( "hello.txt" ) );
            fsReader.write( "hello.txt", content );
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "hello.txt" )));
            assertEquals( content, Files.readString( FACTORY_TEST_DIR.resolve( "hello.txt" )));
        }
    }

    @Test
    @Order( 2 )
    void fs_read_rootFile_returnsContent()
            throws IOException
    {
        try (FilesystemFileStore fsReader = new FilesystemFileStore( FACTORY_TEST_DIR, null ))
        {
            String content = fsReader.read( "hello.txt" );
            assertNotNull( content,
                    "FilesystemFileReader: hello.txt must exist at root" );
            assertFalse( content.isBlank(),
                    "FilesystemFileReader: hello.txt must have non-blank content" );
        }
    }

    @Test
    @Order( 3 )
    void fs_read_salonProviderSpecificFile_returnsContent()
            throws IOException
    {
        try (FilesystemFileStore fsReader = new FilesystemFileStore( FACTORY_TEST_DIR, null ))
        {
            String content = fsReader.read("instructions/ClaudeClient.md" );
            assertNotNull( content,
                    "FilesystemFileReader: Salon-level ClaudeClient.md must exist" );
            assertFalse( content.isBlank(),
                    "FilesystemFileReader: Salon-level ClaudeClient.md must have non-blank content" );
        }
    }

    @Test
    @Order( 4 )
    void fs_read_nonExistentFile_returnsNull()
            throws IOException
    {
        try (FilesystemFileStore fsReader = new FilesystemFileStore( FACTORY_TEST_DIR, null ))
        {
            String content = fsReader.read( "no-such-file.md" );
            assertNull( content,
                    "FilesystemFileReader: read must return null for non-existent file" );
        }
    }

    @Test
    @Order( 5 )
    void fs_read_directoryPath_returnsNull()
            throws IOException
    {
        try (FilesystemFileStore fsReader = new FilesystemFileStore( FACTORY_TEST_DIR, null ))
        {
            String content = fsReader.read( "instructions" );
            assertNull( content,
                    "FilesystemFileReader: read must return null when path is a directory" );
        }
    }

//    @Test
//    @Order( 15 )
//    void fs_readBytes_binaryFile_returnsNonNullNonEmptyBytes()
//    {
//        byte[] bytes = fsReader.readBytes( "subdir/yaddatest.pdf" );
//        assertNotNull( bytes,
//                "FilesystemFileReader: readBytes must return non-null for a binary file" );
//        assertTrue( bytes.length > 0,
//                "FilesystemFileReader: readBytes must return non-empty bytes" );
//    }

//    @Test
//    @Order( 16 )
//    void fs_svn_rootDefaultFiles_haveMatchingContent()
//    {
//        // The filesystem mirror and the SVN repository hold the same files.
//        // Their content must match.
//        String fromSvn = reader.read( "default.md" );
//        String fromFs  = fsReader.read( "default.md" );
//        assertNotNull( fromSvn );
//        assertNotNull( fromFs );
//        assertEquals( fromSvn.strip(), fromFs.strip(),
//                "default.md content must match between SVN and filesystem mirror" );
//    }

    // =========================================================================
    // Tests 10-11: FileReader.build() factory
    // =========================================================================

    @Test
    @Order( 10 )
    void factory_noDotSvn_returnsFilesystemFileStore()
    {
        try ( IFileStore fr = IFileStore.build( FACTORY_TEST_DIR, null ))
        {
            assertFalse(fr instanceof SvnFileStore,
                    "build() must return FilesystemFileReader when .svn is absent" );
            // build must create files directory.
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "files" ) ));
        }
    }

    @Test
    @Order( 11 )
    void factory_FilesystemFileStoreWritesFile()        // Must write to the files subdirectory
            throws IOException
    {
        try (IFileStore fsReader = IFileStore.build( FACTORY_TEST_DIR, null )) // new FilesystemFileStore( FACTORY_TEST_DIR.resolve( "files" ), null );
        {
            fsReader.write( "existing.txt",
                    Files.readString( FS_MIRROR_ROOT.resolve( "existing.txt" )));
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "files/existing.txt" )));
        }
    }

    @Test
    @Order( 12 )
    void svnFileStore_convertsFileStore()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "files/.svn" ) ) );
            assertTrue( Files.exists( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ) ) );
        }
    }

    // -------------------------------------------------------------------------
    // Tests 13- : null return cases
    // -------------------------------------------------------------------------

    @Test
    @Order( 13 )
    void svn_read_nonExistentFile_returnsNull()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            String content = svnReader.read( "no-such-file.md" );
            assertNull( content,
                    "read must return null for a path that does not exist" );
        }
    }

    @Test
    @Order( 14 )
    void svn_read_nonExistentSalonFile_returnsNull()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            String content = svnReader.read( SALON_ID + "/GeminiClient.md" );
            assertNull( content,
                    "read must return null for a Salon-level path that does not exist" );
        }
    }

    // -------------------
    // Support files, such as those in the root or instructions are excluded from the SvnFileStore.
    // -----------------------
    @Test
    @Order( 15)
    void svn_read_rootDefaultFile_fails()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            String content = svnReader.read( "../hello.txt" );
            assertNull( content,
                    "SvnFileStore must fail to access files outside `files`" );
        }
    }

    @Test
    @Order( 16 )
    void svn_read_rootProviderSpecificFile_returns_null()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            String content = svnReader.read( "../instructions/ClaudeClient.md" );
            assertNull( content,
                    "SvnFileStore must fail to access files outside `files`" );
        }
    }

    // -------------------------------------------------------------------------
    // Test 17-19: binary file read/write
    // -------------------------------------------------------------------------

    @Test
    @Order( 17 )
    void svn_write_binaryFile_succeeds()
            throws IOException, SVNException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.write( "subdir/yaddatest.pdf",
                    Files.readAllBytes( FS_MIRROR_ROOT.resolve( "yaddatest.pdf" ) ) );

            byte[] bytes = svnReader.readBytes( "subdir/yaddatest.pdf" );
            assertNotNull( bytes,
                    "readBytes must return non-null for a binary file" );
            assertTrue( bytes.length > 0,
                    "readBytes must return non-empty bytes for a binary file" );

            SVNRepository repository = SVNRepositoryFactory.create(
                    SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ).toFile() ));
            try
            {
                ByteArrayOutputStream committed = new ByteArrayOutputStream();
                repository.getFile( "subdir/yaddatest.pdf", -1, null, committed );
                assertArrayEquals( Files.readAllBytes( FS_MIRROR_ROOT.resolve( "yaddatest.pdf" ) ),
                        committed.toByteArray(), "HEAD must hold the bytes written" );
            }
            finally
            {
                repository.closeSession();
            }
        }
    }

    @Test
    @Order( 18 )
    void svn_readBytes_binaryFile_returnsNonNullNonEmptyBytes()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            byte[] bytes = svnReader.readBytes( "subdir/yaddatest.pdf" );
            assertNotNull( bytes,
                    "readBytes must return non-null for a binary file" );
            assertTrue( bytes.length > 0,
                    "readBytes must return non-empty bytes for a binary file" );
        }
    }

    @Test
    @Order( 19 )
    void svn_write_unchangedFile_doesntlock()
            throws IOException, SVNException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            SVNRepository repository = SVNRepositoryFactory.create(
                    SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ).toFile() ));
            long oldRev = repository.getLatestRevision();
            svnReader.write( "existing.txt",
                    Files.readAllBytes( FS_MIRROR_ROOT.resolve( "existing.txt" ) ) );

            byte[] bytes = svnReader.readBytes( "existing.txt" );
            assertNotNull( bytes,
                    "readBytes must return non-null" );
            assertTrue( bytes.length > 0,
                    "readBytes must return non-empty bytes for a binary file" );
            try
            {
                assertEquals( oldRev, repository.getLatestRevision(), "No revision change expected");
                assertNull( repository.getLock( "existing.txt" ) );
            }
            finally
            {
                repository.closeSession();
            }
        }
    }

    @Test
    @Order( 20 )
    void svn_write_changedFile_doesntlock()
            throws IOException, SVNException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            SVNRepository repository = SVNRepositoryFactory.create(
                    SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ).toFile() ));
            long oldRev = repository.getLatestRevision();

            svnReader.write( "existing.txt", "new content, longer than old" );

            try
            {
                assertNotEquals( oldRev, repository.getLatestRevision(), "Revision number must change" );
                assertNull( repository.getLock( "existing.txt" ) );
            }
            finally
            {
                repository.closeSession();
            }
        }
    }

    @Test
    @Order( 21 )
    void svn_read_directoryPath_returnsNull()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            // Passing a directory path must return null, not throw.
            String content = svnReader.read( "subdir" );
            assertNull( content,
                    "read must return null when the path is a directory, not a file" );
        }
    }

    @Test
    @Order( 22 )
    void factory_localSvnUri_returnsSvnFileReader()
    {
        try ( IFileStore fr = IFileStore.build( FACTORY_TEST_DIR, null ))
        {
            assertInstanceOf( SvnFileStore.class, fr,
                    "build() must return SvnFileReader when .svn present" );
        }
    }

    @Test
    @Order( 23 )
    void factory_localSvnUri_readsCorrectContent()
    {
        try ( IFileStore fr = IFileStore.build( FACTORY_TEST_DIR, null ))
        {
            assertInstanceOf( SvnFileStore.class, fr );
            String content = fr.read( "existing.txt" );
            assertNotNull( content,
                    "FileReader built from file:/// URI must read existing.txt" );
            assertFalse( content.isBlank(),
                    "default.md read via factory-built FileReader must have non-blank content" );
        }
    }


    // Commits content to path the way a participant would: through a separate working
    // copy beside files/, as user "Participant". Returns the new revision.
    private static long commitAsParticipant( String path, String content )
            throws SVNException, IOException
    {
        Path participantCopy = FACTORY_TEST_DIR.resolve( "participant" );
        SVNClientManager participant = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( "Participant", new char[0] ));
        try
        {
            if (!Files.exists( participantCopy.resolve( ".svn" ) ))
            {
                participant.getUpdateClient().doCheckout(
                        SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn" ).resolve( "factory-test-salon" ).toFile() ),
                        participantCopy.toFile(), SVNRevision.HEAD, SVNRevision.HEAD,
                        SVNDepth.INFINITY, false );
            }
            else
            {
                participant.getUpdateClient().doUpdate( participantCopy.toFile(),
                        SVNRevision.HEAD, SVNDepth.INFINITY, false, false );
            }
            Path target = participantCopy.resolve( path );
            Files.createDirectories( target.getParent() );
            Files.writeString( target, content );
            participant.getWCClient().doAdd( target.toFile(), true, false, true,
                    SVNDepth.EMPTY, true, true );
            return participant.getCommitClient().doCommit( new File[] { participantCopy.toFile() },
                            false, "participant commit", null, null, false, false, SVNDepth.INFINITY )
                    .getNewRevision();
        }
        finally
        {
            participant.dispose();
        }
    }

    // Returns every committed version of path, oldest first.
    private static List<String> committedVersions( String path )
            throws SVNException
    {
        SVNRepository repository = SVNRepositoryFactory.create(
                SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ).toFile() ));
        try
        {
            List<String> versions = new ArrayList<>();
            Collection<SVNLogEntry> history = repository.log( new String[] { path }, null,
                    1, repository.getLatestRevision(), false, false );
            for (SVNLogEntry entry : history)
            {
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                repository.getFile( path, entry.getRevision(), null, content );
                versions.add( content.toString( StandardCharsets.UTF_8 ));
            }
            return versions;
        }
        finally
        {
            repository.closeSession();
        }
    }

    // Returns the kind of node at path in HEAD: FILE, DIR or NONE.
    private static SVNNodeKind kindAtHead( String path )
            throws SVNException
    {
        SVNRepository repository = SVNRepositoryFactory.create(
                SVNURL.fromFile( FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" ).toFile() ));
        try
        {
            return repository.checkPath( path, -1 );
        }
        finally
        {
            repository.closeSession();
        }
    }

    // Returns the owner of the repository lock on path, or null if it is not locked.
    private static String lockOwner( String path )
            throws SVNException
    {
        Path svnPath = FS_MIRROR_ROOT.resolve( "svn/factory-test-salon" );
        SVNRepository repository = SVNRepositoryFactory.create(
                SVNURL.fromFile( svnPath.toFile() ));
        try
        {
            SVNLock lock = repository.getLock( path );
            return null == lock ? null : lock.getOwner();
        }
        finally
        {
            repository.closeSession();
        }
    }

    // Locks path in the repository as user "Participant", through the participant's working copy.
    private static void lockAsParticipant( String path )
            throws SVNException
    {
        Path participantCopy = FACTORY_TEST_DIR.resolve( "participant" );
        SVNClientManager participant = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( "Participant", new char[0] ));
        try
        {
            participant.getUpdateClient().doUpdate( participantCopy.toFile(),
                    SVNRevision.HEAD, SVNDepth.INFINITY, false, false );
            participant.getWCClient().doLock( new File[] { participantCopy.resolve( path ).toFile() },
                    false, "held by a participant" );
        }
        finally
        {
            participant.dispose();
        }
    }

    // =========================================================================
    // Tests 30-35: delete()
    // =========================================================================
/*
    @Test
    @Order( 30 )
    void svn_delete_committedFile_removedFromHeadAndStaysDeleted()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.write( "doomed.txt", "to be deleted" );
            assertEquals( SVNNodeKind.FILE, kindAtHead( "doomed.txt" ),
                    "precondition: doomed.txt must be committed" );

            svnReader.delete( "doomed.txt" );
            assertFalse( Files.exists( FACTORY_TEST_DIR.resolve( "files/doomed.txt" )),
                    "delete must remove the working file" );
            assertEquals( SVNNodeKind.NONE, kindAtHead( "doomed.txt" ),
                    "delete must remove the file from HEAD" );

            // The next update must not bring it back.
            List<String> names = svnReader.listFiles().stream()
                    .map( IFileStore.FileEntry::name ).toList();
            assertFalse( names.contains( "doomed.txt" ),
                    "a deleted file must stay deleted after the next update" );
        }
    }

    @Test
    @Order( 31 )
    void svn_delete_folder_removesFolderAndContents()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.write( "doomed-folder/a.txt", "a" );
            svnReader.write( "doomed-folder/b.txt", "b" );
            assertEquals( SVNNodeKind.DIR, kindAtHead( "doomed-folder" ),
                    "precondition: doomed-folder must be committed" );

            svnReader.delete( "doomed-folder" );
            assertFalse( Files.exists( FACTORY_TEST_DIR.resolve( "files/doomed-folder" )),
                    "delete must remove the folder from the working copy" );
            assertEquals( SVNNodeKind.NONE, kindAtHead( "doomed-folder" ),
                    "delete must remove the folder from HEAD" );
        }
    }

    @Test
    @Order( 32 )
    void svn_delete_fileNotYetInWorkingCopy_updatesThenDeletes()
            throws SVNException, IOException
    {
        // Committed by a participant; the server's working copy has not been updated since.
        commitAsParticipant( "participant-new.txt", "not yet in the server's working copy" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.delete( "participant-new.txt" );
            assertEquals( SVNNodeKind.NONE, kindAtHead( "participant-new.txt" ),
                    "delete must update first, so a file only in HEAD is still deleted" );
            assertFalse( Files.exists( FACTORY_TEST_DIR.resolve( "files/participant-new.txt" )));
        }
    }

    @Test
    @Order( 33 )
    void svn_delete_nonExistentPath_doesNothing()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            assertDoesNotThrow( () -> svnReader.delete( "no-such-file.txt" ));
            assertEquals( SVNNodeKind.NONE, kindAtHead( "no-such-file.txt" ));
        }
    }

    @Test
    @Order( 34 )
    void svn_delete_outsideFilesOrFilesItself_isRefused()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.delete( "../hello.txt" );
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "hello.txt" )),
                    "delete must not reach outside files/" );

            svnReader.delete( "" );
            svnReader.delete( "." );
            assertTrue( Files.exists( FACTORY_TEST_DIR.resolve( "files/existing.txt" )),
                    "delete must never remove files/ itself" );
            assertEquals( SVNNodeKind.FILE, kindAtHead( "existing.txt" ));
        }
    }

    @Test
    @Order( 35 )
    void svn_delete_fileLockedByParticipant_waitsThenStealsAndDeletes()
            throws SVNException, IOException
    {
        commitAsParticipant( "locked.txt", "locked by a participant" );
        lockAsParticipant( "locked.txt" );
        assertEquals( "Participant", lockOwner( "locked.txt" ),
                "precondition: the participant must hold the lock" );

        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.delete( "locked.txt" );     // waits about 30 seconds, then steals the lock
        }
        assertEquals( SVNNodeKind.NONE, kindAtHead( "locked.txt" ),
                "delete must steal the lock and remove the file from HEAD" );
        assertNull( lockOwner( "locked.txt" ),
                "no lock may remain on the deleted path" );
    }
*/

    // =========================================================================
    // Tests 40-44: listFiles(), which commits pending changes and updates first
    // =========================================================================

    @Test
    @Order( 40 )
    void svn_listFiles_listsVersionedFiles_excludesSvnDirectory()
            throws SVNException, IOException
    {
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            List<String> names = svnReader.listFiles().stream()
                    .map( IFileStore.FileEntry::name ).toList();
            assertTrue( names.contains( "existing.txt" ),
                    "listFiles must include existing.txt" );
            assertTrue( names.contains( "subdir/yaddatest.pdf" ),
                    "listFiles must include files in subfolders, with / separators" );
            assertTrue( names.stream().noneMatch( name -> name.contains( ".svn" ) ),
                    "listFiles must not include the working copy's .svn directory" );
            assertFalse( names.contains( "hello.txt" ),
                    "listFiles must not include files outside files/" );
        }
    }

    @Test
    @Order( 41 )
    void svn_listFiles_includesFileCommittedByParticipant()
            throws SVNException, IOException
    {
        commitAsParticipant( "participant.txt", "committed by a participant" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            List<String> names = svnReader.listFiles().stream()
                    .map( IFileStore.FileEntry::name ).toList();
            assertTrue( names.contains( "participant.txt" ),
                    "listFiles must update first, bringing in a participant's new file" );
            assertEquals( "committed by a participant",
                    Files.readString( FACTORY_TEST_DIR.resolve( "files/participant.txt" )));
        }
    }

    @Test
    @Order( 42 )
    void svn_listFiles_commitsPendingLocalChange()
            throws SVNException, IOException
    {
        // A change left uncommitted, as if an earlier commit had failed.
        Files.writeString( FACTORY_TEST_DIR.resolve( "files/existing.txt" ), "uncommitted change" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.listFiles();
        }
        assertEquals( "uncommitted change", committedVersions( "existing.txt" ).getLast(),
                "listFiles must commit a pending local change" );
    }

    @Test
    @Order( 43 )
    void svn_listFiles_outOfDate_participantNewer_bothCommitted_participantOnTop()
            throws SVNException, IOException
    {
        // Ours: uncommitted, and written an hour before the participant's commit.
        Path ours = FACTORY_TEST_DIR.resolve( "files/existing.txt" );
        Files.writeString( ours, "ours, older" );
        Files.setLastModifiedTime( ours, FileTime.from( Instant.now().minus( 1, ChronoUnit.HOURS )));
        commitAsParticipant( "existing.txt", "theirs, newer" );

        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            List<String> names = svnReader.listFiles().stream()
                    .map( IFileStore.FileEntry::name ).toList();
            assertTrue( names.stream().noneMatch( name -> name.endsWith( ".save" ) || name.endsWith( ".new" )),
                    "no .save or .new file may be left in files/" );
        }
        List<String> versions = committedVersions( "existing.txt" );
        assertEquals( "theirs, newer", versions.getLast(),
                "the newer version must end on top" );
        assertEquals( "ours, older", versions.get( versions.size() - 2 ),
                "the older version must be committed just before it" );
        assertEquals( "theirs, newer", Files.readString( ours ),
                "the working file must match HEAD" );
    }

    @Test
    @Order( 44 )
    void svn_listFiles_outOfDate_oursNewer_oursOnTop()
            throws SVNException, IOException
    {
        commitAsParticipant( "existing.txt", "theirs, older" );
        // Ours: uncommitted, and written an hour after the participant's commit.
        Path ours = FACTORY_TEST_DIR.resolve( "files/existing.txt" );
        Files.writeString( ours, "ours, newer" );
        Files.setLastModifiedTime( ours, FileTime.from( Instant.now().plus( 1, ChronoUnit.HOURS )));

        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            List<String> names = svnReader.listFiles().stream()
                    .map( IFileStore.FileEntry::name ).toList();
            assertTrue( names.stream().noneMatch( name -> name.endsWith( ".save" ) || name.endsWith( ".new" )),
                    "no .save or .new file may be left in files/" );
        }
        List<String> versions = committedVersions( "existing.txt" );
        assertEquals( "ours, newer", versions.getLast(),
                "the newer version must end on top" );
        assertEquals( "theirs, older", versions.get( versions.size() - 2 ),
                "the participant's older version must stay in history just before it" );
    }

    // =========================================================================
    // Tests 50-56: cleanup(), recovering from states an interrupted run leaves
    // =========================================================================

    // Locks path through the server's own working copy, as a write interrupted
    // between lockFile() and its commit would leave it.
    private static void lockAsServer( String path )
            throws SVNException
    {
        SVNClientManager server = SVNClientManager.newInstance(
                SVNWCUtil.createDefaultOptions( true ),
                SVNWCUtil.createDefaultAuthenticationManager( "Lee", new char[0] ));
        try
        {
            server.getWCClient().doLock(
                    new File[] { FACTORY_TEST_DIR.resolve( "files" ).resolve( path ).toFile() },
                    false, "left by an interrupted write" );
        }
        finally
        {
            server.dispose();
        }
    }

    // Returns any .save or .new file anywhere in files/, outside .svn.
    private static List<Path> leftovers()
            throws IOException
    {
        try (Stream<Path> paths = Files.walk( FACTORY_TEST_DIR.resolve( "files" )))
        {
            return paths.filter( path -> !path.toString().contains( ".svn" ))
                    .filter( path ->    path.toString().endsWith( ".save" )
                            || path.toString().endsWith( ".new" ))
                    .toList();
        }
    }
    @Test
    @Order( 50 )
    void svn_cleanup_saveLeftBeforeUpdate_oursCommitted()
            throws SVNException, IOException
    {
        // As if updateWorkingDir() stopped after moving ours aside, before the update.
        Path working = FACTORY_TEST_DIR.resolve( "files/existing.txt" );
        Files.writeString( Path.of( working + ".save" ), "ours, saved before a crash" );
        Files.delete( working );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.cleanup();
        }
        assertEquals( "ours, saved before a crash", committedVersions( "existing.txt" ).getLast(),
                "cleanup must commit the saved copy" );
        assertEquals( "ours, saved before a crash", Files.readString( working ));
        assertTrue( leftovers().isEmpty(), "no .save or .new file may be left in files/" );
    }

    @Test
    @Order( 51 )
    void svn_cleanup_saveAndNewLeft_oursThenTheirsOnTop()
            throws SVNException, IOException
    {
        Path working = FACTORY_TEST_DIR.resolve( "files/existing.txt" );
        commitAsParticipant( "existing.txt", "theirs, newer" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.listFiles();      // brings theirs into the working copy
        }
        // As if updateWorkingDir() stopped after moving theirs aside, before restoring ours.
        Files.move( working, Path.of( working + ".new" ));
        Files.writeString( Path.of( working + ".save" ), "ours, older" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.cleanup();
        }
        List<String> versions = committedVersions( "existing.txt" );
        assertEquals( "theirs, newer", versions.getLast(), "theirs must end on top" );
        assertEquals( "ours, older", versions.get( versions.size() - 2 ),
                "ours must be committed just before it" );
        assertEquals( "theirs, newer", Files.readString( working ));
        assertTrue( leftovers().isEmpty(), "no .save or .new file may be left in files/" );
    }

    @Test
    @Order( 52 )
    void svn_cleanup_saveOutOfDate_newDiscarded_updateWorkingDirFinishes()
            throws SVNException, IOException
    {
        Path working = FACTORY_TEST_DIR.resolve( "files/existing.txt" );
        commitAsParticipant( "existing.txt", "theirs, first" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.listFiles();
        }
        Files.move( working, Path.of( working + ".new" ));
        Path saved = Path.of( working + ".save" );
        Files.writeString( saved, "ours, oldest" );
        Files.setLastModifiedTime( saved, FileTime.from( Instant.now().minus( 1, ChronoUnit.HOURS )));
        // A participant commits again before the restart, so our saved copy is now out of date.
        commitAsParticipant( "existing.txt", "theirs, second" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.cleanup();
        }
        List<String> versions = committedVersions( "existing.txt" );
        assertEquals( "theirs, second", versions.getLast(), "the newest version must end on top" );
        assertEquals( "ours, oldest", versions.get( versions.size() - 2 ),
                "ours must still reach the history, through updateWorkingDir()" );
        assertEquals( "theirs, second", Files.readString( working ));
        assertTrue( leftovers().isEmpty(), "the stale .new must be discarded, not committed" );
    }

    @Test
    @Order( 53 )
    void svn_cleanup_releasesServersLeftoverLock()
            throws SVNException, IOException
    {
        lockAsServer( "existing.txt" );
        try
        {
            String answer = lockOwner( "existing.txt" );
            assertNotNull( answer, "precondition: existing.txt must be locked" );
        }
        catch( SVNException ex )
        {
            System.out.println( ex.getErrorMessage().toString());
        }
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, null ))
        {
            svnReader.cleanup();
        }
        assertNull( lockOwner( "existing.txt" ), "cleanup must release a lock left by an interrupted write" );
    }

    @Test
    @Order( 54 )
    void svn_cleanup_leavesParticipantsLockAlone()
            throws SVNException, IOException
    {
        commitAsParticipant( "theirs-locked.txt", "locked by a participant" );
        lockAsParticipant( "theirs-locked.txt" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.cleanup();
        }
        assertEquals( "Participant", lockOwner( "theirs-locked.txt" ),
                "cleanup must release only the server's own lock tokens" );
    }

    @Test
    @Order( 55 )
    void svn_cleanup_leavesVersionedSaveFileAlone()
            throws SVNException, IOException
    {
        commitAsParticipant( "notes.save", "a participant's file, not a leftover" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.listFiles();      // brings it into the working copy, versioned
            svnReader.cleanup();
        }
        assertEquals( "a participant's file, not a leftover",
                Files.readString( FACTORY_TEST_DIR.resolve( "files/notes.save" )));
        assertFalse( Files.exists( FACTORY_TEST_DIR.resolve( "files/notes" )),
                "cleanup must not restore a versioned file that merely ends in .save" );
        assertEquals( SVNNodeKind.FILE, kindAtHead( "notes.save" ));
    }

    @Test
    @Order( 56 )
    void svn_cleanup_commitsFileAddedOutsideStore()
            throws SVNException, IOException
    {
        Files.writeString( FACTORY_TEST_DIR.resolve( "files/fresh.txt" ),
                "dropped into files/ while the server was down" );
        try ( SvnFileStore svnReader = new SvnFileStore( FACTORY_TEST_DIR, List.of(
                new VcsUser( "Lee", "Lee", "pass4ds" ))))
        {
            svnReader.cleanup();
        }
        assertEquals( SVNNodeKind.FILE, kindAtHead( "fresh.txt" ),
                "cleanup must end by committing new files" );
    }
}
