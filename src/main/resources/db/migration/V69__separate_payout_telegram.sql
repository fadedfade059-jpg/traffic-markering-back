-- An explicit opt-out must also suppress the previously implicit Studio connection.
create table payout_chat_binding (
    user_id bigint primary key references users(id) on delete cascade,
    telegram_id bigint unique check (telegram_id > 0),
    linked_at timestamptz not null default now()
);

-- Only hashes at rest. A challenge is never an active recipient or an authentication credential.
create table payout_chat_challenge (
    user_id bigint primary key references users(id) on delete cascade,
    token_hash varchar(64) not null unique,
    expires_at timestamptz not null,
    telegram_id bigint check (telegram_id > 0),
    code_hash varchar(100),
    attempts integer not null default 0
);

create view payout_chat as
with connections as (
    select user_id, telegram_id, linked_at as telegram_linked_at
      from payout_chat_binding where telegram_id is not null
    union all
    select s.user_id, s.telegram_id, s.telegram_linked_at
      from studio_profile s
     where s.telegram_id > 0 and s.telegram_linked_at is not null
       and not exists (select 1 from payout_chat_binding b
                        where b.user_id = s.user_id or b.telegram_id = s.telegram_id)
)
select c.user_id, c.telegram_id, c.telegram_linked_at,
       login.user_id as login_owner
  from connections c
  join users u on u.id = c.user_id
  left join studio_profile login on login.telegram_id = c.telegram_id and login.telegram_linked_at is not null
 where u.role in ('FINANCE_MANAGER', 'ADMIN', 'SUPER_ADMIN');
