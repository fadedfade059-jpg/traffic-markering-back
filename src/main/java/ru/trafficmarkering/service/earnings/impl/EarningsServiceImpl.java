package ru.trafficmarkering.service.earnings.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import ru.trafficmarkering.config.CommissionProperties;
import ru.trafficmarkering.config.FraudProperties;
import ru.trafficmarkering.dto.earnings.CreatorWalletDTO;
import ru.trafficmarkering.dto.earnings.EarningRestoreRequest;
import ru.trafficmarkering.dto.earnings.EarningReviewDTO;
import ru.trafficmarkering.dto.earnings.PayoutCreateRequestDTO;
import ru.trafficmarkering.dto.wallet.OperationDetailDTO;
import ru.trafficmarkering.dto.wallet.OperationRowDTO;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.User;
import ru.trafficmarkering.model.application.Application;
import ru.trafficmarkering.model.application.ApplicationViewSnapshot;
import ru.trafficmarkering.model.campaign.Campaign;
import ru.trafficmarkering.model.fraud.FraudStatus;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.model.wallet.PayoutNetwork;
import ru.trafficmarkering.model.wallet.Transfer;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.model.wallet.WalletTransactionStatus;
import ru.trafficmarkering.model.wallet.WalletTransactionType;
import ru.trafficmarkering.repository.GetterApplication;
import ru.trafficmarkering.repository.GetterCampaign;
import ru.trafficmarkering.repository.GetterTransfer;
import ru.trafficmarkering.repository.GetterViewSnapshot;
import ru.trafficmarkering.repository.GetterWalletTransaction;
import ru.trafficmarkering.repository.SaverApplication;
import ru.trafficmarkering.repository.SaverTransfer;
import ru.trafficmarkering.service.auth.CurrentUserService;
import ru.trafficmarkering.service.campaign.CampaignAccrualService;
import ru.trafficmarkering.service.earnings.EarningsService;
import ru.trafficmarkering.service.fraud.CreatorTrustService;
import ru.trafficmarkering.service.partner.ReferralRewardService;
import ru.trafficmarkering.service.rate.UsdtRateService;
import ru.trafficmarkering.service.wallet.OperationReader;
import ru.trafficmarkering.service.wallet.WalletLedger;
import ru.trafficmarkering.util.MoneyUtil;
import ru.trafficmarkering.util.PayoutCalculator;
import ru.trafficmarkering.util.SnapshotPayout;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Log4j2
class EarningsServiceImpl implements EarningsService {

    private final WalletLedger ledger;
    private final OperationReader operationReader;
    private final GetterWalletTransaction getterWalletTransaction;
    private final GetterTransfer getterTransfer;
    private final SaverTransfer saverTransfer;
    private final GetterApplication getterApplication;
    private final SaverApplication saverApplication;
    private final CurrentUserService currentUserService;
    private final GetterViewSnapshot getterViewSnapshot;
    private final CreatorTrustService creatorTrustService;
    private final FraudProperties fraudProperties;
    private final UsdtRateService usdtRateService;
    private final CommissionProperties commissionProperties;
    private final CampaignAccrualService campaignAccrualService;
    private final PayoutFunding funding;
    private final GetterCampaign getterCampaign;
    private final ReferralRewardService referralRewardService;

    /** Окно удержания в днях: в кошелёк уезжают только просмотры, снятые не позже чем N дней назад */
    @Value("${earnings.hold-days:7}")
    private int holdDays;

    /** Минимальная сумма заявки на вывод из кошелька креатора, в долларах */
    @Value("${earnings.min-payout-usd:10}")
    private long minPayoutUsd;

