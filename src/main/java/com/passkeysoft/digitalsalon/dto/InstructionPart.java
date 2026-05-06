package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part representing a behavioral instruction applied to an LLM invocation.
 *
 * <p>InstructionPart carries instructions that shape how the LLM should
 * behave, as distinct from content it should process. Two scopes are
 * distinguished:</p>
 *
 * <ul>
 *   <li>{@link Scope#SYSTEM} — the Salon-wide system prompt describing the
 *       LLM's role and behavioral constraints. Attributed to the synthetic
 *       participant {@code "system"}. Emitted before the response text in
 *       AI-generated Exchanges so that subsequent LLMs have full context
 *       about the instructions that were in effect when the response was
 *       produced.</li>
 *   <li>{@link Scope#CUSTOM} — a participant-supplied augmentation to the
 *       default system instruction. Attributed to the human participant who
 *       supplied it. Allows individual participants to refine the LLM's
 *       behavior for a specific invocation without replacing the Salon-wide
 *       defaults.</li>
 * </ul>
 *
 * <p>InstructionParts are emitted by
 * {@link com.passkeysoft.digitalsalon.core.ContributionManager#buildRequest}
 * when compiling AI-generated contributions that carried a system or custom
 * instruction at the time of their production. They are never emitted for
 * human contributions, tool calls, tool results, or scars.</p>
 *
 * <p>AIClient subclasses handle InstructionParts as attributed text — the
 * instruction content is prepended with the attribution prefix (as with any
 * TextPart) so the receiving LLM understands who issued the instruction and
 * when.</p>
 *
 * <p>InstructionPart extends {@link TextPart} because its content is plain
 * text and it participates in token counting and logging in the same way.
 * The {@link #scope} field distinguishes it from ordinary text content.</p>
 *
 * <p>InstructionParts are always transient in the context of recordId — they
 * are derived from fields on an AI-generated ContributionRecord rather than
 * being their own top-level contribution. They carry the recordId of the
 * AI-generated contribution they are associated with.</p>
 */
public class InstructionPart extends TextPart
{
    /**
     * The scope of this instruction — whether it is a Salon-wide system
     * prompt or a participant-supplied custom augmentation.
     */
    public enum Scope
    {
        /**
         * Salon-wide system prompt. Attributed to the synthetic participant
         * {@code "system"}. Describes the LLM's role and behavioral
         * constraints for the entire Salon.
         */
        SYSTEM,

        /**
         * Participant-supplied behavioral augmentation. Attributed to the
         * human participant who supplied it. Refines or extends the default
         * system instruction for a specific invocation.
         */
        CUSTOM
    }

    /**
     * The scope of this instruction. Never null.
     */
    public final Scope scope;

    /**
     * Constructs an InstructionPart.
     *
     * @param participantId the participant who issued this instruction;
     *                      {@code "system"} for SYSTEM scope,
     *                      the human participant ID for CUSTOM scope
     * @param timestamp     the instant this instruction was in effect
     * @param contributionId      the database record ID of the AI contribution
     *                      this instruction is associated with
     * @param instruction   the instruction text; must not be null
     * @param scope         the scope of this instruction; must not be null
     */
    public InstructionPart( String  participantId,
                            Instant timestamp,
                            int     contributionId,
                            String  instruction,
                            Scope   scope )
    {
        super( participantId, timestamp, contributionId, instruction );
        this.scope = scope;
    }


    /**
     * Returns a log-friendly description of this InstructionPart including
     * its scope.
     *
     * @return description string
     */
    @Override
    public String describe()
    {
        String preview = text != null && text.length() > 60
                ? text.substring( 0, 60 ) + "..."
                : text;
        return String.format(
                "InstructionPart[%s @ %s]: %s",
                scope,
                formatAttributionPrefix(),
                preview );
    }
}
