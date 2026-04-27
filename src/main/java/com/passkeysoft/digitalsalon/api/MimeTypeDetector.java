package com.passkeysoft.digitalsalon.api;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Arrays;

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
    private static final MagicNumberEntry[] MAGIC_NUMBER_ENTRIES = {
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
     * @throws IOException If an I/O error occurs while reading the file.
     */
    public static String getMimeType( File file )
    {
        // 1. Attempt to determine MIME type by magic number
        try
        {
            String magicNumberMimeType = getMimeTypeByMagicNumber( file );
            if (magicNumberMimeType != null)
            {
                return magicNumberMimeType;
            }
        }
        catch (IOException ignore)
        {
        }
        
        // 2. Fallback to file extension if magic number detection fails
        return getMimeTypeByExtension( file );
    }
    
    /**
     * Attempts to determine the MIME type of a file by reading its magic number
     * (header bytes).
     *
     * @param file The {@link File} object.
     * @return The detected MIME type as a {@link String}, or {@code null} if
     * no magic number match is found or the file is too small or unreadable.
     * @throws IOException If an I/O error occurs while reading the file.
     */
    private static String getMimeTypeByMagicNumber( File file )
            throws IOException
    {
        if (!file.exists() || !file.isFile() || !file.canRead())
        {
            return null; // Cannot read file, cannot determine magic number
        }
        
        // Read the first MAX_MAGIC_NUMBER_BYTES from the file
        byte[] fileHeader = new byte[MAX_MAGIC_NUMBER_BYTES];
        int bytesRead = 0;
        
        try (InputStream inputStream = Files.newInputStream( file.toPath() ))
        {
            bytesRead = inputStream.read( fileHeader );
        }
        
        if (bytesRead <= 0)
        {
            return null; // Empty file or read error
        }
        
        // Iterate through known magic numbers
        for (MagicNumberEntry entry : MAGIC_NUMBER_ENTRIES)
        {
            byte[] magic = entry.getMagicBytes();
            byte[] mask = entry.getMask();
            int offset = entry.getOffset();
            
            // Ensure we have enough bytes in the fileHeader to compare the magic number
            if (bytesRead >= offset + magic.length)
            {
                boolean match = true;
                for (int i = 0; i < magic.length; i++)
                {
                    // Apply mask for comparison: (actual_byte & mask) == (expected_byte & mask)
                    // If mask byte is 0x00, then (actual_byte & 0x00) == (expected_byte & 0x00) which is 0 == 0, always true.
                    // If mask byte is 0xFF, then (actual_byte & 0xFF) == (expected_byte & 0xFF) which is actual_byte == expected_byte.
                    if ((fileHeader[offset + i] & mask[i]) != (magic[i] & mask[i]))
                    {
                        match = false;
                        break;
                    }
                }
                if (match)
                {
                    return entry.getMimeType();
                }
            }
        }
        
        return null; // No magic number match
    }
    
    /**
     * Determines the MIME type of a file based on its file extension.
     * This method serves as a fallback when magic number detection is not possible
     * or does not yield a result.
     *
     * @param file The {@link File} object.
     * @return The detected MIME type as a {@link String}, or "application/octet-stream"
     * if the extension is unknown or missing.
     */
    private static String getMimeTypeByExtension( File file )
    {
        String fileName = file.getName();
        int dotIndex = fileName.lastIndexOf( '.' );
        
        if (dotIndex == -1 || dotIndex == fileName.length() - 1)
        {
            return "application/octet-stream"; // No extension or extension is empty
        }
        
        String extension = fileName.substring( dotIndex ).toLowerCase();
        
        switch (extension)
        {
        case ".jpg":
        case ".jpeg":
            return "image/jpeg";
        case ".png":
            return "image/png";
        case ".pdf":
            return "application/pdf";
        case ".json":
            return "application/json";
        case ".xml":
        case ".fxml":
            return "application/xml";
        case ".csv":
            return "text/csv";
        case ".gif":
            return "image/gif";
        case ".webp":
            return "image/webp";
        case ".mp3":
            return "audio/mpeg"; // More general for MP3
        case ".m4a":
            return "audio/mp4";
        case ".wav":
            return "audio/wav";
        case ".mp4":
        case ".m4v":
            return "video/mp4";
        case ".mov":
            return "video/quicktime";
        case ".html":
        case ".htm":
        case ".xhtml":
            return "text/html";
        default:
            return "application/octet-stream"; // Fallback for unknown extensions
        }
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
    public static String isText( String mimeType )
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
}
