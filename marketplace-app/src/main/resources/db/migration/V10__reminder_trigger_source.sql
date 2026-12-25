-- Historical triggers have no independent source proof. Never infer one from a notice.
ALTER TABLE reminder_jobs ADD COLUMN trigger_source_id uuid;
