-- Сводка за 7 дней. Только агрегаты, без кода ссылки, почты и идентификаторов пользователей.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '8s';
SET LOCAL lock_timeout = '1s';

-- Период по дате перехода. После отзыва согласия consumed остаётся true.
SELECT l.name AS source, count(v.event_id) AS clicks, count(r.user_id) AS registrations,
       count(*) FILTER (WHERE r.via_telegram) AS registered_via_telegram,
       count(*) FILTER (WHERE r.user_id IS NOT NULL AND NOT r.via_telegram) AS registered_by_email,
       count(*) FILTER (WHERE r.user_id IS NOT NULL AND u.referred_by IS NOT NULL) AS also_invited,
       count(*) FILTER (WHERE v.registration_consumed AND r.user_id IS NULL) AS removed_links,
       count(*) FILTER (WHERE r.user_id IS NOT NULL AND
          (NOT v.registration_consumed OR r.registered_at IS DISTINCT FROM u.verified_at
           OR r.registered_at NOT BETWEEN v.visited_at AND v.visited_at + interval '30 days')) AS inconsistent
FROM traffic_link l
LEFT JOIN traffic_visit v ON v.code=l.code AND v.visited_at >= now()-interval '7 days'
LEFT JOIN traffic_registration r ON r.event_id=v.event_id
LEFT JOIN users u ON u.id=r.user_id
GROUP BY l.code,l.name ORDER BY clicks DESC;

-- Период по дате первого подтверждения. Чистое приглашение не обязано иметь источник.
SELECT count(*) AS confirmed, count(u.referred_by) AS referrals,
       count(r.user_id) AS attributed, count(*) FILTER (WHERE u.referred_by IS NOT NULL
       AND r.user_id IS NOT NULL) AS both
FROM users u LEFT JOIN traffic_registration r ON r.user_id=u.id
WHERE u.verified_at >= now()-interval '7 days' AND u.role IN ('CUSTOMER','CREATOR');
ROLLBACK;
