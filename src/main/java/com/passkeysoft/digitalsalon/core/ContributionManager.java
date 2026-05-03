package com.passkeysoft.digitalsalon.core;

import com.passkeysoft.digitalsalon.dto.*;
import com.passkeysoft.digitalsalon.persistence.ContributionRecord;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Manages the contribution history for a single Salon.
 *
 * <p>Each Salon owns exactly one {@code ContributionManager}, initialized
 * to the Salon's directory at construction time. {@code ContributionManager}
 * is the coordination layer between the MasterControlProgram and the
 * {@link ContributionRecord} persistence layer. It holds only a
 * {@code salonDirectory} path — all database operations are delegated to
 * the static query methods on {@link ContributionRecord}.</p>
 *
 * <p>Responsibilities:</p>
 * <ul>
 *   <li>Persisting new Contributions (inline or blob, based on content
 *       size threshold)</li>
 *   <li>Returning an {@link Acknowledgement} after each successful
 *       persist, for broadcast to human participants</li>
 *   <li>Applying {@link ContextWindowPolicy} to select Contributions
 *       before AIRequest compilation</li>
 *   <li>Building a canonical {@link AIRequest} from the selected
 *       Contributions, encoding all provenance fields that AIClient
 *       subclasses require into the appropriate Part subclasses</li>
 * </ul>
 *
 * <p>Responsibilities explicitly excluded:</p>
 * <ul>
 *   <li>Provider role enforcement — that belongs to AIClient subclasses</li>
 *   <li>LLM API calls — that belongs to AIClient subclasses</li>
 *   <li>Broadcasting — that belongs to MasterControlProgram</li>
 * </ul>
 */
public class ContributionManager
{
    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

    /**
     * Context window policy determining which Contributions are included
     * when building an AIRequest.
     */
    public enum ContextWindowPolicy
    {
        /** Include all current (non-superseded) Contributions. */
        FULL_HISTORY,

        /**
         * Include only the most recent {@code windowSize} current
         * Contributions. Applied to Contributions before Exchange
         * compilation; windowing never operates on compiled Exchanges.
         */
        WINDOWED,
        MOST_RECENT
    }

    /**
     * Default system instruction for phase 1. Establishes the LLM's role
     * as a participant in structured academic peer review.
     *
     * <p>Note: prompt engineering for adversarial review personas —
     * overcoming consensus bias and diplomatic hedging — is deferred to
     * phase 2. This placeholder is intentionally neutral.</p>
     */
    static final String DEFAULT_SYSTEM_INSTRUCTION =
            "You are participating in a structured multi-participant academic "
            + "peer review. Participants are identified by their participant ID "
            + "and timestamp prefix on each contribution. Evaluate arguments on "
            + "their merits and maintain awareness of the full conversation "
            + "history.";

    /**
     * Scar text inserted as a transient Exchange when consecutive AI
     * responses from the same model are detected in the contribution
     * history. This condition indicates that one or more contributions
     * were lost between these two responses — likely due to a network
     * failure or a crash that prevented the subsequent human turn and
     * any tool call/result pairs from being persisted.
     *
     * <p>The scar is transient — it is constructed in memory during
     * {@link #buildRequest} and never written to the database. The
     * database retains the true (corrupt) history; only the wire-format
     * projection receives the bridge. This allows the service to limp
     * along rather than fail on a bad context.</p>
     *
     * <p>Attribution is to {@link ContributionRecord#SYSTEM_PARTICIPANT_ID}
     * so that all three provider clients project this as a user-role Part,
     * which naturally separates the two consecutive model turns and
     * satisfies the strict role-alternation constraint enforced by every
     * LLM provider.</p>
     */
    static final String LOST_DATA_SCAR_TEXT =
            "[SYSTEM: One or more contributions were lost at this point in "
            + "the conversation — likely due to a network failure or service "
            + "interruption. The preceding context may be incomplete. Please "
            + "treat any apparent discontinuity in the conversation as a "
            + "known data loss event and continue accordingly.]";


