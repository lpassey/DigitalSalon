package com.passkeysoft.digitalsalon.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.Collections;
import java.util.List;

/**
 * A logical grouping of {@link Part}s compiled from one or more
 * {@link com.passkeysoft.digitalsalon.persistence.ContributionRecord}s
 * for inclusion in an {@link AIRequest}.
 *
 * <p>An Exchange represents one participant's contribution to the conversation
 * at a point in time. It contains one or more Parts — a contribution may
 * include text, a file reference, inline data, or a tool call/response,
 * each becoming a separate Part within the Exchange.</p>
 *
 * <p>Exchanges are ordered chronologically within an AIRequest. The position
 * of an Exchange in {@link AIRequest#exchanges} is its sequence — no
 * explicit sequence number field is needed.</p>
 *
 * <p>Exchanges carry no provider role. Role assignment (user/assistant/model)
 * is performed by AIClient subclasses during wire-format serialization.
 * An Exchange may contain Parts from a single participant only — the
 * one-Exchange-per-participant-contribution rule ensures clean attribution
 * and simplifies role projection.</p>
 *
 * <p>Exchanges are ephemeral. They are never persisted. They are always
 * derived from ContributionRecord instances and exist only for the duration
 * of a single LLM invocation.</p>
 */
public class Exchange
{
    /**
     * The ordered list of Parts that make up this Exchange. May contain
     * a single Part (the common case for TEXT contributions) or multiple
     * Parts for contributions that include mixed content (text + file
     * reference, tool call + inline data, etc.).
     *
     * <p>Unmodifiable after construction.</p>
     */
    public final List<Part> parts;

    /**
     * Constructs an Exchange containing the given Parts.
     *
     * @param parts the ordered list of Parts for this Exchange; must not
     *              be null or empty
     * @throws IllegalArgumentException if parts is null or empty
     */
    public Exchange( List<Part> parts )
    {
        if ( parts == null || parts.isEmpty() )
        {
            throw new IllegalArgumentException(
                    "An Exchange must contain at least one Part." );
        }
        this.parts = Collections.unmodifiableList( parts );
    }

    /**
     * Convenience constructor for the common case of a single-Part Exchange.
     *
     * @param part the single Part for this Exchange; must not be null
     * @throws IllegalArgumentException if part is null
     */
    public Exchange( Part part )
    {
        if ( part == null )
        {
            throw new IllegalArgumentException(
                    "An Exchange must contain at least one Part." );
        }
        this.parts = Collections.singletonList( part );
    }

    /**
     * Returns a human-readable summary of this Exchange for logging.
     *
     * @return a summary string listing participant and Part count
     */
    public String describe()
    {
        Part part0 = parts.get( 0 );
        return "Exchange[participant="
                + part0.participantId
                + ", parts=" + parts.size()
                + ", timestamp=" + part0.timestamp
                + "]: "
                + part0.describe();
    }
}
