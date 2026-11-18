package com.passkeysoft.digitalsalon.core;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import org.jetbrains.annotations.NotNull;

public class Helpers
{
    private static final Logger log = Logger.getLogger( DigitalSalon.class.getName() );

    /**
     * Deletes a directory and everything beneath it. Symbolic links are deleted, never
     * followed. Read-only files, such as Subversion's pristine copies on Windows, are made
     * writable first. Entries that cannot be deleted are logged and skipped; the rest of
     * the tree is still deleted.
     *
     * @return the paths, relative to root, that could not be deleted; an empty path means root
     *         itself. Empty if the tree is gone or never existed.
     */
    public static List<Path> deleteDirectoryTree( Path root )
    {
        if (!Files.exists( root, LinkOption.NOFOLLOW_LINKS ))
        {
            return List.of( root );
        }
        List<Path> failures = new ArrayList<>();
        try
        {
            Files.walkFileTree( root, new SimpleFileVisitor<>()
            {
                @Override
                public @NotNull FileVisitResult visitFile( Path file, BasicFileAttributes attributes )
                {
                    file.toFile().setWritable( true );
                    if (!deleteQuietly( file ))
                        failures.add( root.relativize( file ) );
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NotNull FileVisitResult visitFileFailed( Path file, IOException failure )
                {
                    log.warning( "deleteDirectoryTree: cannot read " + file + ": " + failure.getMessage() );
                    failures.add( root.relativize( file ) );
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public @NotNull FileVisitResult postVisitDirectory( Path directory, IOException failure )
                {
                    if (null != failure)
                    {
                        log.warning( "deleteDirectoryTree: cannot list " + directory + ": " + failure.getMessage() );
                    }
                    if (!deleteQuietly( directory ))
                        failures.add( root.relativize( directory ) );
                    return FileVisitResult.CONTINUE;
                }
            } );
        }
        catch (IOException e)       // only from walkFileTree itself; the visitor never throws
        {
            log.warning( "deleteDirectoryTree: walk of " + root + " failed: " + e.getMessage() );
            failures.add( root.relativize( root ) );
        }
        return failures;
    }

    private static boolean deleteQuietly( Path path )
    {
        try
        {
            Files.delete( path );
            return true;
        }
        catch (IOException e)
        {
            log.warning( "deleteDirectoryTree: cannot delete " + path + ": " + e.getMessage() );
            return false;
        }
    }
}