    // -------------------------------------------------------------------------
    // Instance state
    // -------------------------------------------------------------------------

    /** The Salon directory this manager is bound to. */
    private final Path salonDirectory;


    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a ContributionManager bound to the specified Salon directory.
     * The contributions table is initialized lazily on first use by
     * {@link ContributionRecord}'s constructor — no explicit setup call
     * is required here.
     *
     * @param salonDirectory absolute path to the Salon directory
     */
    public ContributionManager( Path salonDirectory )
    {
        this.salonDirectory = salonDirectory;
    }


    // -------------------------------------------------------------------------
    // add() — persist a contribution and return an Acknowledgement
    // -------------------------------------------------------------------------

    /**
     * Persists the given Contribution to this Salon's database and returns
     * an {@link Acknowledgement} suitable for broadcast to human participants.
     *
     * <p>If the Contribution has a non-null {@code blobFileName}, the blob
     * file must already have been written to the Salon directory before
     * this method is called.</p>
     *
     * @param contribution the Contribution to persist; must have
     *                     {@code recordId == -1}
     * @param displayName  the display name of the authoring participant
     * @param salonId      the ID of this Salon
     * @return an Acknowledgement describing the persisted Contribution
     * @throws SQLException             if the database insert fails
     * @throws IOException              if a blob file cannot be read
     * @throws IllegalArgumentException if {@code contribution.recordId != -1}
     */
    public Acknowledgement add( ContributionRecord contribution,
                                String displayName,
                                String salonId )
            throws SQLException, IOException
    {
        if ( contribution.recordId != -1 )
        {
            throw new IllegalArgumentException(
                    "add() requires a new Contribution with recordId == -1. "
                    + "Received recordId: " + contribution.recordId );
        }

        contribution.save();

        String fullContent = contribution.getUtterance();

        return new Acknowledgement(
                contribution.recordId,
                contribution.participantId,
                displayName,
                contribution.timestamp,
                fullContent,
                salonId,
                contribution.modelId);
    }


    // -------------------------------------------------------------------------
    // buildRequest() — compile contributions into an AIRequest
    // -------------------------------------------------------------------------

