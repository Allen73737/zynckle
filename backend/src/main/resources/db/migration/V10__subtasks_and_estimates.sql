-- A subtask is an ordinary task with a parent in the same project (one level deep). Estimates are in hours.
ALTER TABLE task ADD COLUMN IF NOT EXISTS parent_id VARCHAR(64);
ALTER TABLE task ADD COLUMN IF NOT EXISTS estimate_hours DECIMAL(6, 2);
CREATE INDEX IF NOT EXISTS task_parent_idx ON task(parent_id);
