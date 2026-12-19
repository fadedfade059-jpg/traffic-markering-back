package ru.trafficmarkering.dto.transfer;

import jakarta.validation.constraints.NotNull;

import java.time.Instant;

public record PayoutReleaseRequestDTO(@NotNull Instant claimedAt) {}