    /**
     * Builds a canonical {@link AIRequest} from this Salon's current
     * conversation history, applying the specified context window policy.
     *
     * <p>Each current Contribution produces exactly one Exchange containing
     * one or more Parts:</p>
     * <ul>
     *   <li>Scar → {@link TextPart} via
     *       {@link ContributionRecord#getScarDescription()}</li>
     *   <li>Tool call → {@link ToolCallPart}</li>
     *   <li>Tool result → {@link ToolResultPart}</li>
     *   <li>AI response → optional {@link InstructionPart}(SYSTEM) +
     *       optional {@link InstructionPart}(CUSTOM) +
     *       {@link AiResponsePart} carrying modelId, provider,
     *       thoughtSignature, and previousResponseId</li>
     *   <li>Human statement → optional {@link FileReferencePart} (first)
     *       + optional {@link TextPart}</li>
     * </ul>
     *
     * <h2>Consecutive AI response detection</h2>
     * <p>When two consecutive AI-generated contributions share the same
     * {@code modelId} and both have a non-null {@code responseId}, one or
     * more contributions were lost between them (e.g. due to a network
     * failure that prevented the subsequent human turn from being
     * persisted). This violates the strict role-alternation constraint
     * enforced by every LLM provider.</p>
     *
     * <p>Rather than failing, {@code buildRequest()} inserts a transient
     * scar Exchange between the two consecutive AI responses. The scar
     * is constructed in memory and never written to the database —
     * the true (corrupt) history is preserved, and only the wire-format
     * projection receives the bridge. This allows the service to limp
     * along on a degraded context rather than refusing to serve.</p>
     *
     * <p>Returns null if the selected contributions produce no Exchanges
     * (e.g. empty Salon).</p>
     *
     * @param requestingParticipantId the participant requesting the LLM
     *                                invocation; reserved for phase 2
     * @param policy                  the context window policy to apply
     * @param windowSize              contributions to include when policy
     *                                is {@link ContextWindowPolicy#WINDOWED}
     * @return a canonical AIRequest, or null if no Exchanges were produced
     * @throws SQLException if the Contribution query fails
     * @throws IOException  if a blob file cannot be read during compilation
     */
    public AIRequest buildRequest( String requestingParticipantId,
                                   ContextWindowPolicy policy,
                                   int windowSize )
            throws SQLException, IOException
    {
        List<ContributionRecord> contributions;

        switch ( policy )
        {
            case FULL_HISTORY ->
                    contributions = ContributionRecord.findAllCurrent(
                            salonDirectory );

            case WINDOWED ->
                    contributions = ContributionRecord.findMostRecentCurrent(
                            salonDirectory, windowSize );

            default ->
                    throw new IllegalArgumentException(
                            "Unknown ContextWindowPolicy: " + policy );
        }

        List<Exchange> exchanges = new ArrayList<>();

        // previousAiContribution tracks the last AI-generated contribution
        // seen in the iteration, for consecutive-response detection.
        // It is advanced only when we encounter an AI-generated contribution
        // (not tool calls, not scars, not human turns), so that an
        // uninterrupted run of: AI-response → tool-call → tool-result → AI-response
        // does not trigger a false positive. Only a pair of AI responses
        // separated by nothing (or only contributions that are not themselves
        // AI-generated text responses) triggers the scar insertion.
        ContributionRecord previousAiContribution = null;

        for ( ContributionRecord contribution : contributions )
        {
            // Consecutive AI response detection.
            //
            // Condition: two successive AI-generated contributions with the
            // same modelId and both with a non-null responseId. Tool calls
            // also satisfy isAiGenerated() (they have modelId + responseId),
            // so we exclude them explicitly — a tool call between two text
            // responses is a healthy sequence, not corruption.
            //
            // We do not restrict the check to matching modelIds because
            // two different models responding back-to-back also violates
            // role alternation for each of them individually. The scar
            // text is generic enough to be informative regardless of which
            // model pair is involved.
            if (   previousAiContribution != null
                && contribution.isAiGenerated()
                && !contribution.isToolCall()
                && !previousAiContribution.isToolCall() )
            {
                // Two consecutive AI text responses — insert a transient
                // lost-data scar Exchange to separate them. The scar
                // Exchange is attributed to the system participant so that
                // all provider clients project it as a user-role Part,
                // satisfying the alternation constraint universally.
                exchanges.add( buildTransientLostDataScar() );
            }

            Exchange exchange = compileContribution( contribution );
            if ( exchange != null )
            {
                exchanges.add( exchange );
            }

            // Advance the previous-AI-contribution cursor only for
            // AI-generated contributions. Human turns, tool results,
            // and persisted scars reset the window — if any of those
            // appear between two AI responses the sequence is healthy
            // and previousAiContribution should not carry across them.
            if ( contribution.isAiGenerated() )
            {
                previousAiContribution = contribution;
            }
            else
            {
                previousAiContribution = null;
            }
        }

        if ( exchanges.isEmpty() )
        {
            return null;
        }

        return new AIRequest(
                DEFAULT_SYSTEM_INSTRUCTION,
                exchanges,
                Collections.emptyList(),
                Collections.emptyList(),
                null );
    }


    // -------------------------------------------------------------------------
    // findByToolCallId — locate a matched tool call pair
    // -------------------------------------------------------------------------

    /**
     * Returns both Contributions linked by the given tool call ID.
     *
     * @param toolCallId the tool call ID to look up
     * @return a List containing the matched pair; may be empty or contain
     *         only one entry if the pair is incomplete
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> findByToolCallId( String toolCallId )
            throws SQLException
    {
        return ContributionRecord.findByToolCallId( salonDirectory, toolCallId );
    }


    // -------------------------------------------------------------------------
    // Accessors
    // -------------------------------------------------------------------------

    /**
     * Returns the Salon directory this manager is bound to.
     *
     * @return absolute path to the Salon directory
     */
    public Path getSalonDirectory()
    {
        return salonDirectory;
    }


