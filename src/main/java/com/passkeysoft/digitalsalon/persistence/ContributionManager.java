package com.passkeysoft.digitalsalon.persistence;

import com.passkeysoft.digitalsalon.api.AIClient;
import com.passkeysoft.digitalsalon.dto.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.passkeysoft.digitalsalon.persistence.ContributionRecord.INLINE_CONTENT_THRESHOLD_BYTES;

/**
 * Manages contribution persistence and AIRequest compilation for all Salons.
 *
 * <p>A single {@code ContributionManager} instance serves the entire
 * application. It is constructed with the root directory that contains
 * all Salon subdirectories. Each operation that touches a specific Salon's
 * database takes a {@code salonId} parameter; the manager resolves the
 * full path internally as {@code salonsRootDirectory/salonId}.</p>
 *
 * <p>This is the sole entry point for creating and querying
 * {@link ContributionRecord} instances. Factory methods for each
 * contribution kind live here rather than on {@code ContributionRecord}
 * so that the salon path is resolved in exactly one place and callers
 * never handle raw paths.</p>
 *
 * <p>Responsibilities:</p>
 * <ul>
 *   <li>Resolving Salon paths from Salon IDs</li>
 *   <li>Constructing {@link ContributionRecord} instances via factory
 *       methods, including blob I/O at construction time</li>
 *   <li>Persisting new Contributions</li>
 *   <li>Returning an {@link Acknowledgement} after each successful
 *       persist, for broadcast to human participants</li>
 *   <li>Querying contribution history by Salon</li>
 *   <li>Applying {@link ContextWindowPolicy} to select Contributions
 *       before AIRequest compilation</li>
 *   <li>Building a canonical {@link AIRequest} from selected
 *       Contributions, encoding all provenance fields into the
 *       appropriate Part subclasses</li>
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
    private final ParticipantManager participantManager;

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

        RETRY,

        /** Reserved — not yet implemented. */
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
    static public final String DEFAULT_SYSTEM_INSTRUCTION =
            "You are participating in a structured multi-participant academic "
            + "peer review. Participants are identified by their contribution "
            + "number, timestamp, and participant ID in the prefix on each "
            + "contribution. You may refer back to any prior contribution by "
            + "its contribution number. Evaluate arguments on their merits "
            + "and maintain awareness of the full conversation history.";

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
     * database retains the true history; only the wire-format projection
     * receives the bridge, allowing the service to continue rather than
     * fail on a corrupt context.</p>
     *
     * <p>Attribution is to MCP so that all three provider clients project
     * this as a user-role Part, which naturally separates the two
     * consecutive model turns and satisfies the strict role-alternation
     * constraint enforced by every LLM provider.</p>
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

    /**
     * The root directory that contains all Salon subdirectories.
     * Each Salon's path is resolved as {@code salonsRootDirectory/salonId}.
     */
    private final Path salonsRootDirectory;


    // -------------------------------------------------------------------------
    // Constructor
    // -------------------------------------------------------------------------

    /**
     * Constructs a ContributionManager rooted at the given directory.
     * The contributions table for each Salon is initialized lazily on
     * first use — no explicit setup call is required here.
     *
     * @param salonsRootDirectory absolute path to the directory that
     *                            contains all Salon subdirectories
     */
    public ContributionManager( ParticipantManager participantManager, Path salonsRootDirectory )
    {
        try
        {
            Files.createDirectories( salonsRootDirectory );
        }
        catch (IOException ignore)
        { }
        this.salonsRootDirectory = salonsRootDirectory;
        this.participantManager = participantManager;
    }

    // -------------------------------------------------------------------------
    // Factory methods — construct ContributionRecords for each kind
    // -------------------------------------------------------------------------

    /**
     * Creates a ContributionRecord for a human statement: a text utterance,
     * a file upload, or both simultaneously. At least one of
     * {@code utteranceText} and {@code filePath} must be non-null.
     *
     * @param salonId       the Salon this contribution belongs to
     * @param participantId the human participant's ID
     * @param utteranceText the natural language text, or null if none
     * @param modelId       the model that should respond; 0 if no LLM
     *                      response is needed
     * @param filePath      path to the uploaded file, or null if none
     * @return a new ContributionRecord for a human statement
     * @throws IOException              if the blob file cannot be written
     * @throws IllegalArgumentException if both utteranceText and filePath
     *                                  are null
     */
    public ContributionRecord forHumanStatement(
            String salonId,
            int participantId,
            String utteranceText,
            int modelId,
            Path filePath )
            throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord( salonsRootDirectory.resolve( salonId ));
        record.participantId = participantId;
        record.modelId       = modelId;
        record.setUtterance( utteranceText );

        if ( filePath != null )
        {
            record.localFilePath    = filePath.toString();
        }

        return record;
    }

    /**
     * Creates a ContributionRecord for an AI-generated text response.
     *
     * <p>After calling this method and before calling {@link ContributionRecord#save()},
     * the following fields may be set directly as needed:
     * {@code thoughtSignature}, {@code systemInstruction},
     * {@code customInstruction}.</p>
     *
     * <p>If {@code groundingMetadata} is non-null, it is written to a blob
     * file. A write failure logs a warning but does not fail the record —
     * grounding metadata is supplementary provenance.</p>
     *
     * @param salonId           the Salon this contribution belongs to
     * @param participantId     the AI participant's ID (equals modelId)
     * @param utteranceText     the LLM's response text
     * @param modelId           the model identifier
     * @param responseId        opaque provider response ID; must not be null
     * @param temperature       the temperature parameter used
     * @param topP              the top_p parameter used
     * @param inputTokens       number of input tokens consumed
     * @param outputTokens      number of output tokens produced
     * @param cachedTokens      number of tokens served from cache
     * @param groundingMetadata raw grounding metadata JSON, or null
     * @return a new ContributionRecord for an AI response
     * @throws IOException if the utterance blob file cannot be written
     */
    public ContributionRecord forAiResponse(
            String  salonId,
            int     participantId,
            String  utteranceText,
            int     modelId,
            String  responseId,
            Double  temperature,
            Double  topP,
            Integer inputTokens,
            Integer outputTokens,
            Integer cachedTokens,
            String  groundingMetadata ) throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord( salonsRootDirectory.resolve( salonId ) );
        record.participantId = participantId;
        record.modelId       = modelId;
        record.responseId    = responseId;
        record.temperature   = temperature;
        record.topP          = topP;
        record.inputTokens   = inputTokens;
        record.outputTokens  = outputTokens;
        record.cachedTokens  = cachedTokens;
        record.setUtterance( utteranceText );
        record.setGroundingMetadata( groundingMetadata );
        return record;
    }

    /**
     * Creates a ContributionRecord for an AI-generated text response from
     * a canonical {@link AIResponse}. The {@code participantId} is set to
     * {@code response.modelId} per the invariant that LLM participant IDs
     * equal their model ID exactly.
     *
     * @param salonId  the Salon this contribution belongs to
     * @param response the canonical AIResponse returned by {@link AIClient#send}
     * @return a new ContributionRecord for an AI response
     * @throws IOException  if the utterance blob file cannot be written
     * @throws SQLException if the database cannot be initialized
     */
    public ContributionRecord forAiResponse( String salonId, int modelParticipant,  // modelParticipant is probably unnecessary.
            AIResponse response )
            throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord(
                salonsRootDirectory.resolve( salonId ) );
        record.participantId    = modelParticipant;
        record.modelId          = response.modelParticipantId;
        record.responseId       = response.responseId;
        record.inputTokens      = response.inputTokens;
        record.outputTokens     = response.outputTokens;
        record.cachedTokens     = response.cachedTokens;
        if (response.failureExplanation != null)
            record.setUtterance( response.failureExplanation );
        else
            record.setUtterance( response.responseText );
        record.setGroundingMetadata( response.groundingMetadata );
        record.failureReason = response.failureReason;
