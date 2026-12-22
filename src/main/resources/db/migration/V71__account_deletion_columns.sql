-- Additive columns for self-service account deletion (Guideline 5.1.1(v)).
-- Nullable so existing rows and currently published Android builds are unaffected.
ALTER TABLE users
  ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS token_revoked_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_users_token_revoked_recent
  ON users (token_revoked_at)
  WHERE token_revoked_at IS NOT NULL;