    // -------------------------------------------------------------------------
    // Private — transient scar construction
    // -------------------------------------------------------------------------

    /**
     * Builds a transient in-memory Exchange representing a lost-data scar.
     *
     * <p>This Exchange is never persisted. It is inserted into the compiled
     * Exchange list only during {@link #buildRequest} when consecutive
     * AI-generated text responses from the same model are detected,
     * indicating that one or more contributions were lost between them.</p>
     *
     * <p>The Exchange contains a single {@link TextPart} attributed to
     * {@link ContributionRecord#SYSTEM_PARTICIPANT_ID} with timestamp
     * {@code Instant.now()}. Attribution to the system participant ensures
     * that all three provider clients (Gemini, Claude, OpenAI) project
     * this Part into a user-role turn, which separates the two consecutive
     * model turns and satisfies the universal role-alternation constraint.</p>
     *
     * @return a transient Exchange containing the lost-data scar TextPart
     */
    private Exchange buildTransientLostDataScar()
    {
        List<Part> parts = new ArrayList<>();
        parts.add( new TextPart(
                ContributionRecord.SYSTEM_PARTICIPANT_ID,
                Instant.now(),
                LOST_DATA_SCAR_TEXT ) );
        return new Exchange( parts );
    }


    // -------------------------------------------------------------------------
    // Private — contribution compilation
    // -------------------------------------------------------------------------

    /**
     * Compiles a single {@link ContributionRecord} into an {@link Exchange}.
     * Returns null if the contribution produces no Parts.
     *
     * <p>Compilation rules by contribution kind:</p>
     * <ul>
     *   <li><strong>Scar:</strong> one {@link TextPart} containing the
     *       formatted failure description from
     *       {@link ContributionRecord#getScarDescription()}.</li>
     *   <li><strong>Tool call:</strong> one {@link ToolCallPart}.</li>
     *   <li><strong>Tool result:</strong> one {@link ToolResultPart}.</li>
     *   <li><strong>AI response:</strong> optional
     *       {@link InstructionPart}(SYSTEM) for the system instruction
     *       stored with this contribution, optional
     *       {@link InstructionPart}(CUSTOM) for any custom instruction,
     *       then one {@link AiResponsePart} carrying the response text
     *       plus all provenance fields (modelId, provider,
     *       thoughtSignature, previousResponseId).</li>
     *   <li><strong>Human statement:</strong> optional
     *       {@link FileReferencePart} (emitted first, so the LLM sees
     *       the file before the comment), then optional
     *       {@link TextPart}.</li>
     * </ul>
     *
     * <p>Note on ordering: {@code isScar()} is tested first because a scar
     * has {@code failureReason} non-null but may also have {@code modelId}
     * non-null (scars are attributed to the participant that failed).
     * {@code isToolCall()} is tested before {@code isAiGenerated()} because
     * tool calls satisfy {@code isAiGenerated()} — both have modelId and
     * responseId — and must be handled as tool calls, not as text responses.</p>
     *
     * @param contribution the contribution to compile
     * @return an Exchange, or null if no Parts were produced
     * @throws IOException if a blob utterance cannot be read
     */
    private Exchange compileContribution( ContributionRecord contribution )
            throws IOException
    {
        Instant    timestamp = Instant.ofEpochMilli( contribution.timestamp );
        List<Part> parts     = new ArrayList<>();

        if ( contribution.isScar() )
        {
            // Scars are represented as plain text — the description is
            // formatted for LLM consumption by getScarDescription().
            parts.add( new TextPart(
                    contribution.participantId,
                    timestamp,
                    contribution.getScarDescription() ) );
        }
        else if ( contribution.isToolCall() )
        {
            parts.add( new ToolCallPart(
                    contribution.participantId,
                    timestamp,
                    contribution.toolCallId,
                    contribution.toolCallName,
                    contribution.toolParameters,
                    contribution.modelId ) );
        }
        else if ( contribution.isToolResult() )
        {
            parts.add( new ToolResultPart(
                    contribution.participantId,
                    timestamp,
                    contribution.toolCallName,
                    contribution.toolCallId,
                    contribution.toolParameters,
                    false ) );
        }
        else if ( contribution.isAiGenerated() )
        {
            // AI responses may carry system and custom instructions that
            // were in effect when the response was produced. Emit them
            // as InstructionParts so the receiving LLM has full context.
            if ( contribution.systemInstruction != null )
            {
                parts.add( new InstructionPart(
                        "system",
                        timestamp,
                        contribution.systemInstruction,
                        InstructionPart.Scope.SYSTEM ) );
            }
            if ( contribution.customInstruction != null )
            {
                parts.add( new InstructionPart(
                        contribution.participantId,
                        timestamp,
                        contribution.customInstruction,
                        InstructionPart.Scope.CUSTOM ) );
            }

            // The response text itself, plus all provenance fields needed
            // by AIClient subclasses to reconstruct provider-specific state.
            String utteranceText = contribution.getUtterance();
            if ( utteranceText != null )
            {
                parts.add( new AiResponsePart(
                        contribution.participantId,
                        timestamp,
                        utteranceText,
                        contribution.modelId,
                        contribution.thoughtSignature,
                        contribution.responseId ) );
            }
        }
        else
        {
            // Human statement: file reference first, then utterance text.
            // The ordering ensures the LLM reads "here is the file, here
            // is what I want to say about it" — not the reverse.
            if ( contribution.hasFile() )
            {
                parts.add( new FileReferencePart(
                        contribution.participantId,
                        timestamp,
                        contribution.localFilePath,
                        deriveMimeType( contribution.originalFilename ) ) );
            }

            if ( contribution.hasUtterance() )
            {
                parts.add( new TextPart(
                        contribution.participantId,
                        timestamp,
                        contribution.getUtterance() ) );
            }
        }

        if ( parts.isEmpty() )
        {
            return null;
        }

        return new Exchange( parts );
    }

