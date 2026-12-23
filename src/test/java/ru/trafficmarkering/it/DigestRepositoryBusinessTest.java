package ru.trafficmarkering.it;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import ru.trafficmarkering.dto.admin.DigestStatusDTO.DeliveryStatus;
import ru.trafficmarkering.model.Role;
import ru.trafficmarkering.repository.DigestRepository;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/** Настоящие PostgreSQL и миграции. Сводки за пределы теста не отправляются. */
@Transactional
class DigestRepositoryBusinessTest extends BusinessTest {

    @Autowired private DigestRepository subscriptions;

    private final long chat = ThreadLocalRandom.current().nextLong(10_000_000_000L, 20_000_000_000L);
    private final String label = "Telegram ID " + chat;
    private final byte[] hash = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
    private final Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);

    @Test
    void dailyStatusFollowsClaimsAndAcknowledgementOnlyForTheCurrentSubscription() {
        long owner = linkedUser(Role.ADMIN, chat);
        assertThat(subscriptions.status(owner, "bot").connected()).isFalse();
        assertThat(subscriptions.connectLinked(chat, label)).isTrue();
        var initial = subscriptions.status(owner, "bot");
        assertThat(initial.connected()).isTrue();
        assertThat(initial.deliveryStatus()).isEqualTo(DeliveryStatus.NONE);
        assertThat(initial.attempts()).isZero();
        assertThat(initial.reportDay()).isNull();

        UUID id = jdbc.queryForObject("select id from moderation_digest where user_id = ?", UUID.class, owner);
        LocalDate day = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"));
        Instant cutoff = day.plusDays(1).atTime(10, 0).atZone(java.time.ZoneId.of("Europe/Moscow")).toInstant();
        for (int attempt = 1; attempt <= 3; attempt++) {
            Instant now = cutoff.plus(5L * (attempt - 1), ChronoUnit.MINUTES);
            assertThat(subscriptions.claim(id, day, cutoff, now)).contains(chat);
            var claimed = subscriptions.status(owner, "bot");
            assertThat(claimed.reportDay()).isEqualTo(day);
            assertThat(claimed.deliveryStatus()).isEqualTo(DeliveryStatus.UNCONFIRMED);
            assertThat(claimed.attempts()).isEqualTo(attempt);
            assertThat(claimed.retryAt()).isEqualTo(now.plus(5, ChronoUnit.MINUTES));
        }
        assertThat(subscriptions.due(day, cutoff, cutoff.plus(1, ChronoUnit.HOURS))).doesNotContain(id);
        subscriptions.sent(id, day.minusDays(1));
        assertThat(subscriptions.status(owner, "bot").deliveryStatus()).isEqualTo(DeliveryStatus.UNCONFIRMED);
        subscriptions.sent(id, day);
        var sent = subscriptions.status(owner, "bot");
        assertThat(sent.deliveryStatus()).isEqualTo(DeliveryStatus.SENT);
        assertThat(sent.attempts()).isEqualTo(3);
        assertThat(sent.retryAt()).isNull();

        jdbc.update("update studio_profile set telegram_id = null, telegram_linked_at = null where user_id = ?", owner);
        var revoked = subscriptions.status(owner, "bot");
        assertThat(revoked.connected()).isFalse();
        assertThat(revoked.reportDay()).isNull();
        assertThat(revoked.attempts()).isZero();
        assertThat(revoked.deliveryStatus()).isEqualTo(DeliveryStatus.NONE);
    }

    @Test
    void openingInOwnersVerifiedChatIsOneTimeAndRevokedEvenBeforeCleanup() {
        long owner = linkedUser(Role.ADMIN, chat);
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isTrue();
        assertThat(subscriptions.open(hash, chat + 1, "other")).isFalse();
        var status = subscriptions.status(owner, "bot");
        assertThat(status.recipient()).isEqualTo(label);
        assertThat(status.pendingId()).isNull();
        assertThat(status.expiresAt()).isNull();
        assertThat(subscriptions.recipient(owner)).contains(chat);
        assertThat(subscriptions.subscribed(chat)).isTrue();

        UUID id = jdbc.queryForObject("select id from moderation_digest where user_id = ?", UUID.class, owner);
        LocalDate day = LocalDate.now();
        assertThat(subscriptions.due(day, tomorrow, tomorrow)).contains(id);
        jdbc.update("update studio_profile set telegram_id = null, telegram_linked_at = null where user_id = ?", owner);
        assertThat(subscriptions.claim(id, day, tomorrow, tomorrow)).isEmpty();
        assertThat(subscriptions.due(day, tomorrow, tomorrow)).doesNotContain(id);
        assertThat(subscriptions.recipient(owner)).isEmpty();
        assertThat(subscriptions.status(owner, "bot").recipient()).isNull();
        assertThat(subscriptions.subscribed(chat)).isFalse();

        // Если тот же Telegram привяжут заново до фоновой уборки, отчёты сами не возобновятся.
        jdbc.update("update studio_profile set telegram_id = ?, telegram_linked_at = now() + interval '1 second' where user_id = ?",
                chat, owner);
        assertThat(subscriptions.linkedAdmin(chat)).isTrue();
        assertThat(subscriptions.recipient(owner)).isEmpty();
        assertThat(subscriptions.connectLinked(chat, label)).isTrue();
        assertThat(subscriptions.recipient(owner)).contains(chat);
    }

    @Test
    void differentChatNeedsManualConfirmationThatSurvivesStudioChanges() {
        long owner = linkedUser(Role.ADMIN, chat + 1);
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isTrue();
        assertThat(subscriptions.subscribed(chat)).isFalse();
        assertThat(subscriptions.recipient(owner)).isEmpty();
        var pending = subscriptions.status(owner, "bot");
        assertThat(pending.connected()).isFalse();
        assertThat(pending.pendingRecipient()).isEqualTo(label);
        assertThat(subscriptions.confirm(owner, pending.pendingId())).isTrue();
        assertThat(subscriptions.connectLinked(chat + 1, "other")).isFalse();
        jdbc.update("delete from studio_profile where user_id = ?", owner);
        subscriptions.cleanup();
        assertThat(subscriptions.subscribed(chat)).isTrue();
        assertThat(subscriptions.recipient(owner)).contains(chat);
    }

    @Test
    void buttonRechecksRoleAndCannotReplaceAnActiveSubscription() {
        long owner = linkedUser(Role.SUPER_ADMIN, chat);
        assertThat(subscriptions.linkedAdmin(chat)).isTrue();
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isTrue();
        assertThat(subscriptions.connectLinked(chat, label)).isTrue();
        assertThat(subscriptions.open(hash, chat + 1, "other")).isFalse();
        assertThat(subscriptions.connectLinked(chat, "overwrite")).isFalse();
        assertThat(subscriptions.status(owner, "bot").recipient()).isEqualTo(label);
        jdbc.update("update users set role = 'CREATOR' where id = ?", owner);
        assertThat(subscriptions.linkedAdmin(chat)).isFalse();
        assertThat(subscriptions.recipient(owner)).isEmpty();
        assertThat(subscriptions.subscribed(chat)).isFalse();
        subscriptions.cleanup();
        assertThat(subscriptions.connectLinked(chat, label)).isFalse();
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isFalse();
    }

    @Test
    void expiredInvitationAndUnverifiedProfileNeverEnableAutomaticDelivery() {
        long owner = linkedUser(Role.ADMIN, chat);
        jdbc.update("update studio_profile set telegram_linked_at = null where user_id = ?", owner);
        assertThat(subscriptions.linkedAdmin(chat)).isFalse();
        assertThat(subscriptions.connectLinked(chat, label)).isFalse();
        assertThat(subscriptions.connectLinked(-1, "group")).isFalse();
        assertThat(subscriptions.invite(owner, hash, Instant.EPOCH)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isFalse();
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isTrue();
        assertThat(subscriptions.recipient(owner)).isEmpty();
        assertThat(subscriptions.status(owner, "bot").pendingId()).isNotNull();
    }

    @Test
    void chatAlreadyConfirmedForAnotherOwnerIsNeverTransferred() {
        long other = linkedUser(Role.ADMIN, chat + 1);
        long owner = linkedUser(Role.ADMIN, chat);
        assertThat(subscriptions.invite(other, hash, tomorrow)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isTrue();
        assertThat(subscriptions.confirm(other, subscriptions.status(other, "bot").pendingId())).isTrue();
        assertThat(subscriptions.connectLinked(chat, label)).isFalse();
        assertThat(subscriptions.invite(owner, hash, tomorrow)).isTrue();
        assertThat(subscriptions.open(hash, chat, label)).isFalse();
        assertThat(subscriptions.recipient(owner)).isEmpty();
        assertThat(subscriptions.status(owner, "bot").pendingId()).isNull();
        assertThat(subscriptions.recipient(other)).contains(chat);
        // Ошибочное открытие в занятом чате не расходует приглашение.
        assertThat(subscriptions.open(hash, chat + 2, "free")).isTrue();
        assertThat(subscriptions.status(owner, "bot").pendingRecipient()).isEqualTo("free");
    }

    private long linkedUser(Role role, long telegramId) {
        long id = jdbc.queryForObject("""
                insert into users (username, name, role, created_at) values (?, 'Digest', ?, now()) returning id
                """, Long.class, uniqueEmail("digest"), role.name());
        jdbc.update("insert into studio_profile (user_id, telegram_id, telegram_linked_at) values (?, ?, now())",
                id, telegramId);
        return id;
    }
}
