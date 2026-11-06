package com.passkeysoft.digitalsalon.vcs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.tmatesoft.svn.core.SVNException;

/**
 * Factory and abstraction for Salon file storage reads.
 *
 * <p>Each Salon directory may optionally contain a plain text file named
 * {@code storageUri} whose single line is a storage backend URI. The
 * {@link #build(Path,String,String)} factory method reads that file and constructs the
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
 * extending the URI prefix dispatch in {@link #build(Path,String,String)}.</p>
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
 *   try ( FileStore fileStore = FileStore.build( salonDirectory ) )
 *   {
 *       llm.hydrateFileReferences( request, fileStore, apiKey );
 *   }
 * </pre>
 */
public abstract class FileStore implements AutoCloseable
{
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
     * Constructs the appropriate {@link FileStore} implementation for the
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
    public static FileStore build( Path salonDirectory, String username, String password )
    {
        Path svnPath = salonDirectory.resolve( "files" ).resolve( ".svn" );
        if ( Files.exists( svnPath ) && Files.isDirectory( svnPath ) )
        {
            try
            {
                return new SvnFileStore( salonDirectory.resolve( "files" ), username, password );
            }
                /*
                String uri = Files.readString( storageUriFile ).strip();
                if (!uri.isBlank())
                {
                    if (uri.startsWith( "svn://" ) || uri.startsWith( "file:///" ))
                    {
                        try
                        {
                            return new SvnFileStore( uri, username, password );
                        }
                        catch (org.tmatesoft.svn.core.SVNException svnException)
                        {
                            System.err.println( "FileStore.build: SVNKit failed to "
                                    + "connect to '" + uri + "' for salon directory "
                                    + salonDirectory + ": " + svnException.getMessage()
                                    + " — falling back to FilesystemFileStore" );
                        }
                    }
                }
            }
            */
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
            return new FilesystemFileStore( salonDirectory.resolve( "files" ) );
        }
        catch (IOException ignore) {}
        return new NullFileStore();
    }


    // -------------------------------------------------------------------------
    // Abstract methods
    // -------------------------------------------------------------------------

    /**
     * Returns (@code FileEntry}s for of all files available in this store,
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
     * Releases any resources held by this FileStore. The default
     * implementation does nothing; subclasses that hold external
     * connections (e.g. SVN repository sessions) override this method.
     */
    @Override
    public void close()
    {
        // Default: no resources to release.
    }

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
    public abstract void write( Path path, String content );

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
    public abstract void write( Path path, byte[] bytes );}
