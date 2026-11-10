package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.vcs.IFileStore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;

public class MimeTypeDetector
{
    // Define a maximum number of bytes to read for magic number detection.
    // This should be at least as long as the longest magic number sequence we intend to check,
    // considering offsets. For WAV/WEBP, we check up to 12 bytes. For MP4/MOV, 'ftyp' is at offset 4,
    // so we need to read at least 8 bytes.
    private static final int MAX_MAGIC_NUMBER_BYTES = 12;

    /**
     * Represents a magic number entry for file type detection.
     * Contains the byte sequence to match, a corresponding mask for wildcard bytes,
     * its offset from the beginning of the file, and the corresponding MIME type.
     */
    private static class MagicNumberEntry
    {
        private final byte[] magicBytes;
        private final byte[] mask;
        private final String mimeType;
        private final int offset;

        /**
         * Constructs a new MagicNumberEntry.
         *
         * @param magicBytes The byte sequence to match.
         * @param mask       A mask where 0xFF means the corresponding byte in {@code magicBytes}
         *                   must match exactly, and 0x00 means it's a wildcard (any byte).
         *                   Must be the same length as {@code magicBytes}.
         * @param mimeType   The MIME type associated with this magic number.
         * @param offset     The starting offset in the file where {@code magicBytes} should be found.
         * @throws IllegalArgumentException If {@code magicBytes} and {@code mask} have different lengths.
         */
        public MagicNumberEntry( byte[] magicBytes, byte[] mask, String mimeType, int offset )
        {
            if (magicBytes.length != mask.length)
            {
                throw new IllegalArgumentException( "Magic bytes and mask must have the same length." );
            }
            this.magicBytes = Arrays.copyOf( magicBytes, magicBytes.length );
            this.mask = Arrays.copyOf( mask, mask.length );
            this.mimeType = mimeType;
            this.offset = offset;
        }

        /**
         * Returns a defensive copy of the magic byte sequence.
         *
         * @return The magic byte sequence.
         */
        public byte[] getMagicBytes()
        {
            return Arrays.copyOf( magicBytes, magicBytes.length );
        }

        /**
         * Returns a defensive copy of the mask.
         *
         * @return The mask byte sequence.
         */
        public byte[] getMask()
        {
            return Arrays.copyOf( mask, mask.length );
        }

        /**
         * Returns the MIME type.
         *
         * @return The MIME type string.
         */
        public String getMimeType()
        {
            return mimeType;
        }

        /**
         * Returns the offset where the magic bytes should be found.
         *
         * @return The offset.
         */
        public int getOffset()
        {
            return offset;
        }
    }

    /**
     * Creates a mask where all bytes are significant (0xFF).
     *
     * @param length The length of the mask.
     * @return A byte array filled with 0xFF.
     */
    private static byte[] allSignificantMask( int length )
    {
        byte[] mask = new byte[length];
        Arrays.fill( mask, (byte) 0xFF );
        return mask;
    }

