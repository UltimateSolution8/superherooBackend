# End-to-end and load tests

Run against a **local or staging** stack, never production — both create and
cancel real tasks.

## Current release-readiness smoke

Use JDK 21, install `Realtime` dependencies with `npm ci`, run `mvn package` from `Backend`, then run:

```sh
READINESS_NO_MATCH=1 bash docs/testing/e2e/run-readiness.sh
```

Add `READINESS_LOAD=1` for the loopback-only capacity profile or `READINESS_RAZORPAY_TEST=1` with explicit sandbox-only credentials. See [the readiness report](../../PRODUCTION_READINESS.md) for results and limitations. OTPs are not returned by the current API; the harness reads only its isolated fixture Redis.

## Legacy fixture setup

```bash
createdb him_e2e && psql -d him_e2e -c "CREATE EXTENSION IF NOT EXISTS pgcrypto;"
```

Start the API with a local Postgres and Redis, `OTP_RETURN_IN_RESPONSE=true`
(so the script can read codes back), `REVIEWER_SEED_ENABLED=true` and the
`REVIEWER_*` credentials the scripts expect. LiveKit properties need dummy
values for tests that do not start a call; use a local LiveKit instance for
live-session lifecycle tests.

## API end-to-end

```bash
python3 api_e2e_test.py
```

65 checks: auth bypass regressions, signup validation, forgot/reset, session
revocation, reviewer accounts, Madhapur autocomplete and routing, geofence,
payment-mode enforcement, matching, decline, the complete citizen-to-partner
task lifecycle, and rate limiting. Exits non-zero on any failure.

## Load

```bash
k6 run k6_launch_load.js
```

Thresholds: booking p95 < 3s, marketplace p95 < 1.2s, presence p95 < 600ms,
failures < 2%.

Local numbers are a lower bound — production Postgres and Redis are remote.
