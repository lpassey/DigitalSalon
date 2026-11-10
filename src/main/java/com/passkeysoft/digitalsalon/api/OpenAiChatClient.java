package com.passkeysoft.digitalsalon.api;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.passkeysoft.digitalsalon.dto.AIRequest;
import com.passkeysoft.digitalsalon.dto.AiResponsePart;
import com.passkeysoft.digitalsalon.dto.GenerationConfig;
import com.passkeysoft.digitalsalon.dto.ProviderFile;

import com.passkeysoft.digitalsalon.dto.ToolCallPart;
import com.passkeysoft.digitalsalon.vcs.IFileStore;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * AIClient implementation for the OpenAI Chat Completions API with Files API
 * support.
 *
 * <p>Extends {@link ChatCompletionsClient} with file upload and retrieval via
 * the OpenAI Files API ({@code /v1/files}). Use this class when targeting
 * OpenAI directly. For OpenRouter, Ollama, or other proxies that have no
 * file storage, use {@link ChatCompletionsClient} directly.</p>
 *
 * <h2>Static delegation pattern</h2>
 * <p>The file upload and list implementations are exposed as
 * {@code static} methods ({@link #uploadFileToOpenAi} and
 * {@link #listOpenAiFiles}) so that {@code ResponsesClient} can delegate
 * to them without inheriting from this class. This avoids inheritance
 * conflicts while keeping the shared OpenAI Files API logic in one place.</p>
 *
 * <h2>Files API behaviour</h2>
 * <ul>
 *   <li>Upload: {@code POST /v1/files} with {@code purpose=assistants}
 *       and {@code multipart/form-data} body. Response contains the file
 *       {@code id} (e.g. {@code "file-abc123"}) which MCP caches in
 *       {@code openai_files.properties}.</li>
 *   <li>List: {@code GET /v1/files} returns all files in a single
 *       response — there is no pagination token on the OpenAI Files API.
 *       Files have no expiry time.</li>
 * </ul>
 *
 * <h2>Empirical status</h2>
 * <p>Per §4.14, wire format details will be validated against real API
 * responses before this class is considered finalized.</p>
 */
public class OpenAiChatClient extends ChatCompletionsClient
{
    // =========================================================================
    // Constants
    // =========================================================================

    /** OpenAI Files API endpoint for upload and list operations. */
    static final String OPENAI_FILES_ENDPOINT =
            "https://api.openai.com/v1/files";

    /**
     * Boundary string for multipart/form-data file upload requests.
     * Must be unique and must not appear in any uploaded file content.
     */
    private static final String MULTIPART_BOUNDARY = "DigitalSalonBoundary42";

    /**
     * Request subtype for GPT-5 and later models that require
     * {@code max_completion_tokens} in place of {@code max_tokens}.
     *
     * <p>{@code @JsonIgnoreProperties} suppresses the parent field from
     * the serialised output; {@code @JsonAnyGetter} re-emits its value
     * under the correct key. {@link #buildRequestBody} sets
     * {@code request.max_tokens} via the inherited field as usual —
     * this class redirects where that value appears in the JSON.</p>
     */
    @JsonIgnoreProperties( "max_tokens" )
    static class GPT5CompletionsRequest extends ChatCompletionsRequest
    {
        @JsonAnyGetter
        public Map<String, Object> maxTokensField()
        {
            return null != max_tokens
                    ? Map.of( "max_completion_tokens", max_tokens )
                    : Map.of();
        }
    }

    @Override
    protected ChatCompletionsRequest createRequest()
    {
        return new GPT5CompletionsRequest();
    }

    // =========================================================================
    // Constructors
    // =========================================================================

    /** Production constructor. Uses the default Chat Completions endpoint. */
    public OpenAiChatClient( HttpClient httpClient, Path programDataDirectory, String endpoint, String filesEndpoint )
    {
        super( httpClient, programDataDirectory, endpoint, filesEndpoint );
    }

    /**
     * Builds the Chat Completions JSON request body from a canonical
     * {@link AIRequest} and {@link GenerationConfig}.
     *
     * <p>Exchange iteration follows the canonical pattern from §4.24 /
     * Part-3 §buildRequestBody():</p>
     * <ol>
     *   <li>Exchanges owned by the target model (containing
     *       {@link AiResponsePart} or {@link ToolCallPart} with matching
     *       {@code participantId}) are translated directly to assistant-role
     *       {@link ChatMessage}s.</li>
     *   <li>All other exchanges accumulate in {@code exchangeCache}. Native
     *       tool results for owned calls accumulate separately.</li>
     *   <li>When an assistant-role exchange is encountered the cache is
     *       flushed: {@link #collapseAndBridge(List)} produces a single
     *       user-role plain-text transcript message, followed by any
     *       native tool result messages, then the assistant message.</li>
     *   <li>A final flush handles any remaining cached exchanges after
     *       the loop.</li>
     * </ol>
     *
     * <p>The system instruction, if present, is prepended as the first
     * {@code system}-role message.</p>
     *
     * @param aiRequest        the canonical, fully hydrated request
     * @param generationConfig the generation parameters for this invocation
     * @param modelName        the name of the model to invoke
     * @param modelParticipantId the model identifier to invoke.
     * @param apiKey           unused here — key travels in the header
     * @return the JSON request body string
     */
    @Override
    protected String buildRequestBody( AIRequest        aiRequest,
            GenerationConfig generationConfig,
            String           modelName,
            int              modelParticipantId,
            String           apiKey,
            IFileStore fileStore )
    {
        return super.buildRequestBody( aiRequest, generationConfig, modelName, modelParticipantId, apiKey, fileStore );
    }
        // =========================================================================
    // File API overrides
    // =========================================================================

    /**
     * Uploads a file to the OpenAI Files API and returns the file ID.
     *
     * <p>Delegates to {@link #uploadFileToOpenAi} so that
     * {@code ResponsesClient} can share the same implementation without
     * inheriting from this class.</p>
     *
     * @param fileName      the path name of the file to upload
     * @param apiKey        the OpenAI API key
     * @return the OpenAI file ID string, e.g. {@code "file-abc123"}
     * @throws ProviderFileException if the upload fails
     */
    @Override
    public String uploadFile( byte[] contents, String fileName, String apiKey ) throws ProviderFileException
    {
        return uploadFileToOpenAi( httpClient, contents, fileName, apiKey );
    }

    /**
     * Returns all files currently stored on the OpenAI Files API.
     *
     * <p>Delegates to {@link #listOpenAiFiles} so that
     * {@code ResponsesClient} can share the same implementation.</p>
     *
     * @param apiKey the OpenAI API key
     * @return list of all {@link ProviderFile} descriptors; never null
     * @throws RuntimeException if the request fails
     */
    @Override
    public List<ProviderFile> getFileList( String apiKey )
    {
        return listOpenAiFiles( httpClient, apiKey );
    }


    // =========================================================================
    // Static shared implementations — delegated to by ResponsesClient
    // =========================================================================

    /**
     * Uploads a file to the OpenAI Files API using the provided HttpClient.
     *
     * <p>This static method exists so that {@code ResponsesClient} can
     * delegate to the OpenAI Files API implementation without inheriting
     * from {@code OpenAiChatClient}. The {@code httpClient} parameter is
     * the caller's long-lived singleton client.</p>
     *
     * <p>Uses a {@code multipart/form-data} POST to {@code /v1/files}. The
     * {@code purpose} field is set to {@code "assistants"}, which is the
     * correct purpose for files used in document analysis and tool calls.
     * The response JSON contains a top-level {@code id} field —
     * e.g. {@code "file-abc123"} — which is returned as the provider file
     * reference and stored in the MCP's file ID cache.</p>
     *
     * @param httpClient    the HttpClient to use for the upload request
     * @param fileName the absolute path of the file to upload
     * @param apiKey        the OpenAI API key
     * @return the OpenAI file ID string, e.g. {@code "file-abc123"}
     * @throws RuntimeException if the upload fails
     */
    public static String uploadFileToOpenAi( HttpClient httpClient,
                                             byte[]    contents,
                                             String fileName,
                                             String     apiKey )
            throws ProviderFileException
    {
        String mimeType    = MimeTypeDetector.getMimeType( contents, fileName );

        // Build multipart/form-data body manually — HttpClient has no
        // built-in multipart support.
        // Body structure:
        //   --boundary
        //   Content-Disposition: form-data; name="purpose"
        //
        //   assistants
        //   --boundary
        //   Content-Disposition: form-data; name="file"; filename="..."
        //   Content-Type: {mimeType}
        //
        //   {file bytes}
        //   --boundary--
        String crlf = "\r\n";

        StringBuilder headerBuilder = new StringBuilder();
        headerBuilder.append( "--" ).append( MULTIPART_BOUNDARY ).append( crlf );
        headerBuilder.append( "Content-Disposition: form-data; name=\"purpose\"" )
                     .append( crlf ).append( crlf );
        headerBuilder.append( "assistants" ).append( crlf );
        headerBuilder.append( "--" ).append( MULTIPART_BOUNDARY ).append( crlf );
        headerBuilder.append( "Content-Disposition: form-data; name=\"file\"; " )
                     .append( "filename=\"" ).append( fileName ).append( "\"" )
                     .append( crlf );
        headerBuilder.append( "Content-Type: " ).append( mimeType )
                     .append( crlf ).append( crlf );

        String footer = crlf + "--" + MULTIPART_BOUNDARY + "--" + crlf;

        byte[] headerBytes = headerBuilder.toString()
                .getBytes( StandardCharsets.UTF_8 );
        byte[] footerBytes = footer
                .getBytes( StandardCharsets.UTF_8 );

        byte[] body = new byte[
                headerBytes.length + contents.length + footerBytes.length ];
        System.arraycopy( headerBytes, 0, body, 0,                headerBytes.length );
        System.arraycopy( contents,   0, body, headerBytes.length, contents.length );
        System.arraycopy( footerBytes, 0, body,
                headerBytes.length + contents.length, footerBytes.length );

        HttpRequest request = HttpRequest.newBuilder()
                .uri( java.net.URI.create( OPENAI_FILES_ENDPOINT ) )
                .header( "Content-Type",
                         "multipart/form-data; boundary=" + MULTIPART_BOUNDARY )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( java.time.Duration.ofSeconds( 300 ) )
                .POST( HttpRequest.BodyPublishers.ofByteArray( body ) )
                .build();

        HttpResponse<String> response;
        try
        {
            response = httpClient.send( request,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch ( Exception e )
        {
            throw new ProviderFileException(
                    "uploadFileToOpenAi: HTTP request failed for " + fileName
                    + ": " + e.getMessage(), e );
        }

        String responseBody = response.body();
        if ( response.statusCode() != 200 )
        {
            throw new ProviderFileException(
                    "uploadFileToOpenAi: Files API returned HTTP "
                    + response.statusCode() + " for " + fileName
                    + ": " + responseBody );
        }

        try
        {
            @SuppressWarnings( "unchecked" )
            Map<String, Object> responseMap =
                    MAPPER.readValue( responseBody, Map.class );

            Object id = responseMap.get( "id" );
            if ( id instanceof String fileId )
                return fileId;

            throw new ProviderFileException(
                    "uploadFileToOpenAi: response missing id field for "
                    + fileName + ": " + responseBody );
        }
        catch ( JsonProcessingException e )
        {
            throw new ProviderFileException(
                    "uploadFileToOpenAi: failed to parse upload response for "
                    + fileName + ": " + e.getMessage(), e );
        }
    }

    /**
     * Returns all files currently stored on the OpenAI Files API using the
     * provided HttpClient.
     *
     * <p>This static method exists so that {@code ResponsesClient} can
     * share the same Files API list implementation without inheriting from
     * {@code OpenAiChatClient}.</p>
     *
     * <p>The OpenAI Files API returns all files in a single response — there
     * is no pagination token. Files have no expiry time — {@code expiryTime}
     * is always null on returned {@link ProviderFile} instances.</p>
     *
     * <p>Response JSON shape:</p>
     * <pre>
     * {
     *   "object": "list",
     *   "data": [
     *     { "id": "file-abc123", "filename": "paper.pdf",
     *       "purpose": "assistants", "created_at": 1234567890 },
     *     ...
     *   ]
     * }
     * </pre>
     *
     * @param httpClient the HttpClient to use for the list request
     * @param apiKey     the OpenAI API key
     * @return list of all {@link ProviderFile} descriptors; never null,
     *         may be empty
     * @throws RuntimeException if the request fails
     */
    public static List<ProviderFile> listOpenAiFiles( HttpClient httpClient,
                                                       String     apiKey )
    {
        HttpRequest request = HttpRequest.newBuilder()
                .uri( java.net.URI.create( OPENAI_FILES_ENDPOINT ) )
                .header( "Authorization", "Bearer " + apiKey )
                .timeout( java.time.Duration.ofSeconds( 30 ) )
                .GET()
                .build();

        HttpResponse<String> response;
        try
        {
            response = httpClient.send( request,
                    HttpResponse.BodyHandlers.ofString() );
        }
        catch ( Exception e )
        {
            throw new RuntimeException(
                    "listOpenAiFiles: request failed: " + e.getMessage(), e );
        }

        String body = response.body();
        if ( response.statusCode() != 200 )
        {
            throw new RuntimeException(
                    "listOpenAiFiles: Files API returned HTTP "
                    + response.statusCode() + ": " + body );
        }

        try
        {
            @SuppressWarnings( "unchecked" )
            Map<String, Object> responseMap =
                    MAPPER.readValue( body, Map.class );

            @SuppressWarnings( "unchecked" )
            List<Map<String, Object>> data =
                    (List<Map<String, Object>>) responseMap.get( "data" );

            List<ProviderFile> files = new ArrayList<>();
            if ( data != null )
            {
                for ( Map<String, Object> file : data )
                {
                    String id       = stringField( file, "id" );
                    String filename = stringField( file, "filename" );
                    String purpose  = stringField( file, "purpose" );

                    if ( id != null && filename != null )
                    {
                        // OpenAI files have no separate URI — the id is the
                        // reference. No expiry time on OpenAI Files API.
                        // Purpose is stored in the mimeType field as there
                        // is no MIME type returned by the list endpoint.
                        files.add( new ProviderFile(
                                id,        // fileUri
                                filename,  // displayName
                                id,        // resourceName (same as uri for OpenAI)
                                purpose,   // mimeType field carries purpose
                                null       // expiryTime — not applicable
                        ) );
                    }
                }
            }
            return Collections.unmodifiableList( files );
        }
        catch ( com.fasterxml.jackson.core.JsonProcessingException e )
        {
            throw new RuntimeException(
                    "listOpenAiFiles: failed to parse response: "
                    + e.getMessage(), e );
        }
    }


    // =========================================================================
    // Private helpers
    // =========================================================================

    /** Retrieves a string value from a map by key; returns null if absent. */
    private static String stringField( Map<String, Object> map, String key )
    {
        Object value = map.get( key );
        return value instanceof String ? (String) value : null;
    }
}
