WITH scope AS (
    SELECT a.id, a.campaign_id, a.creator_id, a.version, a.submitted_at, a.moderated_at,
           a.terms_max_views, a.terms_max_reward_kopecks, a.terms_min_views,
           a.credited_kopecks, a.accrued_kopecks, a.fraud_status, a.status, a.payout_reduction_percent,
           a.base_rate_kopecks, a.billing_views, a.billing_snapshot_id,
           a.link_state, a.promo_state, a.link_bonus_kopecks, a.promo_bonus_kopecks,
           coalesce(a.billing_views, a.views) AS measured,
           a.restored_total_kopecks
    FROM application a
    WHERE a.terms_source = 'LEGACY' AND a.status IN ('APPROVED','COMPLETED')
      AND a.accrued_kopecks = 0 AND a.legacy_reserved_kopecks = 0
      AND coalesce(a.billing_views,a.views) > 0
      AND coalesce(a.billing_views,a.views) < a.terms_min_views
), eligible AS (
    SELECT a.id, a.campaign_id, a.measured, a.version, a.terms_max_views,
           CASE WHEN a.billing_views IS NOT NULL THEN a.terms_max_reward_kopecks END AS amount_cap,
           a.base_rate_kopecks
             + CASE WHEN a.link_state = 'EARNED' THEN coalesce(a.link_bonus_kopecks,0) ELSE 0 END
             + CASE WHEN a.promo_state = 'EARNED' THEN coalesce(a.promo_bonus_kopecks,0) ELSE 0 END AS rate
    FROM scope a
    JOIN campaign c ON c.id = a.campaign_id
    JOIN users u ON u.id = a.creator_id
    LEFT JOIN creator_profile p ON p.user_id = u.id
    WHERE a.credited_kopecks = 0 AND a.restored_total_kopecks IS NULL
      AND a.fraud_status IN ('CLEAN','VERIFIED') AND a.payout_reduction_percent IS NULL
      AND a.base_rate_kopecks > 0 AND a.creator_id <> c.customer_id
      AND u.role='CREATOR' AND coalesce(p.trust_level,'NEW') IN ('NEW','TRUSTED')
      AND c.status <> 'DRAFT'
      AND a.link_state IN ('NOT_SELECTED','EARNED') AND a.promo_state IN ('NOT_SELECTED','EARNED')
      AND ((c.payment_model='CONTINUOUS' AND a.billing_views IS NULL
             AND a.measured = (SELECT s.views FROM application_view_snapshot s WHERE s.application_id=a.id
                               ORDER BY s.captured_at DESC, s.id DESC LIMIT 1))
        OR (c.payment_model='SNAPSHOT' AND a.billing_views IS NOT NULL
             AND EXISTS (SELECT 1 FROM application_view_snapshot s WHERE s.id=a.billing_snapshot_id
                         AND s.application_id=a.id AND s.captured_at <= a.submitted_at AND s.views >= a.measured)))
      AND NOT EXISTS (SELECT 1 FROM earning_source e WHERE e.application_id=a.id)
      AND NOT EXISTS (SELECT 1 FROM application_accrual_history h WHERE h.application_id=a.id
                      AND (h.previous_kopecks>0 OR h.accrued_kopecks>0 OR h.credited_kopecks>0))
      AND NOT EXISTS (SELECT 1 FROM wallet_transaction t JOIN wallet w ON t.wallet_id=w.id
                      LEFT JOIN earning_source es ON es.credit_id=t.id
                      WHERE w.user_id=a.creator_id AND t.campaign_id=a.campaign_id
                      AND t.type='EARNING' AND t.status='DONE' AND es.application_id IS NULL)
), priced AS (
    SELECT id, campaign_id, version, measured, rate,
           least(floor(least(measured,terms_max_views)::numeric * rate / 1000), amount_cap)::bigint AS amount
    FROM eligible
), funded AS (
    SELECT p.campaign_id FROM priced p JOIN campaign c ON c.id=p.campaign_id
    WHERE c.spent_kopecks=(SELECT coalesce(sum(greatest(accrued_kopecks,credited_kopecks)),0)
                           FROM application WHERE campaign_id=c.id)
    GROUP BY p.campaign_id, c.budget_kopecks, c.spent_kopecks
    HAVING sum(p.amount) <= c.budget_kopecks - c.spent_kopecks
)
SELECT p.* FROM priced p JOIN funded f ON f.campaign_id=p.campaign_id WHERE p.amount>0