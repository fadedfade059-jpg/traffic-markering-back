package ru.trafficmarkering.service.earnings;

import ru.trafficmarkering.dto.earnings.CreatorWalletDTO;
import ru.trafficmarkering.dto.earnings.EarningRestoreRequest;
import ru.trafficmarkering.dto.earnings.EarningReviewDTO;
import ru.trafficmarkering.dto.earnings.PayoutCreateRequestDTO;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.dto.wallet.OperationRowDTO;

import java.util.List;
import java.util.UUID;

public interface EarningsService {

    CreatorWalletDTO myWallet();

    List<OperationRowDTO> myOperations();

    OperationDetailDTO myOperation(String publicId);

    OperationDetailDTO requestPayout(PayoutCreateRequestDTO request);

    OperationDetailDTO confirmPayout(String publicId);

    OperationDetailDTO cancelPayout(String publicId);

    int creditAccrued();

    EarningReviewDTO restoreEarning(UUID id, UUID campaignId, EarningRestoreRequest request);

    EarningReviewDTO reviewEarning(UUID id, UUID campaignId, EarningReviewDTO confirmation);
}