    @Override
    @Transactional
    public CreatorWalletDTO myWallet() {
        User creator = currentUserService.require(Role.CREATOR);
        Wallet wallet = ledger.walletOf(creator);
        long reserved = 0L;
        long paidOut = 0L;
        long earned = 0L;
        for (WalletTransaction transaction : getterWalletTransaction.getByWalletId(wallet.getId())) {
            if (transaction.getType() == WalletTransactionType.EARNING) {
                earned += transaction.amount();
            } else if (transaction.getType() == WalletTransactionType.PAYOUT) {
                if (transaction.getStatus().isOpen()) {
                    reserved += -transaction.amount();
                } else if (transaction.getStatus() == WalletTransactionStatus.CONFIRMED) {
                    paidOut += -transaction.amount();
                }
            }
        }
        TrustLevel trust = creatorTrustService.levelOf(creator.getId());
        long pending = trust.blocksCredit() ? 0L : getterApplication.getByCreatorId(creator.getId()).stream()
                .filter(application -> application.isAccruable() && !application.fraudStatus().blocksCredit())
                .mapToLong(Application::uncreditedKopecks)
                .filter(delta -> delta > 0)
                .sum();
        List<CreatorWalletDTO.NetworkFee> networks = Arrays.stream(PayoutNetwork.values())
                .map(network -> new CreatorWalletDTO.NetworkFee(network, network.networkFeeKopecks())).toList();
        long commission = commissionProperties.commissionOf(wallet.balance());
        boolean payoutAvailable = !trust.blocksCredit() && wallet.balance() >= minPayoutKopecks()
                && networks.stream().anyMatch(network ->
                        Transfer.payoutNetKopecks(wallet.balance(), commission, network.networkFeeKopecks()) > 0);
        return new CreatorWalletDTO(creator.getId(), wallet.balance(), reserved, paidOut, earned, pending,
                payoutAvailable, minPayoutKopecks(), commissionProperties.getPercent(), networks,
                wallet.getUpdatedAt() != null ? wallet.getUpdatedAt().toString() : null);
    }

    @Override
    @Transactional
    public List<OperationRowDTO> myOperations() {
        User creator = currentUserService.require(Role.CREATOR);
        Wallet wallet = ledger.walletOf(creator);
        return operationReader.rows(getterWalletTransaction.getByWalletId(wallet.getId()));
    }

    @Override
    @Transactional(readOnly = true)
    public OperationDetailDTO myOperation(String publicId) {
        User creator = currentUserService.require(Role.CREATOR);
        WalletTransaction transaction = getterWalletTransaction.getByPublicIdWithDetails(publicId)
                .filter(found -> found.isVisibleTo(creator))
                .orElseThrow(() -> notFound(publicId));
        return detail(transaction);
    }

    @Override
    @Transactional
    public OperationDetailDTO requestPayout(PayoutCreateRequestDTO request) {
        User creator = currentUserService.require(Role.CREATOR);
        if (creatorTrustService.levelOf(creator.getId()).blocksCredit()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Вывод недоступен: аккаунт заблокирован антифродом");
        }
        long amount = request.getAmountKopecks();
        if (amount < minPayoutKopecks()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Минимальная сумма вывода — " + MoneyUtil.formatRubles(minPayoutKopecks()));
        }
        PayoutNetwork network = request.getNetwork();
        String address = request.getWalletAddress().trim();
        if (!network.validAddress(address)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Проверьте адрес кошелька USDT в сети " + network.label());
        }
        long commission = commissionProperties.commissionOf(amount);
        long net = Transfer.payoutNetKopecks(amount, commission, network.networkFeeKopecks());
        if (net <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Сумма после комиссий должна быть больше нуля. Увеличьте сумму вывода");
        }
        if (net != request.getExpectedTransferKopecks()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Сумма к получению изменилась. Обновите страницу и проверьте комиссии");
        }
        BigDecimal usdtRate = usdtRateService.current().askPrice();
        Wallet wallet = ledger.lockWallet(creator);
        WalletTransaction transaction = ledger.post(wallet, WalletTransactionType.PAYOUT, -amount,
                WalletTransactionStatus.PENDING, null, creator, "USDT " + network.label() + " → " + address);
        Transfer transfer = saverTransfer.save(Transfer.builder()
                .transaction(transaction)
                .payoutApprovedAt(funding.reserve(transaction))
                .network(network)
                .networkFeeKopecks(network.networkFeeKopecks())
                .tronAddress(address)
                .usdtRate(usdtRate)
                .commissionKopecks(commission)
                .build());
        return operationReader.detail(transaction, transfer);
    }

    @Override
    @Transactional
    public OperationDetailDTO confirmPayout(String publicId) {
        User creator = currentUserService.require(Role.CREATOR);
        WalletTransaction transaction = requireOwnPayout(publicId, creator);
        if (transaction.getStatus() != WalletTransactionStatus.SENT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Подтвердить можно только выплату, которую финансист уже отправил");
        }
        Transfer transfer = requireTransfer(transaction);
        transfer.confirm();
        saverTransfer.save(transfer);
        transaction.setStatus(WalletTransactionStatus.CONFIRMED);
        referralRewardService.reward(transaction, transfer);
        return detail(transaction);
    }

