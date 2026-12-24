ALTER TABLE trades ADD COLUMN contact_until timestamptz;

-- Pre-V8 synthetic sales used seven elapsed days, independent of the upgrade session's time zone.
UPDATE trades SET contact_until = completed_at + interval '168 hours' WHERE status = 'COMPLETED';

ALTER TABLE trades ADD CONSTRAINT trade_contact_deadline CHECK (
    (status = 'COMPLETED') = (contact_until IS NOT NULL)
    AND (contact_until IS NULL OR (isfinite(contact_until) AND contact_until > completed_at))
);
