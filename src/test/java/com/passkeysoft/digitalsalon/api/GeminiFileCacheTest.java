package com.passkeysoft.digitalsalon.api;

import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.Exchange;
import com.passkeysoft.digitalsalon.dto.FileReferencePart;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link GeminiClient} file reference cache —
 * {@link GeminiClient#getCachedFileKey} and
 * {@link GeminiClient#cacheFileKey}.
 *
 * <p>These tests exercise real file I/O using
 *  which provides a fresh temporary directory for each test
 * method and cleans it up automatically afterward.</p>
 *
 * <p>Each test constructs a fresh {@link GeminiClient} instance pointing
 * at the temp directory. This verifies both the in-memory cache behavior
 * and the persistence to {@code gemini_files.properties}.</p>
 *
 * <p>No HTTP calls are made — {@link MockHttpClient} is passed to satisfy
 * the constructor but never invoked.</p>
 */
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )
public class GeminiFileCacheTest
{
    static final String ENDPOINT = GeminiClient.GEMINI_FILE_BASE_URL;
    
    // -------------------------------------------------------------------------
    // Test 1 — empty cache on first construction
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that a freshly constructed GeminiClient with no existing
     * properties file returns null for any cache lookup.
     */
    @Test
    @Order( 1 )
    void getCachedFileKey_noPropertiesFile_returnsNull( )
            throws IOException
    {
        Files.deleteIfExists( OUTPUT_DIR.resolve( "gemini_files.properties" ) );
        
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        assertNull( client.getCachedFileKey( "salon/paper.pdf" ),
                "Cache must be empty when no properties file exists" );
        assertFalse( Files.exists( OUTPUT_DIR.resolve( "gemini_files.properties" ) ),
                "Properties file must not be created on construction alone" );
    }
    
    // -------------------------------------------------------------------------
    // Test 2 — cacheFileKey persists to disk
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that cacheFileKey() stores the mapping in memory and
     * immediately writes it to gemini_files.properties.
     */
    @Test
    @Order( 2 )
    void cacheFileKey_writesToPropertiesFile( )
            throws Exception
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        String localPath = "salon/paper.pdf";
        String fileUri   = ENDPOINT + "abc-123";
        
        client.cacheFileKey( localPath, fileUri );
        
        // Properties file must exist now.
        Path propsFile = OUTPUT_DIR.resolve( "gemini_files.properties" );
        assertTrue( Files.exists( propsFile ),
                "gemini_files.properties must be created by cacheFileKey()" );
        
        // Load the file directly and verify the entry.
        Properties props = new Properties();
        try ( var in = Files.newInputStream( propsFile ) )
        {
            props.load( in );
        }
        assertEquals( fileUri, props.getProperty( localPath ),
                "Properties file must contain the cached mapping" );
    }
    
    // -------------------------------------------------------------------------
    // Test 3 — getCachedFileKey returns stored value
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that getCachedFileKey() returns the value stored by
     * a prior cacheFileKey() call on the same client instance.
     */
    @Test
    @Order( 3 )
    void getCachedFileKey_afterCacheFileKey_returnsStoredValue( )
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        String localPath = "salon/paper.pdf";
        String fileUri   = ENDPOINT + "abc-123";
        
        client.cacheFileKey( localPath, fileUri );
        
        assertEquals( fileUri, client.getCachedFileKey( localPath ),
                "getCachedFileKey must return the value stored by cacheFileKey" );
    }
    
    // -------------------------------------------------------------------------
    // Test 4 — cache survives process restart (new client instance)
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that a new GeminiClient instance loads the cache from the
     * existing properties file, making prior uploads available without
     * re-uploading.
     *
     * <p>This is the most important test — it validates the cross-session
     * persistence that avoids unnecessary re-uploads on restart.</p>
     */
    @Test
    @Order( 4 )
    void getCachedFileKey_newInstanceLoadsFromPropertiesFile( )
    {
        String localPath = "salon/paper.pdf";
        String fileUri   = ENDPOINT + "abc-123";
        
        // First instance — store the mapping.
        GeminiClient firstClient = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        firstClient.cacheFileKey( localPath, fileUri );
        
        // Second instance — simulates a process restart.
        GeminiClient secondClient = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        assertEquals( fileUri, secondClient.getCachedFileKey( localPath ),
                "New GeminiClient instance must load the cache from the "
                        + "properties file written by the previous instance" );
    }
    
    // -------------------------------------------------------------------------
    // Test 5 — path separator normalization
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that Windows-style backslash paths are normalized to
     * forward slashes before cache lookup, so a path stored on Linux
     * is found when looked up on Windows and vice versa.
     */
    @Test
    @Order( 5 )
    void getCachedFileKey_windowsPath_normalizedToForwardSlashes( )
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        String forwardSlashPath = "salon/paper.pdf";
        String backslashPath    = "salon\\paper.pdf";
        String fileUri          = ENDPOINT + "abc-123";
        
        // Store with forward slashes.
        client.cacheFileKey( forwardSlashPath, fileUri );
        
        // Look up with backslashes — must find the same entry.
        assertEquals( fileUri, client.getCachedFileKey( backslashPath ),
                "Backslash path must resolve to the same cache entry "
                        + "as the equivalent forward-slash path" );
    }
    
    // -------------------------------------------------------------------------
    // Test 6 — multiple entries in cache
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that multiple files can be cached independently and each
     * lookup returns the correct URI.
     */
    @Test
    @Order( 6 )
    void cacheFileKey_multipleEntries_eachLookupReturnsCorrectUri( )
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        String path1 = "salon/paper.pdf";
        String path2 = "salon/appendix.pdf";
        String uri1  = ENDPOINT + "file-001";
        String uri2  = ENDPOINT + "file-002";
        
        client.cacheFileKey( path1, uri1 );
        client.cacheFileKey( path2, uri2 );
        
        assertEquals( uri1, client.getCachedFileKey( path1 ),
                "First entry must return its own URI" );
        assertEquals( uri2, client.getCachedFileKey( path2 ),
                "Second entry must return its own URI" );
    }
    
    // -------------------------------------------------------------------------
    // Test 7 — unknown path returns null
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that a cache lookup for a path that was never stored
     * returns null, triggering an upload in hydrateFileReferences().
     */
    @Test
    @Order( 7 )
    void getCachedFileKey_unknownPath_returnsNull( )
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        client.cacheFileKey( "salon/paper.pdf", ENDPOINT + "abc-123" );
        
        assertNull( client.getCachedFileKey( "salon/other.pdf" ),
                "Unknown path must return null — triggers upload in "
                        + "hydrateFileReferences()" );
    }
    
    // -------------------------------------------------------------------------
    // Test 8 — cacheFileKey overwrites existing entry
    // -------------------------------------------------------------------------
    
    /**
     * Verifies that cacheFileKey() replaces an existing entry for the
     * same local path. This handles the case where a file is re-uploaded
     * after expiry and receives a new Gemini file URI.
     */
    @Test
    @Order( 8 )
    void cacheFileKey_overwritesExistingEntry()
            throws Exception
    {
        GeminiClient client = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, ENDPOINT );
        
        String localPath = "salon/paper.pdf";
        String oldUri    = ENDPOINT + "old-file-id";
        String newUri    = ENDPOINT + "new-file-id";
        
        client.cacheFileKey( localPath, oldUri );
        client.cacheFileKey( localPath, newUri );
        
        assertEquals( newUri, client.getCachedFileKey( localPath ),
                "Second cacheFileKey() call must overwrite the first" );
        
        // Verify the new URI is persisted to disk.
        Properties props = new Properties();
        try ( var in = Files.newInputStream(
                OUTPUT_DIR.resolve( "gemini_files.properties" ) ) )
        {
            props.load( in );
        }
        assertEquals( newUri, props.getProperty( localPath ),
                "Overwritten entry must be persisted to the properties file" );
    }
    
    static Path OUTPUT_DIR =
            Path.of( "src", "test", "resources", "testdata", "gemini-client" );
    
