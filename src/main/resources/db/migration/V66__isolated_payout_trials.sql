-- Песочница Railway development. Нет проводок, кошельков, реальных адресов и платёжных ссылок.
create table payout_trial (
    public_id varchar(16) primary key,
    tester_id bigint not null references users(id) on delete cascade,
    network varchar(8) not null check (network in ('TRC20','BEP20','TON')),
    amount bigint not null check (amount > 0),
    commission bigint not null check (commission >= 0),
    fee bigint not null check (fee >= 0 and amount > commission + fee),
    status varchar(12) not null default 'PENDING' check (status in ('PENDING','SENT','CONFIRMED','REJECTED')),
    created_at timestamptz not null default now(),
    approved_at timestamptz not null default now(),
    claimed_at timestamptz,
    sent_at timestamptz,
    closed_at timestamptz,
    reason varchar(1000),
    notified smallint not null default -1,
    retry_at timestamptz not null default now()
);
create unique index payout_trial_one_active on payout_trial(tester_id) where status in ('PENDING','SENT');
