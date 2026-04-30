package com.passkeysoft.digitalsalon.api;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLSession;
import java.net.URI;

/**
 * Mock {@link HttpClient} for unit testing AIClient subclasses without
 * making real HTTP calls.
 *
 * <p>Intercepts {@link HttpClient#send} and returns pre-canned
 * {@link HttpResponse} instances. Supports two usage modes:</p>
 *
 * <ul>
 *   <li><strong>Single response:</strong> every call to {@code send()}
 *       returns the same response. Use {@link #returning(int, String)}.</li>
 *   <li><strong>Response sequence:</strong> each call to {@code send()}
 *       consumes the next response from a queue. Use
 *       {@link #withSequence(MockResponse...)}. If the queue is exhausted,
 *       an {@link IllegalStateException} is thrown — tests should provide
 *       exactly as many responses as the code under test will request.</li>
 * </ul>
 *
 * <p>The last request seen by {@code send()} is recorded in
 * {@link #lastRequest} for post-call inspection in tests.</p>
 *
 * <p>All other {@link HttpClient} abstract methods throw
 * {@link UnsupportedOperationException} — only {@code send()} is
 * implemented.</p>
 *
 * <h2>Usage</h2>
 * <pre>
 * // Single fixed response
 * GeminiClient client = new GeminiClient(
 *         MockHttpClient.returning( 200, SIMULATED_RESPONSE_JSON ) );
 *
 * // Sequence (e.g. upload then generate)
 * GeminiClient client = new GeminiClient(
 *         MockHttpClient.withSequence(
 *                 new MockHttpClient.MockResponse( 200, GENERATE_RESPONSE_JSON )
 *         ) );
 *
 * // Sequence with headers (e.g. uploadFile step 1 returns X-Goog-Upload-URL)
 * GeminiClient client = new GeminiClient(
 *         MockHttpClient.withSequence(
 *                 new MockHttpClient.MockResponse( 200, "",
 *                         Map.of( "X-Goog-Upload-URL",
 *                                 List.of( "https://upload.googleapis.com/..." ) ) ),
 *                 new MockHttpClient.MockResponse( 200, UPLOAD_RESPONSE_JSON )
 *         ) );
 * </pre>
 */
public class MockHttpClient extends HttpClient
{
    // -------------------------------------------------------------------------
    // MockResponse — a canned status code and body
    // -------------------------------------------------------------------------

    /**
     * A canned HTTP response for use with {@link MockHttpClient}.
     *
     * <p>The two-parameter form creates a headerless response. Use the
     * three-parameter form when the code under test reads response headers
     * — for example, {@link GeminiClient#uploadFile} reads
     * {@code X-Goog-Upload-URL} from the step 1 response header.</p>
     *
     * @param statusCode the HTTP status code to return
     * @param body       the response body string to return
     * @param headers    response headers; may be empty but never null
     */
    public record MockResponse( int                          statusCode,
                                String                       body,
                                Map<String, List<String>>    headers )
    {
        /**
         * Convenience constructor for responses with no headers.
         *
         * @param statusCode the HTTP status code to return
         * @param body       the response body string to return
         */
        public MockResponse( int statusCode, String body )
        {
            this( statusCode, body, Map.of() );
        }
    }


    // -------------------------------------------------------------------------
    // Factory methods
    // -------------------------------------------------------------------------

    /**
     * Creates a MockHttpClient that returns the same headerless response
     * for every {@code send()} call.
     *
     * @param statusCode the HTTP status code to return
     * @param body       the response body string to return
     * @return a MockHttpClient with a fixed response
     */
    public static MockHttpClient returning( int statusCode, String body )
    {
        return new MockHttpClient( statusCode, body );
    }

    /**
     * Creates a MockHttpClient that returns responses from a sequence,
     * consuming one per {@code send()} call. If the sequence is exhausted
     * before the test completes, {@link #send} throws
     * {@link IllegalStateException}.
     *
     * @param responses the ordered sequence of responses to return
     * @return a MockHttpClient with a response queue
     */
    public static MockHttpClient withSequence( MockResponse... responses )
    {
        return new MockHttpClient( responses );
    }


    // -------------------------------------------------------------------------
    // State
    // -------------------------------------------------------------------------

    /**
     * The last request passed to {@link #send}. Null until the first call.
     * Available for inspection in tests after a {@code send()} call.
     */
    public HttpRequest lastRequest;

    /** Fixed response — used when no sequence is provided. */
    private final MockResponse fixedResponse;

