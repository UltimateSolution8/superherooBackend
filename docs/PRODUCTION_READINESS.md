# Superherooo production readiness — 15 November 2026

**Release decision: NOT READY for a public launch.** The local marketplace path and Android bundles can be verified without touching production. Store-signed mobile releases, account-deletion fulfillment, and complete Reserve Pay settlement tests are separate gates. No real money, production data, or previously disclosed reviewer credentials were used. No production deployment or store submission was made.

## Architecture and contracts

```text
Superherooo / Partner / Mediator ── REST + OTP ── Spring Boot API ── PostgreSQL / Flyway
             │                                       │         └─ task, offer, payment and ledger records
             │                                       ├─ Redis presence and proximity
             │                                       └─ transactional dispatch and realtime outboxes
             │                                              ├─ RabbitMQ → match workers / notify
             └────────── Socket.IO gateway ◀── Redis / HTTP ─┘
Admin web app ── REST ── API ── moderation, worker approval, support and operations
```

PostgreSQL is the source of truth. Socket events update screens quickly, but a reconnect must reconcile against the API. Match waves widen coverage and fan-out; routing estimates rank eligible workers but aren't required to create a task. The marketplace has no skill catalogue. Existing crew, recurring, approval, and OTP contracts are retained.

```text
Booking → review if required → searching → accepted → arrived → started → completed
          └─ no dispatch        └─ decline / expand / cancel when no supply

Completed pay-after-service → assigned worker confirms receipt → payment + ledger (one transaction)
Verified prepaid capture → book / match → completed → earning (not proof of settlement)
```

| Change | Compatibility and evidence |
| --- | --- |
| Booking retry and price | Optional `Idempotency-Key` on `POST /api/v1/tasks`. V70 scopes keys to a buyer and binds the payload to one task; a mismatch returns `409`. Older clients may omit the header. Price is an integer in paise; the existing ₹1 floor stays, with optional `BOOKING_MAX_BUDGET_PAISE`. |
| Worker eligibility and acceptance | Active, verified-where-required, KYC-approved workers with fresh online presence can claim. Database locks serialize one worker's claims and task assignment/status changes. Offer decline or expiry cannot leave an unclaimable booking in that worker's feed. An offer alone cannot change task status. Binding tests verify dispatch settings and payment switches are no longer silently ignored. |
| Realtime | The gateway's health depends on acknowledgement of the Redis subscription, not a socket connecting to Redis. The buyer task screen rejoins after reconnect and re-reads the task. Normal login no longer consumes a tap on the auth stack. |
| Cash reporting | Offline completion no longer posts settlement as if cash had already changed hands. Only the assigned worker can confirm receipt. Payment and the earnings, commission, and cash-offset rows commit together. Historical ledger entries are not rewritten. |
| App version policy | `GET /api/v1/app/version` and the `426` response honor platform and app role. Existing Android settings are unchanged. Configure iOS version gates only after verifying each role's App Store listing. |
| Account deletion | Authenticated `GET`/`POST /api/v1/support/account-deletion` returns an owner-only, deduplicated request. The profile shows request receipt, not deletion completion. Completion, cleanup and confirmation are still release blockers. |

## Evidence and limitations

- **API and realtime fixture:** [`readiness-e2e.cjs`](testing/e2e/readiness-e2e.cjs) checks real PostgreSQL, RabbitMQ, Redis and signed Socket.IO connections. It uses synthetic OTPs read from fixture Redis, an authenticated admin for KYC/approval, and the configured OTP-only execution path. No real SMS, photo-storage, APNs/FCM, or money movement is exercised.
- **Mobile:** Typecheck and 240 Jest tests passed. All three Android and both iOS production JavaScript exports passed. All three native Android `bundleRelease` jobs also completed; Bundletool validated each AAB and confirmed the expected package ID. These are arm64 QA builds with debug signing, not Play Store uploads. Customer and Partner iOS native projects were generated separately; bundle IDs, speech permission (customer), location purpose strings and the generated privacy files were inspected. This is not an installed-device test or a signed iOS archive.
- **Automation:** Maven packaged the backend and reported 496 tests passed and one pre-existing photo fixture skipped. All 9 realtime tests passed on Node 24; the Admin build passed. The pending native/provider gates below are not inferred from these results.
- **Cash and concurrency:** Real API checks passed for same-key replay and conflict, exact price and invalid price rejection, worker offer and buyer assignment over sockets, offline-worker rejection, one winner per task, no simultaneous assignments to one worker, cancellation, decline and second-worker acceptance. The no-supply fixture ended in a server-side cancellation with no assigned worker. One direct receipt and the ledger were verified in PostgreSQL. No offline ledger entries existed before the worker confirmed receipt.
- **Sandbox:** The isolated API created an unpaid ₹249.95 order using a guarded Razorpay test credential. The order retry returned the same provider order, and the booking stayed excluded from the worker feed until payment. This is evidence of test-mode order creation only; capture, refunds, payout, and settlement remain unverified.

