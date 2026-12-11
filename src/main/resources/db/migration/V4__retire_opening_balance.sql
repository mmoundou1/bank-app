-- CR-22 (MB-46, SRS 1.18; MB-47): opening balances are retired. Ledger.Entry-15, -16
-- and INT-9 are gone; a debt from before launch is an ordinary loan with its original
-- date (Ledger.Entry-8). Production never held an opening balance (checked 2026-12-06).
--
-- The second of two deploys. The first stopped the application reading and writing
-- the column, so no running code names it when this runs. V1 is left as it was:
-- Flyway checksums every migration it has run.

ALTER TABLE transaction DROP CONSTRAINT transaction_opening_balance_is_loan;
ALTER TABLE transaction DROP COLUMN is_opening_balance;