    /** Response queue — consumed in order when a sequence is provided. */
    private final Queue<MockResponse> responseQueue;


    // -------------------------------------------------------------------------
    // Constructors — private, use factory methods
    // -------------------------------------------------------------------------

    private MockHttpClient( int statusCode, String body )
    {
        this.fixedResponse = new MockResponse( statusCode, body );
        this.responseQueue = null;
    }

    MockHttpClient( MockResponse... responses )
    {
        this.fixedResponse = null;
        this.responseQueue = new ArrayDeque<>( List.of( responses ) );
    }


    // -------------------------------------------------------------------------
    // HttpClient.send() — the only method that matters
    // -------------------------------------------------------------------------

    /**
     * Intercepts the HTTP call and returns the next canned response.
     *
     * <p>Records the request in {@link #lastRequest} for post-call
     * inspection. For sequence mode, consumes the next queued response.
     * Throws if the queue is empty.</p>
     *
     * @param request the HTTP request that would have been sent
     * @param handler ignored — the body is always a String
     * @param <T>     the response body type (always String in practice)
     * @return a mock HttpResponse wrapping the canned status and body
     * @throws IllegalStateException if in sequence mode and the queue is
     *         exhausted
     */
    @Override
    @SuppressWarnings( "unchecked" )
    public <T> HttpResponse<T> send( HttpRequest                 request,
                                     HttpResponse.BodyHandler<T> handler )
    throws IOException
    {
        lastRequest = request;

        MockResponse canned;
        if ( responseQueue != null )
        {
            canned = responseQueue.poll();
            if ( canned == null )
            {
                throw new IllegalStateException(
                        "MockHttpClient response queue exhausted. "
                        + "Provide more responses via withSequence()." );
            }
        }
        else
        {
            canned = fixedResponse;
        }

        final int                       status  = canned.statusCode();
        final String                    body    = canned.body();
        final Map<String, List<String>> headers = canned.headers() != null
                ? canned.headers() : Map.of();

        return (HttpResponse<T>) new HttpResponse<String>()
        {
            @Override public int         statusCode() { return status;  }
            @Override public String      body()       { return body;    }
            @Override public HttpRequest request()    { return request; }
            @Override public HttpHeaders headers()
            {
                return HttpHeaders.of( headers, ( a, b ) -> true );
            }
            @Override public Optional<HttpResponse<String>> previousResponse()
            {
                return Optional.empty();
            }
            @Override public Optional<SSLSession> sslSession()
            {
                return Optional.empty();
            }
            @Override public URI uri()
            {
                return request.uri();
            }
            @Override public Version version()
            {
                return Version.HTTP_2;
            }
        };
    }


    // -------------------------------------------------------------------------
    // Remaining HttpClient abstract methods — not used in tests
    // -------------------------------------------------------------------------

    @Override
    public Optional<CookieHandler> cookieHandler()
    {
        return Optional.empty();
    }

    @Override
    public Optional<Duration> connectTimeout()
    {
        return Optional.empty();
    }

    @Override
    public Redirect followRedirects()
    {
        return Redirect.NEVER;
    }

    @Override
    public Optional<ProxySelector> proxy()
    {
        return Optional.empty();
    }

    @Override
    public SSLContext sslContext()
    {
        throw new UnsupportedOperationException( "MockHttpClient.sslContext()" );
    }

    @Override
    public SSLParameters sslParameters()
    {
        throw new UnsupportedOperationException( "MockHttpClient.sslParameters()" );
    }

    @Override
    public Optional<Authenticator> authenticator()
    {
        return Optional.empty();
    }

    @Override
    public Version version()
    {
        return Version.HTTP_2;
    }

    @Override
    public Optional<Executor> executor()
    {
        return Optional.empty();
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest                 request,
            HttpResponse.BodyHandler<T> responseBodyHandler )
    {
        throw new UnsupportedOperationException(
                "MockHttpClient.sendAsync() not implemented. "
                + "Use send() for synchronous testing." );
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest                           request,
            HttpResponse.BodyHandler<T>           responseBodyHandler,
            HttpResponse.PushPromiseHandler<T>    pushPromiseHandler )
    {
        throw new UnsupportedOperationException(
                "MockHttpClient.sendAsync() not implemented. "
                + "Use send() for synchronous testing." );
    }

    @Override
    public WebSocket.Builder newWebSocketBuilder()
    {
        throw new UnsupportedOperationException(
                "MockHttpClient.newWebSocketBuilder() not implemented." );
    }
}
