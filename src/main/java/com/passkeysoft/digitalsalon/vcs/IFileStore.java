package com.passkeysoft.digitalsalon.vcs;

import com.passkeysoft.digitalsalon.dto.VcsUser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import org.tmatesoft.svn.core.SVNException;

/**
 * Factory and abstraction for Salon file storage reads.
 *
 * <p>Each Salon directory may optionally contain a plain text file named
 * {@code storageUri} whose single line is a storage backend URI. The
 * {@link #build(Path,List)} factory method reads that file and constructs the
 * appropriate implementation:</p>
 *
 * <ul>
 *   <li>URI beginning with {@code svn://} or {@code file:///} →
 *       {@link SvnFileStore} backed by an SVNKit repository connection</li>
 *   <li>No {@code storageUri} file, empty file, or unrecognized URI →
 *       {@link FilesystemFileStore} rooted at the Salon directory itself</li>
 * </ul>
 *
 * <p>Future storage backends (e.g. {@code git://}) can be added by
 * extending the URI prefix dispatch in {@link #build(Path,List)}.</p>
 *
 * <p>Both text and binary reads are supported. {@link #read} returns a
 * UTF-8 string and is appropriate for instruction files and other text
 * content. {@link #readBytes} returns raw bytes and is appropriate for
 * binary files such as PDFs that will be uploaded to a provider's file
 * storage API.</p>
 *
 * <p>Implementations that hold external resources (SVN repository
 * connections) implement {@link AutoCloseable}. Callers should use
 * try-with-resources to ensure timely cleanup:</p>
 * <pre>
 *   try ( IFileStore fileStore = FileStore.build( salonDirectory ) )
 *   {
 *       llm.hydrateFileReferences( request, fileStore, apiKey );
 *   }
 * </pre>
 */
public abstract class IFileStore implements AutoCloseable
{
    static final Logger log = Logger.getLogger( IFileStore.class.getName() );

    private static final ConcurrentHashMap<Path, ReentrantLock> salonLocks = new ConcurrentHashMap<>();

    /** Root directory for all relative path reads and writes. */
    protected final Path root;

    /** Shared by every FileStore instance rooted at the same directory. */
    protected final ReentrantLock salonLock;

    public static ReentrantLock lockFor( Path salonDirectory )
    {
        return salonLocks.computeIfAbsent(
                salonDirectory.toAbsolutePath().normalize(),
                unused -> new ReentrantLock() );
    }

    // The user owning this instance. Typically, the first user in the list.
    protected final VcsUser vcsUser;

    protected IFileStore( Path root, List<VcsUser> vcsUsers )
    {
        this.root = root.toAbsolutePath().normalize();
        this.salonLock = lockFor( this.root );
        if (null != vcsUsers)
            vcsUser = vcsUsers.getFirst();
        else
            vcsUser = new VcsUser( "MCP", null, null );
    }


    // -------------------------------------------------------------------------
    // Nested types
    // -------------------------------------------------------------------------

    /**
     * A file in the store, with the size and last-modified time the store records for it.
     *
     * @param name         the file name, relative to the store root
     * @param sizeBytes    the size in bytes, or -1 if the store does not record it
     * @param lastModified the last-modified time, or null if the store does not record it
     */
    public record FileEntry( String name, long sizeBytes, Instant lastModified ) {}


    // -------------------------------------------------------------------------
    // Factory method
    // -------------------------------------------------------------------------

    /**
     * Constructs the appropriate {@link IFileStore} implementation for the
     * given Salon directory.
     *
     * <p>Reads {@code salonDirectory/storageUri} to determine the backend:</p>
     * <ul>
     *   <li>If the file exists and contains a URI beginning with {@code svn://}
     *       or {@code file:///}, constructs a {@link SvnFileStore} for that
     *       repository URL. If SVNKit fails to connect, logs the error and
     *       falls back to {@link FilesystemFileStore}.</li>
     *   <li>Otherwise, constructs a {@link FilesystemFileStore} rooted at
     *       {@code salonDirectory}.</li>
     * </ul>
     *
     * @param salonDirectory the absolute path to the Salon's data directory;
     *                       this is also the root for filesystem fallback reads
     * @return a FileStore appropriate for this Salon's storage configuration;
     *         never null
     */
    public static IFileStore build( Path salonDirectory, List<VcsUser> vcsUsers )
    {
        if (null == vcsUsers)
            vcsUsers = List.of( new VcsUser( "MCP", null, null ));
        Path svnPath = salonDirectory.resolve( "files" ).resolve( ".svn" );
        if ( Files.exists( svnPath ) && Files.isDirectory( svnPath ) )
        {
            try
            {
                return new SvnFileStore( salonDirectory, vcsUsers );
            }
            catch ( IOException | SVNException ioException )
            {
                System.err.println( "FileStore.build: failed to read storageUri "
                        + "in " + salonDirectory + ": " + ioException.getMessage()
                        + " — falling back to FilesystemFileStore" );
            }
        }

        try
        {
            // Default: read directly from the Salon directory on the local filesystem.
            return new FilesystemFileStore( salonDirectory.resolve( "files" ), vcsUsers );
        }
        catch (IOException ignore) {}
        return new NullFileStore( salonDirectory, vcsUsers );
    }


