package ru.trafficmarkering.repository.impl;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.mockito.stubbing.Answer;
import ru.trafficmarkering.model.campaign.CampaignTopic;
import ru.trafficmarkering.model.wallet.Wallet;
import ru.trafficmarkering.model.wallet.WalletTransaction;
import ru.trafficmarkering.repository.CampaignSegmentStats;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Обёртки над JPA: сбой базы всегда превращается в «Database exception» с исходной причиной,
 * а пустые аргументы (у денег, объявлений и партнёрки) отвечают пустым результатом, не трогая базу.
 */
class RepositoryManagersTest {

    private static final Answer<Object> DATABASE_DOWN = invocation -> {
        throw new IllegalStateException("db down");
    };

    static Stream<Class<?>> managers() {
        return Stream.of(CampaignManager.class, CampaignTopicManager.class, WalletManager.class,
                WalletTransactionManager.class, TransferManager.class, PartnerManager.class,
                ReferralRewardManager.class, CustomerProfileManager.class, PlatformStatsManager.class,
                TaskManager.class, ApplicationManager.class, SocialAccountManager.class, ViewSnapshotManager.class,
                CreatorProfileManager.class, LoginCodeManager.class);
    }

    @ParameterizedTest
    @MethodSource("managers")
    void everyDatabaseFailureIsWrapped(Class<?> type) throws Exception {
        Object manager = withBrokenDatabase(type);
        List<Method> methods = Arrays.stream(type.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers()) && !method.isSynthetic())
                .toList();
        assertThat(methods).isNotEmpty();