    @Override
    @Transactional
    public OperationDetailDTO cancelPayout(String publicId) {
        User creator = currentUserService.require(Role.CREATOR);
        WalletTransaction transaction = requireOwnPayout(publicId, creator);
        if (transaction.getStatus() != WalletTransactionStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Отменить можно только заявку, которую финансист ещё не отправил");
        }
        Transfer transfer = requireTransfer(transaction);
        if (transfer.getClaimedBy() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Финансист уже взял выплату в работу");
        }
        ledger.restore(transaction, WalletTransactionStatus.CANCELLED);
        transfer.cancel();
        saverTransfer.save(transfer);
        return detail(transaction);
    }

    @Override
    @Transactional
    public int creditAccrued() {
        // У старых кампаний потраченные деньги могли снова попасть в начисления другого ролика.
        campaignAccrualService.reconcilePriorCredits();
        Map<Long, List<Application>> byCreator = getterApplication.getCreditable().stream()
                .collect(Collectors.groupingBy(application -> application.getCreator().getId(),
                        LinkedHashMap::new, Collectors.toList()));
        Instant matureBefore = Instant.now().minus(Duration.ofDays(Math.max(0, holdDays)));
        int credited = 0;
        int held = 0;
        int frozen = 0;
        for (List<Application> applications : byCreator.values()) {
            User creator = applications.get(0).getCreator();
            TrustLevel trust = creatorTrustService.levelOf(creator.getId());
            if (trust.blocksCredit()) {
                frozen += applications.size();
                continue;
            }
            Wallet wallet = null;
            for (Application candidate : applications) {
                Application application = getterApplication.getByIdForUpdate(candidate.getId()).orElse(null);
                long delta = application != null ? application.uncreditedKopecks() : 0L;
                if (delta <= 0) {
                    continue;
                }
                // Антифрод: подозрительный ролик ждёт решения, ограниченный креатор — ручной проверки каждого
                if (application.fraudStatus().blocksCredit()
                        || (trust.requiresManualVerification() && application.fraudStatus() != FraudStatus.VERIFIED)) {
                    frozen++;
                    continue;
                }
                Campaign campaign = application.getCampaign();
                long amount = Math.min(delta, maturedUncredited(application, campaign, trust, matureBefore));
                if (amount <= 0) {
                    held++;
                    continue;
                }
                if (wallet == null) {
                    wallet = ledger.lockWallet(creator);
                }
                postEarning(wallet, application, amount, null);
                credited++;
            }
            creatorTrustService.refresh(creator.getId());
        }
        log.info("Начисления в кошельки креаторов: откликов {}, креаторов {}, ждут окна удержания {}, "
                + "заморожено антифродом {}", credited, byCreator.size(), held, frozen);
        return credited;
    }

    private void postEarning(Wallet wallet, Application application, long amount, User actor) {
        Campaign campaign = application.getCampaign();
        WalletTransaction credit = ledger.post(wallet, WalletTransactionType.EARNING, amount,
                WalletTransactionStatus.DONE, campaign, actor, campaign.getTitle());
        funding.recordCredit(credit, application);
        long already = application.getCreditedKopecks() != null ? application.getCreditedKopecks() : 0L;
        application.setCreditedKopecks(Math.addExact(already, amount));
        saverApplication.save(application);
    }

    /**
     * Проверяем очередь тем же расчётом, что при одобрении. Для исправления одной работы
     * используем только свободный остаток, без перераспределения начислений других авторов.
     */
    @Override
    @Transactional
    public EarningReviewDTO reviewEarning(UUID id, UUID campaignId, EarningReviewDTO confirmation) {
        return review(id, campaignId, confirmation, null);
    }

    @Override
    @Transactional
    public EarningReviewDTO restoreEarning(UUID id, UUID campaignId, EarningRestoreRequest request) {
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Нужны данные сверки");
        return review(id, campaignId, request.confirmation(), request);
    }