// -------------------------------------------------------------------------
// Test 9 — hydrateFileReferences() cache miss: uploads and caches
// -------------------------------------------------------------------------
    
    /**
     * Verifies that hydrateFileReferences() on a GeminiClient with an empty
     * cache calls uploadFile() (two HTTP calls for the resumable protocol),
     * hydrates fileKey with the returned URI, and persists the mapping to
     * gemini_files.properties.
     */
    @Test
    @Order( 9 )
    void hydrateFileReferences_cacheMiss_uploadsAndPersistsToPropertiesFile()
            throws Exception
    {
        // Gemini resumable upload is two HTTP calls:
        // 1. POST metadata -> 200 with X-Goog-Upload-URL header
        // 2. POST bytes   -> 200 with file metadata JSON body
        String uploadedUri = GeminiClient.GEMINI_FILE_BASE_URL + "hydrate-test-001";
        String uploadResponseJson = """
            {
              "file": {
                "name":         "files/hydrate-test-001",
                "display_name": "paper.pdf",
                "mime_type":    "application/pdf",
                "uri":          "%s"
              }
            }
            """.formatted( uploadedUri );
        
        MockHttpClient mock = MockHttpClient.withSequence(
                new MockHttpClient.MockResponse( 200, "",
                        Map.of( "X-Goog-Upload-URL",
                                List.of( "https://upload.googleapis.com/stub-session" ) ) ),
                new MockHttpClient.MockResponse( 200, uploadResponseJson ) );
        
        GeminiClient client = new GeminiClient( mock, OUTPUT_DIR, GeminiClient.GEMINI_FILE_BASE_URL );
        
        // Create a real placeholder file so uploadFile() can read its bytes.
        Path localFile = OUTPUT_DIR.resolve( "paper.pdf" );
        java.nio.file.Files.writeString( localFile, "placeholder pdf content" );
        
        FileReferencePart fileRef = new FileReferencePart(
                "alice-ashford",
                java.time.Instant.now(), 1,
                localFile.toString(),
                "application/pdf",
                "paper.pdf" );
        
        AIRequest request = new AIRequest(
                "system",
                List.of( new Exchange( fileRef ) ),
                List.of(), List.of(), null );
        
        client.hydrateFileReferences( request, "fake-api-key" );
        
        // fileKey must be hydrated with the provider URI.
        assertEquals( uploadedUri, fileRef.fileKey,
                "hydrateFileReferences must hydrate fileKey with the uploaded URI" );
        
        // Mapping must be persisted to the properties file.
        Properties props = new Properties();
        try ( var in = java.nio.file.Files.newInputStream(
                OUTPUT_DIR.resolve( "gemini_files.properties" ) ) )
        {
            props.load( in );
        }
        String normalizedPath = localFile.toString().replace( '\\', '/' );
        assertEquals( uploadedUri, props.getProperty( normalizedPath ),
                "Uploaded URI must be persisted to gemini_files.properties" );
    }

