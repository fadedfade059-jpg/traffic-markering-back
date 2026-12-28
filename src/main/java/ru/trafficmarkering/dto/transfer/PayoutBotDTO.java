package ru.trafficmarkering.dto.transfer;

public record PayoutBotDTO(String botUsername, boolean linked, boolean trialEnabled, boolean awaitingCode) {}