### Local load results

The default 20/minute booking limit is per IP. The first one-source run accepted 32 of 180 booking attempts across the minute buckets (5.84% HTTP failures across the run); the rate/availability thresholds did not pass. The second run used a **240/minute cap only for the isolated loopback fixture**. Production security settings were unchanged.

| Metric | Average | P95 | P99 |
| --- | ---: | ---: | ---: |
| Booking create | 17.01 ms | 28.68 ms | 33.42 ms |
| Worker feed | 16.04 ms | 29.91 ms | 59.29 ms |
| Presence heartbeat | 19.10 ms | 40.62 ms | 95.58 ms |

The capacity run accepted 180/180 bookings and returned 0 failures in 2,680 HTTP requests (37.58 requests/s); all k6 thresholds passed. This is a local profile with mocked OTP delivery, no real mobile clients, and no production network latency. In a sampled observation, RabbitMQ reported zero ready/unacknowledged messages; a separate staging run should measure queue lag and dependency latency continuously. Per-IP production behavior should be checked against shared-network traffic before any policy tuning.

Reproduce the isolated API journey and optional load/no-match coverage:

```sh
# Install the lockfile dependencies in Realtime first. Set JAVA_HOME to JDK 21.
cd Backend
mvn package
READINESS_LOAD=1 READINESS_NO_MATCH=1 bash docs/testing/e2e/run-readiness.sh
```

The runner binds to loopback, strips the application processes' inherited environment, uses dedicated Docker containers and generates throwaway credentials. It refuses an already-running local API or gateway on its test ports. It prints the local evidence log directory. With `READINESS_RAZORPAY_TEST=1`, it accepts only an explicitly supplied test key from a secure source; payouts remain disabled. The fixtures remain in the named Compose project and can be stopped without deleting the volumes:

```sh
docker compose -p superherooo-readiness -f docs/testing/e2e/readiness-compose.yml stop
```

## Release gates and owner actions

| Gate | Remaining work |
| --- | --- |
| Account deletion | Approve a data-retention matrix and the operator fulfillment process. Implement and verify revocation of existing access/refresh tokens across HTTP and sockets; remove profile, addresses, KYC/uploads and user-generated content from the relevant stores; preserve only records with an approved retention basis and confirm completion. Do not mark support tickets closed as evidence of deletion. |
| iOS distribution | Build signed Superherooo and Partner archives using supported Xcode/iOS SDKs. Verify both privacy reports, all embedded manifests/signatures, device permission flows, APNs and Maps. Use per-app Expo project/APNs credentials and an iOS Google Maps key restricted to each bundle ID; iOS can fall back to Apple Maps without that key. Complete App Store privacy labels, support/privacy links, age rating, real-app screenshots, and role-specific reviewer instructions. Any previously disclosed reviewer credential must not be reused. |
| Android distribution | Complete native release verification for all three variants with their registered signing keys, current version codes and device checks. No uploaded artifact or rollout is authorized by this implementation. |
| Reserve Pay | Keep online payments and payouts disabled until sandbox capture, duplicate/out-of-order events, refunds/reversals, and bank transfer reconciliation pass with the selected provider/linked accounts. Avoid counting both RazorpayX and Route for the same payment. This engagement did not test real provider credentials or approve a live settlement model. |
| Production diagnostics | This work found a real gateway subscription defect locally; it did not prove the cause of every past production reconnect. Compare sticky banners, connection age, queued/retried events, database locks, and push failure rates in controlled staging before rollout. |

Apple references: [submission SDK requirements](https://developer.apple.com/news/upcoming-requirements/), [in-app deletion](https://developer.apple.com/help/app-review/guideline-reference/5-1-1-account-deletion), [review rules for physical services and sign-in](https://developer.apple.com/app-store/review/guidelines/), and [SDK manifests](https://developer.apple.com/support/third-party-SDK-requirements/). The hosted macOS build toolchain must meet these requirements; this Mac's installed Xcode 16.4/iOS 18.5 does not.

## Deployment and rollback

1. Verify target hostname/IP, snapshot the database, rehearse V70 and verify compatibility with the currently published Android client before an approved cutover. Do not run a fresh-server bootstrap against the existing live host. Check for legacy offline ledger postings by reconciling against receipts; do not auto-adjust history.
2. Apply the additive migration and release the compatible API and gateway first. Confirm `PAYMENTS_ONLINE_ENABLED=false`, `PAYOUTS_ENABLED=false`, and the intended ledger and matching settings before deploying: previously ignored values are now honored. Verify dependent health, Redis subscription, outbox lag, task assignment, and cash receipt counts. Deliver mobile builds to internal testers before any store rollout; leave the online-payment and iOS version gates disabled until ready.
3. If rollback is needed, restore the prior application binaries/configuration without dropping V70 or deleting booking keys. A pre-V70 API ignores the new header, so pause app rollout and avoid booking retries during that window. Restore data only under a separately approved incident procedure; retain the evidence and notify operators.
