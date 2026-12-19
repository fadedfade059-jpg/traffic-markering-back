package ru.trafficmarkering.dto.transfer;

import jakarta.validation.constraints.NotNull;
import ru.trafficmarkering.model.wallet.PayoutNetwork;

public record PayoutTrialRequestDTO(@NotNull PayoutNetwork network) {}
