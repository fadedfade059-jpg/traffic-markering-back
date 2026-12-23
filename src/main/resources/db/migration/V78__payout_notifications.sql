-- Открытые выплаты на момент перехода не являются новыми для подключённых чатов.
-- Храним только пары идентификаторов и время привязки. Операции и сами привязки не меняем.
create table payout_alert_legacy (
    transaction_id bigint not null references wallet_transaction(id) on delete cascade,
    user_id bigint not null references users(id) on delete cascade,
    telegram_id bigint not null,
    linked_at timestamptz not null,
    primary key (transaction_id, user_id)
);

insert into payout_alert_legacy(transaction_id, user_id, telegram_id, linked_at)
select w.id, pc.user_id, pc.telegram_id, pc.telegram_linked_at
from wallet_transaction w cross join payout_chat pc
where w.type = 'PAYOUT' and w.status = 'PENDING'
  and pc.telegram_id > 0 and pc.telegram_linked_at is not null;

-- Ключ сводки привязан к московской дате и чату, а не к процессу или составу очереди.
-- retry_at заполняется только после явного отказа Telegram. Неопределённый исход не повторяем.
create table payout_daily_notice (
    report_date date not null,
    telegram_id bigint not null check (telegram_id > 0),
    user_id bigint not null references users(id) on delete cascade,
    linked_at timestamptz not null,
    lease uuid,
    retry_at timestamptz,
    primary key (report_date, telegram_id)
);
create index payout_daily_notice_binding on payout_daily_notice (user_id, telegram_id, linked_at);
create index payout_alert_lease on payout_alert (lease) where lease is not null;
create index payout_daily_notice_lease on payout_daily_notice (lease) where lease is not null;

-- У старых пробных карточек больше нет этапов напоминания.
update payout_trial set notified = 0 where status = 'PENDING' and notified < 0;
