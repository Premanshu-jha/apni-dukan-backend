SET LOCAL lock_timeout = '3s';

-- Google's externalTransactionToken is good for one purchase (security review of PR #111): a plan change made in the
-- Play Store app takes a token no other change has (PlanChanges.change also refuses one already on a salon's
-- subscription or in a report to Google). The apps aren't public yet, so no token is in two changes today.
CREATE UNIQUE INDEX ux_salon_plan_changes_app_token ON salon_plan_changes (app_billing_token)
    WHERE app_billing_token IS NOT NULL;
-- That check's reads, and the first report of a token (PlayReportStore.initialOfToken)
CREATE INDEX ix_salon_subscriptions_app_token ON salon_subscriptions (app_billing_token)
    WHERE app_billing_token IS NOT NULL;
CREATE INDEX ix_play_external_token ON play_external_transactions (token) WHERE token IS NOT NULL;
