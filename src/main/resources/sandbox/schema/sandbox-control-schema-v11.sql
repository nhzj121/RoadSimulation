ALTER TABLE sandbox_optimization_job
  ADD COLUMN IF NOT EXISTS progress_stage VARCHAR(24) DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS seed_origin VARCHAR(8) DEFAULT NULL,
  ADD COLUMN IF NOT EXISTS seed_evaluation_skipped BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN IF NOT EXISTS current_execution_id CHAR(36) DEFAULT NULL;

UPDATE sandbox_workspace_marker SET control_schema_version='sandbox-control-schema/v11'
WHERE marker_id=1 AND workspace_kind='ROAD_SIMULATION_SANDBOX';
