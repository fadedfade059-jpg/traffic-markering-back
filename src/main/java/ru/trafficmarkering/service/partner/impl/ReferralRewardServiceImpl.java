package ru.trafficmarkering.service.partner.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.PartnerProgress;
import ru.trafficmarkering.service.partner.PartnerLevels;
import ru.trafficmarkering.service.partner.ReferralFunding;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.partner.Partner;
import ru.trafficmarkering.model.partner.ReferralReward;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.GetterReferralReward;
import ru.trafficmarkering.repository.SaverReferralReward;
import ru.trafficmarkering.service.partner.ReferralRewardService;
import ru.trafficmarkering.service.wallet.WalletLedger;

@Service
@RequiredArgsConstructor
@Log4j2
class ReferralRewardServiceImpl implements ReferralRewardService {

    private final WalletLedger ledger;
    private final GetterReferralReward getterReferralReward;
    private final SaverReferralReward saverReferralReward;
    private final PartnerProgress progress;
    private final ReferralFunding funding;

    @Override
    @Transactional
    public void reward(WalletTransaction source, Transfer transfer) {
        User referral = source.getWallet().getUser();
        Partner partner = referral.getReferredBy();
        if (partner == null || referral.getVerifiedAt() == null || source.getId() == null
                || transfer.isTrial() || source.getStatus() != WalletTransactionStatus.CONFIRMED
                || !source.getId().equals(transfer.getTransaction().getId())
                || partner.getUser().getId().equals(referral.getId())) return;
        Role role = referral.invitationRole();
        boolean creator = role == Role.CREATOR && source.getType() == WalletTransactionType.PAYOUT;
        boolean customer = role == Role.CUSTOMER && (source.getType() == WalletTransactionType.TOP_UP
                || source.getType() == WalletTransactionType.WITHDRAWAL);
        if (!creator && !customer) return;

        // Сериализуем разные кошельки одного партнёра до чтения прогресса. В одной
        // транзакции фиксируются подтверждение, ставка, связь с источником и проводка.
        progress.lockPartner(partner.getId());
        if (getterReferralReward.existsBySourceTransactionId(source.getId())) return;
        long commission = funding.eligibleCommission(source, transfer);
        if (commission <= 0) return;
        int active = progress.activeBefore(partner.getId(), role, source.getId());
        int rate = PartnerLevels.rate(role, active, partner.isLegacyCustomerRate());
        long reward = PartnerLevels.reward(commission, rate);
        if (reward <= 0) return;
        Wallet wallet = ledger.lockWallet(partner.getUser());
        WalletTransaction rewardTransaction = ledger.post(wallet, WalletTransactionType.REFERRAL_REWARD, reward,
                WalletTransactionStatus.DONE, null, null, "Партнёрская доля · " + referral.getName());
        saverReferralReward.save(ReferralReward.builder()
                .partner(partner)
                .referral(referral)
                .sourceTransaction(source)
                .rewardTransaction(rewardTransaction)
                .commissionKopecks(commission)
                .rateBps(rate)
                .rewardKopecks(reward)
                .build());
        log.info("Партнёру {} начислено {} коп. с комиссии {} коп. по операции {}",
                partner.getCode(), reward, commission, source.getPublicId());
    }
}
