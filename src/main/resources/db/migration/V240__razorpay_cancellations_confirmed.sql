SET LOCAL lock_timeout = '3s';

-- Neha's B2: a cancel Razorpay confirmed is kept (confirmed_at), no longer deleted, so a charge Razorpay still makes
-- after the cancel was asked is known as one and refunded in full ("nothing more is charged" stays true). Every read
-- of the cancels still to make takes only those with no confirmed_at.
ALTER TABLE razorpay_cancellations ADD COLUMN confirmed_at TIMESTAMPTZ;
