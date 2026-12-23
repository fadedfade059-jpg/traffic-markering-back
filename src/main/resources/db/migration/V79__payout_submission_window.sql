-- Сохраняем правило при переходе из очереди в SENT и в архив. Состав выплаты,
-- даты одобрения роликов, суммы и статусы остаются прежними.
alter table transfer add column payout_window_hours smallint
    check (payout_window_hours = 72);

update transfer t set payout_window_hours = 72
from wallet_transaction w
where w.id = t.transaction_id and w.type = 'PAYOUT' and w.status = 'PENDING';

-- Во время обновления старый экземпляр приложения ещё может создать выплату
-- без нового поля. Триггер нужен лишь для вставок с незаполненным сроком.
create function set_payout_submission_window() returns trigger language plpgsql as $$
begin
    if exists (select 1 from wallet_transaction w where w.id = new.transaction_id and w.type = 'PAYOUT') then
        new.payout_window_hours := 72;
    end if;
    return new;
end;
$$;

create trigger set_payout_submission_window
before insert on transfer
for each row when (new.payout_window_hours is null)
execute function set_payout_submission_window();