//        if (null != response.thoughtSignature && !response.thoughtSignature.isBlank())
            record.thoughtSignature = response.thoughtSignature;
        return record;
    }
    /**
     * Creates a ContributionRecord for an LLM tool call.
     *
     * @param salonId        the Salon this contribution belongs to
     * @param participantId  the AI participant requesting the invocation
     * @param toolCallName   the name of the tool being called
     * @param toolCallId     unique ID linking this call to its result
     * @param toolParameters the tool arguments as a JSON string
     * @param responseId     opaque provider response ID
     * @return a new ContributionRecord for a tool call
     */
    public ContributionRecord forToolCall(
            String salonId,
            int    participantId,
            String toolCallName,
            String toolCallId,
            String toolParameters,
            String utterance,
            String responseId,
            String thoughtSignature )
            throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord( salonsRootDirectory.resolve( salonId ) );
        record.participantId  = participantId;
        record.toolCallName   = toolCallName;
        record.toolCallId     = toolCallId;
        record.toolParameters = toolParameters;
        record.setUtterance( utterance );
        record.modelId        = participantId;
        record.responseId     = responseId;
        record.thoughtSignature = thoughtSignature;
        return record;
    }

    /**
     * Creates a ContributionRecord for a tool result. The result may be
     * authored by the system or by a human HITL participant. At least one
     * of {@code toolResultJson}, {@code utteranceText}, or {@code filePath}
     * must be non-null.
     *
     * @param salonId        the Salon this contribution belongs to
     * @param participantId  the participant returning the result;
     *                       {@link ContributionRecord#SYSTEM_PARTICIPANT_ID}
     *                       for automated results, or a human participant
     *                       ID for HITL
     * @param toolName       the name of the tool whose result this is
     * @param toolCallId     unique ID matching the originating tool call
     * @param toolResultJson the tool result as a JSON string, or null
     * @param utteranceText  optional natural language context, or null
     * @param filePath       optional path to an uploaded file, or null
     * @return a new ContributionRecord for a tool result
     * @throws IOException if the utterance blob file cannot be written
     */
    public ContributionRecord forToolResult(
            String salonId,
            int participantId,
            String toolName,
            String toolCallId,
            String toolResultJson,
            String utteranceText,
            Path   filePath ) throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord( salonsRootDirectory.resolve( salonId ) );
        record.participantId  = participantId;
        record.toolCallName   = toolName;
        record.toolCallId     = toolCallId;
        if (null != toolResultJson && toolResultJson.getBytes( StandardCharsets.UTF_8 ).length
                <= INLINE_CONTENT_THRESHOLD_BYTES )
        {
            record.toolParameters    = toolResultJson;
        }
        else
        {
//            record.setGroundingMetadata( toolResultJson );
            String blobName = participantId + "_" + record.timestamp + ".tool.json";
            try
            {
                Files.writeString(
                        record.salonPath.resolve( blobName ),
                        toolResultJson,
                        StandardCharsets.UTF_8 );
                record.groundingBlobFileName = blobName;
            }
            catch ( IOException ex )
            {
                System.err.println( "WARNING: Could not write grounding metadata blob: "
                        + blobName + " — " + ex.getMessage() );
            }
            record.toolParameters = "";
        }
        record.setUtterance( utteranceText );

        if ( filePath != null )
        {
            record.localFilePath    = filePath.toString();
        }
        return record;
    }

    /**
     * Creates a ContributionRecord for a scar — a synthetic failure record
     * written when an LLM invocation fails. Scars are attributed to the AI
     * participant that failed. A scar can only be created when a model was invoked
     *
     * @param salonId            the Salon this contribution belongs to
     * @param participantId      the AI participant that failed
     * @param failureReason      the failure reason code: NETWORK_ERROR,
     *                           SAFETY_BLOCK, MODEL_REFUSAL, INVALID_REQUEST,
     *                           TOOL_FAILURE, STALE_FILE_ID, PARSE_ERROR
     * @param failureExplanation the provider's explanation, or null
     * @return a new ContributionRecord for a scar
     * @throws IOException if the utterance blob file cannot be written
     */
    public ContributionRecord forScar(
            String salonId,
            int participantId,
            String failureReason,
            String failureExplanation ) throws SQLException, IOException
    {
        ContributionRecord record = new ContributionRecord( salonsRootDirectory.resolve( salonId ) );
        record.participantId = participantId;
        record.failureReason = failureReason;
        record.modelId       = 0;
        record.setUtterance( failureExplanation );
        record.responseId = UUID.randomUUID().toString() ;
        return record;
    }


    // -------------------------------------------------------------------------
    // add() — persist a contribution
    // -------------------------------------------------------------------------

    /**
     * Persists the given Contribution to the Salon's database and returns
     * a boolean indicating success.
     *
     * <p>The Contribution must have been constructed by one of the factory
     * methods on this class. {@code contribution.recordId} must be {@code -1}
     * on entry.</p>
     *
     * @param contribution the Contribution to persist; must have
     *                     {@code recordId == -1}
     * @return the record Id of the added contribution
     * @throws SQLException if the database insert fails
     */
    public int add( ContributionRecord contribution )
            throws SQLException
    {
        if ( contribution.recordId != -1 )
            return contribution.contributionId;

        contribution.save();
        contribution.contributionId = contribution.recordId;
        return contribution.recordId;
    }

    public int addReplacement( ContributionRecord contribution, int replaced )
            throws SQLException
    {
        if ( contribution.recordId == -1 )
        {
            contribution.save();
            contribution.contributionId = contribution.recordId;
        }
        ContributionRecord oldContribution = contribution.findById( replaced ).orElse( null );
        if (null != oldContribution)
            oldContribution.supersede( contribution.recordId );
        return contribution.recordId;
    }


    // -------------------------------------------------------------------------
    // acknowledge() — construct Acknowledgements for broadcast or display
    // -------------------------------------------------------------------------

     /**
     * Constructs and returns an {@link Acknowledgement} for the given
     * contribution record. Called by the MCP after a successful
     * {@link #add(ContributionRecord)} for conversation-visible contributions.
     *
     * @param contribution the persisted contribution
     * @param displayName  the display name of the authoring participant
     * @param salonId      the Salon ID
     * @return an Acknowledgement suitable for broadcast
     * @throws IOException if the utterance blob file cannot be read
     */
    public Acknowledgement acknowledge( ContributionRecord contribution,
                                        String displayName,
                                        String salonId )
            throws IOException
    {
        return new Acknowledgement( salonId, displayName, -1, contribution );
    }

    public ContributionRecord findByContributionId( String salonId, int recordId )
            throws SQLException
    {
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ))
                .findById( recordId )
                .orElse( null );
    }
    
    /**
     * Returns the record ids of every contribution in the Salon whose
     * {@code superseded_by_id} equals {@code supersededById}, in
     * record_id order.
     *
     * @param salonId        the Salon to query
     * @param supersededById the superseded_by_id value to match
     * @return the matching record ids; empty if none
     * @throws SQLException if the query fails
     */
    public List<Integer> findIdsSupersededBy( String salonId, int supersededById )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE superseded_by_id = ?"
                + " ORDER BY record_id";
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) )
                .findWhere( sql, supersededById )
                .stream()
                .map( contribution -> contribution.recordId )
                .toList();
    }
    
    /**
     * Returns every contribution in the Salon, in {@code record_id} order,
     * with each superseded contribution's position in that ordering filled
     * by the content of whatever currently replaces it.
     *
     * <p>Supersession chains can run arbitrarily deep and are not
     * necessarily sequential (record ids in a chain need not be
     * contiguous), so a single record's own {@code supersededById} field is
     * not sufficient to know whether it has itself been superseded — that
     * fact only ever exists as a forward-pointing field on some other,
     * earlier record. {@code hidden} accumulates those forward pointers as
     * they're read, in the same single ascending pass, since a chain's
     * source is always visited before its target: {@code supersededById}
     * can only point to a higher record id than the record it's set on.</p>
     *
     * @param salonId the Salon to query
     * @return a List of contributions in record_id order, with superseded
     *         entries replaced by their current content; empty if none
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> collapseForward( String salonId )
            throws SQLException
    {
        List<ContributionRecord> all = findAll( salonId );

        // Just an easy way to look up a contribution by ID.
        Map<Integer, ContributionRecord> contributionById = all
                .stream()
                .collect( Collectors.toMap( c -> c.recordId, c -> c ) );

        // This is the result list
        List<ContributionRecord> resolved = new ArrayList<>();
        // Replacements already shown, so that each is shown only once.
        Set<Integer> emitted = new HashSet<>();
        
        // contributions that should be hidden going forward.
        Set<Integer> hidden = new HashSet<>();
        
        // a record of the replacement contributions which a list of all
        // the contributions that it replaces
        Map<Integer, List<Integer>> replacedPositions = new HashMap<>();
        
        for (ContributionRecord contribution : all)
        {
            // use recordId instead of contributionId in the unlikely event that it was replaced.
            int slotNumber = contribution.recordId;
            
            if (   contribution.supersededById == 0 // A hiddel contribution
                || hidden.contains( contribution.recordId ))    // somebody thought this should be ignored too,
                continue;

            // run the chain of replacements until we hit the hidden replacement
            // at the end of the chain.
            while (contribution.supersededById > 0)
            {
                int replacementId = contribution.supersededById;
                // remember that this contribution was replaced. Don't just set the replacement
                // id to zero incase someone else relies on the same chain.
                hidden.add( replacementId );
                contribution = contributionById.get( replacementId );
            }
            // if the eventual contribution is not where we started, then it
            // must have been superseded.
            if (contribution.recordId != slotNumber)
            {
                // This contribution got replaced. Add its contribution to the replaced
                // contribution list.
                List<Integer> positions = replacedPositions.get( contribution.recordId );
                if (null == positions)
                {
                    positions = new ArrayList<>();
                    replacedPositions.put( contribution.recordId, positions );
                }
                positions.add( slotNumber );
            }
            // If it's already in the output list, don't add it.
            if (!emitted.add( contribution.recordId ))
                continue;
            
            // This only replaces the contribution id if it is a replacement contribution
//            contribution.contributionId = slotNumber;
            resolved.add( contribution );
        }
        
        // Now go through the output list one more time to see if any replacement
        // contributions need to be augmented
        for (ContributionRecord contribution : resolved)
        {
            List<Integer> positions = replacedPositions.get( contribution.recordId );
            if (null != positions && ! positions.isEmpty())     // This test will only rarely be satisfied
            {
                // We are replacing this contribution. Add a message telling the caller
                // which contributions will be replaced.
                String replacementNote = "\n\nContribution replaces " + positions.stream()
                        .map( position -> "[" + position + "]" )
                        .collect( Collectors.joining( ", " ) );
                contribution.suffix = replacementNote;
            }
        }
        return resolved;
    }

    /**
     * Copies the contributions of one Salon into another Salon's
     * database, in record_id order, as a single transaction. Each superseded
     * contribution is copied as its final replacement, in the original's
     * position; replacements, intermediate versions and suppressed
     * contributions are not copied separately. Copied contributions receive
     * new record ids in the target and are not marked superseded.
     *
     * @param sourceSalonId the Salon to copy from
     * @param targetSalonId the Salon to copy into; its directory must exist
     * @throws SQLException if a query or insert fails; nothing is committed
     */
    public void copyContributions( String sourceSalonId, String targetSalonId )
            throws SQLException
    {
        Path targetSalonPath = salonsRootDirectory.resolve( targetSalonId );
        ContributionRecord targetTable = new ContributionRecord( targetSalonPath );
        try (Connection connection = targetTable.openTransactionalConnection())
        {
            try
            {
                for (ContributionRecord contribution : collapseForward( sourceSalonId ))
                {
                    contribution.salonPath      = targetSalonPath;
                    contribution.recordId       = -1;
                    contribution.supersededById = -1;
                    contribution.save( connection );
                }
                connection.commit();
            }
            catch (SQLException e)
            {
                connection.rollback();
                throw e;
            }
        }
    }

    /**
     * Returns a paginated list of Acknowledgements for display in the UI.
     *
     * <p>Used at login time to populate the initial conversation view and
     * on scroll-up to load older contributions. Each Acknowledgement in the
     * returned list corresponds to one persisted Contribution.</p>
     *
     * <p>A {@code startRecordId} of {@code -1} starts from the most recent
     * contribution and works backwards. Any other value starts from that
     * record ID. The {@code recordId} of the last item in the returned list
     * serves as the cursor for the next paginated request.</p>
     *
     * @param salonId       the Salon to query
     * @param startRecordId the record ID to start from, or {@code -1} for
     *                      the most recent
     * @param count         the maximum number of Acknowledgements to return;
     *                      values less than 1 are treated as 1
     * @return a list of Acknowledgements in chronological order
     * @throws SQLException if the query fails
     * @throws IOException  if a blob utterance cannot be read
     */
    public List<Acknowledgement> acknowledge( String salonId,
                                              int startRecordId,
                                              int count )
            throws SQLException, IOException
    {
        if ( count < 1 )
            count = 1;

        ArrayList<Acknowledgement> results = new ArrayList<>( count );
        List<ContributionRecord> contributions = collapseForward( salonId );
        Map<Integer, Integer> index = new HashMap<>();
        int iteration = 0;
        for ( ContributionRecord contribution : contributions )
        {
            if (null == contribution.toolCallId)
            {
                index.put( contribution.contributionId, results.size() );
                Acknowledgement acknowledgement = new Acknowledgement( salonId, null,
                        iteration, contribution );
                results.add( acknowledgement );
                iteration ++;
            }
        }
        int last;
        try
        {
            if (startRecordId < 0)
            {
                last = results.size();
            }
            else
            {
                last = index.getOrDefault( startRecordId, 0 );
            }
        }
        catch (NoSuchElementException ignore)
        {
            return Collections.emptyList();
        }
        return results.subList( Math.max(0, last - count), last);
    }


    // -------------------------------------------------------------------------
    // buildRequest() — compile contributions into an AIRequest
    // -------------------------------------------------------------------------

    /**
     * Builds a canonical {@link AIRequest} from the Salon's current
     * conversation history, applying the specified context window policy.
     *
     * <p>Each current Contribution produces exactly one Exchange containing
     * one or more Parts. Every Part carries the {@code recordId} of its
     * originating Contribution so that LLMs can refer back to specific
     * contributions by number.</p>
     *
     * <p>Part types by contribution kind:</p>
     * <ul>
     *   <li>Tool call → {@link ToolCallPart}</li>
     *   <li>Tool result → {@link ToolResultPart}</li>
     *   <li>AI response → optional {@link InstructionPart}(SYSTEM) +
     *       optional {@link InstructionPart}(CUSTOM) +
     *       {@link AiResponsePart}</li>
     *   <li>Human statement → optional {@link FileReferencePart} (first)
     *       + optional {@link TextPart}</li>
     * </ul>
     *
     * <h2>Consecutive AI response detection</h2>
     * <p>When two consecutive AI-generated contributions are detected
     * (both satisfy {@code isAiGenerated()} and neither is a tool call),
     * one or more contributions were lost between them. A transient
     * lost-data scar Exchange is inserted between them in the compiled
     * Exchange list. The scar is never written to the database.</p>
     *
     * <p>Returns null if the selected contributions produce no Exchanges
     * (empty Salon).</p>
     *
     * @param salonId                 the Salon to compile
     * @param windowSize              number of contributions to include when policy
     *                                is {@link ContextWindowPolicy#WINDOWED}
     * @return a canonical AIRequest, or null if no Exchanges were produced
     * @throws SQLException if the Contribution query fails
     * @throws IOException  if a blob file cannot be read during compilation
     */
    public AIRequest buildRequest( String salonId,
                                   int windowSize )
            throws SQLException, IOException
    {
        List<Exchange> exchanges = new ArrayList<>();

        // previousAiContribution tracks the last AI-generated contribution
        // seen, for consecutive-response detection. Advanced only for
        // AI-generated contributions; reset to null for human turns, tool
        // results, and persisted scars.
        ContributionRecord previousAiContribution = null;
        List<ContributionRecord> contributions = collapseForward( salonId );
        for ( ContributionRecord contribution : contributions )
        {
            // Consecutive AI response detection.
            // Condition: two successive AI-generated contributions, neither
            // of which is a tool call. Tool calls also satisfy isAiGenerated()
            // (they have modelId + responseId), so we exclude them explicitly
            // — a tool call between two text responses is a healthy sequence.
            //
            // We do not restrict the check to matching modelIds because
            // two different models responding back-to-back also violates
            // role alternation for each of them individually. The scar
            // text is generic enough to be informative regardless of which
            // model pair is involved.
            if (    null != previousAiContribution
                 && contribution.isAiGenerated()
                 && !contribution.isToolCall()
                 && !previousAiContribution.isToolCall() )
            {
                exchanges.add( buildTransientLostDataScar() );
            }
            Exchange exchange = compileContribution( contribution, salonId );
            if ( null != exchange )
                exchanges.add( exchange );

            if ( contribution.isAiGenerated() )
                previousAiContribution = contribution;
            else
                previousAiContribution = null;
        }

        if ( exchanges.isEmpty() )
            return null;

        if (0 > windowSize)
        {
            if (0 >= exchanges.size() + windowSize)
                return null;
            while (windowSize < 0)
            {
                exchanges.removeLast();
                windowSize++;
            }
        }
        else if (0 < windowSize)
        {
             // Time output to last windowSize exchanges; TODO: restore when needed
        }

        return new AIRequest(
                exchanges,
                Collections.emptyList(),    // safetySettings
                null );
    }


    // -------------------------------------------------------------------------
    // Query methods — moved from ContributionRecord static methods
    // -------------------------------------------------------------------------

    /**
     * Returns all contributions in the Salon in record_id order, including
     * superseded contributions.
     *
     * @param salonId the Salon to query
     * @return a List of all contributions; empty if none
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> findAll( String salonId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions ORDER BY record_id";
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) ).findWhere( sql );
    }

    /**
     * Returns every contribution in the Salon, in {@code record_id} order,
     * with each superseded contribution's position in that ordering filled
     * by the content of the contribution that replaced it rather than the
     * stale original.
     *
     * <p>{@link ContributionRecord#supersede(int)} forbids marking the same
     * contribution as superseded twice, but nothing prevents a replacement
     * contribution from itself being superseded later — so a chain such as
     * {@code A -> B -> C} is possible even though each individual
     * {@code supersede()} call is one-shot. This method follows such chains
     * to their end and emits the final version at the position of the
     * earliest (original) contribution in the chain, so a caller sees the
     * current content in its original chronological slot rather than the
     * position of whichever edit happened to introduce it.</p>
     *
     * @param salonId the Salon to query
     * @return a List of contributions in record_id order, with superseded
     *         entries replaced by their eventual successor; empty if none
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> findAllCollapsedOld( String salonId )
            throws SQLException
    {
        List<ContributionRecord> all = findAll( salonId );   // record_id order

        // builds a lookup map of contributions by recordId
        Map<Integer, ContributionRecord> byId = new HashMap<>();
        for ( ContributionRecord record : all )
            byId.put( record.recordId, record );

        Set<Integer> skip = new HashSet<>();
        // This is the new output list.
        List<ContributionRecord> result = new ArrayList<>( all.size() );
        // go through the complete list again, looking for replacements.
        for ( ContributionRecord record : all )
        {
            if (0 == record.supersededById)
                continue;       // a "hidden" record.

            ContributionRecord current = record;    // The candidate contribution
            while (    0 < current.supersededById
                    && byId.containsKey( current.supersededById ) ) // If this is not true, something is horribly wrong.
            {
                current = byId.get( current.supersededById );
            }
            result.add( current );
        }
        return result;
    }

    /* *
     * Returns all current (non-superseded) contributions in conversation
     * order.
     *
     * @param salonId the Salon to query
     * @return a List of current contributions oldest-first; empty if none
     * @throws SQLException if the query fails
     *  /
    public List<ContributionRecord> findAllCurrentOld( String salonId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE superseded_by_id = -1"
                + " ORDER BY record_id";
        List<ContributionRecord> contributions =
                new ContributionRecord( salonsRootDirectory.resolve( salonId ) ).findWhere( sql );
        return contributions;
    } */

    /* *
     * Returns the most recent {@code windowSize} current contributions
     * in chronological order.
     *
     * @param salonId    the Salon to query
     * @param windowSize the maximum number of contributions to return
     * @return a List of the most recent current contributions, oldest-first
     * @throws SQLException if the query fails
     *  /
    public List<ContributionRecord> findMostRecentCurrent( String salonId,
                                                            int    windowSize )
            throws SQLException
    {
        String sql = "SELECT * FROM ("
                + " SELECT * FROM contributions"
                + " WHERE superseded_by_id = -1"
                + " ORDER BY record_id DESC"
                + " LIMIT ?"
                + ") ORDER BY record_id";
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) )
                .findWhere( sql, windowSize );
    } */

    /**
     * Returns both contributions linked by the given tool call ID.
     *
     * @param salonId    the Salon to query
     * @param toolCallId the tool call ID to look up
     * @return a List containing the matched pair; may be empty or contain
     *         only one entry if the pair is incomplete
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> findByToolCallId( String salonId,
                                                       String toolCallId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE tool_call_id = ?"
                + " ORDER BY record_id";
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) )
                .findWhere( sql, toolCallId );
    }

    /**
     * Returns all contributions by the specified participant in the given
     * Salon, including superseded versions, in chronological order.
     *
     * @param salonId       the Salon to query
     * @param participantId the participant whose contributions to retrieve
     * @return a List of all contributions by that participant
     * @throws SQLException if the query fails
     */
    public List<ContributionRecord> findByParticipant( String salonId,
                                                        int participantId )
            throws SQLException
    {
        String sql = "SELECT * FROM contributions"
                + " WHERE participant_id = ?"
                + " ORDER BY record_id";
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) )
                .findWhere( sql, participantId );
    }

    /* *
     * Returns a page of contributions for Acknowledgement construction,
     * used by the paginated {@link #acknowledge(String, int, int)} method.
     * Starts from {@code startRecordId} (or the most recent if {@code -1})
     * and returns up to {@code count} contributions in reverse chronological order.
     *
     * @param record       the Salon database to query
     * @param startRecordId the record ID to start from, or {@code -1}
     * @param count         the maximum number of contributions to return
     * @return a List of contributions in reverse chronological order
     * @throws SQLException if the query fails
     * /
    private List<ContributionRecord> findForAcknowledge( ContributionRecord record,
                                                         int    startRecordId,
                                                         int    count )
            throws SQLException
    {
        String sql;

        if (startRecordId < 1)
        {
            sql = "SELECT * FROM contributions ORDER BY record_id DESC LIMIT 1";
            List<ContributionRecord> r = record.findWhere( sql );
            if (!r.isEmpty())
                startRecordId = r.getFirst().recordId;
            else
            {
                // No entries whatsoever. Now what?
            }
        }
        else
            startRecordId--;
        count--;    // account for inclusivity of between
        sql = "SELECT * FROM (" +
                "    SELECT * FROM contributions" +
                "    WHERE record_id BETWEEN ? AND ? " +
                "    ORDER BY record_id" +
                ") ORDER BY record_id DESC";
        return record.findWhere( sql, startRecordId - count, startRecordId );
    }
         */

    public ContributionRecord findLast( String salonId ) throws SQLException
    {
        return new ContributionRecord( salonsRootDirectory.resolve( salonId ) ).findLast().orElse( null );
    }

    // -------------------------------------------------------------------------
    // Private — transient scar construction
    // -------------------------------------------------------------------------

    /**
     * Builds a transient in-memory Exchange representing a lost-data scar.
     * Never persisted — inserted into the compiled Exchange list only when
     * consecutive AI-generated text responses are detected.
     *
     * <p>Attributed to MCP ({@code recordId = 0}) so all three provider
     * clients project this as a user-role Part, satisfying the universal
     * role-alternation constraint.</p>
     *
     * @return a transient Exchange containing the lost-data scar TextPart
     */
    private Exchange buildTransientLostDataScar()
    {
        List<Part> parts = new ArrayList<>();
        parts.add( new TextPart(
                0, "mcp",
                Instant.now(),
                0,
                LOST_DATA_SCAR_TEXT ) );
        return new Exchange( parts, 0 );
    }


    // -------------------------------------------------------------------------
    // Private — contribution compilation
    // -------------------------------------------------------------------------

    /**
     * Compiles a single {@link ContributionRecord} into an {@link Exchange}.
     * Returns null if the contribution produces no Parts.
     *
     * <p>Every Part receives {@code contribution.recordId} so that the LLM
     * can refer back to specific contributions by number.</p>
     *
     * <p>Compilation rules by contribution kind:</p>
     * <ul>
     *   <li><strong>Tool call:</strong> one {@link ToolCallPart}.</li>
     *   <li><strong>Tool result:</strong> one {@link ToolResultPart}.</li>
     *   <li><strong>AI response:</strong> optional
     *       {@link InstructionPart}(SYSTEM), optional
     *       {@link InstructionPart}(CUSTOM), then one
     *       {@link AiResponsePart}.</li>
     *   <li><strong>Human statement:</strong> optional
     *       {@link FileReferencePart} (first), then optional
     *       {@link TextPart}.</li>
     * </ul>
     *
     * <p>Note on ordering: {@code isScar()} is tested first because a scar
     * may also have {@code modelId} non-null. {@code isToolCall()} is tested
     * before {@code isAiGenerated()} because tool calls satisfy
     * {@code isAiGenerated()} and must not be handled as text responses.</p>
     *
     * @param contribution the contribution to compile
     * @return an Exchange, or null if no Parts were produced
     * @throws IOException if a blob utterance cannot be read
     */
    private Exchange compileContribution( ContributionRecord contribution, String salonId )
            throws IOException
    {
        Instant    timestamp       = Instant.ofEpochMilli( contribution.timestamp );
        int        contributionId  = contribution.recordId;
        List<Part> parts           = new ArrayList<>();
        String text = contribution.getUtterance();
        String name = participantManager.getParticipantName( contribution.participantId );
        if (contribution.isToolCall())
        {
            if (null != text && !text.isBlank())
            {
                parts.add( new TextPart( contribution.participantId, name, timestamp, contributionId, text  ));
            }
            parts.add( new ToolCallPart(
                    contribution.participantId,
                    name,
                    timestamp,
                    contributionId,
                    contribution.toolCallId,
                    contribution.toolCallName,
                    contribution.toolParameters,
                    contribution.getUtterance(), contribution.thoughtSignature ));
        }
        else if ( contribution.isToolResult() )
        {
            String response = contribution.toolParameters;
            if (null == response || response.isBlank())
            {
                response = contribution.getGroundingMetadata();
            }
            parts.add( new ToolResultPart(
                    contribution.participantId,
                    participantManager.getParticipantName( contribution.participantId ),
                    timestamp,
                    contributionId,
                    contribution.toolCallName,
                    contribution.toolCallId,
                    response,
                    false ) );
        }
        else if ( contribution.isAiGenerated() )
        {
            // Emit system and custom instructions as InstructionParts so
            // the receiving LLM has full provenance context.
            if ( contribution.systemInstruction != null )
            {
                parts.add( new InstructionPart(
                        0,
                        timestamp,
                        contributionId,
                        contribution.systemInstruction,
                        InstructionPart.Scope.SYSTEM ) );
            }
            if ( contribution.customInstruction != null )
            {
                parts.add( new InstructionPart(
                        contribution.participantId,
                        timestamp,
                        contributionId,
                        contribution.customInstruction,
                        InstructionPart.Scope.CUSTOM ) );
            }

            if (contribution.hasGrounding())
            {
                AiResponsePart part =
                    new AiResponsePart(
                        contribution.participantId,
                        participantManager.getParticipantName( contribution.participantId ),
                        timestamp,
                        contributionId,
                        contribution.getGroundingMetadata(),
                        contribution.modelId,
                        contribution.thoughtSignature,
                        contribution.responseId,
                        contribution.failureReason);
                part.setGrounding();
                parts.add( part );
            }
            StringBuilder utterance = new StringBuilder();
            if (null != contribution.failureReason
                    && !contribution.failureReason.isBlank())
                utterance.append( "[" ).append( contribution.failureReason ).append( "] " );
            if (contribution.getUtterance() != null )
                utterance.append(contribution.getUtterance() );
            String utteranceText = utterance.toString();
            if ( !utteranceText.isBlank() )
            {
                parts.add( new AiResponsePart(
                        contribution.participantId,
                        participantManager.getParticipantName( contribution.participantId ),
                        timestamp,
                        contributionId,
                        utteranceText,
                        contribution.modelId,
                        contribution.thoughtSignature,
                        contribution.responseId,
                        contribution.failureReason) );
            }
        }
        else
        {
            // Human statement: file reference first so the LLM sees the file
            // before the comment about it.
            if ( contribution.hasFile() )
            {
                parts.add( new FileReferencePart(
                        contribution.participantId,
                        participantManager.getParticipantName( contribution.participantId ),
                        timestamp,
                        contributionId,
                        contribution.localFilePath,
                        deriveMimeType( contribution.localFilePath )));
            }

            if ( contribution.hasUtterance() )
            {
                parts.add( new TextPart(
                        contribution.participantId,
                        participantManager.getParticipantName( contribution.participantId ),
                        timestamp,
                        contributionId,
                        contribution.getUtterance() ) );
            }
        }

        if ( parts.isEmpty() )
            return null;

        return new Exchange( parts, contribution.modelId );
    }

    /**
     * Derives a MIME type from a filename based on its extension.
     *
     * <p>Phase 1 covers the most common file types for academic peer
     * review. A more complete implementation is deferred to phase 2.</p>
     *
     * @param filename the original filename; may be null
     * @return the derived MIME type string
     */
    private String deriveMimeType( String filename )
    {
        if ( filename == null )
            return "application/octet-stream";

        String lower = filename.toLowerCase();

        if ( lower.endsWith( ".pdf" ))  return "application/pdf";
        if ( lower.endsWith( ".txt" ))  return "text/plain";
        if ( lower.endsWith( ".md" ))   return "text/markdown";
        if ( lower.endsWith( ".png" ))  return "image/png";
        if ( lower.endsWith( ".jpg" )
          || lower.endsWith( ".jpeg" )) return "image/jpeg";
        if ( lower.endsWith( ".json" )) return "application/json";
        if ( lower.endsWith( ".csv" ))  return "text/csv";
        if ( lower.endsWith( ".html" )) return "text/html";
        if (lower.endsWith( ".py" )) return "text/x-python";
        return "application/octet-stream";
    }
}
