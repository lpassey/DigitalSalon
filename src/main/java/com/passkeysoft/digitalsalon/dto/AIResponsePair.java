package com.passkeysoft.digitalsalon.dto;

public class AIResponsePair
{
    public final AIResponse assistantTurn;

    public ToolResultPart userTurn;

    public AIResponsePair( AIResponse assistantTurn, ToolResultPart userTurn )
    {
        this.assistantTurn = assistantTurn;
        this.userTurn = userTurn;
    }
}