        for (Method method : methods) {
            Object[] args = Arrays.stream(method.getParameterTypes()).map(RepositoryManagersTest::sample).toArray();
            assertThatThrownBy(() -> invoke(method, manager, args))
                    .as(method.toString())
                    .isInstanceOf(RuntimeException.class)
                    .hasMessage("Database exception")
                    .hasRootCauseMessage("db down");
        }
    }

    @Test
    void emptyArgumentsDoNotReachDatabase() throws Exception {
        CampaignManager campaigns = withBrokenDatabase(CampaignManager.class);
        assertThat(campaigns.getByPublicId(null)).isEmpty();
        assertThat(campaigns.getByPublicId("  ")).isEmpty();
        assertThat(campaigns.getByIdForUpdate(null)).isEmpty();
        assertThat(campaigns.getByIdForShare(null)).isEmpty();
        assertThat(campaigns.materialFolders(null, Set.of(UUID.randomUUID()), false)).isEmpty();
        assertThat(campaigns.materialFolders(UUID.randomUUID(), Set.of(), true)).isEmpty();
        assertThat(campaigns.materialFolders(UUID.randomUUID(), null, true)).isEmpty();

        CampaignTopicManager topics = withBrokenDatabase(CampaignTopicManager.class);
        assertThat(topics.getAverageRates(null, "X")).isEmpty();
        assertThat(topics.getAverageRates(List.of(), "X")).isEmpty();

        WalletManager wallets = withBrokenDatabase(WalletManager.class);
        assertThat(wallets.getByUserId(null)).isEmpty();
        assertThat(wallets.getByUserIdForUpdate(null)).isEmpty();
        assertThat(wallets.getByIdForUpdate(null)).isEmpty();
        assertThat(wallets.getAllWithUserByRoles(null)).isEmpty();
        assertThat(wallets.getAllWithUserByRoles(Set.of())).isEmpty();

        WalletTransactionManager transactions = withBrokenDatabase(WalletTransactionManager.class);
        assertThat(transactions.getByWalletId(null)).isEmpty();
        assertThat(transactions.getByPublicIdWithDetails(null)).isEmpty();
        assertThat(transactions.getByPublicIdWithDetails(" ")).isEmpty();
        assertThat(transactions.getByPublicIdForUpdate(null)).isEmpty();
        assertThat(transactions.getByPublicIdForUpdate("")).isEmpty();

        TransferManager transfers = withBrokenDatabase(TransferManager.class);
        assertThat(transfers.getByTransactionId(null)).isEmpty();
        assertThat(transfers.getByTransactionIds(null)).isEmpty();
        assertThat(transfers.getByTransactionIds(List.of())).isEmpty();

        PartnerManager partners = withBrokenDatabase(PartnerManager.class);
        assertThat(partners.getByUserId(null)).isEmpty();
        assertThat(partners.getByCode(null)).isEmpty();
        assertThat(partners.getByCode(" ")).isEmpty();

        ReferralRewardManager rewards = withBrokenDatabase(ReferralRewardManager.class);
        assertThat(rewards.existsBySourceTransactionId(null)).isFalse();
        assertThat(rewards.getByPartnerId(null)).isEmpty();

        CustomerProfileManager profiles = withBrokenDatabase(CustomerProfileManager.class);
        assertThat(profiles.getByUserId(null)).isEmpty();
        assertThat(profiles.getAllByUserIds(null)).isEmpty();
        assertThat(profiles.getAllByUserIds(List.of())).isEmpty();
    }

    @Test
    void rowsThatVanishedBeforeLockAreNotFound() {
        WalletRepo walletRepo = mock(WalletRepo.class);
        EntityManager entityManager = mock(EntityManager.class);
        when(entityManager.find(eq(Wallet.class), any())).thenReturn(null);
        assertThat(new WalletManager(walletRepo, entityManager).getByIdForUpdate(7L)).isEmpty();

        WalletTransactionRepo transactionRepo = mock(WalletTransactionRepo.class);
        when(transactionRepo.findIdByPublicId("GONE")).thenReturn(Optional.empty());
        when(transactionRepo.findIdByPublicId("RACE")).thenReturn(Optional.of(5L));
        when(entityManager.find(eq(WalletTransaction.class), any())).thenReturn(null);
        WalletTransactionManager transactions = new WalletTransactionManager(transactionRepo, entityManager);
        assertThat(transactions.getByPublicIdForUpdate(" GONE ")).isEmpty();
        assertThat(transactions.getByPublicIdForUpdate("RACE")).isEmpty();
    }

    @Test
    void emptySegmentAndMissingMediansAreZeroOrAbsent() {
        CampaignRepo repo = mock(CampaignRepo.class);
        CampaignSegmentRow empty = mock(CampaignSegmentRow.class);
        when(empty.getCampaigns()).thenReturn(null);
        when(empty.getMedianRate()).thenReturn(null);
        when(empty.getMedianBudget()).thenReturn(null);
        when(empty.getLowerRate()).thenReturn(null);
        when(empty.getLowerBudget()).thenReturn(null);
        when(repo.segmentStats(anyString(), anyString(), anyLong(), anyLong())).thenReturn(empty);
        when(repo.medianRatePerThousandKopecks()).thenReturn(null);
        when(repo.medianBudgetKopecks()).thenReturn(1_000_000.6);
        CampaignManager campaigns = new CampaignManager(repo, mock(EntityManager.class));

        assertThat(campaigns.getSegmentStats("TOPIC", "ME", 100L, 200L))
                .isEqualTo(new CampaignSegmentStats(0L, null, null, 0L, 0L));
        assertThat(campaigns.getMedianRatePerThousandKopecks()).isEmpty();
        assertThat(campaigns.getMedianBudgetKopecks()).contains(1_000_001L);
    }

    @Test
    void topicsWithoutAverageAreSkippedAndDuplicateTopicIsReportedAsIs() {
        CampaignTopicRepo repo = mock(CampaignTopicRepo.class);
        CampaignTopicRateRow rated = mock(CampaignTopicRateRow.class);
        when(rated.getCode()).thenReturn("A");
        when(rated.getAverageRate()).thenReturn(149.5);
        CampaignTopicRateRow unrated = mock(CampaignTopicRateRow.class);
        when(unrated.getCode()).thenReturn("B");
        when(unrated.getAverageRate()).thenReturn(null);
        when(rated.getCampaigns()).thenReturn(null);
        when(repo.averageRates(List.of("A", "B"), "")).thenReturn(List.of(rated, unrated));
        CampaignTopicManager topics = new CampaignTopicManager(repo);

        assertThat(topics.getAverageRates(List.of("A", "B"), null))
                .containsExactly(Map.entry("A", new ru.trafficmarkering.repository.TopicRateStats(150L, 0L)));

        DataIntegrityViolationException duplicate = new DataIntegrityViolationException("duplicate");
        when(repo.saveAndFlush(any())).thenThrow(duplicate);
        assertThatThrownBy(() -> topics.save(CampaignTopic.builder().build())).isSameAs(duplicate);
    }

    @Test
    void firstActivityAcceptsAnyTimestampTypeTheDriverReturns() {
        EntityManager entityManager = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        PlatformStatsManager stats = new PlatformStatsManager(entityManager);
        Instant at = Instant.parse("2026-01-02T03:04:05Z");

        when(query.getSingleResult()).thenReturn(at);
        assertThat(stats.getFirstActivityAt()).contains(at);
        when(query.getSingleResult()).thenReturn(OffsetDateTime.ofInstant(at, ZoneOffset.ofHours(3)));
        assertThat(stats.getFirstActivityAt()).contains(at);
        when(query.getSingleResult()).thenReturn(Timestamp.from(at));
        assertThat(stats.getFirstActivityAt()).contains(at);
        when(query.getSingleResult()).thenReturn(null);
        assertThat(stats.getFirstActivityAt()).isEmpty();
        when(query.getSingleResult()).thenReturn("yesterday");
        assertThatThrownBy(stats::getFirstActivityAt)
                .hasMessage("Database exception")
                .hasRootCauseMessage("Неожиданный тип времени: yesterday");
    }

    @SuppressWarnings("unchecked")
    private static <T> T withBrokenDatabase(Class<T> type) throws Exception {
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object[] dependencies = Arrays.stream(constructor.getParameterTypes())
                .map(dependency -> mock(dependency, DATABASE_DOWN))
                .toArray();
        return (T) constructor.newInstance(dependencies);
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** Непустое значение нужного типа: такие аргументы проходят проверки и доходят до базы */
    private static Object sample(Class<?> type) {
        if (type == String.class) {
            return "X1";
        }
        if (type == Long.class || type == long.class) {
            return 1L;
        }
        if (type == Integer.class || type == int.class) {
            return 5;
        }
        if (type == boolean.class || type == Boolean.class) {
            return false;
        }
        if (type == UUID.class) {
            return UUID.randomUUID();
        }
        if (type == Instant.class) {
            return Instant.now();
        }
        if (type == ZoneId.class) {
            return ZoneOffset.UTC;
        }
        if (type.isAssignableFrom(Set.class)) {
            return Set.of("X1");
        }
        if (Collection.class.isAssignableFrom(type)) {
            return List.of("X1");
        }
        if (type.isEnum()) {
            return type.getEnumConstants()[0];
        }
        return mock(type);
    }
}
