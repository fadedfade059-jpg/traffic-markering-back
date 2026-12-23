package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.model.fraud.TrustLevel;
import ru.trafficmarkering.repository.GetterCreatorProfile;
import ru.trafficmarkering.repository.SaverCreatorProfile;
import ru.trafficmarkering.repository.UserRepository;
import ru.trafficmarkering.service.earnings.EarningsService;
import ru.trafficmarkering.service.fraud.CreatorTrustService;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Два независимых соединения PostgreSQL. Внешняя транзакция уже читала старый профиль. */
class CreatorTrustConcurrencyBusinessTest extends CreatorFlowSupport {
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CreatorTrustService trust;
    @Autowired private EarningsService earnings;
    @Autowired private GetterCreatorProfile profiles;
    @Autowired private SaverCreatorProfile saver;
    @Autowired private UserRepository users;

    @Test
    void manualBlockCommittedAfterInitialReadStopsCreditAndAutomaticRefresh() {
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        Actor customer = fundedCustomer(FUNDS);
        UUID work = submittedApplication(creator, launchCampaign(customer));
        postViews(work, 2_000, null).andExpect(status().isOk());
        decide(customer, work, "APPROVED", null).andExpect(status().isOk());
        ageApprovedWork(work, Duration.ofDays(10));
        assertThat(longColumn("select accrued_kopecks from application where id=?", work)).isEqualTo(20_000);
        separate().executeWithoutResult(tx -> {
            assertThat(trust.levelOf(creator.id())).isEqualTo(TrustLevel.NEW);
            block(creator, admin);
            earnings.creditAccrued();
            assertThat(longColumn("select credited_kopecks from application where id=?", work)).isZero();
            assertThat(longColumn("""
                    select count(*) from wallet_transaction t join wallet w on w.id=t.wallet_id
                    where w.user_id=? and t.type='EARNING'
                    """, creator.id())).isZero();
            assertThat(trust.refresh(creator.id())).isEqualTo(TrustLevel.BLOCKED);
            tx.setRollbackOnly(); // Начисления других тестов не сохраняем.
        });
    }

    @Test
    void moneyDecisionRefreshesCachedProfileAndHoldsTheRowToCommit() {
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        separate().executeWithoutResult(tx -> {
            assertThat(trust.levelOf(creator.id())).isEqualTo(TrustLevel.NEW);
            block(creator, admin);
            assertThat(trust.levelForUpdate(creator.id())).isEqualTo(TrustLevel.BLOCKED);
            separate().executeWithoutResult(other -> assertThat(lockableProfiles(creator)).isZero());
        });
        separate().executeWithoutResult(tx -> assertThat(lockableProfiles(creator)).isEqualTo(1));
    }

    @Test
    void editingAnOlderProfileCannotOverwriteTheAdminDecision() {
        Actor creator = newCreator();
        Actor admin = newStaff(Role.ADMIN);
        separate().executeWithoutResult(tx -> {
            var profile = profiles.getByUserId(creator.id()).orElseThrow();
            block(creator, admin);
            profile.setDisplayName("Новое имя");
            saver.save(profile);
        });
        assertThat(longColumn("""
                select count(*) from creator_profile where user_id=? and display_name='Новое имя'
                  and trust_manual and trust_level='BLOCKED' and trust_note='Проверка' and trust_updated_by=?
                """, creator.id(), admin.id())).isEqualTo(1);
    }

    private void block(Actor creator, Actor admin) {
        separate().executeWithoutResult(tx -> {
            jdbc.execute("set local lock_timeout='3s'");
            trust.setManual(creator.id(), TrustLevel.BLOCKED, "Проверка", users.findById(admin.id()).orElseThrow());
        });
    }

    private int lockableProfiles(Actor creator) {
        return jdbc.queryForList("select id from creator_profile where user_id=? for update skip locked",
                UUID.class, creator.id()).size();
    }

    private TransactionTemplate separate() {
        var tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }
}
