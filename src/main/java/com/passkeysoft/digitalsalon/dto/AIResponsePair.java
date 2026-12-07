package com.passkeysoft.digitalsalon.dto;

public class AIResponsePair
{
    public final AIResponse assistantTurn;

    public ToolResultPart userTurn = null;

    public AIResponsePair( AIResponse assistantTurn, ToolResultPart userTurn )
    {
        this.assistantTurn = assistantTurn;
        if (null != userTurn)
            this.userTurn = userTurn;
    }
}
