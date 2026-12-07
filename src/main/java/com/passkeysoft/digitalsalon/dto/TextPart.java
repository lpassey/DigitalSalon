package com.passkeysoft.digitalsalon.dto;

import java.time.Instant;

/**
 * A Part containing plain text content.
 *
 * <p>TextPart is the most common Part type. It carries the raw text of a
 * human or AI contribution. The text is stored as-is from the Contribution
 * record — attribution prefix injection is the responsibility of the
 * AIClient subclass during wire-format serialization.</p>
 *
 * <p>Maps to:</p>
 * <ul>
 *   <li>Anthropic: {@code {"type": "text", "text": "..."}}</li>
 *   <li>Gemini: {@code {"text": "..."}}</li>
 *   <li>OpenAI: string content within a message</li>
 * </ul>
 */
public class TextPart extends Part
{
    enum TextType { text, grounding }
    /**
     * The raw text content of this contribution. Does not include the
     * attribution prefix — that is injected by the AIClient subclass
     * during serialization.
     */
    public final String text;

    private TextType type;

    /**
     * Constructs a TextPart with the given attribution, timestamp,
     * record ID, and raw text content.
     *
     * @param participantId the participant who authored this text
     * @param timestamp     when this contribution was made
     * @param contributionId      the database record ID; 0 for transient Parts
     * @param text          the raw text content
     */
    public TextPart( int participantId, String participantName, Instant timestamp,
                     int contributionId, String text )
    {
        super( participantId, participantName, timestamp, contributionId );
        this.text = text;
        this.type = TextType.text;
    }

    public void setGrounding()
    {
        this.type = TextType.grounding;
    }

    public boolean isGrounding()
    {
        return TextType.grounding.equals( type );
    }

    @Override
    public String describe()
    {
        int previewLength = Math.min( text.length(), 60 );
        String preview = text.substring( 0, previewLength )
                + ( text.length() > 60 ? "..." : "" );
        return "TextPart["
                + participantId + " @ "
                + timestamp + "]: \""
                + preview + "\"";
    }
}