    private EarningReviewDTO review(UUID id, UUID campaignId, EarningReviewDTO confirmation,
                                    EarningRestoreRequest restore) {
        User admin = currentUserService.require(restore == null ? Role.ADMIN : Role.SUPER_ADMIN);
        Campaign campaign = getterCampaign.getByIdForUpdate(campaignId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Оффер не найден"));
        Application work = getterApplication.getByIdForUpdate(id)
                .filter(a -> campaignId.equals(a.getCampaign().getId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Ролик не найден"));
        if (work.isBrandSubmission()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Выдача рассчитана по зафиксированному замеру. Пересчёт по новым просмотрам недоступен.");
        }
        User creator = work.getCreator();
        if (admin.getId().equals(creator.getId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Перерасчёт собственного ролика должен выполнить другой администратор");
        }
        TrustLevel trust = creatorTrustService.levelOf(creator.getId());
        if (!work.isAccruable() || work.fraudStatus().blocksCredit() || trust.blocksCredit()
                || trust.requiresManualVerification() || work.getPayoutReductionPercent() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Для перерасчёта нужен одобренный ролик без снижения и ограничений антифрода");
        }

        // Изменяем только копию, чтобы даже автоматический flush при предпросмотре не менял БД.
        Application candidate = work.toBuilder().build();
        long previousViews = work.submittedBySnapshot() ? work.billingViewsValue() : work.totalViews();
        long views = restore == null && work.getRestoredTotalKopecks() == null
                ? correctedViews(work, previousViews) : previousViews;
        if (work.submittedBySnapshot()) {
            candidate.setBillingViews(views);
        }
        long previous = work.accrued();
        long credited = work.getCreditedKopecks() == null ? 0L : work.getCreditedKopecks();
        long available = Math.addExact(previous, campaign.remainingKopecks());
        boolean legacy = "LEGACY".equals(work.getTermsSource());
        boolean snapshot = work.submittedBySnapshot();
        long rate = snapshot ? work.reservedRate() : work.rateFor(campaign);
        // Лимит сверки — только исходные просмотры, без неподтверждённых надбавок и чужих резервов.
        long ceiling = legacy && (!snapshot || work.reservedRate() == work.creditableRate())
                ? PayoutCalculator.accrual(previousViews, rate, available) : 0L;
        boolean canRestore = admin.getRole() == Role.SUPER_ADMIN && ceiling > previous && previous >= credited;
        String evidence = null;
        long total;
        long expected = !work.qualifies(campaign, views) ? 0L : SnapshotPayout.reward(
                work.cappedViews(campaign, views), rate, snapshot ? work.maximumReward(campaign) : null);
        if (restore != null) {
            if (!canRestore) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Восстановление недоступно. Проверьте прежнюю сверку, надбавки и остаток бюджета");
            }
            evidence = restore.evidence() == null ? "" : restore.evidence().strip();
            if (evidence.length() < 10 || evidence.length() > 500 || restore.verifiedTotalKopecks() == null
                    || restore.verifiedTotalKopecks() <= previous || restore.verifiedTotalKopecks() > ceiling) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Проверьте итоговую сумму по старым условиям и укажите основание от 10 до 500 символов");
            }
            total = restore.verifiedTotalKopecks();
            candidate.setRestoredTotalKopecks(total);
        } else {
            total = campaignAccrualService.previewApproval(candidate);
        }
        if (total > available || (restore == null && work.getRestoredTotalKopecks() == null
                && total > previous && expected > available)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Свободного бюджета для доплаты недостаточно. Пополните оффер и повторите расчёт");
        }
        if (previous < credited || total < previous) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Нужна сверка начислений по всему офферу. Баланс не изменён");
        }
        candidate.setAccruedKopecks(total);
        Instant cutoff = Instant.now().minus(Duration.ofDays(Math.max(0, holdDays)));
        long now = Math.max(0L, Math.min(total - credited, maturedUncredited(candidate, campaign, trust, cutoff)));
        EarningReviewDTO quote = new EarningReviewDTO(id, campaignId, work.getVersion(), previousViews, views,
                previous, total, credited, now, work.getTermsSource(), work.minimumViews(campaign),
                work.maximumViews(campaign), campaign.getMinPaidViews(), campaign.getMaxPaidViews(),
                snapshot ? work.maximumReward(campaign) : null, rate,
                reason(candidate, campaign, views, expected, total, credited, now),
                work.getSubmittedAt() == null ? null : work.getSubmittedAt().toString(),
                canRestore, canRestore ? ceiling : 0L, evidence, campaign.getVersion());
        if (confirmation == null) {
            return quote;
        }
        if (!quote.equals(confirmation) || (previous == total && now == 0)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Расчёт изменился или уже применён. Обновите данные ролика");
        }
        if (restore != null) {
            work.setRestoredTotalKopecks(total);
            work.setTermsSource("REVIEWED");
            work.setRestoredAt(Instant.now());
            work.setRestoredBy(admin.getId());
            work.setRestorationEvidence(evidence);
        }
        if (total > previous) {
            if (work.submittedBySnapshot()) {
                work.setBillingViews(views);
            }
            work.setAccruedKopecks(total);
            long spent = campaign.getSpentKopecks() != null ? campaign.getSpentKopecks() : 0L;
            campaign.setSpentKopecks(Math.addExact(spent, total - previous));
        }
        if (now > 0) {
            postEarning(ledger.lockWallet(creator), work, now, admin);
            creatorTrustService.refresh(creator.getId());
        }
        log.info("Перерасчёт ролика {} администратором {}: {} -> {}, в кошелёк {}",
                work.getPublicId(), admin.getId(), previous, total, now);
        return quote;
    }

    private String reason(Application work, Campaign campaign, long views, long expected, long total,
                          long credited, long now) {
        if (work.getRestoredTotalKopecks() != null) {
            return "Итог по ручной сверке. Повторно уже зачисленная сумма не выплачивается.";
        }
        if (!work.qualifies(campaign, views)) {
            return "Просмотров " + views + ", для оплаты нужно от " + work.minimumViews(campaign) + ". "
                    + ("LEGACY".equals(work.getTermsSource()) ? "Проверьте прежние условия и сумму при одобрении."
                    : "Применяется порог на момент подачи.");
        }
        if (total < expected) return "Часть суммы недоступна с учётом бюджета и резервов других работ.";
        if (total == 0) return "По ставке и оплачиваемым просмотрам сумма меньше одного цента.";
        if (total == credited) return "Вся сумма уже зачислена в кошелёк.";
        if (work.submittedBySnapshot() && work.reservedRate() > work.creditableRate()) {
            return "Часть надбавок ожидает подтверждения размещения.";
        }
        if (now == 0) return "Начисление зарезервировано. Для зачисления нужен замер, прошедший срок удержания.";
        if (views > work.cappedViews(campaign, views)) return "Применён верхний предел оплачиваемых просмотров.";
        if (work.submittedBySnapshot() && work.maximumReward(campaign) != null
                && total == work.maximumReward(campaign)) return "Достигнут лимит суммы за ролик.";
        return "Сумма рассчитана по оплачиваемым просмотрам и ставке за 1 000.";
    }

    private long correctedViews(Application work, long previous) {
        if (!work.submittedBySnapshot()
                || previous != SnapshotPayout.billableViews(fraudProperties.getNewCreatorMaxPayableViews(), null)) {
            return previous;
        }
        // Только исходный снимок. В старых работах с разбивкой по странам на базу могла влиять география.
        ApplicationViewSnapshot source = work.getBillingSnapshot();
        if (source == null || !work.getId().equals(source.getApplication().getId())
                || source.getCapturedAt().isAfter(work.getSubmittedAt())) {
            return previous;
        }
        if (source.geographyKnown() && source.totalViews() >= previous + SnapshotPayout.VIEWS_STEP) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "У исходного замера есть разбивка по странам. Сначала сверьте старые условия региона");
        }
        return Math.max(previous, SnapshotPayout.billableViews(source.totalViews(), null));
    }

    /**
     * Сколько из начисленного уже «созрело»: начисление пересчитывается от замера, снятого
     * не позже границы окна удержания, и режется текущим замером — если площадка с тех пор
     * списала просмотры, платим по меньшему. Без замера старше окна не созрело ничего.
     */
    private long maturedUncredited(Application application, Campaign campaign, TrustLevel trust, Instant matureBefore) {
        if (application.isBrandSubmission()) {
            // Срок подачи отсчитывается от публикации, а холд — от одобрения.
            // Включаем разовый бонус в ту же проводку, новых замеров не запрашиваем.
            if (!application.isAccruable() || !application.submittedBySnapshot()) return 0L;
            Instant approvedAt = application.getModeratedAt();
            return approvedAt != null && (holdDays <= 0 || !approvedAt.isAfter(matureBefore))
                    ? Math.max(0L, application.uncreditedKopecks()) : 0L;
        }
        if (application.submittedBySnapshot()) {
            return maturedSnapshotUncredited(application, campaign, trust, matureBefore);
        }
        long credited = application.getCreditedKopecks() != null ? application.getCreditedKopecks() : 0L;
        if (holdDays <= 0) {
            return application.accrued() - credited;
        }
        List<ApplicationViewSnapshot> snapshots = getterViewSnapshot.getByApplicationId(application.getId());
        ApplicationViewSnapshot latest = snapshots.isEmpty() ? null : snapshots.get(0);
        ApplicationViewSnapshot matured = snapshots.stream()
                .filter(snapshot -> snapshot.getCapturedAt() != null && !snapshot.getCapturedAt().isAfter(matureBefore))
                .findFirst()
                .orElse(null);
        if (latest == null || matured == null) {
            return 0L;
        }
        long views = Math.min(matured.totalViews(), latest.totalViews());
        if (trust.capsPayableViews()) {
            views = Math.min(views, fraudProperties.getNewCreatorMaxPayableViews());
        }
        if (application.getRestoredTotalKopecks() != null) {
            long rate = application.submittedBySnapshot() ? application.creditableRate() : application.rateFor(campaign);
            return PayoutCalculator.accrual(views, rate, application.getRestoredTotalKopecks()) - credited;
        }
        long baseline = application.legacyReserve(views, true);
        if (!application.qualifies(campaign, views)) {
            return baseline - credited;
        }
        long gross = PayoutCalculator.accrual(application.cappedViews(campaign, views), application.rateFor(campaign), Long.MAX_VALUE);
        return Math.max(baseline, maturedAfterReduction(application, gross)) - credited;
    }

    /**
     * Работа «ссылка и промокод»: в кошелёк уходит база и только засчитанные надбавки — условные ждут конца
     * срока размещения. Снимок при подаче созревает за то же окно удержания, что и обычные замеры, а если
     * площадка с тех пор списала просмотры, платим по меньшему — как у обычных откликов.
     */
    private long maturedSnapshotUncredited(Application application, Campaign campaign, TrustLevel trust,
                                           Instant matureBefore) {
        long credited = application.getCreditedKopecks() != null ? application.getCreditedKopecks() : 0L;
        long views = application.billingViewsValue();
        if (holdDays > 0) {
            ApplicationViewSnapshot billing = application.getBillingSnapshot();
            if (billing == null || billing.getCapturedAt() == null || billing.getCapturedAt().isAfter(matureBefore)) {
                return 0L;
            }
            List<ApplicationViewSnapshot> snapshots = getterViewSnapshot.getByApplicationId(application.getId());
            if (!snapshots.isEmpty()) {
                Long cap = trust.capsPayableViews() ? fraudProperties.getNewCreatorMaxPayableViews() : null;
                long latest = SnapshotPayout.billableViews(snapshots.get(0).totalViews(), cap);
                views = Math.min(views, latest);
            }
        }
        if (application.getRestoredTotalKopecks() != null) {
            long rate = application.submittedBySnapshot() ? application.creditableRate() : application.rateFor(campaign);
            return PayoutCalculator.accrual(views, rate, application.getRestoredTotalKopecks()) - credited;
        }
        long baseline = application.legacyReserve(views, true);
        if (!application.qualifies(campaign, views)) {
            return baseline - credited;
        }
        long gross = SnapshotPayout.reward(application.cappedViews(campaign, views), application.creditableRate(),
                application.maximumReward(campaign));
        return Math.max(baseline, maturedAfterReduction(application, gross)) - credited;
    }

    private long maturedAfterReduction(Application application, long matured) {
        // Лимит бюджета в accrued уже снижен. Процент применяем только к заново рассчитанной созревшей части.
        return Math.min(application.accrued(),
                PayoutCalculator.afterReduction(matured, application.getPayoutReductionPercent()));
    }

    private long minPayoutKopecks() {
        return minPayoutUsd * 100;
    }

    private WalletTransaction requireOwnPayout(String publicId, User creator) {
        WalletTransaction transaction = getterWalletTransaction.getByPublicIdForUpdate(publicId)
                .filter(found -> found.belongsTo(creator))
                .orElseThrow(() -> notFound(publicId));
        if (transaction.getType() != WalletTransactionType.PAYOUT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Это не заявка на вывод");
        }
        return transaction;
    }

    private ResponseStatusException notFound(String publicId) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Операция не найдена: " + publicId);
    }

    private Transfer requireTransfer(WalletTransaction transaction) {
        return getterTransfer.getByTransactionId(transaction.getId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Перевод не найден для операции " + transaction.getPublicId()));
    }

    private OperationDetailDTO detail(WalletTransaction transaction) {
        return operationReader.detail(transaction);
    }
}