    // Array of known magic number entries. Ordered by specificity or commonality if overlaps exist.
    private static final MagicNumberEntry[] MAGIC_NUMBER_ENTRIES =
    {
            // PNG: 8 bytes
            new MagicNumberEntry(
                    new byte[]{(byte) 0x89, (byte) 0x50, (byte) 0x4E, (byte) 0x47, (byte) 0x0D, (byte) 0x0A, (byte) 0x1A, (byte) 0x0A},
                    allSignificantMask( 8 ), "image/png", 0 ),
            // JPEG (JFIF): 4 bytes prefix
            new MagicNumberEntry( new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0},
                    allSignificantMask( 4 ), "image/jpeg", 0 ),
            // JPEG (Exif): 4 bytes prefix
            new MagicNumberEntry( new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1},
                    allSignificantMask( 4 ), "image/jpeg", 0 ),
            // GIF87a: 6 bytes
            new MagicNumberEntry(
                    new byte[]{(byte) 0x47, (byte) 0x49, (byte) 0x46, (byte) 0x38, (byte) 0x37, (byte) 0x61},
                    allSignificantMask( 6 ), "image/gif", 0 ),
            // GIF89a: 6 bytes
            new MagicNumberEntry(
                    new byte[]{(byte) 0x47, (byte) 0x49, (byte) 0x46, (byte) 0x38, (byte) 0x39, (byte) 0x61},
                    allSignificantMask( 6 ), "image/gif", 0 ),
            // PDF: 4 bytes
            new MagicNumberEntry( new byte[]{(byte) 0x25, (byte) 0x50, (byte) 0x44, (byte) 0x46},
                    allSignificantMask( 4 ), "application/pdf", 0 ),
            // ZIP (common for many office docs, JARs, APKs): 4 bytes
            new MagicNumberEntry( new byte[]{(byte) 0x50, (byte) 0x4B, (byte) 0x03, (byte) 0x04},
                    allSignificantMask( 4 ), "application/zip", 0 ),
            // MP3 (ID3 tag): 3 bytes
            new MagicNumberEntry( new byte[]{(byte) 0x49, (byte) 0x44, (byte) 0x33}, allSignificantMask( 3 ),
                    "audio/mpeg", 0 ), // audio/mpeg is more general for MP3
            // MP3 (MPEG audio frame sync word - less reliable as it can appear later, but common at start): 2 bytes
            new MagicNumberEntry( new byte[]{(byte) 0xFF, (byte) 0xFB}, allSignificantMask( 2 ), "audio/mpeg", 0 ),

            // WAV: RIFF at 0, WAVE at 8. (12 bytes total, 4 bytes in middle are size, so wildcard)
            new MagicNumberEntry(
                    new byte[]{(byte) 0x52, (byte) 0x49, (byte) 0x46, (byte) 0x46, 0x00, 0x00, 0x00, 0x00, (byte) 0x57, (byte) 0x41, (byte) 0x56, (byte) 0x45},
                    new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                    "audio/wav", 0
            ),
            // WEBP: RIFF at 0, WEBP at 8. (12 bytes total, 4 bytes in middle are size, so wildcard)
            new MagicNumberEntry(
                    new byte[]{(byte) 0x52, (byte) 0x49, (byte) 0x46, (byte) 0x46, 0x00, 0x00, 0x00, 0x00, (byte) 0x57, (byte) 0x45, (byte) 0x42, (byte) 0x50},
                    new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x00, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                    "image/webp", 0
            ),
            // MP4/MOV: 'ftyp' at offset 4. (8 bytes total, 4 bytes at start are size, so wildcard)
            new MagicNumberEntry(
                    new byte[]{0x00, 0x00, 0x00, 0x00, (byte) 0x66, (byte) 0x74, (byte) 0x79, (byte) 0x70},
                    new byte[]{0x00, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
                    "video/mp4", 0
            )
    };

    /**
     * Determines the MIME type of a given file by first checking its magic number
     * (file header bytes) and then falling back to its file extension if no
     * magic number match is found.
     * <p>
     * This method attempts to read the initial bytes of the file to identify
     * its type based on known magic numbers. If the file is too small to
     * contain a magic number, or if no magic number matches, it defaults
     * to checking the file extension.
     *
     * @param file The {@link File} object for which to determine the MIME type.
     * @return A {@link String} representing the detected MIME type (e.g., "image/jpeg", "application/pdf").
     * Returns "application/octet-stream" if the type cannot be determined by magic number or extension.
     */
    public static String getMimeType( File file )
    {
        try
        {
            byte[] header = new byte[MAX_MAGIC_NUMBER_BYTES];
            int    bytesRead;
            try ( InputStream inputStream = Files.newInputStream( file.toPath() ) )
            {
                bytesRead = inputStream.read( header );
            }
            if ( bytesRead > 0 )
            {
                String magicMimeType = getMimeTypeByMagicNumber( header );
                if ( null != magicMimeType )
                    return magicMimeType;
            }
        }
        catch ( IOException ignore )
        {
        }
        return getMimeTypeByExtension( file.getName() );
    }

    /**
     * Determines the MIME type from raw file bytes and a filename.
     *
     * <p>Attempts magic number detection against the supplied bytes first.
     * Falls back to extension-based detection from {@code fileName} if no
     * magic number match is found.</p>
     *
     * <p>This overload is used when file content has already been read into
     * memory — for example, when bytes were obtained from SVN via
     * {@link IFileStore#readBytes} — so
     * that a redundant file read is avoided.</p>
     *
     * @param fileBytes the raw file bytes; only the first
     *                  {@value #MAX_MAGIC_NUMBER_BYTES} bytes are examined
     * @param fileName  the filename, used for extension fallback
     * @return the detected MIME type; never null;
     *         {@code "application/octet-stream"} if undetermined
     */
    public static String getMimeType( byte[] fileBytes, String fileName )
    {
        String magicMimeType = getMimeTypeByMagicNumber( fileBytes );
        if ( null != magicMimeType )
            return magicMimeType;
        magicMimeType = getMimeTypeByExtension( fileName );
        if ("application/octet-stream".equals( magicMimeType ) && looksLikeText( fileBytes ))
            return "text/plain";
        return magicMimeType;
    }

    /**
     * Attempts to determine the MIME type from raw bytes by examining
     * the magic number (header bytes).
     *
     * <p>Examines up to {@value #MAX_MAGIC_NUMBER_BYTES} bytes from the
     * supplied array. Returns {@code null} if the array is empty or no
     * magic number matches.</p>
     *
     * @param fileBytes the raw file bytes
     * @return the detected MIME type, or {@code null} if no match found
     */
    public static String getMimeTypeByMagicNumber( byte[] fileBytes )
    {
        if ( null == fileBytes || fileBytes.length == 0 )
            return null;

        int bytesRead = Math.min( fileBytes.length, MAX_MAGIC_NUMBER_BYTES );

        for ( MagicNumberEntry entry : MAGIC_NUMBER_ENTRIES )
        {
            byte[] magic  = entry.getMagicBytes();
            byte[] mask   = entry.getMask();
            int    offset = entry.getOffset();

            if ( bytesRead >= offset + magic.length )
            {
                boolean match = true;
                for ( int i = 0; i < magic.length; i++ )
                {
                    if ( (fileBytes[offset + i] & mask[i]) != (magic[i] & mask[i]) )
                    {
                        match = false;
                        break;
                    }
                }
                if ( match )
                    return entry.getMimeType();
            }
        }
        return null;
    }

    public static boolean looksLikeText( byte[] bytes )
    {
        int checkBytes = Math.min( bytes.length, 512 );
        int i = 0;
        while ( i < checkBytes )
        {
            int b = bytes[i] & 0xFF;

            // Reject C0 control characters except tab, LF, CR.
            if ( b < 0x09 ) return false;
            if ( b > 0x0D && b < 0x20 ) return false;
            if ( b == 0x7F ) return false;

            // Determine UTF-8 sequence length from leading byte.
            int sequenceLength;
            if      ( b <= 0x7F ) sequenceLength = 1;  // ASCII
            else if ( b <= 0xBF ) return false;         // Continuation byte without leader
            else if ( b <= 0xDF ) sequenceLength = 2;   // 2-byte sequence
            else if ( b <= 0xEF ) sequenceLength = 3;   // 3-byte sequence
            else if ( b <= 0xF7 ) sequenceLength = 4;   // 4-byte sequence
            else return false;                           // Invalid UTF-8 leader

            // Verify continuation bytes.
            for ( int j = 1; j < sequenceLength && ( i + j ) < checkBytes; j++ )
            {
                int cb = bytes[i + j] & 0xFF;
                if ( cb < 0x80 || cb > 0xBF )
                    return false;
            }
            i += sequenceLength;
        }
        return true;
    }

    /**
     * Determines the MIME type of a file based on its file extension.
     * This method serves as a fallback when magic number detection is not possible
     * or does not yield a result.
     *
     * @param fileName The fileName being evaluated
     * @return The detected MIME type as a {@link String}, or "application/octet-stream"
     * if the extension is unknown or missing.
     */
    public static String getMimeTypeByExtension( String fileName )
    {
        int dotIndex = fileName.lastIndexOf( '.' );

        if (dotIndex == -1 || dotIndex == fileName.length() - 1)
        {
            return "application/octet-stream"; // No extension or extension is empty
        }

        String extension = fileName.substring( dotIndex ).toLowerCase();

        return switch ( extension )
        {
            case ".json"                    -> "application/json";
            case ".xml", ".fxml"            -> "application/xml";
            case ".csv"                     -> "text/csv";
            case ".html", ".htm", ".xhtml"  -> "text/html";
            case ".md", ".txt"              -> "text/plain";
            case ".py"                      -> "text/x-python";
            default -> "application/octet-stream"; // Fallback for unknown extensions
        };
    }

    /**
     * Converts a detected MIME type to "text/plain" if it is determined to be a
     * text-based file, to ensure compatibility with API endpoints that only support
     * a limited range of text MIME types.
     * <p>
     * Note: The hyphenated parameter name has been converted to standard Java camelCase.
     *
     * @param mimeType The MIME type detected by {@link #getMimeType(File)}.
     * @return "text/plain" if the type is considered a non-binary text format;
     * otherwise, returns the original mimeType.
     */
    public static String mimeType( String mimeType )
    {
        if (mimeType == null || mimeType.isEmpty())
        {
            return "text/plain";
        }

        // Check for supported binary/multimodal types that must NOT be converted.
        // This includes all image, audio, video, PDF, and ZIP types.
        if (mimeType.startsWith( "image/" ) ||
                mimeType.startsWith( "audio/" ) ||
                mimeType.startsWith( "video/" ) ||
                "application/pdf".equals( mimeType ) ||
                "application/zip".equals( mimeType ))
        {
            return mimeType;
        }

        // All other types, including application/xml, application/json, text/csv, etc.,
        // are treated as plain text for API compatibility.
        return "text/plain";
    }

    public static boolean isKnownText(String mimeType)
    {
        if (mimeType == null)
        {
            return false;
        }

        mimeType = mimeType.toLowerCase( Locale.ROOT).trim();

        // All standard text types
        if (mimeType.startsWith("text/"))
        {
            return true;
        }

        switch (mimeType)
        {
            // Structured text
            case "application/json", "application/ld+json", "application/xml",
                 "application/xhtml+xml", "application/svg+xml", "application/mathml+xml",
                 "application/rss+xml", "application/atom+xml":

                // Configuration formats (common, though not all officially registered)
            case "application/yaml", "application/x-yaml",
                 "application/toml", "application/x-toml":

                // Rich text
            case "application/rtf":

                // SQL
            case "application/sql":

                // JavaScript
            case "application/javascript", "application/ecmascript":

                // Miscellaneous text formats occasionally encountered
            case "application/graphql", "application/x-sh", "application/x-httpd-php":
                return true;
            default:
                return false;
        }
    }

}