    // -------------------------------------------------------------------------
    // Abstract methods
    // -------------------------------------------------------------------------

    /**
     * Returns {@code FileEntry}s for of all files available in this store,
     * excluding hidden directories.
     *
     * @return list of filenames; never null, may be empty
     * @throws IOException if the listing fails
     */
    public abstract List<FileEntry> listFiles() throws IOException;


    /**
     * Reads the text content of the file at the given path as a UTF-8 string.
     *
     * <p>Suitable for instruction files and other text content. For binary
     * files (PDFs, images, etc.) use {@link #readBytes} instead to avoid
     * data corruption from UTF-8 interpretation of arbitrary byte sequences.</p>
     *
     * <p>The path is interpreted relative to the storage root configured at
     * construction time. For {@link SvnFileStore} this is a repository-relative
     * path; for {@link FilesystemFileStore} this is relative to the Salon
     * directory.</p>
     *
     * @param path path to the file, relative to the storage root
     * @return the file content as a UTF-8 string, or {@code null} if the
     *         file does not exist at that path
     */
    public abstract String read( String path );

    /**
     * Reads the raw byte content of the file at the given path.
     *
     * <p>Suitable for binary files (PDFs, images, etc.) that will be
     * uploaded directly to a provider's file storage API. Text files may
     * also be read via this method — the bytes will reflect the file's
     * on-disk encoding.</p>
     *
     * @param path path to the file, relative to the storage root
     * @return the raw file bytes, or {@code null} if the file does not
     *         exist at that path
     */
    public abstract byte[] readBytes( String path );

    /**
     * Writes the given text content to the file at the specified path,
     * creating parent directories as needed.
     *
     * <p>The path is interpreted relative to the storage root configured
     * at construction time. For {@link SvnFileStore} this operation is
     * not supported and throws {@link UnsupportedOperationException}.
     * For {@link FilesystemFileStore} the file is written to the local
     * filesystem.</p>
     *
     * @param path    path to the file, relative to the storage root
     * @param content the UTF-8 text content to write
     */
    public abstract void write( String path, String content );

    /**
     * Writes the given raw bytes to the file at the specified path,
     * creating parent directories as needed.
     *
     * <p>Suitable for binary files such as PDFs and images. The path is
     * interpreted relative to the storage root configured at construction
     * time. For {@link SvnFileStore} this operation is not supported
     * and throws {@link UnsupportedOperationException}. For
     * {@link FilesystemFileStore} the file is written to the local
     * filesystem.</p>
     *
     * @param path  path to the file, relative to the storage root
     * @param bytes the raw bytes to write
     */
    public abstract void write( String path, byte[] bytes );

    //----------------
    // concrete methods
    //--------------------
    /**
     * Resolves {@code path} against {@code root} and normalizes it, then
     * verifies the result is still inside {@code root}.
     *
     * <p>Handles both known escape routes with the same check: a relative
     * path containing {@code ../} segments is caught by normalization no
     * longer starting with {@code root}; an absolute path is caught the
     * same way, since {@link Path#resolve} returns an absolute argument
     * unchanged, ignoring {@code root} — the resulting path then also
     * fails the {@code startsWith( root )} check.</p>
     *
     * @param path the path to resolve, relative or absolute
     * @return the resolved, normalized path if it is inside {@code root},
     *         or {@code null} if it is not
     */
    Path resolveWithinRoot( Path path )
    {
        Path normalizedRoot = root.normalize();
        Path target = root.resolve( path ).normalize();

        if ( !target.startsWith( normalizedRoot ) )
        {
            System.err.println( "FilesystemFileReader: rejected path outside root: " + path );
            return null;
        }
        return target;
    }

    Path resolveWithinRoot( String path )
    {
        try
        {
            return resolveWithinRoot( Path.of( path ) );
        }
        catch (InvalidPathException e) { return null; }
    }

    // usually no-op but should be overridden by extenders
    /**
     * Releases any resources held by this FileStore. The default
     * implementation does nothing; subclasses that hold external
     * connections (e.g. SVN repository sessions) override this method.
     */
    @Override
    public abstract void close();

    public abstract void cleanup();

    /**
     // ---- support for WebDAV interface
     / * *
     * for removeObject
     * @ param path
     * /
    public abstract void delete( String path )
            throws IOException;

    public abstract boolean createFolder( String path )
            throws IOException;

    / **
     *  for getChildrenNames. One level, folders included, hidden names excluded.
     * /
    public abstract List<FileEntry> listChildren( String folder )
            throws IOException;


     public abstract FileEntry getFileEntry( String path );

     public void begin()
    {
    }

    public void commit()
    {
    }

    public void rollback()
    {
    }
     */
}
