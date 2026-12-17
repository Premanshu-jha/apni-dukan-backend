SET LOCAL lock_timeout = '3s';

-- How each Razorpay subscription pays (its payment_method, from Razorpay's webhooks: card, upi, emandate, ...), so the
-- partner app knows before the first tap whether a plan change is one step (a card's AutoPay is changed in place) or
-- two (a new UPI AutoPay). Keyed by the subscription: a new subscription starts without one until Razorpay says.
CREATE TABLE razorpay_payment_methods (
    subscription_id  VARCHAR(40)  PRIMARY KEY,
    method           VARCHAR(20)  NOT NULL,
    seen_at          TIMESTAMPTZ  NOT NULL
);

-- A plan change made in the Play Store app after Razorpay was picked on Google's choice screen (user choice
-- billing): the externalTransactionToken Google gave the app for this upgrade or downgrade. Its payments (the
-- difference, then the new AutoPay's charges) are reported to Google with it, as a new purchase (PlayReports).
ALTER TABLE salon_plan_changes ADD COLUMN app_billing_token VARCHAR(1000);