// -------------------------------------------------------------------------
// Test 10 — hydrateFileReferences() cache hit: no HTTP call made
// -------------------------------------------------------------------------
    
    /**
     * Verifies that hydrateFileReferences() on a GeminiClient with a warm
     * cache hydrates fileKey from the cache without making any HTTP call.
     *
     * <p>The MockHttpClient throws IllegalStateException if send() is called,
     * which would fail the test if uploadFile() is incorrectly invoked.</p>
     */
    @Test
    @Order( 10 )
    void hydrateFileReferences_cacheHit_noHttpCallMade()
    {
        String localPath   = "salon/paper.pdf";
        String cachedUri   = GeminiClient.GEMINI_FILE_BASE_URL + "cached-file-001";
        
        // Pre-populate the cache via a first client instance.
        GeminiClient seeder = new GeminiClient(
                MockHttpClient.returning( 200, "" ), OUTPUT_DIR, GeminiClient.GEMINI_FILE_BASE_URL );
        seeder.cacheFileKey( localPath, cachedUri );
        
        // Second client loads the cache from disk.
        // MockHttpClient with empty sequence — any send() call throws.
        MockHttpClient strictMock = MockHttpClient.withSequence();
        GeminiClient client = new GeminiClient(
                strictMock, OUTPUT_DIR, GeminiClient.GEMINI_FILE_BASE_URL );
        
        FileReferencePart fileRef = new FileReferencePart(
                "alice-ashford",
                java.time.Instant.now(), 1,
                localPath,
                "application/pdf",
                "paper.pdf" );
        
        AIRequest request = new AIRequest(
                "system",
                List.of( new Exchange( fileRef ) ),
                List.of(), List.of(), null );
        
        // Must not throw — no HTTP calls should be made.
        assertDoesNotThrow(
                () -> client.hydrateFileReferences( request, "fake-api-key" ),
                "hydrateFileReferences must not call uploadFile() on a cache hit" );
        
        assertEquals( cachedUri, fileRef.fileKey,
                "fileKey must be hydrated from the cache without an HTTP call" );
    }
}