    /**
     * Attempts to extract a tool name from a JSON string by looking for
     * a {@code "name"} key at the top level.
     *
     * <p>Deliberately naive for phase 1 — avoids a JSON library dependency.
     * Will be replaced with Jackson in phase 2.</p>
     *
     * @param json the JSON string to search; may be null
     * @return the tool name if found, or {@code "unknown"} if not
     */
    private String extractToolName( String json )
    {
        if ( json == null )
            return "unknown";

        int nameIndex = json.indexOf( "\"name\"" );
        if ( nameIndex == -1 )
            return "unknown";

        int colonIndex = json.indexOf( ':', nameIndex );
        if ( colonIndex == -1 )
            return "unknown";

        int openQuote = json.indexOf( '"', colonIndex );
        if ( openQuote == -1 )
            return "unknown";

        int closeQuote = json.indexOf( '"', openQuote + 1 );
        if ( closeQuote == -1 )
            return "unknown";

        return json.substring( openQuote + 1, closeQuote );
    }

    /**
     * Derives a MIME type from a filename based on its extension.
     *
     * <p>Phase 1 covers the most common file types for academic peer review.
     * A more complete implementation is deferred to phase 2.</p>
     *
     * @param filename the original filename; may be null
     * @return the derived MIME type string
     */
    private String deriveMimeType( String filename )
    {
        if ( filename == null )
            return "application/octet-stream";

        String lower = filename.toLowerCase();

        if ( lower.endsWith( ".pdf" ) )  return "application/pdf";
        if ( lower.endsWith( ".txt" ) )  return "text/plain";
        if ( lower.endsWith( ".md" ) )   return "text/markdown";
        if ( lower.endsWith( ".png" ) )  return "image/png";
        if ( lower.endsWith( ".jpg" )
          || lower.endsWith( ".jpeg" ) ) return "image/jpeg";
        if ( lower.endsWith( ".json" ) ) return "application/json";
        if ( lower.endsWith( ".csv" ) )  return "text/csv";
        if ( lower.endsWith( ".html" ) ) return "text/html";

        return "application/octet-stream";
    }
}
